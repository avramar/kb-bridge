package app.kbbridge.ui

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.view.HapticFeedbackConstants
import android.annotation.SuppressLint
import android.util.Size
import android.view.MotionEvent
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kbbridge.scan.AfterCode
import app.kbbridge.scan.ScanConfig
import app.kbbridge.scan.ScanFormat
import app.kbbridge.scan.Trigger
import app.kbbridge.transport.LinkState
import kotlinx.coroutines.delay
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors

/**
 * Turns the phone into a keyboard-wedge barcode scanner: every code the camera reads is typed
 * on the PC through the KB Bridge, followed by Enter / Tab / nothing.
 */
@Composable
fun ScannerScreen(
    vm: MainViewModel,
    connectionCard: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onSaveCode: (String, ScanFormat?) -> Unit,
) {
    val cfg by vm.scanConfig.collectAsStateWithLifecycle()
    val log by vm.scanLog.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val paused by vm.scanPaused.collectAsStateWithLifecycle()
    val link by vm.ble.state.collectAsStateWithLifecycle()
    val connected = link == LinkState.Connected
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var torch by rememberSaveable { mutableStateOf(false) }
    var hasFlash by remember { mutableStateOf(false) }
    var armedUntil by remember { mutableLongStateOf(0L) }     // Button mode: accept a code until then
    var focusTick by remember { mutableIntStateOf(0) }        // bump to refocus on the centre
    val armed = armedUntil > 0
    val buttonMode = cfg.trigger == Trigger.Button

    fun trigger() {
        vm.armScan()
        armedUntil = System.currentTimeMillis() + 5_000
        focusTick++
    }
    LaunchedEffect(armedUntil) {
        if (armedUntil > 0) { delay(armedUntil - System.currentTimeMillis()); armedUntil = 0 }
    }
    LaunchedEffect(buttonMode) { vm.scanTrigger.collect { if (buttonMode) trigger() } }
    DisposableEffect(Unit) { vm.scannerVisible = true; onDispose { vm.scannerVisible = false } }

    val view = LocalView.current
    val tone = remember { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80) }.getOrNull() }
    DisposableEffect(Unit) { onDispose { tone?.release() } }

    val onCode: (Barcode) -> Unit = { b ->
        val raw = b.rawValue
        val wanted = !paused && (!buttonMode || armedUntil > System.currentTimeMillis())
        if (raw != null && wanted && vm.onScanned(raw, ScanFormat.fromMlkit(b.format))) {
            if (buttonMode) armedUntil = 0
            if (cfg.beep) tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            if (cfg.vibrate) view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS
            )
        }
    }

    val camera: @Composable (Modifier) -> Unit = { m ->
        Box(m.clip(MaterialTheme.shapes.large).background(Color(0xFF171320))) {
            if (cfg.formats.isEmpty()) {
                Text("Pick at least one barcode type below.", color = Color.White, modifier = Modifier.align(Alignment.Center))
            } else {
                val active = connected && !paused && (!buttonMode || armed)
                CameraPreview(cfg.formats, active, torch, focusTick, onCode, { hasFlash = it }, Modifier.fillMaxSize())
                ScanReticle(active, Modifier.align(Alignment.Center).fillMaxWidth(0.74f).height(106.dp))
                val hint = when {
                    !connected -> "Connect a bridge to scan"
                    buttonMode && armed -> "Aim at the code…"
                    buttonMode -> "Tap Scan barcode or press a volume key"
                    paused -> "Paused"
                    else -> null
                }
                hint?.let {
                    Text(it, color = Color.White, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                            .background(Color(0xE0201731), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 7.dp))
                }
            }
        }
    }

    val controls: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (buttonMode) {
                Button(onClick = ::trigger, enabled = connected, shape = MaterialTheme.shapes.medium, modifier = Modifier.weight(1f).height(50.dp)) {
                    Text(if (armed) "Scanning…" else "Scan barcode", fontWeight = FontWeight.SemiBold)
                }
            } else {
                Button(
                    onClick = { if (paused) vm.armScan() else vm.pauseScanning() },
                    enabled = connected,
                    modifier = Modifier.weight(1f),
                ) { Text(if (paused) "Resume" else "Pause") }
            }
            if (hasFlash) OutlinedButton(onClick = { torch = !torch }) { Text(if (torch) "Light off" else "Light on") }
            Button(
                onClick = { armedUntil = 0; vm.stop() },
                enabled = sending,
                shape = MaterialTheme.shapes.medium,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) { Text("STOP", fontWeight = FontWeight.Bold) }
        }
    }

    val history: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Scan history", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                log.firstOrNull()?.let { entry ->
                    TextButton(onClick = { onSaveCode(entry.value, entry.format) }) { Text("Save latest") }
                }
                if (log.isNotEmpty()) TextButton(onClick = vm::clearScanLog) { Text("Clear") }
            }
            if (log.isEmpty()) OutlinedCard(Modifier.fillMaxWidth()) {
                Text("No scans yet", Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
            }
            log.take(12).forEach { e ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(e.value, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val detail = listOfNotNull(e.format?.label, e.note)
                            if (detail.isNotEmpty()) Text(detail.joinToString("  /  "), style = MaterialTheme.typography.bodySmall)
                        }
                        Text(
                            e.state.name,
                            color = when (e.state) {
                                ScanEntry.State.Failed -> MaterialTheme.colorScheme.error
                                ScanEntry.State.Typed, ScanEntry.State.Typing -> MaterialTheme.colorScheme.primary
                                ScanEntry.State.Queued -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }

    val settings: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Scanner settings", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { showSettings = !showSettings }) {
                Text(if (showSettings) "Hide" else "Show")
            }
        }
        if (showSettings) ScanSettings(vm, cfg)
    }

    BoxWithConstraints(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (maxWidth > maxHeight && maxWidth >= 600.dp) {
            // landscape, phone or tablet: camera left, history + settings right
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1.2f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    camera(Modifier.fillMaxWidth().weight(1f))
                    controls()
                    Spacer(Modifier.height(4.dp))
                }
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    connectionCard()
                    history()
                    HorizontalDivider()
                    settings()
                    Spacer(Modifier.height(12.dp))
                }
            }
        } else {
            // portrait: camera on top, sized to the screen (bigger on tablets)
            val camHeight = (maxHeight * 0.42f).coerceIn(140.dp, 520.dp)
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                camera(Modifier.fillMaxWidth().height(camHeight))
                controls()
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    connectionCard()
                    history()
                    HorizontalDivider()
                    settings()
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun ScanReticle(active: Boolean, modifier: Modifier) {
    val stroke = if (active) Color(0xFFD8C5FF) else Color(0xFFA89ABF)
    Canvas(modifier) {
        val length = 20.dp.toPx().coerceAtMost(size.minDimension / 3)
        val width = 2.dp.toPx()
        val inset = width
        val right = size.width - inset
        val bottom = size.height - inset
        for (x in listOf(inset, right)) {
            for (y in listOf(inset, bottom)) {
                val origin = Offset(x, y)
                drawLine(stroke, origin, Offset(x + if (x == inset) length else -length, y), width, StrokeCap.Round)
                drawLine(stroke, origin, Offset(x, y + if (y == inset) length else -length), width, StrokeCap.Round)
            }
        }
        if (active) drawLine(stroke.copy(alpha = 0.6f), Offset(inset, center.y), Offset(right, center.y), 1.dp.toPx())
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScanSettings(vm: MainViewModel, cfg: ScanConfig) {
    val speed by vm.speed.collectAsStateWithLifecycle()
    val layoutId by vm.layoutId.collectAsStateWithLifecycle()
    fun set(c: ScanConfig) = vm.setScanConfig(c)

    Text("Scan", style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Trigger.entries.forEach { t ->
            FilterChip(selected = cfg.trigger == t, onClick = { set(cfg.copy(trigger = t)) },
                label = { Text(if (t == Trigger.Button) "On SCAN / volume key" else "Continuously") })
        }
    }

    Text("Barcode types", style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ScanFormat.entries.forEach { f ->
            val on = f in cfg.formats
            FilterChip(selected = on, onClick = { set(cfg.copy(formats = if (on) cfg.formats - f else cfg.formats + f)) },
                label = { Text(f.label) })
        }
    }
    CheckRow("Code 39 Full ASCII (+A → a, /A → ! …)", cfg.code39FullAscii) { set(cfg.copy(code39FullAscii = it)) }

    Text("After each code, press", style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AfterCode.entries.forEach { a ->
            FilterChip(selected = cfg.after == a, onClick = { set(cfg.copy(after = a)) }, label = { Text(a.label) })
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(cfg.prefix, { set(cfg.copy(prefix = it)) }, label = { Text("Prefix") },
            singleLine = true, modifier = Modifier.weight(1f))
        OutlinedTextField(cfg.suffix, { set(cfg.copy(suffix = it)) }, label = { Text("Suffix") },
            singleLine = true, modifier = Modifier.weight(1f))
    }

    Text("Ignore the same code again for", style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(0, 1, 2, 5, 10).forEach { s ->
            FilterChip(selected = cfg.repeatGuardSec == s, onClick = { set(cfg.copy(repeatGuardSec = s)) },
                label = { Text(if (s == 0) "Off" else "${s}s") })
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        CheckRow("Beep", cfg.beep) { set(cfg.copy(beep = it)) }
        CheckRow("Vibrate", cfg.vibrate) { set(cfg.copy(vibrate = it)) }
    }

    Text("Typing speed", style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Speed.entries.forEach { s ->
            FilterChip(selected = speed == s, onClick = { vm.setSpeed(s) }, label = { Text(s.label) })
        }
    }
    Text(speed.hint, style = MaterialTheme.typography.bodySmall)

    LayoutPicker(vm, layoutId)
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onChange(!checked) }) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label)
    }
}

@androidx.annotation.OptIn(ExperimentalGetImage::class)
@Composable
private fun CameraPreview(
    formats: Set<ScanFormat>,
    active: Boolean,
    torch: Boolean,
    focusTick: Int,
    onCode: (Barcode) -> Unit,
    onFlash: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val activeNow by rememberUpdatedState(active)
    val onCodeNow by rememberUpdatedState(onCode)
    var camera by remember { mutableStateOf<Camera?>(null) }

    val scanner = remember(formats) {
        val list = formats.map { it.mlkit }
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(list.first(), *list.drop(1).toIntArray())
                .build()
        )
    }

    DisposableEffect(owner, scanner) {
        val future = ProcessCameraProvider.getInstance(ctx)
        val main = ContextCompat.getMainExecutor(ctx)
        val worker = Executors.newSingleThreadExecutor()
        var provider: ProcessCameraProvider? = null
        future.addListener({
            val p = future.get()
            provider = p
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            // 1080p instead of the 640x480 default: 1D barcodes decode while still slightly
            // out of focus or far away, which is what made the scanner feel slow to focus
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(worker) { proxy ->
                val media = proxy.image
                if (media == null || !activeNow) { proxy.close(); return@setAnalyzer }
                scanner.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
                    .addOnSuccessListener(main) { codes -> codes.firstOrNull { it.rawValue != null }?.let { onCodeNow(it) } }
                    .addOnCompleteListener { proxy.close() }
            }
            val selector = if (p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
                else CameraSelector.DEFAULT_FRONT_CAMERA
            runCatching {
                p.unbindAll()
                camera = p.bindToLifecycle(owner, selector, preview, analysis).also {
                    onFlash(it.cameraInfo.hasFlashUnit())
                }
            }
        }, main)
        onDispose {
            provider?.unbindAll()
            camera = null
            worker.shutdown()
            scanner.close()
        }
    }

    LaunchedEffect(camera, torch) {
        camera?.let { c -> if (c.cameraInfo.hasFlashUnit()) c.cameraControl.enableTorch(torch) }
    }

    // focus (and expose) on the aiming frame when the camera starts and on every SCAN press
    LaunchedEffect(camera, focusTick) {
        val c = camera ?: return@LaunchedEffect
        val centre = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        runCatching {
            c.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build()
            )
        }
    }

    AndroidView(factory = {
        previewView.apply {
            // tap the picture to focus there
            @SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { v, e ->
                if (e.action == MotionEvent.ACTION_UP) {
                    camera?.let { c ->
                        val pt = meteringPointFactory.createPoint(e.x, e.y)
                        runCatching { c.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt).build()) }
                    }
                    v.performClick()
                }
                true
            }
        }
    }, modifier = modifier)
}
