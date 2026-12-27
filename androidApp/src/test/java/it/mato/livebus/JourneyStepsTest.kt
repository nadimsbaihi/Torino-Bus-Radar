package it.mato.livebus

import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class JourneyStepsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val board = TransitStop("board", "Via Roma", 45.07, 7.68, code = "3204")
    private val exit = TransitStop("exit", "Piazza Castello", 45.08, 7.69)
    private val pattern = TransitPattern("p", "r4", "4", "Falchera", "0", setOf("trip"), listOf(board, exit))
    private val vehicle = LiveVehicle("v", "r4", "trip", board.latitude, board.longitude, null,
        System.currentTimeMillis() / 1000)

    // 900 s in all less 120 m on foot: a single ride ends 800 s from now, at 09:13.
    private val nine = LocalTime.of(9, 0)

    private fun bus(
        walk: Float = 250f,
        lastWalk: Float = 120f,
        eta: Float = 240f,
        leg: JourneyLeg? = null,
        transfer: TransitStop? = null,
        transferWalk: Float = 0f
    ) = JourneyChoice(pattern, vehicle, board, 0, exit, 100f, walk, 3, lastWalk,
        exit.latitude, exit.longitude, boardingEtaSeconds = eta, estimatedTotalSeconds = 900f,
        secondLeg = leg, transferAt = transfer, transferWalkMetres = transferWalk)

    private val trainStart = TrainStop("t1", "Torino Porta Susa", 45.0711, 7.6648, 34200, 34200)
    private val trainEnd = TrainStop("t2", "Chieri", 45.0124, 7.8183, 34920, 34980)
    private fun train(walk: Float = 300f, lastWalk: Float = 500f, dayOffset: Int = 0) = ScheduledTrainJourney(
        "2121", "REGIONALE", "Chieri", trainStart, trainEnd, listOf(trainStart, trainEnd), 0, 1,
        walk, lastWalk, 2_400f, 34200, 34920, dayOffset)

    private fun texts(guide: JourneyGuide) = guide.steps.map { it.text }

    /** What a row shows: its text, then its detail line after " | ". */
    private fun lines(guide: JourneyGuide) = guide.steps.map { listOfNotNull(it.text, it.detail).joinToString(" | ") }

    private fun noteTexts(guide: JourneyGuide) = guide.notes.map { it.text }

    @Test fun aBusJourneyReadsWalkBoardRideWalk() {
        val guide = JourneySteps.forBus(context, bus(), now = nine)

        assertEquals(listOf(
            "250 m → Via Roma | leave now",
            "Bus 4 → Falchera | Stop 3204 · ~4 min",
            "Piazza Castello | 3 stops · ~09:13",
            "120 m → destination"
        ), lines(guide))
        assertEquals(listOf(StepKind.WALK, StepKind.BUS, StepKind.BUS, StepKind.WALK), guide.steps.map { it.kind })
        assertEquals(listOf(false, false, true, false), guide.steps.map { it.getOff })
    }

    @Test fun theFirstWalkStartsWhereTheJourneyDoesAndTheLastStartsAtTheExit() {
        val guide = JourneySteps.forBus(context, bus(), now = nine)

        val first = guide.steps.first()
        assertEquals(board.latitude, first.target!!.latitude, 1e-9)
        assertNull(first.origin)
        val last = guide.steps.last()
        assertEquals(exit.latitude, last.origin!!.latitude, 1e-9)
        assertNotNull(last.target)
        assertTrue(guide.steps.filter { it.kind != StepKind.WALK }.all { it.target == null })
    }

    @Test fun aTransferWalkGoesFromTheStopYouGetOffAtToTheNextBoardingStop() {
        val transfer = TransitStop("x", "Corso Vittorio", 45.075, 7.685)
        val next = TransitStop("n", "Corso Vittorio Nord", 45.076, 7.686)
        val secondExit = TransitStop("y", "Piazza Statuto", 45.09, 7.7)
        val second = TransitPattern("p2", "r9", "9", "Nord", "0", emptySet(), listOf(next, secondExit))
        val leg = JourneyLeg(second, vehicle, next, secondExit, 1)
        val walk = JourneySteps.forBus(context, bus(leg = leg, transfer = transfer, transferWalk = 80f), now = nine)
            .steps.first { it.text == "80 m → Corso Vittorio Nord" }

        assertEquals(transfer.latitude, walk.origin!!.latitude, 1e-9)
        assertEquals(next.latitude, walk.target!!.latitude, 1e-9)
    }

    @Test fun leaveByIsTheBusArrivalLessTheWalk() {
        // 600 s until the bus, 300 m (250 s) to walk: set off in about 5 minutes.
        assertEquals("leave in ~5 min", JourneySteps.leaveBy(context, bus(walk = 300f, eta = 600f)))
        assertEquals("300 m → Via Roma | leave in ~5 min",
            lines(JourneySteps.forBus(context, bus(walk = 300f, eta = 600f), now = nine)).first())
    }

    @Test fun leaveNowWhenTheWalkTakesAsLongAsTheBusDoes() {
        assertEquals("leave now", JourneySteps.leaveBy(context, bus(walk = 300f, eta = 250f)))
        assertEquals("leave now", JourneySteps.leaveBy(context, bus(walk = 300f, eta = 100f)))
    }

    @Test fun aNegligibleWalkIsNotAStep() {
        val guide = JourneySteps.forBus(context, bus(walk = 5f, lastWalk = 0f), now = nine)

        // At the stop already: which one it is still matters, when to leave for it does not.
        assertEquals(listOf("Bus 4 → Falchera | Via Roma · Stop 3204 · ~4 min", "Piazza Castello | 3 stops · ~09:15"), lines(guide))
    }

    @Test fun aTramIsCalledATram() {
        val byNumber = JourneySteps.forBus(context, bus().copy(vehicle = vehicle.copy(id = "5038U")), now = nine)
        assertTrue(texts(byNumber).toString(), "Tram 4 → Falchera" in texts(byNumber))
        val byLine = JourneySteps.forBus(context, bus(), isTram = { true }, now = nine)
        assertTrue(texts(byLine).toString(), "Tram 4 → Falchera" in texts(byLine))
    }

    @Test fun oneStopIsNotOneStops() {
        val guide = JourneySteps.forBus(context, bus().copy(stopCount = 1), now = nine)
        assertEquals("1 stop · ~09:13", guide.steps.single { it.getOff }.detail)
    }

    @Test fun aTransferAddsTheChangeAndTheSecondRide() {
        val transfer = TransitStop("x", "Corso Vittorio", 45.075, 7.685)
        val secondExit = TransitStop("y", "Piazza Statuto", 45.09, 7.7)
        val second = TransitPattern("p2", "r9", "9", "Nord", "0", emptySet(), listOf(transfer, secondExit))
        // The 9 reaches the change in 12 min; the rider is there 3 min before it.
        val leg = JourneyLeg(second, vehicle, transfer, secondExit, 2, boardingEtaSeconds = 700f, waitSeconds = 190f)
        val guide = JourneySteps.forBus(context, bus(leg = leg, transfer = transfer, transferWalk = 80f), now = nine)

        assertEquals(listOf(
            "250 m → Via Roma | leave now",
            "Bus 4 → Falchera | Stop 3204 · ~4 min",
            "Corso Vittorio | 3 stops · ~09:07",
            "80 m → Corso Vittorio",
            "Bus 9 → Nord | ~12 min · wait ~3 min",
            "Piazza Statuto | 2 stops · ~09:13",
            "120 m → destination"
        ), lines(guide))
    }

    @Test fun aChangeLikelyToBeMissedIsCalledTightInsteadOfAWait() {
        val transfer = TransitStop("x", "Corso Vittorio", 45.075, 7.685)
        val secondExit = TransitStop("y", "Piazza Statuto", 45.09, 7.7)
        val second = TransitPattern("p2", "r9", "9", "Nord", "0", emptySet(), listOf(transfer, secondExit))
        fun changeLine(waitSeconds: Float, chance: Float): String {
            val leg = JourneyLeg(second, vehicle, transfer, secondExit, 2,
                boardingEtaSeconds = 700f, waitSeconds = waitSeconds)
            val guide = JourneySteps.forBus(context, bus(leg = leg, transfer = transfer).copy(transferChance = chance), now = nine)
            return lines(guide).single { it.startsWith("Bus 9") }
        }

        // Plenty of time on paper, but the buses are too uncertain to count on it.
        assertEquals("Bus 9 → Nord | ~12 min · tight change", changeLine(240f, 0.6f))
        // Likely enough, but under a minute to spare.
        assertEquals("Bus 9 → Nord | ~12 min · tight change", changeLine(40f, 0.9f))
        assertEquals("Bus 9 → Nord | ~12 min · wait ~4 min", changeLine(240f, 0.9f))
    }

    @Test fun anOldPositionBecomesANoteButAnEstimatedDirectionDoesNot() {
        // Far enough from a minute boundary that the clock ticking mid-test cannot change the label.
        // A trip the timetable does not know means the direction is a guess; riders need not hear that.
        val stale = vehicle.copy(tripId = "other", timestampSeconds = System.currentTimeMillis() / 1000 - 250)
        val guide = JourneySteps.forBus(context, bus().copy(vehicle = stale), now = nine)

        assertEquals(listOf("Position 5 min ago"), noteTexts(guide))
        assertEquals(listOf(R.drawable.ic_schedule), guide.notes.map { it.icon })
    }

    @Test fun aTrainJourneyListsItsTimesWithoutATimetableCaveat() {
        val guide = JourneySteps.forTrain(context, train())

        assertEquals(listOf(
            "300 m → Torino Porta Susa",
            "R 2121 → Chieri | 09:30",
            "Chieri | 09:42",
            "500 m → destination"
        ), lines(guide))
        assertTrue(guide.notes.isEmpty())
        assertEquals(StepKind.TRAIN, guide.steps[1].kind)
    }

    @Test fun aMetroRideNamesTheLineAndWhereItIsGoing() {
        val fermi = TrainStop("3619", "Metro Fermi", 45.076, 7.591, 27000, 27000)
        val portaSusa = TrainStop("3631", "Metro Porta Susa", 45.072, 7.666, 27780, 27780)
        val metro = ScheduledTrainJourney("M1", "METRO", "Bengasi", fermi, portaSusa, listOf(fermi, portaSusa),
            0, 1, 200f, 0f, 1_000f, 27000, 27780)
        val guide = JourneySteps.forTrain(context, metro)

        assertEquals(listOf(
            "200 m → Metro Fermi",
            "M1 → Bengasi | 07:30",
            "Metro Porta Susa | 07:43"
        ), lines(guide))
        assertEquals(listOf(StepKind.METRO, StepKind.METRO), guide.steps.drop(1).map { it.kind })
        assertTrue(guide.notes.isEmpty())
    }

    @Test fun trainCategoriesAreAbbreviated() {
        assertEquals("R", JourneySteps.trainCategory("REGIONALE"))
        assertEquals("RV", JourneySteps.trainCategory("REGIONALE VELOCE"))
        assertEquals("SFM", JourneySteps.trainCategory("SFM"))
        assertEquals("Intercity", JourneySteps.trainCategory("INTERCITY"))
    }

    @Test fun aTrainThatRunsTomorrowSaysSo() {
        val guide = JourneySteps.forTrain(context, train(dayOffset = 1))

        assertEquals("09:30 (+1)", guide.steps[1].detail)
    }

    @Test fun busThenTrainWalksBetweenTheTwoStops() {
        val guide = JourneySteps.forMixed(context,
            MixedJourney(bus(lastWalk = 150f), train(walk = 0f), busFirst = true, estimatedTotalSeconds = 3_000f), now = nine)

        assertEquals(listOf(
            "250 m → Via Roma | leave now",
            "Bus 4 → Falchera | Stop 3204 · ~4 min",
            "Piazza Castello | 3 stops · ~09:12",
            "150 m → Torino Porta Susa",
            "R 2121 → Chieri | 09:30",
            "Chieri | 09:42",
            "500 m → destination"
        ), lines(guide))
        assertEquals(StepKind.WALK, guide.steps[3].kind)
        assertEquals(exit.latitude, guide.steps[3].origin!!.latitude, 1e-9)
        assertNotNull(guide.steps[3].target)
        assertTrue(noteTexts(guide).none { it.contains("Timetable") })
    }

    @Test fun trainThenBusGivesTheBusByTheClock() {
        val guide = JourneySteps.forMixed(context,
            MixedJourney(bus(walk = 200f), train(lastWalk = 0f), busFirst = false, estimatedTotalSeconds = 3_000f),
            now = LocalTime.of(9, 40))

        assertEquals(listOf(
            "300 m → Torino Porta Susa",
            "R 2121 → Chieri | 09:30",
            "Chieri | 09:42",
            "200 m → Via Roma",
            "Bus 4 → Falchera | Stop 3204 · ~09:44",
            "Piazza Castello | 3 stops · ~09:53",
            "120 m → destination"
        ), lines(guide))
        // Directions lead to where the rider starts, the train station.
        assertEquals(trainStart.latitude, guide.steps.first().target!!.latitude, 1e-9)
    }

    @Test fun walkingIsOneStepWithDirectionsAndNothingSaidTwice() {
        val destination = GeoPoint(45.07, 7.68)
        val guide = JourneySteps.forWalking(context, 900, destination)

        assertEquals(listOf("900 m → destination"), texts(guide))
        assertEquals(destination, guide.steps.single().target)
        assertTrue(guide.notes.isEmpty())
    }

    @Test @Config(qualifiers = "it") fun stepsAreInItalian() {
        val guide = JourneySteps.forBus(context, bus(), now = nine)

        assertEquals(listOf("250 m → Via Roma | parti ora", "Bus 4 → Falchera | Fermata 3204 · ~4 min",
            "Piazza Castello | 3 fermate · ~09:13",
            "120 m → arrivo"), lines(guide))
    }

    @Test fun longWalksAreInKilometres() {
        assertEquals("950 m", formatDistance(context, 950f))
        assertEquals("1.2 km", formatDistance(context, 1_240f))
        assertEquals("2 km", formatDistance(context, 1_960f))
    }

    @Test @Config(qualifiers = "it") fun italianKilometresUseADecimalComma() {
        assertEquals("1,2 km", formatDistance(context, 1_240f))
    }

    @Test fun capitalisedStopNamesReadNormally() {
        assertEquals("Chiesa della Salute", TransitIndex.cleanStopName("CHIESA DELLA SALUTE"))
        assertEquals("Corso XX Settembre", TransitIndex.cleanStopName("CORSO XX SETTEMBRE"))
        assertEquals("Massimo D'Azeglio", TransitIndex.cleanStopName("MASSIMO D'AZEGLIO"))
        assertEquals("Porta Nuova FS", TransitIndex.cleanStopName("PORTA NUOVA FS"))
        assertEquals("Metro XVIII Dicembre", TransitIndex.cleanStopName("Metro Xviii Dicembre"))
        assertEquals("Il Vico di Civita", TransitIndex.cleanStopName("Il Vico di Civita"))
        assertEquals("P.zza Statuto", TransitIndex.cleanStopName("P.ZZA STATUTO"))
        assertEquals("Via Roma", TransitIndex.cleanStopName("Via Roma"))
        assertEquals("Montalenghe", TransitIndex.cleanStopName("Fermata 123 - MONTALENGHE"))
    }
}
