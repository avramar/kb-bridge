package app.kbbridge.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.kbbridge.keyboard.Layout
import app.kbbridge.protocol.Event
import app.kbbridge.protocol.HidKey
import app.kbbridge.protocol.Mod
import app.kbbridge.send.KeyUnit
import app.kbbridge.send.Packer
import app.kbbridge.send.Sender
import app.kbbridge.scan.ScanConfig
import app.kbbridge.scan.ScanFormat
import app.kbbridge.send.Progress
import app.kbbridge.transport.BleTransport
import app.kbbridge.transport.LinkState
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class SendMode { Raw, Packed }

/** Typing speed presets. [msPerKey] is a measured-ish average used for the time estimate. */
enum class Speed(val label: String, val holdMs: Int, val gapMs: Int, val rollover: Boolean, val msPerKey: Double, val hint: String) {
    Safe("Safe", 6, 6, false, 14.0, "Remote desktop, virtual machines, slow or busy PCs."),
    Fast("Fast", 2, 1, false, 5.0, "Most local PCs."),
    Turbo("Turbo", 1, 0, true, 2.2, "About as fast as a barcode scanner. If characters go missing, use Fast."),
}

data class Plan(val units: List<KeyUnit>, val missing: Set<String>, val keyCount: Int, val seconds: Int)

/** One line in the scanner's history. */
data class ScanEntry(val id: Long, val value: String, val format: ScanFormat?, val state: State, val note: String? = null) {
    enum class State { Queued, Typing, Typed, Failed }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("kbbridge", Context.MODE_PRIVATE)

    val layouts: List<Layout> = Layout.parseAll(
        app.assets.open("layouts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    )

    val ble = BleTransport(app, viewModelScope)
    val sender = Sender(ble)
    private var job: Job? = null

    val text = MutableStateFlow(prefs.getString("text", "") ?: "")
    val layoutId = MutableStateFlow(prefs.getString("layout", "fr") ?: "fr")
    val mode = MutableStateFlow(runCatching { SendMode.valueOf(prefs.getString("mode", "Packed")!!) }.getOrDefault(SendMode.Packed))
    val openPowerShell = MutableStateFlow(prefs.getBoolean("openPs", true))
    val openPsAdmin = MutableStateFlow(prefs.getBoolean("openPsAdmin", false))
    val speed = MutableStateFlow(runCatching { Speed.valueOf(prefs.getString("speed", "Fast")!!) }.getOrDefault(Speed.Fast))
    val lastAddress = MutableStateFlow(prefs.getString("lastAddress", null))

    val sending = MutableStateFlow(false)
    /** One job types at a time (main Send and scanned codes share the ESP). */
    private val typingLock = Mutex()

    // ---------------- barcode scanner ----------------
    val scanConfig = MutableStateFlow(ScanConfig.load(prefs))
    val scanLog = MutableStateFlow<List<ScanEntry>>(emptyList())
    private val scanQueue = Channel<ScanEntry>(Channel.UNLIMITED)
    private var lastScanValue: String? = null
    private var lastScanAt = 0L
    private var scanIds = 0L

    fun setScanConfig(c: ScanConfig) { scanConfig.value = c; c.save(prefs) }

    /**
     * Called by the camera for every decoded code. Returns true when the code was accepted
     * (so the screen beeps), false when it is a repeat inside the guard time.
     */
    fun onScanned(raw: String, format: ScanFormat?): Boolean {
        val now = System.currentTimeMillis()
        val guard = scanConfig.value.repeatGuardSec * 1000L
        if (raw == lastScanValue && (guard == 0L || now - lastScanAt < guard)) {
            if (guard > 0) lastScanAt = now          // keep ignoring while the code stays in view
            return false
        }
        lastScanValue = raw
        lastScanAt = now
        val e = ScanEntry(++scanIds, raw, format, ScanEntry.State.Queued)
        scanLog.value = (listOf(e) + scanLog.value).take(50)
        scanQueue.trySend(e)
        return true
    }

    /** Hardware trigger (volume keys) while the scanner screen is open. */
    val scanTrigger = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    @Volatile var scannerVisible = false

    /** A deliberate SCAN press may read the same code again right away. */
    fun armScan() { lastScanValue = null }

    fun clearScanLog() { scanLog.value = emptyList(); lastScanValue = null }

    private fun updateScan(id: Long, state: ScanEntry.State, note: String? = null) {
        scanLog.value = scanLog.value.map { if (it.id == id) it.copy(state = state, note = note) else it }
    }

    private suspend fun typeScan(e: ScanEntry) {
        val cfg = scanConfig.value
        val enc = layout().encode(cfg.textFor(e.value, e.format))
        when {
            enc.missing.isNotEmpty() ->
                return updateScan(e.id, ScanEntry.State.Failed, "Can't type on ${layout().name}: " + enc.missing.joinToString(" "))
            ble.state.value != LinkState.Connected ->
                return updateScan(e.id, ScanEntry.State.Failed, "Not connected to the KB Bridge")
        }
        typingLock.withLock {
            sending.value = true
            updateScan(e.id, ScanEntry.State.Typing)
            try {
                val s = speed.value
                val j = viewModelScope.launch { sender.run(enc.units, s.holdMs, s.gapMs, s.rollover) }
                job = j
                j.join()
                val p = sender.progress.value
                if (p?.phase == Progress.Phase.Done) updateScan(e.id, ScanEntry.State.Typed)
                else updateScan(e.id, ScanEntry.State.Failed, p?.message ?: "Stopped")
            } finally {
                sending.value = false
            }
        }
    }

    init {
        viewModelScope.launch { for (e in scanQueue) typeScan(e) }
    }

    fun layout(): Layout = layouts.firstOrNull { it.id == layoutId.value } ?: layouts.first()

    fun setText(v: String) { text.value = v; prefs.edit().putString("text", v).apply() }
    fun setLayout(id: String) { layoutId.value = id; prefs.edit().putString("layout", id).apply() }
    fun setMode(m: SendMode) { mode.value = m; prefs.edit().putString("mode", m.name).apply() }
    fun setOpenPs(v: Boolean) { openPowerShell.value = v; prefs.edit().putBoolean("openPs", v).apply() }
    fun setOpenPsAdmin(v: Boolean) { openPsAdmin.value = v; prefs.edit().putBoolean("openPsAdmin", v).apply() }
    fun setSpeed(v: Speed) { speed.value = v; prefs.edit().putString("speed", v.name).apply() }

    fun connect(address: String) {
        lastAddress.value = address
        prefs.edit().putString("lastAddress", address).apply()
        ble.connect(address)
    }

    /** See [BleTransport.forgetPairing]. */
    fun forgetPairing(): Int = ble.forgetPairing(lastAddress.value)

    /** Everything that will be typed, as key units, plus a time estimate. */
    fun plan(): Plan {
        val l = layout()
        val units = ArrayList<KeyUnit>()
        val missing = LinkedHashSet<String>()

        if (openPowerShell.value) {
            units += listOf(Event.Key(Mod.WIN, HidKey.R))
            units += listOf(Event.Delay(700))
            l.encode("powershell").also { missing += it.missing; units += it.units }
            if (openPsAdmin.value) {
                // Ctrl+Shift+Enter in the Run box = run as administrator; then answer the
                // UAC prompt with Alt+Y ("Yes" on English Windows). The PC user must be an admin.
                units += listOf(Event.Key(Mod.CTRL or Mod.SHIFT, HidKey.ENTER))
                units += listOf(Event.Delay(2500))
                units += listOf(Event.Key(Mod.ALT, HidKey.Y))
                units += listOf(Event.Delay(2500))
            } else {
                units += listOf(Event.Key(0, HidKey.ENTER))
                units += listOf(Event.Delay(2000))
            }
        }

        val body = when (mode.value) {
            SendMode.Raw -> text.value
            SendMode.Packed -> Packer.pack(text.value)
        }
        l.encode(body).also { missing += it.missing; units += it.units }

        val keys = units.sumOf { u -> u.count { it is Event.Key } }
        val delayMs = units.sumOf { u -> u.sumOf { (it as? Event.Delay)?.ms ?: 0 } }
        val seconds = (keys * speed.value.msPerKey + delayMs) / 1000.0
        return Plan(units, missing, keys, kotlin.math.ceil(seconds).toInt())
    }

    fun send() {
        if (sending.value) return
        val p = plan()
        if (p.missing.isNotEmpty() || p.units.isEmpty()) return
        sending.value = true
        job = viewModelScope.launch {
            typingLock.withLock {
                try {
                    val s = speed.value
                    sender.run(p.units, s.holdMs, s.gapMs, s.rollover)
                } finally {
                    sending.value = false
                }
            }
        }
    }

    fun clearFlags() {
        viewModelScope.launch { runCatching { ble.send(app.kbbridge.protocol.Proto.clearFlags()) } }
    }

    fun stop() {
        job?.cancel()
    }

    override fun onCleared() {
        ble.disconnect()
        super.onCleared()
    }
}
