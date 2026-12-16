package no.lionflow.app.car

import android.graphics.Canvas
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import no.lionflow.app.R
import no.lionflow.app.car.ui.GarageModel
import no.lionflow.app.car.ui.GaragePaint
import no.lionflow.app.car.ui.Hit
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.Tone
import no.lionflow.app.door.DoorSlot
import no.lionflow.app.door.DoorState
import no.lionflow.app.door.GarageDoor
import no.lionflow.app.ui.l10n.tr

/** Sends the command to [door] ([open] null: the opener's one button), says how it went, and goes back to where the button was. */
private fun Screen.garage(door: DoorSlot, open: Boolean?) {
    val ctx = carContext
    val say: (String) -> Unit = { msg -> try { CarToast.makeText(ctx, tr(msg), CarToast.LENGTH_LONG).show() } catch (_: Exception) {} }
    if (open == null) door.toggleThen(say) else door.sendThen(open, say)
    try { screenManager.pop() } catch (_: Exception) {}
}

private fun garageStatus(door: DoorSlot): Pair<String, Int> {
    val st = door.state.value
    val text = GarageDoor.label(st).ifEmpty { GarageDoor.kindName(door.config.value?.kind) }
    return tr(text) to if (st == DoorState.OPEN) Tone.WARN else Tone.MUTED
}

/** The door to ask about straight away: the only one set up, or null when there are two to choose from. */
private fun onlyDoor(): DoorSlot? {
    val set = GarageDoor.configuredDoors()
    return if (set.size > 1) null else set.firstOrNull() ?: GarageDoor
}

/**
 * The question after the garage button: open, close or cancel (open / close or cancel for one-button openers).
 * Nothing moves before one is chosen. With two doors set up, it first asks which (each by its name), unless
 * [door] says which (the start screen's button for that door).
 */
internal class GarageScreen(ctx: CarContext, ui: CarUi, door: DoorSlot? = null) : DrawnScreen(ctx, ui) {
    private var door: DoorSlot? = door ?: onlyDoor()

    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(GarageDoor.state, GarageDoor.config, GarageDoor.second.state, GarageDoor.second.config) { _, _, _, _ -> Unit }.collect { redraw() }
            }
        }
    }

    override fun shown() { (door?.let { listOf(it) } ?: GarageDoor.configuredDoors()).forEach { it.refreshSoon() } }

    override fun buttons(): List<Btn> = emptyList()

    override fun draw(c: Canvas, k: Kit, pressed: String?, hits: MutableList<Hit>) {
        val cancel = GarageModel.Choice("cancel", tr("Cancel"), R.drawable.ic_car_close)
        val d = door
        if (d == null) {
            // Two doors: which one?
            val choices = GarageDoor.configuredDoors().map { GarageModel.Choice("door${it.number}", it.title(), R.drawable.ic_car_garage) } + cancel
            GaragePaint.draw(c, k, GarageModel(tr("Garage door"), "", Tone.MUTED, choices), pressed, hits)
            return
        }
        val (status, tone) = garageStatus(d)
        val open = d.state.value == DoorState.OPEN
        // ismartgate and Gogogate 2: one button, like their remote.
        val choices = if (d.oneButton) listOf(GarageModel.Choice("toggle", tr("Open / close"), R.drawable.ic_car_garage, main = true), cancel)
        else listOf(GarageModel.Choice("open", tr("Open"), main = !open), GarageModel.Choice("close", tr("Close"), main = open), cancel)
        GaragePaint.draw(c, k, GarageModel(d.title(), status, tone, choices), pressed, hits)
    }

    override fun tapped(key: String) {
        val d = door
        when (key) {
            "door1" -> { door = GarageDoor; GarageDoor.refreshSoon(); redraw() }
            "door2" -> { door = GarageDoor.second; GarageDoor.second.refreshSoon(); redraw() }
            "toggle" -> if (d != null) garage(d, null)
            "open" -> if (d != null) garage(d, true)
            "close" -> if (d != null) garage(d, false)
            "cancel" -> goBack()
        }
    }
}

/**
 * The same question as a plain list, for cars whose screen can't be touched. [door] null: the only door set up, or,
 * with two, a list to choose from first.
 */
internal class GarageListScreen(ctx: CarContext, door: DoorSlot? = null) : Screen(ctx) {
    private var door: DoorSlot? = door ?: onlyDoor()

    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { combine(GarageDoor.state, GarageDoor.second.state) { _, _ -> Unit }.collect { invalidate() } }
        }
        (this.door?.let { listOf(it) } ?: GarageDoor.configuredDoors()).forEach { it.refreshSoon() }
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        val d = door
        if (d == null) {
            // Two doors: which one?
            GarageDoor.configuredDoors().forEach { one ->
                val status = garageStatus(one).first
                list.addItem(Row.Builder().setTitle(one.title()).apply { if (status.isNotBlank()) addText(status) }
                    .setImage(carContext.icon(R.drawable.ic_car_garage)).setOnClickListener { door = one; one.refreshSoon(); invalidate() }.build())
            }
            list.addItem(Row.Builder().setTitle(tr("Cancel")).setImage(carContext.icon(R.drawable.ic_car_close)).setOnClickListener { screenManager.pop() }.build())
            return ListTemplate.Builder().setTitle(tr("Garage door")).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
        }
        if (d.oneButton) {
            list.addItem(Row.Builder().setTitle(tr("Open / close")).setImage(carContext.icon(R.drawable.ic_car_garage)).setOnClickListener { garage(d, null) }.build())
        } else {
            list.addItem(Row.Builder().setTitle(tr("Open")).setImage(carContext.icon(R.drawable.ic_car_garage)).setOnClickListener { garage(d, true) }.build())
            list.addItem(Row.Builder().setTitle(tr("Close")).setImage(carContext.icon(R.drawable.ic_car_garage)).setOnClickListener { garage(d, false) }.build())
        }
        list.addItem(Row.Builder().setTitle(tr("Cancel")).setImage(carContext.icon(R.drawable.ic_car_close)).setOnClickListener { screenManager.pop() }.build())
        val status = garageStatus(d).first
        return ListTemplate.Builder().setTitle(d.title() + if (status.isNotBlank()) " · $status" else "")
            .setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}
