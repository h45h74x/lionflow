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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import no.lionflow.app.route.RouteService
import no.lionflow.app.ui.AppViewModel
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
    val s = vm.addCar.state
    fun edit(change: (AddCarState) -> AddCarState) = vm.addCar.edit(change)
    val leave = { if (!s.saving) onDone() } // the import runs on; the screen closes when it is done
    var tick by remember { mutableIntStateOf(0) } // bumps after the permission answer, to list the devices
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val devices = remember(tick) { pairedDevices(ctx) }
    val pickMyp = rememberImportPicker { read -> vm.addCar.read(read) }
    BackHandler { leave() }

    ScreenColumn(wide = true) {
        Text("Add a car", style = Type.title, color = c.text)
        for ((conn, label) in listOf(Connection.Online to "Online (connected services)", Connection.Bluetooth to "Bluetooth only")) {
            Row(Modifier.fillMaxWidth().clickable { edit { it.copy(connection = conn) } }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(s.connection == conn, onClick = { edit { it.copy(connection = conn) } })
                Text(label, style = Type.body, color = c.text)
            }
        }
        if (s.connection == Connection.Online) {
            SecondaryButton("Sign in", Modifier.fillMaxWidth()) { vm.addAccount() }
        } else {
            Text("Bluetooth gives you:", style = Type.small, color = c.muted)
            for (f in AddCarModel.featureOptions(s.energy)) {
                Row(Modifier.fillMaxWidth().clickable { edit { it.copy(features = it.features.toggle(f)) } }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(f in s.features, onCheckedChange = { edit { it.copy(features = it.features.toggle(f)) } })
                    Text(featureLabels.getValue(f), style = Type.body, color = c.text)
                }
            }
            Picker("Car's Bluetooth", devices.firstOrNull { it.second == s.deviceAddress }?.first, devices.map { it.first }, translate = false) { i -> edit { it.copy(deviceAddress = devices[i].second) } }
            if (!RouteService.hasBluetooth(ctx)) {
                SecondaryButton("Allow Bluetooth to pick your car", Modifier.fillMaxWidth()) { if (Build.VERSION.SDK_INT >= 31) ask.launch(android.Manifest.permission.BLUETOOTH_CONNECT) }
            } else if (devices.isEmpty()) Text("Choose the car's Bluetooth device", style = Type.small, color = c.muted)
            SecondaryButton("Fill from MyPeugeot export", Modifier.fillMaxWidth(), enabled = !s.saving) { pickMyp() }
            val vin = s.vin.trim()
            val online = vm.showsOnlineCar(vin)
            OutlinedTextField(
                value = s.vin, onValueChange = { v -> edit { it.copy(vin = v.filter { ch -> !ch.isWhitespace() }.take(17).uppercase()) } },
                label = { Text("VIN") }, singleLine = true, enabled = !s.vinLocked, modifier = Modifier.fillMaxWidth(),
                isError = vin.isNotEmpty() && !AddCarModel.vinValid(vin),
                supportingText = {
                    if (vin.length == 17 && !AddCarModel.vinValid(vin)) Text("That VIN doesn't look right")
                    else if (online) Text(AddCarModel.ONLINE_CAR)
                    else AddCarModel.otherCar(s)?.let { Text("This export is for another car (VIN $it). The car will be added without the import.") }
                },
            )
            val energies = listOf(BtEnergy.Petrol to "Petrol", BtEnergy.Diesel to "Diesel", BtEnergy.Hybrid to "Hybrid", BtEnergy.Electric to "Electric")
            Picker("Fuel", energies.first { it.first == s.energy }.second, energies.map { it.second }) { i -> edit { it.copy(energy = energies[i].first) } }
            if (!vm.canAddBtCars) Text("Sign in first, then add your car", style = Type.small, color = c.muted)
            if ((ctx.applicationContext as? no.lionflow.app.LionFlowApp)?.settings?.value?.rememberMe == false) Text(REMEMBER_OFF, style = Type.small, color = c.muted)
            val ready = s.copy(vin = s.vin.trim(), name = s.name.trim())
            if (s.reading) Text("Reading the file…", style = Type.small, color = c.muted)
            if (s.saving) Text("Loading…", style = Type.small, color = c.muted)
            if (s.retry) Text("The car was added, but the import did not finish. Tap Save to try again.", style = Type.small, color = c.muted)
            PrimaryButton("Save", Modifier.fillMaxWidth(), enabled = vm.canAddBtCar(ready)) { vm.addCar.save() }
        }
        SecondaryButton("Cancel", Modifier.fillMaxWidth(), enabled = !s.saving) { leave() }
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
