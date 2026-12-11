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
import androidx.compose.foundation.border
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kbbridge.scan.AfterCode
import app.kbbridge.scan.ScanConfig
import app.kbbridge.scan.ScanFormat
import app.kbbridge.scan.Trigger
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
fun ScannerScreen(vm: MainViewModel, connectionCard: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val cfg by vm.scanConfig.collectAsStateWithLifecycle()
    val log by vm.scanLog.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    var paused by rememberSaveable { mutableStateOf(false) }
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
        val wanted = if (buttonMode) armedUntil > System.currentTimeMillis() else !paused
        if (raw != null && wanted && vm.onScanned(raw, ScanFormat.fromMlkit(b.format))) {
            if (buttonMode) armedUntil = 0
            if (cfg.beep) tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            if (cfg.vibrate) view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS
            )
        }
    }

    val camera: @Composable (Modifier) -> Unit = { m ->
        Box(m.clip(RoundedCornerShape(12.dp)).background(Color.Black)) {
            if (cfg.formats.isEmpty()) {
                Text("Pick at least one barcode type below.", color = Color.White, modifier = Modifier.align(Alignment.Center))
            } else {
                val active = if (buttonMode) armed else !paused
                CameraPreview(cfg.formats, active, torch, focusTick, onCode, { hasFlash = it }, Modifier.fillMaxSize())
                // aiming frame
                Box(
                    Modifier.align(Alignment.Center).fillMaxWidth(0.75f).height(110.dp)
                        .border(if (active) 3.dp else 2.dp, if (active) Color(0xFF5FC9C9) else Color.Gray, RoundedCornerShape(8.dp))
                )
                val hint = when {
                    buttonMode && armed -> "Aim at the code…"
                    buttonMode -> "Press SCAN or a volume key"
                    paused -> "Paused"
                    else -> null
                }
                hint?.let {
                    Text(it, color = Color.White, fontSize = 18.sp,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                            .background(Color(0x88000000), RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
        }
    }

    val controls: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (buttonMode) {
                Button(onClick = ::trigger, modifier = Modifier.weight(1f).height(64.dp)) {
                    Text(if (armed) "Scanning…" else "SCAN", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Button(onClick = { paused = !paused }) { Text(if (paused) "Resume" else "Pause") }
            }
            if (hasFlash) OutlinedButton(onClick = { torch = !torch }) { Text(if (torch) "Light off" else "Light on") }
            if (sending) Button(
                onClick = vm::stop,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
            ) { Text("STOP", fontWeight = FontWeight.Bold) }
        }
    }

    val history: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Scanned", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (log.isNotEmpty()) TextButton(onClick = vm::clearScanLog) { Text("Clear") }
            }
            if (log.isEmpty()) Text("Nothing yet. Point the camera at a barcode.", style = MaterialTheme.typography.bodySmall)
            log.take(12).forEach { e ->
                val (mark, color) = when (e.state) {
                    ScanEntry.State.Queued -> "…" to Color.Gray
                    ScanEntry.State.Typing -> "⌨" to Color(0xFFE0A000)
                    ScanEntry.State.Typed -> "✓" to Color(0xFF2E9E44)
                    ScanEntry.State.Failed -> "✗" to MaterialTheme.colorScheme.error
                }
                Row(verticalAlignment = Alignment.Top) {
                    Text(mark, color = color, modifier = Modifier.width(22.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.value, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            listOfNotNull(e.format?.label, e.note).joinToString("  •  "),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (e.state == ScanEntry.State.Failed) MaterialTheme.colorScheme.error else Color.Gray,
                        )
                    }
                }
            }
        }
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
                    ScanSettings(vm, cfg)
                    Spacer(Modifier.height(12.dp))
                }
            }
        } else {
            // portrait: camera on top, sized to the screen (bigger on tablets)
            val camHeight = (maxHeight * 0.42f).coerceIn(220.dp, 520.dp)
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
                    ScanSettings(vm, cfg)
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScanSettings(vm: MainViewModel, cfg: ScanConfig) {
    val speed by vm.speed.collectAsStateWithLifecycle()
    val layoutId by vm.layoutId.collectAsStateWithLifecycle()
    fun set(c: ScanConfig) = vm.setScanConfig(c)

    Text("Scanner settings", style = MaterialTheme.typography.titleSmall)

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
    Text("Fewer types = faster and fewer misreads.", style = MaterialTheme.typography.bodySmall)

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
