package no.lionflow.app.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import no.lionflow.app.data.SecureStore
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext

sealed class CommandResult {
    data object Success : CommandResult()
    /** The car has received the command; the final answer arrives later via [Tracker.onFinal]. */
    data object Delivered : CommandResult()
    data class Failed(val reason: String) : CommandResult()
}

/** Follows one command: progress lines while waiting, and the car's final answer if it comes after we stopped waiting. */
class Tracker(val onProgress: (String) -> Unit = {}, val onFinal: (CommandResult) -> Unit = {})

/**
 * Remote commands (lock, climate, charging, horn, lights) go over MQTT, exactly like the
 * MyPeugeot app. The MQTT password is a short-lived token obtained with a one-time password
 * from [Otp]; a refresh token (valid ~3 days) avoids asking for new OTPs too often.
 */
class RemoteControl(private val api: StellantisApi, private val secure: SecureStore) {

    // Tests put their own in these.
    internal var newClient = { MqttClient("ssl://mwa.mpsa.com:8885", "", MemoryPersistence()) }
    internal var pause: suspend (Long) -> Unit = { delay(it) }
    internal var carStatus: suspend (Vehicle) -> no.lionflow.app.model.VehicleStatus = { api.readStatus(it) }

    /** The car and account a command is for: the ones selected when it was asked for, however long it then takes. */
    class Target internal constructor(val vin: String?, val customer: String?, val profile: String)

    /** The selected car, to keep for a command and what follows it. */
    fun target() = Target(api.cachedVehicle()?.vin, api.customerId, api.profile)

    /** The car of [car], while it is still the selected one. */
    fun selected(car: Target) = api.cachedVehicle()?.takeIf { it.vin == car.vin }

    private fun requireAccount(car: Target) {
        if (api.profile != car.profile || api.customerId != car.customer) throw ApiException(0, "Stopped: you switched to another account")
    }

    private val lock = Mutex()
    private var client: MqttClient? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val progress = ConcurrentHashMap<String, (String) -> Unit>()
    private val wakeWaiters = ConcurrentHashMap<String, (String) -> Unit>()
    private val finals = ConcurrentHashMap<String, (CommandResult) -> Unit>()
    private val services = ConcurrentHashMap<String, String>()
    // First tries that the car has received (903): an answer that follows within seconds lands here too, so a "500"
    // can be sent again instead of shown as a failure.
    private val quick = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val reasons = ConcurrentHashMap<String, String>()
    private val peugeotReasons = ConcurrentHashMap<String, String>()
    private val wakeIds = ConcurrentHashMap.newKeySet<String>()
    /** The car each request went to, by correlation id. Never emptied: one short entry per command sent. */
    private val cars = ConcurrentHashMap<String, String>()
    @Volatile private var wakeDone: CompletableDeferred<Unit>? = null

    /**
     * Last answers from the car and what LionFlow did in the background (charge limit, wake-ups), newest first. Kept
     * across restarts, so a report sent in the morning still shows what happened during the night.
     */
    val log = java.util.concurrent.ConcurrentLinkedDeque<String>(
        try { secure.get(K_LOG, "")?.split('\n')?.filter { it.isNotBlank() } ?: emptyList() } catch (_: Exception) { emptyList() })
    fun addLog(line: String) {
        val t = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date())
        log.addFirst("$t  ${line.replace('\n', ' ')}")
        while (log.size > LOG_LINES) log.pollLast()
        try { secure.put(K_LOG, log.joinToString("\n"), "") } catch (_: Exception) { }
    }
    @Volatile private var lastWake = 0L
    // When the car doesn't answer wake-ups (asleep connection, or "busy with another request"), stop
    // asking so often: piling up requests doesn't help and can keep the car's queue busy.
    @Volatile private var wakePauseUntil = 0L
    @Volatile private var wakePauseMs = 0L
    /** The 12 V battery's last reading when it is low (see [no.lionflow.app.model.Battery12]), else null. */
    @Volatile var low12V: () -> Double? = { null }
    @Volatile private var lowLogged = 0L

    val isSetUp: Boolean get() = secure.get(K_OTP) != null

    /** Activate remote control with the SMS code and the MyPeugeot security code. */
    suspend fun activate(smsCode: String, pin: String) {
        val deviceId = (api.currentAccessToken() ?: Otp.randomHex(8)).take(16)
        val otp = Otp(Otp.MACID, deviceId)
        otp.activate(smsCode.trim(), pin.trim())
        secure.put(K_OTP, otp.toJson())
        secure.put(K_PIN, pin.trim())
        // A new setup (perhaps after a new subscription): every command gets a new chance.
        forgetUnsupported()
        // Trade a first OTP for an MQTT token so the setup is verified end-to-end.
        // Peugeot sometimes rejects the very first code right after activation, so try a few fresh codes.
        var last: Exception? = null
        for (i in 0 until 3) {
            try { passwordGrant(otp); return } catch (e: ApiException) {
                last = e
                if (e.code != 400) break
                kotlinx.coroutines.delay(2_000)
            }
        }
        // Don't leave a half-finished setup behind: the user can start over with a new SMS.
        secure.put(K_OTP, null); secure.put(K_PIN, null)
        throw last ?: ApiException(0, "Activation failed")
    }

    /** Local check of the security code before a remote action (fingerprint can replace it). */
    fun checkPin(pin: String): Boolean = secure.get(K_PIN)?.let { it == pin } ?: false
    val hasPin: Boolean get() = secure.get(K_PIN) != null

    private suspend fun passwordGrant(otp: Otp) {
        val code = otp.nextCode()
        secure.put(K_OTP, otp.toJson())
        val j = api.mqttToken(JSONObject().put("grant_type", "password").put("password", code))
        saveToken(j, withRefresh = true)
    }

    private fun saveToken(j: JSONObject, withRefresh: Boolean) {
        val access = j.str("access_token") ?: throw ApiException(0, "No remote-control token in response")
        secure.put(K_MQTT_ACCESS, access)
        val exp = System.currentTimeMillis() + j.optLong("expires_in", 3600L) * 1000
        secure.put(K_MQTT_EXP, exp.toString())
        val refresh = j.str("refresh_token")
        if (refresh != null) {
            secure.put(K_MQTT_REFRESH, refresh)
            if (withRefresh || secure.get(K_MQTT_REFRESH_EXP) == null) {
                secure.put(K_MQTT_REFRESH_EXP, (System.currentTimeMillis() + 3L * 24 * 3600 * 1000).toString())
            }
        }
    }

    private suspend fun ensureToken(force: Boolean, marginMs: Long = 60_000) {
        val exp = secure.get(K_MQTT_EXP)?.toLongOrNull() ?: 0L
        if (!force && secure.get(K_MQTT_ACCESS) != null && System.currentTimeMillis() < exp - marginMs) return
        val refreshExp = secure.get(K_MQTT_REFRESH_EXP)?.toLongOrNull() ?: 0L
        val refresh = secure.get(K_MQTT_REFRESH)
        if (refresh != null && System.currentTimeMillis() < refreshExp) {
            try {
                saveToken(api.mqttToken(JSONObject().put("grant_type", "refresh_token").put("refresh_token", refresh)), withRefresh = false)
                return
            } catch (_: ApiException) { /* fall through to a fresh OTP */ }
        }
        val otpJson = secure.get(K_OTP) ?: throw ApiException(0, "Remote control isn't set up yet")
        val otp = Otp.fromJson(otpJson)
        try {
            passwordGrant(otp)
        } catch (e: Exception) {
            if (refresh != null) {
                saveToken(api.mqttToken(JSONObject().put("grant_type", "refresh_token").put("refresh_token", refresh)), withRefresh = false)
            } else throw e
        }
    }

    private suspend fun connect(): MqttClient = withContext(Dispatchers.IO) {
        client?.let { if (it.isConnected) return@withContext it }
        try { client?.close() } catch (_: Exception) {}
        // Peugeot's broker only accepts an empty client id (the server assigns one), like the MyPeugeot app.
        val c = newClient()
        val opts = MqttConnectOptions().apply {
            userName = "IMA_OAUTH_ACCESS_TOKEN"
            password = (secure.get(K_MQTT_ACCESS) ?: "").toCharArray()
            isCleanSession = true
            keepAliveInterval = 120
            connectionTimeout = 20
            mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
            socketFactory = SSLContext.getDefault().socketFactory
        }
        c.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            override fun messageArrived(topic: String?, message: MqttMessage?) {
                val body = message?.payload?.toString(Charsets.UTF_8) ?: return
                val data = try { JSONObject(body) } catch (_: Exception) { return }
                if (topic?.startsWith(EVENTS) == true) {
                    no.lionflow.app.model.UnlockedAlert.doorReport(data)?.let { doorReport = it }
                    return
                }
                val id = data.optString("correlation_id")
                val code = data.str("return_code") ?: data.str("process_code") ?: return
                val svc = services[id] ?: if (id in wakeIds) "/VehCharge/state (wake)" else "?"
                addLog("$svc → $code" + (data.str("reason")?.let { " · $it" } ?: "") + (data.optJSONObject("resp_data")?.let { " · resp_data=$it" } ?: ""))
                // A pre-wake: the car is reachable once it's forwarded (903) or finished.
                if (id in wakeIds) {
                    if (code == "903" || code !in IN_PROGRESS) wakeDone?.complete(Unit)
                    if (code !in IN_PROGRESS) {
                        noteWakeAnswer(code)
                        wakeIds.remove(id)
                        val answer = if (code == "400" && data.optString("reason").contains("no.matching.service.key")) "not_compatible" else code
                        // Petrol cars (and some subscriptions) don't take the wake-up: stop sending it to this car.
                        if (answer == "not_compatible") markUnsupported(WAKE, cars[id])
                        wakeWaiters.remove(id)?.invoke(answer)
                    }
                    return
                }
                // 900 = accepted, 901 = car asleep (being woken), 902 = checking state, 903 = delivered to the car.
                if (code == "900" || code == "901" || code == "902") {
                    progress[id]?.invoke(when (code) { "900" -> "Sent to Peugeot…"; "901" -> "Waking the car…"; else -> "Checking the car…" })
                    return
                }
                if (code == "903") {
                    progress[id]?.invoke("Car received it")
                    pending[id]?.complete("903")
                    return
                }
                val reason = data.optString("reason")
                var finalCode = if (code == "400" && reason.contains("no.matching.service.key")) "not_compatible" else code
                if (finalCode == "not_compatible") services[id]?.let { markUnsupported(it, cars[id]) }
                if (finalCode != "0" && finalCode != "1") {
                    describeRespData(services[id], data.optJSONObject("resp_data"))?.let { reasons[id] = it }
                    reason.trim('[', ']').ifBlank { null }?.let { peugeotReasons[id] = it }
                    // Asked to stop pre-heating that isn't running: it is off, which is what was wanted.
                    if (reasons[id] == "Pre-heating wasn't running" && stopping.remove(id)) {
                        addLog("stop pre-heating: the car says it wasn't running")
                        reasons.remove(id); peugeotReasons.remove(id); finalCode = "0"
                    }
                }
                val w = pending[id]
                if (w != null && !w.isCompleted) { quick.remove(id); w.complete(finalCode); return }
                val q = quick.remove(id)
                q?.complete(finalCode)
                if (q != null && finalCode == "500") {
                    // Sent again by [send]; this answer isn't the last word.
                    finals.remove(id); services.remove(id); reasons.remove(id); peugeotReasons.remove(id)
                    return
                }
                finals.remove(id)?.invoke(mapCode(finalCode, reasons.remove(id), peugeotReasons.remove(id)))
            }
        })
        c.connect(opts)
        c.subscribe("psa/RemoteServices/to/cid/${api.customerId}/#", 0)
        client = c
        c
    }

    // ---------------- commands the car doesn't take ----------------

    /**
     * Commands the car or its subscription doesn't take (Peugeot answers "no matching service"), per car, as
     * "VIN|/Horn": their buttons are hidden. Set up remote control again to try them all once more.
     */
    val unsupported = kotlinx.coroutines.flow.MutableStateFlow(secure.get(K_UNSUPPORTED)?.split(',')?.filter { it.isNotBlank() }?.toSet() ?: emptySet())

    // The wake-up ("/VehCharge/state") has its own key, so a car that doesn't take it keeps its charging buttons.
    private fun serviceKey(service: String) =
        if (service.startsWith(WAKE)) WAKE else if (service.startsWith(LIMIT)) LIMIT
        else "/" + service.trimStart('/').substringBefore('/').substringBefore(' ')

    private fun markUnsupported(service: String, vin: String?) {
        if (vin == null) return
        val entry = "$vin|${serviceKey(service)}"
        if (entry in unsupported.value) return
        val next = unsupported.value + entry
        unsupported.value = next
        // Called on the MQTT thread: an exception there would cost the car's answer.
        runCatching { secure.put(K_UNSUPPORTED, next.joinToString(",")) }
        addLog(if (serviceKey(service) == WAKE) "wake-up: the car or its subscription doesn't take it; LionFlow no longer wakes this car"
            else "${serviceKey(service)}: the car or its subscription doesn't take this command; its button is hidden")
    }

    /** Whether the car in use takes [service] ("/Horn", "/Lights", "/Doors", "/ThermalPrecond", "/VehCharge"), as far as is known. */
    fun supports(service: String, known: Set<String> = unsupported.value): Boolean {
        val vin = api.cachedVehicle()?.vin ?: return true
        return "$vin|${serviceKey(service)}" !in known
    }

    /** Forgets which commands were refused, so every button shows again (when remote control is set up again). */
    fun forgetUnsupported() {
        unsupported.value = emptySet()
        secure.put(K_UNSUPPORTED, null)
    }

    private fun mapCode(code: String, reason: String? = null, peugeotReason: String? = null): CommandResult {
        if (code == "0" || code == "1") return CommandResult.Success
        val meaning = when (code) {
            "400" -> "The car refused the command"
            "not_compatible" -> "Your car or subscription doesn't support this command"
            "502" -> "The car is still handling an earlier request, which waits at Peugeot until the car wakes up. Wait a few minutes before trying again"
            "300" -> "The car didn't answer in time — it may have poor coverage"
            "500" -> "Peugeot's remote-control server reported an internal error"
            "422" -> "Privacy mode is on in the car, so remote commands are blocked"
            "506" -> "The car's mobile provider isn't supported for remote commands"
            "507" -> "The car has no GPS coverage right now"
            "113" -> "Peugeot couldn't match the car (VIN)"
            else -> "Peugeot answered with an unknown result"
        }
        val codeLabel = if (code == "not_compatible") "400" else code
        val extra = listOfNotNull(peugeotReason?.ifBlank { null }?.let { "Peugeot says: $it" }).joinToString()
        val text = (reason ?: meaning) + " (code $codeLabel" + (if (extra.isNotEmpty()) " · $extra" else "") + ")"
        return CommandResult.Failed(text)
    }

    /** The car's own reason for refusing, from resp_data (same enums as the MyPeugeot app). */
    private fun describeRespData(service: String?, rd: JSONObject?): String? {
        if (service == null || rd == null) return null
        fun int(k: String) = if (rd.has(k)) rd.optInt(k, -1) else null
        return when {
            service == "/Doors" -> when (int("error")) {
                0 -> "The engine is running"
                else -> when (int("lock_resp_state")) {
                    2 -> "A door is open"
                    3 -> "The car refused the request"
                    5 -> "The key is inside the car"
                    4 -> "The car refused without giving a reason — check that doors, boot, bonnet and windows are fully closed and the key isn't in or right next to the car"
                    else -> null
                }
            }
            service == "/Horn" || service == "/Lights" -> when (int("error")) {
                0 -> "The engine is running"
                1, 2 -> "Just done — wait a moment before sending again"
                else -> null
            }
            service == "/ThermalPrecond" -> when (int("error")) {
                0 -> "The engine is running"
                1 -> "Pre-heating is already running"
                2 -> "Communication problem in the car"
                3 -> "Can't stop while the engine is running"
                4 -> "Pre-heating wasn't running"
                else -> null
            }
            service.startsWith("/VehCharge") -> when (int("error")) {
                0 -> "The charging system is in standby"
                1 -> "It's already charging"
                2 -> "Charging communication problem in the car"
                3 -> "The engine is running"
                else -> null
            }
            else -> null
        }
    }

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

    /** Requests that stop pre-heating, by correlation id. */
    private val stopping: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    // [car] is taken when the command is asked for, before any waiting.
    private suspend fun send(service: String, params: JSONObject, tracker: Tracker, car: Target = target(), retried: Boolean = false): CommandResult = lock.withLock {
        try {
            requireAccount(car)     // before a token is renewed for the wrong one
            if (client?.isConnected != true || retried) tracker.onProgress("Connecting…")
            ensureToken(force = retried)
            if (retried) disconnectQuietly()
            val c = connect()
            // If a wake-up is on its way, let it reach the car first — sending now would be refused as a duplicate (502).
            wakeDone?.let { d ->
                if (!d.isCompleted) {
                    tracker.onProgress("Waking the car…")
                    withTimeoutOrNull(45_000) { d.await() }
                }
            }
            var attempt = 0
            var outcome: CommandResult? = null
            while (true) {
                attempt++
                val waiter = CompletableDeferred<String>()
                val early = CompletableDeferred<String>()
                val correlation = publish(c, service, params, car) { id ->
                    pending[id] = waiter
                    if (attempt == 1) quick[id] = early
                    progress[id] = tracker.onProgress
                    finals[id] = tracker.onFinal
                    services[id] = service
                    if (service == "/ThermalPrecond" && params.optString("asap") == "deactivate") stopping += id
                }
                lastWake = System.currentTimeMillis() // any command wakes the car too
                tracker.onProgress("Sent — waiting for the car…")
                val code = withTimeoutOrNull(90_000) { waiter.await() }
                pending.remove(correlation)
                progress.remove(correlation)
                if (code == "903" && attempt == 1) {
                    // Peugeot's server sometimes answers "500" a second after the car got it, and the same command
                    // goes through when sent again a few seconds later. Give it a moment before calling it delivered.
                    withTimeoutOrNull(5_000) { early.await() }
                    quick.remove(correlation)
                    if (early.isCompleted && early.await() == "500") {
                        addLog("$service: Peugeot's server answered 500 · sending again in 8 s")
                        tracker.onProgress("Peugeot's server hiccuped — trying again…")
                        delay(8_000)
                        continue
                    }
                }
                quick.remove(correlation)
                if (code == "903") {
                    // Delivered: stop making the user wait. The final answer (if any) goes to tracker.onFinal.
                    scope.launch { delay(3 * 60_000); finals.remove(correlation); services.remove(correlation); reasons.remove(correlation) }
                    outcome = CommandResult.Delivered
                    break
                }
                if (code == null) {
                    // Our wait ran out, but the request stays queued at Peugeot and often reaches the car once it wakes.
                    // Keep listening for a while, so a late answer still shows up (via tracker.onFinal).
                    scope.launch { delay(3 * 60_000); finals.remove(correlation); services.remove(correlation); reasons.remove(correlation) }
                    outcome = CommandResult.Failed("No answer from the car yet. The request is still waiting at Peugeot and may go through when the car wakes up")
                    break
                }
                finals.remove(correlation)
                services.remove(correlation)
                val reason = reasons.remove(correlation)
                val pReason = peugeotReasons.remove(correlation)
                if (code == "300" && attempt == 1) {
                    // No answer in time — often the car was waking up or briefly out of coverage. That attempt woke it; try once more.
                    tracker.onProgress("Car didn't answer — trying again…")
                    delay(5_000)
                    continue
                }
                if (code == "500" && attempt == 1) {
                    // Peugeot's server had a hiccup; the same command usually goes through a few seconds later.
                    addLog("$service: Peugeot's server answered 500 · sending again in 8 s")
                    tracker.onProgress("Peugeot's server hiccuped — trying again…")
                    delay(8_000)
                    continue
                }
                if (code == "502" && attempt <= 2) {
                    // The car was still busy with an earlier request (often one still queued while the car wakes):
                    // wait a little and send again, a bit longer the second time.
                    tracker.onProgress("Car was busy — trying again…")
                    delay(if (attempt == 1) 6_000 else 20_000)
                    continue
                }
                outcome = when (code) {
                    null -> CommandResult.Failed("No answer from the car yet — it may be asleep or out of coverage")
                    "400" -> if (!retried) null else mapCode(code, reason, pReason)
                    else -> mapCode(code, reason, pReason)
                }
                break
            }
            outcome
        } catch (e: Exception) {
            // The connection had dropped without the client noticing ("client not connected", "connection lost"):
            // connect again and send once more.
            if (!retried && e is org.eclipse.paho.client.mqttv3.MqttException && e.reasonCode in setOf(32104, 32109)) {
                addLog("$service: the connection to Peugeot's server had dropped (MQTT code ${e.reasonCode}) · connecting again")
                return@withLock null
            }
            // The server drops the connection again as soon as the charge limit is sent: the car doesn't take it
            // (cars without a daily/trip limit). Hide it instead of failing every time.
            if (retried && e is org.eclipse.paho.client.mqttv3.MqttException && e.reasonCode == 32109 && service.startsWith(LIMIT)) {
                markUnsupported(service, car.vin)
                return@withLock CommandResult.Failed("Peugeot's server closed the connection each time LionFlow sent this, which means your car doesn't take the charge limit from an app. Change it in the car instead.")
            }
            val msg = if (e is org.eclipse.paho.client.mqttv3.MqttException) when (e.reasonCode) {
                // SUBACK 0x80: connected, but Peugeot won't let this account listen to the car.
                128 -> "Peugeot refused remote control for this account (MQTT code 128). Usually remote services aren't active for this car: check in MyPeugeot that the remote service is activated and that pre-heating works there. This needs a subscription from the car brand: " + no.lionflow.app.model.Brands.current.eRemotePack + " for charging and pre-heating, " + no.lionflow.app.model.Brands.current.doorsPack + " for lock, lights and horn. If someone else added the car, they may need to share remote access."
                4, 5 -> "Peugeot's remote-control server didn't accept the login (MQTT code ${e.reasonCode}). Set up remote control again in Settings."
                else -> "Couldn't connect to Peugeot's remote-control server: ${e.message} (MQTT code ${e.reasonCode})"
            } else Http.describe(e)
            addLog("error: $msg")
            CommandResult.Failed(msg)
        }
    }.let { r -> r ?: send(service, params, tracker, car, retried = true) }

    /** Builds and publishes one request; [beforeSend] registers listeners before the message goes out. */
    private suspend fun publish(c: MqttClient, service: String, params: JSONObject, car: Target, beforeSend: (String) -> Unit): String {
        val customer = car.customer ?: throw ApiException(0, "Missing customer id")
        requireAccount(car)
        val vin = car.vin ?: throw ApiException(0, "No vehicle")
        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMddHHmmssSSS", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
        val reqDate = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
        val correlation = UUID.randomUUID().toString().replace("-", "") + stamp
        val payload = JSONObject()
            .put("access_token", secure.get(K_MQTT_ACCESS, car.profile))
            .put("customer_id", customer)
            .put("correlation_id", correlation)
            .put("req_date", reqDate)
            .put("vin", vin)
            .put("req_parameters", params)
        cars[correlation] = vin
        beforeSend(correlation)
        addLog("$service ← sent ${params}")
        withContext(Dispatchers.IO) {
            c.publish("psa/RemoteServices/from/cid/$customer$service", MqttMessage(payload.toString().toByteArray()).apply { qos = 0 })
        }
        return correlation
    }

    /**
     * Sends a wake-up to the car without waiting for it, so it is already awake when a
     * real command arrives. Skipped if a wake-up (or any command) went out within [minIntervalMs].
     * [onAwake] runs when the car confirms it is awake.
     * [spare12V]: skip it while the 12 V battery is low. Off when the user asked for it, or the car is on anyway.
     */
    suspend fun preWake(minIntervalMs: Long, force: Boolean = false, spare12V: Boolean = !force, onUnsupported: () -> Unit = {}, onAwake: () -> Unit = {}): Boolean {
        if (!isSetUp) return false
        // The car said it doesn't take the wake-up (petrol cars): don't keep asking. Set up remote control again to retry.
        if (!supports(WAKE)) return false
        val now = System.currentTimeMillis()
        if (now - lastWake < minIntervalMs) return false
        // [force]: the user asked for it (the refresh button), so the pause after unanswered wake-ups doesn't apply.
        if (!force && now < wakePauseUntil) return false
        if (spare12V) low12V()?.let { v ->
            if (now - lowLogged > 30 * 60_000L) {
                lowLogged = now
                addLog("12 V battery low (${no.lionflow.app.model.Battery12.label(v)}) · automatic wake-ups paused")
            }
            return false
        }
        lastWake = now
        return try {
            lock.withLock {
                ensureToken(force = false)
                val c = connect()
                wakeDone = CompletableDeferred()
                publish(c, "/VehCharge/state", JSONObject().put("action", "state"), target()) { id ->
                    wakeIds.add(id)
                    wakeWaiters[id] = { code ->
                        when (code) {
                            "0", "1", "903" -> onAwake()
                            "not_compatible" -> onUnsupported()
                            else -> Unit
                        }
                    }
                }
                // Never let a lost answer hold up later commands.
                val d = wakeDone
                scope.launch { delay(45_000); d?.complete(Unit) }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** What the car last said about its own locks, while [listenForDoors] was on. */
    @Volatile var doorReport: no.lionflow.app.model.DoorReport? = null
        private set

    /**
     * Also listens to what the car sends by itself when it wakes, for its locks. Only for the "Car left unlocked"
     * check, until the next [disconnect]: commands don't depend on it, and it is fine if the server says no.
     */
    suspend fun listenForDoors(vin: String) {
        if (!isSetUp) return
        try {
            lock.withLock {
                ensureToken(force = false)
                val c = connect()
                // Never wait long for the server's yes or no here.
                withContext(Dispatchers.IO) {
                    c.timeToWait = 15_000
                    try { c.subscribe(EVENTS + vin, 0) } finally { c.timeToWait = -1 }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) { }
    }

    private fun noteWakeAnswer(code: String) {
        if (code == "0" || code == "1" || code == "903") { wakePauseMs = 0; wakePauseUntil = 0; return }
        if (code == "300" || code == "502" || code == "500") {
            wakePauseMs = (if (wakePauseMs == 0L) 10 * 60_000L else wakePauseMs * 2).coerceAtMost(2 * 60 * 60_000L)
            wakePauseUntil = System.currentTimeMillis() + wakePauseMs
            addLog("Car didn't answer the wake-up ($code) · next try in ${wakePauseMs / 60_000} min")
        }
    }

    /**
     * Gets everything ready before the user presses a button: a fresh MQTT token
     * (refreshed if it expires within 10 minutes) and an open connection to Peugeot.
     */
    suspend fun warmUp() {
        if (!isSetUp) return
        try {
            lock.withLock {
                ensureToken(force = false, marginMs = 10 * 60_000)
                connect()
            }
        } catch (_: Exception) { }
    }

    fun disconnect() = disconnectQuietly()

    private fun disconnectQuietly() {
        try { client?.disconnect(500) } catch (_: Exception) {}
        try { client?.close() } catch (_: Exception) {}
        client = null
    }

    // ---------------- commands ----------------

    suspend fun lock(lock: Boolean, t: Tracker = Tracker()) = send("/Doors", JSONObject().put("action", if (lock) "lock" else "unlock"), t)
    suspend fun horn(t: Tracker = Tracker()) = send("/Horn", JSONObject().put("nb_horn", "2").put("action", "activate"), t)
    suspend fun lights(t: Tracker = Tracker()) = send("/Lights", JSONObject().put("duration", "10").put("action", "activate"), t)
    suspend fun wakeUp(t: Tracker = Tracker()) = send("/VehCharge/state", JSONObject().put("action", "state"), t)

    suspend fun preconditioning(on: Boolean, programs: JSONObject, t: Tracker = Tracker(), car: Target = target()) =
        send("/ThermalPrecond", JSONObject().put("asap", if (on) "activate" else "deactivate").put("programs", programs), t, car)

    /**
     * After "stop pre-heating": checks that the car has stopped. Some cars (seen on an E-5008) now and then take the
     * stop but keep pre-heating; then it is sent once more. False when the car still reports pre-heating after that.
     * Once another car than [car] is selected, it ends quietly (true).
     */
    suspend fun confirmPreconditioningStopped(car: Target, sentAt: Long, programs: () -> JSONObject): Boolean {
        for (round in 0..1) {
            pause(80_000)
            val v = selected(car) ?: return true
            val st = try { carStatus(v) } catch (_: Exception) { return true }
            if (!st.preconditioningOn || selected(car) == null) return true
            val fresh = (st.updatedAtMillis ?: 0L) > sentAt + 15_000L
            if (round == 0) {
                addLog("stop pre-heating: the car still reports pre-heating (${if (fresh) "new" else "older"} report), sending stop again")
                val p = programs()
                if (selected(car) == null) return true     // they may be the other car's by now
                val r = preconditioning(false, p, car = car)
                if (r is CommandResult.Failed) { addLog("stop pre-heating again failed: ${r.reason}"); return selected(car) == null }
            } else {
                addLog("stop pre-heating: still on after a second stop (${if (fresh) "new" else "older"} report)")
                return !fresh
            }
        }
        return true
    }

    /**
     * After "start pre-heating": checks that the car really started. The car takes the command (903) even when it
     * won't run it, e.g. some cars while they are unlocked or a door is open. Null when the car could not be asked,
     * or another car than [car] is selected by then.
     */
    suspend fun confirmPreconditioningStarted(car: Target, sentAt: Long): Boolean? {
        for (wait in listOf(60_000L, 60_000L)) {
            pause(wait)
            val v = selected(car) ?: return null
            val st = try { carStatus(v) } catch (_: Exception) { return null }
            if (selected(car) == null) return null
            if (st.preconditioningOn) return true
            if ((st.updatedAtMillis ?: 0L) > sentAt + 15_000L) {
                addLog("pre-heating: the car took the command but reports it is not pre-heating")
                return false
            }
        }
        return null
    }

    /** The car's own charge limit: daily = stop at the limit set in the car, trip = charge to 100 %. */
    suspend fun chargeLimit(daily: Boolean, t: Tracker = Tracker(), car: Target = target()) =
        send(LIMIT, JSONObject().put("action", if (daily) "daily" else "trip"), t, car)

    /** immediate = start now; delayed = wait for the scheduled start time (i.e. stop now). */
    suspend fun charging(startNow: Boolean, hour: Int, minute: Int, t: Tracker = Tracker(), car: Target = target()) =
        send("/VehCharge", JSONObject()
            .put("program", JSONObject().put("hour", hour).put("minute", minute))
            .put("type", if (startNow) "immediate" else "delayed"), t, car)
            .also { if (it !is CommandResult.Failed && selected(car) != null) no.lionflow.app.model.ChargePower.rememberStartMode(startNow) }

    fun forget() {
        disconnectQuietly()
        listOf(K_OTP, K_PIN, K_MQTT_ACCESS, K_MQTT_EXP, K_MQTT_REFRESH, K_MQTT_REFRESH_EXP).forEach { secure.put(it, null) }
    }

    companion object {
        private val IN_PROGRESS = setOf("900", "901", "902")
        const val K_OTP = "otp_state"
        const val K_PIN = "security_code"
        const val K_MQTT_ACCESS = "mqtt_access"
        const val K_MQTT_EXP = "mqtt_expires"
        const val K_MQTT_REFRESH = "mqtt_refresh"
        const val K_MQTT_REFRESH_EXP = "mqtt_refresh_expires"
        const val K_UNSUPPORTED = "unsupported_commands"
        const val K_LOG = "command_log"
        private const val LOG_LINES = 80
        /** What a car sends by itself, followed by its VIN. */
        private const val EVENTS = "psa/RemoteServices/events/MPHRTServices/"
        /** The wake-up command, as kept in [unsupported]. */
        const val WAKE = "/VehCharge/state"
        /** The car's own charge limit (daily or 100 % for a trip); not every car takes it. */
        const val LIMIT = "/VehCharge/limit"
    }
}
