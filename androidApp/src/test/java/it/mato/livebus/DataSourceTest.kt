package it.mato.livebus

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class DataSourceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val store get() = context.getSharedPreferences("data_source", 0)

    @After fun reset() = DataSource.save(context, emptyMap(), BuildConfig.MATO_LIVE_DEFAULT)

    @Test fun onlyAnAddressTheAppCanReachIsAccepted() {
        assertTrue(DataSource.isValid(" https://example.org/feed "))
        // The app makes no unencrypted connections.
        assertFalse(DataSource.isValid("http://example.org/feed"))
        assertFalse(DataSource.isValid("example.org"))
    }

    @Test fun aFeedOfTheRidersOwnIsKeptAndABlankOneIsGttsAgain() {
        DataSource.save(context, mapOf(DataSource.Feed.ALERTS to "https://example.org/a"), DataSource.matoLive())
        DataSource.init(context)
        assertEquals("https://example.org/a", DataSource.url(DataSource.Feed.ALERTS))
        assertEquals(DataSource.DEFAULT_POSITIONS, DataSource.url(DataSource.Feed.POSITIONS))
        DataSource.save(context, mapOf(DataSource.Feed.ALERTS to ""), DataSource.matoLive())
        assertFalse(DataSource.hasCustomUrls())
        assertEquals(DataSource.DEFAULT_ALERTS, DataSource.url(DataSource.Feed.ALERTS))
    }

    @Test fun onlyAChoiceThatDiffersFromTheApksOwnIsRemembered() {
        DataSource.save(context, emptyMap(), !BuildConfig.MATO_LIVE_DEFAULT)
        assertTrue(store.contains("mato_live"))
        // The other APK, installed over this one, must bring its own default.
        DataSource.save(context, emptyMap(), BuildConfig.MATO_LIVE_DEFAULT)
        assertFalse(store.contains("mato_live"))
    }
}
