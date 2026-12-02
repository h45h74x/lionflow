package no.lionflow.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TripHistoryTest {
    private fun t(id: String, km: Double) = JSONObject().put("id", id).put("distance", km)

    @Test fun savedAndFreshAreJoinedByIdAndFreshWins() {
        val all = TripHistory.mergeRaw(listOf(t("a", 1.0), t("b", 2.0)), listOf(t("b", 2.5), t("c", 3.0)))
        assertEquals(listOf("a", "b", "c"), all.map { it.optString("id") })
        assertEquals(2.5, all[1].optDouble("distance"), 0.0)
    }

    @Test fun tripsWithoutIdAreNotKept() {
        val all = TripHistory.mergeRaw(listOf(JSONObject().put("distance", 1.0)), listOf(t("", 2.0), t("x", 3.0)))
        assertEquals(listOf("x"), all.map { it.optString("id") })
    }

    @Test fun nothingSavedGivesTheServerList() {
        assertEquals(listOf("a"), TripHistory.mergeRaw(emptyList(), listOf(t("a", 1.0))).map { it.optString("id") })
    }
}
