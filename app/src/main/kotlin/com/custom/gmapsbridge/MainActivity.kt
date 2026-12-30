package com.custom.gmapsbridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.custom.gmapsbridge.parser.GoogleMapsNotificationParser
import com.custom.gmapsbridge.parser.ManeuverType
import com.custom.gmapsbridge.parser.NavEvent
import com.custom.gmapsbridge.parser.TravelMode
import com.custom.gmapsbridge.server.BridgePreferences
import com.custom.gmapsbridge.server.BridgeSettings
import com.custom.gmapsbridge.server.SpeedUnitMode
import com.custom.gmapsbridge.service.BridgeForegroundService
import com.custom.gmapsbridge.service.BridgeRuntimeState
import com.custom.gmapsbridge.service.BridgeStateHolder
import com.custom.gmapsbridge.service.MapsNotificationListenerService
import com.custom.gmapsbridge.service.MockGpsRouteSimulator
import com.custom.gmapsbridge.service.NavNotificationLogger

class MainActivity : ComponentActivity() {

    private val postNotifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* User responded to notification permission prompt */ }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshTick.value++
        if (granted && BridgePreferences(this).load().serviceEnabled) {
            // Re-start foreground service so Android promotes it to dataSync|location
            BridgeForegroundService.start(this)
        }
    }

    private val refreshTick = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                postNotifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val prefs = BridgePreferences(this)
        if (prefs.load().serviceEnabled && !BridgeStateHolder.state.value.serverRunning) {
            BridgeForegroundService.start(this)
        }
        setContent {
            val darkScheme = darkColorScheme(
                primary = Color(0xFF44FF66),
                onPrimary = Color(0xFF041A09),
                surface = Color(0xFF121716),
                background = Color(0xFF0A0E0D)
            )
            MaterialTheme(colorScheme = darkScheme) {
                val runtime by BridgeStateHolder.state.collectAsState()
                var settings by remember { mutableStateOf(prefs.load()) }
                val tick = refreshTick.value

                BridgeDashboardScreen(
                    runtime = runtime,
                    settings = settings,
                    notificationAccessGranted = remember(tick) { isNotificationListenerEnabled(this) },
                    batteryUnrestricted = remember(tick) { isIgnoringBatteryOptimizations(this) },
                    locationGranted = remember(tick) {
                        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                            PackageManager.PERMISSION_GRANTED
                    },
                    onOpenNotificationAccess = {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    },
                    onRequestBatteryUnrestricted = {
                        requestIgnoreBatteryOptimizations()
                    },
                    onRequestLocationPermission = {
                        locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                    },
                    onOpenMapsNotificationSettings = {
                        openAppNotificationSettings(GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE)
                    },
                    onToggleService = { shouldRun ->
                        settings = prefs.saveServiceEnabled(shouldRun)
                        if (shouldRun) {
                            BridgeForegroundService.start(this)
                        } else {
                            BridgeForegroundService.stop(this)
                        }
                    },
                    onUpdatePort = { newPort ->
                        settings = prefs.savePort(newPort)
                        if (runtime.serverRunning) BridgeForegroundService.start(this)
                    },
                    onToggleBindAll = { bindAll ->
                        settings = prefs.saveBindAll(bindAll)
                        if (runtime.serverRunning) BridgeForegroundService.start(this)
                    },
                    onToggleTls = { useTls ->
                        settings = prefs.saveUseTls(useTls)
                        if (runtime.serverRunning) BridgeForegroundService.start(this)
                    },
                    onRegenerateToken = {
                        settings = prefs.regenerateToken()
                        if (runtime.serverRunning) BridgeForegroundService.start(this)
                    },
                    onClearToken = {
                        settings = prefs.clearToken()
                        if (runtime.serverRunning) BridgeForegroundService.start(this)
                    },
                    onSelectSpeedUnit = { mode ->
                        settings = prefs.saveSpeedUnitMode(mode)
                        BridgeStateHolder.updateHudPreferences(
                            unitMode = settings.speedUnitMode,
                            showSpeedLimit = settings.showSpeedLimit,
                            speedLimitAlertEnabled = settings.speedLimitAlertEnabled,
                            speedLimitMargin = settings.speedLimitMargin
                        )
                    },
                    onToggleShowSpeedLimit = { enabled ->
                        settings = prefs.saveShowSpeedLimit(enabled)
                        BridgeStateHolder.updateHudPreferences(
                            unitMode = settings.speedUnitMode,
                            showSpeedLimit = settings.showSpeedLimit,
                            speedLimitAlertEnabled = settings.speedLimitAlertEnabled,
                            speedLimitMargin = settings.speedLimitMargin
                        )
                    },
                    onToggleSpeedLimitAlert = { enabled ->
                        settings = prefs.saveSpeedLimitAlertEnabled(enabled)
                        BridgeStateHolder.updateHudPreferences(
                            unitMode = settings.speedUnitMode,
                            showSpeedLimit = settings.showSpeedLimit,
                            speedLimitAlertEnabled = settings.speedLimitAlertEnabled,
                            speedLimitMargin = settings.speedLimitMargin
                        )
                    },
                    onSelectSpeedLimitMargin = { margin ->
                        settings = prefs.saveSpeedLimitMargin(margin)
                        BridgeStateHolder.updateHudPreferences(
                            unitMode = settings.speedUnitMode,
                            showSpeedLimit = settings.showSpeedLimit,
                            speedLimitAlertEnabled = settings.speedLimitAlertEnabled,
                            speedLimitMargin = settings.speedLimitMargin
                        )
                    },
                    onCompleteSetupWizard = {
                        settings = prefs.saveSetupCompleted(true)
                        if (!runtime.serverRunning) {
                            settings = prefs.saveServiceEnabled(true)
                            BridgeForegroundService.start(this)
                        }
                    },
                    onToggleLogNotifications = { enabled ->
                        settings = prefs.saveLogNotifications(enabled)
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTick.value++
        val hasLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (hasLocation &&
            BridgeStateHolder.state.value.serverRunning &&
            !BridgeForegroundService.isLocationForegroundActive
        ) {
            BridgeForegroundService.start(this)
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun openAppNotificationSettings(targetPackage: String) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, targetPackage)
        }
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "Open Android Settings > Apps > Google Maps > Notifications", Toast.LENGTH_LONG).show()
        }
    }

    private fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val flat = ComponentName(context, MapsNotificationListenerService::class.java).flattenToString()
        return enabled.contains(flat)
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }
}

private enum class BridgeScreen {
    HOME,
    WIZARD,
    ADVANCED,
    SIMULATOR
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BridgeDashboardScreen(
    runtime: BridgeRuntimeState,
    settings: BridgeSettings,
    notificationAccessGranted: Boolean,
    batteryUnrestricted: Boolean,
    locationGranted: Boolean,
    onOpenNotificationAccess: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onOpenMapsNotificationSettings: () -> Unit,
    onToggleService: (Boolean) -> Unit,
    onUpdatePort: (Int) -> Unit,
    onToggleBindAll: (Boolean) -> Unit,
    onToggleTls: (Boolean) -> Unit,
    onRegenerateToken: () -> Unit,
    onClearToken: () -> Unit,
    onSelectSpeedUnit: (SpeedUnitMode) -> Unit,
    onToggleShowSpeedLimit: (Boolean) -> Unit,
    onToggleSpeedLimitAlert: (Boolean) -> Unit,
    onSelectSpeedLimitMargin: (Int) -> Unit,
    onCompleteSetupWizard: () -> Unit,
    onToggleLogNotifications: (Boolean) -> Unit
) {
    val context = LocalContext.current
    var portField by remember(settings.port) { mutableStateOf(settings.port.toString()) }
    var activeScreen by remember {
        mutableStateOf(
            if (!settings.setupCompleted && (!notificationAccessGranted || !locationGranted || !batteryUnrestricted)) {
                BridgeScreen.WIZARD
            } else {
                BridgeScreen.HOME
            }
        )
    }
    var wizardStep by remember { mutableStateOf(0) }
    var menuExpanded by remember { mutableStateOf(false) }

    val readyCount = listOf(notificationAccessGranted, locationGranted, batteryUnrestricted).count { it }
    val allReady = readyCount == 3

    Scaffold(
        containerColor = Color(0xFF070B09),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF070B09),
                    titleContentColor = Color(0xFFEAF7EF)
                ),
                navigationIcon = {
                    if (activeScreen != BridgeScreen.HOME) {
                        TextButton(onClick = { activeScreen = BridgeScreen.HOME }) {
                            Text("← Back", color = Color(0xFF44FF66), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        }
                    }
                },
                title = {
                    if (activeScreen == BridgeScreen.HOME) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF102418))
                                    .border(1.dp, Color(0xFF235C36), RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "↱",
                                    color = Color(0xFF44FF66),
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text("GMaps Nav HUD", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                Text(
                                    "RayNeo Glasses Companion Bridge",
                                    fontSize = 12.sp,
                                    color = Color(0xFF8AA396)
                                )
                            }
                        }
                    } else {
                        Text(
                            text = when (activeScreen) {
                                BridgeScreen.WIZARD -> "Setup Wizard"
                                BridgeScreen.ADVANCED -> "Advanced Connection"
                                BridgeScreen.SIMULATOR -> "Test & Simulator"
                                BridgeScreen.HOME -> "GMaps Nav HUD"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp
                        )
                    }
                },
                actions = {
                    if (activeScreen == BridgeScreen.HOME) {
                        Box {
                            TextButton(onClick = { menuExpanded = true }) {
                                Text("☰", color = Color(0xFFEAF7EF), fontSize = 22.sp)
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                                containerColor = Color(0xFF121C18)
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Setup Wizard", color = Color(0xFFEAF7EF), fontSize = 14.sp) },
                                    onClick = {
                                        menuExpanded = false
                                        wizardStep = 0
                                        activeScreen = BridgeScreen.WIZARD
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Advanced Connection", color = Color(0xFFEAF7EF), fontSize = 14.sp) },
                                    onClick = {
                                        menuExpanded = false
                                        activeScreen = BridgeScreen.ADVANCED
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Test & Simulator", color = Color(0xFFEAF7EF), fontSize = 14.sp) },
                                    onClick = {
                                        menuExpanded = false
                                        activeScreen = BridgeScreen.SIMULATOR
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (activeScreen == BridgeScreen.WIZARD) {
                SetupWizardContent(
                    step = wizardStep,
                    notificationAccessGranted = notificationAccessGranted,
                    locationGranted = locationGranted,
                    batteryUnrestricted = batteryUnrestricted,
                    onOpenNotificationAccess = onOpenNotificationAccess,
                    onRequestLocationPermission = onRequestLocationPermission,
                    onRequestBatteryUnrestricted = onRequestBatteryUnrestricted,
                    onOpenMapsNotificationSettings = onOpenMapsNotificationSettings,
                    onPrevStep = { if (wizardStep > 0) wizardStep-- },
                    onNextStep = { if (wizardStep < 3) wizardStep++ },
                    onFinish = {
                        onCompleteSetupWizard()
                        activeScreen = BridgeScreen.HOME
                    }
                )
            } else if (activeScreen == BridgeScreen.HOME) {
            // 1. Hero Connection & Bridge Status Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF101915)),
                border = BorderStroke(
                    1.dp,
                    if (runtime.connectedClients > 0) Color(0xFF2A6E40) else Color(0xFF1D2E26)
                )
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            StatusPill(
                                label = when {
                                    !runtime.serverRunning -> "BRIDGE PAUSED"
                                    runtime.connectedClients > 0 -> "GLASSES CONNECTED"
                                    else -> "READY FOR GLASSES"
                                },
                                active = runtime.serverRunning && runtime.connectedClients > 0,
                                warning = !runtime.serverRunning
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = when {
                                    !runtime.serverRunning -> "Turn on the bridge to relay turns"
                                    runtime.connectedClients > 0 -> "Relaying live Google Maps directions"
                                    else -> "Open GMaps Nav HUD on your RayNeo glasses"
                                },
                                fontSize = 13.sp,
                                color = Color(0xFF9EB5A9)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = runtime.serverRunning,
                            onCheckedChange = onToggleService,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color(0xFF061A0C),
                                checkedTrackColor = Color(0xFF44FF66),
                                uncheckedThumbColor = Color(0xFF8AA396),
                                uncheckedTrackColor = Color(0xFF1D2923)
                            )
                        )
                    }

                    if (runtime.serverError != null) {
                        Text(
                            text = "Error: ${runtime.serverError}",
                            color = Color(0xFFFF6B6B),
                            fontSize = 12.sp
                        )
                    }

                    HorizontalDivider(color = Color(0xFF1C2C24))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        MetricTile(
                            label = "Glasses",
                            value = if (runtime.connectedClients > 0) {
                                val ver = runtime.connectedClientVersion
                                if (!ver.isNullOrBlank()) "v$ver" else "${runtime.connectedClients} Active"
                            } else {
                                "Standby"
                            },
                            highlight = runtime.connectedClients > 0
                        )
                        MetricTile(
                            label = "Maps Listener",
                            value = if (runtime.listenerConnected) "Listening" else "Needs Access",
                            highlight = runtime.listenerConnected
                        )
                        MetricTile(
                            label = "Permissions",
                            value = if (allReady) "All Ready" else "$readyCount / 3",
                            highlight = allReady
                        )
                    }
                }
            }

            // 2. Live Glasses HUD Preview Card
            SectionCard(title = "Live Glasses Preview") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF000000))
                        .border(1.dp, Color(0xFF1B4528), RoundedCornerShape(14.dp))
                        .padding(16.dp)
                ) {
                    val evt = runtime.latestEvent
                    when (evt) {
                        is NavEvent.Update -> {
                            val p = evt.payload
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = p.distanceToTurn.ifEmpty { p.maneuver.name },
                                            fontSize = 26.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF44FF66)
                                        )
                                        Text(
                                            text = p.primaryText.ifEmpty { "Continue" },
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFFD9FFE0)
                                        )
                                        if (p.secondaryText.isNotEmpty()) {
                                            Text(
                                                text = p.secondaryText,
                                                fontSize = 12.sp,
                                                color = Color(0xFF4F9E63)
                                            )
                                        }
                                    }
                                    if (p.speedLimit != null || p.currentSpeed != null) {
                                        Column(horizontalAlignment = Alignment.End) {
                                            if (p.speedLimit != null) {
                                                Text(
                                                    text = "LIMIT ${p.speedLimit}",
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = Color(0xFF44FF66),
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                            if (p.currentSpeed != null) {
                                                Text(
                                                    text = "${p.currentSpeed} ${p.speedUnit}",
                                                    fontSize = 12.sp,
                                                    color = Color(0xFF4F9E63),
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }
                                    }
                                }
                                HorizontalDivider(color = Color(0xFF10331A))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = listOf(p.remainingTime, p.remainingDistance, if (p.eta.isNotEmpty()) "ETA ${p.eta}" else "")
                                            .filter { it.isNotEmpty() }
                                            .joinToString("  •  ")
                                            .ifEmpty { "Google Maps Live" },
                                        fontSize = 12.sp,
                                        color = Color(0xFF4F9E63)
                                    )
                                    Text(
                                        text = p.travelMode.name,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFF316B40)
                                    )
                                }
                            }
                        }
                        is NavEvent.Idle -> {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Ready for Google Maps",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFF44FF66)
                                )
                                Text(
                                    text = "Start a route on your phone or Android Auto to project turns onto your glasses.",
                                    fontSize = 12.sp,
                                    color = Color(0xFF4F9E63)
                                )
                            }
                        }
                    }
                }
            }

            // 3. HUD Preferences Card
            SectionCard(title = "HUD Preferences") {
                Text("Speed Units", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color(0xFFEAF7EF))
                Text(
                    text = when (settings.speedUnitMode) {
                        SpeedUnitMode.AUTO -> "Auto-switches between MPH (US) and KM/H (international) via GPS"
                        SpeedUnitMode.MPH -> "Always display speed in miles per hour (MPH)"
                        SpeedUnitMode.KMH -> "Always display speed in kilometers per hour (KM/H)"
                    },
                    fontSize = 12.sp,
                    color = Color(0xFF8AA396)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val unitOptions = listOf(
                        SpeedUnitMode.AUTO to "Auto (GPS)",
                        SpeedUnitMode.MPH to "MPH",
                        SpeedUnitMode.KMH to "KM/H"
                    )
                    for ((mode, label) in unitOptions) {
                        val selected = settings.speedUnitMode == mode
                        if (selected) {
                            Button(
                                onClick = { onSelectSpeedUnit(mode) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF44FF66),
                                    contentColor = Color(0xFF051A0B)
                                ),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                            ) {
                                Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onSelectSpeedUnit(mode) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, Color(0xFF233B2E)),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                            ) {
                                Text(label, fontSize = 12.sp, color = Color(0xFF9EB5A9))
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF192620))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Show Speed Limits (Beta)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color(0xFFEAF7EF))
                        Text(
                            if (settings.showSpeedLimit) "Shows OSM posted speed limits on HUD" else "Off by default • Driving shows live speed only",
                            fontSize = 12.sp,
                            color = Color(0xFF8AA396)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.showSpeedLimit,
                        onCheckedChange = onToggleShowSpeedLimit,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF061A0C),
                            checkedTrackColor = Color(0xFF44FF66),
                            uncheckedThumbColor = Color(0xFF8AA396),
                            uncheckedTrackColor = Color(0xFF1D2923)
                        )
                    )
                }

                if (settings.showSpeedLimit) {
                    val unitLabel = if (settings.speedUnitMode == SpeedUnitMode.KMH) "km/h" else "mph"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Exceed Speed Limit Alert", fontWeight = FontWeight.Medium, fontSize = 13.sp, color = Color(0xFFDCEBE2))
                            Text(
                                if (settings.speedLimitAlertEnabled) {
                                    "Brightens limit & speed at +${settings.speedLimitMargin} $unitLabel over"
                                } else {
                                    "Disabled • Speed limit always dims after 6s"
                                },
                                fontSize = 12.sp,
                                color = Color(0xFF8AA396)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = settings.speedLimitAlertEnabled,
                            onCheckedChange = onToggleSpeedLimitAlert,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color(0xFF061A0C),
                                checkedTrackColor = Color(0xFF44FF66),
                                uncheckedThumbColor = Color(0xFF8AA396),
                                uncheckedTrackColor = Color(0xFF1D2923)
                            )
                        )
                    }

                    if (settings.speedLimitAlertEnabled) {
                        Text(
                            text = "Exceed Margin (+${settings.speedLimitMargin} $unitLabel)",
                            fontSize = 12.sp,
                            color = Color(0xFF8AA396)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            for (margin in listOf(0, 3, 5, 8, 10)) {
                                val selected = settings.speedLimitMargin == margin
                                if (selected) {
                                    Button(
                                        onClick = { onSelectSpeedLimitMargin(margin) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF44FF66),
                                            contentColor = Color(0xFF051A0B)
                                        ),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                                    ) {
                                        Text("+$margin", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { onSelectSpeedLimitMargin(margin) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.dp, Color(0xFF233B2E)),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                                    ) {
                                        Text("+$margin", fontSize = 12.sp, color = Color(0xFF9EB5A9))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Permissions & Setup Card
            SectionCard(title = "Permissions & Setup") {
                ChecklistRow(
                    title = "Notification Access",
                    subtitle = if (notificationAccessGranted) "Captures Google Maps & Android Auto turns" else "Required to read Google Maps directions",
                    ok = notificationAccessGranted,
                    actionLabel = if (notificationAccessGranted) "Settings" else "Grant",
                    onAction = onOpenNotificationAccess
                )
                HorizontalDivider(color = Color(0xFF192620))
                ChecklistRow(
                    title = "Location & Speed",
                    subtitle = if (locationGranted) "GPS speedometer & optional OSM limits enabled" else "Enable for live speedometer & speed limits",
                    ok = locationGranted,
                    actionLabel = if (locationGranted) "Ready" else "Grant",
                    onAction = onRequestLocationPermission
                )
                HorizontalDivider(color = Color(0xFF192620))
                ChecklistRow(
                    title = "Background Battery",
                    subtitle = if (batteryUnrestricted) "Unrestricted during lock screen & Android Auto" else "Set Unrestricted so Android Auto never sleeps",
                    ok = batteryUnrestricted,
                    actionLabel = if (batteryUnrestricted) "Ready" else "Fix",
                    onAction = onRequestBatteryUnrestricted
                )
                HorizontalDivider(color = Color(0xFF192620))
                ChecklistRow(
                    title = "Google Maps Alerts",
                    subtitle = "Keep Navigation channel unmuted while driving",
                    ok = true,
                    actionLabel = "Check",
                    onAction = onOpenMapsNotificationSettings
                )
            }
            } else if (activeScreen == BridgeScreen.ADVANCED) {
            // Advanced Connection Settings Page (opened from top-right ☰ menu)
            SectionCard(title = "WebSocket Server") {
                Text(
                    text = settings.endpointUrl,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    color = Color(0xFF44FF66)
                )
                Text(
                    text = "Debug HTTP: ${if (settings.useTls) "https" else "http"}://${settings.displayHost}:${settings.port}/health & /state",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Color(0xFF8AA396)
                )
                HorizontalDivider(color = Color(0xFF192620))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = portField,
                        onValueChange = { portField = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        portField.toIntOrNull()?.let { onUpdatePort(it) }
                    }) {
                        Text("Apply")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Bind 0.0.0.0 (LAN / PC Emulator)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("Off = 127.0.0.1 loopback only", fontSize = 11.sp, color = Color(0xFF8AA396))
                    }
                    Switch(checked = settings.bindAllInterfaces, onCheckedChange = onToggleBindAll)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TLS Mode (wss://)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("Self-signed cert with SHA-256 pinning", fontSize = 11.sp, color = Color(0xFF8AA396))
                    }
                    Switch(checked = settings.useTls, onCheckedChange = onToggleTls)
                }

                if (settings.useTls && runtime.tlsFingerprint != null) {
                    Text("TLS SHA-256 Fingerprint", fontSize = 12.sp, color = Color(0xFF8AA396))
                    Text(
                        text = runtime.tlsFingerprint,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                    OutlinedButton(onClick = {
                        copyToClipboard(context, "TLS SHA-256", runtime.tlsFingerprint)
                    }) {
                        Text("Copy SHA-256")
                    }
                }

                HorizontalDivider(color = Color(0xFF192620))
                Text("Shared Auth Token (Optional)", fontSize = 12.sp, color = Color(0xFF8AA396))
                Text(
                    text = settings.authToken.ifBlank { "Disabled (zero-config localhost)" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = if (settings.authToken.isBlank()) Color(0xFF8AA396) else Color.White
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (settings.authToken.isBlank()) {
                        OutlinedButton(
                            onClick = onRegenerateToken,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text("Enable Token", fontSize = 12.sp, maxLines = 1)
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                copyToClipboard(context, "Bridge Auth Token", settings.authToken)
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text("Copy", fontSize = 12.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onRegenerateToken,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text("Regenerate", fontSize = 12.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onClearToken,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text("Disable", fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
            } else {
            // Test & Simulator Page (opened from top-right ☰ menu)
            if (BuildConfig.DEBUG) {
                val mockGps by MockGpsRouteSimulator.state.collectAsState()
                SectionCard(title = "Mock GPS Route (Debug Only)") {
                    Text(
                        text = mockGps.statusText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (mockGps.running) Color(0xFF44FF66) else Color(0xFFDCEBE2)
                    )
                    Text(
                        text = "Feeds live 1 Hz mock GPS fixes into Android so real Google Maps navigates at your desk.",
                        fontSize = 12.sp,
                        color = Color(0xFF8AA396)
                    )
                    if (mockGps.error != null) {
                        Text(
                            text = mockGps.error ?: "",
                            fontSize = 12.sp,
                            color = Color(0xFFFFB74D)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val presets = listOf(
                            3 to "3 Walk",
                            12 to "12 Bike",
                            30 to "30 City",
                            42 to "42 Fast",
                            65 to "65 Hwy"
                        )
                        for ((mph, label) in presets) {
                            val selected = mockGps.speedMph == mph
                            if (selected) {
                                Button(
                                    onClick = { MockGpsRouteSimulator.setSpeedMph(mph) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF44FF66),
                                        contentColor = Color(0xFF051A0B)
                                    ),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp)
                                ) {
                                    Text(label, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { MockGpsRouteSimulator.setSpeedMph(mph) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, Color(0xFF233B2E)),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp)
                                ) {
                                    Text(label, fontSize = 10.sp, color = Color(0xFF9EB5A9), maxLines = 1)
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (mockGps.running) {
                                    MockGpsRouteSimulator.stop()
                                } else {
                                    MockGpsRouteSimulator.start(context)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (mockGps.running) Color(0xFF4A1E1E) else Color(0xFF44FF66),
                                contentColor = if (mockGps.running) Color(0xFFFF8A80) else Color(0xFF051A0B)
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = if (mockGps.running) "Stop Mock GPS" else "Start Mock GPS",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                val navUri = Uri.parse(
                                    "google.navigation:q=${MockGpsRouteSimulator.DEST_LAT},${MockGpsRouteSimulator.DEST_LON}"
                                )
                                val mapIntent = Intent(Intent.ACTION_VIEW, navUri).apply {
                                    setPackage(GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE)
                                }
                                runCatching { context.startActivity(mapIntent) }.onFailure {
                                    Toast.makeText(context, "Could not launch Google Maps", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Color(0xFF233B2E)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Text("Launch Maps", fontSize = 12.sp, color = Color(0xFFEAF7EF), maxLines = 1)
                        }
                    }
                    if (mockGps.error != null) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                                }.onFailure {
                                    Toast.makeText(context, "Open Settings -> Developer options", Toast.LENGTH_LONG).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Color(0xFF4A3B1E))
                        ) {
                            Text("Open Developer Options (Select Mock Location App)", fontSize = 12.sp, color = Color(0xFFFFB74D))
                        }
                    }
                }
            }

            var logRefreshTick by remember { mutableStateOf(0) }
            val logCount = remember(logRefreshTick, runtime.latestRaw) {
                NavNotificationLogger.entryCount(context)
            }
            val recentLogs = remember(logRefreshTick, runtime.latestRaw) {
                NavNotificationLogger.readRecentLines(context, limit = 8)
            }

            SectionCard(title = "Navigation Notification Logger") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Log Google Maps Texts", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color(0xFFEAF7EF))
                        Text(
                            text = if (settings.logNotifications) {
                                "Recording locally • $logCount unique event(s)"
                            } else {
                                "Off • Enable to record real commutes for parser fixes ($logCount saved)"
                            },
                            fontSize = 12.sp,
                            color = Color(0xFF8AA396)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.logNotifications,
                        onCheckedChange = onToggleLogNotifications,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF061A0C),
                            checkedTrackColor = Color(0xFF44FF66),
                            uncheckedThumbColor = Color(0xFF8AA396),
                            uncheckedTrackColor = Color(0xFF1D2923)
                        )
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val data = NavNotificationLogger.readAll(context)
                            if (data.isBlank()) {
                                Toast.makeText(context, "No logged notifications yet", Toast.LENGTH_SHORT).show()
                            } else {
                                copyToClipboard(context, "GMaps Nav Log", data)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Text("Copy Log", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            val data = NavNotificationLogger.readAll(context)
                            if (data.isBlank()) {
                                Toast.makeText(context, "No logged notifications yet", Toast.LENGTH_SHORT).show()
                            } else {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "GMaps Nav HUD Notification Log")
                                    putExtra(Intent.EXTRA_TEXT, data)
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share Navigation Log"))
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Text("Share", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            NavNotificationLogger.clear(context)
                            logRefreshTick++
                            Toast.makeText(context, "Log cleared", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Text("Clear", fontSize = 12.sp, maxLines = 1)
                    }
                }

                if (recentLogs.isNotEmpty()) {
                    HorizontalDivider(color = Color(0xFF192620))
                    Text("Recent Captured Events (newest first):", fontSize = 11.sp, color = Color(0xFF8AA396))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF070B09))
                            .border(1.dp, Color(0xFF192620), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            text = recentLogs.joinToString("\n\n"),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = Color(0xFFB5C7BE)
                        )
                    }
                }
            }

            SectionCard(title = "Desk Simulator (No Car Needed)") {
                runtime.latestRaw?.let { raw ->
                    Text("Last Raw Maps Notification:", fontSize = 11.sp, color = Color(0xFF8AA396))
                    Text(
                        text = "title=${raw.title}\ntext=${raw.text}\nsubText=${raw.subText}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFB5C7BE)
                    )
                    HorizontalDivider(color = Color(0xFF192620))
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SimButton("Left 300 ft") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.LEFT,
                            distanceToTurn = "300 ft",
                            primaryText = "Bellevue Way NE",
                            secondaryText = "Use left 2 lanes",
                            remainingTime = "12 min",
                            remainingDistance = "4.8 mi",
                            eta = "11:40 PM",
                            currentSpeed = 28,
                            speedLimit = 25
                        )
                    }
                    SimButton("Right 0.2 mi") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.RIGHT,
                            distanceToTurn = "0.2 mi",
                            primaryText = "NE 8th St",
                            secondaryText = "Keep right at the fork",
                            remainingTime = "14 min",
                            remainingDistance = "6.2 mi",
                            eta = "11:42 PM",
                            currentSpeed = 34,
                            speedLimit = 35
                        )
                    }
                    SimButton("Slight Left") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.SLIGHT_LEFT,
                            distanceToTurn = "500 ft",
                            primaryText = "SR-520 W Ramp",
                            secondaryText = "Keep left at the split",
                            remainingTime = "18 min",
                            remainingDistance = "9.1 mi",
                            eta = "11:46 PM",
                            currentSpeed = 52,
                            speedLimit = 50
                        )
                    }
                    SimButton("Slight Right") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.SLIGHT_RIGHT,
                            distanceToTurn = "450 ft",
                            primaryText = "Mercer St",
                            secondaryText = "Bear right toward I-5",
                            remainingTime = "10 min",
                            remainingDistance = "3.4 mi",
                            eta = "11:38 PM",
                            currentSpeed = 32,
                            speedLimit = 35
                        )
                    }
                    SimButton("Sharp Left") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.SHARP_LEFT,
                            distanceToTurn = "200 ft",
                            primaryText = "4th Ave N",
                            secondaryText = "Sharp left ahead",
                            remainingTime = "6 min",
                            remainingDistance = "1.8 mi",
                            eta = "11:34 PM",
                            currentSpeed = 22,
                            speedLimit = 25
                        )
                    }
                    SimButton("Sharp Right") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.SHARP_RIGHT,
                            distanceToTurn = "250 ft",
                            primaryText = "Pine St",
                            secondaryText = "Sharp right onto Pine St",
                            remainingTime = "7 min",
                            remainingDistance = "2.1 mi",
                            eta = "11:35 PM",
                            currentSpeed = 24,
                            speedLimit = 25
                        )
                    }
                    SimButton("Straight 1.2 mi") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.STRAIGHT,
                            distanceToTurn = "1.2 mi",
                            primaryText = "Continue on I-405 N",
                            secondaryText = "Stay in middle lanes",
                            remainingTime = "21 min",
                            remainingDistance = "15.4 mi",
                            eta = "11:49 PM",
                            currentSpeed = 62,
                            speedLimit = 60
                        )
                    }
                    SimButton("Roundabout 2nd Exit") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.ROUNDABOUT,
                            distanceToTurn = "400 ft",
                            primaryText = "Take 2nd exit onto Main St",
                            secondaryText = "Toward Downtown",
                            remainingTime = "9 min",
                            remainingDistance = "3.0 mi",
                            eta = "11:37 PM",
                            currentSpeed = 21,
                            speedLimit = 25
                        )
                    }
                    SimButton("Highway Exit 0.5 mi") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.EXIT_RIGHT,
                            distanceToTurn = "0.5 mi",
                            primaryText = "Exit 13B • I-405 N",
                            secondaryText = "Keep right for exit ramp",
                            remainingTime = "16 min",
                            remainingDistance = "11.0 mi",
                            eta = "11:44 PM",
                            currentSpeed = 64,
                            speedLimit = 65
                        )
                    }
                    SimButton("Left Exit 800 ft") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.EXIT_LEFT,
                            distanceToTurn = "800 ft",
                            primaryText = "Left Exit • WA-520 W",
                            secondaryText = "Use left lane to exit",
                            remainingTime = "15 min",
                            remainingDistance = "8.7 mi",
                            eta = "11:43 PM",
                            currentSpeed = 58,
                            speedLimit = 60
                        )
                    }
                    SimButton("Merge I-90 E") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.MERGE,
                            distanceToTurn = "0.3 mi",
                            primaryText = "Merge onto I-90 E",
                            secondaryText = "Toward Spokane",
                            remainingTime = "24 min",
                            remainingDistance = "19.2 mi",
                            eta = "11:52 PM",
                            currentSpeed = 55,
                            speedLimit = 60
                        )
                    }
                    SimButton("U-Turn Left") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.U_TURN_LEFT,
                            distanceToTurn = "350 ft",
                            primaryText = "Make a U-turn",
                            secondaryText = "At 116th Ave NE",
                            remainingTime = "13 min",
                            remainingDistance = "5.1 mi",
                            eta = "11:41 PM",
                            currentSpeed = 18,
                            speedLimit = 30
                        )
                    }
                    SimButton("Ferry") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.FERRY,
                            distanceToTurn = "0.4 mi",
                            primaryText = "Seattle–Bainbridge Ferry",
                            secondaryText = "Enter ferry holding lane",
                            remainingTime = "48 min",
                            remainingDistance = "10.6 mi",
                            eta = "12:16 AM"
                        )
                    }
                    SimButton("Walk 150 ft") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.LEFT,
                            distanceToTurn = "150 ft",
                            primaryText = "Crosswalk • Pine St",
                            secondaryText = "Walk north toward park",
                            remainingTime = "12 min",
                            remainingDistance = "0.6 mi",
                            eta = "11:40 PM",
                            travelMode = TravelMode.WALKING
                        )
                    }
                    SimButton("Cycle 0.2 mi") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.SLIGHT_RIGHT,
                            distanceToTurn = "0.2 mi",
                            primaryText = "Burke-Gilman Bike Path",
                            secondaryText = "Stay on bike trail",
                            remainingTime = "16 min",
                            remainingDistance = "3.1 mi",
                            eta = "11:44 PM",
                            currentSpeed = 13,
                            travelMode = TravelMode.CYCLING
                        )
                    }
                    SimButton("Transit Bus") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.TRANSIT_BUS,
                            distanceToTurn = "4 stops",
                            primaryText = "Exit: Bellevue TC",
                            secondaryText = "Next: Mercer Island P&R",
                            remainingTime = "18 min",
                            remainingDistance = "5.4 mi",
                            eta = "11:46 PM",
                            travelMode = TravelMode.TRANSIT
                        )
                    }
                    SimButton("Transit Train") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.TRANSIT_TRAIN,
                            distanceToTurn = "3 stops",
                            primaryText = "Exit: Westlake Station",
                            secondaryText = "Now: Capitol Hill Station",
                            remainingTime = "12 min",
                            remainingDistance = "3.8 mi",
                            eta = "11:50 PM",
                            travelMode = TravelMode.TRANSIT
                        )
                    }
                    SimButton("Metric 300 m") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.RIGHT,
                            distanceToTurn = "300 m",
                            primaryText = "Robson St",
                            secondaryText = "Keep right",
                            remainingTime = "14 min",
                            remainingDistance = "8.4 km",
                            eta = "11:42 PM",
                            currentSpeed = 58,
                            speedLimit = 50,
                            speedUnit = "km/h"
                        )
                    }
                    SimButton("Arrive") {
                        BridgeStateHolder.simulateTurn(
                            maneuver = ManeuverType.ARRIVE,
                            distanceToTurn = "50 ft",
                            primaryText = "Destination on the right",
                            secondaryText = "10500 NE 8th St",
                            remainingTime = "0 min",
                            remainingDistance = "50 ft",
                            eta = "11:42 PM"
                        )
                    }
                    OutlinedButton(onClick = { BridgeStateHolder.toggleSimulatedDim() }) {
                        Text("Dim / Brighten")
                    }
                    OutlinedButton(onClick = { BridgeStateHolder.simulateIdle() }) {
                        Text("Clear / Idle")
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun SetupWizardContent(
    step: Int,
    notificationAccessGranted: Boolean,
    locationGranted: Boolean,
    batteryUnrestricted: Boolean,
    onOpenNotificationAccess: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onOpenMapsNotificationSettings: () -> Unit,
    onPrevStep: () -> Unit,
    onNextStep: () -> Unit,
    onFinish: () -> Unit
) {
    val totalSteps = 4
    val progress = (step + 1) / totalSteps.toFloat()

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "STEP ${step + 1} OF $totalSteps",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    color = Color(0xFF44FF66)
                )
                Text(
                    text = when (step) {
                        0 -> "Required"
                        1, 2 -> "Recommended"
                        else -> "Almost Done"
                    },
                    fontSize = 11.sp,
                    color = Color(0xFF8AA396)
                )
            }
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp)),
                color = Color(0xFF44FF66),
                trackColor = Color(0xFF1A2922)
            )
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF101915)),
            border = BorderStroke(1.dp, Color(0xFF1E3329))
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (step) {
                    0 -> {
                        StatusPill(
                            label = if (notificationAccessGranted) "GRANTED" else "ACTION NEEDED",
                            active = notificationAccessGranted,
                            warning = !notificationAccessGranted
                        )
                        Text(
                            text = "Enable Notification Access",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFEAF7EF)
                        )
                        Text(
                            text = "GMaps Nav HUD reads Google Maps & Android Auto turn notifications locally on your phone to project directions onto your RayNeo glasses.",
                            fontSize = 14.sp,
                            color = Color(0xFF9EB5A9)
                        )
                        Button(
                            onClick = onOpenNotificationAccess,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (notificationAccessGranted) Color(0xFF162C1E) else Color(0xFF44FF66),
                                contentColor = if (notificationAccessGranted) Color(0xFF44FF66) else Color(0xFF051A0B)
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp)
                        ) {
                            Text(
                                text = if (notificationAccessGranted) "Notification Access Granted ✓" else "Open Notification Access",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }
                    }

                    1 -> {
                        StatusPill(
                            label = if (locationGranted) "GRANTED" else "OPTIONAL",
                            active = locationGranted,
                            warning = !locationGranted
                        )
                        Text(
                            text = "Allow Location for Speedometer",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFEAF7EF)
                        )
                        Text(
                            text = "Enables your live GPS speedometer on the glasses, automatic MPH (US) / KM/H (international) switching, and optional OpenStreetMap speed limits.",
                            fontSize = 14.sp,
                            color = Color(0xFF9EB5A9)
                        )
                        Button(
                            onClick = onRequestLocationPermission,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (locationGranted) Color(0xFF162C1E) else Color(0xFF44FF66),
                                contentColor = if (locationGranted) Color(0xFF44FF66) else Color(0xFF051A0B)
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp)
                        ) {
                            Text(
                                text = if (locationGranted) "Location Permission Granted ✓" else "Grant Location Permission",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }
                    }

                    2 -> {
                        StatusPill(
                            label = if (batteryUnrestricted) "UNRESTRICTED" else "RECOMMENDED",
                            active = batteryUnrestricted,
                            warning = !batteryUnrestricted
                        )
                        Text(
                            text = "Keep Bridge Awake in Background",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFEAF7EF)
                        )
                        Text(
                            text = "Setting battery usage to Unrestricted prevents Android from sleeping the bridge when your phone screen locks or while connected to Android Auto.",
                            fontSize = 14.sp,
                            color = Color(0xFF9EB5A9)
                        )
                        Button(
                            onClick = onRequestBatteryUnrestricted,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (batteryUnrestricted) Color(0xFF162C1E) else Color(0xFF44FF66),
                                contentColor = if (batteryUnrestricted) Color(0xFF44FF66) else Color(0xFF051A0B)
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp)
                        ) {
                            Text(
                                text = if (batteryUnrestricted) "Battery Unrestricted ✓" else "Set Battery to Unrestricted",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                        }
                    }

                    else -> {
                        val allGood = notificationAccessGranted && locationGranted && batteryUnrestricted
                        StatusPill(
                            label = if (allGood) "ALL SET" else "READY TO START",
                            active = allGood,
                            warning = !notificationAccessGranted
                        )
                        Text(
                            text = "Verify Google Maps & Finish",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFEAF7EF)
                        )
                        Text(
                            text = "Make sure Google Maps Navigation notifications are enabled and not muted by Driving Do Not Disturb.",
                            fontSize = 14.sp,
                            color = Color(0xFF9EB5A9)
                        )
                        OutlinedButton(
                            onClick = onOpenMapsNotificationSettings,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(0xFF233B2E)),
                            contentPadding = PaddingValues(vertical = 10.dp)
                        ) {
                            Text("Check Google Maps Notifications", color = Color(0xFFEAF7EF), fontSize = 13.sp)
                        }
                        HorizontalDivider(color = Color(0xFF1C2C24))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            WizardSummaryRow("Notification Access", notificationAccessGranted)
                            WizardSummaryRow("Location & Speedometer", locationGranted)
                            WizardSummaryRow("Unrestricted Battery", batteryUnrestricted)
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (step > 0) {
                OutlinedButton(
                    onClick = onPrevStep,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFF233B2E))
                ) {
                    Text("← Back", color = Color(0xFF9EB5A9))
                }
            } else {
                TextButton(onClick = onFinish) {
                    Text("Skip Setup", color = Color(0xFF7A9486), fontSize = 13.sp)
                }
            }

            if (step < totalSteps - 1) {
                val canAdvancePrimary = (step == 0 && notificationAccessGranted) ||
                    (step == 1 && locationGranted) ||
                    (step == 2 && batteryUnrestricted)
                Button(
                    onClick = onNextStep,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (canAdvancePrimary) Color(0xFF44FF66) else Color(0xFF1C2C24),
                        contentColor = if (canAdvancePrimary) Color(0xFF051A0B) else Color(0xFFDCEBE2)
                    )
                ) {
                    Text(
                        text = if (canAdvancePrimary) "Continue →" else "Skip →",
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Button(
                    onClick = onFinish,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF44FF66),
                        contentColor = Color(0xFF051A0B)
                    )
                ) {
                    Text("Finish & Start Bridge", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun WizardSummaryRow(label: String, granted: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 13.sp, color = Color(0xFFDCEBE2))
        Text(
            text = if (granted) "Ready ✓" else "Not set",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (granted) Color(0xFF44FF66) else Color(0xFFFFB74D)
        )
    }
}

@Composable
private fun StatusPill(label: String, active: Boolean, warning: Boolean) {
    val bg = when {
        active -> Color(0xFF13331D)
        warning -> Color(0xFF2E2212)
        else -> Color(0xFF14241C)
    }
    val fg = when {
        active -> Color(0xFF44FF66)
        warning -> Color(0xFFFFB74D)
        else -> Color(0xFF7BE893)
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(fg)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
                color = fg
            )
        }
    }
}

@Composable
private fun MetricTile(label: String, value: String, highlight: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, fontSize = 11.sp, color = Color(0xFF7A9486))
        Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (highlight) Color(0xFF44FF66) else Color(0xFFDCEBE2)
        )
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF101714)),
        border = BorderStroke(1.dp, Color(0xFF1C2B24))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = title.uppercase(),
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                letterSpacing = 1.sp,
                color = Color(0xFF7C9C8B)
            )
            content()
        }
    }
}

@Composable
private fun ChecklistRow(
    title: String,
    subtitle: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (ok) Color(0xFF44FF66) else Color(0xFFFFB74D))
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color(0xFFEAF7EF))
            Text(subtitle, fontSize = 12.sp, color = Color(0xFF8AA396))
        }
        Spacer(Modifier.width(8.dp))
        if (ok) {
            OutlinedButton(
                onClick = onAction,
                border = BorderStroke(1.dp, Color(0xFF233B2E)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp, color = Color(0xFF9EB5A9))
            }
        } else {
            Button(
                onClick = onAction,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF44FF66),
                    contentColor = Color(0xFF051A0B)
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun SimButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF162C1E),
            contentColor = Color(0xFF44FF66)
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

private fun copyToClipboard(context: Context, label: String, value: String) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, value))
    Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
}
