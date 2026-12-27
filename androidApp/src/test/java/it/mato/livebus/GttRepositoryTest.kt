package it.mato.livebus

import android.app.Application
import com.google.transit.realtime.GtfsRealtime
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class GttRepositoryTest {
    @Before fun useGttOnly() {
        DataSource.save(RuntimeEnvironment.getApplication(), emptyMap(), matoLive = false)
    }

    @Test fun concurrentSearchAndRefreshShareOneDownload() = runBlocking {
        val calls = AtomicInteger()
        val repository = repository(calls)
        val results = List(10) { async { repository.vehicles() } }.awaitAll()
        assertEquals(1, calls.get())
        results.forEach { assertEquals(listOf("fresh", "delayed", "header"), it.map { vehicle -> vehicle.id }) }
    }

    @Test fun bothLiveFeedsMergeWithTheWebsiteFirst() {
        fun bus(id: String, at: Long, lat: Double, trip: String? = null, label: String? = null) =
            LiveVehicle(id, "15U", trip, lat, 7.6, null, at, label)
        val merged = GttRepository.mergePositions(
            mato = listOf(bus("1", 100, 45.01), bus("2", 100, 45.02)),
            gtt = listOf(bus("1", 90, 45.11, trip = "T1U", label = "1"), bus("2", 120, 45.12), bus("3", 90, 45.13)))
        assertEquals(listOf("1", "2", "3"), merged.map { it.id })
        // The website's place, the trip only GTT knew.
        assertEquals(45.01, merged[0].latitude, 0.0)
        assertEquals("T1U", merged[0].tripId)
        // GTT saw bus 2 later than the website did.
        assertEquals(45.12, merged[1].latitude, 0.0)
    }

    @Test fun aVehicleWithoutAGpsFixIsNotABus() = runBlocking {
        val ids = repository(AtomicInteger()).vehicles().map { it.id }
        assertFalse("nofix" in ids)
        assertTrue("fresh" in ids)
    }

    @Test fun failedRefreshDoesNotReturnExpiredCache() = runBlocking {
        val calls = AtomicInteger()
        val repository = repository(calls, failAfterFirst = true)
        repository.vehicles()
        val cached = GttRepository::class.java.getDeclaredField("cachedVehicles").apply { isAccessible = true }.get(repository)
        cached.javaClass.getDeclaredField("atMillis").apply { isAccessible = true }.setLong(cached, -30_000)
        try {
            repository.vehicles()
            fail("An expired cache must not hide a failed refresh")
        } catch (_: IOException) { }
        assertEquals(2, calls.get())
    }

    @Test fun manualRetryBypassesRecentCache() = runBlocking {
        val calls = AtomicInteger()
        val repository = repository(calls)
        repository.vehicles()
        repository.vehicles()
        assertEquals(1, calls.get())

        repository.vehicles(forceRefresh = true)
        assertEquals(2, calls.get())
    }

    @Test fun aBusWithNoTripGetsTheTripsTheUpdatesNameForIt() = runBlocking {
        val repository = repository(AtomicInteger(), tripUpdates = GtfsRealtime.FeedMessage.newBuilder()
            .setHeader(GtfsRealtime.FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0"))
            .addEntity(GtfsRealtime.FeedEntity.newBuilder().setId("u").setTripUpdate(
                GtfsRealtime.TripUpdate.newBuilder()
                    .setTrip(GtfsRealtime.TripDescriptor.newBuilder().setTripId("28375713U"))
                    .setVehicle(GtfsRealtime.VehicleDescriptor.newBuilder().setId("fresh"))))
            .build())
        assertEquals(listOf("28375713U"), repository.vehicles().single { it.id == "fresh" }.tripHints)
    }

    @Test fun positionsStillComeWhenTheTripUpdatesFail() = runBlocking {
        val repository = repository(AtomicInteger(), failTripUpdates = true)
        assertTrue(repository.vehicles().any { it.id == "fresh" })
    }

    @Test fun mergePositionsDropsMatoTripFieldsWhenGttIsNewerAndMatoHasNoTripId() {
        val mato = LiveVehicle("9633U", "2U", null, 45.01, 7.66, null, 100, directionId = "1", nextStopCode = "159")
        val gtt = LiveVehicle("9633U", "4U", "T9U", 45.02, 7.67, null, 120)
        val merged = GttRepository.mergePositions(listOf(mato), listOf(gtt)).single()
        assertEquals("T9U", merged.tripId)
        assertNull(merged.directionId)
        assertNull(merged.nextStopCode)
    }

    @Test fun unplacedKeepsFreshTripWhenVehicleAlsoHasStaleEarlierTrip() {
        val now = System.currentTimeMillis() / 1000
        val feed = GtfsRealtime.FeedMessage.newBuilder()
            .setHeader(GtfsRealtime.FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0").setTimestamp(now))
            .addEntity(GtfsRealtime.FeedEntity.newBuilder().setId("old").setTripUpdate(
                GtfsRealtime.TripUpdate.newBuilder()
                    .setTimestamp(now - 600)
                    .setTrip(GtfsRealtime.TripDescriptor.newBuilder().setTripId("oldTrip").setRouteId("4U")
                        .setStartDate("20261225").setStartTime("08:00:00"))
                    .setVehicle(GtfsRealtime.VehicleDescriptor.newBuilder().setId("bus1"))
                    .addStopTimeUpdate(GtfsRealtime.TripUpdate.StopTimeUpdate.newBuilder().setStopSequence(3))))
            .addEntity(GtfsRealtime.FeedEntity.newBuilder().setId("new").setTripUpdate(
                GtfsRealtime.TripUpdate.newBuilder()
                    .setTimestamp(now - 20)
                    .setTrip(GtfsRealtime.TripDescriptor.newBuilder().setTripId("newTrip").setRouteId("4U")
                        .setStartDate("20261225").setStartTime("09:00:00"))
                    .setVehicle(GtfsRealtime.VehicleDescriptor.newBuilder().setId("bus1"))
                    .addStopTimeUpdate(GtfsRealtime.TripUpdate.StopTimeUpdate.newBuilder().setStopSequence(4))))
            .build()
        val unplaced = GttRepository.unplaced(feed, emptySet(), now)
        assertEquals(listOf("newTrip"), unplaced.map { it.tripId })
    }

    private fun repository(
        calls: AtomicInteger,
        failAfterFirst: Boolean = false,
        tripUpdates: GtfsRealtime.FeedMessage? = null,
        failTripUpdates: Boolean = false
    ): GttRepository {
        val now = System.currentTimeMillis() / 1000
        val feed = GtfsRealtime.FeedMessage.newBuilder().setHeader(
            GtfsRealtime.FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0").setTimestamp(now)
        )
        for ((id, timestamp) in listOf("fresh" to now, "delayed" to now - 240, "stale" to now - 301, "future" to now + 60,
            "header" to null, "nofix" to now)) {
            val fix = if (id == "nofix") 0f else 45f
            val vehicle = GtfsRealtime.VehiclePosition.newBuilder().setPosition(
                GtfsRealtime.Position.newBuilder().setLatitude(fix).setLongitude(if (id == "nofix") 0f else 7f)
            )
            if (timestamp != null) vehicle.setTimestamp(timestamp)
            feed.addEntity(GtfsRealtime.FeedEntity.newBuilder().setId(id).setVehicle(vehicle))
        }
        val bytes = feed.build().toByteArray()
        // Trip updates come with every refresh; only the positions are counted here.
        val updateBytes = (tripUpdates ?: GtfsRealtime.FeedMessage.newBuilder().setHeader(
            GtfsRealtime.FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0")).build()).toByteArray()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val forUpdates = "trip_update" in chain.request().url.encodedPath
            if (forUpdates && failTripUpdates) throw IOException("Trip updates unavailable")
            if (!forUpdates && calls.incrementAndGet() > 1 && failAfterFirst) throw IOException("Feed unavailable")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body((if (forUpdates) updateBytes else bytes).toResponseBody()).build()
        }.build()
        return GttRepository().also {
            GttRepository::class.java.getDeclaredField("client").apply {
                isAccessible = true
                set(it, client)
            }
        }
    }
}
