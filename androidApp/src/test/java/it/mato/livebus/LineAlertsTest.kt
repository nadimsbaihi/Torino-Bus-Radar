package it.mato.livebus

import com.google.transit.realtime.GtfsRealtime
import org.junit.Assert.assertEquals
import org.junit.Test

class LineAlertsTest {
    private val now = 1_760_454_000L + 86_400L * 400

    private fun alert(header: String, route: String, start: Long?, end: Long?) =
        GtfsRealtime.FeedEntity.newBuilder().setId(header).setAlert(GtfsRealtime.Alert.newBuilder()
            .addInformedEntity(GtfsRealtime.EntitySelector.newBuilder().setRouteId(route))
            .addActivePeriod(GtfsRealtime.TimeRange.newBuilder().apply {
                start?.let(::setStart)
                end?.let(::setEnd)
            })
            .setHeaderText(GtfsRealtime.TranslatedString.newBuilder().addTranslation(
                GtfsRealtime.TranslatedString.Translation.newBuilder().setText(header).setLanguage("it"))))
            .build()

    private fun feed(vararg entities: GtfsRealtime.FeedEntity) = GtfsRealtime.FeedMessage.newBuilder()
        .setHeader(GtfsRealtime.FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0"))
        .addAllEntity(entities.toList()).build()

    @Test fun onlyCurrentShortLivedNoticesCountEachUnderItsLine() {
        val notices = LineAlerts.from(feed(
            // GTT's standing bulletin, posted for ten years: not news.
            alert("Situazione aggiornata ascensori metro.", "METROU", 1_760_454_000L, 2_076_003_900L),
            alert("Metro interrotta tra Fermi e Paradiso", "gtt:METROU", now - 3_600, now + 7_200),
            // Over already, or not yet begun.
            alert("Ieri", "METROU", now - 7_200, now - 3_600),
            alert("Domani", "METROU", now + 3_600, now + 7_200),
            alert("Linea 4 deviata", "4U", now - 3_600, now + 7_200)
        ), now)

        assertEquals(mapOf(LineAlerts.METRO to listOf("Metro interrotta tra Fermi e Paradiso"),
            "4U" to listOf("Linea 4 deviata")), notices)
    }

    @Test fun aNoticeWithNoEndIsTreatedAsStanding() {
        assertEquals(emptyMap<String, List<String>>(), LineAlerts.from(feed(alert("Avviso", "METROU", now - 60, null)), now))
    }

    private fun translated(vararg texts: Pair<String, String>) = GtfsRealtime.TranslatedString.newBuilder().apply {
        texts.forEach { (language, text) ->
            addTranslation(GtfsRealtime.TranslatedString.Translation.newBuilder().setText(text).setLanguage(language))
        }
    }

    @Test fun aNoticeIsReadInTheRidersLanguageForThePeriodInForce() {
        val notice = GtfsRealtime.FeedEntity.newBuilder().setId("a").setAlert(GtfsRealtime.Alert.newBuilder()
            // The line named by its trip alone, and last week's period listed before today's.
            .addInformedEntity(GtfsRealtime.EntitySelector.newBuilder()
                .setTrip(GtfsRealtime.TripDescriptor.newBuilder().setRouteId("4U")))
            .addActivePeriod(GtfsRealtime.TimeRange.newBuilder().setStart(now - 700_000).setEnd(now - 600_000))
            .addActivePeriod(GtfsRealtime.TimeRange.newBuilder().setStart(now - 60).setEnd(now + 3_600))
            .setHeaderText(translated("it" to "Linea 4 deviata", "en" to "Line 4 diverted"))).build()
        assertEquals(mapOf("4U" to listOf("Line 4 diverted")), LineAlerts.from(feed(notice), now, "en"))
        assertEquals(mapOf("4U" to listOf("Linea 4 deviata")), LineAlerts.from(feed(notice), now, "it"))
        assertEquals(mapOf("4U" to listOf("Linea 4 deviata")), LineAlerts.from(feed(notice), now, "fr"))
    }
}
