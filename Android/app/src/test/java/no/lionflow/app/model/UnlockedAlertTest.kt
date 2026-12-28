package no.lionflow.app.model

import no.lionflow.app.model.UnlockedAlert.Answer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When "Car left unlocked" may be shown (UnlockedAlert). */
class UnlockedAlertTest {
    private val t0 = 1_764_000_000_000L   // the car reported "unlocked" as it was parked
    private val min = 60_000L

    private fun iso(ms: Long) = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(ms))

    /** As the cars send it: the locks' own time is "createdAt". */
    private fun status(lock: String, doorsAt: Long?, reportAt: Long, ignition: String = "Stop") = VehicleStatus.parse(JSONObject()
        .put("updatedAt", iso(reportAt)).put("ignition", JSONObject().put("type", ignition))
        .put("doorsState", JSONObject().put("lockedStates", JSONArray().put(lock)).also { d -> doorsAt?.let { d.put("createdAt", iso(it)) } }), null)

    private val parked get() = UnlockedAlert().next(status("Unlocked", t0, t0), t0 + min, drove = false)

    @Test fun aNewBatteryLevelDoesNotMakeAnOldUnlockedNew() {
        // Locked when walking away, but the server never heard it. The car charges, so the report itself is new.
        val st = status("Unlocked", doorsAt = t0, reportAt = t0 + 40 * min)
        val a = parked.next(st, t0 + 41 * min, drove = false)
        assertTrue(a.due(t0 + 41 * min))
        assertFalse(a.confirmed(st, strict = true))
        assertFalse(a.confirmed(st, strict = false))
        assertEquals(Answer.NONE, UnlockedAlert.answer(st, null, askedAt = t0 + 39 * min))
    }

    @Test fun reallyLeftUnlockedIsFound() {
        val st = status("Unlocked", doorsAt = t0 + 12 * min, reportAt = t0 + 12 * min)
        val a = parked.next(st, t0 + 13 * min, drove = false)
        assertEquals(t0, a.report)
        assertTrue(a.due(t0 + 13 * min) && a.confirmed(st, strict = true))
        assertEquals(Answer.UNLOCKED, UnlockedAlert.answer(st, null, askedAt = t0 + 12 * min))
        assertFalse(a.copy(warned = true).due(t0 + 60 * min))
    }

    @Test fun theCarsOwnAnswerCounts() {
        val old = status("Unlocked", doorsAt = t0, reportAt = t0 + 30 * min)
        val asked = t0 + 30 * min
        assertEquals(Answer.LOCKED, UnlockedAlert.answer(old, DoorReport("V", true, asked + 5_000), asked))
        assertEquals(Answer.UNLOCKED, UnlockedAlert.answer(old, DoorReport("V", false, asked + 5_000), asked))
        assertEquals("an answer from before the question is none", Answer.NONE, UnlockedAlert.answer(old, DoorReport("V", false, t0), asked))
        assertEquals("locked wins", Answer.LOCKED, UnlockedAlert.answer(status("Unlocked", asked, asked), DoorReport("V", true, asked), asked))
        assertEquals(Answer.LOCKED, UnlockedAlert.answer(status("Locked", asked, asked), null, asked))
    }

    @Test fun aLockedCarIsNotAskedAllNight() {
        // The car says locked, the server keeps "unlocked".
        val st = status("Unlocked", doorsAt = t0, reportAt = t0 + 30 * min)
        val a = parked.lockedAfterAll(st, t0 + 30 * min).next(st, t0 + 60 * min, drove = false)
        assertTrue(a.asked)
        assertFalse(a.confirmed(st, strict = true))
        assertTrue("unlocked later on", a.confirmed(status("Unlocked", t0 + 90 * min, t0 + 90 * min), strict = true))
        assertEquals(UnlockedAlert(), parked.lockedAfterAll(status("Locked", t0 + 30 * min, t0 + 30 * min), t0 + 30 * min))
    }

    @Test fun drivingOrLockingStartsOver() {
        assertEquals(UnlockedAlert(), parked.next(status("Locked", t0 + min, t0 + min), t0 + 2 * min, drove = false))
        assertEquals(UnlockedAlert(), parked.next(status("Unlocked", t0 + min, t0 + min, "StartUp"), t0 + 2 * min, drove = false))
        val again = parked.copy(asked = true, warned = true).next(status("Unlocked", t0 + 50 * min, t0 + 50 * min), t0 + 51 * min, drove = true)
        assertEquals(UnlockedAlert(since = t0 + 51 * min, report = t0 + 50 * min), again)
    }

    @Test fun aCarWithoutATimeOnTheLocks() {
        val st = status("Unlocked", doorsAt = null, reportAt = t0 + 20 * min)
        assertFalse("it can be asked, so it is", parked.confirmed(st, strict = true))
        assertTrue("the best there is without remote control", parked.confirmed(st, strict = false))
        assertEquals(Answer.UNLOCKED, UnlockedAlert.answer(st, null, askedAt = t0 + 20 * min))
    }

    @Test fun theCarsOwnMessage() {
        fun report(lock: String) = UnlockedAlert.doorReport(JSONObject("""{"date":"2026-09-21T08:26:50Z","vin":"VR3TESTVIN0000001","reason":3,"doors_state":$lock}"""))
        assertEquals(true, report("""{"doors_opening_state":[0,0,0,0,0,0,0],"doors_locking_state":1}""")?.locked)
        assertEquals(false, report("""{"doors_locking_state":3}""")?.locked)
        assertNull(report("""{"doors_locking_state":7}"""))
        assertNull(report("null"))
        assertNull(UnlockedAlert.doorReport(JSONObject("""{"return_code":"903"}""")))
    }
}
