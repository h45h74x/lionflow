package no.lionflow.app.ui

import android.content.Context
import android.content.SharedPreferences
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

    @Test fun anUnreadableFileSaysSo() {
        assertEquals("Couldn't read that file", importing(null))
        await(vm.importTripsCsv { throw java.io.IOException("gone") })
        assertEquals("Couldn't read that file", vm.ui.value.message)
        assertEquals(emptySet<String>(), stored())
    }

    private fun notDriven(id: String) = "$id,2031-01-05 08:00,2031-01-05 08:01,0.0,1,,,,\n"

    @Test fun tripsAlreadyThereAreNotCalledImported() {
        importing(csv("a", 1))
        assertEquals("No new trips. Already there: 1. Left out, car not driven: 0.", importing(csv("a", 1)))
    }

    @Test fun aMixGivesEveryNumber() {
        importing(csv("a", 1))
        val file = csv("a", 1) + csv("b", 2).substringAfter('\n') + notDriven("csv-x") + notDriven("csv-y")
        assertEquals("Imported trips: 1. Already there: 1. Left out, car not driven: 2.", importing(file))
    }

    @Test fun onlyTripsNotDrivenIsNotAnUnreadableFile() = assertEquals(
        "No new trips. Already there: 0. Left out, car not driven: 1.", importing(csv("a", 1).substringBefore('\n') + "\n" + notDriven("csv-x")))

    @Test fun aTripTwiceInOneFileCountsOnce() {
        val file = csv("a", 1) + csv("a", 1).substringAfter('\n') + notDriven("csv-x") + notDriven("csv-x")
        assertEquals("Imported trips: 1. Already there: 0. Left out, car not driven: 1.", importing(file))
    }

    @Test fun aTripThatIsAlsoListedAsNotDrivenIsNotLeftOut() =
        assertEquals("Imported 1 trips", importing(csv("csv-a", 1) + notDriven("csv-a")))

    private fun myp(extra: String) = """[{"vin":"VF3TEST0000000001","trips":[{"id":1,"startDateTime":1925020800,"endDateTime":1925022600,"distance":25.0$extra}]}]"""

    @Test fun aSecondImportThatOnlyAddsLitresStoresThem() {
        importing(myp(""))
        assertEquals("No new trips. Already there: 1. Left out, car not driven: 0.", importing(myp(""","fuelConsumption":500000""")))
        assertEquals(0.5, JSONArray(vm.settings.importedTripsJson).getJSONObject(0).getDouble("liters"), 1e-9)
    }

    @Test fun noSuccessWhenTheDiskWriteFails() {
        val app = RuntimeEnvironment.getApplication() as LionFlowApp
        val real = app.getSharedPreferences("lf_settings", Context.MODE_PRIVATE)
        app.settings = SettingsStore(object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val e = real.edit()
                return object : SharedPreferences.Editor by e {
                    override fun putString(key: String?, value: String?) = also { e.putString(key, value) }
                    override fun commit() = e.commit() && false
                }
            }
        })
        vm = AppViewModel(app)
        assertEquals("Couldn't save on this phone", importing(csv("a", 1)))
        assertEquals(listOf("a"), vm.ui.value.trips.map { it.id })
    }

    /** Every language has the new texts, and no shorter template catches them. */
    @Test fun theNewTextsAreTranslated() {
        val lines = RuntimeEnvironment.getApplication().assets.open("l10n.tsv").bufferedReader().readLines()
        val langs = lines[0].split('\t') - L10n.US // filled only where it differs
        val en = listOf("Imported trips: {0}. Already there: {1}. Left out, car not driven: {2}.",
            "No new trips. Already there: {0}. Left out, car not driven: {1}.", "Couldn't read that file", "Couldn't save on this phone")
        fun String.filled() = replace("{0}", "3").replace("{1}", "14").replace("{2}", "1")
        try {
            for (text in en) {
                val row = lines.single { it.startsWith(text + "\t") }.split('\t')
                assertEquals(text, langs.size, row.size)
                for (i in 1 until langs.size) {
                    L10n.setPreference(langs[i])
                    assertEquals(langs[i], row[i].filled(), L10n.tr(text.filled()))
                }
            }
        } finally { L10n.setPreference("en") }
    }

    @Test fun manyTaggedTripsSaveTheTagsOnce() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("lf_settings", Context.MODE_PRIVATE)
        var writes = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "tripTags") writes++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        val rows = (1..50).joinToString("") { "t$it,2031-01-01 08:00,2031-01-01 08:30,25.0,30,4.50,18.0,50,Tag ${it % 3}\n" }
        importing(csv("a", 1).substringBefore('\n') + "\n" + rows)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        assertEquals(1, writes)
        assertEquals(3, vm.tags.data.tags.size)
        assertEquals(50, vm.tags.data.marks.size)
    }
}
