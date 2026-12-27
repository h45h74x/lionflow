package no.lionflow.app.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager

/**
 * Charging times: a sleeping phone (Doze, Xiaomi's and Samsung's battery savers) can hold the background check at the
 * end of a charging time back for hours, and the car charges on. This alarm is allowed to wake the phone just after
 * the next charging time starts or ends, and starts the check right away.
 */
object ChargeWindowAlarm {
    private const val REQUEST = 7302

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(ctx, REQUEST,
        Intent(ctx, ChargeWindowAlarmReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun schedule(ctx: Context, inMinutes: Long) {
        val at = System.currentTimeMillis() + inMinutes.coerceAtLeast(1L) * 60_000L
        try {
            (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx))
        } catch (e: Exception) { android.util.Log.w("ChargeWindowAlarm", "couldn't set the alarm", e) }
    }

    fun cancel(ctx: Context) {
        try { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(ctx)) } catch (_: Exception) { }
    }
}

class ChargeWindowAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        // In the log, so a report shows that the phone let the alarm through.
        try { (ctx.applicationContext as no.lionflow.app.LionFlowApp).remote.addLog("charging times: alarm → checking the car") } catch (_: Exception) { }
        // Expedited: runs now even while the phone sleeps (or as a normal check when today's quota is used up).
        WorkManager.getInstance(ctx).enqueueUniqueWork("window_alarm", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<StatusWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build())
    }
}
