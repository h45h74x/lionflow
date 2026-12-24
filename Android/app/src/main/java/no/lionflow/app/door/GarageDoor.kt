package no.lionflow.app.door

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.lionflow.app.data.SecureStore
import no.lionflow.app.ui.l10n.tr

/**
 * The garage door: which opener it is (set up in Settings), where the door stands, and opening and closing it.
 * Used by the Home card and the button in Android Auto. Passwords, tokens and links are kept encrypted on the phone
 * and only ever sent to the opener itself.
 *
 * This is the first door, kept under the keys it always had. A second door or gate ([second]) works the same way,
 * with its own opener, and is kept under the same names with "2" at the end.
 */
object GarageDoor : DoorSlot(1) {
    /** The openers to choose from, in the order they are offered. */
    val KINDS = listOf("ismartgate" to "ismartgate", "gogogate2" to "Gogogate 2", "homeassistant" to "Home Assistant", "links" to "Web links")

    /**
     * [host]: the opener's or Home Assistant's address; [door]: which door on it; [doorName]: its name on the opener, to
     * show; [name]: the person's own name for it ("" for the usual one).
     */
    data class Config(val kind: String, val host: String = "", val user: String = "", val door: String = "1", val doorName: String = "", val name: String = "")

    /** What the setup form holds besides [Config]: the password or token, and the two links. */
    data class Secrets(val secret: String = "", val openUrl: String = "", val closeUrl: String = "")

    /** The second door or gate (optional). */
    val second = DoorSlot(2)

    /** Both doors, first and second, set up or not. */
    val all: List<DoorSlot> get() = listOf(this, second)

    /** The doors that are set up, the first door first. */
    fun configuredDoors(): List<DoorSlot> = all.filter { it.configured }

    /** True when at least one door is set up. */
    val anyConfigured: Boolean get() = all.any { it.configured }

    /** Sets up both doors from what is stored. */
    fun initAll(ctx: Context, log: (String) -> Unit) {
        this.init(ctx, log)
        second.init(ctx, log)
    }

    fun serviceFor(c: Config, s: Secrets): DoorService = when (c.kind) {
        "ismartgate" -> GateApi(c.host, c.user, s.secret, ismartgate = true)
        "gogogate2" -> GateApi(c.host, c.user, s.secret, ismartgate = false)
        "homeassistant" -> HomeAssistantApi(c.host, s.secret)
        else -> LinksApi(s.openUrl.trim(), s.closeUrl.trim())
    }

    /** The state as a short text ("" when it isn't known). */
    fun label(s: DoorState): String = when (s) {
        DoorState.OPEN -> "Door is open"
        DoorState.CLOSED -> "Door is closed"
        DoorState.OPENING -> "Opening…"
        DoorState.CLOSING -> "Closing…"
        DoorState.UNKNOWN -> ""
    }

    fun kindName(kind: String?): String = KINDS.firstOrNull { it.first == kind }?.second ?: "Garage door"
}

/**
 * One garage door or gate: [number] 1 is the first door ([GarageDoor] itself), 2 the second ([GarageDoor.second]).
 * Each has its own opener, login, state and name; the second door's stored keys end in "2".
 */
open class DoorSlot internal constructor(val number: Int) {
    /** What stored keys end with: nothing for the first door (the keys it always had), "2" for the second. */
    private val suffix = if (number == 1) "" else number.toString()
    private fun k(name: String) = name + suffix
    private val tag = if (number == 1) "garage" else "garage $number"

    private var prefs: SharedPreferences? = null
    private var secure: SecureStore? = null
    private var log: (String) -> Unit = {}
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    private val _config = MutableStateFlow<GarageDoor.Config?>(null)
    val config: StateFlow<GarageDoor.Config?> = _config
    private val _state = MutableStateFlow(DoorState.UNKNOWN)
    val state: StateFlow<DoorState> = _state
    private val _busy = MutableStateFlow(false)
    /** True while a command is on its way. */
    val busy: StateFlow<Boolean> = _busy

    private var service: DoorService? = null
    private var target: DoorState? = null
    private var targetUntil = 0L
    private var lastRead = 0L
    private var poll: Job? = null

    val configured: Boolean get() = _config.value != null

    fun init(ctx: Context, log: (String) -> Unit) {
        this.log = log
        val p = ctx.getSharedPreferences("lf_door", Context.MODE_PRIVATE)
        prefs = p
        secure = SecureStore(ctx, SecureStore.DOOR_FILE)
        val kind = p.getString(k("kind"), null)
        _config.value = kind?.let {
            GarageDoor.Config(it, p.getString(k("host"), "").orEmpty(), p.getString(k("user"), "").orEmpty(), p.getString(k("door"), "1").orEmpty(),
                p.getString(k("doorName"), "").orEmpty(), p.getString(k("name"), "").orEmpty())
        }
    }

    /** The name to show: the person's own, or "Garage door" (the first door) or "Second door". */
    fun title(): String = _config.value?.name?.trim()?.takeIf { it.isNotEmpty() } ?: tr(defaultName)

    /** The usual name, in English, when the person hasn't given one. */
    val defaultName: String get() = if (number == 1) "Garage door" else "Second door"

    fun secrets(): GarageDoor.Secrets = secure?.let { GarageDoor.Secrets(it.get(k("secret")).orEmpty(), it.get(k("open")).orEmpty(), it.get(k("close")).orEmpty()) } ?: GarageDoor.Secrets()

    private fun current(): DoorService? {
        val c = _config.value ?: return null
        return service ?: GarageDoor.serviceFor(c, secrets()).also { service = it }
    }

    fun save(c: GarageDoor.Config, s: GarageDoor.Secrets) {
        val clean = c.copy(host = c.host.trim(), user = c.user.trim(), name = c.name.trim())
        // The login first: if it can't be stored this throws before the setup is changed (values already stored stay).
        secure?.put(k("secret"), s.secret.takeIf { it.isNotEmpty() })
        secure?.put(k("open"), s.openUrl.trim().takeIf { it.isNotEmpty() })
        secure?.put(k("close"), s.closeUrl.trim().takeIf { it.isNotEmpty() })
        prefs?.edit()?.putString(k("kind"), clean.kind)?.putString(k("host"), clean.host)?.putString(k("user"), clean.user)
            ?.putString(k("door"), clean.door)?.putString(k("doorName"), clean.doorName)?.putString(k("name"), clean.name)?.apply()
        service = null; target = null; lastRead = 0L
        _state.value = DoorState.UNKNOWN
        _config.value = clean
        log("$tag: set up (${c.kind})")
        scope.launch { refresh(force = true) }
    }

    /** Forgets this door only (the other door stays as it is). */
    fun remove() {
        val e = prefs?.edit()
        KEYS.forEach { e?.remove(k(it)) }
        e?.apply()
        listOf("secret", "open", "close").forEach { secure?.put(k(it), null) }
        service = null; target = null; poll?.cancel()
        _config.value = null
        _state.value = DoorState.UNKNOWN
        log("$tag: removed")
    }

    /** Reads where the door stands (at most every 15 seconds unless [force]). */
    suspend fun refresh(force: Boolean = false) {
        val svc = current() ?: return
        val c = _config.value ?: return
        if (c.kind == "links") { settle(DoorState.UNKNOWN); return }
        if (!force && System.currentTimeMillis() - lastRead < 15_000L) return
        lastRead = System.currentTimeMillis()
        val read = try { lock.withLock { svc.state(c.door) } } catch (_: Exception) { return }
        settle(read)
    }

    /** Asks for the state in the background (for screens that come on show). */
    fun refreshSoon() { if (configured) scope.launch { refresh() } }

    /** While the door is moving, "Opening…" or "Closing…" stays until the opener reports it there (or a minute has passed). */
    private fun settle(read: DoorState) {
        val t = target
        if (t != null && read != t && System.currentTimeMillis() < targetUntil) {
            _state.value = if (t == DoorState.OPEN) DoorState.OPENING else DoorState.CLOSING
            return
        }
        target = null
        _state.value = read
    }

    /** Opens or closes the door. Returns what to tell the person. */
    suspend fun send(open: Boolean): String {
        val svc = current() ?: return "No garage door is set up"
        val c = _config.value ?: return "No garage door is set up"
        if (_busy.value) return "Wait a moment, the last command is still on its way"
        _busy.value = true
        return try {
            val sent = lock.withLock { svc.set(c.door, open) }
            if (!sent) {
                settle(if (open) DoorState.OPEN else DoorState.CLOSED)
                log("$tag: already ${if (open) "open" else "closed"} (${c.kind})")
                if (open) "The garage door is already open" else "The garage door is already closed"
            } else {
                log("$tag: ${if (open) "open" else "close"} sent (${c.kind})")
                target = if (open) DoorState.OPEN else DoorState.CLOSED
                targetUntil = System.currentTimeMillis() + if (c.kind == "links") 20_000L else 60_000L
                _state.value = if (open) DoorState.OPENING else DoorState.CLOSING
                watch()
                if (open) "Opening the garage door" else "Closing the garage door"
            }
        } catch (e: Exception) {
            val msg = (e as? DoorException)?.message ?: e.message ?: e.javaClass.simpleName
            log("$tag: failed (${c.kind}): $msg")
            msg
        } finally {
            _busy.value = false
        }
    }

    /**
     * ismartgate and Gogogate 2 have one button per door, like their remote, so the car shows one "Open / close"
     * button for them instead of two.
     */
    val oneButton: Boolean get() = _config.value?.kind.let { it == "ismartgate" || it == "gogogate2" }

    /** Presses the opener's one button: a closed door opens, an open one closes, a moving one stops. */
    suspend fun toggle(): String {
        val c = _config.value ?: return "No garage door is set up"
        val gate = current() as? GateApi ?: return send(_state.value != DoorState.OPEN)
        if (_busy.value) return "Wait a moment, the last command is still on its way"
        _busy.value = true
        return try {
            val was = lock.withLock { gate.toggle(c.door) }
            log("$tag: button pressed, was ${was.name.lowercase()} (${c.kind})")
            target = when (was) { DoorState.OPEN -> DoorState.CLOSED; DoorState.CLOSED -> DoorState.OPEN; else -> null }
            targetUntil = System.currentTimeMillis() + 60_000L
            when (target) {
                DoorState.OPEN -> { _state.value = DoorState.OPENING; watch(); "Opening the garage door" }
                DoorState.CLOSED -> { _state.value = DoorState.CLOSING; watch(); "Closing the garage door" }
                else -> { lastRead = 0L; scope.launch { delay(5_000L); refresh(force = true) }; "Sent to the garage door" }
            }
        } catch (e: Exception) {
            val msg = (e as? DoorException)?.message ?: e.message ?: e.javaClass.simpleName
            log("$tag: failed (${c.kind}): $msg")
            msg
        } finally {
            _busy.value = false
        }
    }

    /** [send] in the background; [done] gets the text on the main thread (a screen may be gone by then). */
    fun sendThen(open: Boolean, done: (String) -> Unit) = later(done) { send(open) }

    /** [toggle] in the background, the same way. */
    fun toggleThen(done: (String) -> Unit) = later(done) { toggle() }

    private fun later(done: (String) -> Unit, action: suspend () -> String) {
        scope.launch {
            val msg = action()
            withContext(Dispatchers.Main) { try { done(msg) } catch (_: Exception) {} }
        }
    }

    /** Follows the door until it has got there. */
    private fun watch() {
        poll?.cancel()
        poll = scope.launch {
            while (target != null && System.currentTimeMillis() < targetUntil + 1_000L) {
                delay(4_000L)
                refresh(force = true)
            }
            if (target != null) { target = null; refresh(force = true) }
        }
    }

    private companion object {
        /** The stored settings of a door (the secrets are kept apart, encrypted). */
        val KEYS = listOf("kind", "host", "user", "door", "doorName", "name")
    }
}
