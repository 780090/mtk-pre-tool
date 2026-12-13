// ============================================================
// BromPreloader.kt — 从 BROM 上传 preloader（0xF1）并跳转（0xD6）
// 依据：SPFT v6 flash.dll 反汇编（BootRom::send_preloader_to / jump_to_preloader）
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "BromPre"

class BromPreloader(private val port: AndroidUsbPort) {

    companion object {
        const val CMD_SEND_PRELOADER = 0xF1
        const val CMD_JUMP_PRELOADER = 0xD6
        const val FIRST_PACKET = 0x200
        const val CHUNK2 = 0x10000
        var uiLog: ((String) -> Unit)? = null
        private fun log(m: String) { Log.i(TAG, m); runCatching { uiLog?.invoke(m) } }
    }

    private fun be32(v: Int) = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())

    /** u16 LE 逐字异或，奇尾按低字节异或 */
    private fun checksum(d: ByteArray): Int {
        var c = 0
        var i = 0
        while (i + 1 < d.size) {
            c = c xor ((d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8))
            i += 2
        }
        if (i < d.size) c = c xor (d[i].toInt() and 0xFF)
        return c and 0xFFFF
    }

    private fun readU16(): Int? = try {
        val b = port.readExact(2)
        ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
    } catch (e: Exception) { null }

    private fun echo(b: ByteArray): Boolean = try {
        port.write(b)
        val r = port.readExact(b.size)
        r.contentEquals(b)
    } catch (e: Exception) { Log.e(TAG, "echo 失败: ${e.message}"); false }

    /** 从 preloader 镜像头部算出装载地址（0x1C + 0x30） */
    fun loadAddrOf(file: ByteArray): Int? {
        if (file.size < 0x34) return null
        fun le32(o: Int) = ((file[o].toInt() and 0xFF)) or ((file[o+1].toInt() and 0xFF) shl 8) or
                ((file[o+2].toInt() and 0xFF) shl 16) or ((file[o+3].toInt() and 0xFF) shl 24)
        val base = le32(0x1C)
        val jumpOff = le32(0x30)
        return base + jumpOff
    }

    /** 镜像真实长度（0x20 字段） */
    fun sizeOf(file: ByteArray): Int? {
        if (file.size < 0x24) return null
        return ((file[0x20].toInt() and 0xFF)) or ((file[0x21].toInt() and 0xFF) shl 8) or
                ((file[0x22].toInt() and 0xFF) shl 16) or ((file[0x23].toInt() and 0xFF) shl 24)
    }

    fun sendPreloader(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            if (!echo(byteArrayOf(CMD_SEND_PRELOADER.toByte()))) { log("[PRE] 0xF1 无回显（此 BROM 可能不支持）"); return false }
            log("[PRE] 0xF1 回显 OK")

            // 第一包长度 0x200
            if (!echo(be32(FIRST_PACKET))) { log("[PRE] 首包长度回显失败"); return false }
            var st = readU16() ?: run { log("[PRE] 首包长度状态超时"); return false }
            log("[PRE] 首包长度状态: 0x%04X".format(st))
            if (st > 0xFF) { log("[PRE] 拒收（SBC？）0x%04X".format(st)); return false }

            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1 + le16(checksum(p1)))
            val ck1 = readU16() ?: run { log("[PRE] 首包校验超时"); return false }
            val s1 = readU16() ?: run { log("[PRE] 首包状态超时"); return false }
            log("[PRE] 首包: 校验回=0x%04X(本机0x%04X) 状态=0x%04X".format(ck1, checksum(p1), s1))
            if (s1 > 0xFF) return false

            // 总长度
            if (!echo(be32(file.size))) { log("[PRE] 总长回显失败"); return false }
            st = readU16() ?: run { log("[PRE] 总长状态超时"); return false }
            log("[PRE] 总长=0x%X 状态=0x%04X".format(file.size, st))
            if (st > 0xFF) return false

            // 第二包（分块）
            var off = FIRST_PACKET
            while (off < file.size) {
                val n = minOf(CHUNK2, file.size - off)
                val chunk = file.copyOfRange(off, off + n)
                port.write(chunk + le16(checksum(chunk)))
                val ck = readU16() ?: run { log("[PRE] 数据校验超时 @$off"); return false }
                log("[PRE] 块 @0x%X (%d B) 校验=0x%04X".format(off, n, ck))
                off += n
            }
            // 5 个状态字
            repeat(5) {
                val s = readU16()
                log("[PRE] 尾状态[$it]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s != null && s > 0xFFF) return false
            }
            log("[PRE] preloader 上传完成")
            return true
        } catch (e: Exception) {
            log("[PRE] 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    fun jump(): Boolean {
        port.setTimeout(5000)
        try {
            if (!echo(byteArrayOf(CMD_JUMP_PRELOADER.toByte()))) { log("[PRE] 0xD6 无回显"); return false }
            val a = readU16(); val b = readU16()
            log("[PRE] 0xD6 状态: ${a?.let { "0x%04X".format(it) } ?: "超时"} ${b?.let { "0x%04X".format(it) } ?: "超时"}")
            return a != null && a < 0x1000
        } catch (e: Exception) {
            log("[PRE] 跳转异常: ${e.message}"); return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }
}
