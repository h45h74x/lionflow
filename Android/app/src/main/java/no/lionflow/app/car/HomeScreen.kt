package no.lionflow.app.car

import android.graphics.Canvas
import android.graphics.Paint
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import no.lionflow.app.R
import no.lionflow.app.data.HomeLayout
import no.lionflow.app.door.GarageDoor
import no.lionflow.app.car.ui.Hit
import no.lionflow.app.car.ui.HomeModel
import no.lionflow.app.car.ui.HomePaint
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.Tone
import no.lionflow.app.model.ChargePower
import no.lionflow.app.model.Garage
import no.lionflow.app.model.VehicleStatus
import no.lionflow.app.plan.SavedRoutes
import no.lionflow.app.ui.fmtDistance
import no.lionflow.app.ui.fmtTemp
import no.lionflow.app.ui.l10n.tr
import kotlin.math.roundToInt

/** "1 h 20 min" / "35 min", in the app's language. */
internal fun carDuration(minutes: Double): String {
    val t = minutes.roundToInt().coerceAtLeast(0)
    return if (t >= 60) tr("${t / 60} h ${t % 60} min") else "$t min"
}

/** What goes under a screen's title: what is happening right now, else how fresh the car's numbers are. */
internal fun carStatusLine(): Pair<String, Int> {
    CarHub.message.value?.let { return tr(it) to Tone.TEXT }
    if (CarHub.loading.value && CarHub.status.value != null) return tr("Updating…") to Tone.MUTED
    return tr(CarHub.updatedLine()) to Tone.MUTED
}

/** "NRK" in a ring, for the button that opens NRK TV. */
internal fun nrkBadge(): CarIcon {
    val n = 96
    val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.color = 0xFFFFFFFF.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = n * 0.07f
    c.drawCircle(n / 2f, n / 2f, n / 2f - p.strokeWidth, p)
    p.style = Paint.Style.FILL; p.textAlign = Paint.Align.CENTER
    p.typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD); p.textSize = n * 0.30f
    c.drawText("NRK", n / 2f, n / 2f + p.textSize * 0.36f, p)
    return CarIcon.Builder(IconCompat.createWithBitmap(b)).build()
}

/** A garage door with its number under the roof, for the button of each door when two are set up. */
internal fun garageBadge(number: Int): CarIcon {
    val n = 96
    val u = n / 24f
    val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.color = 0xFFFFFFFF.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = 2f * u
    p.strokeJoin = Paint.Join.ROUND; p.strokeCap = Paint.Cap.ROUND
    // The same house shape as the garage icon: walls and roof.
    val roof = android.graphics.Path().apply { moveTo(3 * u, 21 * u); lineTo(3 * u, 10 * u); lineTo(12 * u, 3.5f * u); lineTo(21 * u, 10 * u); lineTo(21 * u, 21 * u) }
    c.drawPath(roof, p)
    p.style = Paint.Style.FILL; p.textAlign = Paint.Align.CENTER
    p.typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD); p.textSize = 11 * u
    c.drawText(number.toString(), 12 * u, 19.5f * u, p)
    return CarIcon.Builder(IconCompat.createWithBitmap(b)).build()
}

/**
 * The record button: a ring, with a red dot inside while a route is being recorded (so it also shows that it records).
 */
internal fun recordBadge(on: Boolean): CarIcon {
    val n = 96
    val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.color = if (on) 0xFFE53935.toInt() else 0xFFFFFFFF.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = n * 0.07f
    c.drawCircle(n / 2f, n / 2f, n / 2f - p.strokeWidth, p)
    p.style = Paint.Style.FILL
    c.drawCircle(n / 2f, n / 2f, if (on) n * 0.26f else n * 0.14f, p)
    return CarIcon.Builder(IconCompat.createWithBitmap(b)).build()
}

/** Starts or stops recording this drive's route by hand, and says so on the car's screen. */
internal fun toggleRecording(ctx: CarContext) {
    val was = no.lionflow.app.route.RouteService.recording.value
    val ok = no.lionflow.app.route.RouteService.toggle(ctx)
    val text = when {
        !ok -> "Route recording needs location access: allow it for LionFlow on the phone"
        was -> "Route recording stopped"
        else -> "Recording route"
    }
    CarToast.makeText(ctx, tr(text), CarToast.LENGTH_LONG).show()
}

/**
 * The start screen in the car: the car's name, a battery gauge with what the car is doing, and big tiles for the
 * rest. Dark or light (the sun / moon button switches; without a choice it follows the car).
 */
internal class HomeScreen(ctx: CarContext, ui: CarUi) : DrawnScreen(ctx, ui) {
    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { combine(CarHub.status, CarHub.message, CarHub.loading, CarHub.trips) { _, _, _, _ -> Unit }.collect { redraw() } }
                launch { SavedRoutes.changes.collect { redraw() } }
                launch { combine(GarageDoor.config, GarageDoor.second.config) { _, _ -> Unit }.collect { invalidate() } }
                launch { while (true) { delay(10_000L); CarHub.refresh(carContext, force = true); CarHub.askCar(carContext) } }   // fresh numbers while it shows
                launch { CarHub.live.collect { redraw() } }   // battery and range straight from the car
                launch { no.lionflow.app.route.RouteService.recording.collect { invalidate() } }   // the record button's dot
                // The speed is read again every 5 seconds (that also keeps "reported … ago" right).
                // The speed dial follows live, as on the trip screen.
                launch { while (true) { ui.guard.update(); redraw(); delay(1_000L) } }
                launch { ui.guard.speed.collect { redraw() } }
            }
        }
    }

    /** Whether there is more than one car to switch between (looked up when the screen comes on show). */
    private var several = false

    override fun shown() {
        several = Garage.hasSeveral(CarHub.app(carContext))
        ui.guard.askPermissions()
        CarHub.refresh(carContext)
        CarHub.askCar(carContext)
        CarHub.loadTrips(carContext)
        // Whether the NRK button belongs here is looked up in the background the first time.
        Where.warm(carContext) { invalidate() }
    }

    private fun openVideo(site: VideoSite) {
        ui.guard.update()
        if (ui.guard.parked.value) screenManager.push(YouTubeScreen(carContext, ui, site))
        else CarToast.makeText(carContext, tr(ui.guard.reason), CarToast.LENGTH_LONG).show()
    }

    override val themeButton: Boolean get() = false

    /** The buttons at the top right: which and in what order is chosen on the phone (Settings → Android Auto). */
    override fun buttons(): List<Btn> {
        val pal = CarTheme.refresh(carContext)
        val s = CarHub.app(carContext).settings.value
        val fuelOnly = CarHub.status.value?.energyType == "Fuel"
        // With two doors set up, the garage button becomes one per door (each with its number), so either opens
        // straight away; one button fewer is taken from the rest to keep within Android Auto's room.
        val doors = GarageDoor.configuredDoors()
        val split = doors.size > 1
        val ids = HomeLayout.carButtons(s) { carButtonFits(carContext, it) }
            .let { if (split && "garage" in it) HomeLayout.carButtons(s, HomeLayout.CAR_BUTTONS_MAX - 1) { i -> carButtonFits(carContext, i) } else it }
        return ids.flatMap { id ->
            if (id == "garage" && split) doors.map { d -> Btn(custom = garageBadge(d.number)) { screenManager.push(GarageScreen(carContext, ui, d)) } }
            else listOf(when (id) {
                // Sun in the dark look (switch to light), moon in the light look.
                "theme" -> Btn(if (pal.dark) R.drawable.ic_car_sun else R.drawable.ic_car_moon) { CarTheme.toggle(carContext); invalidate(); redraw() }
                "garage" -> Btn(R.drawable.ic_car_garage) { screenManager.push(GarageScreen(carContext, ui)) }
                "youtube" -> Btn(R.drawable.ic_car_play, tint = CarColor.RED) { openVideo(VideoSite.YouTube) }
                "nrk" -> Btn(custom = nrkBadge()) { openVideo(VideoSite.NrkTv) }
                "plan" -> Btn(R.drawable.ic_car_search) { tapped("plan") }
                "chargers" -> Btn(if (fuelOnly) R.drawable.ic_car_fuel else R.drawable.ic_car_charger) { tapped("chargers") }
                "trips" -> Btn(R.drawable.ic_car_history) { tapped("trips") }
                "info" -> Btn(R.drawable.ic_car_gauge) { tapped("info") }
                "record" -> Btn(custom = recordBadge(no.lionflow.app.route.RouteService.recording.value)) { toggleRecording(carContext) }
                else -> Btn(R.drawable.ic_car_refresh) { CarHub.refresh(carContext, force = true); CarHub.loadTrips(carContext, force = true) }
            })
        }
    }

    override fun draw(c: Canvas, k: Kit, pressed: String?, hits: MutableList<Hit>) = HomePaint.draw(c, k, model(), pressed, hits)

    override fun tapped(key: String) {
        when (key) {
            "nav" -> Drive.show(carContext, ui)
            "live" -> Drive.look(carContext, ui)
            "plan" -> screenManager.push(TripSearchScreen(carContext, ui))
            "chargers" -> screenManager.push(ChargerListScreen(carContext, ui))
            "saved" -> screenManager.push(SavedListScreen(carContext, ui))
            "trips" -> screenManager.push(TripListScreen(carContext, ui))
            "info", HomePaint.GAUGE, HomePaint.PHOTO -> screenManager.push(CarInfoScreen(carContext, ui))
            "switch" -> screenManager.push(CarListScreen(carContext, ui))
        }
    }

    /** The photo last read, with the file and the time it was changed, so a new photo is read again and the same one is not. */
    private var photo: Triple<String, Long, android.graphics.Bitmap?>? = null
    /** When the photo's file was last looked at: the screen is drawn every second, the file is looked at every 5. */
    private var photoChecked = 0L

    /** The car's photo from the phone app, if there is one and it is not turned off (Settings → Home screens → Android Auto). */
    private fun photo(hidden: Set<String>): android.graphics.Bitmap? {
        if ("photo" in hidden) return null
        val now = android.os.SystemClock.elapsedRealtime()
        if (photo != null && now - photoChecked < 5_000L) return photo?.third
        photoChecked = now
        val app = CarHub.app(carContext)
        val path = try { app.api.cachedVehicle()?.vin?.let { app.settings.photoFor(it) } } catch (_: Exception) { null }?.substringBefore("?")
        val changed = path?.let { java.io.File(it).lastModified() } ?: 0L
        if (path == null || changed == 0L) { photo = Triple("", 0L, null); return null }
        photo?.let { (p, t, b) -> if (p == path && t == changed) return b }
        // Sharp enough to fill the car's screen, small enough to keep: its longest side about 1600 pixels.
        val b = no.lionflow.app.data.CarPhoto.load(path, maxSide = 1600)
        photo = Triple(path, changed, b)
        return b
    }

    private fun model(): HomeModel {
        val s = CarHub.app(carContext).settings.value
        val st = CarHub.status.value
        val (status, tone) = carStatusLine()
        val fuelOnly = st?.energyType == "Fuel"

        // Which tiles and lines are shown is chosen on the phone (Settings → Home screens → Android Auto).
        val hidden = no.lionflow.app.data.HomeLayout.hidden(s.carHidden)
        val tiles = ArrayList<HomeModel.Tile>()
        // Planning is about the battery: a car that only burns fuel is guided to the place at once.
        if ("plan" !in hidden) tiles += if (fuelOnly) HomeModel.Tile("plan", tr("Navigate"), tr("Search for a place"), R.drawable.ic_car_search)
            else HomeModel.Tile("plan", tr("Plan a trip"), tr("Battery % on arrival"), R.drawable.ic_car_search)
        if ("live" !in hidden && !no.lionflow.app.nav.Navigator.active) tiles += HomeModel.Tile("live", tr("Live map"), tr("Without a destination"), R.drawable.ic_car_navigate)
        if ("chargers" !in hidden) tiles += HomeModel.Tile("chargers", tr(if (fuelOnly) "Fuel stations" else if (st?.energyType == "Hybrid") "Chargers & fuel" else "Chargers"), tr("Nearest first"),
            if (fuelOnly) R.drawable.ic_car_fuel else R.drawable.ic_car_charger)
        val saved = if (SavedRoutes.fromPlay(carContext) && "saved" !in hidden) SavedRoutes.all(carContext) else emptyList()
        if (saved.isNotEmpty()) tiles += HomeModel.Tile("saved", tr("Saved routes"), if (saved.size == 1) saved[0].name else tr("${saved.size} routes"), R.drawable.ic_car_route)
        val trips = CarHub.trips.value
        val weekKm = trips?.filter { (it.startMillis ?: 0L) >= System.currentTimeMillis() - 7 * 86_400_000L }?.sumOf { it.distanceKm }
        if ("trips" !in hidden) tiles += HomeModel.Tile("trips", tr("Previous trips"), if (weekKm == null) tr("Loading…") else tr("7 days: ${fmtDistance(weekKm, s)}"), R.drawable.ic_car_history)
        if ("info" !in hidden) tiles += HomeModel.Tile("info", tr("Car Info"), st?.odometerKm?.let { fmtDistance(it, s) } ?: tr("Details from the car"), R.drawable.ic_car_gauge)
        // In the order chosen on the phone; "Switch car" stays last.
        val arranged = tiles.sortedBy { no.lionflow.app.data.HomeLayout.rank(no.lionflow.app.data.HomeLayout.CAR, s.carOrder, it.key) }.toMutableList()
        // The drive under way comes first, whatever else is chosen.
        no.lionflow.app.nav.Navigator.state.value?.takeIf { it.active }?.let { n -> arranged.add(0, HomeModel.Tile("nav", tr("Navigation"), n.dest.name, R.drawable.ic_car_navigate, true)) }
        if (several) arranged += HomeModel.Tile("switch", tr("Switch car"), s.carName, R.drawable.ic_car_switch)

        // The speed in its own dial, as big as the battery (unless turned off under Home screens → Android Auto).
        val miles = s.distanceUnit == "mi"
        val speed = if ("speed" in no.lionflow.app.data.HomeLayout.hidden(s.carHidden)) null else HomeModel.Speed(
            (ui.guard.speed.value ?: 0f.takeIf { ui.guard.parked.value })?.let { v -> (v * (if (miles) 2.23694f else 3.6f)).roundToInt() },
            if (miles) "mph" else "km/h", if (miles) 80f else 130f,
        )
        // The time (some cars show no clock while Android Auto is on screen), above the speed. Redrawn every second.
        val clock = if ("clock" in hidden) null else java.text.SimpleDateFormat(no.lionflow.app.ui.l10n.TimeFmt.pattern("HH:mm"), no.lionflow.app.ui.l10n.L10n.locale).format(java.util.Date())
        return HomeModel(s.carName, status, tone, st?.let { gauge(it, s) }, tr("Getting the car's status…"), arranged, speed, photo(hidden), clock)
    }

    private fun gauge(st: VehicleStatus, s: no.lionflow.app.data.AppSettings): HomeModel.Gauge {
        val fuelOnly = st.energyType == "Fuel"
        // The car's own reading (live, while Android Auto runs) before the one from the brand's server.
        val live = CarHub.live.value
        val pct = if (fuelOnly) st.fuelPct ?: st.batteryPct else live.pct ?: st.batteryPct
        val range = if (fuelOnly) st.fuelRangeKm ?: st.rangeKm else live.rangeKm ?: st.rangeKm
        val hidden = no.lionflow.app.data.HomeLayout.hidden(s.carHidden)
        // Each line with the part it belongs to, to put them in the order chosen on the phone. The fuel and
        // pre-heating lines can't be chosen: they follow charging and the outside temperature.
        val tagged = ArrayList<Pair<Double, HomeModel.Line>>()
        fun rank(id: String, anchor: String? = null) = no.lionflow.app.data.HomeLayout.rank(no.lionflow.app.data.HomeLayout.CAR, s.carOrder, id, anchor)
        val lines = object {
            var id = "speed"
            var anchor: String? = null
            operator fun plusAssign(l: HomeModel.Line) { tagged += rank(id, anchor) to l }
        }
        // How fast the car is going right now, from the car itself (else the phone's GPS). First, so it is never cut off.
        // (The speed has its own dial beside the tiles.)
        val doors = HomeModel.Line(R.drawable.ic_car_lock, CarHub.doorsLine(st), if (st.openDoors.isNotEmpty() || st.locked == false) Tone.WARN else Tone.TEXT)
        val showDoors = "doors" !in hidden
        val showCharging = "charging" !in hidden
        fun doorsLine() { lines.id = "doors"; lines += doors }
        if (fuelOnly) { if (showDoors) doorsLine() }
        else when {
            st.isCharging -> {
                if (showCharging) {
                    lines.id = "charging"
                    lines += HomeModel.Line(R.drawable.ic_car_bolt, tr("Charging") + (ChargePower.label(st)?.let { " · $it" } ?: ""), Tone.GOOD)
                    st.remainingMinutes?.takeIf { it > 0 }?.let { lines += HomeModel.Line(R.drawable.ic_car_history, tr("Full in") + " " + carDuration(it.toDouble()), Tone.GOOD) }
                }
                if (showDoors) doorsLine()
            }
            else -> {
                if (showDoors) doorsLine()
                lines.id = "charging"
                if (showCharging) lines += HomeModel.Line(R.drawable.ic_car_bolt, tr(when { st.chargingStatus == "Finished" -> "Charging complete"; st.plugged -> "Plugged in"; else -> "Not plugged in" }),
                    if (st.plugged || st.chargingStatus == "Finished") Tone.GOOD else Tone.TEXT)
            }
        }
        // A plug-in hybrid: the tank in one short line (its range is in Car Info).
        lines.id = "fuel"; lines.anchor = "charging"
        if (!fuelOnly && st.fuelPct != null) lines += HomeModel.Line(R.drawable.ic_car_fuel, tr("Fuel") + " ${st.fuelPct.roundToInt()} %", Tone.TEXT)
        lines.id = "outside"; lines.anchor = null
        if ("outside" !in hidden) st.outsideTempC?.let { lines += HomeModel.Line(R.drawable.ic_car_climate, fmtTemp(it, s) + " " + tr("outside"), Tone.TEXT) }
        lines.id = "preheat"; lines.anchor = "outside"
        if (st.preconditioningOn) lines += HomeModel.Line(R.drawable.ic_car_climate, tr("Pre-heating"), Tone.WARN)
        lines.id = "odometer"; lines.anchor = null
        if ("odometer" !in hidden) st.odometerKm?.let { lines += HomeModel.Line(R.drawable.ic_car_gauge, fmtDistance(it, s), Tone.TEXT) }
        lines.id = "service"
        if ("service" !in hidden) st.kmToService?.let { lines += HomeModel.Line(R.drawable.ic_car_history, tr("Next service") + " · " + fmtDistance(it, s), Tone.TEXT) }
        // The range from the owner's own driving, the same figure as on the phone's Home tab.
        val real = no.lionflow.app.model.RealRange.estimate(CarHub.trips.value.orEmpty(), pct, st.energyType, no.lionflow.app.model.ChargePower.usableKwh(st))
            ?.let { "≈ " + fmtDistance(it.km, s) + " · " + tr("Your driving") }
        return HomeModel.Gauge(pct, range?.let { fmtDistance(it, s) } ?: "—", tagged.sortedBy { it.first }.map { it.second }, fuel = fuelOnly, real = real)
    }
}

/**
 * Whether a top right button can be there for this car: the garage door once set up, NRK TV in Norway, planning for
 * cars with a battery, recording while route recording is on.
 */
internal fun carButtonFits(ctx: CarContext, item: HomeLayout.Item): Boolean = when (item.needs) {
    "garage" -> GarageDoor.anyConfigured
    "norway" -> Where.inNorway(ctx)
    "battery" -> CarHub.status.value?.energyType != "Fuel"
    "routes" -> CarHub.app(ctx).settings.value.routeTracking
    else -> true
}
