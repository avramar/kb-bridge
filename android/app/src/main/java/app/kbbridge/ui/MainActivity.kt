package app.kbbridge.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kbbridge.R
import app.kbbridge.send.Progress
import app.kbbridge.protocol.DeviceStatus
import app.kbbridge.library.EntryKind
import app.kbbridge.library.LibraryEntry
import app.kbbridge.portal.HOTSPOT_IP
import app.kbbridge.transport.BleTransport
import app.kbbridge.transport.LinkState
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShare(intent)
        setContent {
            BridgeTheme { MainScreen(vm) }
        }
    }

    // Volume keys act as the scanner trigger while the scanner is open (Button mode)
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        val volume = keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP
        if (volume && vm.scannerVisible && vm.scanConfig.value.trigger == app.kbbridge.scan.Trigger.Button) {
            if (event.repeatCount == 0) vm.scanTrigger.tryEmit(Unit)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) {
            i.getStringExtra(Intent.EXTRA_TEXT)?.let { vm.setText(it) }
        }
    }
}

private fun blePermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= 31)
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MainScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val link by vm.ble.state.collectAsStateWithLifecycle()
    val status by vm.ble.status.collectAsStateWithLifecycle()
    val error by vm.ble.error.collectAsStateWithLifecycle()
    val name by vm.ble.connectedName.collectAsStateWithLifecycle()
    val text by vm.text.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val layoutId by vm.layoutId.collectAsStateWithLifecycle()
    val openPs by vm.openPowerShell.collectAsStateWithLifecycle()
    val openPsAdmin by vm.openPsAdmin.collectAsStateWithLifecycle()
    val speed by vm.speed.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val progress by vm.sender.progress.collectAsStateWithLifecycle()
    val lastAddress by vm.lastAddress.collectAsStateWithLifecycle()
    val devices by vm.ble.devices.collectAsStateWithLifecycle()
    val scanning by vm.ble.scanning.collectAsStateWithLifecycle()
    val scanEnd by vm.ble.scanEndsAt.collectAsStateWithLifecycle()
    val step by vm.ble.linkStep.collectAsStateWithLifecycle()
    val disconnecting by vm.disconnecting.collectAsStateWithLifecycle()
    val auto by vm.autoReconnect.collectAsStateWithLifecycle()
    val lan by vm.lan.collectAsStateWithLifecycle()
    var timeLeft by remember { mutableStateOf(0L) }

    var showPicker by remember { mutableStateOf(false) }
    var showForget by remember { mutableStateOf(false) }
    var showPortal by remember { mutableStateOf(false) }
    var showOutputSettings by rememberSaveable { mutableStateOf(false) }
    var libraryOpen by rememberSaveable { mutableStateOf(false) }
    var libraryDraft by remember { mutableStateOf<LibraryEntry?>(null) }
    var scannerOpen by rememberSaveable { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res -> if (res.values.all { it }) pendingAction?.invoke(); pendingAction = null }

    fun withBle(action: () -> Unit) {
        val missing = blePermissions().filter {
            ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) action() else { pendingAction = action; permLauncher.launch(missing.toTypedArray()) }
    }

    LaunchedEffect(Unit) {
        if (blePermissions().all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }) {
            vm.resumeSavedConnection()
        }
        vm.refreshLan()
    }

    LaunchedEffect(scanEnd) {
        if (scanEnd == 0L) timeLeft = 0 else do {
            timeLeft = (scanEnd - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            if (timeLeft > 0) delay(150)
        } while (timeLeft > 0)
    }

    // recompute the plan whenever inputs change
    val plan = remember(text, mode, layoutId, openPs, openPsAdmin, speed) { vm.plan() }

    // ---------- sections (shared by the phone and tablet layouts) ----------
    val connectionCard: @Composable () -> Unit = {
        ConnectionPanel(link, name, status, error, step, disconnecting, scanning, devices.size, timeLeft, lan) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    disconnecting -> Unit
                    scanning -> {
                        if (devices.isNotEmpty()) Button(onClick = {
                            if (devices.size == 1) withBle { vm.connect(devices.single().address) }
                            else { vm.ble.stopScan(); showPicker = true }
                        }) { Text("Connect") }
                        OutlinedButton(onClick = vm.ble::stopScan) { Text("Cancel search") }
                    }
                    link == LinkState.Disconnected -> {
                        if (devices.size == 1) {
                            Button(onClick = { withBle { vm.connect(devices.single().address) } }) { Text("Connect") }
                        } else if (devices.size > 1) {
                            Button(onClick = { showPicker = true }) { Text("Choose device") }
                        }
                        OutlinedButton(onClick = { withBle { vm.ble.startScan() } }) { Text("Find device") }
                        if (devices.isEmpty()) lastAddress?.let { addr ->
                            OutlinedButton(onClick = { withBle { vm.connect(addr) } }) { Text("Reconnect") }
                        }
                    }
                    link == LinkState.Connected -> {
                        OutlinedButton(onClick = vm::disconnect) { Text("Disconnect") }
                        TextButton(onClick = vm::sendTest, enabled = !sending && status?.usbConnected == true) { Text("Test output") }
                    }
                    else -> OutlinedButton(onClick = vm::disconnect) { Text("Cancel connection") }
                }
                TextButton(onClick = { showPortal = true }) { Text("ESP portal") }
            }
            if (link == LinkState.Disconnected && !scanning && !disconnecting) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Switch(checked = auto, onCheckedChange = { vm.setAutoReconnect(it) })
                        Text("Auto reconnect", style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(onClick = { showForget = true }) { Text("Forget pairing") }
                }
            }
        }
    }

    val textBox: @Composable (Modifier) -> Unit = { mod ->
        TextField(
            value = text,
            onValueChange = vm::setText,
            placeholder = { Text(if (mode == SendMode.Packed) "Paste a PowerShell script" else "Enter text to type") },
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            shape = MaterialTheme.shapes.medium,
            modifier = mod.fillMaxWidth().semantics { contentDescription = "Payload editor" },
        )
    }

    val pasteClear: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.let(vm::setText)
            }) { Text("Paste") }
            TextButton(onClick = { vm.setText("") }, enabled = text.isNotEmpty()) { Text("Clear") }
            TextButton(onClick = {
                libraryDraft = LibraryEntry(EntryKind.Script, value = text)
                scannerOpen = false
                libraryOpen = true
            }, enabled = text.isNotBlank()) { Text("Save") }
            Spacer(Modifier.weight(1f))
            Text("${text.length} chars", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
        }
    }

    val editor: @Composable (Modifier) -> Unit = { modifier ->
        Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Payload", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Text(vm.layout().name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(SendMode.Raw to "Raw text", SendMode.Packed to "PowerShell").forEachIndexed { index, (item, label) ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index, count = 2),
                            selected = item == mode,
                            onClick = { vm.setMode(item) },
                            label = { Text(label) },
                        )
                    }
                }
                textBox(Modifier.weight(1f))
                pasteClear()
            }
        }
    }

    val options: @Composable () -> Unit = {
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Output settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                LayoutPicker(vm, layoutId)

                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { vm.setOpenPs(!openPs) }) {
                    Checkbox(checked = openPs, onCheckedChange = vm::setOpenPs)
                    Text("Open PowerShell first")
                }
                if (openPs) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 32.dp).clickable { vm.setOpenPsAdmin(!openPsAdmin) },
                    ) {
                        Checkbox(checked = openPsAdmin, onCheckedChange = vm::setOpenPsAdmin)
                        Text("Run as administrator (English Windows)")
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Typing speed", style = MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Speed.entries.forEach { s ->
                            FilterChip(selected = speed == s, onClick = { vm.setSpeed(s) }, label = { Text(s.label) })
                        }
                    }
                    Text(speed.hint, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "${speed.holdMs} ms hold  /  ${speed.gapMs} ms gap" + if (speed.rollover) "  /  rollover" else "",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }

    // Keep transfer controls visible while the editor and settings scroll.
    val shortScreen = LocalConfiguration.current.screenHeightDp < 480
    val sendBar: @Composable () -> Unit = {
        val info: @Composable () -> Unit = {
            if (!sending) Text(
                "${plan.keyCount} keys  /  ~${fmtTime(plan.seconds)}",
                style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace,
            )
            if (!sending && plan.missing.isNotEmpty()) {
                Text(
                    "Can't type on ${vm.layout().name}: " + plan.missing.joinToString(" ") { show(it) },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            progress?.let { p -> ProgressBlock(p) }
            if (!sending && link == LinkState.Connected && status?.let { it.aborted || it.overflow } == true) {
                TextButton(onClick = vm::clearFlags) { Text("Clear stop flag on device") }
            }
        }
        val buttons: @Composable (Modifier) -> Unit = { m ->
            Row(m, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = vm::send,
                    enabled = !sending && link == LinkState.Connected && plan.missing.isEmpty() && text.isNotBlank(),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.weight(1f).height(48.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Send to PC", fontWeight = FontWeight.SemiBold)
                }
                Button(
                    onClick = vm::stop,
                    enabled = sending,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.height(48.dp).width(82.dp),
                ) { Text("STOP", fontWeight = FontWeight.Bold) }
            }
        }
        if (shortScreen) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) { info() }
                buttons(Modifier.width(270.dp))
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                info()
                buttons(Modifier.fillMaxWidth())
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) { scannerOpen = true; libraryOpen = false }
        else Toast.makeText(ctx, "The scanner needs the camera.", Toast.LENGTH_LONG).show()
    }
    fun openScanner() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            scannerOpen = true
            libraryOpen = false
        } else cameraLauncher.launch(Manifest.permission.CAMERA)
    }
    fun openLibrary(entry: LibraryEntry? = null) {
        libraryDraft = entry
        scannerOpen = false
        libraryOpen = true
    }
    fun openTransfer() {
        scannerOpen = false
        libraryOpen = false
        libraryDraft = null
    }
    BackHandler(enabled = scannerOpen || libraryOpen) { openTransfer() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    expandedHeight = if (shortScreen) 42.dp else 60.dp,
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.small) {
                                Image(painterResource(R.drawable.kb_mark), contentDescription = null, modifier = Modifier.size(42.dp))
                            }
                            Text("KB Bridge", fontWeight = FontWeight.Bold)
                        }
                    },
                    actions = {
                        if (!scannerOpen && !libraryOpen) FilledTonalIconButton(onClick = { showOutputSettings = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "Output settings")
                        }
                    },
                )
                if (shortScreen) Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(!scannerOpen && !libraryOpen, onClick = ::openTransfer, label = { Text("Transfer") })
                    FilterChip(scannerOpen, onClick = ::openScanner, label = { Text("Scanner") })
                    FilterChip(libraryOpen, onClick = { openLibrary() }, label = { Text("Library") })
                }
            }
        },
        bottomBar = {
            if (!shortScreen) NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                windowInsets = WindowInsets.navigationBars,
            ) {
                NavigationBarItem(
                    selected = !scannerOpen && !libraryOpen,
                    onClick = ::openTransfer,
                    icon = { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null) },
                    label = { Text("Transfer") },
                )
                NavigationBarItem(
                    selected = scannerOpen,
                    onClick = ::openScanner,
                    icon = { Icon(painterResource(R.drawable.ic_scan), contentDescription = null) },
                    label = { Text("Scanner") },
                )
                NavigationBarItem(
                    selected = libraryOpen, onClick = { openLibrary() },
                    icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                    label = { Text("Library") },
                )
            }
        }
    ) { pad ->
        if (scannerOpen) {
            ScannerScreen(vm, connectionCard, Modifier.padding(pad), onSaveCode = { raw, type ->
                val format = when (type) {
                    app.kbbridge.scan.ScanFormat.Code39 -> "Code 39"
                    app.kbbridge.scan.ScanFormat.Code128 -> "Code 128"
                    else -> "QR"
                }
                openLibrary(LibraryEntry(EntryKind.Barcode, raw.take(160), raw, format = format))
            })
            return@Scaffold
        }
        if (libraryOpen) {
            LibraryScreen(vm, Modifier.padding(pad).imePadding(), libraryDraft, ::openTransfer)
            return@Scaffold
        }
        Column(
            Modifier
                .padding(pad)
                .imePadding()
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp, top = 10.dp),
        ) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val landscape = maxWidth > maxHeight && maxWidth >= 600.dp
                if (landscape) {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(
                            Modifier.weight(1.4f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(if (shortScreen) 8.dp else 12.dp),
                        ) {
                            editor(Modifier.weight(1f))
                        }
                        Column(
                            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            connectionCard()
                        }
                    }
                } else if (maxHeight >= 400.dp) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        connectionCard()
                        editor(Modifier.weight(1f))
                    }
                } else {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        connectionCard()
                        editor(Modifier.height(270.dp))
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
            HorizontalDivider()
            sendBar()
        }
    }

    if (showOutputSettings) ModalBottomSheet(onDismissRequest = { showOutputSettings = false }) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
        ) { options() }
    }

    if (showForget) AlertDialog(
        onDismissRequest = { showForget = false },
        title = { Text("Forget pairing?") },
        text = {
            Text("Removes this tablet's pairing with the KB Bridge. Use it when the connection keeps " +
                "dropping after the ESP was reflashed. Afterwards tap Find device and enter the passkey again.")
        },
        confirmButton = {
            TextButton(onClick = {
                showForget = false
                vm.stop()
                withBle {
                    val n = vm.forgetPairing()
                    val msg = when {
                        n > 0 -> "Pairing removed. Tap Find device and enter the passkey."
                        n == 0 -> "No KB Bridge pairing found on this device."
                        else -> "Android refused. Tap KB-Bridge in the list, then Forget / Unpair."
                    }
                    Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                    if (n < 0) ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
            }) { Text("Forget") }
        },
        dismissButton = { TextButton(onClick = { showForget = false }) { Text("Cancel") } },
    )

    if (showPicker) DevicePicker(vm, onPick = { addr -> showPicker = false; withBle { vm.connect(addr) } }, onDismiss = {
        vm.ble.stopScan(); showPicker = false
    })
    if (showPortal) PortalDialog(vm, lan, onDismiss = { showPortal = false })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionPanel(
    link: LinkState,
    name: String?,
    status: DeviceStatus?,
    error: String?,
    step: String,
    disconnecting: Boolean,
    scanning: Boolean,
    candidates: Int,
    timeLeft: Long,
    lan: LanStatus,
    actions: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val label = when {
        disconnecting -> "Disconnecting…"
        scanning -> "Searching Bluetooth…"
        link == LinkState.Connecting -> "Connecting…"
        link == LinkState.Pairing -> "Pairing with PIN"
        link == LinkState.Connected -> name ?: "KB-Bridge"
        else -> "Not connected"
    }
    val active = link == LinkState.Connected
    val working = disconnecting || link == LinkState.Connecting || link == LinkState.Pairing
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .background(Brush.horizontalGradient(listOf(Color(0xFF302053), Color(0xFF493680))))
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Device link", color = Color(0xFFE0D2FF), style = MaterialTheme.typography.labelMedium)
                    Text(label, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
                if (working) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                } else {
                    Box(Modifier.size(10.dp).background(if (active) Color(0xFF94EDB9) else Color(0xFFD8CCEF), CircleShape))
                }
            }
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                if (scanning) {
                    LinearProgressIndicator(
                        progress = { (1f - timeLeft.toFloat() / BleTransport.SCAN_DURATION).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    )
                    Text("$candidates found · ${(timeLeft + 999) / 1000}s left", style = MaterialTheme.typography.bodySmall)
                } else if (working) {
                    Text(if (disconnecting) "Stopping any active transfer before closing Bluetooth." else step,
                        style = MaterialTheme.typography.bodySmall)
                } else if (!active && candidates > 0) {
                Text(if (candidates == 1) "1 device found" else "$candidates devices found",
                    style = MaterialTheme.typography.bodySmall)
                }
                if (active || lan.ip != null || lan.checking) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (active) Readout("Bluetooth", when (status?.encrypted) {
                            true -> "Encrypted"
                            false -> "Connected"
                            null -> "Pending"
                        }, active = status?.encrypted == true)
                        if (active) Readout("USB host", when (status?.usbConnected) {
                            true -> "Connected"
                            false -> "Unplugged"
                            null -> "—"
                        }, active = status?.usbConnected == true)
                        if (active) Readout("Queue", status?.let { "${(it.capacity - it.free).coerceAtLeast(0)}/${it.capacity}" } ?: "—")
                        Readout(if (lan.ip == HOTSPOT_IP) "Hotspot IP" else "LAN IP",
                            lan.ip ?: if (lan.checking) "Checking…" else "—", active = lan.ip != null)
                    }
                    HorizontalDivider()
                }
                error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
                actions()
            }
        }
    }
}

@Composable
private fun PortalDialog(vm: MainViewModel, lan: LanStatus, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var address by remember(lan.host) { mutableStateOf(lan.host) }
    var validation by remember { mutableStateOf("") }
    fun open(ip: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$ip/"))) }
            .onFailure { validation = "No browser is available." }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ESP portal") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(address, { address = it; validation = "" },
                    label = { Text("Local address") }, singleLine = true)
                Text(if (lan.checking) "Checking the portal…" else lan.ip?.let { "Verified IP: $it" }
                    ?: lan.error ?: "Check the address to locate the ESP portal.")
                OutlinedButton(enabled = !lan.checking, onClick = {
                    runCatching { vm.setPortalAddress(address) }.onSuccess { validation = "" }
                        .onFailure { validation = it.message ?: "Invalid address." }
                }) { Text("Check IP") }
                lan.ip?.takeIf { address == lan.host }?.let { ip ->
                    Button(onClick = { open(ip) }) { Text("Open LAN status") }
                }
                Text("To edit settings, connect Android to the ESP’s KB-Bridge hotspot.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { open(HOTSPOT_IP) }) { Text("Open hotspot settings") }
                if (validation.isNotBlank()) Text(validation, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun Readout(label: String, value: String, active: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        Text(
            value, style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace,
            color = if (active) colors.secondary else colors.onSurface,
        )
    }
}

@Composable
internal fun LayoutPicker(vm: MainViewModel, layoutId: String) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text("PC keyboard layout: " + (vm.layouts.firstOrNull { it.id == layoutId }?.name ?: layoutId))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            vm.layouts.forEach { l ->
                DropdownMenuItem(text = { Text(l.name) }, onClick = { vm.setLayout(l.id); open = false })
            }
        }
    }
}

@Composable
private fun DevicePicker(vm: MainViewModel, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val devices by vm.ble.devices.collectAsStateWithLifecycle()
    val scanning by vm.ble.scanning.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("KB Bridge devices") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (devices.isEmpty()) Text(if (scanning) "Searching…" else "Nothing found. Is the ESP powered?")
                devices.forEach { d ->
                    Card(
                        Modifier.fillMaxWidth().clickable { onPick(d.address) },
                        colors = CardDefaults.cardColors(),
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text(d.name, fontWeight = FontWeight.SemiBold)
                            Text("${d.address}   ${d.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Text("First connection asks for the passkey (default 123456).", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.ble.startScan() }, enabled = !scanning) { Text("Search again") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ProgressBlock(p: Progress) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val label = when (p.phase) {
            Progress.Phase.Starting -> "Starting…"
            Progress.Phase.Typing -> "Typing"
            Progress.Phase.WaitingForPc -> "Waiting for the PC (USB not connected)…"
            Progress.Phase.Done -> "Done: ${p.total} keys typed"
            Progress.Phase.Stopped -> "Stopped after ${p.typed} keys"
            Progress.Phase.Failed -> "Failed: ${p.message}"
        }
        val failed = p.phase == Progress.Phase.Failed
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                label,
                modifier = Modifier.weight(1f),
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodySmall,
            )
            if (p.phase == Progress.Phase.Typing) Text(
                "${p.typed}/${p.total}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
            )
        }
        LinearProgressIndicator(
            progress = { p.fraction },
            modifier = Modifier.fillMaxWidth(),
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

private fun show(ch: String) = when (ch) {
    "\t" -> "TAB"
    "\n" -> "ENTER"
    " " -> "SPACE"
    else -> "'$ch'"
}

private fun fmtTime(s: Int) = if (s < 60) "${s}s" else "${s / 60}m ${s % 60}s"
