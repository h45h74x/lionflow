package no.lionflow.app.ui

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import no.lionflow.app.bluetooth.*
import no.lionflow.app.model.Backup
import no.lionflow.app.model.TripEdits
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A restore keeps the imports of the Bluetooth cars on this phone: they can be the only copy of a drive. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SwitchTestApp::class, sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class RestoreImportsTest {
    private val app get() = RuntimeEnvironment.getApplication() as SwitchTestApp
    private val car = BtCar("VF3SYNTHETIC000001", "c", BtEnergy.Petrol, "00:11:22:33:44:55", emptySet(), "c1", "", "Peugeot", "NO")

    @Before fun noCars() = CarSources.store().all().forEach { CarSources.store().remove(it.vin) }

    private fun rows(vararg ids: String) = JSONArray(ids.map { JSONObject().put("id", it).put("km", 1) }).toString()
    private fun ids(json: String) = JSONArray(json).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
    private fun edits(vararg deleted: String) = TripEdits("").also { it.deleted += deleted }.toJson()

    private val phone = rows("myp-000001-1", "myp-000001-2", "myp-000001-3", "myp-999999-1", "csv-1")
    private val backup = rows("myp-000001-3", "csv-2")

    private fun onThePhone() {
        app.settings.importedTripsJson = phone
        app.settings.tripEditsJson = edits("myp-000001-2", "myp-999999-1")
    }

    private fun zip(): File {
        app.getSharedPreferences("made", Context.MODE_PRIVATE).edit().putString("importedTrips", backup).putString("tripEdits", edits("s1")).commit()
        val f = File(app.cacheDir, "b.zip")
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("lionflow-backup.txt")); z.write(1); z.closeEntry()
            z.putNextEntry(ZipEntry("files/trip-history/x.json")); z.write("[]".toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("shared_prefs/lf_settings.xml")); z.write(File(app.applicationInfo.dataDir, "shared_prefs/made.xml").readBytes()); z.closeEntry()
        }
        return f
    }

    private fun iphone(): File = File(app.cacheDir, "b.json").apply {
        writeText(JSONObject().put("mark", "LionFlow backup").put("settings", JSONObject())
            .put("values", JSONObject().put("importedTrips", backup).put("tripEdits", edits("s1")))
            .put("files", JSONObject().put("trip-history/x.json", "W10=")).toString())
    }

    private var restarted = 0
    private fun restore(f: File) = Backup.restore(app, Uri.fromFile(f)) { restarted++ }

    /** What the restarted app reads: the settings file as it is on the disk now. */
    private fun restored(): Pair<List<String>, Set<String>> {
        val dir = File(app.applicationInfo.dataDir, "shared_prefs")
        val name = "read" + System.nanoTime()
        File(dir, "lf_settings.xml").copyTo(File(dir, "$name.xml"))
        val p = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        return ids(p.getString("importedTrips", "[]")!!) to TripEdits(p.getString("tripEdits", "")!!).deleted.toSet()
    }

    private val kept = listOf("myp-000001-3", "csv-2", "myp-000001-1", "myp-000001-2") to setOf("s1", "myp-000001-2")

    @Test fun aZipKeepsTheBluetoothCarsImportsAndTheirDeletions() {
        CarSources.store().add(car); onThePhone()
        assertEquals(true, restore(zip()))
        assertEquals(kept, restored())
        assertEquals(1, restarted)
    }

    @Test fun anIphoneBackupKeepsThemToo() {
        CarSources.store().add(car); onThePhone()
        assertEquals(true, restore(iphone()))
        assertEquals(kept, restored())
    }

    @Test fun withoutABluetoothCarTheBackupReplacesAll() {
        for (file in listOf(zip(), iphone())) {
            onThePhone()
            restore(file)
            assertEquals(file.name, ids(backup) to setOf("s1"), restored())
        }
    }

    @Test fun aBrokenBackupKeepsTheOldRows() {
        CarSources.store().add(car); onThePhone()
        val cut = zip().apply { writeBytes(readBytes().copyOf(60)) }
        runCatching { restore(cut) }
        assertEquals(ids(phone), restored().first)
        assertEquals(0, restarted)
    }

    @Test fun nothingIsReplacedWhenTheCarsCannotBeListed() {
        onThePhone()
        val store = BtCarStore(object : BtStorage {
            override fun get(key: String): String? = throw UnreadableException()
            override fun put(key: String, value: String?) = Unit
            override fun keys(): Set<String> = throw UnreadableException()
        })
        CarSources.init(store, { null }, { "c1" }, { true }, { JSONObject() })
        val history = File(app.filesDir, "trip-history/x.json")
        val vm = AppViewModel(app)
        for (file in listOf(zip(), iphone())) {
            assertThrows(UnreadableException::class.java) { restore(file) }
            assertEquals(ids(phone), restored().first)
            assertEquals("no trip history either", false, history.exists())
            vm.clearMessage()
            vm.restoreBackup(app, Uri.fromFile(file)) { restarted++ }
            assertEquals("Couldn't save on this phone", vm.ui.value.message)
        }
        assertEquals(0, restarted)
        BtWiring.init(app)
    }

    @Test fun theMergeItself() {
        val vins = listOf("VF3SYNTHETICABC12X")
        val old = rows("myp-abc12x-1", "myp-ABC12X-2", "myp-999999-1")
        val (imports, newEdits) = SameDrive.keepImports(vins, old, edits("myp-abc12x-1", "myp-999999-1"), rows("myp-ABC12X-2"), "")
        assertEquals(listOf("myp-ABC12X-2", "myp-abc12x-1"), ids(imports))
        assertEquals(setOf("myp-abc12x-1"), TripEdits(newEdits).deleted.toSet())
        assertEquals("[]" to "", SameDrive.keepImports(emptyList(), old, edits("myp-abc12x-1"), "[]", ""))
        assertEquals(listOf("myp-abc12x-1", "myp-ABC12X-2"), ids(SameDrive.keepImports(vins, old, "", "broken", "").first))
    }
}
