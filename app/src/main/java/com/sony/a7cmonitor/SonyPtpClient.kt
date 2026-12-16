package com.sony.a7cmonitor

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Kotlin USB PTP LiveView Client for Sony Alpha (A7C / A6400 / A7III / ZV-E10 etc.)
 * Connects directly via USB-C OTG in PC Remote mode — no capture card required.
 */
class SonyPtpClient(
    private val usbManager: UsbManager,
    private val logger: (String) -> Unit
) {
    companion object {
        const val SONY_VID = 0x054C

        // PTP Container Types
        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_RESPONSE = 3

        // Standard PTP Operation Codes
        private const val OC_GET_DEVICE_INFO = 0x1001
        private const val OC_OPEN_SESSION = 0x1002
        private const val OC_CLOSE_SESSION = 0x1003
        private const val OC_GET_STORAGE_IDS = 0x1004
        private const val OC_GET_OBJECT_INFO = 0x1008
        private const val OC_GET_OBJECT = 0x1009

        // Sony Vendor-Specific PTP Operation Codes
        private const val OC_SONY_SDIO_CONNECT = 0x9201
        private const val OC_SONY_SDIO_GET_EXT_DEV_INFO = 0x9202
        private const val OC_SONY_GET_ALL_DEV_PROP_DATA = 0x9209

        // Sony Virtual LiveView Object Handle
        private const val LIVEVIEW_HANDLE = 0xFFFFC002.toInt()

        // Common PTP Response Codes
        const val RC_OK = 0x2001
        const val RC_ACCESS_DENIED = 0x200F
        const val RC_DEVICE_BUSY = 0x2019
        const val RC_SESSION_ALREADY_OPEN = 0x201E

        private const val CHUNK_SIZE = 16384
        private const val TIMEOUT_MS = 2500
    }

    data class PtpResult(
        val responseCode: Int,
        val data: ByteArray? = null
    )

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var epInt: UsbEndpoint? = null
    private var txId = 0

    private val running = AtomicBoolean(false)
    private var intDrainThread: Thread? = null

    @Volatile
    var skipObjectInfo: Boolean = false

    fun findSonyPtpDevice(): UsbDevice? {
        val devices = usbManager.deviceList.values
        devices.firstOrNull { it.vendorId == SONY_VID }?.let { return it }
        return devices.firstOrNull { dev ->
            (0 until dev.interfaceCount).any { idx ->
                dev.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE
            }
        }
    }

    fun connectAndHandshake(device: UsbDevice): Boolean {
        disconnect()
        logger("尝试打开设备: VID=0x${device.vendorId.toString(16)} PID=0x${device.productId.toString(16)} (${device.productName ?: "Sony"})")

        var targetIntf: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        var intEp: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var bIn: UsbEndpoint? = null
            var bOut: UsbEndpoint? = null
            var iIn: UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) bIn = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT) bOut = ep
                } else if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN) {
                    iIn = ep
                }
            }
            if (bIn != null && bOut != null) {
                targetIntf = intf
                inEp = bIn
                outEp = bOut
                intEp = iIn
                if (intf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
                    break
                }
            }
        }

        if (targetIntf == null || inEp == null || outEp == null) {
            logger("错误: 未找到 PTP 批量传输接口。请确认 A7C 已设为“电脑遥控 (USB)”模式。")
            return false
        }

        val conn = usbManager.openDevice(device)
        if (conn == null) {
            logger("错误: 无法打开 USB 连接，请重新拔插数据线并授予权限。")
            return false
        }

        if (!conn.claimInterface(targetIntf, true)) {
            logger("错误: 无法占用 USB 接口（可能被系统相册或其他 App 占用）。")
            conn.close()
            return false
        }

        connection = conn
        usbInterface = targetIntf
        epIn = inEp
        epOut = outEp
        epInt = intEp
        txId = 0
        running.set(true)

        logger("USB 接口已打开: class=${targetIntf.interfaceClass}, IN=0x${inEp.address.toString(16)}, OUT=0x${outEp.address.toString(16)}")

        startInterruptDrain()

        // 1. OpenSession
        val openRes = executeCommand(OC_OPEN_SESSION, intArrayOf(1))
        logger("OpenSession -> 0x${openRes.responseCode.toString(16)}")
        if (openRes.responseCode != RC_OK && openRes.responseCode != RC_SESSION_ALREADY_OPEN) {
            logger("OpenSession 失败，请检查相机是否处于电脑遥控模式。")
            disconnect()
            return false
        }

        // 2. GetDeviceInfo
        val infoRes = executeCommand(OC_GET_DEVICE_INFO)
        logger("GetDeviceInfo -> 0x${infoRes.responseCode.toString(16)} (${infoRes.data?.size ?: 0}B)")

        // 3. GetStorageIDs
        val storRes = executeCommand(OC_GET_STORAGE_IDS)
        logger("GetStorageIDs -> 0x${storRes.responseCode.toString(16)}")

        // 4. Sony SDIO Handshake
        val s1 = executeCommand(OC_SONY_SDIO_CONNECT, intArrayOf(1, 0, 0))
        logger("SDIOConnect(1) -> 0x${s1.responseCode.toString(16)}")

        val s2 = executeCommand(OC_SONY_SDIO_CONNECT, intArrayOf(2, 0, 0))
        logger("SDIOConnect(2) -> 0x${s2.responseCode.toString(16)}")

        var ext = executeCommand(OC_SONY_SDIO_GET_EXT_DEV_INFO, intArrayOf(0x000000C8))
        logger("SDIOGetExtDevInfo(0xC8) -> 0x${ext.responseCode.toString(16)} (${ext.data?.size ?: 0}B)")
        if (ext.responseCode != RC_OK) {
            ext = executeCommand(OC_SONY_SDIO_GET_EXT_DEV_INFO, intArrayOf(0x0000012C))
            logger("SDIOGetExtDevInfo(0x12C) -> 0x${ext.responseCode.toString(16)} (${ext.data?.size ?: 0}B)")
        }

        val s3 = executeCommand(OC_SONY_SDIO_CONNECT, intArrayOf(3, 0, 0))
        logger("SDIOConnect(3) -> 0x${s3.responseCode.toString(16)}")

        if (s3.responseCode != RC_OK) {
            logger("Sony SDIO 握手未返回 0x2001，仍将尝试拉取实时画面...")
        }

        val propRes = executeCommand(OC_SONY_GET_ALL_DEV_PROP_DATA)
        logger("GetAllDevicePropData -> 0x${propRes.responseCode.toString(16)} (${propRes.data?.size ?: 0}B)")

        Thread.sleep(120)
        logger("握手完成，开始拉取实时画面！")
        return true
    }

    fun fetchLiveViewFrame(forceInfo: Boolean = false): ByteArray? {
        if (!running.get()) return null

        if (forceInfo || !skipObjectInfo) {
            val infoRes = executeCommand(OC_GET_OBJECT_INFO, intArrayOf(LIVEVIEW_HANDLE))
            if (infoRes.responseCode == RC_ACCESS_DENIED || infoRes.responseCode == RC_DEVICE_BUSY) {
                return null
            }
            if (infoRes.responseCode != RC_OK) {
                if (infoRes.responseCode == -1) throw IllegalStateException("USB 通信中断")
                return null
            }
        }

        val objRes = executeCommand(OC_GET_OBJECT, intArrayOf(LIVEVIEW_HANDLE))
        if (objRes.responseCode == RC_ACCESS_DENIED || objRes.responseCode == RC_DEVICE_BUSY) {
            return null
        }
        if (objRes.responseCode != RC_OK) {
            if (objRes.responseCode == -1) throw IllegalStateException("USB 通信中断")
            if (skipObjectInfo) {
                executeCommand(OC_GET_OBJECT_INFO, intArrayOf(LIVEVIEW_HANDLE))
            }
            return null
        }

        val payload = objRes.data ?: return null
        return extractJpegFromSonyPayload(payload)
    }

    private fun extractJpegFromSonyPayload(payload: ByteArray): ByteArray? {
        if (payload.size < 16) return null

        val offset = readIntLE(payload, 0)
        val length = readIntLE(payload, 4)
        if (offset >= 8 && length > 256 && offset + length <= payload.size) {
            if (payload[offset] == 0xFF.toByte() && payload[offset + 1] == 0xD8.toByte()) {
                return payload.copyOfRange(offset, offset + length)
            }
        }

        val limit = minOf(payload.size - 3, 4096)
        for (i in 0 until limit) {
            if (payload[i] == 0xFF.toByte() &&
                payload[i + 1] == 0xD8.toByte() &&
                payload[i + 2] == 0xFF.toByte()
            ) {
                return payload.copyOfRange(i, payload.size)
            }
        }
        return null
    }

    @Synchronized
    private fun executeCommand(opCode: Int, params: IntArray = IntArray(0)): PtpResult {
        val conn = connection ?: return PtpResult(-1)
        val outE = epOut ?: return PtpResult(-1)

        val currentTx = txId++
        val totalLen = 12 + params.size * 4
        val cmdBuf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        cmdBuf.putInt(totalLen)
        cmdBuf.putShort(TYPE_COMMAND.toShort())
        cmdBuf.putShort(opCode.toShort())
        cmdBuf.putInt(currentTx)
        for (p in params) {
            cmdBuf.putInt(p)
        }

        val sent = conn.bulkTransfer(outE, cmdBuf.array(), totalLen, TIMEOUT_MS)
        if (sent != totalLen) {
            return PtpResult(-1)
        }

        var dataPayload: ByteArray? = null

        for (attempt in 0 until 4) {
            val container = readContainer() ?: return PtpResult(-1)
            when (container.type) {
                TYPE_DATA -> {
                    dataPayload = container.payload
                }
                TYPE_RESPONSE -> {
                    return PtpResult(container.code, dataPayload)
                }
                else -> {
                    // Drain unexpected container
                }
            }
        }
        return PtpResult(-1)
    }

    private data class RawContainer(val type: Int, val code: Int, val payload: ByteArray)

    private fun readContainer(): RawContainer? {
        val conn = connection ?: return null
        val inE = epIn ?: return null

        val chunk = ByteArray(CHUNK_SIZE)
        var firstRead = 0

        for (z in 0 until 3) {
            firstRead = conn.bulkTransfer(inE, chunk, CHUNK_SIZE, TIMEOUT_MS)
            if (firstRead > 0) break
            if (firstRead < 0) return null
        }
        if (firstRead < 12) return null

        val totalLen = readIntLE(chunk, 0)
        val type = readShortLE(chunk, 4)
        val code = readShortLE(chunk, 6)

        if (totalLen < 12 || totalLen > 20 * 1024 * 1024) {
            return null
        }

        val payloadLen = totalLen - 12
        val payload = ByteArray(payloadLen)
        var copied = minOf(firstRead - 12, payloadLen)
        if (copied > 0) {
            System.arraycopy(chunk, 12, payload, 0, copied)
        }

        var totalReceived = firstRead
        while (totalReceived < totalLen) {
            val remaining = totalLen - totalReceived
            val toRead = minOf(CHUNK_SIZE, remaining)
            val r = conn.bulkTransfer(inE, chunk, toRead, TIMEOUT_MS)
            if (r < 0) return null
            if (r == 0) continue
            val copyLen = minOf(r, payloadLen - copied)
            if (copyLen > 0) {
                System.arraycopy(chunk, 0, payload, copied, copyLen)
                copied += copyLen
            }
            totalReceived += r
        }

        return RawContainer(type, code, payload)
    }

    private fun startInterruptDrain() {
        val intE = epInt ?: return
        val conn = connection ?: return
        intDrainThread = Thread {
            val buf = ByteArray(maxOf(intE.maxPacketSize, 64))
            while (running.get()) {
                try {
                    conn.bulkTransfer(intE, buf, buf.size, 400)
                } catch (_: Exception) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun disconnect() {
        val wasRunning = running.getAndSet(false)
        if (wasRunning && connection != null) {
            try {
                executeCommand(OC_CLOSE_SESSION)
            } catch (_: Exception) {
            }
        }
        try {
            intDrainThread?.interrupt()
        } catch (_: Exception) {
        }
        intDrainThread = null
        try {
            usbInterface?.let { connection?.releaseInterface(it) }
        } catch (_: Exception) {
        }
        try {
            connection?.close()
        } catch (_: Exception) {
        }
        connection = null
        usbInterface = null
        epIn = null
        epOut = null
        epInt = null
    }

    private fun readIntLE(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun readShortLE(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8)
    }
}
