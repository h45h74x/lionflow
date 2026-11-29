package no.lionflow.app.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import no.lionflow.app.plan.Planner
import no.lionflow.app.ui.fmtDistance
import no.lionflow.app.ui.l10n.tr
import kotlin.math.roundToInt

/**
 * The trip's choices in the car, as on the phone after a destination is picked: which route, a round trip, how low
 * the battery may get and what to charge to, and saving the trip.
 */
internal class TripOptionsScreen(ctx: CarContext, private val p: Planner) : Screen(ctx) {
    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // The plan changes when a choice is made: shown again once it has been worked out.
                var seen: Any? = null
                while (true) {
                    val key = listOf(p.plan, p.alts.map { it.plan }, p.altIndex, p.busy, p.roundTrip, p.minPct, p.targetPct)
                    if (key != seen) { if (seen != null) invalidate(); seen = key }
                    delay(400L)
                }
            }
        }
    }

    private fun dur(min: Double): String {
        val m = min.roundToInt()
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }

    override fun onGetTemplate(): Template {
        val s = CarHub.app(carContext).settings.value
        val list = ItemList.Builder()
        // The routes to choose from, when there is more than one.
        val alts = p.alts
        if (alts.size > 1) alts.forEachIndexed { i, a ->
            val pl = a.plan
            val info = if (pl == null) tr("Working it out…") else listOfNotNull(
                dur(pl.totalMin),
                pl.stops.count { it.kwh > 0.01 }.let { n -> if (n == 1) tr("1 stop") else tr("{0} stops").replace("{0}", "$n") },
                fmtDistance(a.route.totalKm, s),
                if (pl.ok) tr("arrive {0} %").replace("{0}", "${pl.arrivePct.roundToInt()}") else null,
            ).joinToString(" · ")
            list.addItem(Row.Builder().setTitle((if (i == p.altIndex) "✓ " else "") + tr("Route {0}").replace("{0}", "${i + 1}")).addText(info)
                .setOnClickListener { p.selectRoute(i); invalidate() }.build())
        }
        list.addItem(Row.Builder().setTitle(tr("Round trip")).addText(tr("Drive back to the start afterwards"))
            .setToggle(Toggle.Builder { on -> p.setRound(on) }.setChecked(p.roundTrip).build()).build())
        list.addItem(Row.Builder().setTitle(tr("Never below")).addText("${p.minPct} %").setBrowsable(true)
            .setOnClickListener { screenManager.push(PctChoice(carContext, tr("Never below"), listOf(10, 15, 20, 25, 30), p.minPct) { p.setMin(it) }) }.build())
        list.addItem(Row.Builder().setTitle(tr("Charge to")).addText("${p.targetPct} %").setBrowsable(true)
            .setOnClickListener { screenManager.push(PctChoice(carContext, tr("Charge to"), listOf(70, 80, 90, 100), p.targetPct) { p.setTarget(it) }) }.build())
        if (p.plan?.ok == true) list.addItem(Row.Builder().setTitle(tr("Save trip")).setBrowsable(true)
            .setOnClickListener { screenManager.push(SaveChoice(carContext, p)) }.build())
        val title = tr("Trip options") + (p.busy?.let { " · " + tr(it) } ?: "")
        return ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** A few levels to choose between. */
private class PctChoice(ctx: CarContext, private val title: String, private val values: List<Int>, private val now: Int, private val pick: (Int) -> Unit) : Screen(ctx) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        for (v in values) list.addItem(Row.Builder().setTitle((if (v == now) "✓ " else "") + "$v %").setOnClickListener { pick(v); screenManager.pop() }.build())
        return ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

/** Saving the trip, the same two ways as on the phone. */
private class SaveChoice(ctx: CarContext, private val p: Planner) : Screen(ctx) {
    private fun save(asPlanned: Boolean) {
        val ok = p.saveTrip(asPlanned)
        CarToast.makeText(carContext, tr(if (ok) "Trip saved" else "Couldn't save the trip"), CarToast.LENGTH_LONG).show()
        screenManager.pop()
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        list.addItem(Row.Builder().setTitle(tr("Exactly as planned now")).addText(tr("Opens at once with this route, these stops, times and battery %.")).setOnClickListener { save(true) }.build())
        list.addItem(Row.Builder().setTitle(tr("Plan again when opened")).addText(tr("Keeps the places. Opening it plans again from the car's position and battery % at that time.")).setOnClickListener { save(false) }.build())
        return ListTemplate.Builder().setTitle(tr("Save trip")).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}
