package no.lionflow.app.nav

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.lionflow.app.LionFlowApp
import no.lionflow.app.api.Http
import no.lionflow.app.car.CarHub
import no.lionflow.app.model.ChargePower
import no.lionflow.app.plan.Consumption
import no.lionflow.app.plan.Ferry
import no.lionflow.app.plan.RouteData
import no.lionflow.app.route.RouteService
import no.lionflow.app.ui.l10n.L10n
import org.json.JSONArray
import org.json.JSONObject

/**
 * LionFlow's turn-by-turn navigation: finds the route, follows the car along it, speaks, and finds a new way when the
 * car leaves the route. One drive at a time, for the whole app; the car's screen, the driver's display and the
 * notification all show what [state] holds. Everything here runs on the main thread.
 */
object Navigator {
    enum class Phase { LOCATING, ROUTING, DRIVING, ARRIVED, FAILED }

    /** Where the car is: from the phone's GPS, or made up while a test drive runs. */
    class Pos(val lat: Double, val lon: Double, val speed: Double?, val bearing: Double?, val accuracy: Double, /** SystemClock.elapsedRealtime() */ val at: Long,
        /** Worked out in a tunnel, and not to move on until there are satellites again. */ val waits: Boolean = false)

    class State(
        val phase: Phase,
        /** The stops still to come and the destination (last). */
        val points: List<NavPoint>,
        val route: NavRoute? = null,
        val progress: NavTracker.Progress? = null,
        /** A new way is being found (the old one still shows). */
        val rerouting: Boolean = false,
        val error: String? = null,
        val testDrive: Boolean = false,
    ) {
        val dest: NavPoint get() = points.last()
        val active: Boolean get() = phase == Phase.LOCATING || phase == Phase.ROUTING || phase == Phase.DRIVING
        val step: NavStep? get() = progress?.let { p -> route?.steps?.getOrNull(p.next) }
        /** Seconds left to the destination, with the charging still planned on the way. */
        val secLeft: Double get() = (progress?.secToEnd ?: route?.totalSec ?: 0.0) + points.dropLast(1).sumOf { it.minutes * 60.0 }

        internal fun with(phase: Phase = this.phase, points: List<NavPoint> = this.points, route: NavRoute? = this.route, progress: NavTracker.Progress? = this.progress,
            rerouting: Boolean = this.rerouting, error: String? = this.error, testDrive: Boolean = this.testDrive) = State(phase, points, route, progress, rerouting, error, testDrive)
    }

    /** What Android Auto wants to be told (see the car package). */
    interface Listener {
        fun started()
        fun changed(s: State)
        fun ended()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state
    val active: Boolean get() = _state.value?.active == true

    private val _pos = MutableStateFlow<Pos?>(null)
    val pos: StateFlow<Pos?> = _pos

    var listener: Listener? = null

    /** Finds the route; the tests put their own here. */
    @androidx.annotation.VisibleForTesting
    internal var finder: suspend (NavApi.From, List<NavPoint>, String, Boolean, NavApi.Avoid, NavGuide.Line?) -> NavRoute = { from, points, lang, miles, avoid, plan -> NavApi.route(from, points, lang, miles, avoid, plan) }

    private var app: LionFlowApp? = null
    private var voice: NavVoice? = null
    private var tracker: NavTracker? = null
    private var speech: NavSpeech? = null
    private var routeJob: Job? = null
    private var driveJob: Job? = null
    private var plan: NavGuide.Line? = null
    private var listening = false
    private var lastTry = 0L
    private var tries = 0
    /** Android Auto asked for a test drive (its checks do): the car is moved along the route by itself. */
    private var testDrive = false

    // ---------------- choices ----------------

    private const val VOICE_OFF = "navVoiceOff"
    private const val ALERT_OFF = "navAlertOff"
    private const val AVOID = "navAvoid"
    private const val RESUME = "navResume"

    fun voiceOn(ctx: Context): Boolean = (ctx.applicationContext as LionFlowApp).settings.raw(VOICE_OFF) != "1"
    fun setVoice(ctx: Context, on: Boolean) {
        (ctx.applicationContext as LionFlowApp).settings.setRaw(VOICE_OFF, if (on) "" else "1")
        if (!on) voice?.hush()
        push(_state.value)
    }

    /** Whether Android Auto may show a turn that is close on top of other apps, which it does with a sound of its own. */
    fun alertOn(ctx: Context): Boolean = (ctx.applicationContext as LionFlowApp).settings.raw(ALERT_OFF) != "1"
    fun setAlert(ctx: Context, on: Boolean) = (ctx.applicationContext as LionFlowApp).settings.setRaw(ALERT_OFF, if (on) "" else "1")
    /** LionFlow's own map shows in the car now: the turn is seen there, so no alert is needed. */
    var onScreen = false

    /** What to avoid: any of "t" (tolls), "h" (motorways) and "f" (ferries). */
    fun avoids(ctx: Context, what: Char): Boolean = what in (ctx.applicationContext as LionFlowApp).settings.raw(AVOID)
    fun setAvoid(ctx: Context, what: Char, on: Boolean) {
        val s = (ctx.applicationContext as LionFlowApp).settings
        val now = s.raw(AVOID)
        val next = "thf".filter { if (it == what) on else it in now }
        if (next == now) return
        s.setRaw(AVOID, next)
        // The planned road may have just what is to be avoided: from here on the route service decides.
        plan = null
        if (_state.value?.phase == Phase.DRIVING) reroute(true)
    }
    private fun avoid(a: LionFlowApp) = a.settings.raw(AVOID).let { NavApi.Avoid('t' in it, 'h' in it, 'f' in it) }

    // ---------------- start and stop ----------------

    /** Starts guiding to the last of [points], by way of the others. [along] is the road planned for it, if there is one. */
    fun start(ctx: Context, points: List<NavPoint>, along: NavGuide.Line? = null) {
        if (points.isEmpty()) return
        val a = ctx.applicationContext as LionFlowApp
        val before = _state.value?.active == true
        app = a
        routeJob?.cancel(); driveJob?.cancel()
        tracker = null; speech = null; plan = along; tries = 0; lastTry = 0L
        remember(points)
        _state.value = State(Phase.LOCATING, points, testDrive = testDrive)
        val speaks = a.settings.value.voiceLanguage.ifBlank { L10n.lang }
        if (voice?.wanted != speaks) { voice?.close(); voice = NavVoice(a, speaks, L10n.lang) { a.remote.addLog("Navigation $it") } }
        listen()
        if (!before) listener?.started()
        push(_state.value)
        NavService.start(a)
        routeJob = scope.launch {
            val from = here(a)
            if (from == null) { fail("Can't find where you are. Check that location is on for LionFlow on the phone"); return@launch }
            find(from, true)
        }
    }

    /** Tries again after it couldn't start. */
    fun retry() { val s = _state.value ?: return; val a = app ?: return; if (s.phase == Phase.FAILED) start(a, s.points, plan) }

    /** The drive is over: ended by the driver, or another app took over the navigation ([resumable]: it can be taken up again). */
    fun stop(resumable: Boolean = false) {
        val was = _state.value ?: return
        if (!resumable) forget()
        end()
        _state.value = null
        if (was.active) listener?.ended()
        app?.let { NavService.stop(it) }
    }

    private fun end() {
        routeJob?.cancel(); driveJob?.cancel(); routeJob = null; driveJob = null
        tracker = null; speech = null; coastJob?.cancel(); coastJob = null
        unlisten()
        // What is being said ("You have arrived") may be said to the end.
        val v = voice; voice = null
        if (v != null) scope.launch { if (_state.value?.phase == Phase.ARRIVED) delay(12_000L); v.close() }
    }

    private fun fail(why: String) {
        routeJob = null
        val s = _state.value ?: return
        _state.value = s.with(phase = Phase.FAILED, error = why, rerouting = false)
        unlisten()
        listener?.ended()
        app?.let { NavService.stop(it) }
    }

    // ---------------- stops ----------------

    /** A stop on the way, before the others. */
    fun addStop(p: NavPoint) { val s = _state.value ?: return; if (s.active) replan(listOf(p) + s.points) }

    /** Drives past the next stop. */
    fun skipStop() { val s = _state.value ?: return; if (s.active && s.points.size > 1) replan(s.points.drop(1)) }

    private fun replan(points: List<NavPoint>) {
        val s = _state.value ?: return
        remember(points)
        plan = null
        _state.value = s.with(points = points)
        if (s.phase == Phase.DRIVING) reroute(true)
        else app?.let { start(it, points) }
    }

    // ---------------- the drive that was cut short ----------------

    private fun remember(points: List<NavPoint>) {
        val a = app ?: return
        a.settings.setRaw(RESUME, JSONObject().put("at", System.currentTimeMillis()).put("points", JSONArray().apply {
            points.forEach { put(JSONObject().put("n", it.name).put("la", it.lat).put("lo", it.lon).put("c", it.charging).put("m", it.minutes)) }
        }).toString())
    }
    private fun forget() { app?.settings?.setRaw(RESUME, "") }

    /** The last drive, when Android Auto was disconnected in the middle of it (a stop to charge, say) not long ago. */
    fun unfinished(ctx: Context): List<NavPoint>? = try {
        val s = (ctx.applicationContext as LionFlowApp).settings
        val o = JSONObject(s.raw(RESUME).ifBlank { "{}" })
        val age = System.currentTimeMillis() - o.optLong("at")
        if (age !in 0..3 * 3_600_000L) null else o.optJSONArray("points")?.let { p ->
            (0 until p.length()).map { i -> p.getJSONObject(i).let { NavPoint(it.optString("n"), it.getDouble("la"), it.getDouble("lo"), it.optBoolean("c"), it.optInt("m")) } }
        }?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) { null }
    fun dropUnfinished(ctx: Context) = (ctx.applicationContext as LionFlowApp).settings.setRaw(RESUME, "")

    // ---------------- position ----------------

    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) = seen(l)
        @Deprecated("Deprecated in Java") override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }
    private var gpsAt = 0L
    /** Goes on along the route where there are no satellites, as in a tunnel. */
    private val coast = NavCoast()
    private var coastJob: Job? = null

    /** The tunnels ahead on [r], when the map knows them. */
    fun tunnels(r: NavRoute, list: List<Pair<Double, Double>>) { if (tracker?.r === r) coast.tunnels(list, SystemClock.elapsedRealtime()) }

    private fun coasting(t: NavTracker) {
        coastJob?.cancel(); coast.forget()
        coastJob = scope.launch {
            while (isActive && tracker === t) {
                delay(1_000L)
                if (testDrive || _state.value?.phase != Phase.DRIVING) continue
                val was = coast.guessing; val car = CarHub.carSpeed()
                val m = coast.next(car, SystemClock.elapsedRealtime(), t.r.m[t.r.ends[t.leg.coerceAtMost(t.r.ends.size - 1)]] - 90.0) ?: continue
                if (!was) app?.remote?.addLog("Navigation: no satellites, goes on along the route")
                val (i, f) = t.r.at(m)
                moved(Pos(t.r.lat[i] + (t.r.lat[i + 1] - t.r.lat[i]) * f, t.r.lon[i] + (t.r.lon[i + 1] - t.r.lon[i]) * f, coast.pace(car), t.r.headingAt(m), 10.0, SystemClock.elapsedRealtime(), coast.waits), guessed = true)
            }
        }
    }

    private fun seen(l: Location) {
        val now = SystemClock.elapsedRealtime()
        if (l.provider == LocationManager.GPS_PROVIDER) { if (l.accuracy < 60f) gpsAt = now }
        // The mobile network's guess only counts while there is no GPS (in a garage, before the first fix).
        else if (now - gpsAt < 15_000L) return
        if (testDrive && _state.value?.phase == Phase.DRIVING) return
        val t = tracker
        if (t != null && _state.value?.phase == Phase.DRIVING) {
            val x = NavTracker.Fix(l.latitude, l.longitude, if (l.hasSpeed()) l.speed.toDouble() else null, if (l.hasBearing() && l.speed > 1.5f) l.bearing.toDouble() else null, l.accuracy.toDouble())
            if (!coast.believes(x, l.provider == LocationManager.GPS_PROVIDER, t.off(x, coast.since), now)) return
        }
        moved(Pos(l.latitude, l.longitude, if (l.hasSpeed()) l.speed.toDouble() else null, if (l.hasBearing() && l.speed > 1.5f) l.bearing.toDouble() else null, l.accuracy.toDouble(), now))
    }

    @SuppressLint("MissingPermission")
    private fun listen() {
        val a = app ?: return
        if (listening || !RouteService.hasLocation(a)) return
        val lm = a.getSystemService(LocationManager::class.java) ?: return
        listening = true
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) try {
            if (p in lm.allProviders) lm.requestLocationUpdates(p, 1_000L, 0f, gps, Looper.getMainLooper())
        } catch (_: Exception) { }
    }

    private fun unlisten() {
        if (!listening) return
        listening = false
        try { app?.getSystemService(LocationManager::class.java)?.removeUpdates(gps) } catch (_: Exception) { }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(a: LionFlowApp): Pos? {
        if (!RouteService.hasLocation(a)) return null
        val lm = a.getSystemService(LocationManager::class.java) ?: return null
        val l = lm.allProviders.mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } }
            .filter { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 120_000_000_000L }.maxByOrNull { it.elapsedRealtimeNanos } ?: return null
        return Pos(l.latitude, l.longitude, null, null, l.accuracy.toDouble(), l.elapsedRealtimeNanos / 1_000_000L)
    }

    /** Where the drive starts: a fresh position, else the last one known, else where the car last reported to be. */
    private suspend fun here(a: LionFlowApp): Pos? {
        fun fresh() = _pos.value?.takeIf { SystemClock.elapsedRealtime() - it.at in 0L..10_000L && it.accuracy < 100 }
        fresh()?.let { return it }
        lastKnown(a)?.takeIf { it.accuracy < 60 }?.let { return it }
        for (i in 0 until 24) {
            delay(500L)
            fresh()?.let { return it }
            // Indoors there may be no better position than the mobile network's.
            if (i >= 8) _pos.value?.takeIf { SystemClock.elapsedRealtime() - it.at in 0L..60_000L }?.let { return it }
        }
        lastKnown(a)?.let { return it }
        val st = CarHub.status.value
        val la = st?.lat; val lo = st?.lon
        return if (la != null && lo != null) Pos(la, lo, null, null, 100.0, 0L) else null
    }

    // ---------------- finding the way ----------------

    private suspend fun find(from: Pos, first: Boolean) {
        val a = app ?: return
        val s = _state.value ?: return
        val asked = s.points
        if (first) { _state.value = s.with(phase = Phase.ROUTING, error = null); push(_state.value) }
        val miles = a.settings.value.distanceUnit == "mi"
        val lang = L10n.lang
        val r = try {
            finder(NavApi.From(from.lat, from.lon, from.bearing?.takeIf { (from.speed ?: 0.0) > 2.0 }), asked, lang, miles, avoid(a), if (first) plan else null)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            a.remote.addLog("Navigation: ${Http.describe(e)}".take(200))
            if (first) fail("Couldn't find a route — ${Http.describe(e)}")
            else _state.value?.let { _state.value = it.with(rerouting = false); push(_state.value) }
            return
        }
        tries = 0
        val t = NavTracker(r)
        tracker = t; coasting(t)
        speech = NavSpeech(r, NavWords.of(voice?.lang ?: lang), miles, own = (voice?.lang ?: lang) != lang)
        val p = t.update(NavTracker.Fix(from.lat, from.lon, from.speed, from.bearing, from.accuracy))
        val now = _state.value ?: return
        _state.value = now.with(phase = Phase.DRIVING, points = asked, route = r, progress = p, rerouting = false, error = null)
        push(_state.value)
        if (first) say(if ((voice?.lang ?: lang) == lang) r.startText else NavWords.of(voice?.lang ?: lang).instruction(Turn.START, "", "", 0))
        energy(a, r)
        if (testDrive) drive()
    }

    private fun reroute(now: Boolean = false) {
        val from = _pos.value ?: return
        if (routeJob?.isActive == true && !now) return
        // Not more often than the free route service can be asked: after a failure, the wait gets longer.
        val wait = if (tries == 0) 4_000L else (8_000L * tries).coerceAtMost(40_000L)
        val t = SystemClock.elapsedRealtime()
        if (!now && t - lastTry < wait) return
        lastTry = t; tries++
        routeJob?.cancel()
        _state.value = (_state.value ?: return).with(rerouting = true)
        push(_state.value)
        routeJob = scope.launch { find(_pos.value ?: from, false) }
    }

    /** What the drive takes from the battery along the way, so the level on arrival can be shown (electric cars). */
    private suspend fun energy(a: LionFlowApp, r: NavRoute) {
        val st = CarHub.status.value ?: return
        if (st.energyType != "Electric") return
        try {
            val trips = CarHub.trips.value.orEmpty().mapNotNull { t ->
                val used = t.kwh ?: t.avgKwhPer100?.let { it * t.distanceKm / 100 }; val v = t.avgSpeedKmh
                if (used != null && v != null) Consumption.TripSample(t.distanceKm, used, v) else null
            }
            r.kwh = withContext(Dispatchers.Default) {
                val rd = RouteData.build(r.lat, r.lon, DoubleArray(r.size - 1) { r.m[it + 1] - r.m[it] }, DoubleArray(r.size - 1) { r.sec[it + 1] - r.sec[it] }, r.totalSec)
                val ferries = ArrayList<Ferry>()
                r.steps.forEachIndexed { i, s ->
                    if (s.turn == Turn.FERRY) { val e = r.steps.getOrNull(i + 1)?.idx ?: s.idx; ferries += Ferry("", r.lat[s.idx], r.lon[s.idx], r.lat[e], r.lon[e], 0.0, s.idx, e) }
                }
                rd.ferries = ferries
                rd.energy(Consumption.fit(trips, ChargePower.usableKwh(st)).factor)
            }
            push(_state.value)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    /** The battery level expected at the next stop (or the destination), and which of them that is. */
    fun batteryAhead(): Pair<NavPoint, Double>? {
        val s = _state.value ?: return null; val r = s.route ?: return null; val p = s.progress ?: return null
        val kwh = r.kwh ?: return null
        val st = CarHub.status.value ?: return null
        val now = CarHub.live.value.pct ?: st.batteryPct ?: return null
        val point = r.points.getOrNull(p.leg) ?: return null
        return point to (now - (kwh[r.ends[p.leg]] - kwh[p.seg]) / ChargePower.usableKwh(st) * 100.0)
    }

    // ---------------- on the way ----------------

    private fun moved(x: Pos, guessed: Boolean = false) {
        _pos.value = x
        val s = _state.value ?: return
        if (s.phase != Phase.DRIVING) return
        val t = tracker ?: return
        val was = coast.guessing && !guessed
        val p = t.update(NavTracker.Fix(x.lat, x.lon, x.speed, x.bearing, x.accuracy), if (was) coast.since else null)
        if (was) app?.remote?.addLog("Navigation: satellites again, ${Math.round(p.along - (s.progress?.along ?: p.along))} m from the guess")
        if (!guessed) { if (p.offM < 40.0) coast.sure(p.along, x.speed, CarHub.carSpeed(), SystemClock.elapsedRealtime()) else coast.beside() }
        var next = s.with(progress = p)
        p.reached?.let {
            val left = t.r.points.drop(p.leg)
            remember(left)
            next = next.with(points = left)
            say(NavWords.of(voice?.lang ?: L10n.lang).stopReached)
        }
        if (p.arrived) {
            t.r.steps.lastOrNull()?.let { last -> val v = voice; say(if (v == null || v.lang == L10n.lang) last.now else NavWords.of(v.lang).instruction(last.turn, "", "", 0)) }
            _state.value = next.with(phase = Phase.ARRIVED, rerouting = false)
            forget()
            end()
            listener?.ended()
            app?.let { NavService.stop(it) }
            return
        }
        val pop = if (p.reached == null && !s.rerouting) speech?.say(p, x.speed ?: 0.0)?.let { say(it); speech?.close == true } ?: false else false
        _state.value = next
        push(next, pop)
        if (p.offRoute) reroute()
    }

    private fun say(text: String) { val a = app ?: return; if (voiceOn(a)) voice?.say(text) }

    private fun push(s: State?, pop: Boolean = false) {
        s ?: return
        if (!s.active) return
        listener?.changed(s)
        app?.let { NavService.show(it, s, pop && !onScreen && alertOn(it)) }
    }

    // ---------------- test drive ----------------

    /** From now on (until Android Auto is disconnected) the car drives the route by itself, for checking the app at a desk. */
    fun startTestDrive() {
        testDrive = true
        val s = _state.value ?: return
        _state.value = s.with(testDrive = true)
        if (s.phase == Phase.DRIVING) drive()
    }
    fun endTestDrive() { testDrive = false; driveJob?.cancel(); driveJob = null }

    private fun drive() {
        driveJob?.cancel()
        val t = tracker ?: return
        val r = t.r
        driveJob = scope.launch {
            var sec = r.at(t.along).let { (i, f) -> r.sec[i] + (r.sec[i + 1] - r.sec[i]) * f }
            var before = t.along
            while (isActive && tracker === t) {
                delay(1_000L)
                sec += 1.0
                var i = r.sec.binarySearch(sec).let { if (it >= 0) it else -it - 2 }.coerceIn(0, r.size - 2)
                while (i < r.size - 2 && r.sec[i + 1] <= sec) i++
                val d = r.sec[i + 1] - r.sec[i]
                val m = r.m[i] + (r.m[i + 1] - r.m[i]) * (if (d <= 0) 1.0 else ((sec - r.sec[i]) / d).coerceIn(0.0, 1.0))
                val (k, f) = r.at(m)
                moved(Pos(r.lat[k] + (r.lat[k + 1] - r.lat[k]) * f, r.lon[k] + (r.lon[k + 1] - r.lon[k]) * f, (m - before).coerceAtLeast(0.0), r.headingAt(m), 4.0, SystemClock.elapsedRealtime()))
                before = m
            }
        }
    }
}
