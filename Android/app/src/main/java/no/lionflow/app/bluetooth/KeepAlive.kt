package no.lionflow.app.bluetooth

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import no.lionflow.app.LionFlowApp
import no.lionflow.app.MainActivity
import no.lionflow.app.R
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.model.Brand
import no.lionflow.app.ui.l10n.tr

/** A Bluetooth car causes no other server calls, so this keeps its account's sign-in from going stale. */
object KeepAlive {
    /** One car per account to renew. With "Remember me" off the user asked not to stay signed in: nothing is renewed. */
    fun carsToRenew(cars: List<BtCar>, rememberMe: Boolean, owns: (BtCar) -> Boolean): List<BtCar> =
        if (!rememberMe) emptyList() else cars.filter(owns).distinctBy { it.customerId }

    /** A failure for one account doesn't stop the others. Returns how many were renewed. */
    suspend fun renewAll(cars: List<BtCar>, renew: suspend (BtCar) -> Unit, onSignedOut: (BtCar) -> Unit = {}): Int =
        cars.count { car ->
            try {
                renew(car); true
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthExpiredException) {
                CeaLog.add("background renewal: sign-in no longer accepted")
                onSignedOut(car); false
            } catch (e: Exception) {
                CeaLog.add("background renewal failed: ${CeaLog.error(e)}")
                false // no network or a busy server: still signed in, next run tries again
            }
        }

    /** The server no longer accepts the sign-in of [car]'s account. */
    fun askToSignIn(ctx: Context, car: BtCar) {
        val open = PendingIntent.getActivity(ctx, 10, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, LionFlowApp.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr("Signed out — please sign in again"))
            .setContentText(Brand.of(car.brand).display)
            .setAutoCancel(true).setContentIntent(open).build()
        // Without the notification permission Android drops it; the app shows the sign-in screen anyway.
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(44, n) }
    }

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<KeepAliveWorker>(12, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("bt-keepalive", ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

class KeepAliveWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as LionFlowApp
        val cars = KeepAlive.carsToRenew(CarSources.store().all(), app.settings.value.rememberMe) { BtWiring.owns(app.api, it) }
        if (cars.isEmpty()) return Result.success()
        val renewed = KeepAlive.renewAll(cars, { car ->
            BtWiring.profileFor(app.api, car)?.let { app.api.renewProfile(it, car.brand, car.country) }
        }) { KeepAlive.askToSignIn(applicationContext, it) }
        CeaLog.add("background renewal: $renewed of ${cars.size} account(s) ok")
        return Result.success()
    }
}
