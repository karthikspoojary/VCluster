package com.example.vcluster

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---- Design tokens: dark automotive theme ----
private val Bg = Color(0xFF080E16)
private val Panel = Color(0xFF14232E)
private val Track = Color(0xFF223646)
private val Ink = Color(0xFFFFFFFF)
private val Muted = Color(0xFF94A3B8)
private val Ok = Color(0xFF4ADE80)
private val Accent = Color(0xFF38BDF8)
private val Danger = Color(0xFFEF4444)
private val Warn = Color(0xFFFACC15)
private val PinRed = Color(0xFFEF4444)

private val PanelShape = RoundedCornerShape(24.dp)
private val ButtonShape = RoundedCornerShape(14.dp)

class MainActivity : ComponentActivity() {

    private var pendingAction: (() -> Unit)? = null
    private var pendingNeedsPermission = true

    private val bluetoothPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) {
                BleManager.startScan()
                withLocation(required = false) { SpeedSource.start() }
            } else {
                BleManager.statusText = "Bluetooth permission is needed to find the cluster"
            }
        }

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) SpeedSource.start()
            val action = pendingAction
            val needed = pendingNeedsPermission
            pendingAction = null
            if (action != null) {
                if (granted || !needed) action()
                else Navigator.status = "Location permission is needed for navigation"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val clear = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(clear),
            navigationBarStyle = SystemBarStyle.dark(clear)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        initMaps(applicationContext)
        BleManager.init(applicationContext)
        Navigator.init(applicationContext)
        SpeedSource.init(applicationContext)
        CrashDetector.init(applicationContext)
        TripStats.load(applicationContext)
        if (hasLocationPermission()) SpeedSource.start()
        if (hasBluetoothPermissions()) BleManager.autoConnect()
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent,
                    onPrimary = Bg,
                    background = Bg,
                    onBackground = Ink,
                    surface = Panel,
                    onSurface = Ink,
                    surfaceVariant = Panel,
                    onSurfaceVariant = Muted,
                    outline = Track,
                    error = Danger,
                    onError = Ink
                )
            ) {
                AppRoot(
                    onScan = ::scanWithPermission,
                    onFind = ::findWithLocation,
                    onStartTrip = ::startTripWithPermission,
                    onFindPump = ::findPumpWithLocation,
                    onSaveCar = ::saveCarWithLocation
                )
            }
        }
    }

    private fun bluetoothPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBluetoothPermissions(): Boolean = bluetoothPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    private fun scanWithPermission() {
        val missing = bluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            BleManager.startScan()
            withLocation(required = false) { SpeedSource.start() }   // location is needed for live speed
        } else {
            bluetoothPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun withLocation(required: Boolean, action: () -> Unit) {
        if (hasLocationPermission()) {
            action()
        } else {
            pendingAction = action
            pendingNeedsPermission = required
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun findWithLocation(query: String) =
        withLocation(required = false) { Navigator.findDestination(query) }

    private fun startTripWithPermission(simulate: Boolean) =
        withLocation(required = true) { Navigator.start(simulate) }

    private fun findPumpWithLocation() =
        withLocation(required = false) { Navigator.findNearestPump() }

    private fun saveCarWithLocation() =
        withLocation(required = true) { Navigator.saveParkingHere() }
}

// =====================================================================
// Shell
// =====================================================================

@Composable
private fun AppRoot(
    onScan: () -> Unit,
    onFind: (String) -> Unit,
    onStartTrip: (Boolean) -> Unit,
    onFindPump: () -> Unit,
    onSaveCar: () -> Unit
) {
    var tab by remember { mutableStateOf(0) }
    var devMode by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = Bg, contentColor = Ink) {
        if (Navigator.active) {
            TripScreen()
        } else {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Header(
                    devMode = devMode,
                    onStatusClick = { tab = 0 },
                    onTitleLongPress = { devMode = !devMode }
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    when (tab) {
                        0 -> ClusterTab(onScan, devMode)
                        1 -> DriveTab(onFind, onStartTrip, onFindPump, onSaveCar)
                        2 -> TripTab()
                        else -> DemoTab()
                    }
                }
                TabBar(selected = tab, onSelect = { tab = it })
            }
        }
        CrashDialog()
    }
}

@Composable
private fun Header(devMode: Boolean, onStatusClick: () -> Unit, onTitleLongPress: () -> Unit) {
    val (label, color) = when {
        DemoMode.active -> "Simulated" to Warn
        Demo.running -> "Demo mode" to Warn
        BleManager.state == ConnState.IDLE -> "Not connected" to Muted
        BleManager.state == ConnState.SCANNING -> "Scanning" to Warn
        BleManager.state == ConnState.CONNECTING -> "Connecting" to Warn
        BleManager.state == ConnState.CONNECTED -> "Connected" to Ok
        else -> "Reconnecting" to Warn
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.pointerInput(Unit) {
                detectTapGestures(onLongPress = { onTitleLongPress() })
            },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(36.dp).background(Accent, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                ManeuverIcon(GattSpec.Maneuver.STRAIGHT, Modifier.size(20.dp), Bg)
            }
            Spacer(Modifier.width(10.dp))
            Text("VCluster", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (devMode) {
                Spacer(Modifier.width(10.dp))
                Chip("DEV", Warn)
            }
        }
        Row(
            modifier = Modifier.clickable { onStatusClick() },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(8.dp).background(color, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 14.sp, color = Muted)
        }
    }
}

@Composable
private fun TabBar(selected: Int, onSelect: (Int) -> Unit) {
    Surface(color = Panel, shadowElevation = 8.dp) {
        Row(Modifier.fillMaxWidth()) {
            listOf("Cluster", "Drive", "Trip", "Demo").forEachIndexed { i, label ->
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelect(i) }
                        .padding(vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        Modifier
                            .width(28.dp)
                            .height(3.dp)
                            .background(
                                if (selected == i) Accent else Color.Transparent,
                                RoundedCornerShape(2.dp)
                            )
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        label,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected == i) Accent else Muted
                    )
                }
            }
        }
    }
}

// =====================================================================
// Cluster tab
// =====================================================================

@Composable
private fun ClusterTab(onScan: () -> Unit, devMode: Boolean) {
    if (BleManager.state == ConnState.CONNECTED) ConnectedView(devMode)
    else DisconnectedView(onScan, devMode)
}

@Composable
private fun DisconnectedView(onScan: () -> Unit, devMode: Boolean) {
    val state = BleManager.state
    val busy = state == ConnState.CONNECTING || state == ConnState.RECONNECTING

    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
        ScanVisual(active = busy || state == ConnState.SCANNING)
    }
    Text(
        "Connect your cluster",
        fontSize = 22.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        BleManager.statusText,
        fontSize = 16.sp,
        color = Muted,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
    )

    if (busy) {
        OutlinedButton(
            onClick = { BleManager.disconnect() },
            shape = ButtonShape,
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text("Cancel") }
    } else {
        PrimaryButton(
            text = if (state == ConnState.SCANNING) "Scanning..." else "Scan for cluster",
            enabled = state != ConnState.SCANNING,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            onClick = onScan
        )
    }

    BleManager.devices.forEach { found ->
        Surface(
            color = Panel,
            contentColor = Ink,
            shape = RoundedCornerShape(18.dp),
            shadowElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { BleManager.connect(found) }
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(found.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(found.address, fontSize = 13.sp, color = Muted)
                }
                Text("${found.rssi} dBm", fontSize = 13.sp, color = Muted)
            }
        }
    }

    if (devMode && state == ConnState.IDLE) {
        OutlinedButton(
            onClick = { Demo.start() },
            shape = ButtonShape,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Start demo mode") }
    }
}

@Composable
private fun ScanVisual(active: Boolean) {
    val transition = rememberInfiniteTransition(label = "scan")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart),
        label = "phase"
    )
    Canvas(Modifier.size(150.dp)) {
        val maxR = size.minDimension / 2
        if (active) {
            for (i in 0..2) {
                val p = (phase + i / 3f) % 1f
                drawCircle(
                    Accent.copy(alpha = (1f - p) * 0.5f),
                    radius = maxR * p,
                    style = Stroke(2.dp.toPx())
                )
            }
        } else {
            drawCircle(Track, radius = maxR * 0.9f, style = Stroke(2.dp.toPx()))
            drawCircle(Track, radius = maxR * 0.6f, style = Stroke(2.dp.toPx()))
        }
        drawCircle(if (active) Accent else Muted, radius = 8.dp.toPx())
    }
}

@Composable
private fun ConnectedView(devMode: Boolean) {
    val fuel = BleManager.fuelPercent
    val mv = BleManager.batteryMv
    val fuelLow = GattSpec.isLowFuel(fuel)
    val batteryLow = GattSpec.isLowBattery(mv)
    val fuelColor = when {
        fuel != null && fuel <= 15 -> Danger
        fuel != null && fuel <= 30 -> Warn
        else -> Ok
    }
    val batteryColor = when {
        mv != null && mv < 11_000 -> Danger
        mv != null && mv < 12_000 -> Warn
        else -> Ok
    }
    val (gpsText, gpsColor) = when (SpeedSource.gpsStatus) {
        GpsStatus.UNAVAILABLE -> "GPS unavailable" to Muted
        GpsStatus.STATIONARY -> "GPS: stationary" to Ok
        GpsStatus.MOVING -> "GPS: moving" to Ok
        GpsStatus.SIMULATED -> "Simulated speed" to Warn
    }

    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ArcGauge(
                    modifier = Modifier.weight(1f),
                    fraction = (fuel ?: 0) / 100f,
                    value = if (fuel != null) "$fuel%" else "--",
                    label = "Fuel",
                    color = fuelColor
                )
                ArcGauge(
                    modifier = Modifier.weight(1f),
                    fraction = (((mv ?: 10_000) - 10_000) / 4_000f).coerceIn(0f, 1f),
                    value = if (mv != null) "%.1f V".format(mv / 1000f) else "--",
                    label = "Battery",
                    color = batteryColor
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("${SpeedSource.currentKmh} km/h", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text("Speed", fontSize = 13.sp, color = Muted)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        if (fuel != null) "~${GattSpec.rangeKm(fuel)} km" else "-- km",
                        fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Accent
                    )
                    Text("Range (estimate)", fontSize = 13.sp, color = Muted)
                }
            }
            Text("Range assumes a 40 L tank at 15 km/L, like the cluster.", fontSize = 12.sp, color = Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(gpsText, gpsColor)
                if (BleManager.mapReady) Chip("Map link ready", Ok)
            }
            if (fuelLow || batteryLow) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fuelLow) Chip("Low fuel", Danger)
                    if (batteryLow) Chip("Low battery", Danger)
                }
            }
        }
    }

    if (devMode) TestPanel()

    OutlinedButton(
        onClick = { if (Demo.running) Demo.stop() else BleManager.disconnect() },
        shape = ButtonShape,
        modifier = Modifier.fillMaxWidth().height(52.dp)
    ) { Text(if (Demo.running) "Exit demo mode" else "Disconnect") }
}

@Composable
private fun ArcGauge(
    modifier: Modifier,
    fraction: Float,
    value: String,
    label: String,
    color: Color
) {
    val shown by animateFloatAsState(fraction.coerceIn(0f, 1f), label = "gauge")
    Box(modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) {
            val stroke = 12.dp.toPx()
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val topLeft = Offset(stroke / 2, stroke / 2)
            drawArc(Track, 135f, 270f, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            if (shown > 0f) {
                drawArc(color, 135f, 270f * shown, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text(label, fontSize = 13.sp, color = Muted)
        }
    }
}

/** Developer-only controls to test the write characteristics by hand. */
@Composable
private fun TestPanel() {
    var speed by remember { mutableFloatStateOf(0f) }
    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Send to cluster", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PrimaryButton(
                    text = "Turn right, 250 m",
                    onClick = { BleManager.sendNav(GattSpec.Maneuver.RIGHT, 250, "MG Road") }
                )
                OutlinedButton(
                    onClick = { BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "") },
                    shape = ButtonShape
                ) { Text("Clear") }
            }
            Text("Speed ${speed.toInt()} km/h", fontSize = 14.sp, color = Muted)
            Slider(
                value = speed,
                onValueChange = { speed = it },
                onValueChangeFinished = { BleManager.sendSpeed(speed.toInt()) },
                valueRange = 0f..120f,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent)
            )
        }
    }
}

// =====================================================================
// Drive tab: search, results, route preview
// =====================================================================

@Composable
private fun DriveTab(
    onFind: (String) -> Unit,
    onStartTrip: (Boolean) -> Unit,
    onFindPump: () -> Unit,
    onSaveCar: () -> Unit
) {
    var query by remember { mutableStateOf("") }

    Text("Where to?", fontSize = 26.sp, fontWeight = FontWeight.Bold)

    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("Destination") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onFind(query) }),
        shape = ButtonShape,
        modifier = Modifier.fillMaxWidth()
    )
    PrimaryButton(
        text = if (Navigator.busy) "Working..." else "Find place",
        enabled = !Navigator.busy,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        onClick = { onFind(query) }
    )

    // Nearest matches, closest first
    Navigator.results.forEach { place ->
        Surface(
            color = Panel,
            contentColor = Ink,
            shape = RoundedCornerShape(18.dp),
            shadowElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { Navigator.selectPlace(place) }
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PinIcon()
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        place.name,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (place.detail.isNotEmpty()) {
                        Text(
                            place.detail,
                            fontSize = 13.sp,
                            color = Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                place.distanceMetres?.let {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        formatDistance(it),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Accent
                    )
                }
            }
        }
    }

    Navigator.destinationName?.let { name -> RoutePreviewCard(name, onStartTrip) }

    if (GattSpec.isLowFuel(BleManager.fuelPercent)) {
        Surface(color = Danger.copy(alpha = 0.12f), shape = PanelShape) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Fuel is low (${BleManager.fuelPercent}%)", fontWeight = FontWeight.Bold, color = Danger)
                PrimaryButton(
                    text = "Find nearest petrol station",
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    onClick = onFindPump
                )
            }
        }
    }

    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Find my car", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onSaveCar, shape = ButtonShape) { Text("Save parking here") }
                PrimaryButton(text = "Route to car", enabled = Navigator.carSaved, onClick = { Navigator.goToCar() })
            }
        }
    }

    Text(Navigator.status, fontSize = 14.sp, color = Muted)
}

@Composable
private fun RoutePreviewCard(name: String, onStartTrip: (Boolean) -> Unit) {
    val hasRoute = Navigator.routePoints.size >= 2
    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column {
            Box(Modifier.fillMaxWidth().height(240.dp)) {
                RouteMap(
                    modifier = Modifier.fillMaxSize(),
                    route = Navigator.routePoints,
                    car = Navigator.position,
                    bearing = 0f,
                    destination = Navigator.destinationPoint,
                    follow = false,
                    interactive = false
                )
                if (!hasRoute) {
                    Box(
                        Modifier.fillMaxSize().background(Bg.copy(alpha = 0.8f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (Navigator.busy) "Finding your route..." else "Route unavailable",
                            fontSize = 15.sp,
                            color = Muted
                        )
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    name,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (hasRoute) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            formatDuration(Navigator.routeMinutes),
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            color = Accent
                        )
                        Text(
                            "  ·  ${formatDistance(Navigator.routeDistanceM)}",
                            fontSize = 16.sp,
                            color = Muted,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryButton(
                        text = "Start drive",
                        enabled = !Navigator.busy && hasRoute,
                        onClick = { onStartTrip(false) }
                    )
                    OutlinedButton(
                        onClick = { onStartTrip(true) },
                        enabled = !Navigator.busy && hasRoute,
                        shape = ButtonShape
                    ) { Text("Simulate drive") }
                }
            }
        }
    }
}

// =====================================================================
// Full-screen trip: map, blue turn banner, bottom info card
// =====================================================================

@Composable
private fun TripScreen() {
    val linked = BleManager.state == ConnState.CONNECTED
    val (number, unit) = distanceParts(Navigator.distance)
    val fuel = BleManager.fuelPercent
    val mv = BleManager.batteryMv

    Box(Modifier.fillMaxSize()) {
        RouteMap(
            modifier = Modifier.fillMaxSize(),
            route = Navigator.routePoints,
            car = Navigator.position,
            bearing = Navigator.bearing,
            destination = Navigator.destinationPoint,
            follow = true,
            interactive = true
        )

        // Next turn banner
        Surface(
            color = Accent,
            contentColor = Bg,
            shape = RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp),
            shadowElevation = 8.dp,
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                ManeuverIcon(
                    Navigator.maneuver,
                    Modifier.size(72.dp),
                    Bg,
                    Bg.copy(alpha = 0.35f)
                )
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(number, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                        Text(
                            " $unit",
                            fontSize = 18.sp,
                            color = Bg.copy(alpha = 0.85f),
                            modifier = Modifier.padding(bottom = 7.dp)
                        )
                    }
                    Text(
                        Navigator.street.ifEmpty { "Continue" },
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Trip info
        Surface(
            color = Panel,
            contentColor = Ink,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            shadowElevation = 12.dp,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.navigationBarsPadding().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            formatDuration(Navigator.etaMinutes),
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = Accent
                        )
                        Text(
                            "${formatDistance(Navigator.remainingMetres)}  ·  ${Navigator.speedKmh} km/h",
                            fontSize = 14.sp,
                            color = Muted
                        )
                    }
                    Chip(
                        if (linked) "Cluster linked" else "Cluster offline",
                        if (linked) Ok else Muted
                    )
                }
                if (linked && fuel != null && mv != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("Fuel $fuel%", if (GattSpec.isLowFuel(fuel)) Danger else Muted)
                        Chip(
                            "Battery %.1f V".format(mv / 1000f),
                            if (GattSpec.isLowBattery(mv)) Danger else Muted
                        )
                    }
                }
                if (Navigator.simulating) {
                    Column {
                        Chip("SIMULATED DRIVE", Warn)
                        Text(
                            "Simulated speed: ${Navigator.simSpeedKmh} km/h",
                            fontSize = 14.sp,
                            color = Muted
                        )
                        Slider(
                            value = Navigator.simSpeedKmh.toFloat(),
                            onValueChange = { Navigator.simSpeedKmh = it.toInt() },
                            valueRange = 0f..120f,
                            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent)
                        )
                    }
                }
                OutlinedButton(
                    onClick = { Navigator.stop() },
                    shape = ButtonShape,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Danger),
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) { Text("Stop trip", fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

// =====================================================================
// Shared pieces
// =====================================================================

private fun formatDistance(metres: Int): String =
    if (metres >= 1000) "%.1f km".format(metres / 1000f) else "$metres m"

private fun formatDuration(minutes: Int): String =
    if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"

private fun distanceParts(metres: Int): Pair<String, String> =
    if (metres >= 1000) "%.1f".format(metres / 1000f) to "km" else metres.toString() to "m"

@Composable
private fun PrimaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = ButtonShape,
        modifier = modifier,
        colors = ButtonDefaults.buttonColors(
            containerColor = Accent,
            contentColor = Bg,
            disabledContainerColor = Track,
            disabledContentColor = Muted
        )
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun Chip(text: String, color: Color) {
    Surface(color = color.copy(alpha = 0.14f), shape = RoundedCornerShape(50)) {
        Text(
            text,
            color = color,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

/** Red map pin, as used on the map and in the results list. */
@Composable
private fun PinIcon() {
    Canvas(Modifier.size(28.dp)) {
        val w = size.width
        drawCircle(PinRed, radius = w * 0.3f, center = Offset(w * 0.5f, w * 0.38f))
        val tip = Path().apply {
            moveTo(w * 0.24f, w * 0.5f)
            lineTo(w * 0.76f, w * 0.5f)
            lineTo(w * 0.5f, w * 0.95f)
            close()
        }
        drawPath(tip, PinRed)
        drawCircle(Color.White, radius = w * 0.11f, center = Offset(w * 0.5f, w * 0.38f))
    }
}

/** Arrow shape inside a square of side w, centred, scaled by s. Points up. */
private fun arrowPath(w: Float, s: Float): Path {
    fun p(v: Float) = w * (0.5f + (v - 0.5f) * s)
    return Path().apply {
        moveTo(p(0.5f), p(0.06f))
        lineTo(p(0.9f), p(0.5f))
        lineTo(p(0.64f), p(0.5f))
        lineTo(p(0.64f), p(0.94f))
        lineTo(p(0.36f), p(0.94f))
        lineTo(p(0.36f), p(0.5f))
        lineTo(p(0.1f), p(0.5f))
        close()
    }
}

@Composable
private fun ManeuverIcon(
    m: GattSpec.Maneuver,
    modifier: Modifier,
    color: Color = Accent,
    ringColor: Color = Track
) {
    Canvas(modifier) {
        val w = size.width
        when (m) {
            GattSpec.Maneuver.ARRIVED -> {
                drawCircle(color, radius = w * 0.4f, style = Stroke(w * 0.08f))
                drawCircle(color, radius = w * 0.16f)
            }
            GattSpec.Maneuver.ROUNDABOUT -> {
                drawCircle(ringColor, radius = w * 0.44f, style = Stroke(w * 0.07f))
                drawPath(arrowPath(w, 0.5f), color)
            }
            else -> {
                val degrees = when (m) {
                    GattSpec.Maneuver.LEFT -> -90f
                    GattSpec.Maneuver.RIGHT -> 90f
                    GattSpec.Maneuver.SLIGHT_LEFT -> -45f
                    GattSpec.Maneuver.SLIGHT_RIGHT -> 45f
                    GattSpec.Maneuver.U_TURN -> 180f
                    else -> 0f
                }
                rotate(degrees) { drawPath(arrowPath(w, 0.9f), color) }
            }
        }
    }
}

// =====================================================================
// Trip tab, Demo tab, crash dialog
// =====================================================================

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier, color: Color = Ink) {
    Column(modifier) {
        Text(label, fontSize = 13.sp, color = Muted)
        Text(value, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = color)
    }
}

private fun formatClock(seconds: Int): String = "%d:%02d".format(seconds / 60, seconds % 60)

@Composable
private fun TripTab() {
    val gpsOk = SpeedSource.gpsStatus == GpsStatus.MOVING || SpeedSource.gpsStatus == GpsStatus.STATIONARY
    val ecoColor = if (TripStats.eco >= 80) Ok else if (TripStats.eco >= 50) Warn else Danger

    Text("Trip statistics", fontSize = 26.sp, fontWeight = FontWeight.Bold)
    Chip(if (gpsOk) "Counting from live GPS" else "Waiting for a valid GPS speed", if (gpsOk) Ok else Muted)

    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth()) {
                StatCell("Distance", formatDistance(TripStats.distanceM), Modifier.weight(1f))
                StatCell("Duration", formatClock(TripStats.seconds), Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth()) {
                StatCell("Average speed", "${TripStats.avgKmh} km/h", Modifier.weight(1f))
                StatCell("Max speed", "${TripStats.maxKmh} km/h", Modifier.weight(1f))
            }
            StatCell("Eco score", "${TripStats.eco} / 100", color = ecoColor)
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val ctx = LocalContext.current
        PrimaryButton(text = "Save and reset", onClick = { TripStats.saveAndReset(ctx) })
        OutlinedButton(onClick = { TripStats.reset() }, shape = ButtonShape) { Text("Reset") }
    }
    Text(
        "Uses valid live GPS speed only. Simulated speed from demo mode is never counted. " +
                "The cluster keeps its own separate estimate.",
        fontSize = 13.sp, color = Muted
    )

    if (TripStats.history.isNotEmpty()) {
        Text("Trip history", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        val fmt = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()) }
        TripStats.history.take(5).forEach { t ->
            Surface(
                color = Panel, contentColor = Ink, shape = RoundedCornerShape(18.dp),
                shadowElevation = 2.dp, modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(fmt.format(Date(t.time)), fontWeight = FontWeight.SemiBold)
                        Text(
                            "${formatDistance(t.distanceM)} · avg ${t.avgKmh} km/h · max ${t.maxKmh}",
                            fontSize = 13.sp, color = Muted
                        )
                    }
                    Chip("Eco ${t.eco}", if (t.eco >= 80) Ok else if (t.eco >= 50) Warn else Danger)
                }
            }
        }
    }
}

@Composable
private fun DemoTab() {
    Text("Demo mode", fontSize = 26.sp, fontWeight = FontWeight.Bold)

    if (!DemoMode.active) {
        Text(
            "Sends simulated speed and turns to the cluster over Bluetooth, for indoor demos. " +
                    "Live GPS speed is paused while demo mode is on.",
            fontSize = 15.sp, color = Muted
        )
        if (BleManager.state != ConnState.CONNECTED) {
            Chip("Not connected: use the Cluster tab first", Warn)
        }
        PrimaryButton(
            text = "Start demo mode",
            enabled = !Navigator.active,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            onClick = { DemoMode.start() }
        )
        return
    }

    Chip("SIMULATED DATA: not from GPS", Warn)

    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Speed: ${SpeedSource.simulatedKmh} km/h", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Slider(
                value = SpeedSource.simulatedKmh.toFloat(),
                onValueChange = { DemoMode.setSpeed(it.toInt()) },
                valueRange = 0f..160f,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent)
            )
            Text("Distance to turn: ${DemoMode.distance} m", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Slider(
                value = DemoMode.distance.toFloat(),
                onValueChange = { DemoMode.distance = (it / 10).toInt() * 10 },
                onValueChangeFinished = { DemoMode.pushDistance() },
                valueRange = 0f..2000f,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent)
            )
        }
    }

    val manual = !DemoMode.journeyRunning
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PrimaryButton(text = "Left", enabled = manual, modifier = Modifier.weight(1f)) { DemoMode.sendTurn(GattSpec.Maneuver.LEFT) }
        PrimaryButton(text = "Right", enabled = manual, modifier = Modifier.weight(1f)) { DemoMode.sendTurn(GattSpec.Maneuver.RIGHT) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PrimaryButton(text = "Straight", enabled = manual, modifier = Modifier.weight(1f)) { DemoMode.sendTurn(GattSpec.Maneuver.STRAIGHT) }
        PrimaryButton(text = "U-turn", enabled = manual, modifier = Modifier.weight(1f)) { DemoMode.sendTurn(GattSpec.Maneuver.U_TURN) }
    }
    OutlinedButton(
        onClick = { DemoMode.clearNav() },
        shape = ButtonShape,
        modifier = Modifier.fillMaxWidth().height(48.dp)
    ) { Text("Clear navigation") }

    Surface(color = Panel, contentColor = Ink, shape = PanelShape, shadowElevation = 2.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Automatic simulated journey", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                if (DemoMode.journeyText.isNotEmpty()) DemoMode.journeyText
                else "Runs a preset set of turns at the speed above.",
                fontSize = 14.sp, color = Muted
            )
            if (DemoMode.journeyRunning) {
                OutlinedButton(onClick = { DemoMode.stopJourney() }, shape = ButtonShape) { Text("Stop journey") }
            } else {
                PrimaryButton(text = "Start journey", onClick = { DemoMode.startJourney() })
            }
        }
    }

    OutlinedButton(
        onClick = { CrashDetector.trigger(test = true) },
        shape = ButtonShape,
        modifier = Modifier.fillMaxWidth().height(48.dp)
    ) { Text("Test crash alert") }

    OutlinedButton(
        onClick = { DemoMode.stop() },
        shape = ButtonShape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Danger),
        modifier = Modifier.fillMaxWidth().height(52.dp)
    ) { Text("Stop demo mode", fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun CrashDialog() {
    if (!CrashDetector.alertActive) return
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = {},
        containerColor = Panel,
        titleContentColor = Danger,
        textContentColor = Ink,
        title = {
            Text(
                if (CrashDetector.isTest) "Crash alert (TEST)" else "Possible crash detected",
                fontWeight = FontWeight.Bold, color = Danger
            )
        },
        text = {
            Text(
                if (CrashDetector.escalated)
                    "No response. If you need help, open the dialler and call emergency services."
                else
                    "Tap I'm OK within ${CrashDetector.secondsLeft} s, or emergency options will appear."
            )
        },
        confirmButton = {
            Button(
                onClick = { CrashDetector.dismiss() },
                colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White)
            ) { Text("I'm OK") }
        },
        dismissButton = {
            if (CrashDetector.escalated) {
                OutlinedButton(onClick = {
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:112")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) { }
                }) { Text("Open dialler (112)") }
            }
        }
    )
}