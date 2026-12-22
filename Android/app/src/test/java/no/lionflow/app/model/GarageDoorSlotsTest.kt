package no.lionflow.app.model

import android.content.Context
import no.lionflow.app.door.GarageDoor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode

/** A second garage door or gate is kept next to the first, under its own keys, and leaves the first as it was. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class GarageDoorSlotsTest {
    @Test fun theSecondDoorIsKeptApartFromTheFirst() {
        val ctx = RuntimeEnvironment.getApplication()
        val p = ctx.getSharedPreferences("lf_door", Context.MODE_PRIVATE)
        // The first door as an earlier version of the app stored it.
        p.edit().clear().putString("kind", "homeassistant").putString("host", "ha.local").putString("user", "").putString("door", "cover.garage")
            .putString("doorName", "Garage").commit()
        GarageDoor.initAll(ctx) {}
        assertEquals("homeassistant", GarageDoor.config.value?.kind)
        assertEquals("cover.garage", GarageDoor.config.value?.door)
        assertEquals("", GarageDoor.config.value?.name)
        assertFalse(GarageDoor.second.configured)
        assertEquals(listOf(GarageDoor), GarageDoor.configuredDoors())

        GarageDoor.second.save(GarageDoor.Config("links", name = " Outside gate "), GarageDoor.Secrets())
        assertEquals("links", p.getString("kind2", null))
        assertEquals("Outside gate", p.getString("name2", null))
        assertEquals("homeassistant", p.getString("kind", null))
        assertEquals("Outside gate", GarageDoor.second.title())
        assertEquals(2, GarageDoor.configuredDoors().size)

        // Read again from what is stored.
        GarageDoor.second.init(ctx) {}
        assertEquals("links", GarageDoor.second.config.value?.kind)
        assertEquals("Outside gate", GarageDoor.second.config.value?.name)

        // Removing the second door leaves the first.
        GarageDoor.second.remove()
        assertNull(p.getString("kind2", null))
        assertNull(p.getString("name2", null))
        assertEquals("homeassistant", p.getString("kind", null))
        assertTrue(GarageDoor.configured)
        assertFalse(GarageDoor.second.configured)
        assertTrue(GarageDoor.anyConfigured)
    }
}
