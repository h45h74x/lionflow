package no.lionflow.app.work

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import no.lionflow.app.LionFlowApp
import no.lionflow.app.R
import no.lionflow.app.ui.l10n.tr
import java.util.concurrent.TimeUnit

/** Wakes the car from the background (never by default) and says so with a small heads-up. */
object Waker {
    private const val CHANNEL = "car_wake"

    /** Small, silent notice that disappears by itself. */
    fun headsUp(ctx: Context, text: String) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = NotificationManagerCompat.from(ctx)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, tr("Waking the car"), android.app.NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("LionFlow").setContentText(tr(text)).setTimeoutAfter(20_000).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_LOW).build()
        try { nm.notify(20, n) } catch (_: SecurityException) { }
    }

    /**
     * Sends the wake-up and waits (briefly) until the car answers. False if remote control isn't set up, or if
     * [spare12V] and the 12 V battery is low. [force]: also when earlier wake-ups went unanswered (the pause after
     * those is for the car's sake when nothing depends on it; the charge limit can't wait two hours).
     */
    suspend fun wake(app: LionFlowApp, spare12V: Boolean = false, force: Boolean = false): Boolean {
        if (!app.remote.isSetUp) return false
        app.remote.warmUp()
        val awake = CompletableDeferred<Unit>()
        val sent = app.remote.preWake(0L, force = force, spare12V = spare12V) { awake.complete(Unit) }
        if (sent) withTimeoutOrNull(25_000) { awake.await() }
        return sent
    }

    /** Wake, read the status, update the widget. */
    suspend fun wakeAndRefresh(app: LionFlowApp, logAs: String? = null) {
        val vehicle = app.api.cachedVehicle() ?: return
        val sent = wake(app, spare12V = true)
        // In the log, so a report shows whether Android ran the background wake-up at all, and what came of it.
        logAs?.let { app.remote.addLog("$it: ${if (sent) "sent" else "not sent (paused after unanswered wake-ups, or not possible right now)"}") }
        val st = no.lionflow.app.model.ChargePower.record(app.api.readStatus(vehicle))
        no.lionflow.app.widget.WidgetData.save(app, st)
        app.remote.disconnect()
    }

    fun schedule(app: LionFlowApp) {
        val wm = androidx.work.WorkManager.getInstance(app)
        val h = app.settings.value.bgWakeHours
        if (h <= 0) wm.cancelUniqueWork("wake-bg") else wm.enqueueUniquePeriodicWork(
            "wake-bg", androidx.work.ExistingPeriodicWorkPolicy.UPDATE,
            androidx.work.PeriodicWorkRequestBuilder<WakeWorker>(h.toLong(), TimeUnit.HOURS).setInputData(androidx.work.workDataOf("src" to "bg"))
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build())
        wm.cancelUniqueWork("wake-widget")
    }
}

class WakeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as LionFlowApp
        val s = app.settings.value
        if (!app.api.isSignedIn || !app.remote.isSetUp) return Result.success()
        if (s.bgWakeHours <= 0) return Result.success()
        // Don't drain a weak 12 V battery further: no wake-up (and no notice) until a reading shows it has recovered.
        app.remote.low12V()?.let { v ->
            app.remote.addLog("12 V battery low (${no.lionflow.app.model.Battery12.label(v)}) · background wake-up skipped")
            // A plain read doesn't wake the car, and picks up a recovered battery.
            try { app.api.cachedVehicle()?.let { car -> no.lionflow.app.widget.WidgetData.save(app, no.lionflow.app.model.ChargePower.record(app.api.readStatus(car))) } } catch (_: Exception) { }
            return Result.success()
        }
        // "Only while plugged in": a plain read (it doesn't wake the car) says whether the car is plugged in.
        if (s.bgWakePluggedOnly) {
            val car = app.api.cachedVehicle() ?: return Result.success()
            val st = try { no.lionflow.app.model.ChargePower.record(app.api.readStatus(car)) } catch (e: Exception) {
                app.remote.addLog("background wake-up skipped: couldn't read whether the car is plugged in (${no.lionflow.app.api.Http.describe(e)})")
                return Result.success()
            }
            no.lionflow.app.widget.WidgetData.save(app, st)
            if (!st.plugged) {
                app.remote.addLog("background wake-up skipped: the car isn't plugged in")
                return Result.success()
            }
        }
        Waker.headsUp(app, "Waking your car to update LionFlow")
        return try {
            Waker.wakeAndRefresh(app, "background wake-up (every ${s.bgWakeHours} h)")
            // The car has just answered: run the full check now (charging times, charge limit), so a phone that lets
            // only this wake-up through still stops charging when a charging time has ended.
            if (s.chargeWindowOn || s.chargeLimitOn) androidx.work.WorkManager.getInstance(app).enqueueUniqueWork("after_wake",
                androidx.work.ExistingWorkPolicy.REPLACE, androidx.work.OneTimeWorkRequestBuilder<StatusWorker>()
                    .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build())
            Result.success()
        } catch (e: Exception) {
            app.remote.addLog("background wake-up failed: ${no.lionflow.app.api.Http.describe(e)}")
            Result.success()
        }
    }
}
