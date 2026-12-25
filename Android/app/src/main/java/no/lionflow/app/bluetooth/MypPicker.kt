package no.lionflow.app.bluetooth

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import no.lionflow.app.model.TripImport
import no.lionflow.app.ui.AppViewModel

/** Opens the system file picker; [onPick] gets a reader of the chosen file's text. */
@Composable
fun rememberImportPicker(onPick: (read: () -> String?) -> Unit): () -> Unit {
    val files = LocalContext.current.applicationContext.contentResolver
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onPick { files.openInputStream(uri)?.use { TripImport.decode(it.readBytes()) } }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

/** "Import MyPeugeot export" row for an existing Bluetooth car. */
@Composable
fun MypImportButton(vin: String, vm: AppViewModel) {
    val pick = rememberImportPicker { vm.importTripsCsv(vin, it) }
    val c = no.lionflow.app.ui.theme.LocalLf.current
    no.lionflow.app.ui.l10n.Text("Import MyPeugeot export", style = no.lionflow.app.ui.theme.Type.small, color = c.accentInk,
        modifier = androidx.compose.ui.Modifier.clickable { pick() }.padding(horizontal = 16.dp, vertical = 6.dp))
}
