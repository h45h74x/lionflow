package no.lionflow.wear

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.dialog.Alert
import androidx.wear.compose.material.dialog.Dialog
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/** What the phone sends back. Texts arrive already formatted in your language and units. */
data class CarState(
    val name: String, val battery: String, val range: String, val fuel: Boolean, val locked: Boolean?,
    val place: String, val today: String, val yesterday: String, val updated: String, val status: String, val cars: Int = 1,
    /** Parts the user turned off on the phone: distance, lock, flash, preheat, place. */
    val hide: Set<String> = emptySet(),
    /** More rows chosen on the phone (doors, odometer …): label to value, by id ("" from an older phone app). */
    val extras: List<Pair<String, String>> = emptyList(),
    val extraIds: List<String> = emptyList(),
    /** The order of the rows, chosen on the phone. */
    val order: List<String> = DEFAULT_ORDER,
)

/** The rows' order when the phone app is older and doesn't send one. */
val DEFAULT_ORDER = listOf("distance", "lock", "flash", "preheat", "place", "doors", "odometer", "outside", "service", "garage")

/** The garage door, when one is set up on the phone. [one]: a single Open / close button (ismartgate, Gogogate 2). */
data class GarageInfo(val state: String, val one: Boolean)

/**
 * Talks to LionFlow on the phone through the Wear OS Data Layer. Your Peugeot sign-in never leaves
 * the phone; Wear OS only connects apps with the same package and signing key.
 */
class WearVm(app: Application) : AndroidViewModel(app), MessageClient.OnMessageReceivedListener {
    val state = MutableStateFlow<CarState?>(null)
    val message = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)
    val noPhone = MutableStateFlow(false)
    val garage = MutableStateFlow<GarageInfo?>(null)
    private val messages = Wearable.getMessageClient(app)

    private val prefs = app.getSharedPreferences("lf_wear", android.content.Context.MODE_PRIVATE)

    init {
        if (prefs.contains("accent")) AccentState.value = Color(prefs.getLong("accent", 0xFFC6F36B))
        messages.addListener(this)
        refresh()
    }

    override fun onCleared() { messages.removeListener(this) }

    private suspend fun send(path: String, payload: String = ""): Boolean {
        val nodes = try { Wearable.getNodeClient(getApplication<Application>()).connectedNodes.await() } catch (_: Exception) { emptyList() }
        if (nodes.isEmpty()) { noPhone.value = true; return false }
        noPhone.value = false
        nodes.forEach { n -> try { messages.sendMessage(n.id, path, payload.toByteArray()).await() } catch (_: Exception) { } }
        return true
    }

    /** Counts the questions to the phone: a wait that ran out only ends the wait for its own question. */
    private var asks = 0

    fun refresh() = viewModelScope.launch {
        val ask = ++asks
        busy.value = true
        if (!send("/lionflow/status")) busy.value = false
        // If the phone doesn't answer (closed, or its answer was lost while the watch's screen was off), stop waiting
        // after a while, also when an earlier status is shown: otherwise the buttons would stay grey.
        delay(30_000)
        if (busy.value && ask == asks) { busy.value = false; if (state.value == null) noPhone.value = true }
    }

    /** Only offered when more than one car is registered on the phone. */
    fun nextCar() = viewModelScope.launch {
        val ask = ++asks
        busy.value = true
        message.value = null
        if (!send("/lionflow/cmd", "nextcar")) busy.value = false
        giveUp(ask)
    }

    fun command(cmd: String) = viewModelScope.launch {
        val ask = ++asks
        busy.value = true
        message.value = null
        if (!send("/lionflow/cmd", cmd)) busy.value = false
        giveUp(ask)
    }

    /**
     * The phone answers a command within about two minutes. If no last answer came by then (lost while the watch's
     * screen was off), stop waiting and read the car again, so the buttons don't stay grey.
     */
    private suspend fun giveUp(ask: Int) {
        delay(150_000)
        if (busy.value && ask == asks) { busy.value = false; refresh() }
    }

    override fun onMessageReceived(e: MessageEvent) {
        val j = try { JSONObject(String(e.data)) } catch (_: Exception) { return }
        when (e.path) {
            "/lionflow/status/reply" -> {
                busy.value = false
                garage.value = j.optJSONObject("garage")?.let { GarageInfo(it.optString("state"), it.optBoolean("one")) }
                if (j.has("accent")) j.optLong("accent").takeIf { it != 0L }?.let { a ->
                    AccentState.value = Color(a)
                    prefs.edit().putLong("accent", a).apply()
                }
                if (j.has("error")) { message.value = j.optString("error"); return }
                state.value = CarState(
                    j.optString("name"), j.optString("battery"), j.optString("range"), j.optBoolean("fuel"),
                    if (j.isNull("locked")) null else j.optBoolean("locked"),
                    j.optString("place"), j.optString("today"), j.optString("yesterday"), j.optString("updated"), j.optString("status"), j.optInt("cars", 1),
                    hide = j.optJSONArray("hide")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet(),
                    extras = j.optJSONArray("extras")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { it.optString("label") to it.optString("value") } } ?: emptyList(),
                    extraIds = j.optJSONArray("extras")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { it.optString("id") } } ?: emptyList(),
                    order = j.optJSONArray("order")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.takeIf { it.isNotEmpty() }?.let { o -> o + DEFAULT_ORDER.filter { it !in o } } ?: DEFAULT_ORDER,
                )
            }
            "/lionflow/cmd/reply" -> {
                message.value = j.optString("text")
                if (j.optBoolean("final", true)) { busy.value = false; viewModelScope.launch { delay(3000); refresh() } }
            }
        }
    }
}

@Composable
private fun GarageChip(g: GarageInfo, busy: Boolean, onClick: () -> Unit) {
    Chip(
        label = { Text(stringResource(R.string.garage_door)) },
        secondaryLabel = if (g.state.isNotBlank()) ({ Text(g.state) }) else null,
        onClick = onClick, enabled = !busy, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth(),
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { WearApp() } }
    }
}

/** The accent colour chosen on the phone (LionFlow's lime until the phone has said otherwise). */
private val AccentState = androidx.compose.runtime.mutableStateOf(Color(0xFFC6F36B))
private val Lime: Color get() = AccentState.value
private val Ink = Color(0xFF101114)

@Composable
fun WearApp(vm: WearVm = viewModel()) {
    val st by vm.state.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val noPhone by vm.noPhone.collectAsStateWithLifecycle()
    val garage by vm.garage.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf<String?>(null) }
    var garageMenu by remember { mutableStateOf(false) }
    val list = rememberScalingLazyListState()

    Scaffold(timeText = { TimeText() }, positionIndicator = { PositionIndicator(scalingLazyListState = list) }) {
        ScalingLazyColumn(Modifier.fillMaxWidth(), state = list, horizontalAlignment = Alignment.CenterHorizontally) {
            item { Text(st?.name ?: stringResource(R.string.app_name), color = Lime, fontWeight = FontWeight.Bold) }
            if ((st?.cars ?: 1) > 1) item { Chip(label = { Text("⇄ " + stringResource(R.string.switch_car)) }, onClick = { vm.nextCar() }, enabled = !busy, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth()) }
            val s = st
            if (s == null) {
                item {
                    Text(
                        if (noPhone) stringResource(R.string.no_phone) else msg ?: stringResource(R.string.loading),
                        textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                item { Chip(label = { Text(stringResource(R.string.refresh)) }, onClick = { vm.refresh() }, colors = ChipDefaults.secondaryChipColors()) }
            } else {
                // Battery % and range
                item {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(s.battery, fontSize = 40.sp, fontWeight = FontWeight.Bold)
                        Text("${stringResource(if (s.fuel) R.string.fuel else R.string.battery)} · ${s.range}", color = Color(0xFFB8BCC4))
                        if (s.status.isNotBlank()) Text(s.status, fontSize = 12.sp, color = Color(0xFF9A9EA6), textAlign = TextAlign.Center)
                    }
                }
                msg?.let { m -> item { Text(m, color = Lime, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 10.dp)) } }
                val locked = s.locked != false
                // The rows in the order chosen on the phone (Settings → Home screens → Watch).
                for (id in s.order) when (id) {
                    "distance" -> if ("distance" !in s.hide) item {
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(s.today, fontWeight = FontWeight.SemiBold); Text(stringResource(R.string.today), fontSize = 11.sp, color = Color(0xFF9A9EA6))
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(s.yesterday, fontWeight = FontWeight.SemiBold); Text(stringResource(R.string.yesterday), fontSize = 11.sp, color = Color(0xFF9A9EA6))
                            }
                        }
                    }
                    "lock" -> if ("lock" !in s.hide) item {
                        Chip(
                            label = { Text(stringResource(if (locked) R.string.unlock else R.string.lock), color = Ink, fontWeight = FontWeight.SemiBold) },
                            onClick = { confirm = if (locked) "unlock" else "lock" }, enabled = !busy,
                            colors = ChipDefaults.chipColors(backgroundColor = Lime), modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    "flash" -> if ("flash" !in s.hide) item { Chip(label = { Text(stringResource(R.string.flash)) }, onClick = { confirm = "lights" }, enabled = !busy, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth()) }
                    "preheat" -> if (!s.fuel && "preheat" !in s.hide) item { Chip(label = { Text(stringResource(R.string.preheat)) }, onClick = { confirm = "preheat" }, enabled = !busy, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth()) }
                    // Where the car is (address only)
                    "place" -> if ("place" !in s.hide) item {
                        Chip(
                            label = { Text(stringResource(R.string.find_car), fontSize = 11.sp) },
                            secondaryLabel = { Text(s.place.ifBlank { "—" }, maxLines = 3) },
                            onClick = {}, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    "garage" -> garage?.let { g -> item { GarageChip(g, busy) { garageMenu = true } } }
                    // More rows chosen on the phone (doors, odometer, outside temperature, next service). An older
                    // phone app sends them without ids: then they all come where the doors would be.
                    else -> s.extras.indices.filter { s.extraIds.getOrNull(it).orEmpty().let { x -> x == id || (x.isEmpty() && id == "doors") } }.forEach { i ->
                        val (label, value) = s.extras[i]
                        item {
                            Chip(
                                label = { Text(label, fontSize = 11.sp) },
                                secondaryLabel = { Text(value, maxLines = 2) },
                                onClick = {}, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                item { Text(stringResource(R.string.updated, s.updated), fontSize = 11.sp, color = Color(0xFF9A9EA6)) }
                item { Chip(label = { Text(stringResource(R.string.refresh)) }, onClick = { vm.refresh() }, colors = ChipDefaults.secondaryChipColors()) }
            }
            // The garage door (set up on the phone) also when the car can't be read; with the car, it is among its rows.
            if (st == null) garage?.let { g -> item { GarageChip(g, busy) { garageMenu = true } } }
            if (busy) item { Text(stringResource(R.string.sending), fontSize = 12.sp, color = Color(0xFF9A9EA6)) }
        }
    }

    Dialog(showDialog = confirm != null, onDismissRequest = { confirm = null }) {
        val c = confirm ?: "unlock"
        Alert(
            title = {
                Text(stringResource(when (c) { "unlock" -> R.string.confirm_unlock; "lock" -> R.string.confirm_lock; "lights" -> R.string.confirm_flash; else -> R.string.confirm_preheat }), textAlign = TextAlign.Center)
            },
            negativeButton = { Button(onClick = { confirm = null }, colors = ButtonDefaults.secondaryButtonColors()) { Text(stringResource(R.string.no)) } },
            positiveButton = { Button(onClick = { confirm = null; vm.command(c) }, colors = ButtonDefaults.buttonColors(backgroundColor = Lime)) { Text(stringResource(R.string.yes), color = Ink) } },
        )
    }

    // Open / close (or Open and Close) or Cancel: nothing moves before one is chosen.
    Dialog(showDialog = garageMenu, onDismissRequest = { garageMenu = false }) {
        val g = garage
        val now = g?.state?.takeIf { it.isNotBlank() }
        Alert(title = { Text(stringResource(R.string.garage_door), textAlign = TextAlign.Center) }, message = if (now != null) ({ Text(now, textAlign = TextAlign.Center) }) else null) {
            fun choose(cmd: String) { garageMenu = false; vm.command("garage:$cmd") }
            if (g?.one != false) item {
                Chip(label = { Text(stringResource(R.string.open_close), color = Ink, fontWeight = FontWeight.SemiBold) }, onClick = { choose("toggle") },
                    colors = ChipDefaults.chipColors(backgroundColor = Lime), modifier = Modifier.fillMaxWidth())
            } else {
                item { Chip(label = { Text(stringResource(R.string.open), color = Ink, fontWeight = FontWeight.SemiBold) }, onClick = { choose("open") }, colors = ChipDefaults.chipColors(backgroundColor = Lime), modifier = Modifier.fillMaxWidth()) }
                item { Chip(label = { Text(stringResource(R.string.close)) }, onClick = { choose("close") }, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth()) }
            }
            item { Chip(label = { Text(stringResource(R.string.cancel)) }, onClick = { garageMenu = false }, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth()) }
        }
    }
}
