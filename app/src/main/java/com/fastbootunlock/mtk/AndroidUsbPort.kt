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
        check(ioLock.isHeldByCurrentThread) { "fillRx 必须在 ioLock 内调用" }
        val n = connection.bulkTransfer(epIn, rxTmp, 0, rxTmp.size, timeoutMs)
        if (n > 0) rxBuf.write(rxTmp, 0, n)
        return n
    }

    /** 清空接收缓冲，打印被丢弃的字节（错位探针） */
    fun resetRx(tag: String = "") {
        ioLock.lock()
        try {
            val n = rxBuf.size()
            if (n > 0) Log.w(TAG, "resetRx($tag) 丢弃 $n 字节: " +
                rxBuf.toByteArray().take(16).joinToString("") { "%02X".format(it) })
            rxBuf.reset()
        } finally { ioLock.unlock() }
    }

    fun rxPending(): Int {
        ioLock.lock()
        try { return rxBuf.size() } finally { ioLock.unlock() }
    }

    /** 最多读 size 字节；超时/短包返回已收到的部分，不抛异常 */
    fun readSome(size: Int, ms: Long): ByteArray {
        ioLock.lock()
        try {
            val deadline = System.currentTimeMillis() + ms
            while (rxBuf.size() < size) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) break
                val n = connection.bulkTransfer(epIn, rxTmp, 0, rxTmp.size, remain.toInt())
                if (n <= 0) break
                rxBuf.write(rxTmp, 0, n)
            }
            val all = rxBuf.toByteArray()
            rxBuf.reset()
            return if (all.size <= size) all else {
                rxBuf.write(all, size, all.size - size)
                all.copyOfRange(0, size)
            }
        } finally { ioLock.unlock() }
    }

    /** 写入 buffer[off, off+len) */
    fun write(data: ByteArray, off: Int, len: Int) {
        ioLock.lock()
        try {
            var o = off
            val end = off + len
            while (o < end) {
                val n = minOf(512, end - o)
                val sent = connection.bulkTransfer(epOut, data, o, n, timeoutMs.toInt())
                if (sent <= 0) throw IOException("写失败 sent=$sent off=$o/${data.size}")
                o += sent
            }
        } finally { ioLock.unlock() }
    }

    /** 发送 ZLP，返回结果 */
    fun writeZlp(): Int {
        ioLock.lock()
        try {
            val z = ByteArray(1)
            return connection.bulkTransfer(epOut, z, 0, 0, 100)
        } finally { ioLock.unlock() }
    }

    /** 端口级互斥锁：命令事务持锁，keep-alive 用 tryLock 让路 */
    private val ioLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * CDC-ACM 初始化：SET_LINE_CODING(波特率/数据位/停止位/校验) + SET_CONTROL_LINE_STATE(DTR/RTS)。
     * mtkclient 在握手前必做（Port.py:147-155）；不设的话 PL/V6 模式只读命令能过、写命令被拒。
     *
     * @param stopBits 1 / 1.5(传 15) / 2
     * @param parity   0 无 1 奇 2 偶 3 mark 4 space
     */
    fun cdcInit(interfaceId: Int = 0,
                baud: Int = 921600,
                dataBits: Int = 8,
                stopBits: Int = 1,
                parity: Int = 0,
                dtr: Boolean = true,
                rts: Boolean = true): Boolean {
        ioLock.lock()                       // 与 bulk 命令互斥（可重入：transaction 内也可调）
        try {
            val lc = ByteArray(7)
            lc[0] = (baud and 0xFF).toByte()
            lc[1] = ((baud ushr 8) and 0xFF).toByte()
            lc[2] = ((baud ushr 16) and 0xFF).toByte()
            lc[3] = ((baud ushr 24) and 0xFF).toByte()
            lc[4] = when (stopBits) { 2 -> 2; 15 -> 1; else -> 0 }
            lc[5] = parity.toByte()
            lc[6] = dataBits.toByte()
            val n1 = connection.controlTransfer(0x21, 0x20, 0, interfaceId, lc, 0, lc.size, 1000)
            val bits = (if (dtr) 1 else 0) or (if (rts) 2 else 0)
            val n2 = connection.controlTransfer(0x21, 0x22, bits, interfaceId, null, 0, 0, 1000)
            Log.i(TAG, "CDC 初始化: baud=$baud data=$dataBits stop=$stopBits parity=$parity dtr=$dtr rts=$rts → SET_LINE_CODING=$n1 SET_CONTROL_LINE_STATE=$n2")
            return n1 == lc.size && n2 >= 0
        } catch (e: Exception) {
            Log.w(TAG, "cdcInit 失败: ${e.message}"); return false
        } finally { ioLock.unlock() }
    }

    /** 读到静默为止（丢弃内容），返回丢弃字节数。Preloader 模式会周期性吐 0xDC，必须先排空 */
    fun drainQuiet(quietMs: Long = 300, maxBytes: Int = 4096): Int {
        ioLock.lock()
        try {
            var total = 0
            var last = System.currentTimeMillis()
            while (total < maxBytes && System.currentTimeMillis() - last < quietMs) {
                val n = connection.bulkTransfer(epIn, rxTmp, 0, rxTmp.size, 100)
                if (n > 0) { total += n; last = System.currentTimeMillis() }
            }
            rxBuf.reset()
            return total
        } finally { ioLock.unlock() }
    }

    /** 清除端点 STALL（kamakiri 触发 GET_DESCRIPTOR 后必须清，否则后续 bulk 全 -1） */
    fun clearHalt(epAddress: Int) {
        try {
            // bmRequestType=0x02(端点) Request=1(CLEAR_FEATURE) Value=0(ENDPOINT_HALT)
            connection.controlTransfer(0x02, 0x01, 0, epAddress, null, 0, 0, 1000)
            Log.i("AndroidUsbPort", "clearHalt ep=0x%02X".format(epAddress))
        } catch (e: Exception) { Log.w("AndroidUsbPort", "clearHalt 失败: ${e.message}") }
    }

    /** 端点地址（给 clearHalt 用） */
    fun outEndpointAddress(): Int = epOut.address
    fun inEndpointAddress(): Int = epIn.address

    /** 暴露底层连接给漏洞利用代码（kamakiri 需要控制传输） */
    fun rawConnection(): UsbDeviceConnection = connection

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
            if (n <= 0) {
                val buf = rxBuf.toByteArray()
                // 关键：不 reset，保留已收到的字节，避免一次分裂导致永久错位
                throw IOException("读失败 n=$n 已缓冲=${buf.size} 目标=$size" +
                    (if (buf.isNotEmpty()) " 残留=" + buf.take(16).joinToString("") { "%02X".format(it) } else ""))
            }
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
        try { rxBuf.reset() } catch (_: Exception) {}
        try {
            connection.releaseInterface(iface)
        } catch (_: Exception) {}
        try {
            connection.close()
        } catch (_: Exception) {}
    }
}
