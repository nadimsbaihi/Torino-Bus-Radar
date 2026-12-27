package it.mato.livebus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class SharedTextTest {
    @Test fun aMapLinkGivesThePinAndNotTheMiddleOfTheMap() {
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Museo Egizio"), SharedText.parse(
            "Museo Egizio\nhttps://www.google.com/maps/place/Museo+Egizio/@45.0600,7.6800,17z/data=!3d45.0676!4d7.6824"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null),
            SharedText.parse("https://maps.google.com/?q=45.0676,7.6824"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null),
            SharedText.parse("https://www.openstreetmap.org/#map=18/45.0676/7.6824"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null), SharedText.parse("45.0676, 7.6824"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Museo Egizio"),
            SharedText.parse("https://www.google.com/maps/place/Museo+Egizio/@45.0600,7.6800,17z/data=!3d45.0676!4d7.6824"))
        assertEquals(SharedTarget.Search(listOf("Museo Egizio")), SharedText.parse("https://www.google.com/maps/place/Museo+Egizio/"))
    }

    // Lines GTT runs, spelled as the timetable has them.
    private val lines = listOf("4", "10", "10N", "13", "13+", "16 CD", "59", "59/", "60", "66", "1068", "M1", "STAR 1", "VE1")

    private fun line(text: String) = (SharedText.parse(text) as? SharedTarget.Line)?.let { SharedText.lineIn(it, lines) }

    @Test fun aLineIsFoundUnderItsWholeName() {
        assertEquals("60", line("Prendi il bus 60 da Porta Nuova"))
        assertEquals("4", line("Linea 4 direzione Falchera"))
        assertEquals("13+", line("tram 13+ per il centro"))
        assertEquals("59/", line("Linea 59/, tra poco"))
        assertEquals("16 CD", line("tram 16 CD"))
        assertEquals("10N", line("linea 10N"))
        assertEquals("1068", line("bus 1068."))
        assertEquals("M1", line("Linea M1"))
        assertEquals("STAR 1", line("STAR 1"))
        assertEquals("VE1", line("linea VE1 per Venaria"))
        assertEquals("60", line("linea bus 60"))
    }

    @Test fun aPlaceNamedLikeALineIsAPlace() {
        assertNull(line("Linea 451 libreria"))
        assertEquals(SharedTarget.Search(listOf("Linea 451 libreria")),
            (SharedText.parse("Linea 451 libreria") as SharedTarget.Line).otherwise)
        assertEquals(SharedTarget.Search(listOf("Route 66 Cafe")), SharedText.parse("Route 66 Cafe"))
        // An address or a map link beside it says that it is a place, though there is a line 4.
        assertEquals(SharedTarget.Search(listOf("Via Santa Giulia 40", "Linea 4 bistrot")),
            SharedText.parse("Linea 4 bistrot\nVia Santa Giulia 40, 10124 Torino TO"))
        assertEquals(SharedTarget.Search(listOf("Bar Linea 4"), "https://maps.app.goo.gl/abc"),
            SharedText.parse("Bar Linea 4 https://maps.app.goo.gl/abc"))
        // Nor is a number inside a link one.
        assertNull(SharedText.parse("https://example.org/linea/4"))
    }

    @Test fun onlyTheTownOfAnAddressIsTakenOff() {
        fun asked(text: String) = (SharedText.parse(text) as SharedTarget.Search).queries.first()
        assertEquals("Via Torino 5", asked("Via Torino 5, 10093 Collegno TO, Italia").removeSuffix(" Collegno"))
        assertEquals("Corso Unità d'Italia 40", asked("Corso Unità d'Italia, 40, 10126 Torino TO"))
        assertEquals("Via Roma 1", asked("Via Roma 1 Torino"))
        assertEquals("Via Po 17", asked("Via Po, 17, 10124 Torino (TO), Italy"))
        assertEquals("Directions to Lingotto", asked("Directions to Lingotto"))
    }

    @Test fun aNameBesideCoordinatesIsKept() {
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Casa di Marco"), SharedText.parse("Casa di Marco\n45.0676, 7.6824"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Sono qui"), SharedText.parse("Sono qui: 45.0676, 7.6824"))
        // A whole message is no name.
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null), SharedText.parse(
            "Ci vediamo alle otto davanti al bar all'angolo, se non piove 45.0676, 7.6824"))
    }

    @Test fun otherShapesOfMapLinkAreRead() {
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null),
            SharedText.parse("https://www.google.com/maps/search/45.0676,+7.6824?entry=tts"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null), SharedText.parse(
            "https://consent.google.com/ml?continue=https%3A%2F%2Fwww.google.com%2Fmaps%3Fq%3D45.0676%2C7.6824&gl=IT"))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, null), SharedText.parse("(https://maps.google.com/?q=45.0676,7.6824)."))
        assertEquals(SharedTarget.Point(45.0676, 7.6824, "Bar (Centro)"),
            SharedText.parse("geo:0,0?q=45.0676,7.6824(Bar%20(Centro))"))
    }

    @Test fun aNameWithItsAddressIsLookedUpByTheAddressFirst() {
        assertEquals(SharedTarget.Search(listOf("Via Accademia delle Scienze 6", "Museo Egizio"),
            "https://maps.app.goo.gl/abc"), SharedText.parse(
            "Museo Egizio\nVia Accademia delle Scienze, 6, 10123 Torino TO\nhttps://maps.app.goo.gl/abc"))
    }

    @Test fun aShortLinkAloneIsHandedBackToLookUp() {
        assertEquals(SharedTarget.ShortLink("https://maps.app.goo.gl/abc"), SharedText.parse("https://maps.app.goo.gl/abc"))
        assertNull(SharedText.parse("https://bit.ly/abc"))
        assertNull(SharedText.parse(""))
    }

    @Test fun bareCoordinatesAreNotReadOutOfUnsupportedUrls() {
        assertNull(SharedText.parse("https://example.org/data/45.0676,7.6824/item"))
    }
}
