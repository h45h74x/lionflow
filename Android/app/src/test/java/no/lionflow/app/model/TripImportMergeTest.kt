package no.lionflow.app.model

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** merged() looks only near in time; it must give what comparing every row with every row gives. */
class TripImportMergeTest {
    private val min = 60_000L

    @Suppress("UNCHECKED_CAST")
    private fun merged(rows: List<TripImport.Row>): List<TripImport.Row> =
        TripImport::class.java.getDeclaredMethod("merged", List::class.java)
            .apply { isAccessible = true }.invoke(TripImport, rows) as List<TripImport.Row>

    private var severalTwins = 0

    /** The rules as first written: the first row in [out] that matches wins. */
    private fun everyWithEvery(rows: List<TripImport.Row>): List<TripImport.Row> {
        val out = ArrayList<TripImport.Row>()
        for (r in rows) {
            val j = r.json
            val start = j.optLong("start"); val km = j.optDouble("km"); val kwh = j.optDouble("kwh")
            fun twins(o: TripImport.Row): Boolean {
                val a = o.json
                val gap = a.optLong("start") - start
                if (Math.abs(gap) > 4 * 60_000) return false
                val energyPair = Math.abs(a.optDouble("km") - km) <= maxOf(1.0, 0.15 * maxOf(a.optDouble("km"), km)) &&
                    ((a.optDouble("kwh") > 0) != (kwh > 0))
                val fuelRepeat = a.has("liters") && j.has("liters") && a.optDouble("kwh") <= 0 && kwh <= 0 &&
                    gap == 0L && a.optLong("end") == j.optLong("end") && a.optDouble("km") == km
                return energyPair || fuelRepeat
            }
            if (out.count(::twins) > 1) severalTwins++
            val twin = out.indexOfFirst(::twins)
            if (twin < 0) { out += r; continue }
            val a = out[twin].json
            TripImport.fillFuel(a, j)
            if (a.optDouble("kwh") <= 0) {
                val k = a.optDouble("km")
                a.put("kwh", kwh).put("avg", if (k > 0) kwh / k * 100 else 0.0)
            }
        }
        return out
    }

    private fun rows(r: Random): List<TripImport.Row> {
        // Around zero, below it and far from it; a few minutes wide, so that rows meet across the 4 min steps.
        val base = listOf(-20 * min, -4 * min, -1L, 0L, 1_700_000_000_000L).random(r)
        val width = listOf(1, 3, 10).random(r)
        val pool = List(r.nextInt(1, 8)) { base + r.nextInt(-width, width + 1) * min }
        return List(r.nextInt(0, 16)) { i ->
            val start = pool.random(r) + listOf(0L, 0L, 0L, 1L, -1L, 4 * min, -4 * min, 4 * min + 1, -4 * min - 1).random(r)
            val j = JSONObject().put("id", "r$i")
            if (r.nextInt(12) > 0) j.put("start", start)
            j.put("end", start + r.nextInt(2) * min)
            if (r.nextInt(8) > 0) j.put("km", listOf(0.0, 1.0, 1.0, 2.0, 2.5, 10.0, 11.5, 20.0).random(r))
            if (r.nextInt(8) > 0) j.put("kwh", listOf(0.0, 0.0, 1.2).random(r))
            if (r.nextBoolean()) j.put("liters", listOf(0.4, 0.5).random(r))
            TripImport.Row(j, null)
        }
    }

    private fun show(l: List<TripImport.Row>) = l.map { row -> row.json.keys().asSequence().sorted().joinToString { "$it=${row.json.opt(it)}" } }
    private fun copy(l: List<TripImport.Row>) = l.map { TripImport.Row(JSONObject(it.json.toString()), it.tag) }

    @Test fun nearInTimeGivesTheSameAsEveryWithEvery() {
        val r = Random(7)
        var mergedRows = 0
        repeat(30_000) { n ->
            val input = rows(r)
            val want = everyWithEvery(copy(input))
            mergedRows += input.size - want.size
            assertEquals("set $n: ${show(input)}", show(want), show(merged(copy(input))))
        }
        assertTrue("$mergedRows merged, $severalTwins with a choice", mergedRows > 10_000 && severalTwins > 1_000)
    }
}
