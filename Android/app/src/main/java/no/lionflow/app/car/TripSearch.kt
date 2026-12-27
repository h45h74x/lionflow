package no.lionflow.app.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import no.lionflow.app.R
import no.lionflow.app.nav.NavPoint
import no.lionflow.app.nav.Navigator
import no.lionflow.app.plan.PlanApi
import no.lionflow.app.plan.Place
import no.lionflow.app.ui.l10n.L10n
import no.lionflow.app.ui.l10n.tr

/**
 * Search for a destination in the car, by the on-screen keyboard or by voice. While driving it listens at once, in the
 * language of the country the car is in; the microphone button listens (again), or stops.
 * Picking a place plans the trip from where the car is, with its battery now, and shows it (see [TripScreen]); or,
 * when that was asked for, starts the navigation there or adds it as a stop ([Goal]).
 *
 * With [only], a search that finds just one place goes straight on with it.
 */
internal class TripSearchScreen(ctx: CarContext, private val ui: CarUi, first: String = "", private val goal: Goal = Goal.PLAN, private val only: Boolean = false) : Screen(ctx) {
    enum class Goal { PLAN, DRIVE, STOP }

    companion object {
        /** Goes on with a place that was picked or asked for. */
        fun go(ctx: CarContext, ui: CarUi, p: Place, goal: Goal) {
            val screens = ctx.getCarService(androidx.car.app.ScreenManager::class.java)
            val point = NavPoint(p.name, p.lat, p.lon)
            when {
                goal == Goal.STOP && Navigator.active -> { Navigator.addStop(point); Drive.show(ctx, ui) }
                // The plan is about the battery: a car that only burns fuel sets off at once.
                goal == Goal.DRIVE || goal == Goal.STOP || CarHub.status.value?.energyType == "Fuel" -> Drive.to(ctx, ui, listOf(point))
                else -> screens.push(TripScreen.plan(ctx, ui, p))
            }
        }
    }

    private var query = ""
    private var results: List<Place> = emptyList()
    private var loading = false
    private var job: Job? = null

    /** What was understood when the driver spoke, shown in the field. */
    private var heard = ""
    private var stopListening: (() -> Unit)? = null

    init {
        if (first.isNotBlank()) search(first, true)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var opened = false
            override fun onStart(owner: LifecycleOwner) {
                Where.warm(carContext) { }
                if (opened) return
                opened = true
                // Nobody types while driving, so there the search listens as it opens.
                if (first.isBlank() && (ui.guard.speed.value ?: 0f) > 1.5f && CarVoice.possible(carContext) && CarVoice.allowed(carContext)) speak()
            }
            override fun onStop(owner: LifecycleOwner) { hush() }
        })
    }

    private fun hush() { stopListening?.invoke(); stopListening = null }

    /** Listens for a place; a second tap stops it. */
    private fun speak() {
        if (stopListening != null) { hush(); invalidate(); return }
        if (!CarVoice.allowed(carContext)) {
            // The question comes up on the phone, so it is only asked while the car is parked.
            if (ui.guard.parked.value) CarVoice.ask(carContext) { ok -> if (ok && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) speak() }
            else CarToast.makeText(carContext, tr("Allow the microphone for LionFlow on the phone first"), CarToast.LENGTH_LONG).show()
            return
        }
        stopListening = CarVoice.listen(carContext, Where.speechLanguage(carContext), { ui.log(it) }) { said ->
            stopListening = null
            val places = said.map { Spoken.place(it) }.filter { it.length >= 2 }.distinctBy { it.lowercase() }.take(3)
            if (places.isNotEmpty()) { heard = places[0]; search(places[0], true, places.drop(1)) }
            else { CarToast.makeText(carContext, tr("Didn't catch that. Try again, or type."), CarToast.LENGTH_LONG).show(); invalidate() }
        }
        invalidate()
    }

    /** Looks for [q], or, when there is no such place, for the first of [others] that there is. */
    private fun search(q: String, now: Boolean, others: List<String> = emptyList()) {
        query = q
        job?.cancel()
        if (q.trim().length < 2) { results = emptyList(); loading = false; invalidate(); return }
        job = lifecycleScope.launch {
            if (!now) delay(400)
            loading = true; invalidate()
            // Near where the car is now: the phone's position when there is one, else where the car last reported to be.
            val fix = ui.guard.fix.value; val st = CarHub.status.value
            for (words in listOf(q) + others) {
                results = try { PlanApi.search(words.trim(), fix?.latitude ?: st?.lat, fix?.longitude ?: st?.lon, L10n.lang) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                if (results.isNotEmpty()) { if (words != q) { heard = words; query = words }; break }
            }
            loading = false
            if (only && now && results.size == 1) { ui.safe("going there") { go(carContext, ui, results[0], goal) }; return@launch }
            invalidate()
        }
    }

    /** Places starred in the trip planner on the phone. */
    private fun savedPlaces(): List<Place> = try {
        val a = org.json.JSONArray(CarHub.app(carContext).settings.raw("planSaved").ifBlank { "[]" })
        (0 until a.length()).map { i -> a.getJSONObject(i).let { o -> Place(o.optString("n"), o.optString("d"), o.getDouble("la"), o.getDouble("lo"), o.optString("c")) } }
    } catch (_: Exception) { emptyList() }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        val typing = query.trim().length >= 2
        if (results.isEmpty() && typing && !loading) list.setNoItemsMessage(tr("No places found"))
        // With nothing typed: home and the known chargers (from charging costs on the phone), then the starred places.
        val shown: List<Pair<Place, Int>> = if (typing) results.map { it to R.drawable.ic_car_route } else {
            val cfg = no.lionflow.app.model.ChargeLog.places.value
            val chargePlaces = (listOfNotNull(cfg.home?.let { it.copy(name = it.name.ifBlank { tr("Home") }) }) + cfg.known)
                .filter { it.lat != null && it.lon != null }
                .map { Place(it.name.ifBlank { tr("Known charger") }, it.address, it.lat!!, it.lon!!) to R.drawable.ic_car_charger }
            val starred = savedPlaces().filter { sp -> chargePlaces.none { (cp, _) -> no.lionflow.app.plan.Geo.km(cp.lat, cp.lon, sp.lat, sp.lon) < 0.1 } }
            chargePlaces + starred.map { it to R.drawable.ic_car_star }
        }
        if (!typing && shown.isEmpty()) list.setNoItemsMessage(tr("No starred places yet."))
        for ((p, ic) in shown.take(12)) {
            list.addItem(Row.Builder().setTitle(p.name.ifBlank { "—" }).apply { if (p.detail.isNotBlank()) addText(p.detail) }
                .setImage(carContext.icon(ic))
                .setOnClickListener { ui.safe("opening the trip") { go(carContext, ui, p, goal) } }.build())
        }
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {
                // The field itself is empty while and after speaking; that doesn't stop it or clear what was found.
                if (searchText.isBlank() && (stopListening != null || heard.isNotEmpty()) || searchText.isNotBlank() && searchText == heard) return
                hush(); heard = ""; search(searchText, false)
            }
            override fun onSearchSubmitted(searchText: String) { hush(); heard = ""; search(searchText, true) }
        }).setHeaderAction(Action.BACK).setSearchHint(if (stopListening != null) tr("Listening…") else heard.ifEmpty { tr("Where to?") }).setShowKeyboardByDefault(false)
            .setInitialSearchText(query)
        // Our own microphone button: listens in the language of the country the car is in.
        if (CarVoice.possible(carContext)) b.setActionStrip(androidx.car.app.model.ActionStrip.Builder().addAction(
            Action.Builder().setIcon(carContext.icon(R.drawable.ic_car_mic)).setOnClickListener { ui.safe("listening") { speak() } }.build()).build())
        return if (loading && results.isEmpty()) b.setLoading(true).build() else b.setItemList(list.build()).build()
    }
}
