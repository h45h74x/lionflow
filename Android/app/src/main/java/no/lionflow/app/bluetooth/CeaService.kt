package no.lionflow.app.bluetooth

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import no.lionflow.app.LionFlowApp
import no.lionflow.app.MainActivity
import no.lionflow.app.R
import no.lionflow.app.api.ApiException
import no.lionflow.app.route.RouteService
import no.lionflow.app.ui.l10n.tr

/** Starts the car link when the phone connects to a Bluetooth car, and stops it when the car is gone. */
class CeaReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext as? LionFlowApp ?: return
        val what = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> "device connected"
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> "device disconnected"
            else -> "other broadcast"
        }
        @Suppress("DEPRECATION")
        val dev: BluetoothDevice = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            else intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return CeaLog.add("$what: ignored, no device given")
        // Leaving is matched against the car being served, so it also works after sign-out or removal.
        if (intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED) CeaService.stopAfterGrace(ctx) { it.deviceAddress == dev.address }
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val cars = CarSources.store().all()
        val car = cars.firstOrNull { it.deviceAddress == dev.address && BtWiring.owns(app.api, it) }
        if (car == null) {
            val why = if (cars.any { it.deviceAddress == dev.address }) "its account is not signed in"
                else "not the device of a stored Bluetooth car (${cars.size} stored)"
            return CeaLog.add("$what: ignored, $why")
        }
        if (!RouteService.hasBluetooth(ctx)) return CeaLog.add("$what: ignored, no Bluetooth permission")
        CeaLog.add("$what: it is the car, starting the service")
        CeaService.start(ctx, car)
    }
}

/** The phone is the server on this link: the car looks for the record every few seconds and connects to it. */
class CeaService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var listener: CeaListener? = null
    @Volatile private var link: CeaLink? = null
    private var serving: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // On the main thread, like onDestroy: no update can follow the removal of the notification.
        scope.launch(Dispatchers.Main) {
            BtSession.state.map { it.connectedVin != null }.distinctUntilChanged().collect {
                if (serving != null) getSystemService(NotificationManager::class.java).notify(ID, notification())
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as LionFlowApp
        val car = intent?.getStringExtra(EXTRA_VIN)?.let { CarSources.store().get(it) }
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(ID, notification())
        } catch (e: Exception) {
            CeaLog.add("service: couldn't go to the foreground: ${CeaLog.error(e)}")
            stopSelf(); return START_NOT_STICKY
        }
        // The car already left (see stopFor): only now, in the foreground, is it safe to stop.
        val left = starting && active == null
        starting = false
        if (left || car == null || !RouteService.hasBluetooth(this)) {
            CeaLog.add("service: stopping, " + when {
                left -> "the car already left"
                car == null -> "no stored car for this start"
                else -> "no Bluetooth permission"
            })
            stopSelf(); return START_NOT_STICKY
        }
        if (job?.isActive == true && serving == car.vin) {
            CeaLog.add("service: already running for this car")
            return START_NOT_STICKY
        }
        CeaLog.add("service: started")
        end() // another car connected: the phone serves the latest one
        serving = car.vin
        active = car
        val l = try { listenerFactory?.invoke() ?: listen() } catch (e: Exception) {
            CeaLog.add("RFCOMM listen failed: ${CeaLog.error(e)}")
            stopSelf(); return START_NOT_STICKY
        }
        CeaLog.add("RFCOMM listening")
        listener = l
        val tokens = BtWiring.tokens(app)
        val tripBackup = TripBackup(SecureBtStorage(applicationContext, TripBackup.FILE))
        job = scope.launch {
            try {
                CeaServer.serve(l, car, packageName, onTrip = { BtWiring.saveTrip(app.api, car, it) },
                    backup = { BtWiring.backupTrip(tripBackup, car.vin, it) }) { carData, rejected ->
                    tokens.tokenFor(car, carData, rejected)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bluetooth off or the permission taken back; nothing to do until the car connects again.
                CeaLog.add("service: link failed: ${CeaLog.error(e)}")
            }
            if (isActive) stopSelf()
        }
        return START_NOT_STICKY
    }

    // shortcut: a missed "disconnected" message leaves the service waiting until Bluetooth is off; add a check if seen.
    override fun onDestroy() {
        CeaLog.add("service: stopped")
        end()
        scope.cancel()
        if (!starting && active?.vin == serving) active = null
        super.onDestroy()
    }

    private fun end() {
        job?.cancel()
        runCatching { listener?.close() }
        runCatching { link?.close() }
    }

    @SuppressLint("MissingPermission")
    private fun listen(): CeaListener {
        val adapter = checkNotNull(getSystemService(BluetoothManager::class.java)?.adapter)
        val server = adapter.listenUsingRfcommWithServiceRecord("CEA", SERVICE)
        return object : CeaListener {
            override fun accept(): CeaLink = wrap(server.accept()).also { link = it }
            override fun close() = server.close()
        }
    }

    @SuppressLint("MissingPermission")
    private fun wrap(s: BluetoothSocket) = object : CeaLink {
        override val address = s.remoteDevice.address
        override val name = s.remoteDevice.name ?: address
        override val input = s.inputStream
        override val output = s.outputStream
        override fun close() = s.close()
    }

    private fun notification() = run {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Car link"), NotificationManager.IMPORTANCE_LOW))
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(if (BtSession.state.value.connectedVin != null) "Connected to your car" else "Waiting for your car"))
            .setContentText(tr("Car link over Bluetooth"))
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 9, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    companion object {
        const val EXTRA_VIN = "vin"
        /** The car the service was last started for; null when it isn't running. */
        @Volatile internal var active: BtCar? = null
        /** Started, but not in the foreground yet. */
        @Volatile internal var starting = false
        /** Replaced in tests. */
        internal var listenerFactory: (() -> CeaListener)? = null

        fun start(ctx: Context, car: BtCar) {
            active = car
            cancelGrace() // the car is back
            starting = true
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, CeaService::class.java).putExtra(EXTRA_VIN, car.vin))
            } catch (e: Exception) {
                CeaLog.add("service: start refused: ${CeaLog.error(e)}")
                active = null // Android refused the start from the background
                starting = false
            }
        }

        /**
         * The car's Bluetooth connection dropped. The socket's read error ends the session, so a trip-end event sent in
         * the last second is still read; the service stops once no session is running after the grace time.
         */
        fun stopAfterGrace(ctx: Context, match: (BtCar) -> Boolean) {
            val car = active ?: return
            if (!match(car)) return
            val app = ctx.applicationContext
            cancelGrace()
            CeaLog.add("service: car disconnected, grace of ${GRACE_MS / 1000} s started")
            val check = object : Runnable {
                override fun run() {
                    if (active?.vin != car.vin) { pending = null; return }
                    if (BtSession.state.value.connectedVin != null) {
                        CeaLog.add("service: grace over, session still reading, waiting")
                        handler.postDelayed(this, GRACE_MS)
                        return
                    }
                    pending = null
                    CeaLog.add("service: grace expired, stopping")
                    stopFor(app) { it.vin == car.vin }
                }
            }
            pending = check
            handler.postDelayed(check, GRACE_MS)
        }

        private fun cancelGrace() {
            pending?.let { handler.removeCallbacks(it); CeaLog.add("service: grace cancelled") }
            pending = null
        }

        /** Stops the link when the served car [match]es: it left, was removed, or its account signed out. */
        fun stopFor(ctx: Context, match: (BtCar) -> Boolean) {
            val car = active ?: return
            if (!match(car)) return
            cancelGrace()
            CeaLog.add("service: stop requested (car left, removed or signed out)")
            active = null
            // Android crashes an app that stops a foreground service before it has called startForeground.
            if (!starting) ctx.stopService(Intent(ctx, CeaService::class.java))
        }
        private const val GRACE_MS = 10_000L
        private val handler get() = Handler(Looper.getMainLooper()) // not cached: a new main Looper per Robolectric test
        private var pending: Runnable? = null
        private const val CHANNEL = "car_link"
        private const val ID = 43
        private val SERVICE: UUID = UUID.fromString("9c551414-03eb-11e7-93ae-92361f002671")

        /** The line shown under the car when the token can't be fetched. Only the HTTP code, never the server's text. */
        fun problemText(e: Exception?): String? = when (e) {
            null -> null
            is ApiException -> "The car token couldn't be fetched (error ${e.code})"
            else -> "The car token couldn't be fetched"
        }
    }
}
