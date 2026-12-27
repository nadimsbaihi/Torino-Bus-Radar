package it.mato.livebus

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class ShortLinksTest {
    private val asked = mutableListOf<String>()

    /** Answers each address with a redirect to the one beside it, and 404 to any other. */
    private fun redirecting(vararg hops: Pair<String, String>) = OkHttpClient.Builder().followRedirects(false)
        .addInterceptor(Interceptor { chain ->
            val url = chain.request().url.toString().also { asked.add(it) }
            val target = hops.toMap()[url]
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("canned")
                .code(if (target == null) 404 else 302).apply { target?.let { header("Location", it) } }
                .body("".toResponseBody()).build()
        }).build()

    private val place = "https://www.google.com/maps/place/Museo+Egizio/@45.0600,7.6800,17z/data=!3d45.0676!4d7.6824"

    @Test fun theAddressItPointsToIsReadAndNeverOpened() {
        val http = redirecting("https://maps.app.goo.gl/abc" to place)
        // Asked over https even when the link was written without.
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Museo Egizio"),
            runBlocking { ShortLinks.resolve("http://maps.app.goo.gl/abc", http) })
        assertEquals(listOf("https://maps.app.goo.gl/abc"), asked)
    }

    @Test fun oneShortLinkMayLeadToAnother() {
        val http = redirecting("https://osm.org/go/xyz" to "https://www.openstreetmap.org/go/xyz",
            "https://www.openstreetmap.org/go/xyz" to "/?mlat=45.0676&mlon=7.6824#map=17/45.0676/7.6824")
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null),
            runBlocking { ShortLinks.resolve("https://osm.org/go/xyz", http) })
    }

    @Test fun nobodyButTheShortenerIsAsked() {
        val http = redirecting("https://maps.app.goo.gl/abc" to "https://elsewhere.example/page",
            "https://maps.app.goo.gl/loop" to "https://maps.app.goo.gl/loop")
        runBlocking {
            assertNull(ShortLinks.resolve("https://maps.app.goo.gl/abc", http))
            assertNull(ShortLinks.resolve("https://maps.app.goo.gl/gone", http))
            assertNull(ShortLinks.resolve("https://elsewhere.example/page", http))
            assertEquals(listOf("https://maps.app.goo.gl/abc", "https://maps.app.goo.gl/gone"), asked)
            assertNull(ShortLinks.resolve("https://maps.app.goo.gl/loop", http))
        }
        assertEquals(3, asked.size)
    }

    @Test fun beingOfflineIsNotTheSameAsALinkToNowhere() {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { throw IOException("offline") }).build()
        assertThrows(IOException::class.java) { runBlocking { ShortLinks.resolve("https://maps.app.goo.gl/abc", http) } }
    }

    @Test fun onlyLinksThatHideAPlaceCount() {
        assertEquals("https://maps.app.goo.gl/abc", ShortLinks.find("Ci vediamo qui: https://maps.app.goo.gl/abc."))
        assertEquals("https://goo.gl/maps/abc", ShortLinks.find("https://goo.gl/maps/abc"))
        assertNull(ShortLinks.find("https://goo.gl/forms/abc"))
        assertNull(ShortLinks.find("https://maps.app.goo.gl.example/abc"))
        assertEquals("Google", ShortLinks.owner("https://maps.app.goo.gl/abc"))
        assertEquals("OpenStreetMap", ShortLinks.owner("https://osm.org/go/xyz"))
    }

    /** A server that answers HEAD with [headCode], and GET with a redirect. */
    private fun answering(headCode: Int) = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val head = chain.request().method == "HEAD"
        asked.add(chain.request().method)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("canned")
            .code(if (head) headCode else 302).apply { if (!head) header("Location", place) }.body("".toResponseBody()).build()
    }).build()

    @Test fun aServerThatRefusesHeadIsAskedTheUsualWay() {
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Museo Egizio"),
            runBlocking { ShortLinks.resolve("https://maps.app.goo.gl/abc", answering(405)) })
        assertEquals(listOf("HEAD", "GET"), asked)
        // Too many questions is a reason to try again later, not a link to nowhere.
        assertThrows(IOException::class.java) { runBlocking { ShortLinks.resolve("https://maps.app.goo.gl/abc", answering(429)) } }
    }

    @Test fun onlyTheCompanyAgreedToIsAsked() {
        val http = redirecting("https://maps.app.goo.gl/abc" to "https://osm.org/go/xyz", "https://osm.org/go/xyz" to place)
        assertNull(runBlocking { ShortLinks.resolve("https://maps.app.goo.gl/abc", http) })
        assertEquals(listOf("https://maps.app.goo.gl/abc"), asked)
        assertNull(ShortLinks.find("https://maps.app.goo.gl:8443/abc"))
        assertNull(ShortLinks.find("https://someone@maps.app.goo.gl/abc"))
    }

    @Test fun nonRedirectLocationHeaderIsIgnored() {
        val http = OkHttpClient.Builder().followRedirects(false)
            .addInterceptor(Interceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK")
                    .code(200).header("Location", place).body("".toResponseBody()).build()
            }).build()
        assertNull(runBlocking { ShortLinks.resolve("https://maps.app.goo.gl/abc", http) })
    }
}
