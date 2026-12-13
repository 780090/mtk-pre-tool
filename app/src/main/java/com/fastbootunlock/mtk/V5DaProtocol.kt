// ============================================================
// V5DaProtocol.kt — MTK V5 (XFlash) 协议（命令码来自 mtkclient）
// 参考: mtkclient/Library/DA/xflash/{xflash_lib.py, xflash_param.py}
//   MAGIC = 0xFEEEEEEF, SYNC_SIGNAL = 0x434E5953
//   包 = 12 字节头(magic u32 LE, type u32 LE, len u32 LE) + 负载
//   type: 1 = DT_PROTOCOL_FLOW（命令/参数/数据），2 = DT_MESSAGE（DA 日志）
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "V5DaProtocol"

/** V5 命令码（mtkclient xflash_param.py 原值）*/
object V5Cmd {
    const val MAGIC = 0xFEEEEEEF.toInt()
    const val SYNC_SIGNAL = 0x434E5953.toInt()   // "SYNC"

    const val DOWNLOAD = 0x010001
    const val UPLOAD = 0x010002
    const val FORMAT = 0x010003
    const val WRITE_DATA = 0x010004
    const val READ_DATA = 0x010005
    const val FORMAT_PARTITION = 0x010006
    const val SHUTDOWN = 0x010007
    const val BOOT_TO = 0x010008
    const val DEVICE_CTRL = 0x010009
    const val INIT_EXT_RAM = 0x01000A
    const val SWITCH_USB_SPEED = 0x01000B
    const val SETUP_ENVIRONMENT = 0x010100
    const val SETUP_HW_INIT_PARAMS = 0x010101

    const val SET_HOST_INFO = 0x020005
    const val SET_CHECKSUM_LEVEL = 0x020003

    const val GET_EMMC_INFO = 0x040001
    const val GET_UFS_INFO = 0x040004
    const val GET_DA_VERSION = 0x040005
    const val GET_PACKET_LENGTH = 0x040007
    const val GET_PARTITION_TBL_CATA = 0x040009
    const val GET_USB_SPEED = 0x04000B
    const val GET_CHIP_ID = 0x04000D
    const val GET_RPMB_STATUS = 0x040010
    const val SLA_ENABLED_STATUS = 0x040016
}

/** 数据包类型 */
object DType {
    const val FLOW = 1
    const val MESSAGE = 2
}

/**
 * V5 (XFlash) 协议
 * 前提：DA1 已上传并跳转成功（见 DaLoader）
 */
class V5DaProtocol(private val port: MtkPort) {

    private var maxReadLen = 0x10000

    // ---------- 底层 ----------

    /** 发 12 字节头 + 负载 */
    private fun send(data: ByteArray, type: Int = DType.FLOW) {
        val hdr = ByteArray(12)
        putLe32(hdr, 0, V5Cmd.MAGIC)
        putLe32(hdr, 4, type)
        putLe32(hdr, 8, data.size)
        port.write(hdr)
        if (data.isNotEmpty()) port.write(data)
    }

    /** 发 u32 命令 */
    private fun sendCmd(code: Int) {
        val b = ByteArray(4)
        putLe32(b, 0, code)
        send(b)
    }

    /** 读一个包（自动跳过 DA 日志包 type=2），返回负载 */
    fun xread(): ByteArray {
        while (true) {
            val hdr = port.readExact(12)
            val magic = getLe32(hdr, 0)
            val type = getLe32(hdr, 4)
            val len = getLe32(hdr, 8)
            if (magic != V5Cmd.MAGIC) throw IllegalStateException("magic 错误: 0x%08X".format(magic))
            if (len < 0 || len > 32 * 1024 * 1024) throw IllegalStateException("长度异常: $len")
            val payload = if (len > 0) port.readExact(len) else ByteArray(0)
            if (type == DType.MESSAGE) {
                Log.i(TAG, "[DA] " + String(payload, Charsets.UTF_8).trim())
                continue
            }
            return payload
        }
    }

    /** 读状态：len==2 → u16 LE；len==4 → u32（0xFEEEEEEF 视为 0）；否则取首个 u32 */
    fun status(): Int {
        val hdr = port.readExact(12)
        val magic = getLe32(hdr, 0)
        val len = getLe32(hdr, 8)
        if (magic != V5Cmd.MAGIC) {
            Log.e(TAG, "状态包 magic 错误: 0x%08X".format(magic))
            return -1
        }
        val p = if (len > 0) port.readExact(len) else ByteArray(0)
        return when {
            len == 2 -> getLe16(p, 0)
            len == 4 -> {
                val v = getLe32(p, 0)
                if (v == V5Cmd.MAGIC) 0 else v
            }
            len >= 4 -> getLe32(p, 0)
            else -> -1
        }
    }

    /** 读 u32 */
    fun rdword(): Int = getLe32(xread(), 0)

    /** 应答（0 长度 ack）*/
    fun ack(): Int {
        val b = ByteArray(4)
        putLe32(b, 0, 0)
        send(b)
        return status()
    }

    // ---------- 高层 ----------

    /** 设备控制：DEVICE_CTRL → cmd → 可选参数 → 返回响应 */
    fun sendDevCtrl(cmd: Int, param: ByteArray? = null): ByteArray {
        sendCmd(V5Cmd.DEVICE_CTRL)
        var st = status()
        if (st != 0) {
            Log.w(TAG, "DEVICE_CTRL 状态 0x%X".format(st))
            return ByteArray(0)
        }
        sendCmd(cmd)
        st = status()
        if (st != 0 && st != 0xC0010004.toInt()) {
            Log.w(TAG, "devctrl 0x%X 状态 0x%X".format(cmd, st))
            return ByteArray(0)
        }
        if (param != null) {
            sendParams(listOf(param))
            return xread()
        }
        return xread()
    }

    /** 发送参数（按 0x200 分块写）*/
    fun sendParams(params: List<ByteArray>) {
        for (p in params) {
            val hdr = ByteArray(12)
            putLe32(hdr, 0, V5Cmd.MAGIC)
            putLe32(hdr, 4, DType.FLOW)
            putLe32(hdr, 8, p.size)
            port.write(hdr)
            var off = 0
            while (off < p.size) {
                val n = minOf(0x200, p.size - off)
                port.write(p.copyOfRange(off, off + n))
                off += n
            }
        }
    }

    /** 获取包长度（write/read）*/
    fun getPacketLength(): Pair<Int, Int> {
        val r = sendDevCtrl(V5Cmd.GET_PACKET_LENGTH)
        if (r.size < 8) {
            Log.e(TAG, "GET_PACKET_LENGTH 响应过短: ${r.size}")
            return Pair(maxReadLen, maxReadLen)
        }
        val w = getLe32(r, 0)
        val rd = getLe32(r, 4)
        maxReadLen = rd
        Log.i(TAG, "包长度: write=$w read=$rd")
        return Pair(w, rd)
    }

    /** DA1 启动后的同步：发 SYNC_SIGNAL */
    fun syncSignal(): Boolean {
        sendCmd(V5Cmd.SYNC_SIGNAL)
        val r = xread()
        val ok = r.size >= 4 && getLe32(r, 0) == V5Cmd.SYNC_SIGNAL
        Log.i(TAG, "SYNC_SIGNAL 回应: ${ok}")
        return ok
    }

    /** 设置运行环境 */
    fun setupEnvironment(): Boolean {
        sendCmd(V5Cmd.SETUP_ENVIRONMENT)
        val st = status()
        Log.i(TAG, "SETUP_ENVIRONMENT 状态: 0x%X".format(st))
        return st == 0
    }

    /** 设置硬件初始化参数 */
    fun setupHwInitParams(): Boolean {
        sendCmd(V5Cmd.SETUP_HW_INIT_PARAMS)
        val st = status()
        Log.i(TAG, "SETUP_HW_INIT_PARAMS 状态: 0x%X".format(st))
        return st == 0
    }

    /** 发送原始数据包（头部 type=1 + 负载），带状态校验 */
    fun sendData(data: ByteArray): Boolean {
        send(data)
        val st = status()
        if (st != 0) {
            Log.e(TAG, "sendData 状态异常: 0x%X".format(st))
            return false
        }
        return true
    }

    /**
     * 跳转并加载 DA2
     * 参考 mtkclient xflash_lib.boot_to:
     *   BOOT_TO → status==0 → u64LE addr + u64LE len → 数据 → status
     */
    fun bootTo(addr: Long, data: ByteArray, waitMs: Long = 500): Boolean {
        sendCmd(V5Cmd.BOOT_TO)
        if (status() != 0) { Log.e(TAG, "BOOT_TO 状态非 0"); return false }
        val param = ByteArray(16)
        for (i in 0 until 8) param[i] = ((addr ushr (i * 8)) and 0xFF).toByte()
        val len = data.size.toLong()
        for (i in 0 until 8) param[8 + i] = ((len ushr (i * 8)) and 0xFF).toByte()
        sendParams(listOf(param))
        if (!sendData(data)) return false
        try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
        val st = status()
        Log.i(TAG, "BOOT_TO(0x%08X) 最终状态: 0x%X".format(addr, st))
        return true
    }

    /** 读取分区表原始数据（GPT）*/
    fun getPartitionTable(): ByteArray? = try {
        val r = sendDevCtrl(V5Cmd.GET_PARTITION_TBL_CATA)
        Log.i(TAG, "分区表: ${r.size} 字节")
        r
    } catch (e: Exception) {
        Log.e(TAG, "getPartitionTable 失败: ${e.message}")
        null
    }

    /** 读一段闪存（addr/size），返回数据或 null */
    fun readPartition(addr: Long, size: Long, onProgress: ((Long) -> Unit)? = null): ByteArray? {
        return try {
            val params = java.io.ByteArrayOutputStream()
            fun le32(v: Long) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())
            params.write(le32(addr)); params.write(le32(size)); params.write(le32(0L))
            val hdr = sendDevCtrl(V5Cmd.READ_DATA, params.toByteArray())
            if (hdr.size < 12) return null
            val out = java.io.ByteArrayOutputStream()
            var remaining = size
            while (remaining > 0) {
                val head = xread()
                if (head.size < 12) return null
                val magic = getLe32(head, 0)
                if (magic != 0xFEEEEEEF.toInt()) return null
                val chunkLen = getLe32(head, 8).toLong() and 0xFFFFFFFFL
                val chunk = xread()
                out.write(chunk)
                remaining -= chunkLen
                onProgress?.invoke(size - remaining)
            }
            out.toByteArray()
        } catch (e: Exception) {
            Log.e(TAG, "readPartition 失败: ${e.message}"); null
        }
    }

    /** 写一段闪存（addr/总长），data 为镜像内容 */
    fun writePartition(addr: Long, data: ByteArray, onProgress: ((Long) -> Unit)? = null): Boolean {
        return try {
            fun le32(v: Long) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())
            val params = java.io.ByteArrayOutputStream()
            params.write(le32(addr)); params.write(le32(data.size.toLong())); params.write(le32(0L))
            sendDevCtrl(V5Cmd.WRITE_DATA, params.toByteArray())
            var off = 0
            while (off < data.size) {
                val n = minOf(0x10000, data.size - off)
                val chunk = data.copyOfRange(off, off + n)
                val pkt = java.io.ByteArrayOutputStream()
                pkt.write(byteArrayOf(0xEF.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xFE.toByte()))
                pkt.write(le32(1L)); pkt.write(le32(n.toLong()))
                pkt.write(chunk)
                send(pkt.toByteArray(), DType.FLOW)
                off += n
                onProgress?.invoke(off.toLong())
            }
            status() <= 0xFF
        } catch (e: Exception) {
            Log.e(TAG, "writePartition 失败: ${e.message}"); false
        }
    }

    /** 读 DA 版本 */
    fun getDaVersion(): String = try {
        val r = sendDevCtrl(V5Cmd.GET_DA_VERSION)
        String(r, Charsets.UTF_8).trim('\u0000')
    } catch (e: Exception) {
        ""
    }

    // ---------- 工具 ----------
    companion object {
        fun getLe16(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

        fun getLe32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

        fun putLe32(b: ByteArray, o: Int, v: Int) {
            b[o] = (v and 0xFF).toByte()
            b[o + 1] = ((v shr 8) and 0xFF).toByte()
            b[o + 2] = ((v shr 16) and 0xFF).toByte()
            b[o + 3] = ((v shr 24) and 0xFF).toByte()
        }
    }
}
