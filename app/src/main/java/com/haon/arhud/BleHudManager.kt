package com.haon.arhud

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Singleton BLE link to the HAON-AR-v2.1 glasses (ESP32-C3 SuperMini).
 *  - scans for SERVICE_UUID / name "HAON-AR-v2.1"
 *  - auto-connect, auto-reconnect, MTU 247 request
 *  - subscribes to TX_CHAR_UUID notifications ("FIND" -> phone rings)
 *  - sends text packets (<=120 B) and 128x64 frame chunks through one write queue
 */
class BleHudManager private constructor(private val appContext: Context) {

    enum class State { DISCONNECTED, SCANNING, CONNECTING, CONNECTED }

    interface Listener {
        fun onHudState(state: State, message: String?)
        fun onHudPacket(text: String)
        /** Glasses sent "FIND" (GPIO 3 long press). */
        fun onFindPhone() {}
    }

    private class Outgoing(val bytes: ByteArray, val label: String?, val report: Boolean)

    companion object {
        private const val TAG = "BleHudManager"

        private val SERVICE_UUID: UUID = UUID.fromString(HudProtocol.SERVICE_UUID_STR)
        private val RX_CHAR_UUID: UUID = UUID.fromString(HudProtocol.RX_CHAR_UUID_STR)
        private val TX_CHAR_UUID: UUID = UUID.fromString(HudProtocol.TX_CHAR_UUID_STR)
        private val CCCD_UUID: UUID = UUID.fromString(HudProtocol.CCCD_UUID_STR)

        private const val SCAN_WINDOW_MS = 12_000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val MTU_TIMEOUT_MS = 1_800L
        private const val DESCRIPTOR_TIMEOUT_MS = 2_000L
        private const val RECONNECT_DELAY_MS = 1_500L
        private const val RETRY_SCAN_DELAY_MS = 2_000L
        private const val RETRY_DRAIN_DELAY_MS = 150L
        private const val TARGET_MTU = 247
        private const val MAX_QUEUE = 220

        @Volatile
        private var INSTANCE: BleHudManager? = null

        fun get(context: Context): BleHudManager {
            val existing = INSTANCE
            if (existing != null) return existing
            synchronized(this) {
                val again = INSTANCE
                if (again != null) return again
                val created = BleHudManager(context.applicationContext)
                INSTANCE = created
                return created
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val queue = ArrayDeque<Outgoing>()

    private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter

    private var activeGatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var wantConnected = false
    private var mtu = 23
    private var notifyStarted = false
    private var writing = false
    private var currentItem: Outgoing? = null
    private var drainRetries = 0
    private var deviceLabel: String? = null

    var state: State = State.DISCONNECTED
        private set

    val isConnected: Boolean get() = state == State.CONNECTED

    fun label(): String? = deviceLabel

    // ------------------------------------------------------------------ listeners

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    private fun setState(s: State, message: String?) {
        state = s
        for (l in listeners) {
            try {
                l.onHudState(s, message)
            } catch (t: Throwable) {
                Log.w(TAG, "listener error", t)
            }
        }
    }

    private fun notifyPacket(text: String) {
        for (l in listeners) {
            try {
                l.onHudPacket(text)
            } catch (t: Throwable) {
                Log.w(TAG, "listener error", t)
            }
        }
    }

    private fun notifyFind() {
        for (l in listeners) {
            try {
                l.onFindPhone()
            } catch (t: Throwable) {
                Log.w(TAG, "listener error", t)
            }
        }
    }

    // ------------------------------------------------------------------ permissions

    private fun granted(perm: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) granted(Manifest.permission.BLUETOOTH_SCAN)
        else granted(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) granted(Manifest.permission.BLUETOOTH_CONNECT)
        else granted(Manifest.permission.BLUETOOTH)

    // ------------------------------------------------------------------ connect / disconnect

    fun connect() {
        handler.post { doConnect() }
    }

    @SuppressLint("MissingPermission")
    private fun doConnect() {
        wantConnected = true
        val a = adapter
        if (a == null) {
            wantConnected = false
            cleanupGatt()
            setState(State.DISCONNECTED, "이 기기에는 블루투스가 없어요")
            return
        }
        if (!hasScanPermission() || !hasConnectPermission()) {
            wantConnected = false
            setState(State.DISCONNECTED, "블루투스 권한을 먼저 허용해 주세요")
            return
        }
        if (!a.isEnabled) {
            wantConnected = false
            setState(State.DISCONNECTED, "블루투스를 켜 주세요")
            return
        }
        if (state == State.CONNECTED || state == State.CONNECTING || scanning) return
        startScan()
    }

    fun disconnect() {
        handler.post {
            wantConnected = false
            handler.removeCallbacks(scanTimeoutRunnable)
            handler.removeCallbacks(connectTimeoutRunnable)
            handler.removeCallbacks(mtuTimeoutRunnable)
            handler.removeCallbacks(descriptorTimeoutRunnable)
            handler.removeCallbacks(reconnectRunnable)
            handler.removeCallbacks(retryDrainRunnable)
            stopScan()
            cleanupGatt()
            queue.clear()
            writing = false
            currentItem = null
            drainRetries = 0
            mtu = 23
            setState(State.DISCONNECTED, null)
        }
    }

    // ------------------------------------------------------------------ scanning

    @SuppressLint("MissingPermission")
    private fun startScan() {
        val a = adapter
        if (a == null || !a.isEnabled) return
        val s: BluetoothLeScanner? = try {
            a.bluetoothLeScanner
        } catch (e: SecurityException) {
            null
        }
        if (s == null) {
            setState(State.DISCONNECTED, "BLE 스캐너를 열 수 없어요")
            return
        }
        if (scanning) return
        scanner = s
        scanning = true
        setState(State.SCANNING, null)
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            s.startScan(emptyList(), settings, scanCallback)
        } catch (e: SecurityException) {
            scanning = false
            scanner = null
            setState(State.DISCONNECTED, "블루투스 스캔 권한이 없어요")
            return
        } catch (e: Exception) {
            scanning = false
            scanner = null
            setState(State.DISCONNECTED, "스캔 시작 실패: ${e.message ?: "unknown"}")
            return
        }
        handler.removeCallbacks(scanTimeoutRunnable)
        handler.postDelayed(scanTimeoutRunnable, SCAN_WINDOW_MS)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        handler.removeCallbacks(scanTimeoutRunnable)
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.w(TAG, "stopScan failed", e)
        }
        scanner = null
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val r = result ?: return
            handler.post { handleScanResult(r) }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                scanner = null
                handler.removeCallbacks(scanTimeoutRunnable)
                setState(State.DISCONNECTED, "BLE 스캔 실패 (code $errorCode)")
                if (wantConnected) handler.postDelayed(reconnectRunnable, RETRY_SCAN_DELAY_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        if (!scanning) return
        val rec = result.scanRecord
        val svcMatch = rec?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
        val recName: String? = rec?.deviceName
        val devName: String? = recName ?: try {
            result.device.name
        } catch (e: SecurityException) {
            null
        }
        val nameMatch = devName != null && (
            devName.equals(HudProtocol.DEVICE_NAME, ignoreCase = true) ||
                devName.startsWith(HudProtocol.DEVICE_NAME_PREFIX, ignoreCase = true)
            )
        if (!svcMatch && !nameMatch) return
        stopScan()
        deviceLabel = devName ?: HudProtocol.DEVICE_NAME
        connectToDevice(result.device)
    }

    // ------------------------------------------------------------------ GATT

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        cleanupGatt()
        setState(State.CONNECTING, deviceLabel)
        val g: BluetoothGatt? = try {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            setState(State.DISCONNECTED, "블루투스 연결 권한이 없어요")
            return
        } catch (e: Exception) {
            setState(State.DISCONNECTED, "연결 실패: ${e.message ?: "unknown"}")
            return
        }
        if (g == null) {
            setState(State.DISCONNECTED, "GATT 연결을 만들 수 없어요")
            return
        }
        activeGatt = g
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post { handleConnectionStateChange(g, status, newState) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { handleServicesDiscovered(g, status) }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            handler.post {
                if (g !== activeGatt) return@post
                handler.removeCallbacks(mtuTimeoutRunnable)
                mtu = if (status == BluetoothGatt.GATT_SUCCESS && newMtu >= 23) newMtu else 23
                enableTxNotify()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g !== activeGatt) return@post
                handler.removeCallbacks(descriptorTimeoutRunnable)
                markConnected()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post { handleWriteDone(status) }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value: ByteArray? = characteristic.value
            handler.post { handleTxValue(value) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post { handleTxValue(value) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        if (g !== activeGatt) {
            try {
                g.close()
            } catch (e: Exception) {
                Log.w(TAG, "close stale gatt", e)
            }
            return
        }
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            // gatt is up: give discovery + MTU + CCCD write a fresh 8 s budget
            handler.removeCallbacks(connectTimeoutRunnable)
            handler.postDelayed(connectTimeoutRunnable, 8_000L)
            val ok = try {
                g.discoverServices()
            } catch (e: SecurityException) {
                false
            }
            if (!ok) failConnection("서비스 탐색을 시작할 수 없어요")
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
            val wasConnected = state == State.CONNECTED
            handler.removeCallbacks(connectTimeoutRunnable)
            handler.removeCallbacks(mtuTimeoutRunnable)
            handler.removeCallbacks(descriptorTimeoutRunnable)
            handler.removeCallbacks(retryDrainRunnable)
            cleanupGatt()
            writing = false
            currentItem = null
            drainRetries = 0
            queue.clear()
            mtu = 23
            setState(
                State.DISCONNECTED,
                if (wasConnected) "연결이 끊어졌어요 · 다시 찾는 중…" else "연결하지 못했어요 · 다시 찾는 중…"
            )
            if (wantConnected) handler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleServicesDiscovered(g: BluetoothGatt, status: Int) {
        if (g !== activeGatt) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failConnection("서비스 탐색 실패 ($status)")
            return
        }
        val service = g.getService(SERVICE_UUID)
        val ch = service?.getCharacteristic(RX_CHAR_UUID)
        if (ch == null) {
            failConnection("HUD 수신 채널을 찾을 수 없어요")
            return
        }
        rxChar = ch
        txChar = service.getCharacteristic(TX_CHAR_UUID)
        val requested = try {
            g.requestMtu(TARGET_MTU)
        } catch (e: SecurityException) {
            false
        }
        if (!requested) {
            mtu = 23
            enableTxNotify()
        } else {
            handler.removeCallbacks(mtuTimeoutRunnable)
            handler.postDelayed(mtuTimeoutRunnable, MTU_TIMEOUT_MS)
        }
    }

    /** Subscribe to TX_CHAR_UUID (CCCD 0x2902) so the glasses can send "FIND". */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun enableTxNotify() {
        if (notifyStarted) return
        notifyStarted = true
        val g = activeGatt
        val t = txChar
        if (g == null || t == null) {
            markConnected()
            return
        }
        val descriptor = t.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            markConnected()
            return
        }
        val localOk = try {
            g.setCharacteristicNotification(t, true)
        } catch (e: Exception) {
            false
        }
        if (!localOk) {
            markConnected()
            return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val started = try {
            g.writeDescriptor(descriptor)
        } catch (e: Exception) {
            false
        }
        if (!started) {
            markConnected()
            return
        }
        handler.removeCallbacks(descriptorTimeoutRunnable)
        handler.postDelayed(descriptorTimeoutRunnable, DESCRIPTOR_TIMEOUT_MS)
    }

    private fun markConnected() {
        handler.removeCallbacks(mtuTimeoutRunnable)
        handler.removeCallbacks(descriptorTimeoutRunnable)
        handler.removeCallbacks(connectTimeoutRunnable)
        if (state == State.CONNECTED) return
        setState(State.CONNECTED, deviceLabel)
        drainQueue()
    }

    private fun failConnection(message: String) {
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.removeCallbacks(mtuTimeoutRunnable)
        handler.removeCallbacks(descriptorTimeoutRunnable)
        cleanupGatt()
        writing = false
        currentItem = null
        drainRetries = 0
        queue.clear()
        mtu = 23
        setState(State.DISCONNECTED, message)
        if (wantConnected) handler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
    }

    @SuppressLint("MissingPermission")
    private fun cleanupGatt() {
        val g = activeGatt
        activeGatt = null
        rxChar = null
        txChar = null
        notifyStarted = false
        if (g != null) {
            try {
                g.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "gatt.disconnect", e)
            }
            try {
                g.close()
            } catch (e: Exception) {
                Log.w(TAG, "gatt.close", e)
            }
        }
    }

    // ------------------------------------------------------------------ TX notify ("FIND")

    private fun handleTxValue(value: ByteArray?) {
        if (value == null || value.isEmpty()) return
        val text = String(value, Charsets.UTF_8).trim()
        if (text.equals("FIND", ignoreCase = true)) {
            notifyFind()
        }
    }

    // ------------------------------------------------------------------ writing

    /** Send a plain-text protocol packet (<=120 bytes). Returns false when not connected. */
    fun send(packet: String): Boolean {
        if (state != State.CONNECTED) return false
        val safe = HudProtocol.fit(packet)
        queue.addLast(Outgoing(safe.toByteArray(Charsets.UTF_8), safe, true))
        trimQueue()
        drainQueue()
        return true
    }

    /**
     * Stream a 1024-byte SSD1306 frame (Korean OK!) as chunk packets + flush.
     * Returns false when not connected or the frame has the wrong size.
     */
    fun sendFrame(frame: ByteArray): Boolean {
        if (frame.size != HudProtocol.FRAME_BYTES) return false
        if (state != State.CONNECTED) return false
        val packets = HudProtocol.buildFramePackets(frame, mtu)
        for (i in packets.indices) {
            val isFlush = i == packets.size - 1
            val p = packets[i]
            queue.addLast(Outgoing(p, if (isFlush) "FRAME 128x64 (1024 B)" else null, isFlush))
        }
        trimQueue()
        drainQueue()
        return true
    }

    private fun trimQueue() {
        while (queue.size > MAX_QUEUE) queue.pollFirst()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun drainQueue() {
        if (writing) return
        if (state != State.CONNECTED) return
        val g = activeGatt ?: return
        val ch = rxChar ?: return
        val item = queue.pollFirst() ?: return
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        ch.value = item.bytes
        val ok = try {
            g.writeCharacteristic(ch)
        } catch (e: Exception) {
            false
        }
        if (ok) {
            writing = true
            currentItem = item
            drainRetries = 0
        } else {
            queue.addFirst(item)
            drainRetries++
            if (drainRetries > 6) {
                queue.pollFirst()
                drainRetries = 0
            }
            handler.postDelayed(retryDrainRunnable, RETRY_DRAIN_DELAY_MS)
        }
    }

    private fun handleWriteDone(status: Int) {
        val done = currentItem
        currentItem = null
        writing = false
        if (done != null && done.report && status == BluetoothGatt.GATT_SUCCESS) {
            val label = done.label
            if (label != null) notifyPacket(label)
        }
        drainQueue()
    }

    // ------------------------------------------------------------------ timed runnables

    private val scanTimeoutRunnable = Runnable {
        if (!scanning) return@Runnable
        stopScan()
        if (wantConnected) {
            setState(State.SCANNING, "HUD를 못 찾았어요 · 다시 찾는 중…")
            handler.postDelayed(reconnectRunnable, RETRY_SCAN_DELAY_MS)
        }
    }

    private val reconnectRunnable = Runnable {
        if (!wantConnected) return@Runnable
        if (state == State.CONNECTED || state == State.CONNECTING) return@Runnable
        if (scanning) return@Runnable
        val a = adapter
        if (a == null || !a.isEnabled) return@Runnable
        if (!hasScanPermission() || !hasConnectPermission()) return@Runnable
        startScan()
    }

    private val connectTimeoutRunnable = Runnable {
        if (state == State.CONNECTING) {
            failConnection("연결 시간이 초과됐어요 · 다시 찾는 중…")
        }
    }

    private val mtuTimeoutRunnable = Runnable {
        if (activeGatt != null && state == State.CONNECTING) {
            mtu = 23
            enableTxNotify()
        }
    }

    private val descriptorTimeoutRunnable = Runnable {
        if (state == State.CONNECTING) markConnected()
    }

    private val retryDrainRunnable = Runnable { drainQueue() }
}
