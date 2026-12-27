package it.mato.livebus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class SearchTest {
    private fun place(name: String, kind: String = "place", exact: Boolean = false) =
        OfflinePlace(name, name, 45.0, 7.6, kind, exact)

    @Test fun enterTakesTheExactOnlyOrFirstNameThatStartsSo() {
        val nuova = place("Porta Nuova")
        val susa = place("Porta Susa", exact = true)
        val other = place("Via Porta Palatina")
        assertEquals(susa, bestMatch(listOf(nuova, susa), "porta"))
        assertEquals(other, bestMatch(listOf(other), "palatina"))
        assertEquals(nuova, bestMatch(listOf(other, nuova), "porta n"))
        // Nothing that fits well: the rider picks.
        assertNull(bestMatch(listOf(other, nuova), "palat"))
        assertNull(bestMatch(listOf(place("xyz", NOTHING_KIND)), "xyz"))
    }

    @Test fun enterNeverGuessesALine() {
        val lines = listOf(place("42", LINE_KIND), place("45", LINE_KIND))
        assertNull(bestMatch(lines, "4"))
    }

    @Test fun theLineAskedForComesBeforeThoseThatStartTheSame() {
        assertEquals(listOf("4", "42", "45"), BusFilter.startingWith(listOf("14", "42", "4", "45"), "4"))
        assertEquals(listOf("STAR 1"), BusFilter.startingWith(listOf("STAR 1", "STAR 2"), "star1"))
    }
}
