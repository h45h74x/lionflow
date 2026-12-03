package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class ReportsTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val day = 86_400_000L
    // 1 June 2026 00:00 UTC, a Monday.
    private val start = 1_780_272_000_000L

    private fun trip(n: Int, km: Double, kwh: Double, speed: Double, at: Long) =
        Trip("t$n", at, at + (km / speed * 3_600_000).toLong(), km, km / speed * 3600, kwh, kwh / km * 100, speed)

    private fun trips() = (0 until 40).map { i ->
        // Short slow trips and long fast ones, a few a day.
        val long = i % 4 == 0
        trip(i, if (long) 80.0 else 8.0, if (long) 18.0 else 2.2, if (long) 90.0 else 30.0, start + i * day / 2 + 8 * 3_600_000L)
    }

    private fun input(charges: List<Reports.Charge> = emptyList(), temp: (Long) -> Double? = { null }) =
        Reports.Input(trips(), charges, temp, "My Peugeot", 73.0, false, "kr")

    private val units = Reports.Units(miles = false, fahrenheit = false, locale = Locale.US, zone = utc)

    @Test fun overviewAddsUp() {
        val r = Reports.build(input(), units)
        assertEquals("MY PEUGEOT / 73 kWh", r.head)
        assertEquals(4, r.pages.size)
        val p = r.pages[0]
        // 10 long trips of 80 km and 30 short of 8 km.
        assertEquals("1,040 km", p.stats[0].value)
        // (10 × 18 + 30 × 2.2) kWh over 1,040 km.
        assertEquals("23.7", p.stats[1].value)
        assertEquals("40", p.stats[2].value)
        val months = p.blocks.filterIsInstance<Reports.Bars>().first()
        assertEquals(listOf("Jun 2026"), months.rows.map { it.label })
        val weekdays = p.blocks.filterIsInstance<Reports.Bars>().first { it.rows.size == 7 }
        assertEquals("Monday", weekdays.rows[0].label)
        assertEquals("Sunday", weekdays.rows[6].label)
    }

    @Test fun temperaturePageNeedsTemperatures() {
        val none = Reports.build(input(), units).pages[1]
        assertTrue(none.blocks.isEmpty())
        // Cold in the first half of the period, mild in the second.
        val r = Reports.build(input(temp = { if (it < start + 10 * day) -3.0 else 17.0 }), units).pages[1]
        val bars = r.blocks.filterIsInstance<Reports.Bars>().first()
        assertEquals(listOf("-5–0°C", "15–20°C"), bars.rows.map { it.label })
        assertEquals("-3°C", r.stats[0].value)
        val f = Reports.build(input(temp = { -3.0 }), Reports.Units(miles = true, fahrenheit = true, locale = Locale.US, zone = utc)).pages[1]
        assertEquals("23–32°F", f.blocks.filterIsInstance<Reports.Bars>().first().rows[0].label)
    }

    @Test fun speedAndLengthBins() {
        val r = Reports.build(input(), units)
        val speed = r.pages[2].blocks.filterIsInstance<Reports.Bars>().first()
        assertEquals(listOf("0–40 km/h", "70–100 km/h"), speed.rows.map { it.label })
        assertEquals(listOf("27.5", "22.5"), speed.rows.map { it.texts[0] })
        val len = r.pages[3].blocks.filterIsInstance<Reports.Bars>().first()
        assertEquals(listOf("5–10 km", "50–100 km"), len.rows.map { it.label })
        assertEquals("75 %", r.pages[3].stats[1].value)
    }

    @Test fun chargingPage() {
        val charges = listOf(
            Reports.Charge(start, start + 4 * 3_600_000L, 20.0, 60.0, 29.0, 7.4, false, "home", "Home", 1.0),
            Reports.Charge(start + 3 * day, start + 3 * day + 1_800_000L, 10.0, 80.0, 51.0, 120.0, true, "public", "Ionity", null),
        )
        val p = Reports.build(input(charges), units).pages.last()
        assertEquals("2", p.stats[0].value)
        assertEquals("80 kWh", p.stats[1].value)
        assertEquals("≈ 29.00 kr", p.stats[2].value)
        val mix = p.blocks.filterIsInstance<Reports.Mix>().first()
        assertEquals(0.3625, mix.parts[0].second, 1e-9)
        val facts = p.blocks.filterIsInstance<Reports.Facts>().first().rows.toMap()
        assertEquals("1 / 1", facts["Sessions AC / DC"])
        assertEquals("7.3 kW / 102.0 kW", facts["Average power AC / DC"])
    }

    @Test fun nothingToShow() {
        assertTrue(Reports.build(Reports.Input(emptyList(), emptyList(), { null }, "Car", null, false, "kr"), units).pages.isEmpty())
    }
}
