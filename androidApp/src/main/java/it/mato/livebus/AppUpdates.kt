package it.mato.livebus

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

/** A published release of the app: its version and the signed APK to install it from. */
data class AppRelease(val version: String, val apkUrl: String, val sha256: String?)

/**
 * The app is published only as GitHub releases, so this looks there for a newer one and downloads its APK.
 * Android itself then asks the rider to install it, and refuses an APK not signed like the installed app.
 */
class AppUpdates(context: Context, private val client: OkHttpClient = defaultClient) {
    private val preferences = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
    private val folder = File(context.cacheDir, FOLDER)

    /** Looking once in a while is enough; a release a few hours old can wait. */
    fun dueForCheck(nowMillis: Long = System.currentTimeMillis()) =
        nowMillis - preferences.getLong(LAST_CHECK, 0) >= CHECK_INTERVAL_MILLIS

    /** The latest release when it is newer than [currentVersion], else null. */
    suspend fun newerRelease(currentVersion: String): AppRelease? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json").build()
        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub answered ${response.code}")
            response.body?.string().orEmpty()
        }
        val parsed = parseLatest(body)
        preferences.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()
        parsed?.takeIf { isNewer(it.version, currentVersion) }
    }

    /** Downloads the release's APK into the cache, reporting whole percents, and checks it arrived intact. */
    suspend fun download(release: AppRelease, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        if (!SAFE_VERSION.matches(release.version)) throw IOException("Invalid release version")
        if (release.apkUrl.toHttpUrlOrNull()?.isHttps != true) throw IOException("Release URL must use HTTPS")
        folder.mkdirs()
        val folderCanonical = folder.canonicalFile
        val apk = File(folder, "Torino-Bus-Radar-${release.version}.apk")
        val partial = File(folder, apk.name + ".part")
        if (apk.canonicalFile.parentFile != folderCanonical || partial.canonicalFile.parentFile != folderCanonical) {
            throw IOException("Invalid release file path")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            client.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Download answered ${response.code}")
                val body = response.body ?: throw IOException("Empty download")
                val total = body.contentLength()
                var done = 0L
                var shown = -1
                body.byteStream().use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            done += read
                            val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                            if (percent != shown) {
                                shown = percent
                                withContext(Dispatchers.Main) { onProgress(percent) }
                            }
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (release.sha256 != null && !release.sha256.equals(actual, ignoreCase = true)) {
                throw IOException("Downloaded APK does not match its published checksum")
            }
            if (!partial.renameTo(apk)) throw IOException("Could not keep the downloaded APK")
            // Only the update being installed is worth keeping.
            folder.listFiles()?.forEach { file -> if (file != apk) file.delete() }
            apk
        } catch (error: Throwable) {
            partial.delete()
            throw error
        }
    }

    /** The update waiting for the rider to allow installs, which Android may close the app for; null forgets it. */
    var awaitingPermission: File?
        get() = preferences.getString(AWAITING, null)?.let(::File)?.takeIf {
            it.exists() && System.currentTimeMillis() - preferences.getLong(AWAITING_SINCE, 0) in 0..AWAITING_MILLIS
        }
        set(apk) = preferences.edit().putString(AWAITING, apk?.path)
            .putLong(AWAITING_SINCE, System.currentTimeMillis()).apply()

    companion object {
        private const val AWAITING = "awaiting_permission"
        private const val AWAITING_SINCE = "awaiting_permission_since"
        // Permission given days later, for something else, must not bring the installer up out of the blue.
        private const val AWAITING_MILLIS = 10 * 60_000L
        const val FOLDER = "updates"
        private const val STORE = "app_updates"
        private const val LAST_CHECK = "last_check"
        private const val CHECK_INTERVAL_MILLIS = 12 * 60 * 60 * 1000L
        private val SAFE_VERSION = Regex("^[0-9][A-Za-z0-9._-]*$")
        private const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/nadimsbaihi/Torino-Bus-Radar/releases/latest"

        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(10))
            .readTimeout(Duration.ofSeconds(30))
            .build()

        /**
         * The release GitHub calls latest, if it is final and carries an APK: that of the variant installed,
         * so an update never changes where the buses come from behind the rider's back.
         */
        fun parseLatest(json: String, mato: Boolean = BuildConfig.MATO_LIVE_DEFAULT): AppRelease? {
            val release = JSONObject(json)
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null
            val version = release.optString("tag_name").removePrefix("v").ifBlank { return null }
            if (!SAFE_VERSION.matches(version)) return null
            val assets = release.optJSONArray("assets") ?: return null
            val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
                .filter { it.optString("name").endsWith(".apk") }
            val (matoApks, standard) = apks.partition { it.optString("name").endsWith("-mato.apk") }
            val apk = (if (mato) matoApks else standard).firstOrNull() ?: return null
            val rawDigest = apk.optString("digest")
            if (rawDigest.isNotBlank() && !rawDigest.startsWith("sha256:")) return null
            val sha256 = rawDigest.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
            val apkUrl = apk.optString("browser_download_url")
            if (apkUrl.toHttpUrlOrNull()?.isHttps != true) return null
            return AppRelease(version, apkUrl, sha256)
        }

        /** Compares dotted versions number by number, so 0.10.0 is newer than 0.9.3. */
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(version: String) = version.substringBefore('-').split('.')
                .map { part -> part.takeWhile(Char::isDigit).toLongOrNull() ?: 0L }
            val a = parts(candidate)
            val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val cmp = a.getOrElse(i) { 0L }.compareTo(b.getOrElse(i) { 0L })
                if (cmp != 0) return cmp > 0
            }
            return false
        }
    }
}
