package it.mato.livebus

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * How long buses really stand at the end of the line, learned from the ones seen arriving and leaving.
 *
 * Waits are kept by the run that sets off after them. A few are not trusted on their own: they pull
 * the timetable's wait their way, the more of them the further. What the same bus did there earlier
 * today counts for more, as it is likely the same driver.
 */
class TerminusWaits {
    private class Wait(val patternId: String, val vehicleId: String, val seconds: Int, val atSeconds: Long)

    private val waits = HashMap<String, ArrayDeque<Wait>>()

    /** Bumped on every sample, so a caller can tell whether there is anything new to save. */
    @get:Synchronized
    var revision = 0
        private set

    /** Seconds bus [vehicleId] is likely to stand before starting [patternId], where the timetable says [timetable]. */
    @Synchronized
    fun wait(patternId: String, vehicleId: String, timetable: Int, nowSeconds: Long): Int {
        val seen = waits[patternId].orEmpty().filter { nowSeconds - it.atSeconds < KEPT_SECONDS }
        if (seen.isEmpty()) return timetable
        var sum = TIMETABLE_WEIGHT * timetable
        var weight = TIMETABLE_WEIGHT
        for (wait in seen) {
            val fresh = 0.5.pow((nowSeconds - wait.atSeconds).coerceAtLeast(0) / HALF_LIFE_SECONDS)
            sum += fresh * wait.seconds
            weight += fresh
        }
        val line = sum / weight
        val own = seen.filter { it.vehicleId == vehicleId && nowSeconds - it.atSeconds < TODAY_SECONDS }
        return ((own.sumOf { it.seconds } + LINE_WEIGHT * line) / (own.size + LINE_WEIGHT)).roundToInt()
    }

    @Synchronized
    fun observe(patternId: String, vehicleId: String, seconds: Long, atSeconds: Long) {
        // Longer than this is a break or a bus taken off the road, which says nothing about the next one.
        if (seconds < 0 || seconds > LONGEST_WAIT_SECONDS) return
        val kept = waits.getOrPut(patternId) { ArrayDeque() }
        // The phone and the computer watching all day can both have seen one wait.
        if (kept.any { it.vehicleId == vehicleId && abs(it.atSeconds - atSeconds) < SAME_WAIT_SECONDS }) return
        kept.addLast(Wait(patternId, vehicleId, seconds.toInt(), atSeconds))
        while (kept.size > KEPT_PER_PATTERN) kept.remove(kept.minBy { it.atSeconds })
        revision++
    }

    @Synchronized
    fun serialize(nowSeconds: Long): String = buildString {
        append(FORMAT).append('\n')
        waits.values.flatten().filter { nowSeconds - it.atSeconds < KEPT_SECONDS }.forEach {
            append(it.patternId).append('\t').append(it.vehicleId).append('\t').append(it.seconds)
                .append('\t').append(it.atSeconds).append('\n')
        }
    }

    /** Adds what [serialize] wrote; anything unreadable is skipped. */
    @Synchronized
    fun restore(text: String) {
        val lines = text.lineSequence().iterator()
        if (!lines.hasNext() || lines.next() != FORMAT) return
        for (line in lines) {
            val parts = line.split('\t')
            if (parts.size != 4) continue
            observe(parts[0], parts[1], parts[2].toLongOrNull() ?: continue, parts[3].toLongOrNull() ?: continue)
        }
    }

    private companion object {
        const val FORMAT = "terminus-waits-1"
        const val SAME_WAIT_SECONDS = 300L
        const val LONGEST_WAIT_SECONDS = 30 * 60L
        const val KEPT_SECONDS = 14 * 86_400L
        const val HALF_LIFE_SECONDS = 7 * 86_400.0
        const val TODAY_SECONDS = 12 * 3_600L
        const val KEPT_PER_PATTERN = 20
        // Waits seen at a terminus before they count as much as the timetable; and, for one bus's own, as the line's.
        const val TIMETABLE_WEIGHT = 3.0
        const val LINE_WEIGHT = 2.0
    }
}

/**
 * The learned waits of this process, kept like the learned speeds: one small private file. What a
 * computer running tools/collect_terminus_waits.py saw, published beside the timetables, is added to it.
 */
object TerminusWaitStore {
    private const val FILE = "terminus_waits.txt"
    private const val PUBLISHED = DataUpdates.BASE_URL + "$FILE.gz"
    private const val LAST_CHECK = "last_check"
    private const val CHECK_INTERVAL_MILLIS = 6 * 60 * 60 * 1000L
    private const val MAX_BYTES = 4 * 1024 * 1024
    private var shared: TerminusWaits? = null
    private var savedRevision = 0

    @Synchronized
    fun shared(context: Context): TerminusWaits {
        shared?.let { return it }
        val waits = TerminusWaits()
        runCatching { File(context.applicationContext.filesDir, FILE).takeIf { it.exists() }?.readText() }
            .getOrNull()?.let(waits::restore)
        savedRevision = waits.revision
        shared = waits
        return waits
    }

    /** Takes in the newest published waits, a few times a day; without them the app just knows less. */
    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) {
        if (System.getProperty(GttRepository.OFFLINE_PROPERTY) == "true") return@withContext
        val preferences = context.getSharedPreferences("terminus_waits", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - preferences.getLong(LAST_CHECK, 0) < CHECK_INTERVAL_MILLIS) return@withContext
        runCatching {
            OkHttpClient().newCall(Request.Builder().url(PUBLISHED).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Terminus waits answered ${response.code}")
                add(context, requireNotNull(response.body).byteStream())
            }
            preferences.edit().putLong(LAST_CHECK, now).apply()
        }.onFailure { Log.w("TerminusWaits", "Could not take the published waits", it) }
        Unit
    }

    /** Adds the gzipped waits in [published] to what is known. */
    internal fun add(context: Context, published: InputStream) {
        val text = ByteArrayOutputStream()
        GZIPInputStream(published).use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                text.write(buffer, 0, read)
                if (text.size() > MAX_BYTES) throw IOException("More waits than there could be")
            }
        }
        shared(context).restore(text.toString("UTF-8"))
        save(context)
    }

    /** Writes the waits if there are new ones: a few an hour at most. */
    @Synchronized
    fun save(context: Context) {
        val waits = shared ?: return
        val revision = waits.revision
        if (revision == savedRevision) return
        val file = File(context.applicationContext.filesDir, FILE)
        val temporary = File(file.parentFile, "$FILE.tmp")
        val saved = runCatching {
            temporary.writeText(waits.serialize(System.currentTimeMillis() / 1000))
            temporary.renameTo(file)
        }.getOrDefault(false)
        if (saved) savedRevision = revision
    }
}
