package it.mato.livebus

import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class DataUpdatesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val base = "https://data.example/"
    private val served = HashMap<String, ByteArray>()

    @Before fun clean() {
        DataFiles.folder(context).deleteRecursively()
        context.getSharedPreferences("data_updates", Context.MODE_PRIVATE).edit().clear().commit()
        served.clear()
    }

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
    }.toByteArray()

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val request = chain.request()
        val body = served[request.url.toString().removePrefix(base)]
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (body == null) 404 else 200).message("canned")
            .body((body ?: ByteArray(0)).toResponseBody("application/octet-stream".toMediaType())).build()
    }).build()

    private fun publish(name: String, json: String, schema: Int, checksum: String = sha(json.toByteArray())) {
        served["$name.gz"] = gzip(json.toByteArray())
        val manifest = JSONObject(served["manifest.json"]?.toString(Charsets.UTF_8) ?: """{"generated":"2026-11-16T11:03:12Z","files":{}}""")
        manifest.getJSONObject("files").put(name, JSONObject()
            .put("asset", "$name.gz").put("sha256", checksum).put("schema", schema))
        served["manifest.json"] = manifest.toString().toByteArray()
    }

    private fun updates(validate: (Context, String) -> Unit = { _, json -> JSONObject(json) }) =
        DataUpdates(context, client, base, listOf(DataFile("transit_index.json", 6..6, validate = validate)))

    @Test fun aNewerPublishedFileIsDownloadedAndKept() = runBlocking {
        publish("transit_index.json", """{"version":6,"patterns":["new"]}""", 6)
        assertEquals(listOf("transit_index.json"), updates().update())
        assertTrue(File(DataFiles.folder(context), "transit_index.json").readText().contains("new"))
        // The same file again is not downloaded twice.
        assertEquals(emptyList<String>(), updates().update())
    }

    @Test fun aFileThatDoesNotMatchItsChecksumIsRejected() = runBlocking {
        publish("transit_index.json", """{"version":6,"patterns":["new"]}""", 6, checksum = "0".repeat(64))
        assertEquals(emptyList<String>(), updates().update())
        assertFalse(File(DataFiles.folder(context), "transit_index.json").exists())
    }

    @Test fun filesThatNameEachOtherAreReplacedTogetherOrNotAtAll() = runBlocking {
        fun pair() = DataUpdates(context, client, base, listOf("transit_index.json", "bus_times.json").map { name ->
            DataFile(name, 1..6, "bus") { _, json -> JSONObject(json) }
        })
        publish("transit_index.json", """{"version":6,"patterns":["new"]}""", 6)
        publish("bus_times.json", """{"version":1,"patterns":{"new":[]}}""", 1, checksum = "0".repeat(64))
        assertEquals(emptyList<String>(), pair().update())
        assertEquals(emptyList<String>(), DataFiles.folder(context).list().orEmpty().toList())

        publish("bus_times.json", """{"version":1,"patterns":{"new":[]}}""", 1)
        assertEquals(setOf("transit_index.json", "bus_times.json"), pair().update().toSet())
        assertTrue(File(DataFiles.folder(context), "bus_times.json").readText().contains("new"))
    }

    @Test fun aFileThatCannotBeParsedIsRejected() = runBlocking {
        publish("transit_index.json", """{"version":6,"patterns":["new"]}""", 6)
        val failing = updates { _, _ -> throw IllegalArgumentException("unusable") }
        assertEquals(emptyList<String>(), failing.update())
        assertFalse(File(DataFiles.folder(context), "transit_index.json").exists())
    }

    @Test fun aLayoutThisAppDoesNotReadIsNotDownloaded() = runBlocking {
        publish("transit_index.json", """{"version":7,"patterns":["new"]}""", 7)
        assertEquals(emptyList<String>(), updates().update())
    }

    @Test fun aBundledFileEqualToThePublishedOneIsNotDownloaded() = runBlocking {
        val bundled = context.assets.open("gtt_metro_index.json").use { it.readBytes() }
        served["gtt_metro_index.json.gz"] = gzip(bundled)
        served["manifest.json"] = """{"files":{"gtt_metro_index.json":{"asset":"gtt_metro_index.json.gz",
            "sha256":"${sha(bundled)}","schema":2}}}""".toByteArray()
        val updates = DataUpdates(context, client, base, listOf(DataFile("gtt_metro_index.json", 1..2) { _, _ -> }))
        assertEquals(emptyList<String>(), updates.update())
    }

    @Test fun aDamagedDownloadFallsBackToTheBundledTimetable() {
        val folder = DataFiles.folder(context).also { it.mkdirs() }
        File(folder, "gtt_metro_index.json").writeText("not json")
        val trips = DataFiles.load(context, "gtt_metro_index.json") { TrainIndex.parse(it) }
        assertTrue(trips.isNotEmpty())
        assertFalse("the damaged copy is dropped", File(folder, "gtt_metro_index.json").exists())
    }

    @Test fun aGoodDownloadIsReadInPlaceOfTheBundledOne() {
        val folder = DataFiles.folder(context).also { it.mkdirs() }
        File(folder, "x.json").writeText("downloaded")
        assertEquals("downloaded", DataFiles.load(context, "x.json") { it })
    }

    @Test fun anAppUpdateDropsTimetablesDownloadedBeforeIt() {
        DataUpdates.dropIfAppChanged(context, 1)
        val folder = DataFiles.folder(context).also { it.mkdirs() }
        File(folder, "transit_index.json").writeText("old")
        DataUpdates.dropIfAppChanged(context, 1)
        assertTrue(File(folder, "transit_index.json").exists())
        DataUpdates.dropIfAppChanged(context, 2)
        assertFalse(File(folder, "transit_index.json").exists())
    }

    @Test fun theBuildDateOfDownloadedTimetablesIsRemembered() = runBlocking {
        publish("transit_index.json", """{"version":6,"patterns":["new"]}""", 6)
        assertNull(updates().generated())
        updates().update()
        assertEquals("2026-11-16T11:03:12Z", updates().generated())
    }

    @Test fun downloadsAreReportedInUseOnlyWhenThereAreSome() {
        assertFalse(DataFiles.usingDownloads(context, listOf("unseen.json")))
        File(DataFiles.folder(context).also { it.mkdirs() }, "unseen.json").writeText("{}")
        assertTrue(DataFiles.usingDownloads(context, listOf("unseen.json")))
    }

    @Test fun reloadingTimetablesSwapsInFreshIndexes() {
        val app = context as MatoApplication
        val transit = app.transitIndex
        val trains = app.trainIndex
        app.reloadTimetables()
        assertNotSame(transit, app.transitIndex)
        assertNotSame(trains, app.trainIndex)
        assertTrue(app.transitIndex.patterns.isNotEmpty())
    }

    @Test fun missingOrUnsupportedPartnerInASetRejectsWholeSet() = runBlocking {
        fun pair() = DataUpdates(context, client, base, listOf("transit_index.json", "bus_times.json").map { name ->
            DataFile(name, if (name == "transit_index.json") 6..6 else 1..1, "bus") { _, json -> JSONObject(json) }
        })
        publish("transit_index.json", """{"version":6,"patterns":["new"]}""", 6)
        publish("bus_times.json", """{"version":2,"patterns":{"new":[]}}""", 2)
        assertEquals(emptyList<String>(), pair().update())
        assertEquals(emptyList<String>(), DataFiles.folder(context).list().orEmpty().toList())
    }

    @Test fun pathTraversalAssetIsRejected() = runBlocking {
        val json = """{"version":6,"patterns":["new"]}"""
        served["../evil.gz"] = gzip(json.toByteArray())
        served["manifest.json"] = """{"files":{"transit_index.json":{"asset":"../evil.gz","sha256":"${sha(json.toByteArray())}","schema":6}}}""".toByteArray()
        assertEquals(emptyList<String>(), updates().update())
        assertFalse(File(DataFiles.folder(context), "transit_index.json").exists())
    }

    @Test fun corruptFileInBusSetForgetsItsPartnerToo() {
        val folder = DataFiles.folder(context).also { it.mkdirs() }
        File(folder, "transit_index.json").writeText("not json")
        File(folder, "bus_times.json").writeText("""{"version":1,"patterns":{}}""")
        val loaded = DataFiles.load(context, "transit_index.json") { TransitIndex.parse(context, it) }
        assertTrue(loaded.patterns.isNotEmpty())
        assertFalse(File(folder, "transit_index.json").exists())
        assertFalse(File(folder, "bus_times.json").exists())
    }

    @Test fun preVersionTrackingDownloadsAreDroppedOnFirstCheck() {
        val folder = DataFiles.folder(context).also { it.mkdirs() }
        File(folder, "transit_index.json").writeText("old")
        DataUpdates.dropIfAppChanged(context, 5)
        assertFalse(File(folder, "transit_index.json").exists())
    }
}
