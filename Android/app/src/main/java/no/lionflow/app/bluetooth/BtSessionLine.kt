package no.lionflow.app.bluetooth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import no.lionflow.app.LionFlowApp
import no.lionflow.app.ui.components.LfIcon
import no.lionflow.app.ui.components.LfIcons
import no.lionflow.app.ui.l10n.Text
import no.lionflow.app.ui.theme.Type

internal const val REMEMBER_OFF = "Remember me is off, so LionFlow can't stay signed in for this car. Tick it at the next sign-in."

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
        s.connectedAt?.takeIf { connected }?.let {
            val time = java.text.SimpleDateFormat(no.lionflow.app.ui.l10n.TimeFmt.pattern("HH:mm"), no.lionflow.app.ui.l10n.L10n.locale).format(java.util.Date(it))
            Text("Connected to the car since $time", style = style, color = color)
        }
        Text("Trips imported this session: ${s.importedCount(vin)}", style = style, color = color)
        s.problems[vin]?.let { Text(it, style = style, color = color) }
        if ((LocalContext.current.applicationContext as? LionFlowApp)?.settings?.value?.rememberMe == false) Text(REMEMBER_OFF, style = style, color = color)
    }
}
