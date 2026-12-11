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
import app.kbbridge.transport.BleTransport
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

enum class SendMode { Raw, Packed }

data class Plan(val units: List<KeyUnit>, val missing: Set<String>, val keyCount: Int, val seconds: Int)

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
    val gapMs = MutableStateFlow(prefs.getInt("gap", 6))
    val holdMs = MutableStateFlow(prefs.getInt("hold", 6))
    val lastAddress = MutableStateFlow(prefs.getString("lastAddress", null))

    val sending = MutableStateFlow(false)

    fun layout(): Layout = layouts.firstOrNull { it.id == layoutId.value } ?: layouts.first()

    fun setText(v: String) { text.value = v; prefs.edit().putString("text", v).apply() }
    fun setLayout(id: String) { layoutId.value = id; prefs.edit().putString("layout", id).apply() }
    fun setMode(m: SendMode) { mode.value = m; prefs.edit().putString("mode", m.name).apply() }
    fun setOpenPs(v: Boolean) { openPowerShell.value = v; prefs.edit().putBoolean("openPs", v).apply() }
    fun setGap(v: Int) { gapMs.value = v; prefs.edit().putInt("gap", v).apply() }
    fun setHold(v: Int) { holdMs.value = v; prefs.edit().putInt("hold", v).apply() }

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
            units += listOf(Event.Key(0, HidKey.ENTER))
            units += listOf(Event.Delay(2000))
        }

        val body = when (mode.value) {
            SendMode.Raw -> text.value
            SendMode.Packed -> Packer.pack(text.value)
        }
        l.encode(body).also { missing += it.missing; units += it.units }

        val keys = units.sumOf { u -> u.count { it is Event.Key } }
        val delayMs = units.sumOf { u -> u.sumOf { (it as? Event.Delay)?.ms ?: 0 } }
        val perKey = holdMs.value + gapMs.value + 2
        return Plan(units, missing, keys, ((keys * perKey + delayMs) / 1000))
    }

    fun send() {
        if (sending.value) return
        val p = plan()
        if (p.missing.isNotEmpty() || p.units.isEmpty()) return
        sending.value = true
        job = viewModelScope.launch {
            try {
                sender.run(p.units, holdMs.value, gapMs.value)
            } finally {
                sending.value = false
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
