package app.kbbridge.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.kbbridge.keyboard.Layout
import app.kbbridge.library.BridgeLibrary
import app.kbbridge.library.LibraryEntry
import app.kbbridge.library.TransferRecord
import app.kbbridge.portal.DEFAULT_LAN
import app.kbbridge.portal.normalizePortalHost
import app.kbbridge.portal.portalHostFor
import app.kbbridge.portal.resolveEspPortal
import app.kbbridge.protocol.Event
import app.kbbridge.protocol.HidKey
import app.kbbridge.protocol.Mod
import app.kbbridge.send.KeyUnit
import app.kbbridge.send.Packer
import app.kbbridge.send.Sender
import app.kbbridge.scan.ScanConfig
import app.kbbridge.scan.ScanFormat
import app.kbbridge.scan.ScanQueue
import app.kbbridge.send.Progress
import app.kbbridge.transport.BleTransport
import app.kbbridge.transport.LinkState
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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

data class LanStatus(val host: String, val ip: String? = null, val checking: Boolean = false, val error: String? = null)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("kbbridge", Context.MODE_PRIVATE)

    val layouts: List<Layout> = Layout.parseAll(
        app.assets.open("layouts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    )

    val ble = BleTransport(app, viewModelScope)
    val sender = Sender(ble)
    val library = BridgeLibrary(prefs)
    private var job: Job? = null
    private var disconnectJob: Job? = null

    val text = MutableStateFlow(prefs.getString("text", "") ?: "")
    val layoutId = MutableStateFlow(prefs.getString("layout", "fr") ?: "fr")
    val mode = MutableStateFlow(runCatching { SendMode.valueOf(prefs.getString("mode", "Packed")!!) }.getOrDefault(SendMode.Packed))
    val openPowerShell = MutableStateFlow(prefs.getBoolean("openPs", true))
    val openPsAdmin = MutableStateFlow(prefs.getBoolean("openPsAdmin", false))
    val speed = MutableStateFlow(runCatching { Speed.valueOf(prefs.getString("speed", "Fast")!!) }.getOrDefault(Speed.Fast))
    val lastAddress = MutableStateFlow(prefs.getString("lastAddress", null))
    val autoReconnect = MutableStateFlow(prefs.getBoolean("autoReconnect", true))
    val disconnecting = MutableStateFlow(false)
    val lan = MutableStateFlow(LanStatus(prefs.getString("portalHost", null) ?: DEFAULT_LAN))
    private var resumeAttempted = false
    private var lanJob: Job? = null

    val sending = MutableStateFlow(false)
    /** One job types at a time (main Send and scanned codes share the ESP). */
    private val typingLock = Mutex()

    // ---------------- barcode scanner ----------------
    val scanConfig = MutableStateFlow(ScanConfig.load(prefs))
    val scanLog = MutableStateFlow<List<ScanEntry>>(emptyList())
    private val scanQueue = ScanQueue<ScanEntry>()
    val scanPaused = scanQueue.paused
    private var lastScanValue: String? = null
    private var lastScanAt = 0L
    private var scanIds = 0L

    fun setScanConfig(c: ScanConfig) { scanConfig.value = c; c.save(prefs) }

    /**
     * Called by the camera for every decoded code. Returns true when the code was accepted
     * (so the screen beeps).
     */
    fun onScanned(raw: String, format: ScanFormat?): Boolean {
        if (scanPaused.value || ble.state.value != LinkState.Connected) return false
        val now = System.currentTimeMillis()
        val guard = scanConfig.value.repeatGuardSec * 1000L
        if (raw == lastScanValue && (guard == 0L || now - lastScanAt < guard)) {
            if (guard > 0) lastScanAt = now          // keep ignoring while the code stays in view
            return false
        }
        val e = ScanEntry(++scanIds, raw, format, ScanEntry.State.Queued)
        return scanQueue.offer(e, ble.state.value == LinkState.Connected) {
            lastScanValue = raw
            lastScanAt = now
            scanLog.value = (listOf(e) + scanLog.value).take(50)
        }
    }

    /** Hardware trigger (volume keys) while the scanner screen is open. */
    val scanTrigger = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    @Volatile var scannerVisible = false

    /** A deliberate SCAN press may read the same code again right away. */
    fun armScan() {
        lastScanValue = null
        scanQueue.resume()
    }

    fun pauseScanning() = scanQueue.pause()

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
        coroutineScope {
            sending.value = true
            updateScan(e.id, ScanEntry.State.Typing)
            try {
                val s = speed.value
                val before = sender.progress.value
                val j = launch(start = CoroutineStart.LAZY) { sender.run(enc.units, s.holdMs, s.gapMs, s.rollover) }
                job = j
                j.join()
                val p = sender.progress.value
                recordTransfer("Barcode scan", before)
                if (!j.isCancelled && p?.phase == Progress.Phase.Done) updateScan(e.id, ScanEntry.State.Typed)
                else if (j.isCancelled) updateScan(e.id, ScanEntry.State.Failed, "Stopped")
                else {
                    val reason = p?.message ?: "Stopped"
                    updateScan(e.id, ScanEntry.State.Failed, reason)
                    discardPendingScans(reason)
                }
            } finally {
                job = null
                sending.value = false
            }
        }
    }

    init {
        viewModelScope.launch {
            for (wake in scanQueue.ready) {
                typingLock.withLock {
                    while (true) typeScan(scanQueue.poll() ?: break)
                }
            }
        }
        viewModelScope.launch {
            var wasConnected = false
            ble.state.collect { state ->
                if (wasConnected && state != LinkState.Connected) cancelTyping("Connection lost")
                wasConnected = state == LinkState.Connected
                if (state == LinkState.Connected) {
                    ble.connectedAddress.value?.let { address ->
                        lastAddress.value = address
                        prefs.edit().putString("lastAddress", address).apply()
                    }
                    refreshLan()
                }
            }
        }
        ble.setAutoReconnect(autoReconnect.value)
    }

    fun layout(): Layout = layouts.firstOrNull { it.id == layoutId.value } ?: layouts.first()

    fun setText(v: String) { text.value = v; prefs.edit().putString("text", v).apply() }
    fun setLayout(id: String) { layoutId.value = id; prefs.edit().putString("layout", id).apply() }
    fun setMode(m: SendMode) { mode.value = m; prefs.edit().putString("mode", m.name).apply() }
    fun setOpenPs(v: Boolean) { openPowerShell.value = v; prefs.edit().putBoolean("openPs", v).apply() }
    fun setOpenPsAdmin(v: Boolean) { openPsAdmin.value = v; prefs.edit().putBoolean("openPsAdmin", v).apply() }
    fun setSpeed(v: Speed) { speed.value = v; prefs.edit().putString("speed", v.name).apply() }

    fun connect(address: String) {
        if (disconnecting.value) return
        resumeAttempted = true
        if (ble.state.value == LinkState.Connected) cancelTyping("Connection changed")
        ble.connect(address)
    }

    fun resumeSavedConnection() {
        if (resumeAttempted || !autoReconnect.value) return
        resumeAttempted = true
        val address = lastAddress.value ?: return
        if (ble.state.value == LinkState.Disconnected && !ble.scanning.value && ble.isBonded(address)) {
            ble.connect(address)
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        autoReconnect.value = enabled
        prefs.edit().putBoolean("autoReconnect", enabled).apply()
        ble.setAutoReconnect(enabled)
        if (enabled) {
            resumeAttempted = false
            resumeSavedConnection()
        }
    }

    fun setPortalAddress(address: String) {
        val host = normalizePortalHost(address)
        prefs.edit().putString("portalHost", host).apply()
        lanJob?.cancel()
        refreshLan(force = true)
    }

    fun refreshLan(force: Boolean = false) {
        val host = prefs.getString("portalHost", null) ?: portalHostFor(ble.connectedName.value)
        if (!force && lanJob?.isActive == true && lan.value.host == host) return
        lanJob?.cancel()
        lan.value = LanStatus(host, lan.value.ip.takeIf { lan.value.host == host }, checking = true)
        lanJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { resolveEspPortal(host) } }
            lan.value = result.fold(
                onSuccess = { LanStatus(host, it) },
                onFailure = { LanStatus(host, error = it.message ?: "ESP portal unavailable") },
            )
        }
    }

    fun loadLibraryEntry(entry: LibraryEntry) {
        if (sending.value) return
        setText(entry.value)
        setMode(SendMode.Raw)
        setOpenPs(false)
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
        val p = plan()
        if (p.missing.isNotEmpty() || p.units.isEmpty()) return
        startSend(p.units, speed.value, if (mode.value == SendMode.Packed) "PowerShell" else "Raw text")
    }

    fun sendTest() {
        if (ble.status.value?.usbConnected != true) return
        val sample = layout().encode("kb bridge test 0123456789 ".repeat(10).trimEnd())
        if (sample.missing.isEmpty()) startSend(sample.units, Speed.Safe, "Test output")
    }

    private fun startSend(units: List<KeyUnit>, speed: Speed, label: String) {
        if (sending.value || disconnectJob?.isActive == true || ble.state.value != LinkState.Connected) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!typingLock.tryLock()) return@launch
            sending.value = true
            job = currentCoroutineContext()[Job]
            val before = sender.progress.value
            try {
                sender.run(units, speed.holdMs, speed.gapMs, speed.rollover)
                val progress = sender.progress.value
                if (progress?.phase == Progress.Phase.Failed) {
                    discardPendingScans(progress.message ?: "Typing failed")
                }
            } finally {
                recordTransfer(label, before)
                job = null
                sending.value = false
                typingLock.unlock()
            }
        }
    }

    private fun recordTransfer(label: String, previous: Progress?) {
        val progress = sender.progress.value ?: return
        if (progress === previous || progress.phase !in listOf(Progress.Phase.Done, Progress.Phase.Stopped, Progress.Phase.Failed)) return
        library.record(TransferRecord(System.currentTimeMillis(), label, progress.phase.name, progress.typed))
    }

    fun clearFlags() {
        viewModelScope.launch { runCatching { ble.send(app.kbbridge.protocol.Proto.clearFlags()) } }
    }

    private fun discardPendingScans(reason: String) {
        scanQueue.stop { updateScan(it.id, ScanEntry.State.Failed, reason) }
    }

    private fun cancelTyping(reason: String) {
        discardPendingScans(reason)
        job?.cancel()
    }

    fun stop() = cancelTyping("Stopped")

    fun disconnect() {
        if (disconnectJob?.isActive == true) return
        resumeAttempted = true
        val activeJob = job
        cancelTyping("Disconnected")
        disconnecting.value = true
        disconnectJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                activeJob?.join()
                ble.disconnect()
            } finally {
                disconnecting.value = false
            }
        }
    }

    override fun onCleared() {
        ble.disconnect()
        super.onCleared()
    }
}
