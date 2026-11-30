package com.urbanica.sunhome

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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

data class BleDeviceItem(
    val address: String,
    val name: String,
    val rssi: Int,
)

data class BleLampState(
    val power: Boolean,
    val mode: Int,
    val r: Int,
    val g: Int,
    val b: Int,
    val w: Int,
)

class BleLampManager(
    private val context: Context,
    private val onConnectionChanged: (connected: Boolean, connecting: Boolean, msg: String) -> Unit,
    private val onStateReceived: (BleLampState) -> Unit,
    private val onScanFinished: (List<BleDeviceItem>) -> Unit,
) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000ffd5-0000-1000-8000-00805f9b34fb")
        val WRITE_CHAR_UUID: UUID = UUID.fromString("0000ffd9-0000-1000-8000-00805f9b34fb")
        val NOTIFY_CHAR_UUID: UUID = UUID.fromString("0000ffd4-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val STREAM_INTERVAL_MS = 35L
    }

    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bleExecutor = Executors.newSingleThreadScheduledExecutor()

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private val foundMap = linkedMapOf<String, BleDeviceItem>()

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    private var stopping = false

    // Smooth transition state (synchronized on streamLock)
    private val streamLock = Any()
    private var smoothnessPct = 35
    private var curBack: DoubleArray? = null
    private var targetBack: DoubleArray? = null
    private var backDirty = false
    private var curFront: DoubleArray? = null
    private var targetFront: DoubleArray? = null
    private var frontDirty = false
    private var pendingEffect: ByteArray? = null

    init {
        bleExecutor.scheduleAtFixedRate(
            { runStreamTick() },
            STREAM_INTERVAL_MS,
            STREAM_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    fun hasScanPermission(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasConnectPermission(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    fun isBluetoothReady(): Boolean = adapter?.isEnabled == true

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val addr = dev.address ?: return
            val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                ?: (if (hasConnectPermission()) dev.name else null)?.takeIf { it.isNotBlank() }
                ?: "Без имени"
            synchronized(foundMap) {
                foundMap[addr] = BleDeviceItem(addr, name, result.rssi)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun scanDevices(timeoutMs: Long = 4000L) {
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            onScanFinished(emptyList())
            return
        }
        if (!hasScanPermission()) {
            onScanFinished(emptyList())
            return
        }
        val scanner = bt.bluetoothLeScanner
        if (scanner == null) {
            onScanFinished(emptyList())
            return
        }
        synchronized(foundMap) { foundMap.clear() }
        if (scanning) {
            try {
                scanner.stopScan(scanCallback)
            } catch (_: Exception) {
            }
        }
        scanning = true
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, scanCallback)
            mainHandler.postDelayed({
                if (!scanning) return@postDelayed
                scanning = false
                try {
                    scanner.stopScan(scanCallback)
                } catch (_: Exception) {
                }
                val list = synchronized(foundMap) {
                    foundMap.values.sortedByDescending { it.rssi }
                }
                onScanFinished(list)
            }, timeoutMs)
        } catch (_: SecurityException) {
            scanning = false
            onScanFinished(emptyList())
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        if (address.isBlank()) return
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            onConnectionChanged(false, false, "Включите Bluetooth")
            return
        }
        if (!hasConnectPermission()) {
            onConnectionChanged(false, false, "Нет разрешения Bluetooth")
            return
        }
        disconnect(silent = true)
        onConnectionChanged(false, true, "BLE: подключение к $address...")
        try {
            val device = bt.getRemoteDevice(address.uppercase())
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            onConnectionChanged(false, false, "BLE ошибка: ${e.message ?: "не удалось подключиться"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect(silent: Boolean = false) {
        val old = gatt
        gatt = null
        writeChar = null
        isConnected = false
        if (old != null) {
            try {
                if (hasConnectPermission()) {
                    old.disconnect()
                    old.close()
                }
            } catch (_: Exception) {
            }
        }
        if (!silent) {
            onConnectionChanged(false, false, "Отключено (BLE)")
        }
    }

    fun shutdown() {
        stopping = true
        disconnect(silent = true)
        bleExecutor.shutdownNow()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!hasConnectPermission()) {
                    disconnect(silent = true)
                    onConnectionChanged(false, false, "Нет разрешения Bluetooth")
                    return
                }
                g.discoverServices()
            } else {
                val wasConnected = isConnected
                isConnected = false
                writeChar = null
                try {
                    if (hasConnectPermission()) g.close()
                } catch (_: Exception) {
                }
                if (gatt === g) gatt = null
                val msg = if (wasConnected) {
                    "BLE: соединение потеряно"
                } else {
                    "Лампа занята (ПК?) или вне зоны ($status)"
                }
                onConnectionChanged(false, false, msg)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnect(silent = true)
                onConnectionChanged(false, false, "BLE сервисы недоступны ($status)")
                return
            }
            val service = g.getService(SERVICE_UUID)
            val wChar = service?.getCharacteristic(WRITE_CHAR_UUID)
                ?: g.services.firstNotNullOfOrNull { it.getCharacteristic(WRITE_CHAR_UUID) }
            val nChar = service?.getCharacteristic(NOTIFY_CHAR_UUID)
                ?: g.services.firstNotNullOfOrNull { it.getCharacteristic(NOTIFY_CHAR_UUID) }

            if (wChar == null) {
                disconnect(silent = true)
                onConnectionChanged(false, false, "Не найдена характеристика FFD9")
                return
            }
            writeChar = wChar
            isConnected = true

            if (nChar != null && hasConnectPermission()) {
                try {
                    g.setCharacteristicNotification(nChar, true)
                    val cccd = nChar.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(cccd)
                        }
                    }
                } catch (_: Exception) {
                }
            }

            onConnectionChanged(true, false, "Подключено (BLE)")
            bleExecutor.schedule({ requestStatus() }, 180, TimeUnit.MILLISECONDS)
        }

        @Deprecated("Used on API < 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            parseNotify(data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            parseNotify(value)
        }
    }

    private fun parseNotify(data: ByteArray) {
        if (data.size != 12) return
        val b0 = data[0].toInt() and 0xFF
        val b11 = data[11].toInt() and 0xFF
        if (b0 != 0x66 || b11 != 0x99) return
        val state = BleLampState(
            power = (data[2].toInt() and 0xFF) == 0x23,
            mode = data[4].toInt() and 0xFF,
            r = data[6].toInt() and 0xFF,
            g = data[7].toInt() and 0xFF,
            b = data[8].toInt() and 0xFF,
            w = data[9].toInt() and 0xFF,
        )
        if (state.r != 0 || state.g != 0 || state.b != 0) {
            synchronized(streamLock) {
                if (curBack == null) {
                    curBack = doubleArrayOf(state.r.toDouble(), state.g.toDouble(), state.b.toDouble(), 100.0)
                }
            }
        }
        onStateReceived(state)
    }

    @SuppressLint("MissingPermission")
    private fun writeRaw(payload: ByteArray) {
        val g = gatt ?: return
        val ch = writeChar ?: return
        if (!isConnected || !hasConnectPermission()) return
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                ch.value = payload
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        } catch (_: Exception) {
        }
    }

    private fun sendCommand(payload: ByteArray) {
        bleExecutor.execute { writeRaw(payload) }
    }

    private fun stepChannels(cur: DoubleArray, target: DoubleArray, alpha: Double): Boolean {
        var done = true
        for (i in cur.indices) {
            val diff = target[i] - cur[i]
            if (abs(diff) <= 1.0 || alpha >= 0.999) {
                cur[i] = target[i]
            } else {
                var step = diff * alpha
                if (abs(step) < 0.6) {
                    step = 0.6 * sign(diff)
                }
                if (abs(step) >= abs(diff)) {
                    cur[i] = target[i]
                } else {
                    cur[i] += step
                    done = false
                }
            }
        }
        return done
    }

    private fun runStreamTick() {
        if (stopping || !isConnected) return
        val packets = ArrayList<ByteArray>(2)
        val dt = STREAM_INTERVAL_MS / 1000.0

        synchronized(streamLock) {
            val s = smoothnessPct
            val alpha = if (s <= 0) 1.0 else {
                1.0 - exp(-dt / max(0.025, 1.25 * (s / 100.0).pow(1.55)))
            }

            pendingEffect?.let {
                packets.add(it)
                pendingEffect = null
            }

            val tb = targetBack
            if (backDirty && tb != null) {
                if (curBack == null || s <= 0) {
                    curBack = tb.copyOf()
                    backDirty = false
                } else if (stepChannels(curBack!!, tb, alpha)) {
                    backDirty = false
                }
                val cb = curBack!!
                packets.add(
                    byteArrayOf(
                        0x56,
                        cb[0].roundToInt().coerceIn(0, 255).toByte(),
                        cb[1].roundToInt().coerceIn(0, 255).toByte(),
                        cb[2].roundToInt().coerceIn(0, 255).toByte(),
                        0xF0.toByte(), 0x00, 0x00,
                        cb[3].roundToInt().coerceIn(3, 100).toByte(),
                        0x00, 0xAA.toByte(),
                    )
                )
            }

            val tf = targetFront
            if (frontDirty && tf != null) {
                if (curFront == null || s <= 0) {
                    curFront = tf.copyOf()
                    frontDirty = false
                } else if (stepChannels(curFront!!, tf, alpha)) {
                    frontDirty = false
                }
                val cf = curFront!!
                packets.add(
                    byteArrayOf(
                        0x56, 0x00, 0x00, 0x00, 0x0F,
                        cf[0].roundToInt().coerceIn(0, 255).toByte(),
                        cf[1].roundToInt().coerceIn(0, 255).toByte(),
                        cf[2].roundToInt().coerceIn(3, 100).toByte(),
                        0x00, 0xAA.toByte(),
                    )
                )
            }
        }

        for (pkt in packets) {
            writeRaw(pkt)
        }
    }

    // --- Public lamp commands ---

    fun setSmoothness(pct: Int) {
        synchronized(streamLock) {
            smoothnessPct = pct.coerceIn(0, 100)
        }
    }

    fun setPower(on: Boolean) {
        sendCommand(byteArrayOf(0xCC.toByte(), if (on) 0x23 else 0x24, 0x33))
    }

    fun setBackPower(on: Boolean) {
        sendCommand(byteArrayOf(0xC1.toByte(), if (on) 0x23 else 0x24, 0x1C))
    }

    fun setFrontPower(on: Boolean) {
        sendCommand(byteArrayOf(0xC2.toByte(), if (on) 0x23 else 0x24, 0x2C))
    }

    fun setColor(r: Int, g: Int, b: Int, brightnessPct: Int) {
        val br = brightnessPct.coerceIn(3, 100)
        synchronized(streamLock) {
            pendingEffect = null
            targetBack = doubleArrayOf(
                r.coerceIn(0, 255).toDouble(),
                g.coerceIn(0, 255).toDouble(),
                b.coerceIn(0, 255).toDouble(),
                br.toDouble(),
            )
            backDirty = true
        }
    }

    fun setFrontWhite(ww: Int, cw: Int, brightnessPct: Int) {
        val br = brightnessPct.coerceIn(3, 100)
        synchronized(streamLock) {
            targetFront = doubleArrayOf(
                ww.coerceIn(0, 255).toDouble(),
                cw.coerceIn(0, 255).toDouble(),
                br.toDouble(),
            )
            frontDirty = true
        }
    }

    fun setEffect(effectId: Int, speedPct: Int, brightnessPct: Int) {
        val sp = speedPct.coerceIn(0, 100)
        val speedByte = (50 + (sp * 2.05)).roundToInt().coerceIn(50, 255)
        val brByte = (brightnessPct.coerceIn(1, 100) * 2.55).roundToInt().coerceIn(8, 255)
        val pkt = byteArrayOf(
            0x8E.toByte(),
            (effectId and 0xFF).toByte(),
            0x00,
            speedByte.toByte(),
            brByte.toByte(),
            0x00,
            0xE8.toByte(),
        )
        synchronized(streamLock) {
            backDirty = false
            pendingEffect = pkt
        }
    }

    fun requestStatus() {
        sendCommand(byteArrayOf(0xEF.toByte(), 0x01, 0x77))
    }
}
