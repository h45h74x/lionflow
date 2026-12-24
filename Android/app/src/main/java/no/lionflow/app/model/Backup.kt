package no.lionflow.app.model

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * All app data in one file (settings, saved trips, tags, logs, recorded routes), to move it to a new install.
 * The sign-in is left out: it stays on this phone, and you sign in again after restoring.
 */
object Backup {
    private const val MARK = "lionflow-backup.txt"
    // lf_bluetooth.xml (HOOK: Bluetooth cars) is encrypted with this install's key, so it can't be read after a restore elsewhere.
    internal val skipPrefs = setOf("lf_secure.xml", "lf_door_secure.xml", "lf_bluetooth.xml", "demo.xml", "charge_log_demo.xml")

    fun export(ctx: Context): File {
        val data = ctx.applicationInfo.dataDir.let(::File)
        val out = File(File(ctx.cacheDir, "exports").apply { mkdirs() }, "lionflow-backup.zip")
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            z.putNextEntry(ZipEntry(MARK)); z.write("LionFlow backup ${System.currentTimeMillis()}".toByteArray()); z.closeEntry()
            File(data, "shared_prefs").listFiles()?.filter { it.isFile && it.name !in skipPrefs && !it.name.startsWith("androidx.") }?.forEach { f ->
                z.putNextEntry(ZipEntry("shared_prefs/${f.name}")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
            ctx.filesDir.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry("files/" + f.relativeTo(ctx.filesDir).path)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
        }
        return out
    }

    /**
     * Puts the data from a backup back and restarts the app. False when the file isn't a LionFlow backup.
     * Takes both this app's backup (a zip) and the iPhone app's backup (lionflow-backup.json).
     */
    fun restore(ctx: Context, uri: Uri, restart: (Context) -> Unit = ::restart): Boolean {
        val head = ctx.contentResolver.openInputStream(uri)?.use { i -> ByteArray(16).let { b -> b.copyOf(i.read(b).coerceAtLeast(0)) } } ?: return false
        // Read before anything is written: when the cars can't be listed, nothing at all changes.
        val cars = no.lionflow.app.bluetooth.CarSources.store().vins()
        if (head.isNotEmpty() && head.first() != 'P'.code.toByte()) return restoreFromIphone(ctx, uri, cars, restart)
        val data = File(ctx.applicationInfo.dataDir).canonicalFile
        val tmp = File(ctx.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        var ok = false
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input.buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.name == MARK) { ok = true; continue }
                    if (e.isDirectory || !(e.name.startsWith("shared_prefs/") || e.name.startsWith("files/"))) continue
                    if (e.name.startsWith("shared_prefs/") && e.name.substringAfter("/") in skipPrefs) continue
                    val f = File(tmp, e.name).canonicalFile
                    if (!f.path.startsWith(tmp.canonicalPath + File.separator)) continue   // no paths outside the app
                    f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) }
                }
            }
        }
        if (!ok) { tmp.deleteRecursively(); return false }
        File(tmp, "shared_prefs/lf_settings.xml").takeIf { it.exists() }?.let { mergeSettings(ctx, cars, it) }
        tmp.walkTopDown().filter { it.isFile }.forEach { f ->
            val dest = File(data, f.relativeTo(tmp).path)
            dest.parentFile?.mkdirs()
            // Whole or not at all: a copy that fails part way (a full disk) leaves the old file.
            val part = File(dest.path + ".part")
            f.copyTo(part, overwrite = true)
            if (!part.renameTo(dest)) throw java.io.IOException("couldn't replace ${dest.name}")
        }
        tmp.deleteRecursively()
        restart(ctx)
        return true
    }

    /** Adds to the backup's settings file, before it replaces this phone's, what must stay: see [keepBtImports]. */
    private fun mergeSettings(ctx: Context, cars: List<String>, file: File) {
        val name = "lf_restore" // Android reads and writes the file, under a name of its own
        val copy = File(File(ctx.applicationInfo.dataDir, "shared_prefs").apply { mkdirs() }, "$name.xml")
        ctx.deleteSharedPreferences(name)
        file.copyTo(copy, overwrite = true)
        val backup = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        val e = backup.edit()
        keepBtImports(ctx, cars, backup.getString("importedTrips", "[]"), backup.getString("tripEdits", ""), e)
        if (!e.commit()) throw java.io.IOException("couldn't write the settings")
        copy.copyTo(file, overwrite = true)
        ctx.deleteSharedPreferences(name)
    }

    /**
     * Writes the backup's imports and trip edits to [to], keeping the imports of this phone's Bluetooth cars. Null:
     * the backup has no such value. Runs on the main thread, as all writers of these two do, so nothing comes between.
     */
    private fun keepBtImports(ctx: Context, cars: List<String>, imports: String?, edits: String?, to: android.content.SharedPreferences.Editor) {
        val now = ctx.getSharedPreferences("lf_settings", Context.MODE_PRIVATE)
        val nowEdits = now.getString("tripEdits", "") ?: ""
        val merged = no.lionflow.app.bluetooth.SameDrive.keepImports(
            cars, now.getString("importedTrips", "[]") ?: "[]", nowEdits,
            imports ?: "[]", edits ?: nowEdits,
        )
        if (imports != null) to.putString("importedTrips", merged.first)
        to.putString("tripEdits", merged.second)
    }

    // ---------------- the iPhone app's backup ----------------

    // How the Android app keeps the settings the iPhone backup has as plain JSON values (see Settings.kt).
    private val floats = setOf("batteryKwh", "fuelPrice", "tankLiters")
    private val ints = setOf("smartTemp", "smartCold", "smartWarm", "bgWakeHours", "chargeLimitPct", "chargeWindowFrom", "chargeWindowTo",
        "chargeWindow2From", "chargeWindow2To", "serviceKm", "serviceMonths")
    private val longs = setOf("oilChangeMillis")
    /** Settings that belong to the sign-in on this phone, or to the iPhone only. */
    private val skipSettings = setOf("brand", "country", "siri")
    /** The iPhone backup's other values that the Android app keeps with its settings, by the same name. */
    private val settingValues = setOf("serviceHistory", "tripTags", "tripEdits", "importedTrips", "pendingPrograms")

    /**
     * The iPhone app's backup (`{mark: "LionFlow backup", settings, values, files}`, see iOS/Core/Backup.swift): the
     * settings, trip tags and edits, imported trips, service history, car names and photos, the charging log and the
     * saved trips. Things only the iPhone app uses are left out; the sign-in is not in the file.
     */
    private fun restoreFromIphone(ctx: Context, uri: Uri, cars: List<String>, restart: (Context) -> Unit): Boolean {
        val j = try {
            org.json.JSONObject(ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return false)
        } catch (_: Exception) { return false }
        if (j.optString("mark") != "LionFlow backup") return false
        val settings = j.optJSONObject("settings") ?: return false
        val values = j.optJSONObject("values") ?: org.json.JSONObject()
        val files = j.optJSONObject("files") ?: org.json.JSONObject()

        val sp = ctx.getSharedPreferences("lf_settings", Context.MODE_PRIVATE).edit()
        for (k in settings.keys()) {
            if (k in skipSettings || settings.isNull(k)) continue
            val v = settings.get(k)
            when {
                k in floats -> sp.putFloat(k, settings.optDouble(k, 0.0).toFloat())
                k in ints -> sp.putInt(k, settings.optInt(k))
                k in longs -> sp.putLong(k, settings.optLong(k))
                v is Boolean -> sp.putBoolean(k, v)
                v is String -> sp.putString(k, v)
            }
        }
        val log = ctx.getSharedPreferences("charge_log", Context.MODE_PRIVATE).edit()
        for (k in values.keys()) {
            val v = values.get(k)
            when {
                k in settingValues || k.startsWith("carName_") || k.startsWith("mildHybridOverride_") -> (v as? String)?.let { sp.putString(k, it) }
                k.startsWith("plugInSeen_") -> sp.putBoolean(k, v == true || v == "true")
                k.startsWith("photo_") -> (v as? String)?.let { name ->
                    val file = name.substringAfterLast('/')
                    if (file.startsWith("car_photo_")) sp.putString(k, File(ctx.filesDir, file).absolutePath)
                }
                // The charging log: sessions, the one going on, and the places with their prices.
                k.startsWith("log.") -> {
                    val key = k.removePrefix("log.")
                    val text = v as? String ?: continue
                    when {
                        key == "places" || key.startsWith("sessions") || key.startsWith("active") -> log.putString(key, text)
                        key.startsWith("healthKwh") -> text.toFloatOrNull()?.let { log.putFloat(key, it) }
                        key.startsWith("healthFrom") -> text.toLongOrNull()?.let { log.putLong(key, it) }
                    }
                }
            }
        }
        // The saved trips (trip-history/<car>.json) and the car photos (car_photo_<vin>.jpg), nowhere else.
        val root = ctx.filesDir.canonicalFile
        for (path in files.keys()) {
            val parts = path.split('/')
            val ok = (parts.size == 2 && parts[0] == "trip-history" && parts[1].endsWith(".json") && !parts[1].startsWith(".")) ||
                (parts.size == 1 && parts[0].startsWith("car_photo_"))
            if (!ok) continue
            val bytes = try { android.util.Base64.decode(files.optString(path), android.util.Base64.DEFAULT) } catch (_: Exception) { continue }
            val f = File(root, path).canonicalFile
            if (!f.path.startsWith(root.path + File.separator)) continue
            f.parentFile?.mkdirs(); f.writeBytes(bytes)
        }
        keepBtImports(ctx, cars, values.opt("importedTrips") as? String, values.opt("tripEdits") as? String, sp)
        sp.commit(); log.commit()
        restart(ctx)
        return true
    }

    private fun restart(ctx: Context) {
        // Start again at once, so nothing in memory writes the old settings back over the restored ones.
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (launch != null) {
            val pi = PendingIntent.getActivity(ctx, 7, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).set(AlarmManager.RTC, System.currentTimeMillis() + 600, pi)
        }
        Runtime.getRuntime().exit(0)
    }
}
