package no.lionflow.app.bluetooth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import no.lionflow.app.ui.components.LfIcon
import no.lionflow.app.ui.components.LfIcons
import no.lionflow.app.ui.l10n.Text
import no.lionflow.app.ui.theme.Type

/** Connection state and this session's imported trips, for a Bluetooth car only. Said in words, never by color alone. */
@Composable
fun BtSessionLine(vin: String?, color: Color, style: TextStyle = Type.tiny) {
    if (vin == null || !CarSources.isBluetooth(vin)) return
    val s by BtSession.state.collectAsState()
    val connected = s.isConnected(vin)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LfIcon(if (connected) LfIcons.Check else LfIcons.Bluetooth, color, 12.dp) // the text carries the meaning
            Text(if (connected) "Connected" else "Not connected", style = style, color = color)
        }
        Text("Trips imported this session: ${s.importedCount(vin)}", style = style, color = color)
    }
}
