package no.lionflow.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import no.lionflow.app.ui.l10n.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import no.lionflow.app.model.Program
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.LocalConfirm
import no.lionflow.app.ui.UiState
import no.lionflow.app.ui.components.Divider
import no.lionflow.app.ui.components.LfCard
import no.lionflow.app.ui.components.Toggle
import no.lionflow.app.ui.components.ToggleRow
import no.lionflow.app.ui.theme.LocalLf
import no.lionflow.app.ui.theme.Type
import java.util.Locale

private val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

private fun daysText(days: List<String>): String = when {
    days.size == 7 -> "Every day"
    days.toSet() == DAYS.take(5).toSet() -> "Monday to Friday"
    days.toSet() == setOf("Sat", "Sun") -> "Weekends"
    days.isEmpty() -> "No days"
    // Each day on its own: a list joined with commas isn't found as one text in the translations.
    else -> DAYS.filter { it in days }.joinToString(", ") { no.lionflow.app.ui.l10n.L10n.tr(it) }
}

/** Pre-heating schedules, stored in the car's 4 program slots (they run even if the phone is off). */
@Composable
fun PreheatSchedules(vm: AppViewModel, ui: UiState) {
    val c = LocalLf.current
    val confirm = LocalConfirm.current
    val st = ui.status
    val programs = vm.userPrograms(st).sortedBy { it.slot }
    val skipped = vm.smartOffSlots()
    var editing by remember { mutableStateOf<Program?>(null) }
    val busy = ui.commandInProgress != null

    fun save(list: List<Program>, label: String) = confirm(label) { vm.savePrograms(list) }

    LfCard(padding = PaddingValues(0.dp)) {
        Text("Pre-heating schedules", style = Type.label, color = c.text, modifier = Modifier.padding(start = 18.dp, top = 16.dp, end = 18.dp))
        Text(
            if (vm.programsPending() && ui.commandInProgress == null) "Sent to the car. Peugeot's status can take a while to show the change."
            else "The car heats or cools the cabin so it is ready at the time you set.",
            style = Type.tiny, color = c.muted, modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 6.dp))
        if (programs.isEmpty()) {
            Text("No schedules yet.", style = Type.small, color = c.muted, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp))
        }
        for (p in programs) {
            Divider()
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !busy) { editing = p }.padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Ready at " + no.lionflow.app.ui.l10n.TimeFmt.hm(p.hour, p.minute), style = Type.stat, color = if (p.enabled) c.text else c.muted)
                    Text(daysText(p.days), style = Type.small, color = c.muted)
                    if (p.slot in skipped) {
                        val w = vm.smartWhy(p.slot)
                        val reason = when {
                            w == null -> ""
                            w.notPlugged -> " · " + no.lionflow.app.ui.l10n.L10n.tr("not plugged in")
                            else -> " · " + no.lionflow.app.ui.l10n.L10n.tr("forecast {0}").replace("{0}", "${w.temp}°C")
                        }
                        val past = w != null && w.at < System.currentTimeMillis()
                        androidx.compose.material3.Text(
                            no.lionflow.app.ui.l10n.L10n.tr(if (past) "Skipped last time" else "Skipped by Smart schedule") + reason,
                            style = Type.tiny, color = c.orangeInk)
                        if (past || w == null) Text("Checked again about an hour before the next one", style = Type.tiny, color = c.muted)
                    }
                }
                Toggle(p.enabled, "Schedule on") { on ->
                    if (!busy) save(programs.map { if (it.slot == p.slot) it.copy(enabled = on) else it }, if (on) "Turn schedule on" else "Turn schedule off")
                }
            }
        }
        Divider()
        if (programs.size < 4) {
            Text(
                "+ Add schedule", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = if (st == null || busy) c.muted else c.accentInk,
                modifier = Modifier.fillMaxWidth().clickable(enabled = st != null && !busy) {
                    val slot = (1..4).first { s -> programs.none { it.slot == s } }
                    editing = Program(slot, DAYS.take(5), 7, 0, true)
                }.padding(horizontal = 18.dp, vertical = 14.dp),
            )
        } else {
            Text("The car has room for 4 schedules.", style = Type.tiny, color = c.muted, modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp))
        }
    }

    SmartScheduleCard(vm, ui)

    editing?.let { p ->
        val isNew = programs.none { it.slot == p.slot }
        ScheduleEditor(p, isNew,
            onSave = { np -> editing = null; save(programs.filter { it.slot != np.slot } + np, if (isNew) "Add schedule" else "Save schedule") },
            onDelete = { editing = null; save(programs.filter { it.slot != p.slot }, "Delete schedule") },
            onClose = { editing = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleEditor(p: Program, isNew: Boolean, onSave: (Program) -> Unit, onDelete: () -> Unit, onClose: () -> Unit) {
    val c = LocalLf.current
    val time = rememberTimePickerState(initialHour = p.hour.coerceIn(0, 23), initialMinute = p.minute.coerceIn(0, 59), is24Hour = no.lionflow.app.ui.l10n.TimeFmt.use24)
    var days by remember { mutableStateOf(p.days.toSet()) }
    AlertDialog(
        onDismissRequest = onClose, containerColor = c.card,
        title = { Text(if (isNew) "New schedule" else "Edit schedule", color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Ready at", style = Type.small, color = c.muted)
                TimeInput(state = time, colors = TimePickerDefaults.colors(
                    timeSelectorSelectedContainerColor = c.raised, timeSelectorUnselectedContainerColor = c.raised,
                    timeSelectorSelectedContentColor = c.text, timeSelectorUnselectedContentColor = c.text,
                ))
                Text("Days", style = Type.small, color = c.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    DAYS.forEach { d ->
                        val on = d in days
                        Box(
                            Modifier.size(36.dp).clip(CircleShape)
                                .background(if (on) c.accent else c.raised)
                                .border(1.dp, if (on) c.accent else c.line, CircleShape)
                                .clickable { days = if (on) days - d else days + d },
                            contentAlignment = Alignment.Center,
                        ) { Text(d.take(2), style = Type.tiny.copy(fontWeight = FontWeight.SemiBold), color = if (on) c.onAccent else c.text) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    listOf("Weekdays" to DAYS.take(5), "Weekends" to listOf("Sat", "Sun"), "Every day" to DAYS).forEach { (label, set) ->
                        Text(label, style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk, modifier = Modifier.clickable { days = set.toSet() })
                    }
                }
                Text("The car heats or cools the cabin so it is ready at this time. It starts about 45 minutes before when plugged in (about 20 when not) and keeps going about 10 minutes after. The car decides this, apps can't change it.", style = Type.tiny, color = c.muted)
            }
        },
        confirmButton = {
            TextButton(enabled = days.isNotEmpty(), onClick = {
                onSave(p.copy(hour = time.hour, minute = time.minute, days = DAYS.filter { it in days }, enabled = true))
            }) { Text("Save", color = if (days.isEmpty()) c.muted else c.accentInk) }
        },
        dismissButton = {
            Row {
                if (!isNew) TextButton(onClick = onDelete) { Text("Delete", color = c.danger) }
                TextButton(onClick = onClose) { Text("Cancel", color = c.muted) }
            }
        },
    )
}

@Composable
private fun SmartLimit(label: String, active: Boolean, value: Int, s: no.lionflow.app.data.AppSettings, onActive: (Boolean) -> Unit, onValue: (Int) -> Unit) {
    val c = LocalLf.current
    ToggleRow(label, null, active, showDivider = false) { onActive(it) }
    if (active) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Text("−", style = Type.stat, color = c.accentInk, modifier = Modifier.clickable { onValue(value - 1) }.padding(horizontal = 24.dp, vertical = 8.dp))
        Text(no.lionflow.app.ui.fmtTemp(value.toDouble(), s), style = Type.stat, color = c.text)
        Text("+", style = Type.stat, color = c.accentInk, modifier = Modifier.clickable { onValue(value + 1) }.padding(horizontal = 24.dp, vertical = 8.dp))
    }
}

/** Only pre-heat when it is colder and/or warmer than set temperatures, checked about an hour before the time. */
@Composable
private fun SmartScheduleCard(vm: AppViewModel, ui: UiState) {
    val c = LocalLf.current
    val s by vm.settings.state.collectAsState()
    val on = s.smartMode.isNotEmpty()
    val coldOn = s.smartMode == "below" || s.smartMode == "both"
    val warmOn = s.smartMode == "above" || s.smartMode == "both"
    fun modeOf(cold: Boolean, warm: Boolean) = when { cold && warm -> "both"; cold -> "below"; warm -> "above"; else -> "any" }
    LfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Smart schedule", style = Type.label, color = c.text)
                Text("Your pre-heat schedules only run when the temperature fits. About an hour before one is due, LionFlow checks the forecast and keeps it on, or switches it off for that time.", style = Type.tiny, color = c.muted)
            }
            Toggle(on, "Smart schedule") { v -> vm.setSmart(if (v) "below" else "") }
        }
        if (on) {
            // Each limit on its own, so "colder than 10 or warmer than 23" works. They never cross.
            SmartLimit("Run if colder than", coldOn, s.smartCold, s, { vm.setSmart(modeOf(it, warmOn)) }) { v ->
                val cold = v.coerceIn(-30, 40)
                vm.setSmart(s.smartMode, cold, if (warmOn) maxOf(s.smartWarm, cold + 1) else s.smartWarm)
            }
            SmartLimit("Run if warmer than", warmOn, s.smartWarm, s, { vm.setSmart(modeOf(coldOn, it)) }) { v ->
                val warm = v.coerceIn(-30, 40)
                vm.setSmart(s.smartMode, if (coldOn) minOf(s.smartCold, warm - 1) else s.smartCold, warm)
            }
            val cold = no.lionflow.app.ui.fmtTemp(s.smartCold.toDouble(), s)
            val warm = no.lionflow.app.ui.fmtTemp(s.smartWarm.toDouble(), s)
            when {
                coldOn && warmOn -> Text("Schedules run when the forecast is colder than $cold or warmer than $warm, and are skipped in between.", style = Type.small, color = c.text2)
                coldOn -> Text("Schedules run when the forecast is colder than $cold, and are skipped when it is $cold or warmer.", style = Type.small, color = c.text2)
                warmOn -> Text("Schedules run when the forecast is warmer than $warm, and are skipped when it is $warm or colder.", style = Type.small, color = c.text2)
            }
            ToggleRow("Only if plugged in", "Skip the pre-heat when the car isn't connected to a charger, so it doesn't use the battery.", s.smartPlugged, showDivider = false) { vm.setSmartPlugged(it) }
            Text("Needs remote control and a little 12 V battery: the car is woken for each change. It uses the forecast, so it can be a few degrees off.", style = Type.tiny, color = c.muted)
        }
    }
}
