package no.lionflow.app.model

import no.lionflow.app.data.AppSettings
import no.lionflow.app.data.HomeLayout
import org.junit.Assert.assertEquals
import org.junit.Test

/** Trips and Climate on the phone's Home: two parts of their own, side by side when they follow each other. */
class HomeTripsClimateTest {
    @Test fun sideBySideAsBefore() {
        val rows = HomeLayout.rows(HomeLayout.phoneCards(AppSettings()))
        assertEquals(listOf("warnings", "battery", "lock", "actions", "parked", "trips+climate", "service", "fuel", "cardata"), rows)
    }

    @Test fun anOrderSavedBeforeTheSplitMeansBoth() {
        val s = AppSettings(homeOrder = "tripsClimate,battery", homeHidden = "charging,monthCost,garage")
        assertEquals(listOf("trips+climate", "battery"), HomeLayout.rows(HomeLayout.phoneCards(s)).take(2))
        val hidden = AppSettings(homeHidden = "tripsClimate")
        assertEquals(false, HomeLayout.phoneCards(hidden).any { it == "trips" || it == "climate" })
    }

    @Test fun eachCanBeHiddenOrMovedOnItsOwn() {
        assertEquals(listOf("trips", "service"), HomeLayout.rows(HomeLayout.phoneCards(AppSettings(homeHidden = "climate"))).dropWhile { it != "trips" }.take(2))
        val apart = AppSettings(homeOrder = "climate,battery,trips")
        assertEquals(listOf("climate", "battery", "trips"), HomeLayout.rows(HomeLayout.phoneCards(apart)).take(3))
        val swapped = AppSettings(homeOrder = HomeLayout.move(HomeLayout.PHONE, "", "climate", up = true) { true })
        assertEquals(true, "climate+trips" in HomeLayout.rows(HomeLayout.phoneCards(swapped)))
    }

    @Test fun showingOneAgainLeavesTheOther() {
        assertEquals("trips", HomeLayout.toggle("tripsClimate", "climate", show = true))
    }
}
