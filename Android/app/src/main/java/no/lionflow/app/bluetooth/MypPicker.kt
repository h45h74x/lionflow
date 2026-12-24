package no.lionflow.app.bluetooth

import android.content.Context
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.l10n.tr

/** Opens the system file picker for a .myp file; [onFile] gets the parsed vehicles only when the file parses as a MyPeugeot export. */
@Composable
fun rememberMypPicker(onFile: (vehicles: List<MypVehicle>, displayName: String?) -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            Toast.makeText(ctx, tr("Importing MyPeugeot export…"), Toast.LENGTH_SHORT).show() // big files take a few seconds
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
                    val vehicles = MypImport.parse(text) // parsed once, off the main thread
                    require(name == null || name.endsWith(".myp", true))
                    vehicles to name
                }.getOrNull()
            }
            if (read == null) Toast.makeText(ctx, tr("That is not a MyPeugeot export"), Toast.LENGTH_LONG).show()
            else onFile(read.first, read.second)
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

/** Stores [car]'s trips and status from the export and refreshes the screen; says so when the file is another car's. */
suspend fun importInto(context: Context, car: BtCar, vehicles: List<MypVehicle>, vm: AppViewModel) {
    val ctx = context.applicationContext // the screen may be gone by the time we finish
    val v = vehicles.firstOrNull { it.vin.equals(car.vin, true) }
    if (v == null) {
        Toast.makeText(ctx, tr("This export is for another car (VIN {0})").replace("{0}", vehicles.firstOrNull()?.vin?.uppercase() ?: "?"), Toast.LENGTH_LONG).show()
        return
    }
    val inCar = withContext(Dispatchers.IO) { SameDrive.carsHave(CarSources.store()) }
    // The trips first: they are kept even when the status can't be saved.
    BtSession.imported(car.vin.uppercase(), vm.storeImport(v.trips, v.noTrips, inCar))
    if (v.statusJson != null) {
        val saved = withContext(Dispatchers.IO) { runCatching { CarSources.store().merge(car.vin, emptyList(), v.statusJson, v.syncMillis) } }
        if (!vm.savedBt { saved.getOrThrow() }) return
    }
    if (!vm.addBluetoothCar(car)) return
    // The car is usually already selected, so addBluetoothCar does not reload; do it here (trips are only loaded on an empty list).
    vm.refresh(); vm.loadTrips()
}

/** Runs [importInto] on the view model's scope, so it survives the screen closing. */
fun importAsync(ctx: Context, car: BtCar, vehicles: List<MypVehicle>, vm: AppViewModel) {
    vm.viewModelScope.launch { importInto(ctx, car, vehicles, vm) }
}

/** "Import MyPeugeot export" row for an existing Bluetooth car. */
@Composable
fun MypImportButton(vin: String, vm: AppViewModel) {
    val ctx = LocalContext.current
    val pick = rememberMypPicker { vehicles, _ -> CarSources.store().get(vin)?.let { importAsync(ctx, it, vehicles, vm) } }
    val c = no.lionflow.app.ui.theme.LocalLf.current
    no.lionflow.app.ui.l10n.Text("Import MyPeugeot export", style = no.lionflow.app.ui.theme.Type.small, color = c.accentInk,
        modifier = androidx.compose.ui.Modifier.clickable { pick() }.padding(horizontal = 16.dp, vertical = 6.dp))
}
