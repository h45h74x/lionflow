package no.lionflow.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import no.lionflow.app.ui.l10n.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.lionflow.app.BuildConfig
import no.lionflow.app.api.MildHybridDetection
import no.lionflow.app.data.AppSettings
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.LocalPlatform
import no.lionflow.app.ui.ScreenColumn
import no.lionflow.app.ui.Tab
import no.lionflow.app.ui.UiState
import no.lionflow.app.ui.components.Divider
import no.lionflow.app.ui.components.GroupCard
import no.lionflow.app.ui.components.LfIcon
import no.lionflow.app.ui.components.LfIcons
import no.lionflow.app.ui.components.SectionTitle
import no.lionflow.app.ui.components.SecondaryButton
import no.lionflow.app.ui.components.Segmented
import no.lionflow.app.ui.components.ToggleRow
import no.lionflow.app.ui.theme.LocalLf
import no.lionflow.app.ui.theme.Type

@Composable
fun SettingsScreen(vm: AppViewModel, ui: UiState, s: AppSettings) {
    val c = LocalLf.current
    val showChargingSettings = no.lionflow.app.ui.Caps.battery(ui.status)
    val platform = LocalPlatform.current
    val ctx = LocalContext.current
    var editName by remember { mutableStateOf(false) }
    var editNobil by remember { mutableStateOf(false) }
    var editBattery by remember { mutableStateOf(false) }
    var pickLanguage by remember { mutableStateOf(false) }
    var pickVoice by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var confirmClearTrips by remember { mutableStateOf(false) }
    var showFeedback by remember { mutableStateOf(false) }
    var showChanges by remember { mutableStateOf(false) }
    var showCarData by remember { mutableStateOf(false) }
    var editHome by remember { mutableStateOf<String?>(null) }
    var editGarage by remember { mutableStateOf(0) }   // which door's setup is open: 1 or 2, 0 for none
    var editCarButtons by remember { mutableStateOf(false) }
    var askRestore by remember { mutableStateOf<android.net.Uri?>(null) }
    val restorer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) askRestore = uri }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = try { ctx.contentResolver.openInputStream(uri)?.use { no.lionflow.app.model.TripImport.decode(it.readBytes()) } } catch (_: Exception) { null }
            if (text != null) vm.importTripsCsv(text)
        }
    }
    fun set(block: (AppSettings) -> AppSettings) = vm.settings.update(block)

    // The menu first, with one row per kind of setting; each opens a page of its own (back goes to the menu).
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    androidx.activity.compose.BackHandler(enabled = page.isNotEmpty()) { page = "" }
    val pages = settingsPages(showChargingSettings)

    androidx.compose.runtime.key(page) { ScreenColumn(wide = false) {
        if (page.isEmpty()) {
            BackLink("Home") { vm.setTab(Tab.Home) }
            Text("Settings", style = Type.title, color = c.text)
            GroupCard {
                pages.forEachIndexed { i, p -> LinkRow(p.title, p.subtitle, p.icon, last = i == pages.lastIndex) { page = p.id } }
            }
            GroupCard {
                LinkRow("Show all settings", "Everything on one page", LfIcons.Menu, last = true) { page = "all" }
            }
            GroupCard {
                LinkRow("Support my work", "LionFlow is free and has no ads. A small donation on Ko-fi helps keep it going", LfIcons.Heart, last = true) {
                    platform.openUrl("https://ko-fi.com/thocubeat")
                }
            }
            if (vm.isDemo) SecondaryButton("Exit demo", Modifier.fillMaxWidth().padding(top = 14.dp), textColor = c.danger) { vm.exitDemo() }
            else SecondaryButton("Sign out", Modifier.fillMaxWidth().padding(top = 14.dp), textColor = c.danger) { confirmSignOut = true }
            Text(
                "LionFlow ${BuildConfig.VERSION_NAME} · Unofficial: not affiliated with Stellantis, Peugeot, Citroën, DS Automobiles, Opel or Vauxhall.\nMap and chargers © OpenStreetMap contributors, OpenFreeMap, OpenMapTiles · Terrain Mapzen Terrain Tiles (© Kartverket, U.S. Geological Survey and others) · Weather MET Norway · Chargers NOBIL (optional)",
                style = Type.tiny, color = c.muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
        } else {
            BackLink("Settings") { page = "" }
            Text(if (page == "all") "All settings" else pages.firstOrNull { it.id == page }?.title ?: "Settings", style = Type.title, color = c.text)
            // "Show all settings": every page after the other, each under its name.
            for (shown in if (page == "all") pages else pages.filter { it.id == page }) androidx.compose.runtime.key(shown.id) {
            if (page == "all") SectionTitle(shown.title)
            when (shown.id) {
                "car" -> {
                    GroupCard {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Box(Modifier.size(56.dp).clip(CircleShape).background(c.accent), contentAlignment = Alignment.Center) {
                                Text(s.carName.firstOrNull()?.uppercase() ?: "L", style = Type.display.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold), color = c.onAccent)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(s.carName, style = Type.label.copy(fontSize = 17.sp), color = c.text)
                                Text("MyPeugeot account" + (ui.vehicle?.vin?.let { " · VIN …${it.takeLast(6)}" } ?: ""), style = Type.small, color = c.muted)
                            }
                            Text("Edit", style = Type.label.copy(fontSize = 14.sp), color = c.accentInk, modifier = Modifier.clickable { editName = true }.padding(8.dp))
                        }
                        val garage = vm.garage()
                        if (garage.sumOf { it.cars.size } > 1 || garage.size > 1) {
                            Divider()
                            Text("My cars", style = Type.small, color = c.muted, modifier = Modifier.padding(start = 16.dp, top = 10.dp))
                            garage.forEach { acc ->
                                acc.cars.forEach { v ->
                                    val sel = acc.active && v.vin == ui.vehicle?.vin
                                    Row(Modifier.fillMaxWidth().clickable { vm.switchTo(acc.id, v.vin) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(vm.garageName(acc, v), style = Type.body.copy(fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal), color = c.text)
                                            Text(acc.brand.display + " · " + vm.vehicleKind(v) + " · VIN …" + v.vin.takeLast(6), style = Type.tiny, color = c.muted)
                                        }
                                        if (sel) Text("Selected", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk)
                                    }
                                }
                            }
                        }
                        // Not for a car that is plainly electric (e-5008, ë-C3 …) or plainly petrol / diesel, unless it was set by hand.
                        val plainElectric = ui.vehicle?.let { v -> vm.vehicleKind(v) == "Electric" || ui.status?.let { it.energyType == "Electric" && it.fuelPct == null } == true } == true
                        val plainFuel = ui.vehicle?.let { v -> v.kind(null) == "Petrol / diesel" } == true
                        if (!vm.isDemo && !((plainElectric || plainFuel) && ui.vehicle?.let { vm.settings.mildHybridOverride(it.vin) } == null)) ui.vehicle?.let { vehicle ->
                            var override by remember(vehicle.vin) { mutableStateOf(vm.settings.mildHybridOverride(vehicle.vin)) }
                            val detection = vehicle.mildHybridDetection
                            val result = when (detection) {
                                MildHybridDetection.VehicleMetadata -> "Automatic · Recognized from vehicle metadata"
                                MildHybridDetection.ModelName -> "Automatic · Recognized from model name"
                                MildHybridDetection.OtherPowertrain -> "Automatic · Different powertrain"
                                MildHybridDetection.InsufficientMetadata -> "Automatic · Not sure yet (a plug-in hybrid: choose Off)"
                            }
                            Divider()
                            DropdownRow("48 V mild hybrid", result,
                                listOf(0 to "Automatic", 1 to "On", 2 to "Off (plug-in hybrid)"),
                                when (override) { null -> 0; true -> 1; false -> 2 },
                            ) { mode ->
                                override = if (mode == 0) null else mode == 1
                                vm.setMildHybridOverride(override)
                            }
                        }
                        Divider()
                        Text("Add another car or account", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk,
                            modifier = Modifier.fillMaxWidth().clickable { vm.addAccount() }.padding(horizontal = 16.dp, vertical = 12.dp))
                        Text("Another brand (for example Citroën next to Peugeot) needs its own sign-in. Your other accounts stay signed in.", style = Type.tiny, color = c.muted,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
                        Divider()
                        Text(if (ui.reloadingVehicles) "Reloading cars…" else "Reload cars from MyPeugeot",
                            style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk,
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !ui.reloadingVehicles) { vm.reloadVehicles() }
                                .padding(horizontal = 16.dp, vertical = 12.dp))
                    }
                }
                "look" -> {
                    GroupCard {
                        val system = s.theme == "system"
                        ToggleRow("Dark mode", if (system) "Follows the phone right now" else null, c.isDark) { v -> set { it.copy(theme = if (v) "dark" else "light") } }
                        ToggleRow("Follow the phone's setting", "Switches between light and dark with the phone", system) { v ->
                            set { it.copy(theme = if (v) "system" else if (c.isDark) "dark" else "light") }
                        }
                        ToggleRow("Menu on the left", "When the screen is wide (a tablet, an unfolded phone or sideways), the menu sits on the right unless this is on", s.menuLeft) { v -> set { it.copy(menuLeft = v) } }
                        ToggleRow("Floating menu", "When the screen is wide, the menu is a rounded bar that floats at the edge, like the bar at the bottom on a phone", s.menuFloating) { v -> set { it.copy(menuFloating = v) } }
                        // The accent colour: a slider through the colour wheel, light colours only.
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Accent colour", style = Type.label, color = c.text, modifier = Modifier.weight(1f))
                                if (s.accent != "lime") Text("Lime", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk,
                                    modifier = Modifier.clickable { set { it.copy(accent = "lime") } }.padding(horizontal = 8.dp, vertical = 4.dp))
                                Box(Modifier.size(26.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.accent)
                                    .border(1.dp, c.line2, androidx.compose.foundation.shape.CircleShape))
                            }
                            AccentSlider(no.lionflow.app.model.AccentColor.hueOf(s.accent)) { h -> set { it.copy(accent = no.lionflow.app.model.AccentColor.setting(h)) } }
                        }
                    }

                    GroupCard {
                        val names = no.lionflow.app.ui.l10n.L10n.OPTIONS
                        LinkRow("Language", names.firstOrNull { it.first == s.language }?.second ?: "System default", LfIcons.Globe) { pickLanguage = true }
                        LinkRow("Spoken language", names.firstOrNull { it.first == s.voiceLanguage }?.second ?: "Automatic", LfIcons.Globe, last = true) { pickVoice = true }
                    }
                    if (pickLanguage) LanguageDialog("Language", null, no.lionflow.app.ui.l10n.L10n.OPTIONS.map { (code, name) -> code to if (code == "system") no.lionflow.app.ui.l10n.L10n.tr("System default") else name }, s.language, { pickLanguage = false }) { code ->
                        set { it.copy(language = code) }
                        no.lionflow.app.ui.l10n.L10n.setPreference(code)
                    }
                    if (pickVoice) LanguageDialog("Spoken language", "For the voice in the navigation and for voice search in Android Auto. Automatic: the voice speaks the app's language, and the search listens in the language of the country you are in.",
                        listOf("" to no.lionflow.app.ui.l10n.L10n.tr("Automatic")) + no.lionflow.app.ui.l10n.L10n.OPTIONS.filter { it.first != "system" }, s.voiceLanguage, { pickVoice = false }) { code -> set { it.copy(voiceLanguage = code) } }
                }
                "home" -> {
                    GroupCard {
                        LinkRow("Phone", "Choose the cards on Home and their order", LfIcons.Home) { editHome = "phone" }
                        LinkRow("Watch", "Choose what the watch shows", LfIcons.Gear) { editHome = "watch" }
                        LinkRow("Android Auto", "Choose the tiles and lines on the start screen in the car", LfIcons.Car) { editHome = "car" }
                        ToggleRow("Note when the car is being driven", "At the top of Home", s.bannerDriving) { v -> set { it.copy(bannerDriving = v) } }
                        ToggleRow("Note when privacy mode is on", "It blocks remote commands and can hide where the car is", s.bannerPrivacy) { v -> set { it.copy(bannerPrivacy = v) } }
                        ToggleRow("Note when fog lights are left on", "While the car is parked", s.bannerFog, showDivider = false) { v -> set { it.copy(bannerFog = v) } }
                    }
                    editHome?.let { target -> HomeEditor(vm, ui, s, target) { editHome = null } }
                }
                "units" -> {
                    GroupCard {
                        SegRow("Distance", listOf("km" to "km", "mi" to "miles"), s.distanceUnit) { v -> set { it.copy(distanceUnit = v) } }
                        Divider()
                        SegRow("Fuel economy", listOf("l100" to "L/100 km", "mpg" to "MPG"), s.fuelEconomyUnit) { v -> set { it.copy(fuelEconomyUnit = v) } }
                        Divider()
                        if (s.distanceUnit != "mi") {
                            SegRow("Electric consumption", listOf("per100" to "kWh/100 km", "perkwh" to "km/kWh"), s.energyEconomyUnit) { v -> set { it.copy(energyEconomyUnit = v) } }
                            Divider()
                        }
                        SegRow("Charging speed", listOf("kw" to "kW", "range" to if (s.distanceUnit == "mi") "mph" else "km/h", "pct" to "%/h"), s.chargeSpeed) { v -> set { it.copy(chargeSpeed = v) } }
                        Divider()
                        SegRow("Temperature", listOf("c" to "°C", "f" to "°F"), s.tempUnit) { v -> set { it.copy(tempUnit = v) } }
                        Divider()
                        SegRow("Clock", listOf("24" to "24 h", "12" to "12 h", "system" to "System"), s.timeFormat) { v ->
                            set { it.copy(timeFormat = v) }
                            no.lionflow.app.ui.l10n.TimeFmt.setPreference(ctx, v)
                        }
                        Divider()
                        val places by no.lionflow.app.model.ChargeLog.places.collectAsState()
                        val currencies = (no.lionflow.app.model.ChargeLog.CURRENCIES + places.currency).distinct()
                        DropdownRow("Currency", "For charging and fuel prices", currencies.mapIndexed { i, cur -> i to cur }, currencies.indexOf(places.currency)) { i ->
                            no.lionflow.app.model.ChargeLog.savePlaces(no.lionflow.app.model.ChargeLog.places.value.copy(currency = currencies[i]))
                        }
                        if (showChargingSettings) {
                            Divider()
                            // Some smaller cars report much less than their real usable size (an e-208 or Corsa-e says about 34 kWh for 46).
                            val reported = ui.status?.capacityKwh?.takeIf { ui.status?.energyType == "Electric" && it in 10.0..42.0 }
                            LinkRow("Battery size", when {
                                s.batteryKwh > 0 -> "${kwhText(s.batteryKwh)} kWh usable · used to work out charging kW"
                                reported != null -> no.lionflow.app.ui.l10n.L10n.tr("The car reports {0} kWh, which is often too low on smaller electric cars. Tap to enter the real usable size").replace("{0}", "%.1f".format(no.lionflow.app.ui.l10n.L10n.locale, reported))
                                else -> "Automatic (from the car) · used to work out charging kW and energy"
                            }, LfIcons.Bolt, last = true) { editBattery = true }
                        }
                    }
                }
                "notify" -> {
                    GroupCard {
                        if (showChargingSettings) {
                            ToggleRow("Charging complete", "When charging finishes", s.notifyChargeDone) { v -> set { it.copy(notifyChargeDone = v) } }
                            ToggleRow("Charging stopped", "If charging is interrupted", s.notifyChargeStopped) { v -> set { it.copy(notifyChargeStopped = v) } }
                        }
                        ToggleRow("Pre-heating finished", "When pre-heating has run", s.notifyPreheat) { v -> set { it.copy(notifyPreheat = v) } }
                        ToggleRow("Car left unlocked", "After about 10 minutes parked and unlocked", s.notifyUnlocked) { v -> set { it.copy(notifyUnlocked = v) } }
                        if (showChargingSettings) {
                            ToggleRow("Low battery", "Below 20 %", s.notifyLowBattery) { v -> set { it.copy(notifyLowBattery = v) } }
                            PlugInReminderRows(s) { block -> set(block); no.lionflow.app.work.PlugInCheck.schedule(ctx, replace = true) }
                        }
                        ToggleRow("Service reminders", "Before the next service is due", s.notifyService, showDivider = false) { v -> set { it.copy(notifyService = v) } }
                    }
                    Text("Checked in the background about every 30 minutes.", style = Type.tiny, color = c.muted, modifier = Modifier.padding(start = 4.dp))
                }
                "security" -> {
                    GroupCard {
                        ToggleRow("Lock the app", "Ask for the security code when LionFlow opens. When off, anyone who can use this phone can open it", s.appLock) { v -> set { it.copy(appLock = v) } }
                        if (s.appLock) ToggleRow("Unlock with fingerprint", "Instead of typing your security code", s.bioUnlock) { v -> set { it.copy(bioUnlock = v) } }
                        ToggleRow("Confirm remote actions", "Lock, unlock, climate and charging need confirmation", s.remoteConfirm) { v -> set { it.copy(remoteConfirm = v) } }
                        ToggleRow("Fingerprint only", "Skip the code — your fingerprint confirms remote actions", s.remoteBioOnly, showDivider = true) { v -> set { it.copy(remoteBioOnly = v) } }
                        LinkRow(if (vm.remoteReady) "Remote control is set up" else "Set up remote control", if (vm.remoteReady) "Set up again with a new SMS code" else "SMS code + MyPeugeot security code", LfIcons.Shield) {
                            vm.openRemoteSetup()
                        }
                        LinkRow("Command & error log", "Exact answers and errors from Peugeot", LfIcons.Route, last = true) { showLog = true }
                    }
                    SubscriptionNotice()
                }
                "data" -> {
                    GroupCard {
                        LinkRow("All car data", "Every value the car reports, and the raw data", LfIcons.Car) { showCarData = true }
                        LinkRow("Back up app data", "Settings, saved trips, tags and logs in one file, to move to a new install", LfIcons.Download) {
                            try { platform.share(no.lionflow.app.model.Backup.export(ctx), "application/zip") } catch (_: Exception) { vm.toastText("Couldn't make the backup") }
                        }
                        LinkRow("Restore from backup", "Puts everything back from a LionFlow backup file", LfIcons.Upload) {
                            restorer.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                        }
                        LinkRow("Export driving data", "Trips as a CSV file", LfIcons.Download) {
                            if (ui.trips.isEmpty()) vm.loadTrips()
                            platform.share(vm.exportTripsCsv(), "text/csv")
                        }
                        LinkRow("Import driving data", "From LionFlow, or the official app's CSV or .myp export", LfIcons.Upload) {
                            importer.launch(arrayOf("text/*", "text/csv", "application/csv", "*/*"))
                        }
                        ToggleRow("Keep trip history on this phone",
                            "Peugeot keeps only about the last 2 months of trips. When on, every trip LionFlow downloads is also saved on this phone, with consumption and all details, so older periods stay available (a few MB a year, included in the backup). When off, you only see what Peugeot still has. Trips already gone from Peugeot can't be brought back.",
                            s.keepTrips) { v -> set { it.copy(keepTrips = v) }; if (v) vm.loadTrips() }
                        if (!s.keepTrips) {
                            val saved = remember(confirmClearTrips) { no.lionflow.app.data.TripHistory.count(ctx) }
                            if (saved > 0) LinkRow("Delete saved trip history", "$saved trips saved on this phone", LfIcons.Close) { confirmClearTrips = true }
                        }
                        ToggleRow("Tag similar trips automatically", "A trip with about the same distance and average speed as one you tagged gets the same tag", s.autoTagTrips) { v -> vm.setAutoTag(v) }
                        if (s.autoTagTrips) { Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { AutoRouteOption(vm, s) }; Divider() }
                        ToggleRow("Auto-refresh when open", "When the app opens or is in use — at most every 5 min", s.autoRefresh) { v -> set { it.copy(autoRefresh = v) } }
                        ToggleRow("Wake car when app opens", "Commands go through faster. Uses a little of the 12 V battery; at most every 10 min. When this is off, the car is only woken when you tap refresh", s.wakeOnOpen) { v -> set { it.copy(wakeOnOpen = v) } }
                        val appCtx = androidx.compose.ui.platform.LocalContext.current.applicationContext as no.lionflow.app.LionFlowApp
                        DropdownRow("Wake car automatically", "While the app is closed, widget included. Each wake uses a little of the 12 V battery and shows a small notice. The widget's refresh button always wakes it.",
                            listOf(0 to "Never", 1 to "Every hour", 3 to "Every 3 hours", 6 to "Every 6 hours", 12 to "Every 12 hours", 24 to "Once a day"), s.bgWakeHours) { v ->
                            set { it.copy(bgWakeHours = v) }; no.lionflow.app.work.Waker.schedule(appCtx)
                        }
                        if (s.bgWakeHours > 0) ToggleRow("Only while plugged in", "The car is only woken while it is plugged in, for example to keep an eye on charging. At other times it is left asleep.", s.bgWakePluggedOnly) { v -> set { it.copy(bgWakePluggedOnly = v) } }
                    }

                    if (showCarData) CarDataSheet(vm, ui, s) { showCarData = false }

                    RouteTrackingSettings(vm, s)

                    SectionTitle("Chargers on the map")
                    GroupCard {
                        if (no.lionflow.app.BuildConfig.NOBIL_KEY.isNotEmpty()) {
                            SegRow("Source", listOf("osm" to "OpenStreetMap", "nobil" to "NOBIL"), s.chargerSource) { v -> set { it.copy(chargerSource = v) }; vm.loadChargers() }
                            Divider()
                        }
                        if (s.chargerSource == "nobil" && no.lionflow.app.BuildConfig.NOBIL_KEY.isNotEmpty()) {
                            Text("The official charging-station register for Norway, Sweden, Denmark, Finland and Iceland — accurate power and connector data.", style = Type.tiny, color = c.muted, modifier = Modifier.padding(16.dp))
                        } else {
                            Text("Free and worldwide, no key needed. Data from OpenStreetMap volunteers — usually complete, power is sometimes missing.", style = Type.tiny, color = c.muted, modifier = Modifier.padding(16.dp))
                        }
                    }
                }
                "doors" -> {
                    GroupCard {
                        val door1 = no.lionflow.app.door.GarageDoor
                        val door2 = no.lionflow.app.door.GarageDoor.second
                        val garageCfg by door1.config.collectAsState()
                        val garage2Cfg by door2.config.collectAsState()
                        // A second door or gate can be added once there is a garage door.
                        val second = garageCfg != null || garage2Cfg != null
                        val name1 = garageCfg?.name?.takeIf { it.isNotBlank() }
                        LinkRow(name1 ?: "Garage door", garageCfg.let { garageSummary(door1) }, LfIcons.Garage, last = !second, translate = name1 == null) { editGarage = 1 }
                        if (second) {
                            val name2 = garage2Cfg?.let { door2.title() }
                            LinkRow(name2 ?: "Add a second door or gate", garageSummary(door2), LfIcons.Garage, last = true, translate = name2 == null) { editGarage = 2 }
                        }
                    }
                    if (editGarage != 0) GarageSetup(vm, s, if (editGarage == 2) no.lionflow.app.door.GarageDoor.second else no.lionflow.app.door.GarageDoor) { editGarage = 0 }
                }
                "auto" -> {
                    // The car on the map while navigating: which kind, and its colour.
                    GroupCard {
                        val kinds = no.lionflow.app.car.NavWorld.KINDS
                        DropdownRow("Your car on the map", "On the 3D map in Android Auto while you navigate", kinds.mapIndexed { i, k -> i to no.lionflow.app.ui.l10n.L10n.tr(k.second) },
                            kinds.indexOfFirst { it.first == s.mapCar }.coerceAtLeast(0)) { i -> set { it.copy(mapCar = kinds[i].first) } }
                        PaintRow(s.mapCarPaint) { v -> set { it.copy(mapCarPaint = v) } }
                        ToggleRow("Plain grey buildings", "Without colours and windows", s.mapPlain) { v -> set { it.copy(mapPlain = v) } }
                        val here = androidx.compose.ui.platform.LocalContext.current
                        val raw = (here.applicationContext as no.lionflow.app.LionFlowApp).settings
                        var above by remember { mutableStateOf(raw.raw(no.lionflow.app.car.NavMap.FLAT) == "1") }
                        ToggleRow("Seen straight from above", "The map in Android Auto while you navigate", above) { v -> above = v; raw.setRaw(no.lionflow.app.car.NavMap.FLAT, if (v) "1" else "") }
                        val looks = no.lionflow.app.car.CarTheme.CHOICES; var look by remember { mutableStateOf(no.lionflow.app.car.CarTheme.choice(here)) }
                        DropdownRow("Dark mode", "In Android Auto", looks.mapIndexed { i, k -> i to no.lionflow.app.ui.l10n.L10n.tr(k.second) }, looks.indexOfFirst { it.first == look }.coerceAtLeast(0)) { i -> look = looks[i].first; no.lionflow.app.car.CarTheme.choose(here, look) }
                        var alert by remember { mutableStateOf(no.lionflow.app.nav.Navigator.alertOn(here)) }
                        ToggleRow("Alert sound before turns", "When another app is on the screen", alert, showDivider = false) { v -> alert = v; no.lionflow.app.nav.Navigator.setAlert(here, v) }
                    }
                    // Voice search in the car needs the microphone. Asked for here, so nobody has to pick up the phone while driving.
                    val phone = LocalContext.current
                    var mic by remember { mutableStateOf(phone.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) }
                    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
                        mic = ok
                        // Said no before: Android doesn't ask again, only its own settings can change it.
                        if (!ok) try {
                            phone.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + phone.packageName)))
                        } catch (_: Exception) { }
                    }
                    GroupCard {
                        if (!mic && android.os.Build.VERSION.SDK_INT >= 33) LinkRow("Say where you want to go", "Allow the microphone to search by voice in the car, in the language of the country you are in", LfIcons.Search) { askMic.launch(android.Manifest.permission.RECORD_AUDIO) }
                        LinkRow("Buttons at the top right", "Which round buttons the start screen in the car has, and their order", LfIcons.Car) { editCarButtons = true }
                        ToggleRow("Line up the video picture with the car's sound", "YouTube and NRK in the car. Android Auto plays sound a little late. This holds the picture back by about 0.4 seconds so they match. Turn it off if playback looks choppy", s.carVideoSync) { v -> set { it.copy(carVideoSync = v) } }
                        ToggleRow("Gauges on the driver's display", "In cars that show LionFlow behind the steering wheel: a live dial for charge, eco and power, the battery and the range from your driving, instead of the map. The power is worked out from the speed and the hills", s.clusterBattery) { v -> set { it.copy(clusterBattery = v) } }
                        if (vm.fromPlay) ToggleRow("Phone app hidden while driving", "While Android Auto is connected, the phone shows only a note to use the car's screen. Turn it off to use the app on the phone too, e.g. as a passenger or in another car", s.carHidesPhone) { v -> set { it.copy(carHidesPhone = v) } }
                        ToggleRow("Plain lists in the car", "For cars whose screen can't be touched (a dial or a touchpad instead). Android Auto's own tiles and lists are shown in place of the screens LionFlow draws. Takes effect the next time the car connects", s.carPlain, showDivider = false) { v -> set { it.copy(carPlain = v) } }
                    }
                    Text(
                        if (vm.fromPlay) "Installed from Google Play, so LionFlow shows up in Android Auto's app launcher."
                        else "Android Auto only shows LionFlow when it's installed from Google Play (internal test link).",
                        style = Type.tiny, color = c.muted, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
                "about" -> {
                    GroupCard {
                        LinkRow("What's new", "Everything added and fixed, version by version", LfIcons.Bolt) { vm.loadReleases(); showChanges = true }
                        LinkRow("Send feedback", "Ideas, problems or bugs, straight to the developer", LfIcons.Mail, last = true) { showFeedback = true }
                    }
                    if (showChanges) androidx.compose.material3.AlertDialog(
                        onDismissRequest = { showChanges = false }, containerColor = c.card,
                        title = { Text("What's new", color = c.text) },
                        text = {
                            if (vm.releases.isEmpty()) Text("Loading…", style = Type.small, color = c.muted)
                            else ChangeList(vm.releases, Modifier.heightIn(max = 480.dp))
                        },
                        confirmButton = { androidx.compose.material3.TextButton(onClick = { showChanges = false }) { Text("Close", color = c.muted) } },
                    )
                    if (vm.fromPlay) {
                        GroupCard {
                            LinkRow("Updates come from Google Play", "You have ${BuildConfig.VERSION_NAME}. Installed from Play, so Android Auto trusts it", LfIcons.Download) { }
                        }
                    } else {
                        GroupCard {
                            LinkRow(
                                if (ui.update != null) "Install ${ui.update?.tag}" else "Check for updates",
                                ui.updateStatus ?: "You have ${BuildConfig.VERSION_NAME}",
                                LfIcons.Download,
                            ) { if (ui.update != null) { if (ui.needsInstallPermission) platform.openInstallPermission() else vm.installUpdate() } else vm.checkForUpdate(force = true) }
                            ToggleRow("Check for updates when the app opens", "Shows a popup when a new version is ready. Only versions signed with LionFlow's key are installed", s.autoUpdate, showDivider = false) { v -> set { it.copy(autoUpdate = v) } }
                        }
                    }

                    SectionTitle("Support LionFlow")
                    GroupCard {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("LionFlow is free, has no ads and never will. It's made in my spare time. If it makes your Peugeot a bit nicer to live with, a small donation helps keep it going. Thank you! ☕", style = Type.small, color = c.text2)
                            no.lionflow.app.ui.components.PrimaryButton("Support my work", Modifier.fillMaxWidth()) {
                                platform.openUrl("https://ko-fi.com/thocubeat")
                            }
                        }
                    }
                }
            }
            }
        }
    } }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = c.text, unfocusedTextColor = c.text, focusedBorderColor = c.accentInk, unfocusedBorderColor = c.line2,
        focusedLabelColor = c.accentInk, unfocusedLabelColor = c.muted, cursorColor = c.accentInk,
    )
    if (editName) {
        var name by remember { mutableStateOf(s.carName) }
        AlertDialog(
            onDismissRequest = { editName = false }, containerColor = c.card,
            title = { Text("Car name", color = c.text) },
            text = { OutlinedTextField(name, { name = it.take(24) }, singleLine = true, colors = fieldColors) },
            confirmButton = { TextButton(onClick = { set { it.copy(carName = name.trim().ifEmpty { "My " + no.lionflow.app.model.Brands.current.display }) }; editName = false }) { Text("Save", color = c.accentInk) } },
            dismissButton = { TextButton(onClick = { editName = false }) { Text("Cancel", color = c.muted) } },
        )
    }
    if (editNobil) {
        var key by remember { mutableStateOf(s.nobilKey) }
        AlertDialog(
            onDismissRequest = { editNobil = false }, containerColor = c.card,
            title = { Text("NOBIL API key", color = c.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Chargers come from NOBIL, the official Nordic charging-station database. Ask for a free key, then paste it here.", style = Type.small, color = c.muted)
                    Text("Open info.nobil.no/api", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk,
                        modifier = Modifier.clickable { platform.openUrl("https://info.nobil.no/api") })
                    OutlinedTextField(key, { key = it.trim() }, singleLine = true, label = { Text("API key") }, colors = fieldColors)
                }
            },
            confirmButton = { TextButton(onClick = { set { it.copy(nobilKey = key) }; editNobil = false; vm.loadChargers() }) { Text("Save", color = c.accentInk) } },
            dismissButton = { TextButton(onClick = { editNobil = false }) { Text("Cancel", color = c.muted) } },
        )
    }
    if (editBattery) {
        var txt by remember { mutableStateOf(if (s.batteryKwh > 0) kwhText(s.batteryKwh) else "") }
        AlertDialog(
            onDismissRequest = { editBattery = false }, containerColor = c.card,
            title = { Text("Battery size", color = c.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Usable capacity in kWh. Leave empty to use what the car reports. Examples: E-5008 73 kWh, e-208/e-2008 46–51 kWh, plug-in hybrids about 10–12 kWh.", style = Type.small, color = c.muted)
                    OutlinedTextField(txt, { txt = it.replace(',', '.').filter { ch -> ch.isDigit() || ch == '.' }.take(5) }, singleLine = true, label = { Text("kWh") }, colors = fieldColors,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal))
                }
            },
            // The trips are worked out again with the new size.
            confirmButton = { TextButton(onClick = { val v = txt.toDoubleOrNull()?.takeIf { it in 10.0..200.0 } ?: 0.0; set { it.copy(batteryKwh = v) }; editBattery = false; vm.loadTrips() }) { Text("Save", color = c.accentInk) } },
            dismissButton = { TextButton(onClick = { editBattery = false }) { Text("Cancel", color = c.muted) } },
        )
    }
    if (editCarButtons) CarButtonsEditor(vm, ui, s) { editCarButtons = false }
    if (showFeedback) FeedbackDialog(vm, fieldColors) { showFeedback = false }
    askRestore?.let { uri ->
        AlertDialog(
            onDismissRequest = { askRestore = null }, containerColor = c.card,
            title = { Text("Restore from backup", color = c.text) },
            text = { Text("Replaces the app's settings and data on this phone with the ones in the backup. The app then starts again. Sign in afterwards if asked.", style = Type.small, color = c.text2) },
            confirmButton = { TextButton(onClick = {
                askRestore = null
                val ok = try { no.lionflow.app.model.Backup.restore(ctx, uri) } catch (_: Exception) { false }
                if (!ok) vm.toastText("That isn't a LionFlow backup")
            }) { Text("Restore", color = c.accentInk) } },
            dismissButton = { TextButton(onClick = { askRestore = null }) { Text("Cancel", color = c.muted) } },
        )
    }
    if (confirmClearTrips) {
        AlertDialog(
            onDismissRequest = { confirmClearTrips = false }, containerColor = c.card,
            title = { Text("Delete saved trip history?", color = c.text) },
            text = { Text("Trips Peugeot no longer has will be gone for good.", style = Type.small, color = c.text2) },
            confirmButton = { TextButton(onClick = { no.lionflow.app.data.TripHistory.clear(ctx); confirmClearTrips = false; vm.loadTrips() }) { Text("Delete", color = c.danger) } },
            dismissButton = { TextButton(onClick = { confirmClearTrips = false }) { Text("Keep", color = c.muted) } },
        )
    }
    if (showLog) {
        val text = vm.commandLog()
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { showLog = false }, containerColor = c.card,
            title = { Text("Command & error log", color = c.text) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(text, style = Type.tiny.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp), color = c.text2)
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)) }) { Text("Copy", color = c.accentInk) } },
            dismissButton = { TextButton(onClick = { showLog = false }) { Text("Close", color = c.muted) } },
        )
    }
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false }, containerColor = c.card,
            title = { Text("Sign out?", color = c.text) },
            text = { Text("This removes your Peugeot session and remote-control setup from this phone.", color = c.muted) },
            confirmButton = { TextButton(onClick = { confirmSignOut = false; vm.signOut() }) { Text("Sign out", color = c.danger) } },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel", color = c.muted) } },
        )
    }
}

/** One row of the Settings menu, and the page it opens. */
private class SettingsPage(val id: String, val title: String, val subtitle: String, val icon: ImageVector)

private fun settingsPages(charging: Boolean): List<SettingsPage> = listOf(
    SettingsPage("car", "Car & account", "Name, your cars and accounts", LfIcons.Car),
    SettingsPage("look", "Appearance", "Dark mode, accent colour and language", LfIcons.Sun),
    SettingsPage("home", "Home screens", "The cards on Home, the watch and Android Auto", LfIcons.Home),
    SettingsPage("units", "Units", if (charging) "Distance, temperature, clock, currency and battery size" else "Distance, temperature, clock and currency", LfIcons.Gear),
    SettingsPage("notify", "Notifications", "Charging, pre-heating, doors, battery and service", LfIcons.Bolt),
    SettingsPage("security", "Security & remote control", "Fingerprint, confirmations, remote control and the log", LfIcons.Shield),
    SettingsPage("data", "Driving data", "Backup, import and export, trip history, waking the car and route tracking", LfIcons.Route),
    SettingsPage("doors", "Integrations", "Garage doors and gates", LfIcons.Garage),
    SettingsPage("auto", "Android Auto", "Buttons in the car, video and plain lists", LfIcons.Car),
    SettingsPage("about", "About LionFlow", "What's new, updates, feedback and support", LfIcons.Bulb),
)

@Composable
private fun DropdownRow(title: String, subtitle: String, options: List<Pair<Int, String>>, selected: Int, onSelect: (Int) -> Unit) {
    val c = LocalLf.current
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { open = true }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.label, color = c.text)
                Text(subtitle, style = Type.tiny, color = c.muted)
            }
            Text(no.lionflow.app.ui.l10n.L10n.tr(options.firstOrNull { it.first == selected }?.second ?: "Never") + " ▾", style = Type.label, color = c.accentInk, modifier = Modifier.padding(start = 12.dp))
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (v, label) ->
                androidx.compose.material3.DropdownMenuItem(text = { Text(label, style = Type.body, color = c.text) }, onClick = { open = false; onSelect(v) })
            }
        }
    }
}

@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
private fun SegRow(title: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val c = LocalLf.current
    // Wraps the buttons below the title when both don't fit, instead of squeezing the title to one letter per line.
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = Type.label, color = c.text, maxLines = 1, modifier = Modifier.align(Alignment.CenterVertically).padding(end = 12.dp))
        Segmented(options, selected, onSelect = onSelect)
    }
}

/** One of the languages to pick. Their own names are shown as they are, so you can always find yours. */
@Composable
private fun LanguageDialog(title: String, about: String?, all: List<Pair<String, String>>, now: String, close: () -> Unit, pick: (String) -> Unit) {
    val c = LocalLf.current
    AlertDialog(
        onDismissRequest = close, containerColor = c.card,
        title = { Text(title, color = c.text) },
        text = {
            // Scrolls: on a phone the list is taller than the dialog, and the last languages were cut off.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (about != null) Text(about, style = Type.small, color = c.muted, modifier = Modifier.padding(bottom = 8.dp))
                all.forEach { (code, name) ->
                    Row(Modifier.fillMaxWidth().clickable { pick(code); close() }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Text(name, style = Type.body.copy(fontWeight = if (code == now) FontWeight.SemiBold else FontWeight.Normal),
                            color = if (code == now) c.accentInk else c.text, modifier = Modifier.weight(1f))
                        if (code == now) Text("✓", color = c.accentInk)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = c.muted) } },
    )
}

@Composable
private fun LinkRow(title: String, subtitle: String, icon: ImageVector, last: Boolean = false, translate: Boolean = true, onClick: () -> Unit) {
    val c = LocalLf.current
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(c.raised), contentAlignment = Alignment.Center) { LfIcon(icon, c.text2, 18.dp) }
            Column(Modifier.weight(1f)) {
                if (translate) Text(title, style = Type.label, color = c.text) else androidx.compose.material3.Text(title, style = Type.label, color = c.text)
                Text(subtitle, style = Type.tiny, color = c.muted)
            }
            LfIcon(LfIcons.Chevron, c.muted, 16.dp)
        }
        if (!last) Divider()
    }
}

/**
 * Release notes as points: a line starting with "-" or "*" starts a point, and the lines after it (the notes are
 * wrapped at a fixed width) belong to it until the next point or an empty line. Text outside points comes as
 * paragraphs. Each entry: the text, and whether it is a point.
 */
internal fun notePoints(notes: String): List<Pair<String, Boolean>> {
    val out = ArrayList<Pair<String, Boolean>>()
    var cur: StringBuilder? = null
    var bullet = false
    fun flush() { cur?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it to bullet }; cur = null }
    for (raw in notes.lines()) {
        val line = raw.trim()
        when {
            line.isEmpty() -> flush()
            line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ") -> { flush(); cur = StringBuilder(line.substring(2).trim()); bullet = true }
            // The first line is a heading of its own.
            out.isEmpty() && cur == null -> { cur = StringBuilder(line); bullet = false; flush() }
            cur == null -> { cur = StringBuilder(line); bullet = false }
            else -> cur!!.append(' ').append(line)
        }
    }
    flush()
    return out
}

/** How many points of a release are shown before "Show more". */
private const val SHORT_POINTS = 5

/**
 * Releases, newest first: version, heading and the notes as short points. The installed version is marked. A release
 * with many or long points is cut short until "Show more" is tapped.
 */
@Composable
fun ChangeList(list: List<no.lionflow.app.update.Release>, modifier: Modifier = Modifier) {
    val c = LocalLf.current
    Column(modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        list.forEach { r ->
            androidx.compose.runtime.key(r.versionCode) {
                val points = remember(r.notes) { notePoints(r.notes) }
                val heading = points.firstOrNull()?.takeIf { !it.second }?.first
                val rest = (if (heading != null) points.drop(1) else points).map { it.first }
                val long = rest.size > SHORT_POINTS || rest.any { it.length > 120 }
                var all by remember { mutableStateOf(false) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val mine = r.versionCode == BuildConfig.VERSION_CODE
                    androidx.compose.material3.Text(r.name + if (mine) "  ·  " + no.lionflow.app.ui.l10n.L10n.tr("installed") else "",
                        style = Type.label, color = if (mine) c.accentInk else c.text)
                    if (heading != null) androidx.compose.material3.Text(heading, style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.text,
                        maxLines = if (all) Int.MAX_VALUE else 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    (if (all) rest else rest.take(SHORT_POINTS)).forEach { text ->
                        Row {
                            androidx.compose.material3.Text("•  ", style = Type.small, color = c.accentInk)
                            androidx.compose.material3.Text(text, style = Type.small, color = c.text2, modifier = Modifier.weight(1f),
                                maxLines = if (all) Int.MAX_VALUE else 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                    if (long) Text(if (all) "Show less" else "Show more", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk,
                        modifier = Modifier.clickable(role = Role.Button) { all = !all }.padding(vertical = 4.dp))
                }
            }
        }
    }
}

/** Feedback to the developer by e-mail, optionally with technical details (no position, names or VIN). */
@Composable
private fun FeedbackDialog(vm: AppViewModel, fieldColors: androidx.compose.material3.TextFieldColors, onClose: () -> Unit) {
    val c = LocalLf.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var msg by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(true) }
    var showDetails by remember { mutableStateOf(false) }
    val tech = remember { vm.techDetails() }
    AlertDialog(
        onDismissRequest = onClose, containerColor = c.card,
        title = { Text("Send feedback", color = c.text) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Write anything: an idea, something that doesn't work, or what happened just before a problem.", style = Type.small, color = c.muted)
                OutlinedTextField(msg, { msg = it.take(5000) }, colors = fieldColors, minLines = 5, modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Your message", color = c.muted) })
                Row(Modifier.fillMaxWidth().clickable(role = Role.Checkbox) { details = !details }, verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(details, { details = it }, colors = androidx.compose.material3.CheckboxDefaults.colors(
                        checkedColor = c.accent, checkmarkColor = c.onAccent, uncheckedColor = c.muted))
                    Column(Modifier.weight(1f)) {
                        Text("Include technical details", style = Type.label, color = c.text)
                        Text("App and Android version, phone and car model, the car's latest battery data and the command & error log. No position, names, e-mail or VIN. The more I get, the easier it is to help.", style = Type.tiny, color = c.muted)
                    }
                }
                if (details) Text(if (showDetails) "Hide what is sent" else "Show what is sent", style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.accentInk,
                    modifier = Modifier.clickable(role = Role.Button) { showDetails = !showDetails }.padding(vertical = 4.dp))
                if (details && showDetails) Text(tech, style = Type.tiny.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp), color = c.text2)
                Text("Opens your e-mail app with everything filled in. Tap send there.", style = Type.tiny, color = c.muted)
            }
        },
        confirmButton = {
            TextButton(enabled = msg.isNotBlank(), onClick = {
                val body = msg.trim() + if (details) "\n\n---- Technical details ----\n$tech" else ""
                val subject = "LionFlow feedback (${no.lionflow.app.BuildConfig.VERSION_NAME})"
                // A "send" with an e-mail-only selector: opens the e-mail app with everything filled in, without the share sheet.
                val mail = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    putExtra(android.content.Intent.EXTRA_EMAIL, arrayOf("antpqth@icloud.com"))
                    putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
                    putExtra(android.content.Intent.EXTRA_TEXT, body)
                    selector = android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:"))
                }
                try { ctx.startActivity(mail); onClose() }
                catch (_: Exception) {
                    try {
                        ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_SENDTO,
                            android.net.Uri.parse("mailto:antpqth@icloud.com?subject=" + android.net.Uri.encode(subject) + "&body=" + android.net.Uri.encode(body.take(6000)))))
                        onClose()
                    } catch (_: Exception) { vm.toastText("No e-mail app found") }
                }
            }) { Text("Send", color = if (msg.isNotBlank()) c.accentInk else c.muted) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel", color = c.muted) } },
    )
}


/** A bar with every light accent colour in order around the colour wheel; drag or tap to pick one. */
@Composable
private fun AccentSlider(hue: Int, onHue: (Int) -> Unit) {
    val stops = remember { (0..360 step 15).map { androidx.compose.ui.graphics.Color(no.lionflow.app.model.AccentColor.fromHue(it % 360).color) } }
    var v by remember(hue) { mutableStateOf(hue.toFloat()) }
    val label = no.lionflow.app.ui.l10n.L10n.tr("Accent colour")
    Box(Modifier.fillMaxWidth().height(40.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(14.dp).clip(RoundedCornerShape(7.dp))
            .background(androidx.compose.ui.graphics.Brush.horizontalGradient(stops)))
        androidx.compose.material3.Slider(
            value = v, valueRange = 0f..359f,
            onValueChange = { v = it; onHue(it.toInt()) },
            colors = androidx.compose.material3.SliderDefaults.colors(
                thumbColor = androidx.compose.ui.graphics.Color(no.lionflow.app.model.AccentColor.fromHue(v.toInt()).color),
                activeTrackColor = androidx.compose.ui.graphics.Color.Transparent,
                inactiveTrackColor = androidx.compose.ui.graphics.Color.Transparent,
            ),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        )
    }
}

/** The colours the car on the map can have, as round buttons. */
@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
private fun PaintRow(selected: String, onSelect: (String) -> Unit) {
    val c = LocalLf.current
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((key, v) in no.lionflow.app.car.NavWorld.PAINTS) {
            val name = no.lionflow.app.ui.l10n.L10n.tr(v.first); val on = key == selected
            // 44 dp to touch, a little smaller to look at.
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).clickable(role = Role.RadioButton) { onSelect(key) }.semantics { contentDescription = name; this.selected = on }, contentAlignment = Alignment.Center) {
                if (on) Box(Modifier.size(42.dp).clip(RoundedCornerShape(21.dp)).background(c.accentInk))
                if (on) Box(Modifier.size(37.dp).clip(RoundedCornerShape(19.dp)).background(c.card))
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(16.dp)).background(c.muted), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(30.dp).clip(RoundedCornerShape(15.dp)).background(androidx.compose.ui.graphics.Color(v.second or (0xFF shl 24))))
                }
            }
        }
    }
}

/** A battery size as typed: "73", or "46.3" with its decimal. */
private fun kwhText(kwh: Double): String =
    if (kwh % 1.0 == 0.0) kwh.toInt().toString() else String.format(java.util.Locale.US, "%.1f", kwh)

/** "Plug-in reminder": on/off, the time, and the battery level below which it reminds. */
@Composable
private fun PlugInReminderRows(s: AppSettings, set: ((AppSettings) -> AppSettings) -> Unit) {
    val c = LocalLf.current
    var pickTime by remember { mutableStateOf(false) }
    var pickPct by remember { mutableStateOf(false) }
    ToggleRow("Plug-in reminder", "At a set time, if the car isn't plugged in and the battery is low", s.notifyPlugIn,
        showDivider = !s.notifyPlugIn) { v -> set { it.copy(notifyPlugIn = v) } }
    if (s.notifyPlugIn) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { pickTime = true }.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Remind at", style = Type.label, color = c.text, modifier = Modifier.weight(1f))
            androidx.compose.material3.Text(no.lionflow.app.ui.l10n.TimeFmt.hm(s.plugInAt / 60, s.plugInAt % 60) + " ▾",
                style = Type.label, color = c.accentInk, modifier = Modifier.padding(start = 12.dp))
        }
        Box {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { pickPct = true }.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("If the battery is below", style = Type.label, color = c.text, modifier = Modifier.weight(1f))
                androidx.compose.material3.Text("${s.plugInBelowPct} % ▾", style = Type.label, color = c.accentInk, modifier = Modifier.padding(start = 12.dp))
            }
            androidx.compose.material3.DropdownMenu(expanded = pickPct, onDismissRequest = { pickPct = false }) {
                listOf(20, 30, 40, 50, 60, 70, 80, 90).forEach { pct ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { androidx.compose.material3.Text("$pct %", style = Type.body, color = c.text) },
                        onClick = { pickPct = false; set { it.copy(plugInBelowPct = pct) } },
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.divider))
    }
    if (pickTime) ClockDialog("Remind at", s.plugInAt, onClose = { pickTime = false }) { m ->
        pickTime = false
        set { it.copy(plugInAt = m) }
    }
}
