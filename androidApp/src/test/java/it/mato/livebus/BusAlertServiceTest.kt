package it.mato.livebus

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class BusAlertServiceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() = AlertPreferences.clear(context)

    private fun alert(startedAt: Long = System.currentTimeMillis(), departsAt: Long = 0, arrivesAt: Long = 0) =
        BusAlert("4", "4U", "4:0", "Falchera", "v1", "s1", "Porta Nuova", 45.06, 7.68,
            startedAt = startedAt, departsAt = departsAt, arrivesAt = arrivesAt)

    @Test fun awakeMillisIsBoundedToRemainingAlertWindow() {
        val now = 1_000_000L
        val live = alert(startedAt = now)
        assertEquals(AlertPreferences.MAX_AGE_MILLIS, BusAlertService.awakeMillis(live, now))
        val nearEnd = alert(startedAt = now - AlertPreferences.MAX_AGE_MILLIS + 30_000L)
        assertEquals(30_000L, BusAlertService.awakeMillis(nearEnd, now))
        val farScheduled = alert(startedAt = now, departsAt = now + 5 * 3600_000L, arrivesAt = now + 6 * 3600_000L)
        assertEquals(AlertPreferences.MAX_AGE_MILLIS, BusAlertService.awakeMillis(farScheduled, now))
        val expired = alert(startedAt = now - AlertPreferences.MAX_AGE_MILLIS - 10_000L)
        assertEquals(1L, BusAlertService.awakeMillis(expired, now))
    }

    @Test fun clearIfSameLeavesNewerAlertUntouched() {
        val first = alert(startedAt = System.currentTimeMillis() - 5_000L)
        val second = alert(startedAt = System.currentTimeMillis())
        AlertPreferences.save(context, second)
        AlertPreferences.clearIfSame(context, first.startedAt)
        assertNotNull(AlertPreferences.load(context))
        AlertPreferences.clearIfSame(context, second.startedAt)
        assertNull(AlertPreferences.load(context))
    }

    @Test fun updateArrivesAtExtendsScheduledExpiry() {
        val now = System.currentTimeMillis()
        val train = alert(startedAt = now, departsAt = now + 60_000L, arrivesAt = now + 600_000L)
        AlertPreferences.save(context, train)
        AlertPreferences.updateArrivesAt(context, now + 1_800_000L)
        assertEquals(now + 1_800_000L, AlertPreferences.load(context)!!.arrivesAt)
    }

    @Test fun corruptEnabledPrefsAreClearedOnLoad() {
        context.getSharedPreferences("bus_alert", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true).putLong("startedAt", System.currentTimeMillis()).commit()
        assertNull(AlertPreferences.load(context))
        assertEquals(false, context.getSharedPreferences("bus_alert", Context.MODE_PRIVATE).getBoolean("enabled", false))
    }
}
