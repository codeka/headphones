package com.headphones.boseswitcher

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

data class BmapFrame(
    val fBlock: Int,
    val fId: Int,
    val operator: Int,
    val payload: ByteArray
) {
    fun toBytes(): ByteArray {
        val out = ByteArray(4 + payload.size)
        out[0] = fBlock.toByte()
        out[1] = fId.toByte()
        out[2] = operator.toByte()
        out[3] = payload.size.toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    fun toHex(): String = toBytes().joinToString(" ") { "%02X".format(it) }
}

data class PairedHost(
    val macBytes: ByteArray,
    val macAddress: String,
    val name: String,
    val statusByte: Int,
    val isConnected: Boolean,
    val isLocalHost: Boolean,
    val rawHex: String
)

class BmapClient(
    private val context: Context,
    private val onLog: (String) -> Unit
) {
    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        val BOSE_FEBE_SERVICE: UUID = UUID.fromString("0000febe-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val OP_SET = 0x00
        const val OP_GET = 0x01
        const val OP_SETGET = 0x02
        const val OP_STATUS = 0x03
        const val OP_ERROR = 0x04
        const val OP_START = 0x05
        const val OP_RESULT = 0x06
        const val OP_PROCESSING = 0x07

        const val FB_PRODUCT_INFO = 0x00
        const val FB_DEVICE_MGMT = 0x04

        const val FN_BMAP_VERSION = 0x01
        const val FN_CONNECT = 0x01
        const val FN_DISCONNECT = 0x02
        const val FN_LIST_DEVICES = 0x04
        const val FN_DEVICE_INFO = 0x05
    }

    private var lastDevice: BluetoothDevice? = null

    // RFCOMM state
    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var readerJob: Job? = null
    private var scope: CoroutineScope? = null

    // BLE GATT state
    private var gatt: BluetoothGatt? = null
    private var gattWriteChar: BluetoothGattCharacteristic? = null
    private val gattWriteCandidates = mutableListOf<BluetoothGattCharacteristic>()
    private var gattNotifyChars = mutableListOf<BluetoothGattCharacteristic>()
    private var gattConnected = false
    private val bleBuffer = ByteArrayOutputStream()
    private var bleWriteDeferred: CompletableDeferred<Unit>? = null

    private val requestMutex = Mutex()
    private var pendingKey: Pair<Int, Int>? = null
    private var pendingDeferred: CompletableDeferred<BmapFrame>? = null

    val isConnected: Boolean
        get() = (socket?.isConnected == true && readerJob?.isActive == true) ||
            (gatt != null && gattConnected && gattWriteChar != null)

    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice) = withContext(Dispatchers.IO) {
        disconnect()
        lastDevice = device

        // 1. Try BLE GATT first: works even when 2 Classic (BR/EDR) audio slots are full
        try {
            connectBleGatt(device)
            return@withContext
        } catch (e: CancellationException) {
            closeGatt()
            throw e
        } catch (e: Exception) {
            onLog("BLE GATT failed (${e.message}), trying RFCOMM...")
            closeGatt()
        }

        // 2. Fallback to Bluetooth Classic RFCOMM (SPP)
        onLog("Opening RFCOMM ($SPP_UUID) to ${device.address}...")
        val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
        sock.connect()
        socket = sock
        input = sock.inputStream
        output = sock.outputStream

        val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = readerScope
        readerJob = readerScope.launch {
            readLoop(sock.inputStream)
        }
        onLog("RFCOMM connected")
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectBleGatt(device: BluetoothDevice) {
        val ready = CompletableDeferred<Unit>()
        val cccdQueue = ArrayDeque<BluetoothGattCharacteristic>()

        fun enableNextCccd(g: BluetoothGatt) {
            while (cccdQueue.isNotEmpty()) {
                val ch = cccdQueue.removeFirst()
                g.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                    return
                }
            }
            if (!ready.isCompleted) ready.complete(Unit)
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                onLog("BLE GATT state=$newState status=$status")
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    gattConnected = true
                    g.requestMtu(247)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    gattConnected = false
                    if (!ready.isCompleted) {
                        ready.completeExceptionally(IllegalStateException("BLE GATT disconnected (status=$status)"))
                    }
                    pendingDeferred?.completeExceptionally(IllegalStateException("BLE GATT disconnected"))
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                onLog("BLE MTU=$mtu status=$status, discovering services...")
                g.discoverServices()
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                onLog("BLE services discovered (status=$status, count=${g.services.size})")
                val febe = g.getService(BOSE_FEBE_SERVICE)
                if (febe == null) {
                    ready.completeExceptionally(IllegalStateException("Bose FEBE GATT service not found"))
                    return
                }

                gattNotifyChars.clear()
                gattWriteCandidates.clear()

                for (ch in febe.characteristics) {
                    val props = ch.properties
                    val canWrite = (props and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                    val canNotify = (props and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                    val u = ch.uuid.toString().lowercase()
                    if (canNotify && (u.startsWith("c65b8f2f") || u.startsWith("d417c028"))) {
                        gattNotifyChars.add(ch)
                        cccdQueue.addLast(ch)
                    }
                    if (canWrite) {
                        // d417c028 is the BMAP-over-BLE write characteristic
                        if (u.startsWith("d417c028")) {
                            gattWriteCandidates.add(0, ch)
                        } else {
                            gattWriteCandidates.add(ch)
                        }
                    }
                }

                gattWriteChar = gattWriteCandidates.firstOrNull()
                if (gattWriteChar == null) {
                    ready.completeExceptionally(IllegalStateException("No FEBE write characteristic found"))
                    return
                }
                onLog("Found ${gattWriteCandidates.size} FEBE write candidates")
                enableNextCccd(g)
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                onLog("BLE CCCD ${descriptor.characteristic.uuid} status=$status")
                enableNextCccd(g)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                onLog("BLE write cb ${characteristic.uuid} status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    bleWriteDeferred?.complete(Unit)
                } else {
                    bleWriteDeferred?.completeExceptionally(IllegalStateException("BLE write failed status=$status"))
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val v = characteristic.value ?: return
                onLog("BLE RX [${characteristic.uuid}]: ${v.joinToString(" ") { "%02X".format(it) }}")
                if (!characteristic.uuid.toString().lowercase().startsWith("9ec813b4")) {
                    handleBleIncoming(v)
                }
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                onLog("BLE RX [${characteristic.uuid}]: ${value.joinToString(" ") { "%02X".format(it) }}")
                if (!characteristic.uuid.toString().lowercase().startsWith("9ec813b4")) {
                    handleBleIncoming(value)
                }
            }
        }

        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        withTimeout(10000L) { ready.await() }
        onLog("BLE GATT ready")
    }

    private fun handleBleIncoming(rawBytes: ByteArray) {
        if (rawBytes.isEmpty()) return
        // Strip 1-byte BLE segmentation header if present (e.g. 0x00 / 0x01 / 0xC0)
        val bytes = if (rawBytes.size > 4 && rawBytes[0] == 0x00.toByte() && rawBytes[1] != 0x00.toByte()) {
            rawBytes.copyOfRange(1, rawBytes.size)
        } else {
            rawBytes
        }
        synchronized(bleBuffer) {
            bleBuffer.write(bytes)
            val data = bleBuffer.toByteArray()
            var pos = 0
            while (pos + 4 <= data.size) {
                val fBlock = data[pos].toInt() and 0xFF
                val fId = data[pos + 1].toInt() and 0xFF
                val op = data[pos + 2].toInt() and 0xFF
                val len = data[pos + 3].toInt() and 0xFF
                if (pos + 4 + len > data.size) break
                val payload = data.copyOfRange(pos + 4, pos + 4 + len)
                pos += 4 + len

                val frame = BmapFrame(fBlock, fId, op, payload)
                onLog("RX: ${frame.toHex()}")
                val key = fBlock to fId
                if (pendingKey == key && (op == OP_STATUS || op == OP_ERROR || op == OP_RESULT || op == OP_PROCESSING)) {
                    pendingDeferred?.complete(frame)
                }
            }
            bleBuffer.reset()
            if (pos < data.size) {
                bleBuffer.write(data, pos, data.size - pos)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        readerJob?.cancel()
        readerJob = null
        scope?.cancel()
        scope = null
        pendingDeferred?.cancel()
        pendingDeferred = null
        pendingKey = null
        try { input?.close() } catch (_: Exception) {}
        try { output?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        input = null
        output = null
        socket = null

        closeGatt()
        synchronized(bleBuffer) { bleBuffer.reset() }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        gattWriteChar = null
        gattWriteCandidates.clear()
        gattNotifyChars.clear()
        gattConnected = false
    }

    private suspend fun readLoop(stream: InputStream) {
        try {
            while (scope?.isActive == true) {
                val header = readExact(stream, 4)
                val fBlock = header[0].toInt() and 0xFF
                val fId = header[1].toInt() and 0xFF
                val op = header[2].toInt() and 0xFF
                val len = header[3].toInt() and 0xFF
                val payload = if (len > 0) readExact(stream, len) else byteArrayOf()

                val frame = BmapFrame(fBlock, fId, op, payload)
                onLog("RX: ${frame.toHex()}")

                val key = fBlock to fId
                if (pendingKey == key && (op == OP_STATUS || op == OP_ERROR || op == OP_RESULT || op == OP_PROCESSING)) {
                    pendingDeferred?.complete(frame)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EOFException) {
            onLog("RFCOMM stream closed (EOF)")
            pendingDeferred?.completeExceptionally(e)
        } catch (e: Exception) {
            if (scope?.isActive == true) {
                onLog("RFCOMM read error: ${e.message}")
                pendingDeferred?.completeExceptionally(e)
            }
        } finally {
            try { stream.close() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            input = null
            output = null
        }
    }

    private fun readExact(stream: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = stream.read(buf, offset, count - offset)
            if (read < 0) throw EOFException("Stream ended")
            offset += read
        }
        return buf
    }

    @SuppressLint("MissingPermission")
    suspend fun sendCommand(
        fBlock: Int,
        fId: Int,
        operator: Int,
        payload: ByteArray,
        timeoutMs: Long = 3500L
    ): BmapFrame = requestMutex.withLock {
        val frame = BmapFrame(fBlock, fId, operator, payload)
        val deferred = CompletableDeferred<BmapFrame>()
        pendingKey = fBlock to fId
        pendingDeferred = deferred

        try {
            val out = output
            val g = gatt
            val writeChar = gattWriteChar
            if (out != null) {
                withContext(Dispatchers.IO) {
                    onLog("TX: ${frame.toHex()}")
                    out.write(frame.toBytes())
                    out.flush()
                }
            } else if (g != null && writeChar != null && gattConnected) {
                // BLE BMAP uses a 1-byte segmentation header (0x00 for single-chunk packets)
                val bytes = byteArrayOf(0x00) + frame.toBytes()
                onLog("BLE TX [${writeChar.uuid}]: ${bytes.joinToString(" ") { "%02X".format(it) }}")
                val wDef = CompletableDeferred<Unit>()
                bleWriteDeferred = wDef
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(writeChar, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                } else {
                    @Suppress("DEPRECATION")
                    writeChar.value = bytes
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(writeChar)
                }
                withTimeout(2000L) { wDef.await() }
            } else {
                throw IllegalStateException("Not connected")
            }

            val resp = withTimeout(timeoutMs) { deferred.await() }
            if (resp.operator == OP_ERROR) {
                val errCode = resp.payload.firstOrNull()?.toInt()?.and(0xFF) ?: -1
                throw IllegalStateException("BMAP error 0x%02X for %02X.%02X".format(errCode, fBlock, fId))
            }
            resp
        } finally {
            pendingKey = null
            pendingDeferred = null
            bleWriteDeferred = null
        }
    }

    suspend fun listPairedDevices(): List<PairedHost> {
        val listResp = sendCommand(FB_DEVICE_MGMT, FN_LIST_DEVICES, OP_GET, byteArrayOf())
        val p = listResp.payload
        if (p.isEmpty()) return emptyList()

        val startOffset = if (p.size % 6 == 1) 1 else 0
        val macList = mutableListOf<ByteArray>()
        var idx = startOffset
        while (idx + 6 <= p.size) {
            macList.add(p.copyOfRange(idx, idx + 6))
            idx += 6
        }

        val hosts = mutableListOf<PairedHost>()
        for (mac in macList) {
            try {
                hosts.add(getDeviceInfo(mac))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val macStr = formatMac(mac)
                onLog("Failed DeviceInfo for $macStr: ${e.message}")
                hosts.add(
                    PairedHost(
                        macBytes = mac,
                        macAddress = macStr,
                        name = macStr,
                        statusByte = 0,
                        isConnected = false,
                        isLocalHost = false,
                        rawHex = ""
                    )
                )
            }
        }
        return hosts
    }

    private suspend fun getDeviceInfo(mac: ByteArray): PairedHost {
        val resp = sendCommand(FB_DEVICE_MGMT, FN_DEVICE_INFO, OP_GET, mac)
        val p = resp.payload
        val macStr = if (p.size >= 6) formatMac(p.copyOfRange(0, 6)) else formatMac(mac)
        val status = if (p.size > 6) p[6].toInt() and 0xFF else 0

        val local = (status and 0x02) != 0
        val connected = (status and 0x01) != 0 || local

        var nameStart = 7
        while (nameStart < p.size && (p[nameStart].toInt() and 0xFF) < 0x20) {
            nameStart++
        }
        val rawName = if (nameStart < p.size) {
            p.copyOfRange(nameStart, p.size)
                .decodeToString()
                .trimEnd('\u0000')
                .trim()
        } else {
            ""
        }

        return PairedHost(
            macBytes = mac,
            macAddress = macStr,
            name = rawName.ifEmpty { macStr },
            statusByte = status,
            isConnected = connected,
            isLocalHost = local,
            rawHex = p.joinToString(" ") { "%02X".format(it) }
        )
    }

    suspend fun connectHost(mac: ByteArray) {
        val payload = byteArrayOf(0x00) + mac
        sendCommand(FB_DEVICE_MGMT, FN_CONNECT, OP_START, payload, timeoutMs = 8000L)
    }

    suspend fun disconnectHost(mac: ByteArray) {
        try {
            sendCommand(FB_DEVICE_MGMT, FN_DISCONNECT, OP_START, mac, timeoutMs = 1200L)
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            onLog("Disconnect (04.02) sent (no ack expected)")
        }
    }

    private fun formatMac(mac: ByteArray): String =
        mac.joinToString(":") { "%02X".format(it) }
}
