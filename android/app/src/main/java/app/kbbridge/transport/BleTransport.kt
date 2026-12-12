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
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import app.kbbridge.protocol.DeviceStatus
import app.kbbridge.protocol.Proto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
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
    private var notificationId = 0L
    override val status: StateFlow<DeviceStatus?> = _status
    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error

    val devices = MutableStateFlow<List<FoundDevice>>(emptyList())
    val scanning = MutableStateFlow(false)
    val scanEndsAt = MutableStateFlow(0L)
    val linkStep = MutableStateFlow("")
    val connectedName = MutableStateFlow<String?>(null)
    val connectedAddress = MutableStateFlow<String?>(null)

    private var gatt: BluetoothGatt? = null
    override var connectionId = 0L
        private set
    private var rx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    override val maxFrame: Int get() = (mtu - 3).coerceIn(20, 244)

    /** Only one GATT operation may be in flight; this mutex plus [pending] enforce it. */
    private val opMutex = Mutex()
    private enum class Operation { Mtu, Services, Descriptor, Write }
    private var pending: Pair<Operation, CompletableDeferred<Int>>? = null
    private var connected = CompletableDeferred<Boolean>()
    private var connectJob: Job? = null

    /** Device the user asked to be connected to; null after a user Disconnect. Drives auto-reconnect. */
    @Volatile private var wanted: String? = null
    private var reconnectJob: Job? = null
    private var scanJob: Job? = null
    private var scanCallback: ScanCallback? = null
    private var autoReconnect = true

    val bluetoothOn: Boolean get() = adapter?.isEnabled == true

    // ---------------- scanning ----------------
    private fun newScanCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val source = this
            scope.launch {
                if (scanCallback !== source) return@launch
                val name = result.scanRecord?.deviceName ?: result.device.name ?: "KB-Bridge"
                val d = FoundDevice(name, result.device.address, result.rssi)
                devices.value = (devices.value.filter { it.address != d.address } + d).sortedByDescending { it.rssi }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            if (scanCallback === this) {
                _error.value = "Bluetooth scan failed ($errorCode)"
                stopScan()
            }
        }
    }

    fun startScan() {
        if (_state.value != LinkState.Disconnected) return
        reconnectJob?.cancel()
        reconnectJob = null
        wanted = null
        val scanner = adapter?.bluetoothLeScanner ?: run {
            _error.value = "Bluetooth is off"
            return
        }
        stopScan()
        _error.value = null
        devices.value = emptyList()
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Proto.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val callback = newScanCallback()
        scanCallback = callback
        scanning.value = true
        scanEndsAt.value = SystemClock.elapsedRealtime() + SCAN_DURATION
        try {
            scanner.startScan(filters, settings, callback)
        } catch (e: Exception) {
            _error.value = e.message ?: "Bluetooth scan failed"
            stopScan()
            return
        }
        scanJob = scope.launch {
            delay(SCAN_DURATION)
            stopScan()
            if (devices.value.isEmpty()) _error.value = "No KB Bridge found. Check that the ESP is on and available."
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        val previous = scanCallback
        scanCallback = null
        if (previous != null) runCatching { adapter?.bluetoothLeScanner?.stopScan(previous) }
        scanEndsAt.value = 0
        scanning.value = false
    }

    fun isBonded(address: String) = runCatching {
        adapter?.getRemoteDevice(address)?.bondState == BluetoothDevice.BOND_BONDED
    }.getOrDefault(false)

    fun setAutoReconnect(enabled: Boolean) {
        autoReconnect = enabled
        if (!enabled) {
            val waiting = reconnectJob?.isActive == true && connectJob?.isActive != true
            reconnectJob?.cancel()
            reconnectJob = null
            if (waiting) {
                linkStep.value = ""
                _state.value = LinkState.Disconnected
            }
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
        val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
        if (device == null || !runCatching { bluetoothOn }.getOrDefault(false)) {
            _state.value = LinkState.Disconnected
            _error.value = "Bluetooth is off or the saved device is unavailable"
            return
        }
        _state.value = LinkState.Connecting
        _error.value = null
        linkStep.value = "Opening the Bluetooth link…"
        connectJob = scope.launch {
            try {
                doConnect(device)
                _error.value = null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException && e !is TimeoutCancellationException) throw e
                Log.w(TAG, "connect failed", e)
                val wasPairing = _state.value == LinkState.Pairing
                _error.value = e.message ?: e.toString()
                teardown()
                // a failed or cancelled pairing must not pop the passkey dialog again and again
                if (wasPairing) wanted = null else scheduleReconnect()
            }
        }
    }

    /** Retry a saved link with backoff, while leaving a manual connection available afterwards. */
    private fun scheduleReconnect() {
        if (!autoReconnect) return
        val address = wanted ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var wait = 1_000L
            repeat(3) { attempt ->
                if (!autoReconnect || wanted != address || _state.value == LinkState.Connected) return@launch
                _state.value = LinkState.Connecting
                linkStep.value = "Automatic reconnect (${attempt + 1}/3)…"
                _error.value = null
                delay(wait)
                if (!autoReconnect || wanted != address) return@launch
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
        linkStep.value = "Discovering the KB Bridge service…"

        // Bigger packets: up to 122 keys per write instead of 9
        try {
            op(Operation.Mtu, 3_000) { g.requestMtu(247) }
        } catch (_: IOException) {
            // Some devices do not support negotiating a larger MTU.
        } catch (_: TimeoutCancellationException) {
            // Late MTU callbacks cannot complete service discovery.
        }

        if (op(Operation.Services, 10_000) { g.discoverServices() } != BluetoothGatt.GATT_SUCCESS)
            throw IOException("Service discovery failed")
        val svc = g.getService(Proto.SERVICE) ?: throw IOException("Not a KB Bridge device")
        rx = svc.getCharacteristic(Proto.RX) ?: throw IOException("RX characteristic missing")
        val tx = svc.getCharacteristic(Proto.TX) ?: throw IOException("TX characteristic missing")

        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            _state.value = LinkState.Pairing
            linkStep.value = "Enter the ESP passkey in Android’s pairing prompt."
            bond(device)
            _state.value = LinkState.Connecting
        }

        linkStep.value = "Checking the authenticated link…"
        if (!g.setCharacteristicNotification(tx, true)) throw IOException("Could not start status notifications")
        val cccd = tx.getDescriptor(Proto.CCCD) ?: throw IOException("Notify descriptor missing")
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val st = op(Operation.Descriptor, 5_000) {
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

        send(Proto.ping())
        try {
            withTimeout(4_000) { status.first { it?.encrypted == true } }
        } catch (_: TimeoutCancellationException) {
            throw IOException("The ESP did not confirm an encrypted link. Check its pairing.")
        }
        if (gatt !== g) throw IOException("Disconnected")
        connectedName.value = device.name ?: "KB-Bridge"
        connectedAddress.value = device.address
        linkStep.value = ""
        _state.value = LinkState.Connected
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
        connectionId++
        connectJob?.cancel()
        connectJob = null
        val oldGatt = gatt
        gatt = null
        oldGatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        rx = null
        mtu = 23
        pending?.second?.complete(-1)
        pending = null
        _status.value = null
        connectedName.value = null
        connectedAddress.value = null
        linkStep.value = ""
        _state.value = LinkState.Disconnected
    }

    // ---------------- sending ----------------
    override suspend fun send(frame: ByteArray) {
        val g = gatt ?: throw IOException("Not connected")
        val c = rx ?: throw IOException("Not connected")
        require(frame.size <= maxFrame) { "Frame too big: ${frame.size} > $maxFrame" }
        val st = try {
            op(Operation.Write, 5_000) {
                if (gatt !== g) throw IOException("Connection changed")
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
        } catch (e: TimeoutCancellationException) {
            if (gatt === g) lostConnection()
            throw IOException("Bluetooth write timed out", e)
        }
        if (st != BluetoothGatt.GATT_SUCCESS) throw IOException("Write failed (GATT $st)")
    }

    /** Runs one GATT operation and waits for its callback status. */
    private suspend fun op(operation: Operation, timeoutMs: Long, start: () -> Boolean): Int = opMutex.withLock {
        val d = CompletableDeferred<Int>()
        pending = operation to d
        try {
            if (!start()) throw IOException("Bluetooth busy or disconnected")
            // A started write must finish before STOP can send ABORT on the same GATT.
            if (operation == Operation.Write) withContext(NonCancellable) {
                withTimeout(timeoutMs) { d.await() }
            } else withTimeout(timeoutMs) { d.await() }
        } finally {
            if (pending?.second === d) pending = null
        }
    }

    private fun lostConnection() {
        _error.value = "Bluetooth connection lost."
        teardown()
        scheduleReconnect()
    }

    private fun complete(g: BluetoothGatt, operation: Operation, status: Int) {
        if (gatt === g && pending?.first == operation) pending?.second?.complete(status)
    }

    // ---------------- GATT callbacks ----------------
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            scope.launch {
                if (gatt !== g) return@launch
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connected.complete(true)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connected.complete(false)
                    if (_state.value == LinkState.Connected) lostConnection()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            scope.launch {
                if (gatt === g && status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                complete(g, Operation.Mtu, status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            scope.launch { complete(g, Operation.Services, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            scope.launch { complete(g, Operation.Descriptor, status) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (c.uuid == Proto.RX) scope.launch { complete(g, Operation.Write, status) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray,
        ) {
            if (c.uuid == Proto.TX) {
                val parsed = DeviceStatus.parse(value) ?: return
                scope.launch {
                    if (gatt === g) _status.value = parsed.copy(notificationId = ++notificationId)
                }
            }
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            onCharacteristicChanged(g, c, v)
        }
    }

    companion object {
        private const val TAG = "KbBle"
        const val SCAN_DURATION = 12_000L
    }
}
