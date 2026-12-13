// ============================================================
// AndroidUsbPort.kt — Android USB Host API 实现
// 用 UsbDeviceConnection 替代 Linux 的 /dev/bus/usb
// ============================================================
package com.fastbootunlock.mtk

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import java.io.IOException

private const val TAG = "AndroidUsbPort"

/**
 * 通过 Android USB Host API 访问 MTK 设备的端口实现
 *
 * MTK 设备特征：
 * - BROM:      VID=0x0E8D PID=0x0003
 * - Preloader: VID=0x0E8D PID=0x2000
 * - DA:        VID=0x0E8D PID=0x2001
 *
 * USB 接口通常是 interface 0，带一对 bulk 端点（IN/OUT）
 */
class AndroidUsbPort private constructor(
    private val connection: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    override val connectionType: ConnectionType,
) : MtkPort {

    @Volatile private var timeoutMs: Long = MtkTimeouts.MAX_TIMEOUT

    // 接收缓冲：避免 1 字节 bulkTransfer 丢掉同包剩余数据
    private val rxBuf = java.io.ByteArrayOutputStream()
    private val rxTmp = ByteArray(512)

    private fun fillRx(timeoutMs: Int): Int {
        val n = connection.bulkTransfer(epIn, rxTmp, 0, rxTmp.size, timeoutMs)
        if (n > 0) rxBuf.write(rxTmp, 0, n)
        return n
    }

    /** 端口级互斥锁：命令事务持锁，keep-alive 用 tryLock 让路 */
    private val ioLock = java.util.concurrent.locks.ReentrantLock()

    /** 执行一条完整命令交互（持锁） */
    fun <T> transaction(block: () -> T): T {
        ioLock.lock()
        try { return block() } finally { ioLock.unlock() }
    }

    /** 尝试执行（拿不到锁就跳过，用于 keep-alive） */
    fun tryTransaction(block: () -> Boolean): Boolean {
        if (!ioLock.tryLock()) return false
        try { return block() } finally { ioLock.unlock() }
    }

    companion object {
        private const val MTK_VID = 0x0E8D
        private const val PID_BROM = 0x0003
        private const val PID_PRELOADER = 0x2000
        private const val PID_DA = 0x2001

        /**
         * 从 UsbDevice 构造端口
         * @return 端口实例，或 null（设备不匹配/无权限/无 bulk 端点）
         */
        fun open(usbManager: UsbManager, device: UsbDevice): AndroidUsbPort? {
            if (device.vendorId != MTK_VID) {
                Log.d(TAG, "非 MTK 设备: VID=0x%04x".format(device.vendorId))
                return null
            }

            val connType = when (device.productId) {
                PID_BROM -> ConnectionType.BROM
                PID_PRELOADER -> ConnectionType.PRELOADER
                PID_DA -> ConnectionType.PRELOADER  // DA 阶段按 preloader 处理
                else -> {
                    Log.d(TAG, "未知 MTK PID: 0x%04x".format(device.productId))
                    return null
                }
            }

            val connection = usbManager.openDevice(device) ?: run {
                Log.e(TAG, "openDevice 失败（无权限？）")
                return null
            }

            // 找带 bulk 端点对的接口
            var foundIface: UsbInterface? = null
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null

            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                var iIn: UsbEndpoint? = null
                var iOut: UsbEndpoint? = null
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) iIn = ep
                    else iOut = ep
                }
                if (iIn != null && iOut != null) {
                    foundIface = itf; inEp = iIn; outEp = iOut
                    break
                }
            }

            if (foundIface == null || inEp == null || outEp == null) {
                Log.e(TAG, "未找到 bulk 端点对")
                connection.close()
                return null
            }

            if (!connection.claimInterface(foundIface, true)) {
                Log.e(TAG, "claimInterface 失败")
                connection.close()
                return null
            }

            Log.i(TAG, "端口就绪: $connType, bulkIn=${inEp.address}, bulkOut=${outEp.address}")
            return AndroidUsbPort(connection, foundIface, inEp, outEp, connType)
        }
    }

    override fun write(data: ByteArray) {
        ioLock.lock()
        try { writeLocked(data) } finally { ioLock.unlock() }
    }

    private fun writeLocked(data: ByteArray) {
        // 零长度包 = ZLP，必须真的发一次空 bulkTransfer
        if (data.isEmpty()) {
            // ZLP：用 1 字节缓冲 + length=0（空数组在 JNI 侧是 NULL，部分 ROM 直接 -1）
            val z = ByteArray(1)
            val r = connection.bulkTransfer(epOut, z, 0, 0, 100)
            if (r < 0) Log.w(TAG, "ZLP 发送失败 r=$r")
            return
        }
        var offset = 0
        while (offset < data.size) {
            val remaining = data.size - offset
            val chunk = if (remaining > 512) 512 else remaining
            val sent = connection.bulkTransfer(epOut, data, offset, chunk, timeoutMs.toInt())
            if (sent <= 0) {
                throw IOException("bulkTransfer 写失败: sent=$sent, offset=$offset/${data.size}")
            }
            offset += sent
        }
    }

    override fun readExact(size: Int): ByteArray {
        ioLock.lock()
        try { return readExactLocked(size) } finally { ioLock.unlock() }
    }

    private fun readExactLocked(size: Int): ByteArray {
        while (rxBuf.size() < size) {
            val n = fillRx(timeoutMs.toInt())
            if (n <= 0) throw IOException("bulkTransfer 读失败: n=$n, 已缓冲=${rxBuf.size()}/$size")
        }
        val all = rxBuf.toByteArray()
        val out = all.copyOfRange(0, size)
        rxBuf.reset()
        if (all.size > size) rxBuf.write(all, size, all.size - size)
        return out
    }

    override fun readByteOrNull(): Byte? {
        ioLock.lock()
        try { return readByteLocked() } finally { ioLock.unlock() }
    }

    private fun readByteLocked(): Byte? {
        if (rxBuf.size() == 0) {
            val n = fillRx(timeoutMs.toInt())
            if (n <= 0) return null
        }
        val all = rxBuf.toByteArray()
        rxBuf.reset()
        if (all.size > 1) rxBuf.write(all, 1, all.size - 1)
        return all[0]
    }

    override fun writeByte(b: Byte) {
        write(byteArrayOf(b))
    }

    fun currentTimeout(): Long = timeoutMs

    override fun setTimeout(ms: Long) {
        timeoutMs = ms
    }

    /**
     * 排空接收缓冲：最多 200ms，避免 Preloader 持续刷 READY 时死循环
     */
    override fun flush() {
        ioLock.lock()
        try { flushLocked() } finally { ioLock.unlock() }
    }

    private fun flushLocked() {
        val deadline = System.currentTimeMillis() + 200
        val old = timeoutMs
        timeoutMs = 20
        try {
            while (System.currentTimeMillis() < deadline) {
                if (readByteOrNull() == null) break
            }
        } finally {
            timeoutMs = old
        }
    }

    override fun close() {
        ioLock.lock()
        try { closeLocked() } finally { ioLock.unlock() }
    }

    private fun closeLocked() {
        try {
            connection.releaseInterface(iface)
        } catch (_: Exception) {}
        try {
            connection.close()
        } catch (_: Exception) {}
    }
}
