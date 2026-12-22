package no.lionflow.app.route

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.bluetooth.BluetoothManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import no.lionflow.app.LionFlowApp
import no.lionflow.app.MainActivity
import no.lionflow.app.R
import no.lionflow.app.ui.l10n.tr
import java.io.File

/** Starts and stops route recording when the phone connects to / disconnects from the car's Bluetooth. */
class CarBluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext as? LionFlowApp ?: return
        val s = app.settings.value
        if (!s.routeTracking || s.routeBtAddr.isEmpty()) return
        @Suppress("DEPRECATION")
        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            else intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        if (dev?.address != s.routeBtAddr) return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> RouteService.start(ctx)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> RouteService.stop(ctx)
        }
    }
}

/**
 * Records the phone's GPS position to a file while running.
 *
 * It only records while the phone is connected to the car: the "disconnected" broadcast can be missed (the app paused
 * by Android, Bluetooth turned off, the phone restarted), so a check every minute also ends the route when the car is
 * gone, or when the phone hasn't moved for 15 minutes.
 */
class RouteService : Service(), LocationListener {
    private var file: File? = null
    private var startMillis = 0L
    private var last: Location? = null
    private var points = 0
    /** When the last point was taken (or the route started), on the clock that doesn't jump. */
    private var lastMoveAt = 0L
    /** Checks in a row that found the car not connected. */
    private var notConnected = 0
    /** Started by hand (the button in Android Auto or on the phone): runs until stopped by hand or the phone stays still. */
    private var manual = false
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val watchdog = object : Runnable {
        override fun run() {
            if (file == null) return
            // Started by hand, the Bluetooth check doesn't apply: it may be started without the car's Bluetooth chosen.
            notConnected = if (!manual && carConnected(this@RouteService) == false) notConnected + 1 else 0
            val idle = SystemClock.elapsedRealtime() - lastMoveAt > IDLE_MS
            // Two checks in a row, so a short Bluetooth hiccup during a drive doesn't split the route.
            if (notConnected >= 2 || idle) {
                finish()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            handler.postDelayed(this, CHECK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { finish(); stopSelf(); return START_NOT_STICKY }
        if (file != null) return START_NOT_STICKY
        // Started again by Android after it stopped the app, without a new connection to the car: don't record.
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        val n = notification(tr("Recording route"), tr("LionFlow is saving your route while connected to the car"))
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(ID, n)
        } catch (e: Exception) {
            stopSelf(); return START_NOT_STICKY
        }
        if (!hasLocation(this)) { stopSelf(); return START_NOT_STICKY }
        startMillis = System.currentTimeMillis()
        file = File(Routes.dir(this), "rec-$startMillis.part").also { it.writeText("") }
        manual = intent.getBooleanExtra(EXTRA_MANUAL, false)
        lastMoveAt = SystemClock.elapsedRealtime(); notConnected = 0
        recording.value = true
        listen()
        handler.postDelayed(watchdog, CHECK_MS)
        // Never started again by Android on its own: a new route only starts with a new connection to the car.
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun listen() {
        val lm = getSystemService(LocationManager::class.java)
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3_000L, 10f, this, Looper.getMainLooper()) } catch (_: Exception) {}
    }

    override fun onLocationChanged(loc: Location) {
        if (loc.hasAccuracy() && loc.accuracy > 40f) return
        val prev = last
        if (prev != null && prev.distanceTo(loc) < 8f) return
        last = loc
        lastMoveAt = SystemClock.elapsedRealtime()
        points++
        file?.appendText("${loc.latitude},${loc.longitude},${loc.time}\n")
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    /** Keeps the route if it's a real drive, under a name that holds start, end and distance. */
    private fun finish() {
        handler.removeCallbacks(watchdog)
        try { getSystemService(LocationManager::class.java).removeUpdates(this) } catch (_: Exception) {}
        // Where the phone is as the drive ends: the car is parked here (for cars that don't send their position).
        last?.let { PhonePark.save(this, it.latitude, it.longitude, it.time) }
        val f = file ?: return
        file = null
        recording.value = false
        val pts = Routes.points(f)
        val km = Routes.distanceKm(pts)
        if (pts.size >= 3 && km >= 0.3) {
            // The name holds the GPS times of the first and last point. When those are off (some phones give a GPS
            // time years behind), use the phone's own clock instead, so the route is still matched to its trip.
            val now = System.currentTimeMillis()
            var a = pts.first().third
            var b = pts.last().third
            if (a < startMillis - 10 * 60_000 || a > now + 10 * 60_000 || b < a || b > now + 10 * 60_000) { a = startMillis; b = now }
            f.renameTo(File(Routes.dir(this), "$a-$b-${String.format(java.util.Locale.US, "%.2f", km)}.csv"))
        } else f.delete()
    }

    override fun onDestroy() {
        finish()
        super.onDestroy()
    }

    private fun notification(title: String, text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Route recording"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 7, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(text)
            .setOngoing(true).setContentIntent(open)
            .build()
    }

    companion object {
        const val CHANNEL = "route_recording"
        const val ID = 41
        const val ACTION_STOP = "no.lionflow.app.ROUTE_STOP"
        private const val EXTRA_MANUAL = "manual"

        /** True while a route is being recorded (the record button in Android Auto and on the phone show it). */
        val recording = kotlinx.coroutines.flow.MutableStateFlow(false)
        private const val CHECK_MS = 60_000L
        private const val IDLE_MS = 15 * 60_000L

        /**
         * Is the phone connected to the car's Bluetooth right now? Null when Android won't say (no permission, or
         * the hidden isConnected() isn't there): then only the connect and disconnect messages count, as before.
         */
        @SuppressLint("MissingPermission")
        fun carConnected(ctx: Context): Boolean? {
            val addr = (ctx.applicationContext as? LionFlowApp)?.settings?.value?.routeBtAddr ?: return null
            if (addr.isEmpty() || !hasBluetooth(ctx)) return null
            return try {
                val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
                if (!adapter.isEnabled) return false
                val dev = adapter.getRemoteDevice(addr)
                BluetoothDevice::class.java.getMethod("isConnected").invoke(dev) as? Boolean
            } catch (_: Exception) { null }
        }

        fun hasLocation(ctx: Context) =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        fun hasBackgroundLocation(ctx: Context) = Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

        fun hasBluetooth(ctx: Context) = Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        fun start(ctx: Context, manual: Boolean = false) {
            if (!hasLocation(ctx)) return
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, RouteService::class.java).putExtra(EXTRA_MANUAL, manual))
            } catch (e: Exception) {
                // Android may refuse to start from the background; let the user start it with one tap.
                askToStart(ctx)
            }
        }

        fun stop(ctx: Context) {
            try { ctx.startService(Intent(ctx, RouteService::class.java).setAction(ACTION_STOP)) } catch (_: Exception) {
                ctx.stopService(Intent(ctx, RouteService::class.java))
            }
        }

        /**
         * The record button (Android Auto and the phone): starts recording this drive's route by hand, or stops the
         * recording that is running. False when location isn't allowed, so nothing could start.
         */
        fun toggle(ctx: Context): Boolean {
            if (recording.value) { stop(ctx); return true }
            if (!hasLocation(ctx)) return false
            start(ctx, manual = true)
            return true
        }

        private fun askToStart(ctx: Context) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Route recording"), NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(ctx, 8, Intent(ctx, MainActivity::class.java).setAction(ACTION_START_FROM_TAP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(ID + 1, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(tr("Connected to your car"))
                .setContentText(tr("Tap to record this drive's route"))
                .setAutoCancel(true).setContentIntent(open).build())
        }

        const val ACTION_START_FROM_TAP = "no.lionflow.app.ROUTE_START_TAP"
    }
}
