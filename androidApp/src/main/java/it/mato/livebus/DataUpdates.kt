package it.mato.livebus

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration
import java.util.zip.GZIPInputStream

/**
 * One timetable file the app can refresh, with the layouts it can read and a check that a copy is usable.
 * Files of one [set] name each other's contents, so they are replaced together or not at all.
 */
class DataFile(val name: String, val schemas: IntRange, val set: String = name, val validate: (Context, String) -> Unit)

/**
 * The bus, train and metro timetables ship with the app but go stale when GTT or Trenitalia publish a new
 * one. A scheduled job rebuilds them from the operators' feeds and publishes them as a release of this
 * repository; this looks there now and then, downloads what changed, and keeps it beside the bundled copy.
 * A download is checked against its published checksum and parsed before it replaces anything, and
 * [DataFiles.load] falls back to the bundled copy if a downloaded one ever fails to read.
 * Downloaded timetables are hot-reloaded by [AppUpdateController] via [MatoApplication.reloadTimetables]
 * when the screen is idle (or when the rider taps Reload), and read at every later start.
 */
class DataUpdates(
    private val context: Context,
    private val client: OkHttpClient = defaultClient,
    private val baseUrl: String = BASE_URL,
    private val files: List<DataFile> = FILES
) {
    private val preferences = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
    private val folder = DataFiles.folder(context)

    fun dueForCheck(nowMillis: Long = System.currentTimeMillis()) =
        nowMillis - preferences.getLong(LAST_CHECK, 0) >= CHECK_INTERVAL_MILLIS

    /** Downloads every file whose published copy differs from the one in use; returns the names updated. */
    suspend fun update(): List<String> = withContext(Dispatchers.IO) { oneAtATime.withLock {
        if (baseUrl.toHttpUrlOrNull()?.isHttps != true) {
            throw IOException("Data feed URL must use HTTPS")
        }
        val root = JSONObject(fetchText(baseUrl + MANIFEST))
        val manifest = root.getJSONObject("files")
        val groupedSets = files.groupBy { it.set }.filterValues { it.size > 1 }.keys
        val failed = HashSet<String>()
        val ready = ArrayList<Pair<DataFile, String>>()
        try {
            for (file in files) {
                val entry = manifest.optJSONObject(file.name)
                if (entry == null) {
                    if (file.set in groupedSets) failed.add(file.set)
                    continue
                }
                if (!isOffered(file, entry)) {
                    if (file.set in groupedSets) failed.add(file.set)
                    continue
                }
                if (entry.getString("sha256").equals(checksumInUse(file.name), true)) continue
                try {
                    ready.add(file to download(file, entry))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // One bad file (offline, corrupt, unreadable) must not stop the others; the next check retries it.
                    android.util.Log.w("MatoLiveBus", "Could not update ${file.name}", error)
                    failed.add(file.set)
                }
            }
        } catch (cancelled: CancellationException) {
            ready.forEach { (file, _) -> partial(file).delete() }
            throw cancelled
        }
        val (kept, dropped) = ready.partition { (file, _) -> file.set !in failed }
        dropped.forEach { (file, _) -> partial(file).delete() }
        val replaced = ArrayList<Pair<DataFile, String>>()
        for ((set, entries) in kept.groupBy { (file, _) -> file.set }) {
            try {
                replaceSet(entries)
                replaced.addAll(entries)
            } catch (error: Exception) {
                android.util.Log.w("MatoLiveBus", "Could not install timetable set $set", error)
                failed.add(set)
            }
        }
        // After a failure the next look comes sooner, though not at every start of the app.
        val now = System.currentTimeMillis()
        preferences.edit().putLong(LAST_CHECK, if (failed.isEmpty()) now else now - CHECK_INTERVAL_MILLIS + RETRY_MILLIS).apply()
        if (replaced.isNotEmpty() && failed.isEmpty()) {
            preferences.edit().putString(GENERATED, root.optString("generated")).apply()
        }
        replaced.map { (file, _) -> file.name }
    } }

    /** When the downloaded timetables were built, as the feed gave it (ISO-8601, UTC), or null. */
    fun generated(): String? = preferences.getString(GENERATED, null)?.takeIf { it.isNotBlank() }

    /** Only a file in a layout this version of the app reads is worth fetching. */
    private fun isOffered(file: DataFile, entry: JSONObject): Boolean {
        val asset = entry.optString("asset", "")
        return entry.optInt("schema", -1) in file.schemas &&
            PLAIN_ASSET.matches(asset) && ".." !in asset &&
            entry.optString("sha256", "").isNotBlank()
    }

    private fun checksumInUse(name: String): String? {
        val downloaded = File(folder, name)
        if (downloaded.isFile) return preferences.getString(CHECKSUM + name, null)
        return try {
            sha256(context.assets.open(name).use { it.readBytes() })
        } catch (error: IOException) {
            null
        }
    }

    private fun partial(file: DataFile) = File(folder, file.name + ".part")

    /** Fetches and checks [file], leaving it beside the one in use; returns its checksum. */
    private fun download(file: DataFile, entry: JSONObject): String {
        val bytes = client.newCall(Request.Builder().url(baseUrl + entry.getString("asset")).build())
            .execute().use { response ->
                if (!response.isSuccessful) throw IOException("Download answered ${response.code}")
                val body = response.body ?: throw IOException("Empty download")
                GZIPInputStream(body.byteStream()).use { gz -> readLimited(gz) }
            }
        val actual = sha256(bytes)
        if (!entry.getString("sha256").equals(actual, ignoreCase = true)) {
            throw IOException("${file.name} does not match its published checksum")
        }
        // Parse before keeping it: a copy the app cannot read would only be thrown away at the next start.
        file.validate(context, bytes.toString(Charsets.UTF_8))
        folder.mkdirs()
        val part = partial(file)
        try {
            part.writeBytes(bytes)
        } catch (error: Throwable) {
            part.delete()
            throw error
        }
        return actual
    }

    private fun replaceSet(entries: List<Pair<DataFile, String>>) {
        val backups = ArrayList<Pair<File, File>>()
        val installed = ArrayList<File>()
        try {
            for ((file, _) in entries) {
                val target = File(folder, file.name)
                if (target.exists()) {
                    val backup = File(folder, file.name + ".bak")
                    backup.delete()
                    if (!target.renameTo(backup)) throw IOException("Could not back up ${file.name}")
                    backups.add(backup to target)
                }
            }
            for ((file, _) in entries) {
                val target = File(folder, file.name)
                val part = partial(file)
                if (!part.renameTo(target)) throw IOException("Could not keep ${file.name}")
                installed.add(target)
            }
            val editor = preferences.edit()
            for ((file, checksum) in entries) editor.putString(CHECKSUM + file.name, checksum)
            editor.apply()
            backups.forEach { (backup, _) -> backup.delete() }
        } catch (error: Throwable) {
            installed.forEach { it.delete() }
            backups.forEach { (backup, target) -> if (!target.exists()) backup.renameTo(target) }
            entries.forEach { (file, _) -> partial(file).delete() }
            throw error
        }
    }

    private fun fetchText(url: String): String =
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Data feed answered ${response.code}")
            response.body?.string().orEmpty()
        }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > MAX_BYTES) throw IOException("Download is larger than any timetable")
        }
        return out.toByteArray()
    }

    companion object {
        private const val STORE = "data_updates"
        private const val LAST_CHECK = "last_check"
        private const val CHECKSUM = "sha256_"
        private const val GENERATED = "generated"
        private const val MANIFEST = "manifest.json"
        private const val MAX_BYTES = 64 * 1024 * 1024
        private const val CHECK_INTERVAL_MILLIS = 12 * 60 * 60 * 1000L
        private const val RETRY_MILLIS = 60 * 60 * 1000L
        private const val BUS_SET = "bus"
        private val PLAIN_ASSET = Regex("^[A-Za-z0-9._-]+$")
        // A check the rider asks for can meet one already under way, writing the same files.
        private val oneAtATime = Mutex()
        const val BASE_URL = "https://github.com/nadimsbaihi/Torino-Bus-Radar/releases/download/data/"

        val FILES = listOf(
            DataFile(TransitIndex.ASSET, TransitIndex.SCHEMA..TransitIndex.SCHEMA, BUS_SET) { context, json ->
                TransitIndex.parse(context, json)
            }
        ) + TrainIndex.ASSETS.map { name ->
            DataFile(name, TrainIndex.SCHEMAS) { _, json -> TrainIndex.parse(json) }
        } + DataFile(BusTimetable.ASSET, BusTimetable.SCHEMA..BusTimetable.SCHEMA, BUS_SET) { _, json -> BusTimetable.parse(json) }

        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(10))
            .readTimeout(Duration.ofSeconds(30))
            .build()

        /** Drops a downloaded copy, so the bundled one is used until the next successful update. */
        fun forget(context: Context, name: String) {
            File(DataFiles.folder(context), name).delete()
            context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().remove(CHECKSUM + name).apply()
        }

        /** Drops [name] and every other file sharing its [DataFile.set], keeping paired indexes together. */
        fun forgetSet(context: Context, name: String) {
            val group = FILES.firstOrNull { it.name == name }?.set
            val names = if (group == null) listOf(name) else FILES.filter { it.set == group }.map { it.name }
            names.forEach {
                forget(context, it)
                DataFiles.forgetSource(it)
            }
        }

        /** An app update brings timetables of its own; downloaded ones from before it are dropped. */
        fun dropIfAppChanged(context: Context, versionCode: Int) {
            val preferences = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            if (preferences.getInt("app_version", -1) != versionCode) {
                DataFiles.folder(context).deleteRecursively()
                preferences.edit().clear().apply()
            }
            preferences.edit().putInt("app_version", versionCode).apply()
        }

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
    }
}
