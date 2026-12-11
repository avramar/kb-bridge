package app.kbbridge.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kbbridge.send.Progress
import app.kbbridge.transport.LinkState

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShare(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            val teal = Color(0xFF0B6E6E)
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(primary = Color(0xFF5FC9C9))
                else lightColorScheme(primary = teal)
            ) { MainScreen(vm) }
        }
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

@OptIn(ExperimentalMaterial3Api::class)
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
    val gap by vm.gapMs.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val progress by vm.sender.progress.collectAsStateWithLifecycle()
    val lastAddress by vm.lastAddress.collectAsStateWithLifecycle()

    var showPicker by remember { mutableStateOf(false) }
    var showForget by remember { mutableStateOf(false) }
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

    // recompute the plan whenever inputs change
    val plan = remember(text, mode, layoutId, openPs, gap) { vm.plan() }

    // ---------- sections (shared by the phone and tablet layouts) ----------
    val connectionCard: @Composable () -> Unit = {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (label, color) = when (link) {
                        LinkState.Disconnected -> "Not connected" to Color.Gray
                        LinkState.Connecting -> "Connecting…" to Color(0xFFE0A000)
                        LinkState.Pairing -> "Pairing: enter the passkey" to Color(0xFFE0A000)
                        LinkState.Connected -> "Bluetooth: ${name ?: "KB-Bridge"}" to Color(0xFF2E9E44)
                    }
                    Text("●", color = color, fontSize = 18.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(label, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (link == LinkState.Connecting || link == LinkState.Pairing)
                        CircularProgressIndicator(Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                }
                status?.let { s ->
                    Text(
                        buildString {
                            append(if (s.usbConnected) "PC: keyboard connected" else "PC: not connected (plug the USB port into the PC)")
                            append("   •   buffer ${s.capacity - s.free}/${s.capacity}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (link == LinkState.Disconnected) {
                        Button(onClick = { withBle { vm.ble.startScan(); showPicker = true } }) { Text("Find device") }
                        lastAddress?.let { addr ->
                            OutlinedButton(onClick = { withBle { vm.connect(addr) } }) { Text("Reconnect") }
                        }
                    } else {
                        OutlinedButton(onClick = { vm.stop(); vm.ble.disconnect() }) { Text("Disconnect") }
                    }
                    TextButton(onClick = { showForget = true }) { Text("Forget pairing") }
                }
            }
        }
    }

    val textBox: @Composable (Modifier) -> Unit = { mod ->
        OutlinedTextField(
            value = text,
            onValueChange = vm::setText,
            label = { Text(if (mode == SendMode.Packed) "PowerShell script" else "Text to type") },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            modifier = mod.fillMaxWidth(),
        )
    }

    val pasteClear: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.let(vm::setText)
            }) { Text("Paste") }
            OutlinedButton(onClick = { vm.setText("") }) { Text("Clear") }
        }
    }

    val options: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = mode == SendMode.Packed, onClick = { vm.setMode(SendMode.Packed) },
                label = { Text("Packed PowerShell") })
            FilterChip(selected = mode == SendMode.Raw, onClick = { vm.setMode(SendMode.Raw) },
                label = { Text("Raw text") })
        }
        Text(
            if (mode == SendMode.Packed)
                "Compresses the script and runs it with one command. Best for scripts; the PC must be at a PowerShell prompt."
            else "Types exactly what is in the box, key by key. Lines in PowerShell run one at a time.",
            style = MaterialTheme.typography.bodySmall,
        )

        LayoutPicker(vm, layoutId)

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { vm.setOpenPs(!openPs) }) {
            Checkbox(checked = openPs, onCheckedChange = vm::setOpenPs)
            Text("Open PowerShell first (Win+R → powershell)")
        }

        Column {
            Text("Typing speed: ${gap} ms between keys", style = MaterialTheme.typography.bodyMedium)
            Slider(value = gap.toFloat(), onValueChange = { vm.setGap(it.toInt()) }, valueRange = 2f..40f, steps = 37)
            Text("Raise it if characters go missing (remote desktop, slow PCs).", style = MaterialTheme.typography.bodySmall)
        }
    }

    // Always visible at the bottom, so Send / STOP never needs scrolling.
    val sendBar: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("${plan.keyCount} keys  •  about ${fmtTime(plan.seconds)}", style = MaterialTheme.typography.bodyMedium)
            if (plan.missing.isNotEmpty()) {
                Text(
                    "Can't type on ${vm.layout().name}: " + plan.missing.joinToString(" ") { show(it) },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            progress?.let { p -> ProgressBlock(p) }

            if (sending) {
                Button(
                    onClick = vm::stop,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                ) { Text("STOP", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
            } else {
                Button(
                    onClick = vm::send,
                    enabled = link == LinkState.Connected && plan.missing.isEmpty() && text.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("Send to PC", fontSize = 18.sp) }
                if (link == LinkState.Connected && status?.aborted == true) {
                    TextButton(onClick = vm::clearFlags) {
                        Text("Clear stop flag on device")
                    }
                }
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("KB Bridge") }) }
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .imePadding()
                .fillMaxSize()
                .padding(horizontal = 16.dp),
        ) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                if (maxWidth >= 840.dp) {
                    // Tablet / landscape: text on the left, options on the right, no page scroll.
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(
                            Modifier.weight(1.4f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            connectionCard()
                            textBox(Modifier.weight(1f))
                            pasteClear()
                        }
                        Column(
                            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            options()
                        }
                    }
                } else {
                    // Phone: one column; only this part scrolls, Send stays pinned below.
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        connectionCard()
                        textBox(Modifier.heightIn(min = 180.dp, max = 360.dp))
                        pasteClear()
                        options()
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
            HorizontalDivider()
            sendBar()
        }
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
}

@Composable
private fun LayoutPicker(vm: MainViewModel, layoutId: String) {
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
        LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
        val label = when (p.phase) {
            Progress.Phase.Starting -> "Starting…"
            Progress.Phase.Typing -> "Typing ${p.typed} / ${p.total}"
            Progress.Phase.WaitingForPc -> "Waiting for the PC (USB not connected)…"
            Progress.Phase.Done -> "Done: ${p.total} keys typed"
            Progress.Phase.Stopped -> "Stopped after ${p.typed} keys"
            Progress.Phase.Failed -> "Failed: ${p.message}"
        }
        Text(
            label,
            color = if (p.phase == Progress.Phase.Failed) MaterialTheme.colorScheme.error else Color.Unspecified,
            style = MaterialTheme.typography.bodySmall,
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
