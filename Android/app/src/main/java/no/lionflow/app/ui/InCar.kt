package no.lionflow.app.ui

import androidx.car.app.connection.CarConnection
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Observer
import no.lionflow.app.R
import no.lionflow.app.ui.l10n.tr

/** True while the phone is connected to a car running Android Auto (the app is projected on the car's screen). */
@Composable
fun rememberInCar(): Boolean {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var type by remember { mutableIntStateOf(CarConnection.CONNECTION_TYPE_NOT_CONNECTED) }
    DisposableEffect(owner) {
        val live = CarConnection(ctx).type
        val obs = Observer<Int> { type = it ?: CarConnection.CONNECTION_TYPE_NOT_CONNECTED }
        live.observe(owner, obs)
        onDispose { live.removeObserver(obs) }
    }
    return type == CarConnection.CONNECTION_TYPE_PROJECTION
}

/**
 * What the phone shows while LionFlow runs in Android Auto: only a note to use the car's screen, nothing to tap.
 * Android Auto's rules: the phone must not ask for attention while driving.
 */
@Composable
fun InCarScreen(useAnyway: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Color(0xFF0B0C0E)).padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(painterResource(R.drawable.ic_lion_mono), contentDescription = null, modifier = Modifier.size(72.dp))
        Spacer(Modifier.height(20.dp))
        Text(tr("LionFlow is on the car's screen"), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(tr("Use it there while you drive. The phone app is back when Android Auto is disconnected."),
            color = Color(0xFF9A9EA6), fontSize = 15.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(28.dp))
        // For a passenger, or a phone connected to another car: the app on the phone after all (until Android Auto
        // disconnects). Settings → Android Auto turns this note off for good.
        TextButton(onClick = useAnyway) {
            Text(tr("Use the phone app anyway"), color = Color(0xFFC9CDD4), fontSize = 15.sp, textAlign = TextAlign.Center)
        }
    }
}
