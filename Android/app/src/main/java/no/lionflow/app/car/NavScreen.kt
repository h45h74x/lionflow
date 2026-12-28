package no.lionflow.app.car

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Build
import android.view.View
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import no.lionflow.app.R
import no.lionflow.app.car.ui.Hit
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.TripPaint
import no.lionflow.app.nav.NavGuide
import no.lionflow.app.nav.NavPoint
import no.lionflow.app.nav.Navigator
import no.lionflow.app.route.RouteService
import no.lionflow.app.ui.fmtDistance
import no.lionflow.app.ui.l10n.L10n
import no.lionflow.app.ui.l10n.TimeFmt
import no.lionflow.app.ui.l10n.tr
import java.util.Date
import kotlin.math.roundToInt

/** Starting the navigation from the car's screens. */
internal object Drive {
    /** Guides to the last of [points] and shows it. Asks for the position first, when LionFlow may not use it yet. */
    fun to(ctx: CarContext, ui: CarUi, points: List<NavPoint>, along: NavGuide.Line? = null) {
        val screens = ctx.getCarService(ScreenManager::class.java)
        if (!RouteService.hasLocation(ctx)) { screens.push(LocationAskScreen(ctx) { to(ctx, ui, points, along) }); return }
        Navigator.start(ctx, points, along)
        show(ctx, ui)
    }

    /** Shows the map as the car drives, without a destination. */
    fun look(ctx: CarContext, ui: CarUi) {
        val screens = ctx.getCarService(ScreenManager::class.java)
        // The position is first followed from now on, when it wasn't allowed before.
        if (!RouteService.hasLocation(ctx)) { screens.push(LocationAskScreen(ctx) { ui.guard.stop(); ui.guard.start(); look(ctx, ui) }); return }
        screens.push(NavScreen(ctx, ui, live = true))
    }

    /** Brings the navigation to the front. */
    fun show(ctx: CarContext, ui: CarUi) {
        val screens = ctx.getCarService(ScreenManager::class.java)
        if (screens.stackSize > 0 && screens.top is NavScreen) return
        screens.popToRoot()
        screens.push(NavScreen(ctx, ui))
    }
}

/**
 * Turn-by-turn navigation: the map over the whole screen, with Android Auto's own cards for the next turn, the lanes
 * and the time of arrival. The map shows how fast the car goes and the battery expected at the next stop.
 *
 * With [live] it also shows when there is nowhere to go: the same map as the car drives, with the speed and the battery.
 */
internal class NavScreen(ctx: CarContext, ui: CarUi, private val live: Boolean = false) : DrawnScreen(ctx, ui) {
    private val map = NavMap(ctx, lifecycleScope, { what, e -> ui.log(what, e) }, { redraw() }, NavWorld(ctx, { what, e -> ui.log(what, e) }) { redraw() })
        .also { it.tilt = CarHub.app(ctx).settings.raw(NavMap.FLAT) != "1" }
    private var seen = ""
    private var over = ""

    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    Navigator.state.collect { s ->
                        // Ended somewhere else (another app navigates now, or by voice): nothing left to show here.
                        if (s == null && live) { map.overview = false; if (seen.isNotEmpty()) { seen = ""; invalidate() }; redraw(); return@collect }
                        if (s == null) { if (screenManager.stackSize > 1 && screenManager.top === this@NavScreen) goBack(); return@collect }
                        // Android Auto's cards are only sent again when what they say has changed.
                        val now = face(s)
                        if (now != seen) { seen = now; invalidate() }
                        if (!map.live) redraw()
                    }
                }
                launch {
                    while (true) {
                        if (map.live) {
                            // The 3D world draws itself; only what lies over it is drawn here, and only when it says something new.
                            delay(150L)
                            map.feed(Navigator.state.value, here())
                            val now = overlay()
                            if (now != over) { over = now; redraw() }
                        } else {
                            // Until it is ready, the flat map: drawn often while the car moves, so it glides.
                            delay(if ((here()?.speed ?: 0.0) > 1.0) 50L else 300L); redraw()
                        }
                    }
                }
                launch { while (true) { delay(10_000L); ui.guard.update(); CarHub.refresh(carContext, force = true); CarHub.askCar(carContext) } }
            }
        }
    }

    private fun face(s: Navigator.State): String {
        val p = s.progress; val mi = NavLink.miles(carContext)
        return "${s.phase}:${s.rerouting}:${p?.next}:${p?.let { NavLink.distance(it.toStep, mi) }}:${p?.let { NavLink.distance(it.toEnd, mi) }}:${(s.secLeft / 60).toInt()}:" +
            "${(System.currentTimeMillis() + s.secLeft * 1000).toLong() / 60_000}:${battery()?.second?.roundToInt()}:${s.points.size}:${(p?.toStep ?: 0.0) < LANES_M}"
    }

    /** Where the car is: as the navigation knows it, else from the phone's GPS. */
    private fun here(): Navigator.Pos? = Navigator.pos.value?.takeIf { Navigator.state.value != null } ?: ui.guard.fix.value?.let { l ->
        Navigator.Pos(l.latitude, l.longitude, if (l.hasSpeed()) l.speed.toDouble() else null, if (l.hasBearing() && l.speed > 1.5f) l.bearing.toDouble() else null, l.accuracy.toDouble(), l.elapsedRealtimeNanos / 1_000_000L)
    }

    private fun speed(): Float? = (if (Navigator.state.value?.testDrive == true) Navigator.pos.value?.speed?.toFloat() else ui.guard.speed.value) ?: here()?.speed?.toFloat()
    private fun overlay(): String { val b = battery(); return "${speed()?.let { (it * (if (NavLink.miles(carContext)) 2.23694f else 3.6f)).roundToInt() }}:${b?.first?.name}:${b?.second?.roundToInt()}:${level()}:${CarTheme.refresh(carContext).dark}:${CarMap.satellite(carContext)}" }

    override fun under(c: Context): View? = map.world?.view(c)
    override fun shown() { map.tilt = CarHub.app(carContext).settings.raw(NavMap.FLAT) != "1"; map.on = true; Navigator.onScreen = true }
    override fun hidden() { map.hide(); Navigator.onScreen = false }

    override val themeButton: Boolean get() = false

    override fun buttons(): List<Btn> {
        val s = Navigator.state.value
        if (s == null && live) return listOf(
            Btn(R.drawable.ic_car_search) { screenManager.push(TripSearchScreen(carContext, ui)) },
            Btn(R.drawable.ic_car_tune) { screenManager.push(NavLookScreen(carContext)) },
        )
        val end = Btn(R.drawable.ic_car_close) { Navigator.stop(); if (!live) goBack() }
        if (s?.phase == Navigator.Phase.FAILED) return listOf(Btn(R.drawable.ic_car_refresh) { Navigator.retry() }, end)
        if (s?.phase == Navigator.Phase.ARRIVED) return listOf(end)
        val voice = Navigator.voiceOn(carContext)
        return listOf(
            Btn(if (voice) R.drawable.ic_car_voice else R.drawable.ic_car_voice_off) {
                Navigator.setVoice(carContext, !voice); invalidate()
                CarToast.makeText(carContext, tr(if (voice) "Voice guidance off" else "Voice guidance on"), CarToast.LENGTH_SHORT).show()
            },
            Btn(R.drawable.ic_car_tune) { screenManager.push(NavOptionsScreen(carContext)) },
            end,
        )
    }

    override fun mapButtons(): List<Btn> {
        val whole = Navigator.state.value?.route != null
        if (!whole && !(live && Navigator.state.value == null)) return emptyList()
        // While the whole way shows, only the way back to following the car.
        if (map.overview) return listOf(Btn(R.drawable.ic_car_center) { follow() })
        return listOfNotNull(
            Btn(R.drawable.ic_car_plus) { if (map.closer < 3) map.closer++; redraw() },
            Btn(R.drawable.ic_car_minus) { if (map.closer > -9) map.closer--; redraw() },
            Btn(if (map.tilt) R.drawable.ic_car_2d else R.drawable.ic_car_3d) { map.tilt = !map.tilt; CarHub.app(carContext).settings.setRaw(NavMap.FLAT, if (map.tilt) "" else "1"); invalidate(); redraw() },
            Btn(R.drawable.ic_car_route) { overview() }.takeIf { whole },
        )
    }

    fun overview() { map.overview = true; invalidate(); redraw() }
    fun follow() { map.overview = false; map.closer = 0; invalidate(); redraw() }

    private fun battery() = Navigator.batteryAhead()

    /** With nowhere to go: the battery (or the fuel) and the range now. */
    private fun level(): Pair<Double, String>? {
        if (!live || Navigator.state.value != null) return null
        val st = CarHub.status.value ?: return null; val now = CarHub.live.value
        val fuel = st.energyType == "Fuel"
        val pct = (if (fuel) st.fuelPct ?: st.batteryPct else now.pct ?: st.batteryPct) ?: return null
        val range = if (fuel) st.fuelRangeKm ?: st.rangeKm else now.rangeKm ?: st.rangeKm
        return pct to "${pct.roundToInt()} %" + (range?.let { " · " + fmtDistance(it, CarHub.app(carContext).settings.value) } ?: "")
    }

    override fun cards(t: NavigationTemplate.Builder) {
        val s = Navigator.state.value ?: return
        val p = s.progress; val r = s.route
        val mi = NavLink.miles(carContext)
        when (s.phase) {
            Navigator.Phase.LOCATING, Navigator.Phase.ROUTING -> t.setNavigationInfo(RoutingInfo.Builder().setLoading(true).build())
            Navigator.Phase.FAILED -> t.setNavigationInfo(MessageInfo.Builder(tr("Couldn't start the navigation")).setText(tr(s.error ?: "Something went wrong.")).build())
            Navigator.Phase.ARRIVED -> {
                val m = MessageInfo.Builder(tr("You have arrived")).setText(s.dest.name.ifBlank { "—" })
                r?.steps?.lastOrNull()?.let { m.setImage(TurnArt.icon(it)) }
                t.setNavigationInfo(m.build())
            }
            Navigator.Phase.DRIVING -> {
                val step = s.step
                if (p == null || r == null || step == null || s.rerouting) t.setNavigationInfo(RoutingInfo.Builder().setLoading(true).build())
                else {
                    val info = RoutingInfo.Builder().setCurrentStep(NavLink.step(step, s.points.firstOrNull(), p.toStep < LANES_M), NavLink.distance(p.toStep, mi))
                    // The step after it, when it comes right after.
                    r.steps.getOrNull(p.next + 1)?.takeIf { it.m - step.m < 400 && !step.turn.arrives }?.let { info.setNextStep(NavLink.step(it, s.points.firstOrNull(), false)) }
                    t.setNavigationInfo(info.build())
                }
                if (p != null) {
                    val b = battery()?.second
                    t.setDestinationTravelEstimate(NavLink.estimate(p.toEnd, s.secLeft, mi, b.takeIf { s.points.size == 1 }, if (b != null) carContext.icon(R.drawable.ic_car_battery) else null))
                }
            }
        }
    }

    override fun draw(c: Canvas, k: Kit, pressed: String?, hits: MutableList<Hit>) {
        val u = k.u; val pal = k.pal
        val full = RectF(0f, 0f, k.st.width.toFloat(), k.st.height.toFloat())
        val free = RectF(k.st.header.left, k.st.header.top + 1f * u, k.st.header.right, k.st.body.bottom + 3f * u)
        val s = Navigator.state.value
        map.draw(c, k, full, free, s, here(), true)
        if (map.overview || s == null && !live) return

        // At the bottom left of the free part: the speed, and beside it the battery at the next stop.
        val set = CarHub.app(carContext).settings.value
        val mi = set.distanceUnit == "mi"
        val sr = min(9.4f * u, min(free.width(), free.height()) * 0.14f)
        val cx = free.left + 2.4f * u + sr; val cy = free.bottom - 3.4f * u - sr
        val v = speed()
        if (v != null) TripPaint.speedDial(c, k, cx, cy, sr, (v * (if (mi) 2.23694f else 3.6f)).roundToInt(), if (mi) "mph" else "km/h")
        var y = cy - sr - 3.6f * u
        fun chip(text: String, bg: Int, fg: Int) {
            val t = k.text(3.4f, fg, Kit.medium)
            val label = k.ellipsize(text, t, free.width() * 0.5f)
            val w = t.measureText(label) + 3.8f * u
            val box = RectF(free.left + 2.4f * u, y - 3.1f * u, free.left + 2.4f * u + w, y + 3.1f * u)
            c.drawRoundRect(box, 3.1f * u, 3.1f * u, k.fill(bg))
            t.textAlign = android.graphics.Paint.Align.LEFT
            c.drawText(label, box.left + 1.9f * u, k.mid(t, box.centerY()), t)
            y -= 7.4f * u
        }
        fun charge(pct: Double, text: String) = chip(text, if (pct < 10) pal.red else if (pct < 20) pal.orange else Kit.alpha(pal.card, 0.94f), if (pct < 20) 0xFF10140A.toInt() else pal.text)
        battery()?.let { (at, pct) -> charge(pct, "≈ ${pct.coerceIn(0.0, 100.0).roundToInt()} % · ${at.name}") }
        level()?.let { (pct, text) -> charge(pct, text) }
        if (s?.testDrive == true) chip(tr("Test drive"), pal.accent, pal.onAccent)
    }

    private fun min(a: Float, b: Float) = kotlin.math.min(a, b)

    override fun tapped(key: String) {}

    private companion object { const val LANES_M = 700.0 }
}

/** The choices while navigating: what to avoid, the map's look, and the next stop. */
internal class NavOptionsScreen(ctx: CarContext) : Screen(ctx) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        val s = Navigator.state.value
        if (s != null && s.points.size > 1) list.addItem(Row.Builder().setTitle(tr("Skip the next stop")).addText(s.points[0].name.ifBlank { "—" })
            .setOnClickListener { Navigator.skipStop(); screenManager.pop() }.build())
        fun avoid(title: String, what: Char) = list.addItem(Row.Builder().setTitle(tr(title))
            .setToggle(Toggle.Builder { on -> Navigator.setAvoid(carContext, what, on) }.setChecked(Navigator.avoids(carContext, what)).build()).build())
        avoid("Avoid toll roads", 't'); avoid("Avoid motorways", 'h'); avoid("Avoid ferries", 'f')
        list.addItem(Row.Builder().setTitle(tr("Alert sound before turns")).addText(tr("When another app is on the screen"))
            .setToggle(Toggle.Builder { on -> Navigator.setAlert(carContext, on) }.setChecked(Navigator.alertOn(carContext)).build()).build())
        list.addItem(Row.Builder().setTitle(tr("How the map looks")).addText(tr("Satellite pictures, light or dark, and your car")).setBrowsable(true)
            .setOnClickListener { screenManager.push(NavLookScreen(carContext)) }.build())
        return ListTemplate.Builder().setTitle(tr("Navigation")).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** How the map looks: satellite pictures, light or dark, and which car drives on it. */
internal class NavLookScreen(ctx: CarContext) : Screen(ctx) {
    private val set get() = CarHub.app(carContext).settings

    override fun onGetTemplate(): Template {
        val v = set.value; val list = ItemList.Builder()
        list.addItem(Row.Builder().setTitle(tr("Satellite pictures"))
            .setToggle(Toggle.Builder { on -> CarMap.setSatellite(carContext, on) }.setChecked(CarMap.satellite(carContext)).build()).build())
        list.addItem(Row.Builder().setTitle(tr("Plain grey buildings")).addText(tr("Without colours and windows"))
            .setToggle(Toggle.Builder { on -> set.update { it.copy(mapPlain = on) } }.setChecked(v.mapPlain).build()).build())
        list.addItem(Row.Builder().setTitle(tr("Seen straight from above"))
            .setToggle(Toggle.Builder { on -> set.setRaw(NavMap.FLAT, if (on) "1" else "") }.setChecked(set.raw(NavMap.FLAT) == "1").build()).build())
        list.addItem(Row.Builder().setTitle(tr("Dark mode")).addText(tr(CarTheme.CHOICES.firstOrNull { it.first == CarTheme.choice(carContext) }?.second ?: "Automatic")).setBrowsable(true)
            .setOnClickListener { screenManager.push(PickScreen(carContext, "Dark mode", CarTheme.CHOICES.map { Triple(it.first, it.second, null) }, { CarTheme.choice(carContext) }) { k -> CarTheme.choose(carContext, k) }) }.build())
        list.addItem(Row.Builder().setTitle(tr("Type of car")).addText(tr(NavWorld.KINDS.firstOrNull { it.first == v.mapCar }?.second ?: "SUV")).setBrowsable(true)
            .setOnClickListener { screenManager.push(PickScreen(carContext, "Type of car", NavWorld.KINDS.map { Triple(it.first, it.second, null) }, { set.value.mapCar }) { k -> set.update { it.copy(mapCar = k) } }) }.build())
        list.addItem(Row.Builder().setTitle(tr("Colour of the car")).addText(tr(NavWorld.PAINTS.firstOrNull { it.first == v.mapCarPaint }?.second?.first ?: "White")).setBrowsable(true)
            .setOnClickListener { screenManager.push(PickScreen(carContext, "Colour of the car", NavWorld.PAINTS.map { Triple(it.first, it.second.first, it.second.second) }, { set.value.mapCarPaint }) { k -> set.update { it.copy(mapCarPaint = k) } }) }.build())
        return ListTemplate.Builder().setTitle(tr("How the map looks")).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** One of several to pick, a few at a time where the car allows no more in one list. Each: its key, what it is called, and a colour to show. */
internal class PickScreen(ctx: CarContext, private val title: String, private val all: List<Triple<String, String, Int?>>, private val now: () -> String, private val pick: (String) -> Unit) : Screen(ctx) {
    private var from = 0

    override fun onGetTemplate(): Template {
        val room = try { carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST) } catch (_: Exception) { 6 }.coerceAtLeast(3)
        val some = if (all.size <= room) all else all.drop(from).take(room - 1)
        val list = ItemList.Builder()
        for ((key, name, colour) in some) list.addItem(Row.Builder().setTitle((if (key == now()) "✓ " else "") + tr(name)).apply { if (colour != null) setImage(dot(colour)) }
            .setOnClickListener { pick(key); screenManager.pop() }.build())
        if (all.size > room) list.addItem(Row.Builder().setTitle(tr("More")).setOnClickListener { from = if (from + room - 1 >= all.size) 0 else from + room - 1; invalidate() }.build())
        return ListTemplate.Builder().setTitle(tr(title)).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }

    private fun dot(colour: Int): CarIcon {
        val b = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888); val c = Canvas(b); val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFF9BA2AC.toInt(); c.drawCircle(48f, 48f, 44f, p); p.color = colour or (0xFF shl 24); c.drawCircle(48f, 48f, 40f, p)
        return CarIcon.Builder(androidx.core.graphics.drawable.IconCompat.createWithBitmap(b)).build()
    }
}

/** Before Android asks for the position on the phone: what it is for. */
internal class LocationAskScreen(ctx: CarContext, private val then: () -> Unit) : Screen(ctx) {
    override fun onGetTemplate(): Template {
        val ask = Action.Builder().setTitle(tr("Continue")).setOnClickListener(ParkedOnlyOnClickListener.create {
            val want = ArrayList<String>()
            want += Manifest.permission.ACCESS_FINE_LOCATION; want += Manifest.permission.ACCESS_COARSE_LOCATION
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(carContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                want += Manifest.permission.POST_NOTIFICATIONS
            CarToast.makeText(carContext, tr("Answer on the phone"), CarToast.LENGTH_LONG).show()
            carContext.requestPermissions(want) { _, _ ->
                if (RouteService.hasLocation(carContext)) { screenManager.remove(this); then() }
                else CarToast.makeText(carContext, tr("Location wasn't allowed. You can allow it in the phone's settings"), CarToast.LENGTH_LONG).show()
            }
        }).build()
        return MessageTemplate.Builder(tr("LionFlow uses your location while you navigate, to show where you are and guide you. Your position and destination are sent to the route service to find the way. It is not used for ads."))
            .setTitle(tr("Navigation")).setHeaderAction(Action.BACK).setIcon(CarIcon.Builder(carContext.icon(R.drawable.ic_car_navigate)).build()).addAction(ask).build()
    }
}

/** Android Auto is back after a drive that was cut short (a stop to charge): go on where it was left? */
internal class NavResumeScreen(ctx: CarContext, private val ui: CarUi, private val points: List<NavPoint>) : Screen(ctx) {
    override fun onGetTemplate(): Template = MessageTemplate.Builder(points.last().name.ifBlank { "—" })
        .setTitle(tr("Continue the navigation?")).setHeaderAction(Action.BACK).setIcon(CarIcon.Builder(carContext.icon(R.drawable.ic_car_navigate)).build())
        .addAction(Action.Builder().setTitle(tr("Continue")).setOnClickListener { Drive.to(carContext, ui, points) }.build())
        .addAction(Action.Builder().setTitle(tr("No thanks")).setOnClickListener { Navigator.dropUnfinished(carContext); screenManager.pop() }.build())
        .build()
}

/** What the navigation can tell when asked by voice: the arrival, what is left, the next turn. */
internal fun navAnswer(ctx: CarContext, act: String): String? {
    val s = Navigator.state.value ?: return null
    val p = s.progress ?: return null
    val set = CarHub.app(ctx).settings.value
    val at = java.text.SimpleDateFormat(TimeFmt.pattern("HH:mm"), L10n.locale).format(Date(System.currentTimeMillis() + (s.secLeft * 1000).toLong()))
    return when (act) {
        "eta", "time_to_destination" -> tr("≈ {0} · arrive {1}").replace("{0}", carDuration(s.secLeft / 60)).replace("{1}", at)
        "distance_to_destination" -> fmtDistance(p.toEnd / 1000, set) + " · " + s.dest.name
        "query_destination" -> s.dest.name
        "query_current_road" -> s.route?.roadAt(p.along)?.ifEmpty { null }
        "distance_to_next_turn", "query_next_turn", "time_to_next_turn", "show_directions_list" -> s.step?.let { carShortDistance(no.lionflow.app.nav.NavShow.round(p.toStep), set) + " · " + it.text }
        else -> null
    }
}
