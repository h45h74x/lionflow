package no.lionflow.app.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import no.lionflow.app.route.RouteService
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.EMPTY_EXPORT
import no.lionflow.app.ui.ImportFile
import no.lionflow.app.ui.ScreenColumn
import no.lionflow.app.ui.components.PrimaryButton
import no.lionflow.app.ui.components.SecondaryButton
import no.lionflow.app.ui.l10n.Text
import no.lionflow.app.ui.l10n.tr
import no.lionflow.app.ui.theme.LocalLf
import no.lionflow.app.ui.theme.Type

private val featureLabels = mapOf(
    BtFeature.Trips to "Trips", BtFeature.OdometerFuel to "Odometer & fuel", BtFeature.ParkedPosition to "Parked position",
    BtFeature.ServiceDue to "Service due", BtFeature.CarAlerts to "Car alerts",
)

/** Paired devices as (name, address). Empty without the Bluetooth permission. */
@SuppressLint("MissingPermission")
private fun pairedDevices(ctx: android.content.Context): List<Pair<String, String>> =
    if (!RouteService.hasBluetooth(ctx)) emptyList() else try {
        (ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: BluetoothAdapter.getDefaultAdapter())
            ?.bondedDevices.orEmpty().map { (it.name ?: it.address) to it.address }.sortedBy { it.first }
    } catch (_: SecurityException) { emptyList() }

@Composable
fun AddCarScreen(vm: AppViewModel, onDone: () -> Unit) {
    val c = LocalLf.current
    val ctx = LocalContext.current
    var s by remember { mutableStateOf(AddCarState(connection = vm.newCarConnection)) }
    var tick by remember { mutableIntStateOf(0) } // bumps after the permission answer, to list the devices
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val devices = remember(tick) { pairedDevices(ctx) }
    var myp by remember { mutableStateOf<ImportFile?>(null) }
    val scope = rememberCoroutineScope()
    val pickMyp = rememberImportPicker { read ->
        scope.launch {
            vm.toastText("Loading…") // big files take a few seconds
            val file = vm.readImport(read)
            vm.clearMessage()
            val first = file?.cars?.firstOrNull()
            if (first == null) vm.toastText(if (file == null) "Couldn't read that file" else if (file.noTrips) EMPTY_EXPORT else "That is not a MyPeugeot export")
            else { myp = file; s = s.copy(vin = first.vin.uppercase().take(17)) }
        }
    }
    BackHandler { onDone() }

    ScreenColumn(wide = true) {
        Text("Add a car", style = Type.title, color = c.text)
        for ((conn, label) in listOf(Connection.Online to "Online (connected services)", Connection.Bluetooth to "Bluetooth only")) {
            Row(Modifier.fillMaxWidth().clickable { s = s.copy(connection = conn) }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(s.connection == conn, onClick = { s = s.copy(connection = conn) })
                Text(label, style = Type.body, color = c.text)
            }
        }
        if (s.connection == Connection.Online) {
            SecondaryButton("Sign in", Modifier.fillMaxWidth()) { vm.addAccount() }
        } else {
            Text("Bluetooth gives you:", style = Type.small, color = c.muted)
            for (f in AddCarModel.featureOptions(s.energy)) {
                Row(Modifier.fillMaxWidth().clickable { s = s.copy(features = s.features.toggle(f)) }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(f in s.features, onCheckedChange = { s = s.copy(features = s.features.toggle(f)) })
                    Text(featureLabels.getValue(f), style = Type.body, color = c.text)
                }
            }
            Picker("Car's Bluetooth", devices.firstOrNull { it.second == s.deviceAddress }?.first, devices.map { it.first }, translate = false) { s = s.copy(deviceAddress = devices[it].second) }
            if (!RouteService.hasBluetooth(ctx)) {
                SecondaryButton("Allow Bluetooth to pick your car", Modifier.fillMaxWidth()) { if (Build.VERSION.SDK_INT >= 31) ask.launch(android.Manifest.permission.BLUETOOTH_CONNECT) }
            } else if (devices.isEmpty()) Text("Choose the car's Bluetooth device", style = Type.small, color = c.muted)
            SecondaryButton("Fill from MyPeugeot export", Modifier.fillMaxWidth()) { pickMyp() }
            val vin = s.vin.trim()
            OutlinedTextField(
                value = s.vin, onValueChange = { s = s.copy(vin = it.filter { ch -> !ch.isWhitespace() }.take(17).uppercase()) },
                label = { Text("VIN") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = vin.isNotEmpty() && !AddCarModel.vinValid(vin),
                supportingText = { if (vin.length == 17 && !AddCarModel.vinValid(vin)) Text("That VIN doesn't look right") },
            )
            val energies = listOf(BtEnergy.Petrol to "Petrol", BtEnergy.Diesel to "Diesel", BtEnergy.Hybrid to "Hybrid", BtEnergy.Electric to "Electric")
            Picker("Fuel", energies.first { it.first == s.energy }.second, energies.map { it.second }) { s = s.copy(energy = energies[it].first) }
            if (!vm.canAddBtCars) Text("Sign in first, then add your car", style = Type.small, color = c.muted)
            if ((ctx.applicationContext as? no.lionflow.app.LionFlowApp)?.settings?.value?.rememberMe == false) Text(REMEMBER_OFF, style = Type.small, color = c.muted)
            val ready = s.copy(vin = s.vin.trim(), name = s.name.trim())
            PrimaryButton("Save", Modifier.fillMaxWidth(), enabled = vm.canAddBtCar(ready)) {
                if (!vm.addBluetoothCar(ready)) return@PrimaryButton
                myp?.let { m -> vm.viewModelScope.launch { vm.applyImport(m, ready.vin.uppercase()) } }
                onDone()
            }
        }
        SecondaryButton("Cancel", Modifier.fillMaxWidth()) { onDone() }
    }
}

private fun Set<BtFeature>.toggle(f: BtFeature) = if (f in this) this - f else this + f

/** A read-only field that opens a menu of choices. */
@Composable
private fun Picker(label: String, value: String?, options: List<String>, translate: Boolean = true, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedTextField(
            value = value?.let { if (translate) tr(it) else it } ?: "", onValueChange = {}, readOnly = true, label = { Text(label) }, modifier = Modifier.fillMaxWidth(),
            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }.also { src ->
                androidx.compose.runtime.LaunchedEffect(src) { src.interactions.collect { if (it is androidx.compose.foundation.interaction.PressInteraction.Release) open = true } }
            },
        )
        DropdownMenu(open, { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { if (translate) Text(o) else androidx.compose.material3.Text(o) }, onClick = { open = false; onPick(i) }) }
        }
    }
}

/** Home for an account with no car at all: the way in to adding one. */
@Composable
fun NoCarScreen(vm: AppViewModel) {
    val c = LocalLf.current
    ScreenColumn {
        Text("No car yet", style = Type.title, color = c.text, modifier = Modifier.padding(top = 40.dp))
        PrimaryButton("Add a car", Modifier.fillMaxWidth()) { vm.openAddCar() }
    }
}
