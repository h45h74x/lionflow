package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Test

class TripTagsTest {
    private fun trip(i: Int) = Trip(id = "t$i", startMillis = 1_000_000L * (i + 1), endMillis = null, distanceKm = 10.0 + i,
        durationSec = 1800.0, kwh = null, avgKwhPer100 = null, avgSpeedKmh = null)

    /** The data with tag ids (they hold the time of creation) replaced by the tag's place in the list. */
    private fun plain(d: TagData): TagData {
        val at = d.tags.withIndex().associate { it.value.id to it.index.toString() }
        return TagData(d.tags.map { it.copy(id = at.getValue(it.id)) }, d.marks.mapValues { it.value.copy(tag = at[it.value.tag].orEmpty()) })
    }

    @Test fun manyAtOnceIsTheSameAsOneByOne() {
        // An existing tag, trips that already have one (by hand and automatic), and nearly the most marks kept.
        val marks = (0 until 2995).associate { "old$it" to TagMark("w", false, 1.0, null, 10_000L + it) } +
            ("t1" to TagMark("w", true, 11.0, null, 2_000_000L)) + ("t2" to TagMark("", false, 12.0, null, 3_000_000L))
        val saved = TripTags.toJson(TagData(listOf(TripTag("w", "Work", 3)), marks))
        // Nine names, so the colours wrap round; the same name again in other letters.
        val names = listOf("Home", "work", " WORK ", "Gym", "home", "a", "b", "c", "d", "e", "f", "g", "A name longer than the limit of 24", "A name longer than the limit of 24")
        val picks = names.mapIndexed { i, n -> trip(i) to n }

        val single = TripTags({ saved }, {})
        picks.forEach { (t, n) -> single.set(t, (single.byName(n) ?: single.create(n, single.data.tags.size % TripTags.COLORS)).id) }
        var writes = 0
        var written = ""
        val bulk = TripTags({ saved }, { writes++; written = it })
        bulk.setByName(picks)

        assertEquals(plain(single.data), plain(bulk.data))
        assertEquals(1, writes)
        assertEquals(bulk.data, TripTags.parse(written))
    }

    @Test fun nothingToTagWritesNothing() {
        var writes = 0
        TripTags({ "" }, { writes++ }).setByName(emptyList())
        assertEquals(0, writes)
    }
}
