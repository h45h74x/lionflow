package no.lionflow.app.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.lionflow.app.data.AppSettings
import no.lionflow.app.route.RouteService
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.components.LfIcon
import no.lionflow.app.ui.components.LfIcons
import no.lionflow.app.ui.components.PrimaryButton
import no.lionflow.app.ui.components.SecondaryButton
import no.lionflow.app.ui.l10n.Text
import no.lionflow.app.ui.theme.LocalLf
import no.lionflow.app.ui.theme.Type

/** Turning on route recording: explanation, permissions and which car. Used by Settings and the first-time screen. */
class RouteSetup(
    val tick: Int, // changes after each permission request
    val enable: () -> Unit,
    val askAll: () -> Unit,
    val withDisclosure: (() -> Unit) -> Unit,
    val pickCar: () -> Unit,
)

@Composable
fun rememberRouteSetup(vm: AppViewModel, s: AppSettings): RouteSetup {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var pick by remember { mutableStateOf(false) }

    // Android sometimes refuses "all the time" at once without showing its page (when location was turned off for the
    // app earlier). An answer that quick wasn't given by a person: then show the way to the setting instead.
    var bgAskedAt by remember { mutableStateOf(0L) }
    var goToSettings by remember { mutableStateOf(false) }
    val bgLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        tick++
        if (!granted && !RouteService.hasBackgroundLocation(ctx) && android.os.SystemClock.elapsedRealtime() - bgAskedAt < 700) goToSettings = true
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tick++
        if (RouteService.hasLocation(ctx) && !RouteService.hasBackgroundLocation(ctx) && Build.VERSION.SDK_INT >= 29) {
            bgAskedAt = android.os.SystemClock.elapsedRealtime()
            bgLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        if (RouteService.hasBluetooth(ctx) && s.routeBtAddr.isEmpty()) pick = true
    }
    val askAll: () -> Unit = {
        launcher.launch(buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray())
    }
    val withDisclosure: (() -> Unit) -> Unit = { then ->
        if (RouteService.hasLocation(ctx) && RouteService.hasBackgroundLocation(ctx)) then() else vm.routeDisclosure = then
    }

    if (goToSettings) {
        val c = LocalLf.current
        AlertDialog(
            onDismissRequest = { goToSettings = false }, containerColor = c.card,
            title = { Text("Route tracking", color = c.text) },
            text = { Text("On the next screens, allow location and choose \"Allow all the time\".", style = Type.body, color = c.text) },
            confirmButton = { TextButton(onClick = {
                goToSettings = false
                try {
                    ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) { }
            }) { Text("Continue", color = c.accentInk) } },
            dismissButton = { TextButton(onClick = { goToSettings = false }) { Text("Not now", color = c.muted) } },
        )
    }
    if (pick) BluetoothPicker(s.routeBtAddr, onDismiss = { pick = false }) { addr, name ->
        vm.settings.update { it.copy(routeBtAddr = addr, routeBtName = name) }
        pick = false
    }
    return RouteSetup(
        tick,
        enable = { withDisclosure { vm.settings.update { it.copy(routeTracking = true) }; askAll() } },
        askAll = askAll,
        withDisclosure = withDisclosure,
        pickCar = { pick = true },
    )
}

/**
 * Shown once in normal use, the first time the app is opened with a car: offers route recording and explains the
 * location it needs. Google Play doesn't accept this explanation only inside Settings.
 */
@Composable
fun RouteOffer(vm: AppViewModel, s: AppSettings, open: Boolean, onAnswered: () -> Unit) {
    val setup = rememberRouteSetup(vm, s)
    if (!open) return
    val no = { vm.settings.update { it.copy(routeDeclined = true) }; onAnswered() }
    BackHandler { no() }
    // This page is the explanation, so the permissions follow at once.
    RouteDisclosure(onAgree = { vm.settings.update { it.copy(routeTracking = true) }; onAnswered(); setup.askAll() }, onNotNow = no)
}

/** The whole explanation on one page. The first sentence follows Google Play's wording for background location. */
@Composable
fun RouteDisclosure(onAgree: () -> Unit, onNotNow: () -> Unit) {
    val c = LocalLf.current
    // Covers the app, so taps must not reach what is behind it.
    Column(Modifier.fillMaxSize().background(c.bg).pointerInput(Unit) { detectTapGestures { } }.windowInsetsPadding(WindowInsets.systemBars).padding(horizontal = 24.dp, vertical = 20.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            LfIcon(LfIcons.Route, c.accentInk, 40.dp)
            Text("Record your drives on a map?", style = Type.body.copy(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold), color = c.text)
            Text("LionFlow collects location data to enable automatic recording of your driving routes even when the app is closed or not in use.",
                style = Type.body.copy(fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold), color = c.text)
            val body = Type.body.copy(fontSize = 16.sp, lineHeight = 23.sp)
            Text("Your location is used to draw each drive as a route on a map, with its distance, under History.", style = body, color = c.text)
            Text("It is recorded only while your phone is connected to your car over Bluetooth, or when you start a recording yourself.", style = body, color = c.text)
            Text("Recorded routes are stored only on this phone. They are not shared with anyone or used for ads, and you can delete them at any time.", style = body, color = c.text)
            Text("On the next screens, allow location and choose \"Allow all the time\".", style = body, color = c.text)
            Text("This is optional. You can turn it on or off in Settings at any time.", style = body, color = c.muted)
        }
        Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton("Agree", Modifier.fillMaxWidth(), onClick = onAgree)
            SecondaryButton("Not now", Modifier.fillMaxWidth(), onClick = onNotNow)
        }
    }
}

/** Before the map or the weather asks for location (only while the app is open). */
@Composable
fun MapLocationDialog(onAgree: () -> Unit, onNotNow: () -> Unit) {
    val c = LocalLf.current
    AlertDialog(
        onDismissRequest = onNotNow, containerColor = c.card,
        title = { Text("Show where you are?", color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("LionFlow uses your location while the app is open to show where you are on the map, the weather there and chargers near you.", style = Type.body, color = c.text)
                Text("Your approximate position is sent to the weather, map and charger services to get this. It is not used for ads.", style = Type.body, color = c.text)
            }
        },
        confirmButton = { TextButton(onClick = onAgree) { Text("Agree", color = c.accentInk) } },
        dismissButton = { TextButton(onClick = onNotNow) { Text("Not now", color = c.muted) } },
    )
}
