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
 * While the car charges towards LionFlow's charge limit, a sleeping phone (Doze, or Samsung's "sleeping apps") can
 * hold the background checks back for hours, and the car charges on to 100 %. This alarm is allowed to wake the
 * phone: shortly before the limit should be reached, and at least every 20 minutes. It starts the check right away.
 * Also used while charging or pre-heating with the "Charging complete" or "Pre-heating finished" alert on.
 */
object ChargeLimitAlarm {
    private const val REQUEST = 7301

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(ctx, REQUEST,
        Intent(ctx, ChargeLimitAlarmReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun schedule(ctx: Context, inMs: Long) {
        val at = System.currentTimeMillis() + inMs.coerceIn(4 * 60_000L, 20 * 60_000L)
        try {
            (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx))
        } catch (e: Exception) { android.util.Log.w("ChargeLimitAlarm", "couldn't set the alarm", e) }
    }

    fun cancel(ctx: Context) {
        try { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(ctx)) } catch (_: Exception) { }
    }
}

class ChargeLimitAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        // Expedited: runs now even while the phone sleeps (or as a normal check when today's quota is used up).
        WorkManager.getInstance(ctx).enqueueUniqueWork("charge_follow", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<StatusWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build())
    }
}
