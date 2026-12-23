package no.lionflow.app.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import no.lionflow.app.LionFlowApp
import no.lionflow.app.model.ChargeTimes
import no.lionflow.app.model.PlugInReminder
import no.lionflow.app.model.VehicleStatus
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** The plug-in reminder's background part: a status check at the chosen time, and the notification itself. */
object PlugInCheck {
    const val NOTIFY_ID = 11
    private const val WORK = "plugin_reminder"
    private const val K_DAY = "plugInDay"

    /**
     * A status check just after the chosen time. [replace]: after the time was changed in Settings. From the
     * background checks it only adds one when none is waiting (so a running reminder check never cancels itself).
     */
    fun schedule(ctx: Context, replace: Boolean) {
        val s = (ctx.applicationContext as LionFlowApp).settings.value
        val wm = WorkManager.getInstance(ctx)
        if (!s.notifyPlugIn) { if (replace) wm.cancelUniqueWork(WORK); return }
        val delay = ChargeTimes.minutesUntil(ChargeWindow.minutesNow(), s.plugInAt) + 1L
        wm.enqueueUniqueWork(WORK, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<StatusWorker>().setInitialDelay(delay, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }

    /** The notification's text when it is time for today's reminder and the car needs plugging in, else null. */
    fun check(app: LionFlowApp, st: VehicleStatus): String? {
        val s = app.settings.value
        if (!s.notifyPlugIn) return null
        val day = PlugInReminder.dueDay(ChargeWindow.minutesNow(), LocalDate.now().toEpochDay(), s.plugInAt,
            app.settings.raw(K_DAY).toLongOrNull()) ?: return null
        if (!PlugInReminder.needsPlugging(st.energyType, st.plugged, st.batteryPct, s.plugInBelowPct)) return null
        app.settings.setRaw(K_DAY, day.toString())
        return "The battery is at ${st.batteryPct?.toInt()} % and the car isn't plugged in."
    }
}
