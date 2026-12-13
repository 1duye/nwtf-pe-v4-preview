package org.nwtf.pe4installer.beta.storage

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

data class UsbDiskSummary(
    val usbDevice: UsbDevice,
    val interfaceIndex: Int,
    val vendorName: String,
    val productName: String,
    val serialNumber: String,
    val hasPermission: Boolean,
    val blockSize: Int? = null,
    val blockCount: Long? = null,
    val probe: VentoyProbeResult? = null,
    val probeError: String? = null
) {
    val totalBytes: Long?
        get() = if (blockSize != null && blockCount != null) blockSize.toLong() * blockCount else null

    val title: String
        get() {
            val joined = listOf(vendorName, productName)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            return joined.ifEmpty {
                "USB 存储设备 (${String.format("%04X:%04X", usbDevice.vendorId, usbDevice.productId)})"
            }
        }
}

class UsbMassStorageDevice private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint,
    private val lun: Byte,
    val inquiryVendor: String,
    val inquiryProduct: String,
    override val blockSize: Int,
    override val blockCount: Long
) : BlockDevice {

    private val tagCounter = AtomicInteger(1)
    private val cbwBuf = ByteArray(31)
    private val cswBuf = ByteArray(13)
    private var closed = false

    override fun readBlocks(lba: Long, count: Int, dest: ByteArray, destOffset: Int) {
        require(!closed) { "USB 设备已关闭" }
        require(count > 0) { "读取扇区数必须大于 0" }
        if (lba < 0 || lba + count > blockCount) {
            throw IOException("读取 LBA 越界：lba=$lba, count=$count, total=$blockCount")
        }
        val maxPerTransfer = minOf(128, (64 * 1024) / blockSize).coerceAtLeast(1)
        var done = 0
        while (done < count) {
            val chunk = minOf(maxPerTransfer, count - done)
            val cdb = buildRead10Cdb(lba + done, chunk)
            executeScsiCommand(
                cdb = cdb,
                directionIn = true,
                data = dest,
                dataOffset = destOffset + done * blockSize,
                dataLength = chunk * blockSize,
                timeoutMs = IO_TIMEOUT_MS
            )
            done += chunk
        }
    }

    override fun writeBlocks(lba: Long, count: Int, src: ByteArray, srcOffset: Int) {
        require(!closed) { "USB 设备已关闭" }
        require(count > 0) { "写入扇区数必须大于 0" }
        if (lba < 0 || lba + count > blockCount) {
            throw IOException("写入 LBA 越界：lba=$lba, count=$count, total=$blockCount")
        }
        val maxPerTransfer = minOf(128, (64 * 1024) / blockSize).coerceAtLeast(1)
        var done = 0
        while (done < count) {
            val chunk = minOf(maxPerTransfer, count - done)
            val cdb = buildWrite10Cdb(lba + done, chunk)
            executeScsiCommand(
                cdb = cdb,
                directionIn = false,
                data = src,
                dataOffset = srcOffset + done * blockSize,
                dataLength = chunk * blockSize,
                timeoutMs = IO_TIMEOUT_MS
            )
            done += chunk
        }
    }

    override fun sync() {
        if (closed) return
        try {
            val cdb = ByteArray(10)
            cdb[0] = 0x35.toByte()
            executeScsiCommand(
                cdb = cdb,
                directionIn = false,
                data = null,
                dataOffset = 0,
                dataLength = 0,
                timeoutMs = IO_TIMEOUT_MS
            )
        } catch (_: Exception) {
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }

    private fun executeScsiCommand(
        cdb: ByteArray,
        directionIn: Boolean,
        data: ByteArray?,
        dataOffset: Int,
        dataLength: Int,
        timeoutMs: Int
    ) {
        val tag = tagCounter.getAndIncrement()
        val cbw = ByteBuffer.wrap(cbwBuf).order(ByteOrder.LITTLE_ENDIAN)
        cbwBuf.fill(0)
        cbw.putInt(0, CBW_SIGNATURE)
        cbw.putInt(4, tag)
        cbw.putInt(8, dataLength)
        cbw.put(12, if (directionIn) 0x80.toByte() else 0x00.toByte())
        cbw.put(13, lun)
        cbw.put(14, cdb.size.toByte())
        System.arraycopy(cdb, 0, cbwBuf, 15, cdb.size)

        val cbwSent = connection.bulkTransfer(outEndpoint, cbwBuf, cbwBuf.size, timeoutMs)
        if (cbwSent != cbwBuf.size) {
            resetRecovery(connection, usbInterface, inEndpoint, outEndpoint)
            throw IOException("发送 USB SCSI 命令头 (CBW) 失败：返回值 $cbwSent")
        }

        if (dataLength > 0 && data != null) {
            val ep = if (directionIn) inEndpoint else outEndpoint
            var transferred = 0
            while (transferred < dataLength) {
                val chunk = minOf(16384, dataLength - transferred)
                val r = connection.bulkTransfer(ep, data, dataOffset + transferred, chunk, timeoutMs)
                if (r < 0) {
                    clearEndpointHalt(connection, ep)
                    readCswInternal(tag, timeoutMs)
                    throw IOException("USB 块数据传输失败（方向=${if (directionIn) "读" else "写"}，已传 $transferred/$dataLength）")
                }
                if (r == 0) {
                    val op = cdb[0].toInt() and 0xFF
                    if (op == 0x28 || op == 0x2A) {
                        throw IOException("USB 块数据传输提前中止（已传 $transferred/$dataLength）")
                    }
                    break
                }
                transferred += r
            }
        }

        val status = readCswInternal(tag, timeoutMs)
        if (status == CSW_PHASE_ERROR) {
            resetRecovery(connection, usbInterface, inEndpoint, outEndpoint)
            throw IOException("USB Mass Storage 阶段错误 (Phase Error)")
        }
        if (status != CSW_PASSED) {
            throw ScsiCommandFailedException("SCSI 命令 0x${String.format("%02X", cdb[0])} 返回失败状态 $status")
        }
    }

    private fun readCswInternal(expectedTag: Int, timeoutMs: Int): Int {
        var read = connection.bulkTransfer(inEndpoint, cswBuf, cswBuf.size, timeoutMs)
        if (read < 0) {
            clearEndpointHalt(connection, inEndpoint)
            read = connection.bulkTransfer(inEndpoint, cswBuf, cswBuf.size, timeoutMs)
        }
        if (read != 13) {
            resetRecovery(connection, usbInterface, inEndpoint, outEndpoint)
            throw IOException("读取 USB CSW 状态失败：长度 $read")
        }
        val bb = ByteBuffer.wrap(cswBuf).order(ByteOrder.LITTLE_ENDIAN)
        val sig = bb.getInt(0)
        val tag = bb.getInt(4)
        if (sig != CSW_SIGNATURE || tag != expectedTag) {
            resetRecovery(connection, usbInterface, inEndpoint, outEndpoint)
            throw IOException("USB CSW 签名或标签不匹配")
        }
        return cswBuf[12].toInt() and 0xFF
    }

    private class ScsiCommandFailedException(message: String) : IOException(message)

    companion object {
        private const val SUBCLASS_SCSI = 0x06
        private const val PROTOCOL_BOT = 0x50
        private const val CBW_SIGNATURE = 0x43425355
        private const val CSW_SIGNATURE = 0x53425355
        private const val CSW_PASSED = 0
        private const val CSW_PHASE_ERROR = 2
        private const val IO_TIMEOUT_MS = 15_000

        fun findMassStorageDevices(usbManager: UsbManager): List<UsbDiskSummary> {
            val result = mutableListOf<UsbDiskSummary>()
            for (device in usbManager.deviceList.values) {
                val intfIndex = findBotInterfaceIndex(device) ?: continue
                val hasPerm = usbManager.hasPermission(device)
                val vendor = runCatching { device.manufacturerName.orEmpty() }.getOrDefault("")
                val product = runCatching { device.productName.orEmpty() }.getOrDefault("")
                val serial = if (hasPerm) {
                    runCatching { device.serialNumber.orEmpty() }.getOrDefault("")
                } else {
                    ""
                }
                result.add(
                    UsbDiskSummary(
                        usbDevice = device,
                        interfaceIndex = intfIndex,
                        vendorName = vendor,
                        productName = product,
                        serialNumber = serial,
                        hasPermission = hasPerm
                    )
                )
            }
            return result
        }

        fun probeSummary(usbManager: UsbManager, summary: UsbDiskSummary): UsbDiskSummary {
            if (!usbManager.hasPermission(summary.usbDevice)) {
                return summary.copy(hasPermission = false)
            }
            return try {
                open(usbManager, summary.usbDevice, summary.interfaceIndex).use { blk ->
                    val probe = VentoyDiskWriter.probeExistingDisk(blk)
                    summary.copy(
                        hasPermission = true,
                        vendorName = summary.vendorName.ifBlank { blk.inquiryVendor },
                        productName = summary.productName.ifBlank { blk.inquiryProduct },
                        blockSize = blk.blockSize,
                        blockCount = blk.blockCount,
                        probe = probe,
                        probeError = null
                    )
                }
            } catch (e: Exception) {
                summary.copy(
                    hasPermission = true,
                    probeError = e.message ?: "无法读取 USB 存储器容量"
                )
            }
        }

        fun open(
            usbManager: UsbManager,
            device: UsbDevice,
            interfaceIndex: Int = findBotInterfaceIndex(device) ?: -1
        ): UsbMassStorageDevice {
            if (interfaceIndex < 0 || interfaceIndex >= device.interfaceCount) {
                throw IOException("设备不包含支持的 USB 大容量存储 (BOT/SCSI) 接口。")
            }
            val intf = device.getInterface(interfaceIndex)
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                }
            }
            if (inEp == null || outEp == null) {
                throw IOException("找不到 USB Bulk IN/OUT 端点。")
            }
            val conn = usbManager.openDevice(device)
                ?: throw IOException("无法打开 USB 设备连接，请确认已授予 USB OTG 权限。")
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IOException("无法独占声明 USB 接口（可能被系统挂载占用，请重试或重新插拔 U 盘）。")
            }

            var initialized: UsbMassStorageDevice? = null
            try {
                val lunBuf = ByteArray(1)
                conn.controlTransfer(0xA1, 0xFE, 0, intf.id, lunBuf, 1, 2000)
                val lun: Byte = 0

                val temp = UsbMassStorageDevice(conn, intf, inEp, outEp, lun, "", "", 512, 0L)
                val (vendor, product) = temp.runInquiry()
                temp.waitForUnitReady()
                val (blockSize, blockCount) = temp.readCapacity()
                initialized = UsbMassStorageDevice(conn, intf, inEp, outEp, lun, vendor, product, blockSize, blockCount)
                return initialized
            } finally {
                if (initialized == null) {
                    try { conn.releaseInterface(intf) } catch (_: Exception) {}
                    try { conn.close() } catch (_: Exception) {}
                }
            }
        }

        private fun findBotInterfaceIndex(device: UsbDevice): Int? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    intf.interfaceSubclass == SUBCLASS_SCSI &&
                    intf.interfaceProtocol == PROTOCOL_BOT
                ) {
                    return i
                }
            }
            return null
        }

        private fun clearEndpointHalt(conn: UsbDeviceConnection, ep: UsbEndpoint) {
            conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 2000)
        }

        private fun resetRecovery(
            conn: UsbDeviceConnection,
            intf: UsbInterface,
            inEp: UsbEndpoint,
            outEp: UsbEndpoint
        ) {
            conn.controlTransfer(0x21, 0xFF, 0, intf.id, null, 0, 2000)
            clearEndpointHalt(conn, inEp)
            clearEndpointHalt(conn, outEp)
        }

        private fun buildRead10Cdb(lba: Long, blockCount: Int): ByteArray {
            val cdb = ByteArray(10)
            val bb = ByteBuffer.wrap(cdb).order(ByteOrder.BIG_ENDIAN)
            cdb[0] = 0x28.toByte()
            bb.putInt(2, lba.toInt())
            bb.putShort(7, blockCount.toShort())
            return cdb
        }

        private fun buildWrite10Cdb(lba: Long, blockCount: Int): ByteArray {
            val cdb = ByteArray(10)
            val bb = ByteBuffer.wrap(cdb).order(ByteOrder.BIG_ENDIAN)
            cdb[0] = 0x2A.toByte()
            bb.putInt(2, lba.toInt())
            bb.putShort(7, blockCount.toShort())
            return cdb
        }
    }

    private fun runInquiry(): Pair<String, String> {
        val resp = ByteArray(36)
        val cdb = ByteArray(6)
        cdb[0] = 0x12.toByte()
        cdb[4] = 36.toByte()
        executeScsiCommand(cdb, true, resp, 0, resp.size, 5000)
        val vendor = String(resp, 8, 8, Charsets.US_ASCII).trim()
        val product = String(resp, 16, 16, Charsets.US_ASCII).trim()
        return vendor to product
    }

    private fun waitForUnitReady() {
        val turCdb = ByteArray(6)
        val senseCdb = ByteArray(6).apply {
            this[0] = 0x03.toByte()
            this[4] = 18.toByte()
        }
        val senseBuf = ByteArray(18)
        repeat(8) { attempt ->
            try {
                executeScsiCommand(turCdb, false, null, 0, 0, 5000)
                return
            } catch (_: ScsiCommandFailedException) {
                try {
                    executeScsiCommand(senseCdb, true, senseBuf, 0, senseBuf.size, 5000)
                } catch (_: Exception) {
                }
                if (attempt == 7) {
                    val senseKey = senseBuf[2].toInt() and 0x0F
                    throw IOException("USB 存储介质未就绪（Sense Key=0x${senseKey.toString(16)}），请确认 U 盘正常插入。")
                }
                Thread.sleep(200)
            }
        }
    }

    private fun readCapacity(): Pair<Int, Long> {
        val cap10 = ByteArray(8)
        val cdb10 = ByteArray(10).apply { this[0] = 0x25.toByte() }
        executeScsiCommand(cdb10, true, cap10, 0, cap10.size, 5000)
        val bb10 = ByteBuffer.wrap(cap10).order(ByteOrder.BIG_ENDIAN)
        val lastLba10 = bb10.getInt(0).toLong() and 0xFFFFFFFFL
        val blkSize10 = bb10.getInt(4)
        if (lastLba10 != 0xFFFFFFFFL) {
            return blkSize10 to (lastLba10 + 1L)
        }
        val cap16 = ByteArray(32)
        val cdb16 = ByteArray(16).apply {
            this[0] = 0x9E.toByte()
            this[1] = 0x10.toByte()
            this[13] = 32.toByte()
        }
        executeScsiCommand(cdb16, true, cap16, 0, cap16.size, 5000)
        val bb16 = ByteBuffer.wrap(cap16).order(ByteOrder.BIG_ENDIAN)
        val lastLba16 = bb16.getLong(0)
        val blkSize16 = bb16.getInt(8)
        return blkSize16 to (lastLba16 + 1L)
    }
}
