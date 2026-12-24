package no.lionflow.app.ui

import android.os.Looper
import kotlinx.coroutines.Job
import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.RemoteControl
import no.lionflow.app.api.StellantisApi
import no.lionflow.app.data.SecureStore
import no.lionflow.app.data.SettingsStore
import no.lionflow.app.model.ChargeLog
import no.lionflow.app.model.ChargePower
import no.lionflow.app.ui.l10n.L10n
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = ImportTripsTest.TestApp::class)
class ImportTripsTest {
    /** The app with only what the view model reads at start: no background work, no notifications. */
    class TestApp : LionFlowApp() {
        override fun onCreate() {
            settings = SettingsStore(this)
            L10n.init(this, "en")
            secure = SecureStore(this)
            api = StellantisApi(this, secure, settings)
            remote = RemoteControl(api, secure)
            ChargePower.init(this, settings, null)
            ChargeLog.init(this, null)
        }
    }

    private lateinit var vm: AppViewModel

    @Before fun start() {
        vm = AppViewModel(RuntimeEnvironment.getApplication())
    }

    private fun csv(id: String, day: Int) = "id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag\n" +
        "$id,2031-01-0$day 08:00,2031-01-0$day 08:30,25.0,30,4.50,18.0,50,\n"

    private fun await(vararg jobs: Job) {
        val end = System.currentTimeMillis() + 10_000
        do { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) } while (jobs.any { !it.isCompleted } && System.currentTimeMillis() < end)
        assertTrue("the import finished", jobs.all { it.isCompleted })
    }

    private fun stored(): Set<String> = JSONArray(vm.settings.importedTripsJson).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") }.toSet() }

    private fun importing(text: String?): String? { await(vm.importTripsCsv { text }); return vm.ui.value.message }

    @Test fun theFileIsReadOffTheMainThread() {
        var onMain: Boolean? = null
        await(vm.importTripsCsv { onMain = Looper.myLooper() == Looper.getMainLooper(); csv("a", 1) })
        assertEquals(false, onMain)
    }

    @Test fun twoImportsAtOnceKeepAllRows() {
        await(vm.importTripsCsv { csv("a", 1) }, vm.importTripsCsv { csv("b", 2) })
        assertEquals(setOf("a", "b"), stored())
        assertEquals(setOf("a", "b"), vm.ui.value.trips.map { it.id }.toSet())
    }

    @Test fun theUserSeesThatItRuns() {
        val job = vm.importTripsCsv { csv("a", 1) }
        assertEquals("Loading…", vm.ui.value.message)
        await(job)
    }

    @Test fun aGoodFileSaysHowMany() = assertEquals("Imported 1 trips", importing(csv("a", 1)))

    @Test fun anEmptyListSaysSo() = assertEquals("That file holds no trips: the official app exported an empty list.", importing("[]"))

    @Test fun aBrokenFileSaysSo() =
        assertEquals("Couldn't read any trips from that file. Send it to me on GitHub and I'll add support for it.", importing("nothing to see here"))

    @Test fun anUnreadableFileLeavesNoMessage() {
        assertNull(importing(null))
        await(vm.importTripsCsv { throw java.io.IOException("gone") })
        assertNull(vm.ui.value.message)
        assertEquals(emptySet<String>(), stored())
    }
}
