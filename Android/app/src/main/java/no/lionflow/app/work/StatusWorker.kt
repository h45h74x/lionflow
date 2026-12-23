package no.lionflow.app.work

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import no.lionflow.app.LionFlowApp
import no.lionflow.app.MainActivity
import no.lionflow.app.R
import org.json.JSONObject

/**
 * Checks the car every ~30 minutes in the background (Android decides the exact timing)
 * and posts the notifications the user switched on in Settings.
 */
class StatusWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    /** Only asked for on Android 11 and older, when the charge limit's alarm runs this check right away. */
    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo {
        val ch = "charge_limit_check"
        val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
        nm?.createNotificationChannel(android.app.NotificationChannel(ch, no.lionflow.app.ui.l10n.tr("Charge limit"), android.app.NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(applicationContext, ch).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("LionFlow").setContentText(no.lionflow.app.ui.l10n.tr("Getting car status…"))
            .setPriority(NotificationCompat.PRIORITY_LOW).setSilent(true).build()
        return androidx.work.ForegroundInfo(21, n)
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as LionFlowApp
        val s = app.settings.value
        val anyOn = s.notifyChargeDone || s.notifyChargeStopped || s.notifyPreheat || s.notifyUnlocked || s.notifyLowBattery || s.notifyService
        if (!app.api.isSignedIn) return Result.success()
        val vehicle = app.api.cachedVehicle() ?: return Result.success()
        return try {
            var st = no.lionflow.app.model.ChargePower.record(app.api.readStatus(vehicle))
            // LionFlow's charge limit needs fresh numbers, but some cars (seen on an e-208) stop reporting while they
            // charge, and then charged on to 100 %. When the last report is over 15 minutes old, wake the car for a
            // new one (at most every 10 minutes).
            if (s.chargeLimitOn && st.isCharging && app.remote.isSetUp && (st.batteryPct ?: 100.0) < s.chargeLimitPct) {
                val now = System.currentTimeMillis()
                val lastWake = app.settings.raw("limitWakeAt").toLongOrNull() ?: 0L
                if (now - (st.updatedAtMillis ?: now) > 15 * 60_000L && now - lastWake > 10 * 60_000L) {
                    app.settings.setRaw("limitWakeAt", now.toString())
                    try {
                        Waker.wake(app, force = true)
                        st = no.lionflow.app.model.ChargePower.record(app.api.readStatus(vehicle))
                        app.remote.addLog("charge limit: no report for ${(now - (st.updatedAtMillis ?: now)) / 60_000} min → woke the car, now ${st.batteryPct?.toInt()} %")
                    } finally { app.remote.disconnect() }
                }
            }
            no.lionflow.app.widget.WidgetData.save(applicationContext, st)
            // While charging, check again in ~10 minutes so the charging log gets a good start/end.
            // LionFlow's own charge limit.
            // While pre-heating, a plugged-in car shows "charging" (the grid powers the heater): leave charging alone then.
            // Only one charging action per check, so commands don't run into each other.
            if (st.energyType != "Fuel" && !st.preconditioningOn) run {
                ChargeLimit.check(app, st)?.let { msg -> notify(7, "Charge limit", msg); return@run }
                if (ChargeLimit.restoreWhenUnplugged(app, st)) return@run
                ChargeLimit.force(app, st)?.let { msg -> if (msg.isNotBlank()) notify(7, "Charge limit", msg); return@run }
                ChargeLimit.recheck(app, st)?.let { msg -> notify(7, "Charge limit", msg); return@run }
                ChargeWindow.check(app, st)?.let { msg -> notify(8, "Charging times", msg); return@run }
                ChargeRightAway.check(app, st)?.let { msg -> notify(8, "Charging", msg) }
            }
            if (st.energyType != "Fuel") ChargeWindow.schedule(app)
            if (st.isCharging) {
                val near = s.chargeLimitOn && (st.batteryPct ?: 0.0) >= s.chargeLimitPct - 6
                androidx.work.WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    "charge_follow", androidx.work.ExistingWorkPolicy.REPLACE,
                    androidx.work.OneTimeWorkRequestBuilder<StatusWorker>()
                        .setInitialDelay(if (near) 4L else 10L, java.util.concurrent.TimeUnit.MINUTES)
                        .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                        .build())
            }
            // While pre-heating, check again in ~10 minutes so "Pre-heating finished" comes soon after it ends.
            if (st.preconditioningOn && s.notifyPreheat) {
                androidx.work.WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    "precond_follow", androidx.work.ExistingWorkPolicy.REPLACE,
                    androidx.work.OneTimeWorkRequestBuilder<StatusWorker>()
                        .setInitialDelay(10L, java.util.concurrent.TimeUnit.MINUTES)
                        .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                        .build())
            }
            // Charging towards LionFlow's limit: make sure a check comes in time even when the phone sleeps deeply.
            // The same while charging or pre-heating with "Charging complete" or "Pre-heating finished" on: a
            // sleeping phone (Xiaomi, Samsung) otherwise holds those checks back, and the alert comes late.
            val kw = no.lionflow.app.model.ChargePower.reading(st)?.kw ?: 0.0
            if (st.energyType != "Fuel" && s.chargeLimitOn && st.isCharging && app.remote.isSetUp && (st.batteryPct ?: 100.0) < s.chargeLimitPct) {
                val toLimitMin = if (kw > 0.5) (s.chargeLimitPct - (st.batteryPct ?: 0.0)) / 100.0 * no.lionflow.app.model.ChargePower.usableKwh(st) / kw * 60.0 else 20.0
                ChargeLimitAlarm.schedule(applicationContext, ((toLimitMin - 3.0) * 60_000.0).toLong())
            } else if (st.preconditioningOn && s.notifyPreheat) {
                ChargeLimitAlarm.schedule(applicationContext, 10 * 60_000L)
            } else if (st.isCharging && s.notifyChargeDone) {
                val toFullMin = if (kw > 0.5) (100.0 - (st.batteryPct ?: 0.0)) / 100.0 * no.lionflow.app.model.ChargePower.usableKwh(st) / kw * 60.0 else 20.0
                ChargeLimitAlarm.schedule(applicationContext, ((toFullMin - 3.0) * 60_000.0).toLong())
            } else ChargeLimitAlarm.cancel(applicationContext)
            // Plug-in reminder: once a day, at the time chosen, if the car isn't plugged in and the battery is low.
            PlugInCheck.check(app, st)?.let { notify(PlugInCheck.NOTIFY_ID, "Plug in the car", it) }
            if (s.notifyPlugIn) PlugInCheck.schedule(app, replace = false)
            if (!anyOn) return Result.success()
            val prev = JSONObject(app.settings.notifySnapshot)
            val now = System.currentTimeMillis()

            val prevCharging = prev.optString("charging")
            if (s.notifyChargeDone && prevCharging == "InProgress" && st.chargingStatus == "Finished")
                notify(1, "Charging complete", "Battery at ${st.batteryPct?.toInt() ?: "?"} %.")
            if (s.notifyChargeStopped && prevCharging == "InProgress" && (st.chargingStatus == "Stopped" || st.chargingStatus == "Failure"))
                notify(2, "Charging stopped", "Charging was interrupted at ${st.batteryPct?.toInt() ?: "?"} %.")
            if (s.notifyPreheat && prev.optBoolean("precond") && !st.preconditioningOn)
                notify(3, "Pre-heating finished", "Your car should be warm and ready.")

            // Only count as parked if the car isn't moving and hasn't driven since the last check.
            val odo = st.odometerKm ?: -1.0
            val prevOdo = prev.optDouble("odo", -1.0)
            val drove = odo >= 0 && prevOdo >= 0 && kotlin.math.abs(odo - prevOdo) > 0.05
            fun parkedUnlocked(x: no.lionflow.app.model.VehicleStatus) = x.locked == false && x.ignition == "Stop" && !x.moving
            val keep = !drove && prev.optLong("unlockedSince", 0L) > 0
            var unlockedSince = if (parkedUnlocked(st)) (if (keep) prev.optLong("unlockedSince") else now) else 0L
            // When the car first reported "unlocked" while parked (the report's own time, not this check's).
            var unlockedReport = if (unlockedSince > 0) (if (keep) prev.optLong("unlockedReport", 0L) else 0L).takeIf { it > 0 } ?: (st.updatedAtMillis ?: now) else 0L
            var asked = unlockedSince > 0 && keep && prev.optBoolean("unlockedAsked")
            var warned = unlockedSince > 0 && keep && prev.optBoolean("unlockedNotified")
            // The cloud keeps the car's last report, and locking as you walk away is often only reported when the car
            // wakes again. So an "unlocked" from before you locked can linger for hours. Only warn when a report from
            // 10+ minutes after the first one still says unlocked. When the car has gone quiet, ask it once (not while
            // its 12 V battery is low).
            fun confirmed(x: no.lionflow.app.model.VehicleStatus) = (x.updatedAtMillis ?: 0L) - unlockedReport >= 10 * 60_000L
            if (s.notifyUnlocked && unlockedSince > 0 && !warned && now - unlockedSince > 10 * 60_000 && !confirmed(st) && !asked && app.remote.isSetUp) {
                asked = true
                try {
                    if (Waker.wake(app, spare12V = true)) {
                        st = app.api.readStatus(vehicle)
                        app.remote.addLog("car left unlocked? asked the car: ${if (st.locked == true) "locked" else if (st.locked == false) "unlocked" else "no answer"}")
                    }
                } catch (_: Exception) {
                } finally { app.remote.disconnect() }
                if (!parkedUnlocked(st)) { unlockedSince = 0L; unlockedReport = 0L; asked = false }
                else if ((st.updatedAtMillis ?: 0L) > unlockedReport) unlockedReport = minOf(unlockedReport, (st.updatedAtMillis ?: 0L) - 10 * 60_000L)
            }
            if (s.notifyUnlocked && unlockedSince > 0 && !warned && now - unlockedSince > 10 * 60_000 && confirmed(st)) {
                warned = true
                notify(4, "Car left unlocked", "Your car has been parked unlocked for a while.")
            }

            val lowNow = st.energyType != "Fuel" && (st.batteryPct ?: 100.0) < 20.0
            if (s.notifyLowBattery && lowNow && !prev.optBoolean("low"))
                notify(5, "Low battery", "Battery is at ${st.batteryPct?.toInt()} %.")

            val serviceSoon = (st.kmToService ?: Double.MAX_VALUE) < 1000 || (st.daysToService ?: Double.MAX_VALUE) < 30
            if (s.notifyService && serviceSoon && !prev.optBoolean("service"))
                notify(6, "Service coming up", "Your next service is due soon.")

            app.settings.notifySnapshot = JSONObject()
                .put("charging", st.chargingStatus ?: "")
                .put("precond", st.preconditioningOn)
                .put("unlockedSince", unlockedSince)
                .put("unlockedReport", unlockedReport)
                .put("unlockedAsked", asked)
                .put("odo", odo)
                .put("unlockedNotified", unlockedSince > 0 && warned)
                .put("low", lowNow)
                .put("service", serviceSoon)
                .toString()
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    private fun notify(id: Int, title: String, text: String) {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, LionFlowApp.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(no.lionflow.app.ui.l10n.tr(title))
            .setContentText(no.lionflow.app.ui.l10n.tr(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (_: SecurityException) {
        }
    }
}
