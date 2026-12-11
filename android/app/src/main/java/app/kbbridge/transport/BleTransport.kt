package app.kbbridge.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import app.kbbridge.protocol.DeviceStatus
import app.kbbridge.protocol.Proto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException

data class FoundDevice(val name: String, val address: String, val rssi: Int)

@SuppressLint("MissingPermission") // the UI asks for Bluetooth permissions before using this class
class BleTransport(
    private val ctx: Context,
    private val scope: CoroutineScope,
) : Transport {

    override val kind = "Bluetooth"

    private val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter

    private val _state = MutableStateFlow(LinkState.Disconnected)
    override val state: StateFlow<LinkState> = _state
    private val _status = MutableStateFlow<DeviceStatus?>(null)
    override val status: StateFlow<DeviceStatus?> = _status
    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error

    val devices = MutableStateFlow<List<FoundDevice>>(emptyList())
    val scanning = MutableStateFlow(false)
    val connectedName = MutableStateFlow<String?>(null)

    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    override val maxFrame: Int get() = (mtu - 3).coerceIn(20, 244)

    /** Only one GATT operation may be in flight; this mutex plus [pending] enforce it. */
    private val opMutex = Mutex()
    @Volatile private var pending: CompletableDeferred<Int>? = null
    private var connected = CompletableDeferred<Boolean>()
    private var connectJob: Job? = null

    /** Device the user asked to be connected to; null after a user Disconnect. Drives auto-reconnect. */
    @Volatile private var wanted: String? = null
    private var reconnectJob: Job? = null

    val bluetoothOn: Boolean get() = adapter?.isEnabled == true

    // ---------------- scanning ----------------
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: "KB-Bridge"
            val d = FoundDevice(name, result.device.address, result.rssi)
            devices.value = (devices.value.filter { it.address != d.address } + d).sortedByDescending { it.rssi }
        }

        override fun onScanFailed(errorCode: Int) {
            _error.value = "Bluetooth scan failed ($errorCode)"
            scanning.value = false
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            _error.value = "Bluetooth is off"
            return
        }
        stopScan()
        devices.value = emptyList()
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Proto.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, scanCb)
        scanning.value = true
        scope.launch {
            delay(12_000)
            stopScan()
        }
    }

    fun stopScan() {
        if (scanning.value) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
            scanning.value = false
        }
    }

    // ---------------- pairing ----------------
    /**
     * Removes Android's pairing with the KB Bridge. Needed when the ESP lost its keys (full flash
     * erase): Android then fails with "key missing" and drops every connection.
     * Matches the last used address, the KB Bridge service UUID or a "KB-Bridge" name.
     * @return number of pairings removed, or -1 if Android refused (user must use Settings).
     */
    fun forgetPairing(lastAddress: String?): Int {
        disconnect()
        val bonded = adapter?.bondedDevices ?: return 0
        val targets = bonded.filter { d ->
            d.address.equals(lastAddress, ignoreCase = true) ||
                d.uuids?.any { it.uuid == Proto.SERVICE } == true ||
                d.name?.contains("KB-Bridge", ignoreCase = true) == true
        }
        var removed = 0
        for (d in targets) {
            // BluetoothDevice.removeBond() is a hidden API; Android may refuse it for normal apps.
            val ok = runCatching { d.javaClass.getMethod("removeBond").invoke(d) as Boolean }
                .onFailure { Log.w(TAG, "removeBond failed for ${d.address}", it) }
                .getOrDefault(false)
            if (!ok) return -1
            removed++
        }
        return removed
    }

    // ---------------- connecting ----------------
    fun connect(address: String) {
        stopScan()
        disconnect()
        wanted = address
        startConnect(address)
    }

    private fun startConnect(address: String) {
        val device = adapter?.getRemoteDevice(address) ?: return
        _state.value = LinkState.Connecting
        connectJob = scope.launch {
            try {
                doConnect(device)
                _error.value = null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "connect failed", e)
                val wasPairing = _state.value == LinkState.Pairing
                _error.value = e.message ?: e.toString()
                teardown()
                // a failed or cancelled pairing must not pop the passkey dialog again and again
                if (wasPairing) wanted = null else scheduleReconnect()
            }
        }
    }

    /**
     * The link dropped without the user asking (radio noise, ESP restart, Wi-Fi coexistence on
     * the ESP): keep trying in the background until it is back or the user taps Disconnect.
     */
    private fun scheduleReconnect() {
        val address = wanted ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var wait = 1_000L
            while (wanted == address && _state.value != LinkState.Connected) {
                _state.value = LinkState.Connecting
                delay(wait)
                if (wanted != address) break
                if (adapter?.isEnabled != true) { wait = 3_000; continue }
                Log.i(TAG, "reconnecting to $address")
                startConnect(address)
                connectJob?.join()
                wait = (wait * 2).coerceAtMost(10_000)
            }
        }
    }

    private suspend fun doConnect(device: BluetoothDevice) {
        connected = CompletableDeferred()
        gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        withTimeout(15_000) { if (!connected.await()) throw IOException("Could not connect") }
        val g = gatt ?: throw IOException("Disconnected")

        // Bigger packets: up to 122 keys per write instead of 9
        runCatching { op(3_000) { g.requestMtu(247) } }

        if (op(10_000) { g.discoverServices() } != BluetoothGatt.GATT_SUCCESS)
            throw IOException("Service discovery failed")
        val svc = g.getService(Proto.SERVICE) ?: throw IOException("Not a KB Bridge device")
        rx = svc.getCharacteristic(Proto.RX) ?: throw IOException("RX characteristic missing")
        val tx = svc.getCharacteristic(Proto.TX) ?: throw IOException("TX characteristic missing")

        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            _state.value = LinkState.Pairing
            bond(device)
        }

        g.setCharacteristicNotification(tx, true)
        val cccd = tx.getDescriptor(Proto.CCCD) ?: throw IOException("Notify descriptor missing")
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val st = op(5_000) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, enable) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = enable
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }
        if (st != BluetoothGatt.GATT_SUCCESS) throw IOException("Could not enable notifications ($st)")

        connectedName.value = device.name ?: device.address
        _state.value = LinkState.Connected
        send(Proto.ping())
    }

    /** Pairs with the ESP. Android shows a dialog asking for the 6-digit passkey. */
    private suspend fun bond(device: BluetoothDevice) {
        val done = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (d?.address != device.address) return
                when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                    BluetoothDevice.BOND_BONDED -> done.complete(true)
                    BluetoothDevice.BOND_NONE -> done.complete(false)
                }
            }
        }
        ContextCompat.registerReceiver(
            ctx, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        try {
            if (!device.createBond() && device.bondState != BluetoothDevice.BOND_BONDING)
                throw IOException("Pairing could not start")
            val ok = withTimeout(90_000) { done.await() }
            if (!ok) throw IOException("Pairing failed or was cancelled (wrong passkey?)")
        } finally {
            ctx.unregisterReceiver(receiver)
        }
    }

    /** User-requested disconnect: also stops auto-reconnect. */
    override fun disconnect() {
        wanted = null
        reconnectJob?.cancel()
        reconnectJob = null
        teardown()
    }

    private fun teardown() {
        connectJob?.cancel()
        connectJob = null
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
        rx = null
        mtu = 23
        pending?.complete(-1)
        pending = null
        _status.value = null
        connectedName.value = null
        _state.value = LinkState.Disconnected
    }

    // ---------------- sending ----------------
    override suspend fun send(frame: ByteArray) {
        val g = gatt ?: throw IOException("Not connected")
        val c = rx ?: throw IOException("Not connected")
        require(frame.size <= maxFrame) { "Frame too big: ${frame.size} > $maxFrame" }
        val st = op(5_000) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                        BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                c.value = frame
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        }
        if (st != BluetoothGatt.GATT_SUCCESS) throw IOException("Write failed (GATT $st)")
    }

    /** Runs one GATT operation and waits for its callback status. */
    private suspend fun op(timeoutMs: Long, start: () -> Boolean): Int = opMutex.withLock {
        val d = CompletableDeferred<Int>()
        pending = d
        try {
            if (!start()) throw IOException("Bluetooth busy or disconnected")
            withTimeout(timeoutMs) { d.await() }
        } finally {
            pending = null
        }
    }

    // ---------------- GATT callbacks ----------------
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected.complete(false)
                if (_state.value == LinkState.Connected) {
                    _error.value = "Connection lost, reconnecting…"
                    scope.launch { teardown(); scheduleReconnect() }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            pending?.complete(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pending?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray,
        ) {
            if (c.uuid == Proto.TX) DeviceStatus.parse(value)?.let { _status.value = it }
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            if (c.uuid == Proto.TX) DeviceStatus.parse(v)?.let { _status.value = it }
        }
    }

    companion object { private const val TAG = "KbBle" }
}
