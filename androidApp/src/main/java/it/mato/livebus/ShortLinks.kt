package it.mato.livebus

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.Duration
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shortened map links, which say nothing until their maker is asked where they lead. That is only done
 * when the rider agrees, and no page is ever opened: the address the link points to holds the place.
 */
internal object ShortLinks {
    private const val MOST_HOPS = 4
    private val LINK = Regex("""\bhttps?://\S+""", RegexOption.IGNORE_CASE)

    // Looked at, never followed: past the shortener come the pages of a map site.
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(Duration.ofSeconds(8)).readTimeout(Duration.ofSeconds(8))
            .callTimeout(Duration.ofSeconds(15)).build()
    }

    fun find(text: String): String? = LINK.findAll(text).map { SharedText.tidy(it.value) }
        .firstOrNull { link -> link.toHttpUrlOrNull()?.let(::isShort) == true }

    /** Who will be asked, for the rider to agree to. */
    fun owner(link: String): String = link.toHttpUrlOrNull()?.let(::ownerOf) ?: "OpenStreetMap"

    private fun ownerOf(url: HttpUrl) = when (url.host) {
        "goo.gl", "maps.app.goo.gl" -> "Google"
        "osm.org", "www.openstreetmap.org", "openstreetmap.org" -> "OpenStreetMap"
        else -> null
    }

    private fun isShort(url: HttpUrl) = url.port == HttpUrl.defaultPort(url.scheme) &&
        url.username.isEmpty() && url.password.isEmpty() && when (url.host) {
            "maps.app.goo.gl" -> true
            "goo.gl" -> url.pathSegments.firstOrNull() == "maps"
            else -> ownerOf(url) != null && url.pathSegments.firstOrNull() == "go"
        }

    /** Where [url] redirects to; its page is never read. */
    private suspend fun next(url: HttpUrl, http: OkHttpClient): HttpUrl? {
        for (request in listOf(Request.Builder().url(url).head(), Request.Builder().url(url).get())) {
            val response = suspendCancellableCoroutine<Response> { continuation ->
                val call = http.newCall(request.build())
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (continuation.isActive) continuation.resume(response) else response.close()
                    }
                })
            }
            response.use {
                if (it.code == 429 || it.code >= 500) throw IOException("Link answered ${it.code}")
                if (it.isRedirect) {
                    it.header("Location")?.let { location -> return url.resolve(location) }
                }
                // Some servers answer only the usual kind of request.
                if (it.code != 405 && it.code != 501) return null
            }
        }
        return null
    }

    /** The place [link] leads to, or null when that says no place the app can read. */
    suspend fun resolve(link: String, http: OkHttpClient = client): SharedTarget? = withContext(Dispatchers.IO) {
        var url = link.toHttpUrlOrNull()?.takeIf(::isShort)
        val visited = HashSet<String>()
        repeat(MOST_HOPS) {
            val asked = url?.newBuilder()?.scheme("https")?.build() ?: return@withContext null
            if (!visited.add(asked.toString())) return@withContext null
            val next = next(asked, http) ?: return@withContext null
            when (val target = SharedText.parse(next.toString())) {
                is SharedTarget.Point, is SharedTarget.Search -> return@withContext target
                // Another company has not been agreed to.
                else -> url = next.takeIf { isShort(it) && ownerOf(it) == ownerOf(asked) }
            }
        }
        null
    }
}
