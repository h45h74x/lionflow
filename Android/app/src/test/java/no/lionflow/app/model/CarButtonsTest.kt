package no.lionflow.app.model

import no.lionflow.app.data.AppSettings
import no.lionflow.app.data.HomeLayout
import org.junit.Assert.assertEquals
import org.junit.Test

/** The buttons at the top right of the start screen in Android Auto. */
class CarButtonsTest {
    private fun fits(garage: Boolean, norway: Boolean, routes: Boolean = false): (HomeLayout.Item) -> Boolean = { item ->
        when (item.needs) { "garage" -> garage; "norway" -> norway; "routes" -> routes; else -> true }
    }

    @Test fun asBeforeWithoutAGarageDoor() {
        assertEquals(listOf("theme", "refresh", "youtube", "nrk"), HomeLayout.carButtons(AppSettings(), applies = fits(false, true)))
        assertEquals(listOf("theme", "refresh", "youtube"), HomeLayout.carButtons(AppSettings(), applies = fits(false, false)))
    }

    @Test fun refreshGivesWayWhenNotArrangedByHand() {
        assertEquals(listOf("theme", "garage", "youtube", "nrk"), HomeLayout.carButtons(AppSettings(), applies = fits(true, true)))
    }

    @Test fun ownOrderAndChoiceWin() {
        val s = AppSettings(carButtonOrder = "garage,trips,refresh,theme,youtube,nrk,plan,chargers,info", carButtonHidden = "plan,chargers,info")
        assertEquals(listOf("garage", "trips", "refresh", "theme"), HomeLayout.carButtons(s, applies = fits(true, true)))
        assertEquals(listOf("garage", "trips"), HomeLayout.carButtons(s, 2, fits(true, true)))
    }

    @Test fun movingKeepsTheRest() {
        val order = HomeLayout.move(HomeLayout.CAR_BUTTONS, "", "youtube", up = true) { true }
        assertEquals(listOf("theme", "refresh", "youtube", "garage"), HomeLayout.ids(order).take(4))
    }

    @Test fun recordButtonOnlyWithRouteRecording() {
        assertEquals(listOf("theme", "refresh", "youtube", "record"), HomeLayout.carButtons(AppSettings(), applies = fits(false, false, routes = true)))
        assertEquals(listOf("theme", "youtube", "nrk", "record"), HomeLayout.carButtons(AppSettings(), applies = fits(false, true, routes = true)))
    }
}
