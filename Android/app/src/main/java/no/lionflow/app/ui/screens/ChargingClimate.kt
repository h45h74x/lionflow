package no.lionflow.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import no.lionflow.app.ui.l10n.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.lionflow.app.api.WeatherApi
import no.lionflow.app.data.AppSettings
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.LocalConfirm
import no.lionflow.app.ui.LocalPlatform
import no.lionflow.app.ui.ScreenColumn
import no.lionflow.app.ui.UiState
import no.lionflow.app.ui.components.Divider
import no.lionflow.app.ui.components.LfCard
import no.lionflow.app.ui.components.LfIcon
import no.lionflow.app.ui.components.LfIcons
import no.lionflow.app.ui.components.Pill
import no.lionflow.app.ui.components.PrimaryButton
import no.lionflow.app.ui.components.Ring
import no.lionflow.app.ui.components.ScreenHeader
import no.lionflow.app.ui.components.SecondaryButton
import no.lionflow.app.ui.fmtDistance
import no.lionflow.app.ui.fmtTemp
import no.lionflow.app.ui.theme.LocalLf
import no.lionflow.app.ui.theme.Type
import kotlinx.coroutines.launch
import no.lionflow.app.ui.components.ToggleRow
import no.lionflow.app.ui.components.Segmented
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ChargingScreen(vm: AppViewModel, ui: UiState, s: AppSettings, wide: Boolean) {
    val c = LocalLf.current
    val st = ui.status
    val confirm = LocalConfirm.current
    ScreenColumn(wide) {
        if (st?.energyType == "Fuel") {
            ScreenHeader(ui.vehicle?.let(vm::vehicleKind) ?: s.carName, "Battery")
            LfCard { Text("Charging controls are unavailable. Fuel level and range are on the Home screen.", style = Type.body, color = c.text2) }
            return@ScreenColumn
        }
        ScreenHeader(s.carName, "Battery")
        Box(Modifier.fillMaxWidth().height(230.dp), contentAlignment = Alignment.Center) {
            Ring(((st?.batteryPct ?: 0.0) / 100).toFloat(), c.meter, 210.dp)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(buildAnnotatedString {
                    append(st?.batteryPct?.let { "${it.toInt()}" } ?: "—")
                    withStyle(SpanStyle(color = c.muted, fontSize = 24.sp)) { append(" %") }
                }, style = Type.big.copy(fontSize = 54.sp), color = c.text)
                Text("≈ ${fmtDistance(st?.rangeKm, s)}", style = Type.small.copy(fontSize = 14.sp), color = c.muted)
            }
        }
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.okBg).border(1.dp, c.okLine, RoundedCornerShape(18.dp)).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            LfIcon(LfIcons.Bolt, c.accentInk, 20.dp)
            Text(chargingLine(st, s), style = Type.small.copy(fontSize = 14.sp), color = c.okText)
        }
        TimeToTarget(ui, s)
        LfCard {
            DetailRow("Charging power", no.lionflow.app.model.ChargePower.powerLabel(st) ?: if (st?.isCharging == true) "Calculating…" else "—")
            Divider()
            DetailRow("Range added per hour", st?.chargingRateKmh?.takeIf { it > 0 }?.let { "${fmtDistance(it, s)}/h" } ?: "—")
            Divider()
            DetailRow("Type", when (st?.chargingMode) { "Quick" -> "Fast (DC)"; "Slow" -> "AC"; else -> "—" })
            Divider()
            val sched = st?.let { no.lionflow.app.model.ChargePower.scheduledStart(it) }
            var pickStart by remember { mutableStateOf(false) }
            DetailRow("Scheduled start", sched?.let { no.lionflow.app.ui.l10n.TimeFmt.hm(it.first, it.second) } ?: "Not set",
                // The car waits for this time (like the timer button in the car); not while LionFlow's own charging times use it.
                action = if (vm.remoteReady && !s.chargeWindowOn && ui.commandInProgress == null) "Change" else null) { pickStart = true }
            if (pickStart) {
                val at = sched ?: ((st?.nextDelayedHour ?: 23) to (st?.nextDelayedMinute ?: 0))
                ClockDialog("Scheduled start", at.first * 60 + at.second, onClose = { pickStart = false },
                    extra = if (sched != null) "Turn off" to {
                        pickStart = false
                        confirm(if (st?.plugged == true) "Turn off scheduled start? Charging starts now." else "Turn off scheduled start?") { vm.clearScheduledStart() }
                    } else null) { m ->
                    pickStart = false
                    val t = no.lionflow.app.ui.l10n.TimeFmt.hm(m / 60, m % 60)
                    if (st?.isCharging == true) confirm(no.lionflow.app.ui.l10n.L10n.tr("Charging pauses until {0}. Set the scheduled start?").replace("{0}", t)) { vm.setScheduledStart(m / 60, m % 60) }
                    else vm.setScheduledStart(m / 60, m % 60)
                }
            }
            Divider()
            DetailRow("Battery health", st?.batteryHealthPct?.let { "${it.toInt()} %" } ?: "—")
            EstimatedHealth(s, st)
        }
        if (vm.remoteReady) PrimaryButton(
            text = when {
                ui.commandInProgress?.contains("harg") == true -> "Sending…"
                st?.isCharging == true -> "Stop charging"
                else -> "Charge now"
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = st?.plugged == true && ui.commandInProgress == null,
        ) {
            val start = st?.isCharging != true
            confirm(if (start) "Start charging now" else "Stop charging") { vm.charging(start) }
        }
        Text(
            "Charging power is worked out by LionFlow (the car only reports range per hour): measured from the energy added between two car reports, or estimated from the time left until then. Scheduled start time is set in the car or in the MyPeugeot app; “Stop charging” works by turning the scheduled start on (the car then waits for that time). “Turn off” beside it lets the car charge as soon as it is plugged in again.",
            style = Type.tiny, color = c.muted,
        )
        if (vm.remoteReady) ChargeLimitCard(vm, ui, s) else RemoteSetupHint(vm)
        ChargeLogSection(ui, s)
    }
}

/**
 * Battery health estimated from the phone's own charging log, shown under the car's official figure.
 * Only for cars that report the energy in the battery and whose size when new is known (set in Settings or reported).
 */
@Composable
fun EstimatedHealth(s: AppSettings, st: no.lionflow.app.model.VehicleStatus?, compact: Boolean = false) {
    val c = LocalLf.current
    if (st == null || st.residualKwh == null) return
    val sessions by no.lionflow.app.model.ChargeLog.sessions.collectAsState()
    val newKwh = s.batteryKwh.takeIf { it > 0 } ?: st.capacityKwh
    val reset by no.lionflow.app.model.ChargeLog.healthReset.collectAsState()
    val est = remember(sessions, newKwh, reset) {
        no.lionflow.app.model.ChargeSession.healthEstimate(no.lionflow.app.model.ChargeLog.healthSessions(newKwh), newKwh)
    }
    val value = est?.let { "≈ ${it.first.toInt()} %" }
    if (compact) {
        if (value != null) Text("Estimated: $value", style = Type.tiny, color = c.muted)
        return
    }
    Divider()
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Estimated battery health based on charging sessions", style = Type.small.copy(fontSize = 14.sp), color = c.muted, modifier = Modifier.weight(1f))
            Text(value ?: "—", style = Type.label, color = c.text)
        }
        Text(
            if (est != null) "(not an official number) · from ${est.second} sessions"
            else "(not an official number) · needs 3 charging sessions of 15 % or more",
            style = Type.tiny, color = c.muted,
        )
        // Start over, e.g. after sessions counted with a wrong battery size.
        if (est != null) Text("Start the estimate over", style = Type.tiny, color = c.accentInk,
            modifier = Modifier.clickable { no.lionflow.app.model.ChargeLog.resetHealth() }.padding(vertical = 4.dp))
    }
}

@Composable
private fun DetailRow(label: String, value: String, action: String? = null, onAction: () -> Unit = {}) {
    val c = LocalLf.current
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.small.copy(fontSize = 14.sp), color = c.muted, modifier = Modifier.weight(1f))
        Text(value, style = Type.label, color = c.text)
        if (action != null) Text(action, style = Type.label, color = c.accentInk,
            modifier = Modifier.padding(start = 14.dp).clickable(onClick = onAction).padding(vertical = 6.dp))
    }
}

@Composable
fun ClimateScreen(vm: AppViewModel, ui: UiState, s: AppSettings, wide: Boolean) {
    val c = LocalLf.current
    val st = ui.status
    val confirm = LocalConfirm.current
    val platform = LocalPlatform.current
    ScreenColumn(wide) {
        ScreenHeader("Outside ${fmtTemp(st?.outsideTempC ?: ui.weather?.tempC, s)}", "Climate")
        LfCard(padding = PaddingValues(20.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LfIcon(LfIcons.Fan, if (st?.preconditioningOn == true) c.orangeInk else c.muted, 40.dp)
                Text(if (st?.preconditioningOn == true) "Pre-heating is on" else "Pre-heating is off", style = Type.stat, color = c.text)
                if (vm.remoteReady) PrimaryButton(
                    text = when {
                        ui.commandInProgress?.contains("heating") == true -> "Sending…"
                        st?.preconditioningOn == true -> "Stop pre-heating"
                        else -> "Start pre-heating now"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = c.orange,
                    enabled = st != null && ui.commandInProgress == null,
                ) {
                    val on = st?.preconditioningOn != true
                    confirm(if (on) "Start pre-heating" else "Stop pre-heating") { vm.preconditioning(on) }
                }
                Text("Heats or cools the cabin for a limited time (about 10–30 minutes, depending on the car). Uses grid power when plugged in.", style = Type.tiny, color = c.muted)
            }
        }

        if (vm.remoteReady && st?.energyType != "Fuel") CampModeCard(vm, st?.batteryPct)
        if (vm.remoteReady) PreheatSchedules(vm, ui) else RemoteSetupHint(vm)

        // Weather where you are
        LfCard {
            val w = ui.weather
            if (w == null) {
                Text("Weather here", style = Type.label, color = c.text)
                Text("Allow location to see the weather and forecast where you are.", style = Type.small, color = c.muted)
                SecondaryButton("Allow location") { platform.requestLocation() }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WeatherIcon(WeatherApi.kind(w.symbol), 30)
                    Column {
                        Text("${fmtTemp(w.tempC, s)} · ${WeatherApi.describe(w.symbol)}", style = Type.stat, color = c.text)
                        Text("Your location · feels like ${fmtTemp(w.feelsLikeC, s)} · wind ${Math.round(w.windMs)} m/s", style = Type.tiny, color = c.muted)
                    }
                }
                Row(Modifier.fillMaxWidth()) {
                    val fmt = SimpleDateFormat(no.lionflow.app.ui.l10n.TimeFmt.pattern("HH:mm"), no.lionflow.app.ui.l10n.L10n.locale)
                    for (h in w.hours.take(6)) {
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(fmt.format(Date(h.timeMillis)), style = Type.tiny.copy(fontSize = 11.sp), color = c.muted)
                            WeatherIcon(WeatherApi.kind(h.symbol), 18)
                            Text(fmtTemp(h.tempC, s, unit = false), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                        }
                    }
                }
                w.tomorrowMorningC?.let { t ->
                    Text(
                        "Tomorrow 07:00: ${fmtTemp(t, s)}" + if (t < 0) " — pre-heating recommended" else "",
                        style = Type.tiny, color = c.muted,
                    )
                }
                Text("Weather data: MET Norway", style = Type.tiny.copy(fontSize = 11.sp), color = c.muted,
                    modifier = Modifier.clickable { platform.openUrl("https://www.met.no/en/free-meteorological-data") })
            }
        }
    }
}

@Composable
fun WeatherIcon(kind: String, size: Int) {
    val c = LocalLf.current
    when (kind) {
        "sun" -> LfIcon(LfIcons.Sun, c.orangeInk, size.dp)
        "snow" -> LfIcon(LfIcons.Snow, c.blueInk, size.dp)
        "rain" -> LfIcon(LfIcons.Rain, c.blueInk, size.dp)
        else -> LfIcon(LfIcons.Cloud, c.muted, size.dp)
    }
}

private fun daysLabel(days: List<String>): String {
    val all = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    val set = days.toSet()
    return when {
        set.containsAll(all) -> "Every day"
        set == setOf("Mon", "Tue", "Wed", "Thu", "Fri") -> "Weekdays"
        set == setOf("Sat", "Sun") -> "Weekends"
        set.isEmpty() -> "Once"
        // Each day on its own: a list joined with commas isn't found as one text in the translations.
        else -> all.filter { it in set }.joinToString(", ") { no.lionflow.app.ui.l10n.L10n.tr(it) }
    }
}

/** Shown where remote buttons would be when remote control isn't set up (nothing if the car can't do it). */
@Composable
fun RemoteSetupHint(vm: AppViewModel) {
    if (!vm.remotePossible) return
    val c = LocalLf.current
    Text("Remote control isn't set up — tap to enable", style = Type.small.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = c.accentInk,
        modifier = Modifier.clickable { vm.openRemoteSetup() }.padding(vertical = 4.dp))
    NeedsPackHint(electric = true)
}


/** When the battery reaches the charge target (the limit if one is set, otherwise 80 %), with a button to set a phone alarm for it. */
@Composable
private fun TimeToTarget(ui: UiState, s: AppSettings) {
    val c = LocalLf.current
    val platform = LocalPlatform.current
    val st = ui.status ?: return
    if (!st.isCharging) return
    val soc = st.batteryPct ?: return
    val rem = st.remainingMinutes ?: return
    val target = if (s.chargeLimitOn) s.chargeLimitPct else 80
    if (soc >= target) {
        LfCard { Text("Already past $target %", style = Type.body, color = c.text2) }
        return
    }
    // AC charging is steady, so the time to the target is the car's time to 100 % scaled by how much of the climb is left.
    val minutes = rem * (target - soc) / (100 - soc).coerceAtLeast(1.0)
    val now = System.currentTimeMillis()
    val base = st.updatedAtMillis?.takeIf { now - it < 30 * 60_000L } ?: now
    val at = maxOf(base + (minutes * 60_000).toLong(), now + 60_000L)
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = at }
    val h = cal.get(java.util.Calendar.HOUR_OF_DAY); val m = cal.get(java.util.Calendar.MINUTE)
    val clock = no.lionflow.app.ui.l10n.TimeFmt.hm(h, m)
    val left = ((at - now) / 60_000L).toInt()
    LfCard {
        Text("Reaches $target % at $clock", style = Type.label.copy(fontSize = 18.sp), color = c.text)
        Text("In " + (if (left >= 60) "${left / 60} h ${left % 60} min" else "$left min"), style = Type.small, color = c.muted)
        Spacer(Modifier.height(10.dp))
        SecondaryButton("Set alarm for $clock", Modifier.fillMaxWidth()) { platform.setAlarm(h, m, "LionFlow: car at $target %") }
        Text("Worked out from the car's time to 100 %. Handy if the automatic stop doesn't work for you: stop charging yourself when the alarm rings.", style = Type.tiny, color = c.muted, modifier = Modifier.padding(top = 8.dp))
    }
}

/** A camp mode choice as a drop-down menu, like "Stop at battery level". */
@Composable
private fun CampPick(label: String, value: String, options: List<Pair<String, () -> Unit>>) {
    val c = LocalLf.current
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable(role = androidx.compose.ui.semantics.Role.Button) { open = true }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = Type.label, color = c.text, modifier = Modifier.weight(1f))
            Text("$value ▾", style = Type.label, color = c.accentInk, modifier = Modifier.padding(start = 12.dp))
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (text, pick) ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(text, style = Type.body, color = c.text) },
                    onClick = { open = false; pick() },
                )
            }
        }
    }
}

/** Camp mode: LionFlow keeps starting pre-heating again so the cabin stays warm or cool for hours. */
@Composable
private fun CampModeCard(vm: AppViewModel, batteryPct: Double?) {
    val c = LocalLf.current
    val confirm = LocalConfirm.current
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as no.lionflow.app.LionFlowApp
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var on by remember { mutableStateOf(no.lionflow.app.work.CampMode.isOn(app)) }
    var min by remember { mutableStateOf(no.lionflow.app.work.CampMode.minPct(app)) }
    LfCard(padding = PaddingValues(vertical = 6.dp)) {
        ToggleRow(
            "Camp mode",
            if (on) "On: pre-heating is started again until the battery reaches $min % or the car is driven"
            else "Keeps the cabin warm or cool for hours while parked, for example to sleep or wait in the car",
            on, showDivider = true,
        ) { want ->
            if (want) confirm("Start camp mode") {
                no.lionflow.app.work.CampMode.start(app); on = true
            } else vm.forShownCar {     // no question, but the same check: stop() acts on the stored car
                scope.launch {
                    on = false
                    no.lionflow.app.work.CampMode.stop(app, "turned off", stopClimate = true)
                }
            }()
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // A drop-down menu, like the ones in Settings.
            var pick by remember { mutableStateOf(false) }
            Box {
                Row(
                    Modifier.fillMaxWidth().clickable(role = androidx.compose.ui.semantics.Role.Button) { pick = true }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Stop at battery level", style = Type.label, color = c.text, modifier = Modifier.weight(1f))
                    Text("$min % ▾", style = Type.label, color = c.accentInk, modifier = Modifier.padding(start = 12.dp))
                }
                androidx.compose.material3.DropdownMenu(expanded = pick, onDismissRequest = { pick = false }) {
                    listOf(15, 20, 30, 40, 50, 60, 70, 80).forEach { pct ->
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text("$pct %", style = Type.body, color = c.text) },
                            onClick = { pick = false; min = pct; no.lionflow.app.work.CampMode.setMinPct(app, min) },
                        )
                    }
                }
            }
            var pause by remember { mutableStateOf(no.lionflow.app.work.CampMode.pauseMin(app)) }
            CampPick("Pause between rounds", if (pause == 0) "None" else "$pause min",
                listOf(0, 10, 15, 20, 30, 45, 60).map { m -> (if (m == 0) "None" else "$m min") to { pause = m; no.lionflow.app.work.CampMode.setPauseMin(app, m) } })
            var endHour by remember { mutableStateOf(no.lionflow.app.work.CampMode.endHour(app)) }
            CampPick("End at", if (endHour < 0) "No end time" else "%02d:00".format(endHour),
                (listOf(-1) + (4..11)).map { h -> (if (h < 0) "No end time" else "%02d:00".format(h)) to { endHour = h; no.lionflow.app.work.CampMode.setEndHour(app, h) } })
            var endTemp by remember { mutableStateOf(no.lionflow.app.work.CampMode.endTemp(app)) }
            CampPick("End when it is this warm outside", endTemp?.let { "$it °C" } ?: "Off",
                (listOf<Int?>(null) + listOf(0, 5, 10, 15, 20)).map { t -> (t?.let { "$it °C" } ?: "Off") to { endTemp = t; no.lionflow.app.work.CampMode.setEndTemp(app, t) } })
            Text("A pause uses less battery: LionFlow waits that long after the car stops pre-heating before starting it again. The outside temperature is the one the car reports.", style = Type.tiny, color = c.muted)
            Text("LionFlow checks the car every few minutes and starts pre-heating again when it stops. The phone needs internet, and Android must let LionFlow run in the background. There can be short pauses between rounds.", style = Type.tiny, color = c.muted)
            Text("You get a notification every hour while camp mode is on.", style = Type.tiny, color = c.muted)
            if (batteryPct != null && batteryPct <= min) Text("The battery is already at or below this level.", style = Type.tiny, color = c.orangeInk)
        }
    }
}
