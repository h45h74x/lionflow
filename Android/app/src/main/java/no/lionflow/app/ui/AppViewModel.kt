package no.lionflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.lionflow.app.LionFlowApp
import no.lionflow.app.bluetooth.status
import no.lionflow.app.api.AuthExpiredException
import no.lionflow.app.api.Charger
import no.lionflow.app.api.CommandResult
import no.lionflow.app.api.Tracker
import no.lionflow.app.api.NobilApi
import no.lionflow.app.api.Vehicle
import no.lionflow.app.api.Weather
import no.lionflow.app.api.WeatherApi
import no.lionflow.app.api.objects
import no.lionflow.app.api.toJson
import no.lionflow.app.model.Trip
import no.lionflow.app.model.VehicleStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class Phase { Loading, SignedOut, SetupRemote, Locked, Ready }
enum class Tab { Home, Charging, Map, Climate, Service, Trips, Settings, Reports }

data class ServiceEntry(val title: String, val note: String, val dateMillis: Long)

/** The brand and country a sign-in found no car for. */
data class NoCar(val brand: String, val country: String)

data class UiState(
    val addCar: Boolean = false, // HOOK: server has no car, open the add-car flow
    val phase: Phase = Phase.Loading,
    val tab: Tab = Tab.Home,
    val busy: Boolean = false,
    val signingIn: Boolean = false,
    val vehicle: Vehicle? = null,
    val status: VehicleStatus? = null,
    /** The carmaker has no live status for this car (common on older petrol/diesel cars); trips etc. still work. */
    val statusMissing: Boolean = false,
    /** The carmaker says "no car" for a car it knew before (a problem on its side): the last data stays on screen. */
    val carUnreachable: Boolean = false,
    /** Sign-in found no car for this brand and country: the sign-in page offers another country. */
    val noCar: NoCar? = null,
    val refreshing: Boolean = false,
    val reloadingVehicles: Boolean = false,
    val lastRefresh: Long = 0L,
    val now: Long = System.currentTimeMillis(),
    val weather: Weather? = null,
    val myLat: Double? = null,
    val myLon: Double? = null,
    val chargers: List<Charger> = emptyList(),
    val chargerError: String? = null,
    val trips: List<Trip> = emptyList(),
    val routes: List<no.lionflow.app.route.Route> = emptyList(),
    val tripsLoading: Boolean = false,
    /** VIN and that car's own trips, before edits, imports and car-logged drives: [trips] is built from them. */
    val ownTrips: Pair<String, List<Trip>>? = null,
    val serviceHistory: List<ServiceEntry> = emptyList(),
    val commandInProgress: String? = null,
    val commandProgress: String? = null,
    val message: String? = null,
    val smsSent: Boolean = false,
    val setupError: String? = null,
    val photoPath: String? = null,
    val update: no.lionflow.app.update.Release? = null,
    val updateStatus: String? = null,
    val needsInstallPermission: Boolean = false,
    val updateDismissed: Boolean = false,
    val vehicles: List<no.lionflow.app.api.Vehicle> = emptyList(),
    /** Warnings the car itself reports (tyre pressure, a lamp …). */
    val alerts: List<no.lionflow.app.model.CarAlert> = emptyList(),
)

const val EMPTY_EXPORT = "That file holds no trips: the official app exported an empty list."

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val lf = app as LionFlowApp
    private val api = lf.api
    private val remote = lf.remote
    /** Commands the car or its subscription doesn't take, as found out: their buttons are hidden. */
    val unsupportedCommands get() = remote.unsupported
    fun supports(service: String, known: Set<String>) = remote.supports(service, known)
    val settings = lf.settings

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    /** The EV trip planner on the Map tab. */
    val planner by lazy {
        no.lionflow.app.plan.Planner(viewModelScope, lf, { _ui.value.status }, { _ui.value.trips },
            { _ui.value.myLat?.let { la -> _ui.value.myLon?.let { lo -> la to lo } } })
    }
    private var ticker: Job? = null
    private var customerLoad: Job? = null
    /** Counts the loads of the customer id: its readers read this too, so the screens draw again once it is there. */
    private var customerLoads by androidx.compose.runtime.mutableIntStateOf(0)
    private val customerId: String? get() { customerLoads; return api.customerId }
    private val vehicleMetadataLock = Mutex()
    private val brandingAttempts = HashSet<Pair<String, String>>()

    val remoteReady: Boolean get() = (remote.isSetUp && no.lionflow.app.bluetooth.CarSources.selected() == null) || isDemo // HOOK
    /** Demo mode: a sample car, no account. */
    val isDemo: Boolean get() = no.lionflow.app.demo.Demo.isOn(getApplication())
    /** Store screenshots: demo without the "Demo mode" banner. */
    var hideDemoBanner by androidx.compose.runtime.mutableStateOf(false)
    /** False when Peugeot has no remote-services link for this car — then don't offer setup at all. */
    val remotePossible: Boolean get() = ((customerId != null || remote.isSetUp) && no.lionflow.app.bluetooth.CarSources.selected() == null) || isDemo // HOOK
    fun commandLog(): String = energyLog() + remote.log.joinToString("\n").ifEmpty { "No commands sent since the app was opened." }

    /**
     * Technical details for a bug report: app, phone, car model and the latest car data and errors. No position,
     * names, e-mail, VIN or account ids: those are left out or blanked.
     */
    fun techDetails(): String {
        val app = getApplication<Application>()
        val st = _ui.value.status
        val v = _ui.value.vehicle
        val s = settings.value
        val play = no.lionflow.app.plan.SavedRoutes.fromPlay(app)
        val sb = StringBuilder()
        sb.append("LionFlow ${no.lionflow.app.BuildConfig.VERSION_NAME} (${if (play) "Google Play" else "GitHub"})\n")
        sb.append("Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
        sb.append("Language ${no.lionflow.app.ui.l10n.L10n.lang} · ${java.util.TimeZone.getDefault().id}\n")
        if (v != null) sb.append("Car: ${v.brand} · ${v.motorization} · model code ${v.vin.take(8)}\n")
        if (st != null) {
            sb.append("Energy ${st.energyType} · battery ${st.batteryPct?.toInt()} % · capacity ${st.capacityKwh} kWh · residual ${st.residualKwh}\n")
            sb.append("Charging ${st.chargingStatus} · ${st.chargeType} · plugged ${st.plugged} · preheat ${st.preconditioningOn} · ignition ${st.ignition}\n")
            sb.append("Car reported ${st.updatedAtMillis?.let { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(it)) }}\n")
        }
        sb.append("Remote control set up: $remoteReady\n")
        sb.append("Charge limit ${if (s.chargeLimitOn) "${s.chargeLimitPct} %" else "off"} · smart schedule ${s.smartMode.ifEmpty { "off" }} · route tracking ${s.routeTracking}\n")
        sb.append("Trips: ${_ui.value.trips.size} shown, server none-found ${tripsNone}, logged from the car ${no.lionflow.app.model.CarTrips.list().size}\n")
        _ui.value.routes.let { r -> sb.append("Recorded routes: ${r.size}, not one drive ${r.count { !no.lionflow.app.route.Routes.plausible(it) }}, longest ${(r.maxOfOrNull { it.endMillis - it.startMillis } ?: 0L) / 60_000} min\n\n") }
        sb.append(commandLog())
        return scrub(sb.toString())
    }

    /** Blanks anything that could point to a person or place: coordinates, VINs, e-mails, ids and tokens. */
    private fun scrub(t: String): String = t
        .replace(Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+"), "[e-mail]")
        .replace(Regex("\\b[A-HJ-NPR-Z0-9]{17}\\b"), "[VIN]")
        .replace(Regex("-?\\b\\d{1,3}\\.\\d{4,}\\b"), "[pos]")
        .replace(Regex("(?i)bearer\\s+\\S+"), "Bearer [token]")
        .replace(Regex("\\b[A-Za-z0-9_-]{24,}\\b"), "[id]")

    /** What the car reports about battery and fuel, word for word: for finding out why a level shows wrong. */
    private fun energyLog(): String {
        val raw = _ui.value.status?.raw ?: return ""
        val sb = StringBuilder("LionFlow ${no.lionflow.app.BuildConfig.VERSION_NAME} · car energy data\n")
        (raw.optJSONArray("energies") ?: raw.optJSONArray("energy"))?.objects()?.forEach { e ->
            val ch = e.optJSONObject("extension")?.optJSONObject("electric")?.optJSONObject("charging")
            val load = e.optJSONObject("extension")?.optJSONObject("electric")?.optJSONObject("battery")?.optJSONObject("load")
            sb.append("${e.optString("type")}: level=${e.opt("level")} autonomy=${e.opt("autonomy")} updated=${e.optString("updatedAt")}")
            if (ch != null) sb.append(" plugged=${ch.opt("plugged")} status=${ch.optString("status")} mode=${ch.opt("chargingMode")} delayed=${ch.opt("nextDelayedTime")}")
            if (load != null) sb.append(" capacity=${load.opt("capacity")} residual=${load.opt("residual")}")
            sb.append("\n")
        } ?: sb.append("no energies in the answer (it has: ${raw.keys().asSequence().toList().sorted().joinToString(", ")})\n")
        val hist = no.lionflow.app.model.ChargePower.history()
        if (hist.isNotEmpty()) { sb.append("\nlast car reports (newest first):\n"); hist.forEach { sb.append(it).append('\n') } }
        return sb.append("\n").toString()
    }

    /** The car's own fuel figures for the newest trips, word for word: for finding out which units a car sends them in. */
    private fun fuelFigures(trips: List<JSONObject>, max: Int = 4): String =
        trips.mapNotNull { t -> t.optJSONArray("energyConsumptions")?.objects()?.firstOrNull { it.optString("type") == "Fuel" }?.let { t to it } }
            .sortedByDescending { it.first.optString("startedAt") }
            .take(max)
            .joinToString(" | ") { (t, f) -> "${t.optString("startedAt", "?").take(16)} ${t.opt("distance")} km consumption=${f.opt("consumption")} avg=${f.opt("avgConsumption")}" }

    /** Trip tags (kept on the phone). */
    val tags = no.lionflow.app.model.TripTags({ settings.tripTagsJson }, { settings.tripTagsJson = it })

    fun tagTrip(t: Trip, tagId: String?) {
        tags.set(t, tagId, tripEnds(t))
        if (tagId != null) autoTagNow()
    }

    fun editTag(id: String, name: String, color: Int, from: no.lionflow.app.model.TagPlace?, to: no.lionflow.app.model.TagPlace?) {
        tags.edit(id, name, color, from, to); autoTagNow()
    }

    fun setAutoTag(on: Boolean) {
        settings.update { it.copy(autoTagTrips = on) }
        if (on) autoTagNow() else tags.clearAuto()
    }

    fun setAutoTagRoute(on: Boolean) { settings.update { it.copy(autoTagRoute = on) }; autoTagNow() }

    /** Auto-tagging goes by place only when the user asked for it and routes are being recorded. */
    private fun autoTagNow() {
        val s = settings.value
        if (!s.autoTagTrips) return
        tags.autoTag(_ui.value.trips, if (s.autoTagRoute && s.routeTracking) ::tripEnds else null)
    }

    /** Where a trip started and ended, from the route recorded on the phone; null when it wasn't recorded. */
    private val endsCache = HashMap<String, no.lionflow.app.model.TripEnds?>()
    private fun tripEnds(t: Trip): no.lionflow.app.model.TripEnds? {
        val r = no.lionflow.app.route.Routes.forTrip(_ui.value.routes, t.startMillis, t.endMillis) ?: return null
        return endsCache.getOrPut(r.file.path) {
            val p = no.lionflow.app.route.Routes.points(r.file)
            if (p.size < 2) null else no.lionflow.app.model.TripEnds(p.first().first, p.first().second, p.last().first, p.last().second)
        }
    }

    suspend fun searchPlace(q: String): List<no.lionflow.app.plan.Place> =
        no.lionflow.app.plan.PlanApi.search(q.trim(), _ui.value.status?.lat, _ui.value.status?.lon, no.lionflow.app.ui.l10n.L10n.lang)

    /** Makes sure trips this far back are loaded (for statistics over a longer time). */
    fun ensureTrips(days: Int) { if (days > tripsDays && !_ui.value.tripsLoading) loadTrips(days) }
    private var tripsDays = 30
    private var tripsLoad = 0 // the newest load; an older one shows nothing
    @Volatile private var importCache: Pair<String, List<Trip>>? = null
    val hasPin: Boolean get() = remote.hasPin

    /** The entries of "Add a car". Every path that leaves the account drops them. */
    val addCar = no.lionflow.app.bluetooth.AddCarForm(this) { settings.activeAccount to api.customerId }

    init {
        _ui.update { it.copy(lastRefresh = settings.lastRefresh, photoPath = curPhoto(), serviceHistory = loadHistory()) }
        decideStartPhase()
        checkForUpdate(force = false)
        viewModelScope.launch { kotlinx.coroutines.yield(); checkWhatsNew() }
        viewModelScope.launch { no.lionflow.app.bluetooth.BtSession.changed.collect { if (it == _ui.value.vehicle?.vin && no.lionflow.app.bluetooth.CarSources.isBluetooth(it)) { refresh(); loadTrips() } } } // HOOK: the car link stored new data
    }

    private fun decideStartPhase() {
        if (isDemo) { showDemo(); return }
        if (!api.isSignedIn) {
            _ui.update { it.copy(phase = Phase.SignedOut) }
            return
        }
        val v = btCurrent(api.cachedVehicles())
        _ui.update { it.copy(vehicle = v, vehicles = btShown(api.cachedVehicles())) }
        // The app is locked with the MyPeugeot security code (or fingerprint) once remote control is set up.
        _ui.update { it.copy(phase = if (remote.hasPin) Phase.Locked else Phase.Ready) }
        if (_ui.value.phase == Phase.Ready) onUnlocked()
    }

    /** A setting to scroll to and flash when the Settings tab opens (set by [openSetting]). */
    var focusSetting by androidx.compose.runtime.mutableStateOf<String?>(null)

    fun openSetting(key: String) { focusSetting = key; setTab(Tab.Settings) }

    fun setTab(t: Tab) { if (Caps.tab(t, _ui.value.status)) _ui.update { it.copy(tab = t) } }

    /** Switch to another car on the account. Each car keeps its own name, charging log and range learning. */
    fun selectVehicle(v: no.lionflow.app.api.Vehicle) {
        val old = _ui.value.vehicle
        if (old?.vin == v.vin) return
        old?.let { settings.setNameFor(it.vin, settings.value.carName) }
        api.selectedVin = v.vin
        settings.update { it.copy(carName = settings.nameFor(v.vin) ?: ("My " + no.lionflow.app.model.Brands.current.display)) }
        settings.pendingPrograms = ""
        no.lionflow.app.model.ChargeLog.setVin(v.vin)
        no.lionflow.app.model.ChargePower.setVin(v.vin)
        no.lionflow.app.widget.WidgetData.clear(getApplication())
        unreachableRetry?.cancel(); unreachableRetries = 0
        _ui.update { it.copy(vehicle = v, status = null, carUnreachable = false, alerts = emptyList(), photoPath = settings.photoFor(v.vin), trips = emptyList(), ownTrips = null, tripsLoading = false, refreshing = false) }
        refresh()
    }

    private fun btShown(server: List<Vehicle>) = no.lionflow.app.bluetooth.BtVehicles.shown(server, no.lionflow.app.bluetooth.CarSources.store(), api.customerId, api.isSignedIn)

    private fun btCurrent(server: List<Vehicle>) = no.lionflow.app.bluetooth.BtVehicles.current(btShown(server), api.selectedVin, api.pick(server))
    private fun btShownFor(id: String) = no.lionflow.app.bluetooth.BtVehicles.shown(api.cachedVehiclesOf(id), no.lionflow.app.bluetooth.CarSources.store(), api.customerIdOf(id), api.isSignedInTo(id))

    private fun btNoCar() = no.lionflow.app.bluetooth.CarSources.store().visibleFor(api.customerId, api.isSignedIn).isEmpty()
    /** Cancel, Back or success: the screen and its entries go. */
    fun closeAddCar() {
        addCar.drop()
        _ui.update { it.copy(addCar = false) }
    }
    fun openAddCar() = _ui.update { it.copy(addCar = true) }
    val canAddBtCars: Boolean get() = api.isSignedIn && customerId != null
    /** The server knows no car on this account and no Bluetooth car is shown. */
    val showNoCar: Boolean get() = api.knownNoCars && btNoCar()
    val newCarConnection get() = if (api.knownNoCars) no.lionflow.app.bluetooth.Connection.Bluetooth else no.lionflow.app.bluetooth.Connection.Online // HOOK
    fun canAddBtCar(s: no.lionflow.app.bluetooth.AddCarState) = no.lionflow.app.bluetooth.AddCarModel.canSave(s, api.isSignedIn, customerId) { addCar.online(s.vin, ::onlineVins) }
    /** For the screen; [isOnlineCar] reads the lists again, for the last guard. */
    fun showsOnlineCar(vin: String) = no.lionflow.app.bluetooth.AddCarModel.onlineCar(vin) { addCar.online(vin, ::onlineVins) }
    fun isOnlineCar(vin: String) = no.lionflow.app.bluetooth.AddCarModel.onlineCar(vin, ::onlineVins)

    /**
     * The online cars of the open account and of the customer's other accounts, without the customer's own Bluetooth
     * cars and the records that can't be read: adding such a car again repairs it. A list that can't be read names none.
     */
    private fun onlineVins(): List<String> {
        val customer = api.customerId
        val same = settings.accounts().map { it.id }.filter { customer != null && api.customerIdOf(it) == customer }
        val store = no.lionflow.app.bluetooth.CarSources.store()
        val held = store.vins().filter { v -> store.get(v).let { it == null || it.customerId == customer } }
        return (same + api.profile).distinct().flatMap { id -> runCatching { api.cachedVehiclesOf(id) }.getOrDefault(emptyList()) }
            .map { it.vin }.filterNot { v -> held.any { it.equals(v, true) } }
    }
    fun addBluetoothCar(s: no.lionflow.app.bluetooth.AddCarState): Boolean {
        val acc = settings.accounts().firstOrNull { it.id == settings.activeAccount }
        return addBluetoothCar(no.lionflow.app.bluetooth.AddCarModel.toCar(s, api.customerId, api.profile, acc?.brand ?: settings.value.brand, acc?.country ?: settings.value.country))
    }

    /** A write to the Bluetooth cars' store; false, and said so, when it failed. */
    fun savedBt(write: () -> Unit): Boolean = try { write(); true } catch (e: Exception) {
        no.lionflow.app.bluetooth.CeaLog.add("not saved: ${no.lionflow.app.bluetooth.CeaLog.error(e)}")
        toast(no.lionflow.app.ui.l10n.L10n.tr("Couldn't save on this phone"))
        false
    }

    /** Add a Bluetooth car, show it in the list and open it. False: it could not be saved. */
    fun addBluetoothCar(car: no.lionflow.app.bluetooth.BtCar): Boolean {
        if (isOnlineCar(car.vin)) {
            addCar.forgetOnline()
            toast(no.lionflow.app.ui.l10n.L10n.tr(no.lionflow.app.bluetooth.AddCarModel.ONLINE_CAR))
            return false
        }
        if (!savedBt { no.lionflow.app.bluetooth.CarSources.store().add(car) }) return false
        _ui.update { it.copy(vehicles = btShown(api.cachedVehicles())) }
        _ui.value.vehicles.firstOrNull { it.vin == car.vin }?.let { selectVehicle(it) }
        return true
    }

    /** Remove a Bluetooth car and its data; the current car falls back to another one, or to the empty state. */
    fun removeBluetoothCar(vin: String) { // HOOK
        val erasure = try {
            no.lionflow.app.bluetooth.carErasure(lf, tags, vin).also { e ->
                no.lionflow.app.bluetooth.CarSources.store().remove(vin) { e.delete() }
            }
        } catch (e: Exception) {
            no.lionflow.app.bluetooth.CeaLog.add("car not removed: ${no.lionflow.app.bluetooth.CeaLog.error(e)}")
            return toast(no.lionflow.app.ui.l10n.L10n.tr("Couldn't remove all of this car's data. Try again."))
        }
        no.lionflow.app.bluetooth.CeaService.stopFor(getApplication<Application>()) { it.vin == vin }
        no.lionflow.app.bluetooth.BtSession.forget(vin)
        val server = api.cachedVehicles()
        val shown = btShown(server)
        val open = _ui.value.vehicle?.vin == vin
        // No open car while moving on: leaving it would write its name again.
        _ui.update { it.copy(vehicles = shown, vehicle = if (open) null else it.vehicle) }
        if (open) leaveOpenCar(btCurrent(server) ?: shown.firstOrNull())
        if (erasure.mayRemain) toast(no.lionflow.app.ui.l10n.L10n.tr("The car was removed. Some of its data may remain."))
    }

    /** The open car is gone: on to [next], or to the empty state. */
    private fun leaveOpenCar(next: no.lionflow.app.api.Vehicle?) {
        if (next != null) selectVehicle(next)
        else {
            no.lionflow.app.model.ChargeLog.setVin(""); no.lionflow.app.model.ChargePower.setVin("")
            no.lionflow.app.widget.WidgetData.clear(getApplication())
            settings.update { it.copy(carName = "My " + no.lionflow.app.model.Brands.current.display) }
            _ui.update { it.copy(vehicle = null, status = null, trips = emptyList(), ownTrips = null, tripsLoading = false, alerts = emptyList(), photoPath = null, addCar = !showNoCar) }
        }
    }

    // ---------------- several accounts / brands ----------------

    data class GarageAccount(val id: String, val brand: no.lionflow.app.model.Brand, val signedIn: Boolean, val cars: List<no.lionflow.app.api.Vehicle>, val selectedVin: String?, val active: Boolean)

    /** Every signed-in account with its cars, for the car list. */
    fun garage(): List<GarageAccount> {
        val active = settings.activeAccount
        val list = settings.accounts().map { a ->
            GarageAccount(a.id, no.lionflow.app.model.Brand.of(a.brand), api.isSignedInTo(a.id), if (a.id == active) _ui.value.vehicles else btShownFor(a.id), api.selectedVinOf(a.id), a.id == active)
        }.filter { it.signedIn || it.active }
        // The same car can be on two accounts (shared with family) or listed twice: show each car once, from the open account first.
        val seen = HashSet<String>()
        return list.sortedByDescending { it.active }.map { acc -> acc.copy(cars = acc.cars.filter { seen.add(it.vin) }) }
            .filter { it.cars.isNotEmpty() || it.active }
    }

    /** Name of a car on any account. */
    fun garageName(acc: GarageAccount, v: no.lionflow.app.api.Vehicle): String =
        if (acc.active && v.vin == _ui.value.vehicle?.vin) settings.value.carName else settings.nameFor(v.vin) ?: (acc.brand.display + " …" + v.vin.takeLast(4))

    fun hasSeveralCars(): Boolean = garage().sumOf { it.cars.size } > 1

    /** Open the car [vin] on account [id] (switching account if needed). */
    fun switchTo(id: String, vin: String?) {
        if (isDemo) return
        if (id == settings.activeAccount && (vin == null || vin == _ui.value.vehicle?.vin)) return
        val app = getApplication<Application>() as no.lionflow.app.LionFlowApp
        val target = settings.accounts().firstOrNull { it.id == id } ?: return
        if (id == settings.activeAccount) { _ui.value.vehicles.firstOrNull { it.vin == vin }?.let { selectVehicle(it) }; return }
        ticker?.cancel()
        // An account that was started but never signed in is dropped when leaving it.
        if (!api.hasStoredSignIn) settings.saveAccounts(settings.accounts().filter { it.id != settings.activeAccount })
        _ui.value.vehicle?.let { settings.setNameFor(it.vin, settings.value.carName) } // Garage only knows server cars
        val entry = no.lionflow.app.model.Garage.allEntries(app).firstOrNull { it.accountId == id && (vin == null || it.vehicle.vin == vin) }
            ?: vin?.let { no.lionflow.app.bluetooth.CarSources.store().get(it) } // HOOK: Bluetooth cars are not in the Garage
                ?.let { no.lionflow.app.model.Garage.Entry(id, no.lionflow.app.model.Brand.of(target.brand), no.lionflow.app.bluetooth.BtVehicles.toVehicle(it)) }
        if (entry != null) no.lionflow.app.model.Garage.activate(app, entry)
        else { api.switchProfile(id); settings.activeAccount = id; settings.update { it.copy(brand = target.brand, country = target.country) } }
        resyncFromStore()
    }

    /** Re-read the active car from storage (after the widget, watch or car screen switched it). */
    private fun resyncFromStore() {
        ticker?.cancel()
        addCar.drop()
        _ui.value = UiState(photoPath = curPhoto(), serviceHistory = loadHistory())
        decideStartPhase()
    }

    /** Called when the app comes forward: another surface may have changed the car. */
    private fun syncIfSwitchedElsewhere() {
        if (isDemo || _ui.value.phase == Phase.SignedOut) return
        val v = btCurrent(api.cachedVehicles()) ?: return
        if (v.vin != _ui.value.vehicle?.vin) resyncFromStore()
    }

    private fun curPhoto(): String? = btCurrent(api.cachedVehicles())?.vin?.let { settings.photoFor(it) }

    /** Start signing in to another account (maybe another brand). The current one stays signed in. */
    fun addAccount() {
        if (isDemo) return
        addCar.drop()
        val list = settings.accounts()
        val id = "a" + (list.mapNotNull { it.id.removePrefix("a").toIntOrNull() }.maxOrNull() ?: 1).plus(1)
        _ui.value.vehicle?.let { settings.setNameFor(it.vin, settings.value.carName) }
        remote.disconnect(); ticker?.cancel()
        settings.saveAccounts(list.map { if (it.id == settings.activeAccount) it.copy(brand = settings.value.brand, country = settings.value.country) else it } + no.lionflow.app.data.SettingsStore.Account(id, settings.value.brand, settings.value.country))
        api.switchProfile(id)
        settings.activeAccount = id
        no.lionflow.app.widget.WidgetData.clear(getApplication<Application>())
        _ui.value = UiState(phase = Phase.SignedOut, photoPath = curPhoto(), serviceHistory = loadHistory())
    }

    /** True while adding another account: lets the sign-in screen offer "back to my cars". */
    fun canCancelSignIn(): Boolean = settings.accounts().any { it.id != settings.activeAccount && api.isSignedInTo(it.id) }

    fun cancelSignIn() {
        val other = settings.accounts().firstOrNull { it.id != settings.activeAccount && api.isSignedInTo(it.id) } ?: return
        switchTo(other.id, null)
    }

    fun vehicleName(v: no.lionflow.app.api.Vehicle): String =
        if (v.vin == _ui.value.vehicle?.vin) settings.value.carName else settings.nameFor(v.vin) ?: (no.lionflow.app.model.Brands.current.display + " …" + v.vin.takeLast(4))

    fun setMildHybridOverride(enabled: Boolean?) {
        val vehicle = _ui.value.vehicle ?: return
        if (settings.mildHybridOverride(vehicle.vin) == enabled) return
        val previouslyMildHybrid = api.isMildHybrid(vehicle)
        settings.setMildHybridOverride(vehicle.vin, enabled)
        updateMildHybridStatus(reloadTrips = previouslyMildHybrid != api.isMildHybrid(vehicle))
        if (enabled == null && vehicle.needsBranding && (api.profile to vehicle.vin) !in brandingAttempts) refresh()
    }

    private fun updateMildHybridStatus(reloadTrips: Boolean = true) {
        val current = _ui.value
        val vehicle = current.vehicle ?: return
        current.status?.let { previous ->
            val status = api.parseStatus(vehicle, previous.raw).copy(
                kmToService = previous.kmToService,
                daysToService = previous.daysToService,
            )
            _ui.update { it.copy(status = status, tab = if (Caps.tab(it.tab, status)) it.tab else Tab.Home) }
            no.lionflow.app.widget.WidgetData.save(getApplication(), status)
        }
        if (reloadTrips && current.trips.isNotEmpty() && !current.tripsLoading) loadTrips()
    }

    fun vehicleKind(v: Vehicle): String = v.kind(settings.mildHybridOverride(v.vin))

    /** Reload the car list (e.g. after adding a car in MyPeugeot). */
    fun reloadVehicles() = viewModelScope.launch {
        if (_ui.value.reloadingVehicles) return@launch
        _ui.update { it.copy(reloadingVehicles = true) }
        val profile = api.profile
        try {
            vehicleMetadataLock.withLock {
                if (profile != api.profile) return@withLock
                val all = try { api.vehicles(checkSelectedBranding = true) } catch (e: no.lionflow.app.api.ApiException) {
                    if (!e.noData) throw e
                    // A car that was found before: Peugeot has lost track of it for a while, the country is not the problem.
                    if (api.cachedVehicles().isNotEmpty())
                        toast("Peugeot can't find your car right now. That is on Peugeot's side and usually passes by itself. Your cars stay as they were.")
                    else if (btNoCar()) _ui.update { it.copy(addCar = true) } // HOOK: with Bluetooth cars shown, neither toast nor flow
                    return@withLock
                }
                if (profile != api.profile) return@withLock
                val vehicle = btCurrent(all)
                vehicle?.let { brandingAttempts.add(profile to it.vin) }
                applyVehicleMetadata(all, vehicle)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (profile == api.profile) toast("Couldn't load your cars — ${no.lionflow.app.api.Http.describe(e)}")
        } finally {
            if (profile == api.profile) _ui.update { it.copy(reloadingVehicles = false) }
        }
    }

    private fun applyVehicleMetadata(all: List<Vehicle>, vehicle: Vehicle?) {
        val previous = _ui.value.vehicle
        _ui.update { it.copy(vehicles = btShown(all), vehicle = vehicle) }
        if (vehicle != null && previous?.vin == vehicle.vin && vehicleKind(vehicle) != vehicleKind(previous)) {
            updateMildHybridStatus()
        }
    }
    fun clearMessage() = _ui.update { it.copy(message = null) }
    private fun toast(m: String) = _ui.update { it.copy(message = m) }
    fun toastText(m: String) = toast(m)

    /** Restores the backup at [uri] and starts the app again; says so when it can't. [restart] is for tests. */
    fun restoreBackup(ctx: Context, uri: Uri, restart: ((Context) -> Unit)? = null) {
        addCar.drop()
        val ok = try {
            if (restart == null) no.lionflow.app.model.Backup.restore(ctx, uri) else no.lionflow.app.model.Backup.restore(ctx, uri, restart)
        } catch (_: Exception) { false }
        if (!ok) toast("That isn't a LionFlow backup")
    }

    // ---------------- sign in ----------------

    fun authorizeUrl(): String = api.authorizeUrl()

    fun handleRedirect(uri: Uri) {
        val code = uri.getQueryParameter("code") ?: run {
            toast(uri.getQueryParameter("error_description") ?: "Sign-in was cancelled")
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(signingIn = true, noCar = null) }
            try {
                val before = api.customerId
                api.exchangeCode(code)
                try { api.loadUserInfo() } catch (e: AuthExpiredException) { throw e } catch (_: Exception) {}
                // Remote control kept from before the sign-in ended belongs to that account only.
                if (before != null && api.customerId != null && api.customerId != before) remote.forget()
                // Some accounts answer "No vehicle found" (404 / 40400) when the car isn't available to third-party apps: not a failed sign-in.
                var none = false
                var all = try { api.vehicles() } catch (e: no.lionflow.app.api.ApiException) {
                    if (!e.noData) throw e
                    none = true; emptyList()
                }
                // Signing in again to an account that had cars: Peugeot sometimes loses track of them for a while. Keep them.
                if (none) api.cachedVehicles().takeIf { it.isNotEmpty() }?.let {
                    all = it; none = false
                    remote.addLog("sign-in: Peugeot found no car right now, keeping the cars from before")
                }
                if (none && btNoCar()) { // HOOK: with Bluetooth cars shown, open the app
                    // No car for this brand and country: stay on the sign-in page, where another country can be tried.
                    remote.addLog("sign-in: no car for ${settings.value.brand} in ${settings.value.country}")
                    _ui.update { it.copy(signingIn = false, noCar = NoCar(settings.value.brand, settings.value.country)) }
                    return@launch
                }
                finishSignIn(all)
            } catch (e: Exception) {
                _ui.update { it.copy(signingIn = false) }
                toast("Sign-in failed — ${no.lionflow.app.api.Http.describe(e)}")
            }
        }
    }

    /** Signed in, with the account's cars (none when it has none): save the account and open the app. */
    private fun finishSignIn(all: List<Vehicle>, withoutCar: Boolean = false) {
        addCar.drop()
        val keepRemote = remote.isSetUp
        val v = btCurrent(all) ?: btShown(all).firstOrNull()?.also { api.selectedVin = it.vin } // HOOK: sign-out forgets the selection
        val cur = settings.activeAccount
        val accs = settings.accounts()
        settings.saveAccounts(if (accs.any { it.id == cur }) accs.map { if (it.id == cur) it.copy(brand = settings.value.brand, country = settings.value.country) else it }
            else accs + no.lionflow.app.data.SettingsStore.Account(cur, settings.value.brand, settings.value.country))
        v?.let { no.lionflow.app.model.ChargeLog.setVin(it.vin); no.lionflow.app.model.ChargePower.setVin(it.vin) }
        _ui.update { it.copy(vehicle = v, vehicles = btShown(all), signingIn = false, noCar = null, phase = if (keepRemote || all.isEmpty()) Phase.Ready else Phase.SetupRemote, photoPath = v?.vin?.let { vin -> settings.photoFor(vin) }) }
        if (keepRemote) remote.addLog("signed in again · remote control kept")
        if (keepRemote || all.isEmpty()) onUnlocked() // HOOK: no server car, nothing to set up remote control for
        if (v == null && !withoutCar) toast("No car found on this account — add it in the MyPeugeot app first")
    }

    /** After "no car for this country": go on into the app anyway (the map and the trip planner work without a car). */
    fun continueWithoutCar(addCar: Boolean = false) { // HOOK
        if (_ui.value.noCar == null || !api.isSignedIn) { _ui.update { it.copy(noCar = null) }; return }
        finishSignIn(emptyList(), withoutCar = true)
        if (addCar) openAddCar() // HOOK: asked for a Bluetooth car
    }

    fun requestSms() {
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, setupError = null) }
            try {
                if (api.customerId == null) {
                    try { api.loadUserInfo() } catch (_: Exception) {}
                    if (api.customerId == null) {
                        remote.addLog("SMS code: no customer id from Peugeot, not sent")
                        _ui.update { it.copy(busy = false, setupError = NO_REMOTE) }
                        return@launch
                    }
                }
                api.requestSmsCode()
                remote.addLog("SMS code: Peugeot accepted the request (it sends the SMS)")
                _ui.update { it.copy(busy = false, smsSent = true) }
            } catch (e: Exception) {
                val code = (e as? no.lionflow.app.api.ApiException)?.code
                remote.addLog("SMS code: not sent · ${code ?: "-"} · ${no.lionflow.app.api.Http.describe(e)}")
                _ui.update { it.copy(busy = false, setupError = if (code == 400 || code == 403) NO_REMOTE else "Couldn't send the SMS — ${no.lionflow.app.api.Http.describe(e)}") }
            }
        }
    }

    fun activateRemote(sms: String, pin: String) {
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, setupError = null) }
            try {
                remote.activate(sms, pin)
                _ui.update { it.copy(busy = false, phase = Phase.Ready) }
                toast("Remote control is ready")
                onUnlocked()
            } catch (e: Exception) {
                _ui.update { it.copy(busy = false, setupError = "Activation failed — ${no.lionflow.app.api.Http.describe(e)}") }
            }
        }
    }

    fun skipRemoteSetup() {
        _ui.update { it.copy(phase = Phase.Ready) }
        onUnlocked()
    }

    // ---------------- demo ----------------

    /** Try the app without an account: a sample car with made-up data. */
    /**
     * [kind] is the sample car to show: "electric", "hybrid" (plug-in) or "fuel" (petrol or diesel). [brand] is the
     * brand id whose names the app uses while the demo runs (null keeps the one already picked).
     */
    fun startDemo(kind: String = "electric", brand: String? = null) {
        val app = getApplication<Application>()
        addCar.drop()
        no.lionflow.app.demo.Demo.setOn(app, true)
        no.lionflow.app.demo.Demo.choose(app, kind)
        no.lionflow.app.demo.Demo.reset()
        settings.demoPrevName = settings.value.carName
        settings.demoPrevBrand = settings.value.brand
        settings.update { it.copy(carName = "Demo car", brand = brand ?: it.brand) }
        showDemo()
    }

    private fun showDemo() {
        val d = no.lionflow.app.demo.Demo
        d.load(getApplication())
        no.lionflow.app.model.ChargeLog.enterDemo(getApplication(), d.VIN, d.sessions(), d.places())
        val now = System.currentTimeMillis()
        java.io.File(getApplication<Application>().cacheDir, "demo_photo.jpg").delete()
        val car = d.vehicle
        _ui.update { it.copy(phase = Phase.Ready, photoPath = null, vehicle = car, vehicles = listOf(car), status = d.status(), trips = d.trips(), ownTrips = car.vin to d.trips(), lastRefresh = now, now = now) }
        startTicker()
        loadLocationAndWeather()
    }

    fun exitDemo() {
        val app = getApplication<Application>()
        addCar.drop()
        no.lionflow.app.demo.Demo.setOn(app, false)
        no.lionflow.app.model.ChargeLog.exitDemo()
        // The demo may have shown another brand: go back to the account's own, or its server is asked as the wrong brand.
        val brand = settings.demoPrevBrand.ifBlank { settings.value.brand }
        settings.demoPrevBrand = ""
        settings.update { it.copy(brand = brand, carName = settings.demoPrevName.ifBlank { "My " + no.lionflow.app.model.Brand.of(brand).display }) }
        ticker?.cancel()
        _ui.value = UiState(photoPath = curPhoto(), serviceHistory = loadHistory())
        decideStartPhase()
    }

    fun openRemoteSetup() = _ui.update { it.copy(phase = Phase.SetupRemote, smsSent = false, setupError = null) }

    /**
     * Peugeot ended the sign-in. Write why in the command log, and keep remote control set up: after signing in again
     * to the same account there is no new SMS code or security code to enter.
     */
    private fun sessionExpired(e: AuthExpiredException) {
        remote.addLog("signed out by Peugeot: ${e.detail}")
        toast("Your Peugeot session expired — please sign in again")
        remote.disconnect()
        addCar.drop()
        ticker?.cancel()
        api.forgetSignIn()
        _ui.value = UiState(phase = Phase.SignedOut, photoPath = curPhoto(), serviceHistory = loadHistory())
    }

    fun signOut() {
        if (isDemo) { exitDemo(); return }
        addCar.drop()
        remote.forget()
        api.cachedVehicles().forEach { lastStatusFile(it.vin).delete() }
        api.signOut()
        settings.clearPersonal()
        no.lionflow.app.widget.WidgetData.clear(getApplication<Application>())
        ticker?.cancel()
        // Other accounts stay signed in: go to one of them, if there is one.
        val gone = settings.activeAccount
        val rest = settings.accounts().filter { it.id != gone }
        if (rest.isNotEmpty()) {
            settings.saveAccounts(rest)
            val next = rest.firstOrNull { api.isSignedInTo(it.id) } ?: rest.first()
            api.switchProfile(next.id); settings.activeAccount = next.id
            settings.update { it.copy(brand = next.brand, country = next.country) }
            _ui.value = UiState(photoPath = curPhoto(), serviceHistory = loadHistory())
            val v = btCurrent(api.cachedVehicles()) // HOOK
            if (v != null) { settings.update { it.copy(carName = settings.nameFor(v.vin) ?: ("My " + no.lionflow.app.model.Brand.of(next.brand).display)) }
                no.lionflow.app.model.ChargeLog.setVin(v.vin); no.lionflow.app.model.ChargePower.setVin(v.vin) }
            decideStartPhase()
            return
        }
        _ui.value = UiState(phase = Phase.SignedOut, photoPath = curPhoto(), serviceHistory = loadHistory())
    }

    // ---------------- lock ----------------

    fun checkPin(pin: String): Boolean = remote.checkPin(pin)

    fun unlock() {
        _ui.update { it.copy(phase = Phase.Ready) }
        onUnlocked()
    }

    private fun onUnlocked() {
        checkForUpdate(force = false)
        maybeAutoRefresh(force = _ui.value.status == null)
        warmUpRemote()
        startTicker()
        loadLocationAndWeather()
    }

    // ---------------- refresh ----------------

    /** Called when the app comes to the foreground. */
    fun onForeground() {
        syncIfSwitchedElsewhere()
        checkForUpdate(force = false)
        if (_ui.value.needsInstallPermission && no.lionflow.app.update.Updater.canInstall(getApplication<Application>())) installUpdate()
        if (_ui.value.phase == Phase.Ready) {
            maybeAutoRefresh(force = false)
            startTicker()
            warmUpRemote()
            checkForUpdate(force = false)
            // Back from "Install unknown apps": continue the update automatically.
            if (_ui.value.needsInstallPermission && no.lionflow.app.update.Updater.canInstall(getApplication<Application>())) installUpdate()
        }
    }

    private fun warmUpRemote() {
        if (!remote.isSetUp || no.lionflow.app.bluetooth.CarSources.isBluetooth(_ui.value.vehicle?.vin)) return
        viewModelScope.launch {
            remote.warmUp()
            // If the car looks asleep, start waking it now so the first command is quick.
            val st = _ui.value.status
            val stale = st?.updatedAtMillis?.let { System.currentTimeMillis() - it > 5 * 60_000 } ?: true
            if (settings.value.wakeOnOpen && stale && st?.moving != true) {
                remote.preWake(minIntervalMs = 10 * 60_000) { refreshAfterWake() }
            }
        }
    }

    /** Called the moment a remote-action button is tapped, before fingerprint/code confirmation. */
    fun prewakeForAction() {
        if (remote.isSetUp && !no.lionflow.app.bluetooth.CarSources.isBluetooth(_ui.value.vehicle?.vin)) viewModelScope.launch { remote.preWake(minIntervalMs = 2 * 60_000) }
    }

    fun onBackground() {
        ticker?.cancel()
        ticker = null
        if (_ui.value.commandInProgress == null) viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { remote.disconnect() }
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = viewModelScope.launch {
            while (isActive) {
                delay(15_000)
                _ui.update { it.copy(now = System.currentTimeMillis()) }
                maybeAutoRefresh(force = false)
                followCharging()
            }
        }
    }

    /**
     * While the car charges and the app is open, the battery level keeps up: many cars send no new report while they
     * charge until they are asked. With "Wake car when app opens" on, the car is woken for a fresh report when the
     * last one is over 5 minutes old, at most every 10 minutes (the car is plugged in, so this costs its 12 V battery
     * nothing worth counting).
     */
    private fun followCharging() {
        val st = _ui.value.status ?: return
        if (isDemo || !remote.isSetUp || !settings.value.wakeOnOpen || !st.isCharging || st.moving) return
        val at = st.updatedAtMillis ?: return
        if (System.currentTimeMillis() - at < 5 * 60_000) return
        viewModelScope.launch { remote.preWake(minIntervalMs = 10 * 60_000) { refreshAfterWake() } }
    }

    /** At most once per 5 minutes, and only while the app is open. */
    private fun maybeAutoRefresh(force: Boolean) {
        val since = System.currentTimeMillis() - settings.lastRefresh
        if (force || (settings.value.autoRefresh && since >= 5 * 60_000)) refresh()
    }

    private var serverRetries = 0

    private suspend fun refreshVehicleBranding(vehicle: Vehicle, profile: String): Vehicle =
        vehicleMetadataLock.withLock {
            val selected = _ui.value.vehicle
            if (profile != api.profile || (selected != null && selected.vin != vehicle.vin)) return@withLock vehicle
            val current = selected ?: vehicle
            if (!current.needsBranding || settings.mildHybridOverride(current.vin) != null ||
                !brandingAttempts.add(profile to current.vin)) return@withLock current
            val all = try {
                api.vehicles(checkSelectedBranding = true)
            } catch (e: AuthExpiredException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock current
            }
            val active = _ui.value.vehicle
            if (profile != api.profile || (active != null && active.vin != current.vin)) return@withLock current
            val updated = all.firstOrNull { it.vin == current.vin } ?: current
            applyVehicleMetadata(all, updated)
            updated
        }

    /**
     * The refresh button: reads the carmaker's server now, and (with remote control set up) asks the car itself for
     * a fresh report, then reads again when it has answered. This is the manual way to wake the car; "Wake car when
     * app opens" in Settings does the same by itself. Pulling down to refresh and the widget only read the server.
     * Not while the 12 V battery is low.
     */
    fun refreshNow() {
        refresh()
        if (no.lionflow.app.bluetooth.CarSources.isBluetooth(_ui.value.vehicle?.vin)) return // BT car: no wake
        if (isDemo || !remote.isSetUp || _ui.value.status?.moving == true) return
        if (remote.low12V() != null) {
            toast("The 12 V battery is low, so LionFlow didn't wake the car. Showing the latest available car data.")
            return
        }
        val profile = api.profile
        val vin = _ui.value.vehicle?.vin
        viewModelScope.launch {
            remote.preWake(
                minIntervalMs = 60_000,
                force = true,
                spare12V = true,
                onUnsupported = {
                    if (profile == api.profile && vin == _ui.value.vehicle?.vin) {
                        toast("This car does not support the wake-up command. Showing the latest available car data.")
                    }
                },
            ) {
                if (profile == api.profile && vin == _ui.value.vehicle?.vin) refreshAfterWake(manual = true)
            }
        }
    }

    /**
     * The car got the wake-up. It then sends fresh data to Peugeot's server, which can take from a few seconds to about
     * a minute: read again after 4, 14, 34 and 74 seconds, until the data is new.
     */
    private fun refreshAfterWake(manual: Boolean = false) {
        val sent = System.currentTimeMillis()
        val profile = api.profile
        val vin = _ui.value.vehicle?.vin
        viewModelScope.launch {
            for ((i, d) in listOf(4_000L, 10_000L, 20_000L, 40_000L).withIndex()) {
                delay(d)
                if (profile != api.profile || vin != _ui.value.vehicle?.vin) return@launch
                if (i > 0 && (_ui.value.status?.updatedAtMillis ?: 0L) >= sent - 15_000) return@launch
                refresh()
            }
            if (manual) {
                // refresh() starts an asynchronous request; allow the final read to complete.
                delay(10_000L)
                if (profile == api.profile && vin == _ui.value.vehicle?.vin &&
                    !_ui.value.refreshing && (_ui.value.status?.updatedAtMillis ?: 0L) < sent - 15_000) {
                    toast("No newer report from the car yet. Showing the latest available data.")
                }
            }
        }
    }

    private var alertsAt = 0L

    /** Warnings from the car: optional, so a failure here never disturbs the refresh. At most every 10 minutes. */
    private fun loadAlerts(v: Vehicle) {
        val now = System.currentTimeMillis()
        if (v.vin in alertsOff || (now - alertsAt < 10 * 60_000 && v.vin == alertsVin)) return
        alertsAt = now; alertsVin = v.vin
        val profile = api.profile
        viewModelScope.launch {
            try {
                val list = no.lionflow.app.model.CarAlert.parse(api.alerts(v))
                if (profile == api.profile && _ui.value.vehicle?.vin == v.vin) _ui.update { it.copy(alerts = list) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                remote.addLog("warnings: " + no.lionflow.app.api.Http.describe(e))
                // A car or account the server refuses this for isn't asked again until the app restarts.
                if (e is no.lionflow.app.api.ApiException && e.code in 400..499) alertsOff.add(v.vin)
            }
        }
    }
    private var alertsVin = ""
    private val alertsOff = HashSet<String>()

    /** Just the car's position and heading, for the map while the car drives (the rest comes with [refresh]). */
    suspend fun refreshPosition() {
        if (isDemo || no.lionflow.app.bluetooth.CarSources.isBluetooth(_ui.value.vehicle?.vin)) return
        val v = _ui.value.vehicle ?: return
        val pos = try { api.lastPosition(v) } catch (_: Exception) { null } ?: return
        val c = pos.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return
        val lon = c.optDouble(0); val lat = c.optDouble(1)
        if (lat.isNaN() || lon.isNaN()) return
        val heading = pos.optJSONObject("properties")?.optDouble("heading")?.takeIf { it in 0.0..360.0 }
        val signal = no.lionflow.app.model.VehicleStatus.signalQuality(pos.optJSONObject("properties"))
        _ui.update { s -> s.copy(status = s.status?.let { it.copy(lat = lat, lon = lon, heading = heading ?: it.heading, signalQuality = signal ?: it.signalQuality) }) }
    }

    fun refresh() {
        if (_ui.value.refreshing) return
        if (isDemo) {
            val now = System.currentTimeMillis()
            _ui.update { it.copy(status = no.lionflow.app.demo.Demo.status(), lastRefresh = now, now = now) }
            return
        }
        loadCustomerId()
        if (dropLostBtCars()) return
        no.lionflow.app.bluetooth.CarSources.forVin(_ui.value.vehicle?.vin)?.let { src -> applyBluetoothStatus(src); return }
        viewModelScope.launch {
            _ui.update { it.copy(refreshing = true) }
            val profile = api.profile
            try {
                val cached = _ui.value.vehicle ?: api.currentVehicle() ?: run { _ui.update { it.copy(refreshing = false) }; return@launch }
                val v = refreshVehicleBranding(cached, profile)
                if (profile != api.profile || _ui.value.vehicle?.let { it.vin != v.vin } == true) return@launch
                var missing = false
                val raw = try { api.status(v) } catch (e: no.lionflow.app.api.ApiException) {
                    if (!e.noData) throw e
                    // Peugeot sometimes loses track of a car for a while and answers "no car". For a car that has had
                    // live status, keep showing the last data and try again by itself.
                    if (keepLastStatus(v, profile)) return@launch
                    missing = true
                    remote.addLog("status: the server has no live status for this car (${e.code})")
                    // No live status for this car: carry on with just what we know (trips, service) so the app is still usable.
                    api.blankStatus(v)
                }
                val maint = try { api.maintenance(v) } catch (e: no.lionflow.app.api.ApiException) { if (missing) null else throw e }
                // Reload cars can complete while the status request is in flight.
                val selected = _ui.value.vehicle ?: v
                if (profile != api.profile || selected.vin != v.vin) return@launch
                val st = withTripFuel(applyHolds(no.lionflow.app.model.ChargePower.record(api.parseStatus(selected, raw, maint))), _ui.value.trips)
                if (settings.value.smartMode.isNotEmpty() && !programsPending()) try { no.lionflow.app.work.SmartSchedule.syncFromCar(app(), st.programs) } catch (_: Exception) {}
                val now = System.currentTimeMillis()
                settings.lastRefresh = now
                serverRetries = 0
                unreachableRetries = 0
                unreachableRetry?.cancel()
                if (!missing) saveLastStatus(selected.vin, raw, maint)
                no.lionflow.app.widget.WidgetData.save(getApplication<Application>(), st)
                _ui.update {
                    it.copy(vehicle = selected, status = st, statusMissing = missing, carUnreachable = false, refreshing = false,
                        lastRefresh = now, now = now, tab = if (Caps.tab(it.tab, st)) it.tab else Tab.Home)
                }
                if (_ui.value.trips.isEmpty() && !_ui.value.tripsLoading) loadTrips()
                if (!missing) loadAlerts(selected)
                if (Caps.battery(st) && !st.preconditioningOn && no.lionflow.app.work.ChargeLimit.due(getApplication(), st)) viewModelScope.launch {
                    no.lionflow.app.work.ChargeLimit.check(getApplication(), st)?.let { toast(it); kotlinx.coroutines.delay(4000); refresh() }
                } else if (Caps.battery(st) && !st.preconditioningOn && settings.value.chargeRightAway && _ui.value.commandInProgress == null) viewModelScope.launch {
                    no.lionflow.app.work.ChargeRightAway.check(getApplication(), st)?.let { toast(it); kotlinx.coroutines.delay(6000); refresh() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthExpiredException) {
                if (profile != api.profile) return@launch
                _ui.update { it.copy(refreshing = false) }
                sessionExpired(e)
            } catch (e: Exception) {
                if (profile != api.profile) return@launch
                _ui.update { it.copy(refreshing = false) }
                val msg = no.lionflow.app.api.Http.describe(e)
                remote.addLog("refresh failed: $msg")
                val down = e is no.lionflow.app.api.ApiException && e.code in 502..504
                if (down) {
                    // The brand's servers are down or busy: say so once in plain words and try again by itself.
                    if (serverRetries == 0) toast(no.lionflow.app.ui.l10n.L10n.tr("Peugeot's servers are down or busy right now (error ${e.code}). Your car is fine. LionFlow will try again in a minute."))
                    if (serverRetries < 3) {
                        serverRetries++
                        viewModelScope.launch { kotlinx.coroutines.delay(60_000L * serverRetries); refresh() }
                    }
                } else toast("Couldn't update — $msg")
            } finally {
                if (_ui.value.refreshing && api.profile == profile) _ui.update { it.copy(refreshing = false) }
            }
        }
    }

    /** Takes Bluetooth cars the store no longer has (a new key empties it) off the screen. True: the open car was one. */
    private fun dropLostBtCars(): Boolean {
        // vins() throws when the store can't be read just now: then every car stays.
        val kept = runCatching { no.lionflow.app.bluetooth.CarSources.store().vins() }.getOrNull() ?: return false
        val lost = _ui.value.vehicles.filter { it.id.startsWith("bt:") && it.vin !in kept }
        if (lost.isEmpty()) return false
        val shown = _ui.value.vehicles - lost.toSet()
        val open = lost.any { it.vin == _ui.value.vehicle?.vin }
        _ui.update { it.copy(vehicles = shown) }
        if (!open) return false
        leaveOpenCar(shown.firstOrNull())
        return shown.isNotEmpty()
    }

    /** The screens need the customer id, which a new key leaves unreadable: loaded beside the refresh, which doesn't wait. */
    private fun loadCustomerId() {
        if (customerLoad?.isActive == true || !api.needsCustomerId) return
        customerLoad = viewModelScope.launch {
            try { api.loadUserInfo() } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch } // a dead sign-in is the refresh's to handle
            customerLoads++
            _ui.update { s -> s.copy(vehicles = btShown(api.cachedVehicles().ifEmpty { s.vehicles })) }
        }
    }

    /** A Bluetooth car: status from its saved snapshot, no network. */
    private fun applyBluetoothStatus(src: no.lionflow.app.bluetooth.CarSource) {
        val vehicle = _ui.value.vehicle ?: return
        val st = withTripFuel(applyHolds(src.status { api.parseStatus(vehicle, it) }), _ui.value.trips)
        _ui.update { it.copy(status = st, lastRefresh = src.lastSync(vehicle.vin) ?: 0L, statusMissing = false, carUnreachable = false, refreshing = false,
            tab = if (Caps.tab(it.tab, st)) it.tab else Tab.Home) }
        if (_ui.value.trips.isEmpty() && !_ui.value.tripsLoading) loadTrips()
    }

    private var unreachableRetries = 0
    private var unreachableRetry: Job? = null

    private fun lastStatusFile(vin: String) =
        java.io.File(getApplication<Application>().filesDir, "last_status_" + vin.filter { it.isLetterOrDigit() } + ".json")

    /** The last live status the car had, kept on the phone for when the carmaker can't find the car for a while. */
    private fun saveLastStatus(vin: String, raw: org.json.JSONObject, maint: org.json.JSONObject?) {
        val text = try { org.json.JSONObject().put("status", raw).put("maint", maint ?: org.json.JSONObject.NULL).toString() } catch (_: Exception) { return }
        val f = lastStatusFile(vin)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { try { f.writeText(text) } catch (_: Exception) {} }
    }

    private fun lastStatus(v: Vehicle): VehicleStatus? = try {
        lastStatusFile(v.vin).takeIf { it.exists() }?.readText()?.let { org.json.JSONObject(it) }?.let { j ->
            api.parseStatus(v, j.getJSONObject("status"), j.optJSONObject("maint"))
        }
    } catch (_: Exception) { null }

    /**
     * The carmaker said "no car" for [v]. When the car has had live status (on screen now, or kept on the phone), that
     * is a problem on the carmaker's side, not a car without live data: keep the last data with a note, and try again
     * by itself (after 2, 4, 8, 16 and 30 minutes). False when there is nothing to keep.
     */
    private fun keepLastStatus(v: Vehicle, profile: String): Boolean {
        val ui = _ui.value
        val keep = ui.status?.takeIf { ui.vehicle?.vin == v.vin && !ui.statusMissing } ?: lastStatus(v)?.let { withTripFuel(it, ui.trips) } ?: return false
        remote.addLog("status: Peugeot can't find the car right now, showing the last data")
        _ui.update { it.copy(vehicle = it.vehicle ?: v, status = keep, statusMissing = false, carUnreachable = true, refreshing = false, now = System.currentTimeMillis()) }
        if (ui.trips.isEmpty() && !ui.tripsLoading) loadTrips()
        unreachableRetry?.cancel()
        if (unreachableRetries < 6) {
            val wait = minOf(2L shl unreachableRetries, 30L) * 60_000L
            unreachableRetries++
            unreachableRetry = viewModelScope.launch { delay(wait); if (api.profile == profile) refresh() }
        }
        return true
    }

    // ---------------- remote commands ----------------

    // What the user just asked for, kept until the car's status catches up (Peugeot's server lags behind).
    private var holdPrecond: Pair<Boolean, Long>? = null
    private var holdLock: no.lionflow.app.model.LockHold? = null

    /** When the car last answered "pre-heating is already running" to a start. */
    private var precondAlreadyOnAt = 0L

    /**
     * The car refuses "start pre-heating" when it is already pre-heating (e.g. started by a schedule), even while its
     * report still says off. That answer is newer than the report, so pre-heating is shown as on for a while.
     */
    private fun precondAlreadyOn(label: String, r: CommandResult.Failed): Boolean {
        if (label != "Pre-heating" || !r.reason.startsWith("Pre-heating is already running")) return false
        precondAlreadyOnAt = System.currentTimeMillis()
        holdPrecond = true to precondAlreadyOnAt + 15 * 60_000L
        remote.addLog("Pre-heating: the car says it is already running, shown as on")
        _ui.update { s -> s.copy(status = s.status?.copy(preconditioningOn = true)) }
        toast(no.lionflow.app.ui.l10n.L10n.tr("Pre-heating is already running"))
        return true
    }

    private fun applyHolds(st: VehicleStatus): VehicleStatus {
        val now = System.currentTimeMillis()
        var out = st
        holdPrecond?.let { (want, until) ->
            if (now > until || st.preconditioningOn == want) holdPrecond = null
            else out = out.copy(preconditioningOn = want)
        }
        holdLock?.let { h ->
            if (h.holds(st, now)) out = out.copy(locked = h.want) else holdLock = null
        }
        return out
    }

    private fun refreshSoon() = viewModelScope.launch {
        for (d in listOf(3_000L, 30_000L, 90_000L)) { delay(d); refresh() }
    }

    fun runCommand(label: String, optimistic: (VehicleStatus) -> VehicleStatus = { it }, block: suspend (Tracker) -> CommandResult) {
        if (isDemo) {
            // Simulated: nothing is sent, the sample car just changes.
            if (_ui.value.commandInProgress != null) return
            viewModelScope.launch {
                _ui.update { it.copy(commandInProgress = label, commandProgress = "Sending…") }
                delay(1_200)
                no.lionflow.app.demo.Demo.apply(label)
                holdPrecond = null; holdLock = null
                _ui.update { s -> s.copy(commandInProgress = null, commandProgress = null, status = s.status?.let(optimistic)) }
                toast("$label — done (demo)")
            }
            return
        }
        if (!remote.isSetUp) {
            toast("Set up remote control first (Settings › Security)")
            return
        }
        _ui.value.commandInProgress?.let { busy ->
            remote.addLog("$label: not sent, $busy is still running")
            toast(no.lionflow.app.ui.l10n.L10n.tr("Wait until {0} is done").replace("{0}", no.lionflow.app.ui.l10n.L10n.tr(busy)))
            return
        }
        remote.addLog("▶ $label")
        viewModelScope.launch {
            _ui.update { it.copy(commandInProgress = label, commandProgress = "Sending…") }
            val tracker = Tracker(
                onProgress = { p -> _ui.update { it.copy(commandProgress = p) } },
                // Arrives later only when we stopped waiting at "delivered".
                onFinal = { r ->
                    when (r) {
                        is CommandResult.Failed -> if (!precondAlreadyOn(label, r)) { holdPrecond = null; holdLock = null; remote.addLog("$label failed: ${r.reason}"); toast("$label didn't go through: ${r.reason}") }
                        else -> remote.addLog("$label: done (the car confirmed)")
                    }
                    viewModelScope.launch { delay(2_000); refresh() }
                },
            )
            val r = block(tracker)
            when (r) {
                is CommandResult.Success, is CommandResult.Delivered -> {
                    // Show the result straight away; the real status follows.
                    _ui.update { s -> s.copy(commandInProgress = null, commandProgress = null, status = s.status?.let(optimistic)) }
                    remote.addLog(if (r is CommandResult.Delivered) "$label: the car got it" else "$label: done")
                    toast(if (r is CommandResult.Delivered) "$label — the car got it" else "$label — done")
                    refreshSoon()
                }
                is CommandResult.Failed -> {
                    _ui.update { it.copy(commandInProgress = null, commandProgress = null) }
                    if (!precondAlreadyOn(label, r)) {
                        holdPrecond = null; holdLock = null
                        remote.addLog("$label failed: ${r.reason}")
                        // A sentence with a translation ("{0} didn't go through: {1}"), so it shows in the app's language.
                        toast("$label didn't go through: ${r.reason}")
                    }
                }
            }
        }
    }

    fun lockCar(lock: Boolean) = runCommand(if (lock) "Lock" else "Unlock", { holdLock = no.lionflow.app.model.LockHold(lock, System.currentTimeMillis()); it.copy(locked = lock) }) { p -> remote.lock(lock, p) }
    fun horn() = runCommand("Horn") { p -> remote.horn(p) }
    fun lights() = runCommand("Flash lights") { p -> remote.lights(p) }
    fun preconditioning(on: Boolean) {
        // No battery limit here: some plug-in hybrids refuse pre-heating below about 50 %, others don't (it works in the
        // official app at 39 % on some cars). The car decides, and its answer is shown.
        preconditioningSend(on)
    }

    private fun preconditioningSend(on: Boolean) = runCommand(if (on) "Pre-heating" else "Stop pre-heating", { holdPrecond = on to System.currentTimeMillis() + 300_000; it.copy(preconditioningOn = on) }) { p ->
        val st = _ui.value.status ?: return@runCommand CommandResult.Failed("No status yet")
        val sentAt = System.currentTimeMillis()
        val r = remote.preconditioning(on, st.programsJson(), p)
        // Make sure it really stopped; sent once more if the car keeps going.
        if (!on && r !is CommandResult.Failed) viewModelScope.launch {
            val stopped = remote.confirmPreconditioningStopped(sentAt) { (_ui.value.status ?: st).programsJson() }
            if (!stopped) {
                holdPrecond = null
                toast(no.lionflow.app.ui.l10n.L10n.tr("The car still reports pre-heating. Try again, or stop it in the car."))
            }
            refresh()
        }
        if (on && r !is CommandResult.Failed) viewModelScope.launch {
            if (remote.confirmPreconditioningStarted(sentAt) == false && precondAlreadyOnAt < sentAt) {
                holdPrecond = null
                toast(no.lionflow.app.ui.l10n.L10n.tr("The car took the command but did not start pre-heating. Some cars won't while unlocked or with a door open."))
            }
            refresh()
        }
        r
    }

    /** Saves pre-heating schedules to the car (its 4 program slots), keeping pre-heating on/off as it is. */
    fun savePrograms(programs: List<no.lionflow.app.model.Program>) = if (isDemo) {
        no.lionflow.app.demo.Demo.apply("", programs); runCommand("Saving schedule", { it.copy(programs = programs) }) { CommandResult.Success }
    } else runCommand("Saving schedule", { it.copy(programs = programs) }) { p ->
        val st = _ui.value.status ?: return@runCommand CommandResult.Failed("No status yet")
        val r = remote.preconditioning(st.preconditioningOn, VehicleStatus.programsJsonOf(programs), p)
        if (r !is CommandResult.Failed) no.lionflow.app.model.ChargePower.setPendingPrograms(programs)
        if (r !is CommandResult.Failed && settings.value.smartMode.isNotEmpty()) no.lionflow.app.work.SmartSchedule.setDesired(app(), programs)
        r
    }

    private fun app() = getApplication<Application>() as no.lionflow.app.LionFlowApp

    /** The schedules as the user set them. With Smart schedule on, the car may have some switched off. */
    fun userPrograms(st: VehicleStatus?): List<no.lionflow.app.model.Program> =
        (if (settings.value.smartMode.isNotEmpty()) no.lionflow.app.work.SmartSchedule.desired(app()) else null) ?: st?.programs.orEmpty()

    fun smartOffSlots(): Set<Int> = if (settings.value.smartMode.isEmpty() && !settings.value.smartPlugged) emptySet() else no.lionflow.app.work.SmartSchedule.switchedOff(app())
    fun smartWhy(slot: Int) = no.lionflow.app.work.SmartSchedule.why(app(), slot)

    /** Turn Smart schedule on/off or change its limit. */
    fun setSmart(mode: String, cold: Int = settings.value.smartCold, warm: Int = settings.value.smartWarm) {
        val wasOn = settings.value.smartMode.isNotEmpty()
        if (mode.isNotEmpty() && !wasOn) no.lionflow.app.work.SmartSchedule.setDesired(app(), _ui.value.status?.programs.orEmpty())
        // With both limits on, the warm one stays above the cold one (else every temperature would run).
        settings.update { it.copy(smartMode = mode, smartCold = cold, smartWarm = if (mode == "both" && warm <= cold) cold + 1 else warm) }
        if (mode.isEmpty() && wasOn) {
            // Give the car the user's own schedules back.
            val want = no.lionflow.app.work.SmartSchedule.desired(app())
            val hadOff = no.lionflow.app.work.SmartSchedule.switchedOff(app()).isNotEmpty()
            no.lionflow.app.work.SmartSchedule.clear(app())
            if (want != null && hadOff) savePrograms(want)
        } else if (mode.isNotEmpty()) {
            no.lionflow.app.work.SmartSchedule.recheck(app())
        }
        no.lionflow.app.work.SmartSchedule.schedule(app())
    }

    /** Smart schedule: only pre-heat when the car is plugged in. */
    fun setSmartPlugged(on: Boolean) {
        settings.update { it.copy(smartPlugged = on) }
        no.lionflow.app.work.SmartSchedule.recheck(app())
        no.lionflow.app.work.SmartSchedule.schedule(app())
    }

    private val _parkedAt = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** "Home", a known charger's name, or a street address for where the car is parked. */
    val parkedAt: kotlinx.coroutines.flow.StateFlow<String?> = _parkedAt
    private var parkedKey = ""
    private val addressCache = HashMap<String, String>()

    fun updateParkedPlace(lat: Double?, lon: Double?) {
        if (lat == null || lon == null) { _parkedAt.value = null; return }
        val cfg = no.lionflow.app.model.ChargeLog.places.value
        cfg.home?.let { h -> if (h.lat != null && h.lon != null && no.lionflow.app.model.ChargeLog.distanceM(lat, lon, h.lat, h.lon) <= 50) { _parkedAt.value = "@Home"; return } }
        cfg.known.forEach { k -> if (k.lat != null && k.lon != null && no.lionflow.app.model.ChargeLog.distanceM(lat, lon, k.lat, k.lon) <= 75) { _parkedAt.value = "@" + k.name.ifBlank { "Charger" }; return } }
        val key = String.format(java.util.Locale.US, "%.4f,%.4f", lat, lon)   // ~10 m
        addressCache[key]?.let { _parkedAt.value = it; return }
        if (key == parkedKey) return
        parkedKey = key
        _parkedAt.value = null
        viewModelScope.launch {
            val a = try { no.lionflow.app.model.ChargeLog.reverseGeocode(lat, lon) } catch (_: Exception) { null }
            if (a != null) { addressCache[key] = a; _parkedAt.value = a } else parkedKey = ""
        }
    }

    /** True while schedules we sent haven't shown up in Peugeot's status yet. */
    fun programsPending(): Boolean = no.lionflow.app.model.ChargePower.pendingPrograms() != null

    /** The car's own limit: daily (stops at the limit set in the car) or trip (charge to 100 %). */
    fun setCarChargeLimit(daily: Boolean) {
        val status = _ui.value.status ?: return
        if (!Caps.battery(status)) return
        runCommand(if (daily) "Daily charge limit" else "Full charge for a trip",
            { it.copy(chargeType = if (daily) "Partial" else "Full") }) { p -> remote.chargeLimit(daily, p) }
    }

    fun charging(startNow: Boolean) {
        val status = _ui.value.status ?: return
        if (!Caps.battery(status)) return
        runCommand(if (startNow) "Charge now" else "Stop charging", { it.copy(chargingStatus = if (startNow) "InProgress" else "Stopped") }) { p ->
            val st = _ui.value.status
            // Charging past the car's limit: switch the car to 100 % first, or it stops again at its daily limit.
            val s = settings.value
            if (startNow && s.chargeLimitOn && s.chargeForce && st?.chargeType != "Full" && remote.supports(no.lionflow.app.api.RemoteControl.LIMIT)) {
                val r = remote.chargeLimit(false)
                remote.addLog("charge now: set the car to 100 % first → ${if (r is CommandResult.Failed) r.reason else "sent"}")
            }
            remote.charging(startNow, st?.nextDelayedHour ?: 1, st?.nextDelayedMinute ?: 0, p)
        }
    }

    /** Turns "only charge between" on or off, or changes its times, and tells the car when to start. */
    fun setChargeWindow(on: Boolean, from: Int, to: Int) {
        val status = _ui.value.status ?: return
        if (!Caps.battery(status)) return
        val was = settings.value
        settings.update { it.copy(chargeWindowOn = on, chargeWindowFrom = from, chargeWindowTo = to) }
        if (isDemo) return
        // Times changed while the window is off: nothing to tell the car (sending would set its scheduled start).
        if (!on && !was.chargeWindowOn) return
        viewModelScope.launch {
            val r = no.lionflow.app.work.ChargeWindow.applyToCar(getApplication())
            if (r is CommandResult.Failed) toast(no.lionflow.app.ui.l10n.L10n.tr("Couldn't send the charging times to the car") + ": " + r.reason)
        }
    }

    /** Adds, changes or removes the second charging time (used together with the first one). */
    fun setChargeWindow2(on: Boolean, from: Int, to: Int) {
        val status = _ui.value.status ?: return
        if (!Caps.battery(status)) return
        settings.update { it.copy(chargeWindow2On = on, chargeWindow2From = from, chargeWindow2To = to) }
        if (isDemo || !settings.value.chargeWindowOn) return
        viewModelScope.launch {
            val r = no.lionflow.app.work.ChargeWindow.applyToCar(getApplication())
            if (r is CommandResult.Failed) toast(no.lionflow.app.ui.l10n.L10n.tr("Couldn't send the charging times to the car") + ": " + r.reason)
        }
    }

    /**
     * Turns off the car's scheduled (delayed) start, so it charges as soon as it is plugged in. "Stop charging" (also
     * from the charge limit or charging times) works by setting that scheduled start, so it can stay on afterwards.
     */
    fun clearScheduledStart() = runCommand("Turn off scheduled start") { p ->
        val st = _ui.value.status
        remote.charging(true, st?.nextDelayedHour ?: 1, st?.nextDelayedMinute ?: 0, p)
    }

    /** Sets the car's scheduled (delayed) start, like the timer button in the car: it charges from that time. */
    fun setScheduledStart(hour: Int, minute: Int) = runCommand("Set scheduled start", { it.copy(nextDelayedHour = hour, nextDelayedMinute = minute) }) { p ->
        remote.charging(false, hour, minute, p)
    }

    fun wakeUp() = runCommand("Wake car") { p -> remote.wakeUp(p) }

    // ---------------- app updates ----------------

    /** Looks for a newer release each time the app opens (at most every 10 min); shows the update popup. */
    // A getter (not a lazy field): init runs checkForUpdate() before fields declared further down exist.
    val fromPlay: Boolean get() = no.lionflow.app.update.Updater.installedFromPlay(getApplication())

    /**
     * GitHub installs only, at most once a day: fetches a tiny empty file from the GitHub release. GitHub's own
     * download counter for that file is the "active devices" number in the README. Nothing is sent about you or the phone.
     */
    private fun countActiveDevice() {
        val day = (System.currentTimeMillis() / 86_400_000L).toString()
        if (settings.raw("lastPingDay") == day) return
        settings.setRaw("lastPingDay", day)
        viewModelScope.launch {
            try {
                no.lionflow.app.api.Http.text(okhttp3.Request.Builder()
                    .url("https://github.com/thocubeat/lionflow/releases/latest/download/ping.txt")
                    .header("User-Agent", no.lionflow.app.api.Http.USER_AGENT).get().build())
            } catch (_: Exception) { settings.setRaw("lastPingDay", "") }   // try again next time the app opens
        }
    }

    fun checkForUpdate(force: Boolean) {
        if (no.lionflow.app.BuildConfig.DEBUG) return // test/screenshot builds
        if (fromPlay) return // Google Play keeps this copy up to date
        countActiveDevice()
        if (!force && !settings.value.autoUpdate) return
        val now = System.currentTimeMillis()
        if (!force && now - settings.lastUpdateCheck < 10 * 60_000L) return
        settings.lastUpdateCheck = now
        viewModelScope.launch {
            try {
                val r = no.lionflow.app.update.Updater.latest()
                if (r != null && no.lionflow.app.update.Updater.isNewer(r)) {
                    val same = _ui.value.update?.tag == r.tag
                    _ui.update { it.copy(update = r, updateDismissed = if (same) it.updateDismissed && !force else false) }
                } else {
                    _ui.update { it.copy(update = null) }
                    if (force) toast("LionFlow is up to date (${no.lionflow.app.BuildConfig.VERSION_NAME})")
                }
            } catch (e: Exception) {
                if (force) toast("Couldn't check for updates — ${no.lionflow.app.api.Http.describe(e)}")
            }
        }
    }

    /**
     * Some petrol cars send no fuel level in their status, but their trips say how full the tank was at the end:
     * then the newest trip's number is shown (it is what the car reported when it was last switched off).
     */
    private fun withTripFuel(st: VehicleStatus, trips: List<no.lionflow.app.model.Trip>): VehicleStatus {
        if (st.energyType != "Fuel" || st.batteryPct != null) return st
        val t = trips.filter { it.fuelEndPct != null }.maxByOrNull { it.endMillis ?: it.startMillis ?: 0L } ?: return st
        return st.copy(batteryPct = t.fuelEndPct, fuelPct = t.fuelEndPct)
    }

    fun dismissUpdate() = _ui.update { it.copy(updateDismissed = true, needsInstallPermission = false, updateStatus = null) }

    fun installUpdate() {
        val r = _ui.value.update ?: return
        val ctx = getApplication<Application>()
        _ui.update { it.copy(updateDismissed = false) }
        if (!no.lionflow.app.update.Updater.canInstall(ctx)) {
            _ui.update { it.copy(needsInstallPermission = true, updateStatus = "One time: allow LionFlow to install updates, then come back") }
            return
        }
        if (_ui.value.updateStatus?.startsWith("Downloading") == true) return
        viewModelScope.launch {
            try {
                _ui.update { it.copy(needsInstallPermission = false, updateStatus = "Downloading ${r.name}…") }
                val f = no.lionflow.app.update.Updater.download(ctx, r) { p -> _ui.update { it.copy(updateStatus = "Downloading ${r.name}… $p %") } }
                if (!no.lionflow.app.update.Updater.sameSigner(ctx, f)) {
                    f.delete()
                    _ui.update { it.copy(updateStatus = "The download isn't signed with LionFlow's key — not installed") }
                    remote.addLog("update ${r.tag} rejected: signature mismatch")
                    return@launch
                }
                _ui.update { it.copy(updateStatus = "Installing ${r.name}…") }
                no.lionflow.app.update.Updater.result.value = null
                no.lionflow.app.update.Updater.install(ctx, f)
                // No answer from Android after a while, or it said no (seen on Xiaomi's HyperOS): use Android's own
                // installer screen instead, as when installing the file by hand.
                val said = kotlinx.coroutines.withTimeoutOrNull(30_000) {
                    no.lionflow.app.update.Updater.result.first { it != null }
                }
                if (said != "pending" && said != "done" && _ui.value.updateStatus?.startsWith("Installing") == true) {
                    remote.addLog("update ${r.tag}: ${said ?: "no answer after 30 s"} → Android's installer")
                    _ui.update { it.copy(updateStatus = "Opening Android's installer…") }
                    try { no.lionflow.app.update.installWithSystem(ctx, f) }
                    catch (e: Exception) { _ui.update { it.copy(updateStatus = "Update failed — ${no.lionflow.app.api.Http.describe(e)}") } }
                }
            } catch (e: Exception) {
                _ui.update { it.copy(updateStatus = "Update failed — ${no.lionflow.app.api.Http.describe(e)}") }
            }
        }
    }

    // ---------------- location, weather, chargers ----------------

    @SuppressLint("MissingPermission")
    fun loadLocationAndWeather() {
        val ctx = getApplication<Application>()
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var loc: Location? = null
        try {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (loc == null || l.time > loc.time) loc = l
            }
        } catch (_: SecurityException) { }
        val st = _ui.value.status
        val lat = loc?.latitude ?: st?.lat
        val lon = loc?.longitude ?: st?.lon
        if (lat == null || lon == null) return
        _ui.update { it.copy(myLat = loc?.latitude, myLon = loc?.longitude) }
        viewModelScope.launch {
            try {
                val w = WeatherApi.forecast(lat, lon)
                _ui.update { it.copy(weather = w) }
            } catch (_: Exception) { }
        }
        loadChargers(lat, lon)
    }

    private val chargerCache: File get() = File(getApplication<Application>().cacheDir, "chargers.json")

    /** Saved chargers for this area (within ~3 km), so the map fills instantly and survives busy servers. */
    private fun cachedChargers(src: String, lat: Double, lon: Double, maxAgeMs: Long): List<Charger>? = try {
        val j = JSONObject(chargerCache.readText())
        val near = Math.abs(j.getDouble("lat") - lat) < 0.03 && Math.abs(j.getDouble("lon") - lon) < 0.05
        if (j.optString("src") == src && near && System.currentTimeMillis() - j.getLong("time") < maxAgeMs)
            j.getJSONArray("items").objects().map { no.lionflow.app.api.chargerFromJson(it) } else null
    } catch (_: Exception) { null }

    private fun saveChargers(src: String, lat: Double, lon: Double, list: List<Charger>) {
        try {
            chargerCache.writeText(JSONObject().put("src", src).put("lat", lat).put("lon", lon).put("time", System.currentTimeMillis())
                .put("items", JSONArray(list.map { it.toJson() })).toString())
        } catch (_: Exception) { }
    }

    private var chargerRetries = 0
    private var viewJob: kotlinx.coroutines.Job? = null
    /** The last part of the map whose chargers were loaded (south, west, north, east). */
    private var lastBox: DoubleArray? = null

    /**
     * Chargers in the part of the map on show, added to those already known — so panning to Lyon or Bordeaux shows
     * their chargers too, not only those within 12 km of the car. Called when the map stops moving.
     */
    fun loadChargersInView(south: Double, west: Double, north: Double, east: Double) {
        if (settings.value.chargerSource != "osm") return
        lastBox?.let { b -> if (south >= b[0] && west >= b[1] && north <= b[2] && east <= b[3]) return }
        viewJob?.cancel()
        viewJob = viewModelScope.launch {
            delay(700) // the map may still be moving
            val dLat = (north - south) * 0.2
            val dLon = (east - west) * 0.2
            val box = doubleArrayOf(south - dLat, west - dLon, north + dLat, east + dLon)
            try {
                val list = no.lionflow.app.api.OsmChargers.inBox(box[0], box[1], box[2], box[3])
                lastBox = box
                _ui.update { u -> u.copy(chargers = (list + u.chargers).distinctBy { it.id }.take(2000), chargerError = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                remote.addLog("chargers in view failed: ${no.lionflow.app.api.Http.describe(e)}")
                _ui.update { it.copy(chargerError = if (e is no.lionflow.app.api.OsmChargers.BusyException) "Charger servers are busy — try again in a minute" else "Couldn't load chargers") }
            }
        }
    }

    fun loadChargers(lat: Double? = null, lon: Double? = null) {
        val src = settings.value.chargerSource
        val key = no.lionflow.app.BuildConfig.NOBIL_KEY
        if (src == "nobil" && key.isEmpty()) {
            _ui.update { it.copy(chargerError = "NOBIL isn't available in this build — switch to OpenStreetMap") }
            return
        }
        val la = lat ?: _ui.value.myLat ?: _ui.value.status?.lat ?: return
        val lo = lon ?: _ui.value.myLon ?: _ui.value.status?.lon ?: return
        // Fresh enough (6 h) → no network at all.
        cachedChargers(src, la, lo, 6 * 3600_000L)?.let { list ->
            _ui.update { it.copy(chargers = list, chargerError = null) }
            return
        }
        // Show older saved chargers right away while fetching.
        cachedChargers(src, la, lo, 30L * 86_400_000L)?.let { list -> _ui.update { it.copy(chargers = list) } }
        viewModelScope.launch {
            try {
                val list = if (src == "nobil") NobilApi.near(key, la, lo) else no.lionflow.app.api.OsmChargers.near(la, lo)
                if (list.isNotEmpty()) saveChargers(src, la, lo, list)
                chargerRetries = 0
                lastBox = null // the list below replaces the chargers of the map: the view must be loaded again
                _ui.update { it.copy(chargers = list, chargerError = if (list.isEmpty()) "No chargers found nearby" else null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val haveOld = _ui.value.chargers.isNotEmpty()
                val short = when (e) {
                    is no.lionflow.app.api.OsmChargers.BusyException -> "Charger servers are busy"
                    is java.io.IOException -> "No connection"
                    else -> "Couldn't load chargers"
                }
                remote.addLog("chargers failed: ${no.lionflow.app.api.Http.describe(e)}")
                _ui.update { it.copy(chargerError = if (haveOld) "$short — showing saved chargers" else "$short — try again in a minute") }
                // The free servers are often busy for a minute or two: try again by itself, twice.
                if (!haveOld && chargerRetries < 2) {
                    chargerRetries++
                    viewModelScope.launch { delay(if (chargerRetries == 1) 30_000L else 90_000L); if (_ui.value.chargers.isEmpty()) loadChargers(la, lo) }
                }
            }
        }
    }

    // ---------------- trips ----------------

    fun reloadRoutes() = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        val r = no.lionflow.app.route.Routes.list(getApplication())
        _ui.update { it.copy(routes = r) }
    }

    fun deleteRoute(r: no.lionflow.app.route.Route) { no.lionflow.app.route.Routes.delete(r); reloadRoutes() }

    /** Releases for the changelog (newest first), loaded when needed. */
    var releases by androidx.compose.runtime.mutableStateOf<List<no.lionflow.app.update.Release>>(emptyList())
        private set
    /** Set after an update: the version that was last opened before it. The "What's new" popup shows what came since. */
    var whatsNewSince by androidx.compose.runtime.mutableStateOf<Int?>(null)
        private set

    fun loadReleases() {
        if (releases.isNotEmpty()) return
        viewModelScope.launch {
            releases = try { no.lionflow.app.update.Updater.releases() } catch (e: Exception) { emptyList() }
        }
    }

    /** On start: after an update, show what changed since the version last opened (not on a first install). */
    private fun checkWhatsNew() {
        val now = no.lionflow.app.BuildConfig.VERSION_CODE
        val last = settings.raw("lastSeenCode").toIntOrNull()
        settings.setRaw("lastSeenCode", now.toString())
        if (last != null && last < now) { whatsNewSince = last; loadReleases() }
    }

    fun dismissWhatsNew() { whatsNewSince = null }

    /** Hourly outside temperatures for the Reports tab (epoch hour → °C), and how the lookup stands: "" | loading | nopos | failed. */
    var reportTemps by androidx.compose.runtime.mutableStateOf<Map<Long, Double>>(emptyMap())
        private set
    var reportTempsState by androidx.compose.runtime.mutableStateOf("")
        private set
    private var reportTempsFrom = Long.MAX_VALUE

    /** Gets the temperatures back to [fromMs] for where the car is (else home, else this phone). Once per stretch of time. */
    fun loadReportTemps(fromMs: Long) {
        if (reportTempsState == "loading") return
        if (reportTemps.isNotEmpty() && fromMs >= reportTempsFrom - 86_400_000L) return
        val st = _ui.value.status
        val home = no.lionflow.app.model.ChargeLog.places.value.home
        val lat = st?.lat ?: home?.lat ?: _ui.value.myLat
        val lon = st?.lon ?: home?.lon ?: _ui.value.myLon
        if (lat == null || lon == null) { reportTempsState = "nopos"; return }
        reportTempsState = "loading"
        viewModelScope.launch {
            try {
                reportTemps = no.lionflow.app.api.TempHistory.load(lat, lon, fromMs)
                reportTempsFrom = fromMs
                reportTempsState = ""
            } catch (e: Exception) {
                remote.addLog("reports: no temperature history · ${no.lionflow.app.api.Http.describe(e)}")
                reportTempsState = "failed"
            }
        }
    }

    /** True when the brand's server said "no trips" on the first call: then the trips list explains it. */
    var tripsNone by androidx.compose.runtime.mutableStateOf(false)

    fun loadTrips(daysAsked: Int = 30) {
        val days = maxOf(daysAsked, tripsDays).coerceAtMost(1100)
        tripsDays = days
        reloadRoutes()
        if (isDemo) { _ui.update { it.copy(trips = no.lionflow.app.demo.Demo.trips(), tripsLoading = false) }; return }
        val v = _ui.value.vehicle ?: return
        val load = ++tripsLoad
        no.lionflow.app.bluetooth.CarSources.forVin(v.vin)?.let { src ->
            val battery = _ui.value.status?.takeIf { it.energyType != "Fuel" }?.let { no.lionflow.app.model.ChargePower.usableKwh(it) }
            viewModelScope.launch {
                _ui.update { it.copy(tripsLoading = true) }
                try {
                    val own = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        loadImportedTrips() // parsed here, so that showTrips finds them ready
                        val parsed = api.parseTrips(v, src.tripsJson(v.vin))
                        no.lionflow.app.model.TripEnergy.fill(parsed, battery, no.lionflow.app.model.CarTrips.list(v.vin))
                    }
                    if (isOldLoad(load, v.vin)) return@launch
                    showTrips(v.vin to own)
                    autoTagNow()
                } finally { endTripLoad(load) }
            }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(tripsLoading = true) }
            try {
                val res = api.allTrips(v, System.currentTimeMillis() - days * 86_400_000L)
                val vehicle = _ui.value.vehicle?.takeIf { it.vin == v.vin } ?: v
                // With "Keep trip history" on, trips saved earlier are added to what the server still has.
                val raw = if (settings.value.keepTrips) no.lionflow.app.data.TripHistory.merge(getApplication(), v.vin, res.trips) else res.trips
                if (isOldLoad(load, v.vin)) return@launch // another car was picked while the server answered
                if (raw.size > res.trips.size) remote.addLog("trips: ${raw.size - res.trips.size} more from the history saved on this phone")
                val parsed = api.parseTrips(vehicle, raw)
                val fuel = fuelFigures(raw)
                if (fuel.isNotEmpty()) remote.addLog("trips: fuel figures from the car, newest first: $fuel")
                val battery = _ui.value.status?.takeIf { it.energyType != "Fuel" }?.let { no.lionflow.app.model.ChargePower.usableKwh(it) }
                val scale = no.lionflow.app.model.ChargePower.tripEnergyScale(_ui.value.status)
                if (scale != 1.0) remote.addLog("trips: the car's energy figures scaled by ${String.format(Locale.US, "%.2f", scale)} to the battery size in Settings")
                val all = no.lionflow.app.model.TripEnergy.fill(parsed, battery, no.lionflow.app.model.CarTrips.list(), scale)
                val fromCar = parsed.count { (it.kwh ?: 0.0) > 0 }
                val worked = all.count { it.energyEstimated }
                if (parsed.isNotEmpty()) remote.addLog("trips: energy from the car $fromCar, worked out $worked, missing ${all.size - fromCar - worked}")
                tripsNone = res.noneFound
                if (tripsNone) remote.addLog("trips: the server says no trips were found")
                val newest = all.maxOfOrNull { it.startMillis ?: 0L } ?: 0L
                if (newest > 0) remote.addLog("trips: newest from Peugeot " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(newest)))
                val oldest = all.mapNotNull { it.startMillis }.minOrNull()
                if (oldest != null) remote.addLog("trips: oldest from Peugeot " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(oldest)))
                remote.addLog("trips: ${all.size} from the last $days days")
                res.report.forEach { remote.addLog(it) }
                warmImports()
                if (isOldLoad(load, v.vin)) return@launch
                showTrips(v.vin to all)
                autoTagNow()
            } catch (e: Exception) {
                // Offline or a server error: the history saved on this phone (if kept) still shows.
                val saved = if (settings.value.keepTrips) try { api.parseTrips(v, no.lionflow.app.data.TripHistory.merge(getApplication(), v.vin, emptyList())) } catch (_: Exception) { emptyList() } else emptyList()
                warmImports()
                if (isOldLoad(load, v.vin)) return@launch
                showTrips(v.vin to saved)
                autoTagNow()
                toast("Couldn't load trips — ${no.lionflow.app.api.Http.describe(e)}")
            } finally { endTripLoad(load) }
        }
    }

    fun exportTripsCsv(): File {
        val dir = File(getApplication<Application>().cacheDir, "exports").apply { mkdirs() }
        val f = File(dir, "lionflow-trips.csv")
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm", no.lionflow.app.ui.l10n.L10n.locale)
        val sb = StringBuilder("id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag\n")
        for (t in _ui.value.trips) {
            sb.append(listOf(
                t.id,
                t.startMillis?.let { iso.format(Date(it)) } ?: "",
                t.endMillis?.let { iso.format(Date(it)) } ?: "",
                String.format(Locale.US, "%.1f", t.distanceKm),
                t.durationSec?.let { String.format(Locale.US, "%.0f", it / 60) } ?: "",
                t.kwh?.let { String.format(Locale.US, "%.2f", it) } ?: "",
                t.avgKwhPer100?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                t.avgSpeedKmh?.let { String.format(Locale.US, "%.0f", it) } ?: "",
                tags.tagOf(t.id)?.name?.replace(Regex("[,\\r\\n\"]"), " ").orEmpty(),
            ).joinToString(",")).append('\n')
        }
        f.writeText(sb.toString())
        return f
    }

    /** "Import driving data" and, with [vin], a Bluetooth car's "Import MyPeugeot export". */
    fun importTripsCsv(vin: String? = null, read: () -> String?): Job = viewModelScope.launch {
        val since = no.lionflow.app.bluetooth.CarSources.store().removed.size
        toast("Loading…")
        val file = readImport(read) ?: return@launch toast("Couldn't read that file")
        applyImport(file, vin, since)
    }

    /** The one reader: CSV or .myp. Null when the file can't be read. Parsing a large file takes seconds. */
    suspend fun readImport(read: () -> String?): no.lionflow.app.bluetooth.ImportFile? = withContext(Dispatchers.Default) {
        val text = try { read() } catch (_: Exception) { null } ?: return@withContext null
        val cars = try { no.lionflow.app.bluetooth.MypImport.parse(text) } catch (e: Exception) { emptyList() }
        if (cars.isNotEmpty()) return@withContext no.lionflow.app.bluetooth.ImportFile(cars.flatMap { it.trips }, cars.all { it.noTrips }, cars)
        val rows = try { no.lionflow.app.model.TripImport.parse(text) } catch (e: Exception) { emptyList() }
        no.lionflow.app.bluetooth.ImportFile(rows, rows.isEmpty() && no.lionflow.app.model.TripImport.holdsNoTrips(text), cars)
    }

    /**
     * The one writer. A trip that a Bluetooth car already has is not stored again. With [vin], a stored car's, it is
     * that car's import: only its part of the file, and its status. Nothing is kept of a car removed after the first
     * [since] removals. Stops when the cars can't be read. False when it stopped before its result text. Main thread only, where cars are
     * removed too.
     */
    suspend fun applyImport(file: no.lionflow.app.bluetooth.ImportFile, vin: String? = null, since: Int = no.lionflow.app.bluetooth.CarSources.store().removed.size): Boolean {
        fun stop(text: String): Boolean { toast(text); return false }
        val store = no.lionflow.app.bluetooth.CarSources.store()
        val car = vin?.let { v ->
            file.cars.firstOrNull { it.vin.equals(v, true) } ?: return stop(when {
                file.cars.isNotEmpty() -> "This export is for another car (VIN ${file.cars.first().vin.uppercase()})"
                file.noTrips -> EMPTY_EXPORT
                else -> "That is not a MyPeugeot export"
            })
        }
        fun notRemoved(rows: List<no.lionflow.app.model.TripImport.Row>): List<no.lionflow.app.model.TripImport.Row>? {
            val gone = store.removed.drop(since)
            if (gone.isEmpty()) return rows
            val there = store.vins()
            fun prefixes(vins: List<String>) = vins.mapTo(HashSet()) { "myp-${it.takeLast(6)}-" }
            // A car with the same last six characters shows these trips too.
            val lost = prefixes(gone) - prefixes(there - gone.toSet())
            val kept = rows.filterNot { r -> lost.any { r.json.optString("id").startsWith(it, true) } }
            if (vin in gone || kept.isEmpty() && rows.isNotEmpty()) {
                toast("The car was removed. Nothing was imported.")
                return null
            }
            return kept
        }
        // What the cars have, off the main thread; read again when a drive arrived meanwhile.
        var seen = 0
        var found: Result<(no.lionflow.app.model.TripImport.Row) -> Boolean?>
        var reads = 0
        do {
            seen = store.writes
            found = withContext(Dispatchers.IO) { runCatching { no.lionflow.app.bluetooth.SameDrive.carsHave(store) } }
        } while (store.writes != seen && ++reads < 3)
        var has: (no.lionflow.app.model.TripImport.Row) -> Boolean? = { false }
        if (!savedBt { has = found.getOrThrow() }) return false
        // From the first write on it runs to its end, also when the caller is cancelled: never half an import.
        suspend fun store(): Boolean {
            val read = notRemoved(car?.trips ?: file.rows) ?: return false
            // The official app's export also lists "trips" where the car was started but not driven: left out.
            fun driven(l: List<no.lionflow.app.model.TripImport.Row>) =
                l.filterNot { r -> r.json.optString("id").let { it.startsWith("myp-") || it.startsWith("csv-") } && r.json.optDouble("km", 0.0) < 0.05 }
            val added = HashSet<String>()
            val tagged = HashMap<String, String>()
            // Trips of a car whose data can't be read: it may have them, so they are not stored.
            val unknown = HashSet<String>()
            // The car's thread stores a drive under the same lock, so it can't arrive between the check and the write.
            val stored = savedBt {
                synchronized(store) {
                    if (store.writes != seen) has = no.lionflow.app.bluetooth.SameDrive.carsHave(store)
                    val arr = JSONArray(settings.importedTripsJson)
                    val have = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.associateByTo(HashMap()) { it.optString("id") }
                    for (r in driven(read)) {
                        val id = r.json.optString("id")
                        // A trip already stored keeps its values; only missing litres are added.
                        val old = have[id]
                        if (old != null) { no.lionflow.app.model.TripImport.fillFuel(old, r.json); continue }
                        val there = has(r)
                        if (there == null) unknown += id
                        if (there != false) continue
                        have[id] = r.json; arr.put(r.json); added += id
                        r.tag?.let { tagged[id] = it }
                    }
                    settings.importedTripsJson = arr.toString()
                }
            }
            if (!stored) return false
            if (tagged.isNotEmpty()) tags.setByName(loadImportedTrips().mapNotNull { t -> tagged[t.id]?.let { t to it } })
            // The .myp trips are read again from storage, so that litres just filled in show.
            showTrips()
            if (vin != null) no.lionflow.app.bluetooth.BtSession.imported(vin.uppercase(), added)
            // The status and any success come only when the trips are on disk.
            val saved = withContext(Dispatchers.IO) { settings.flush() }
            val there = notRemoved(read) ?: return false
            if (!saved) return stop("Couldn't save on this phone")
            // A car that can't be read takes no status either; the text below says why.
            car?.statusJson?.takeIf { unknown.isEmpty() }?.let { status ->
                val merged = withContext(Dispatchers.IO) { runCatching { store.mergeIf(vin!!, emptyList(), status, car.syncMillis) { true } } }
                if (!savedBt { merged.getOrThrow() }) return false
                notRemoved(read) ?: return false
            }
            if (vin != null && _ui.value.vehicle?.vin == vin) { refresh(); loadTrips() }
            // Counted only now, from the trips that are still there. Distinct ids: the numbers add up to the file's trips.
            fun ids(l: List<no.lionflow.app.model.TripImport.Row>) = l.mapTo(HashSet()) { it.json.optString("id") }
            val driven = ids(driven(there))
            val new = driven.count { it in added }
            val blocked = driven.count { it in unknown }
            val already = driven.size - new - blocked
            val notDriven = ids(there).size - driven.size
            toast(when {
                blocked > 0 -> "Imported trips: $new. Not imported, because that car's data can't be read: $blocked. Try again later."
                there.isEmpty() -> if (car?.noTrips ?: file.noTrips) EMPTY_EXPORT
                    else "Couldn't read any trips from that file. Send it to me on GitHub and I'll add support for it."
                new == 0 -> "No new trips. Already there: $already. Left out, car not driven: $notDriven."
                already == 0 && notDriven == 0 -> "Imported $new trips"
                else -> "Imported trips: $new. Already there: $already. Left out, car not driven: $notDriven."
            })
            return blocked == 0
        }
        return withContext(kotlinx.coroutines.NonCancellable) { store() }
    }

    /** A load that a newer one replaced, or whose car is no longer selected: it shows nothing. */
    private fun isOldLoad(load: Int, vin: String) = load != tripsLoad || _ui.value.vehicle?.vin != vin

    /** However the newest load ends, nothing is loading any more. */
    private fun endTripLoad(load: Int) { if (load == tripsLoad) _ui.update { it.copy(tripsLoading = false) } }

    private suspend fun warmImports() { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { loadImportedTrips() } }

    /**
     * The one place that builds the shown list: the loaded car's own trips with the edits, imports and tags as they
     * are now. Main thread only, so that nothing the user just changed is lost.
     */
    private fun showTrips(own: Pair<String, List<Trip>>? = _ui.value.ownTrips) {
        val vin = _ui.value.vehicle?.vin
        val bluetooth = no.lionflow.app.bluetooth.CarSources.isBluetooth(vin)
        val shown = no.lionflow.app.model.TripList.shown(
            own?.takeIf { it.first == vin }?.second.orEmpty(), loadImportedTrips(),
            no.lionflow.app.model.CarTrips.list(vin.takeIf { bluetooth }), vin.orEmpty(),
            bluetooth, no.lionflow.app.bluetooth.CarSources.store().all().map { it.vin }, tripEdits(), tags.data,
        )
        _ui.update { it.copy(trips = shown, ownTrips = own, status = it.status?.let { st -> withTripFuel(st, shown) }) }
    }

    private fun tripEdits() = no.lionflow.app.model.TripEdits(settings.tripEditsJson)

    /** Deletes a trip from the history. Trips from Peugeot's server stay hidden, also when the server sends them again. */
    fun deleteTrip(t: Trip) {
        val e = tripEdits()
        e.deleted += t.id; e.edits.remove(t.id)
        settings.tripEditsJson = e.toJson()
        // An imported trip is removed from the imports too. A Bluetooth car's import stays there, hidden by the deletion:
        // the car is compared with it, so that it can't bring the drive back.
        val ofBtCar = no.lionflow.app.bluetooth.CarSources.store().all().any { t.id.startsWith("myp-${it.vin.takeLast(6)}-", ignoreCase = true) }
        if (!ofBtCar) {
            val arr = JSONArray(settings.importedTripsJson)
            val kept = JSONArray()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.takeIf { it.optString("id") != t.id }?.let { kept.put(it) }
            if (kept.length() != arr.length()) settings.importedTripsJson = kept.toString()
        }
        remote.addLog("trips: deleted a trip by hand")
        _ui.update { s -> s.copy(trips = s.trips.filter { it.id != t.id }) }
    }

    /** Corrects a trip's times, distance or energy by hand; kept over what the server sends. */
    fun editTrip(t: Trip, edit: no.lionflow.app.model.TripEdits.Edit) {
        val e = tripEdits()
        // Keep earlier corrections for the values not changed now.
        val before = e.edits[t.id]
        e.edits[t.id] = no.lionflow.app.model.TripEdits.Edit(edit.start ?: before?.start, edit.end ?: before?.end, edit.km ?: before?.km, edit.kwh ?: before?.kwh)
        settings.tripEditsJson = e.toJson()
        _ui.update { s -> s.copy(trips = s.trips.map { if (it.id == t.id) no.lionflow.app.model.TripEdits.apply(it, edit) else it }.sortedByDescending { it.startMillis ?: 0L }) }
    }

    /** The imported trips; parsed again only when the stored text changed. */
    private fun loadImportedTrips(): List<Trip> {
        val text = settings.importedTripsJson
        importCache?.let { if (it.first == text) return it.second }
        return parseImportedTrips(text).also { importCache = text to it }
    }

    private fun parseImportedTrips(text: String): List<Trip> = try {
        JSONArray(text).objects().map { o ->
            val km = o.optDouble("km", 0.0)
            val liters = o.optDouble("liters", 0.0).takeIf { it > 0 }
            Trip(
                id = o.optString("id"),
                startMillis = o.optLong("start").takeIf { it > 0 },
                endMillis = o.optLong("end").takeIf { it > 0 },
                distanceKm = km,
                durationSec = o.optDouble("min", 0.0) * 60,
                kwh = o.optDouble("kwh", 0.0).takeIf { it > 0 },
                avgKwhPer100 = o.optDouble("avg", 0.0).takeIf { it > 0 },
                avgSpeedKmh = o.optDouble("speed", 0.0).takeIf { it > 0 },
                liters = liters,
                avgLPer100 = liters?.takeIf { km > 0 }?.let { it / km * 100 },
            )
        }
    } catch (_: Exception) { emptyList() }

    // ---------------- service history & photo ----------------

    private fun loadHistory(): List<ServiceEntry> = try {
        JSONArray(settings.serviceHistoryJson).objects().map { ServiceEntry(it.optString("title"), it.optString("note"), it.optLong("date")) }
            .sortedByDescending { it.dateMillis }
    } catch (_: Exception) { emptyList() }

    fun addServiceEntry(title: String, note: String, dateMillis: Long = System.currentTimeMillis()) {
        saveHistory(loadHistory() + ServiceEntry(title, note, dateMillis))
    }

    /** Changes an entry the user logged: what was done, the note and the date. */
    fun updateServiceEntry(old: ServiceEntry, new: ServiceEntry) {
        val list = loadHistory().toMutableList()
        val i = list.indexOf(old)
        if (i < 0) return
        list[i] = new
        saveHistory(list)
    }

    private fun saveHistory(list: List<ServiceEntry>) {
        settings.serviceHistoryJson = JSONArray(list.map { JSONObject().put("title", it.title).put("note", it.note).put("date", it.dateMillis) }).toString()
        _ui.update { it.copy(serviceHistory = loadHistory()) }
    }

    fun deleteServiceEntry(e: ServiceEntry) {
        val list = loadHistory().filterNot { it == e }
        settings.serviceHistoryJson = JSONArray(list.map { JSONObject().put("title", it.title).put("note", it.note).put("date", it.dateMillis) }).toString()
        _ui.update { it.copy(serviceHistory = loadHistory()) }
    }

    fun savePhoto(uri: Uri) {
        viewModelScope.launch {
            try {
                val ctx = getApplication<Application>()
                // Demo mode gets its own throw-away photo; the real one is never touched or shown.
                val vin = _ui.value.vehicle?.vin
                val f = File(if (isDemo) ctx.cacheDir else ctx.filesDir, if (isDemo) "demo_photo.jpg" else "car_photo_${vin ?: "x"}.jpg")
                ctx.contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } }
                if (!isDemo && vin != null) settings.setPhotoFor(vin, f.absolutePath)
                _ui.update { it.copy(photoPath = f.absolutePath + "?" + System.currentTimeMillis()) }
            } catch (e: Exception) {
                toast("Couldn't save the photo")
            }
        }
    }

    private companion object {
        const val NO_REMOTE = "Peugeot doesn't offer remote control for this car to LionFlow. Check that remote commands (like pre-heating) work in the MyPeugeot app and that remote services are activated there (they need a subscription from the car brand, see Settings). You can still skip and use LionFlow for status, charging and trips."
    }
}
