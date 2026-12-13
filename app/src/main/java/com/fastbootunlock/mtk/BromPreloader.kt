// ============================================================
// BromPreloader.kt — BROM 上传 preloader（0xF1）+ 跳转（0xD6）
// 依据：SPFT v6 flash.dll 反汇编
//   0xF1 → 1B 回显（无状态）
//   u32BE 0x200 → 回显 4B + u16 状态(<0x1000)
//   file[0:0x200] 原样写 → 读 u16 校验 + u16 状态
//   u32BE len → 回显 4B + u16 状态
//   file[0x200:len] 整段分块写（中途不读）→ 读 u16 校验 + 5×u16 状态
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "BromPre"

class BromPreloader(private val port: AndroidUsbPort, private val littleEndian: Boolean = false) {

    companion object {
        const val CMD_WDT = 0xD4
        const val CMD_SEND_PRELOADER = 0xF1
        const val CMD_JUMP_PRELOADER = 0xD6
        const val FIRST_PACKET = 0x200
        const val CHUNK2 = 0x10000
        var uiLog: ((String) -> Unit)? = null
        private fun log(m: String) { Log.i(TAG, m); runCatching { uiLog?.invoke(m) } }
    }

    private fun be32(v: Int): ByteArray = if (littleEndian)
        byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte())
    else byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun le32At(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    /** u16 LE 逐字异或，奇尾按低字节 */
    private fun checksum(d: ByteArray, from: Int = 0, to: Int = d.size): Int {
        var c = 0
        var i = from
        while (i + 1 < to) {
            c = c xor ((d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8))
            i += 2
        }
        if (i < to) c = c xor (d[i].toInt() and 0xFF)
        return c and 0xFFFF
    }

    private fun readU16(): Int? = try {
        val b = port.readExact(2)
        ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
    } catch (e: Exception) { null }

    private fun echo1(b: Byte): Boolean = try {
        port.write(byteArrayOf(b))
        val r = port.readExact(1)
        r[0] == b
    } catch (e: Exception) { Log.e(TAG, "echo1 失败: ${e.message}"); false }

    /** 写 u32BE，自适应读：2B=状态 / 4B=回显 / 4B+2B=回显+状态 */
    private fun sendU32Adaptive(v: Int): Int? {
        port.write(be32(v))
        val r = port.readSome(4, 600)
        return when (r.size) {
            2 -> ((r[0].toInt() and 0xFF) shl 8) or (r[1].toInt() and 0xFF)
            4 -> {
                val got = ((r[0].toInt() and 0xFF) shl 24) or ((r[1].toInt() and 0xFF) shl 16) or
                        ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
                if (got != v) log("[PRE] 回显差异 发=0x%X 收=0x%X（继续）".format(v, got))
                readU16()
            }
            else -> { log("[PRE] 长度应答 ${r.size}B: ${r.joinToString("") { "%02X".format(it) }}"); null }
        }
    }

    private fun echo4(v: Int): Boolean = try {
        port.write(be32(v))
        val r = port.readExact(4)
        val got = ((r[0].toInt() and 0xFF) shl 24) or ((r[1].toInt() and 0xFF) shl 16) or
                ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
        if (got != v) log("[PRE] 回显差异 发=0x%X 收=0x%X（继续）".format(v, got))
        true
    } catch (e: Exception) { Log.e(TAG, "echo4 失败: ${e.message}"); false }

    fun sizeOf(file: ByteArray): Int? =
        if (file.size < 0x24) null else le32At(file, 0x20)

    fun loadAddrOf(file: ByteArray): Int? =
        if (file.size < 0x34) null else le32At(file, 0x1C) + le32At(file, 0x30)

    /** 关看门狗（可选，SPFT 在发 preloader 前做） */
    fun wdtOff(): Boolean {
        if (port.connectionType != ConnectionType.BROM) { log("[PRE] PL 模式跳过 0xD4（BROM 专属）"); return false }
        if (!echo1(CMD_WDT.toByte())) { log("[PRE] 0xD4 无回显，跳过关狗"); return false }
        if (!echo4(0x10007000)) return false
        if (!echo4(1)) return false
        val s1 = readU16() ?: return false
        if (s1 >= 0x1000) { log("[PRE] 关狗状态 0x%04X".format(s1)); return false }
        if (!echo4(0x22000064)) return false
        readU16()
        log("[PRE] 看门狗已关")
        return true
    }

    fun sendPreloader(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: run { log("[PRE] 头部长度字段缺失"); return false }
            if (len <= FIRST_PACKET || len > file.size) { log("[PRE] 头部长度异常 0x%X".format(len)); return false }
            if (!file.copyOfRange(0, 4).contentEquals(byteArrayOf(0x4D, 0x4D, 0x4D, 0x01))) {
                log("[PRE] 头部 magic 不是 MMM\\x01"); return false
            }
            log("[PRE] 镜像长度=0x%X (%d) 装载地址=0x%08X".format(len, len, loadAddrOf(file) ?: 0))

            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE] 0xF1 无回显（该 BROM 可能不支持）"); return false }
            log("[PRE] 0xF1 回显 OK")

            var st = sendU32Adaptive(FIRST_PACKET) ?: run { log("[PRE] 首包长度无应答"); return false }
            log("[PRE] 首包长度状态: 0x%04X".format(st))
            if (st >= 0x1000) { log("[PRE] 首包长度被拒"); return false }

            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1)                      // 512 字节，不拼校验
            val ck1 = readU16() ?: run { log("[PRE] 首包校验超时"); return false }
            val s1 = readU16() ?: run { log("[PRE] 首包状态超时"); return false }
            log("[PRE] 首包: 校验 收=0x%04X 算=0x%04X, 状态=0x%04X".format(ck1, checksum(p1), s1))
            if (s1 >= 0x1000) return false

            st = sendU32Adaptive(len) ?: run { log("[PRE] 总长无应答"); return false }
            log("[PRE] 总长=0x%X 状态=0x%04X".format(len, st))
            if (st >= 0x1000) return false

            var off = FIRST_PACKET
            while (off < len) {
                val n = minOf(CHUNK2, len - off)
                port.write(file, off, n)
                off += n
            }
            log("[PRE] 次包已写完 0x%X 字节，等校验".format(len - FIRST_PACKET))

            val ck2 = readU16() ?: run { log("[PRE] 次包校验超时"); return false }
            log("[PRE] 次包校验 收=0x%04X 算=0x%04X".format(ck2, checksum(file, FIRST_PACKET, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE] 尾状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE] preloader 上传完成 ✓")
            return true
        } catch (e: Exception) {
            log("[PRE] 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** 不等待长度应答，直接发数据（H2 假设） */
    fun sendPreloaderNoWait(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: run { log("[PRE2] 头部长度缺失"); return false }
            if (len <= FIRST_PACKET || len > file.size) { log("[PRE2] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE2] 0xF1 无回显"); return false }
            log("[PRE2] 0xF1 回显 OK，长度=0x%X".format(len))

            port.write(be32(FIRST_PACKET))          // 不读应答
            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1)
            val ck1 = readU16() ?: run { log("[PRE2] 首包无校验应答"); return false }
            val s1 = readU16() ?: run { log("[PRE2] 首包无状态"); return false }
            log("[PRE2] 首包 校验 收=0x%04X 算=0x%04X 状态=0x%04X".format(ck1, checksum(p1), s1))
            if (s1 >= 0x1000) return false

            port.write(be32(len))                   // 不读应答
            var off = FIRST_PACKET
            while (off < len) {
                val n = minOf(CHUNK2, len - off)
                port.write(file, off, n)
                off += n
            }
            val ck2 = readU16() ?: run { log("[PRE2] 次包无校验应答"); return false }
            log("[PRE2] 次包 校验 收=0x%04X 算=0x%04X".format(ck2, checksum(file, FIRST_PACKET, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE2] 尾状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE2] preloader 上传完成 ✓")
            return true
        } catch (e: Exception) {
            log("[PRE2] 异常: ${e.message}"); return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** 参数化：firstLen 为首包长度字段，echoWait 为回显等待 */
    fun sendPreloaderStd(file: ByteArray, firstLen: Int, echoWait: Long): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE4] 头部长度缺失"); false }
            if (len <= FIRST_PACKET || len > file.size) { log("[PRE4] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE4] 0xF1 无回显"); return false }
            log("[PRE4] 0xF1 回显 OK，首包长度=0x%X 总长=0x%X".format(firstLen, len))

            port.write(be32(firstLen))
            val echo = port.readSome(4, echoWait)
            log("[PRE4] 回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")

            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1)
            val ck1 = readU16() ?: run { log("[PRE4] 首包校验超时"); return false }
            val s1 = readU16() ?: run { log("[PRE4] 首包状态超时"); return false }
            log("[PRE4] 首包 校验 收=0x%04X 算=0x%04X 状态=0x%04X".format(ck1, checksum(p1), s1))
            if (s1 >= 0x1000) return false

            port.write(be32(len))
            val echo2 = port.readSome(4, echoWait)
            log("[PRE4] 总长回显 ${echo2.size}B")
            var off = FIRST_PACKET
            while (off < len) { val n = minOf(CHUNK2, len - off); port.write(file, off, n); off += n }
            val ck2 = readU16() ?: run { log("[PRE4] 次包校验超时"); return false }
            log("[PRE4] 次包 校验 收=0x%04X 算=0x%04X".format(ck2, checksum(file, FIRST_PACKET, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE4] 尾状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE4] preloader 上传完成 ✓")
            return true
        } catch (e: Exception) {
            log("[PRE4] 异常: ${e.message}"); return false
        } finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 先写长度、再写数据，然后才读 4B 回显 + 校验 + 状态（回显滞后型） */
    fun sendPreloaderEchoAfterData(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE3] 头部长度缺失"); false }
            if (len <= FIRST_PACKET || len > file.size) { log("[PRE3] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE3] 0xF1 无回显"); return false }
            log("[PRE3] 0xF1 回显 OK，长度=0x%X".format(len))

            port.write(be32(FIRST_PACKET))
            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1)
            log("[PRE3] 长度+首包已写，等回显")

            val echo = port.readSome(4, 1500)
            log("[PRE3] 回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            val ck1 = readU16() ?: run { log("[PRE3] 首包校验超时"); return false }
            val s1 = readU16() ?: run { log("[PRE3] 首包状态超时"); return false }
            log("[PRE3] 首包 校验 收=0x%04X 算=0x%04X 状态=0x%04X".format(ck1, checksum(p1), s1))
            if (s1 >= 0x1000) return false

            port.write(be32(len))
            var off = FIRST_PACKET
            while (off < len) { val n = minOf(CHUNK2, len - off); port.write(file, off, n); off += n }
            val echo2 = port.readSome(4, 1500)
            log("[PRE3] 次包回显 ${echo2.size}B: ${echo2.joinToString("") { "%02X".format(it) }}")
            val ck2 = readU16() ?: run { log("[PRE3] 次包校验超时"); return false }
            log("[PRE3] 次包 校验 收=0x%04X 算=0x%04X".format(ck2, checksum(file, FIRST_PACKET, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE3] 尾状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE3] preloader 上传完成 ✓")
            return true
        } catch (e: Exception) {
            log("[PRE3] 异常: ${e.message}"); return false
        } finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** E3：长度字段直接给总长，发完全部再结算 */
    fun sendPreloaderTotalFirst(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE6] 长度缺失"); false }
            if (len <= 0 || len > file.size) { log("[PRE6] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE6] 0xF1 无回显"); return false }
            log("[PRE6] 0xF1 OK，总长=0x%X".format(len))
            port.write(be32(len))
            var off = 0
            while (off < len) { val n = minOf(CHUNK2, len - off); port.write(file, off, n); off += n }
            log("[PRE6] 全部写入，等回显")
            val echo = port.readSome(4, 2000)
            log("[PRE6] 回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            val ck = readU16() ?: run { log("[PRE6] 校验超时"); return false }
            log("[PRE6] 校验 收=0x%04X 算=0x%04X".format(ck, checksum(file, 0, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE6] 状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE6] 完成 ✓"); return true
        } catch (e: Exception) { log("[PRE6] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** E2：发任意长度值后看回显是否跟随 */
    fun probeLenEcho(lenValue: Int, sendData: Boolean, data: ByteArray?): Int? {
        port.setTimeout(5000)
        try {
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PLEN] 0xF1 无回显"); return null }
            log("[PLEN] 0xF1 OK，发送长度=0x%X".format(lenValue))
            port.write(be32(lenValue))
            if (sendData && data != null) { port.write(data); log("[PLEN] 已写 ${data.size} 字节") }
            val r = port.readSome(4, 2000)
            log("[PLEN] 回显 ${r.size}B: ${r.joinToString("") { "%02X".format(it) }}")
            return if (r.size == 4) ((r[0].toInt() and 0xFF) shl 24) or ((r[1].toInt() and 0xFF) shl 16) or
                    ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF) else -1
        } catch (e: Exception) { log("[PLEN] 异常: ${e.message}"); return null }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 回显先行：0xF1 → 写长度 → 读回显 → 发全部数据 → 校验+5状态 */
    fun sendPreloaderEchoFirst(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE7] 长度缺失"); false }
            if (len <= 0 || len > file.size) { log("[PRE7] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE7] 0xF1 无回显"); return false }
            log("[PRE7] 0xF1 OK，总长=0x%X".format(len))

            port.write(be32(len))
            val echo = port.readSome(4, 3000)
            log("[PRE7] 回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            if (echo.size != 4) { log("[PRE7] 回显不足，设备可能在等数据"); }

            var off = 0
            while (off < len) {
                val n = minOf(CHUNK2, len - off)
                port.write(file, off, n)
                off += n
            }
            log("[PRE7] 数据写完 0x%X 字节，等校验".format(len))
            val ck = readU16() ?: run { log("[PRE7] 校验超时"); return false }
            log("[PRE7] 校验 收=0x%04X 算=0x%04X".format(ck, checksum(file, 0, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE7] 状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE7] 完成 ✓"); return true
        } catch (e: Exception) { log("[PRE7] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 回显后发数据，每 0x2000 插 ZLP（与 DA 上传一致） */
    fun sendPreloaderWithZlp(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE8] 长度缺失"); false }
            if (len <= 0 || len > file.size) { log("[PRE8] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE8] 0xF1 无回显"); return false }
            log("[PRE8] 0xF1 OK，总长=0x%X".format(len))
            port.write(be32(len))
            val echo = port.readSome(4, 3000)
            log("[PRE8] 回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")

            var off = 0
            while (off < len) {
                val n = minOf(0x200, len - off)
                port.write(file, off, n)
                off += n
                if (off % 0x2000 == 0) port.writeZlp()
            }
            port.writeZlp()
            log("[PRE8] 数据+ZLP 写完 0x%X 字节，等校验".format(len))
            val ck = readU16() ?: run { log("[PRE8] 校验超时"); return false }
            log("[PRE8] 校验 收=0x%04X 算=0x%04X".format(ck, checksum(file, 0, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE8] 状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE8] 完成 ✓"); return true
        } catch (e: Exception) { log("[PRE8] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** SPFT 原序：0x200→回显→首包→校验/状态→总长→回显→剩余→校验/5状态 */
    fun sendPreloaderSpft(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE10] 长度缺失"); false }
            if (len <= FIRST_PACKET || len > file.size) { log("[PRE10] 长度异常"); return false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE10] 0xF1 无回显"); return false }

            port.write(be32(FIRST_PACKET))
            val e1 = port.readSome(4, 3000)
            log("[PRE10] 首包长度回显 ${e1.size}B: ${e1.joinToString("") { "%02X".format(it) }}")

            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1)
            val c1 = readU16() ?: run { log("[PRE10] 首包校验超时"); return false }
            val s1 = readU16() ?: run { log("[PRE10] 首包状态超时"); return false }
            log("[PRE10] 首包 校验 收=0x%04X 算=0x%04X 状态=0x%04X".format(c1, checksum(p1), s1))
            if (s1 >= 0x1000) return false

            port.write(be32(len))
            val e2 = port.readSome(4, 3000)
            log("[PRE10] 总长回显 ${e2.size}B")

            var off = FIRST_PACKET
            while (off < len) { val n = minOf(CHUNK2, len - off); port.write(file, off, n); off += n }
            val c2 = readU16() ?: run { log("[PRE10] 次包校验超时"); return false }
            log("[PRE10] 次包 校验 收=0x%04X 算=0x%04X".format(c2, checksum(file, FIRST_PACKET, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE10] 状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE10] 完成 ✓"); return true
        } catch (e: Exception) { log("[PRE10] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 首包发完先把回显数据排空，再读校验/状态 */
    fun sendPreloaderDrainEcho(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE11] 长度缺失"); false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE11] 0xF1 无回显"); return false }
            port.write(be32(FIRST_PACKET))
            val e1 = port.readSome(4, 3000)
            log("[PRE11] 长度回显 ${e1.size}B: ${e1.joinToString("") { "%02X".format(it) }}")

            val p1 = file.copyOfRange(0, FIRST_PACKET)
            port.write(p1)
            var drained = 0
            var guard = 0
            while (drained < FIRST_PACKET && guard < 8) {
                val chunk = port.readSome(minOf(0x200, FIRST_PACKET - drained), 800)
                if (chunk.isEmpty()) break
                drained += chunk.size
                log("[PRE11] 排空 $drained/${FIRST_PACKET} 字节")
                guard++
            }
            val c1 = readU16() ?: run { log("[PRE11] 首包校验超时"); return false }
            val s1 = readU16() ?: run { log("[PRE11] 首包状态超时"); return false }
            log("[PRE11] 首包 校验 收=0x%04X 算=0x%04X 状态=0x%04X".format(c1, checksum(p1), s1))
            if (s1 >= 0x1000) return false

            port.write(be32(len))
            val e2 = port.readSome(4, 2000)
            log("[PRE11] 总长回显 ${e2.size}B: ${e2.joinToString("") { "%02X".format(it) }}")

            var off = FIRST_PACKET
            while (off < len) { val n = minOf(CHUNK2, len - off); port.write(file, off, n); off += n }
            // 次包也可能回显，排空
            var d2 = 0; var g2 = 0
            while (d2 < 0x1000 && g2 < 8) {
                val c = port.readSome(0x400, 600)
                if (c.isEmpty()) break
                d2 += c.size; g2++
            }
            val c2 = readU16() ?: run { log("[PRE11] 次包校验超时"); return false }
            log("[PRE11] 次包 校验 收=0x%04X 算=0x%04X".format(c2, checksum(file, FIRST_PACKET, len)))
            repeat(5) { i ->
                val s = readU16()
                log("[PRE11] 状态[$i]=${s?.let { "0x%04X".format(it) } ?: "超时"}")
                if (s == null || s >= 0x1000) return false
            }
            log("[PRE11] 完成 ✓"); return true
        } catch (e: Exception) { log("[PRE11] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /**
     * 斜坡实验：F1 → 0x200 → ramp512 → 排空到静默 → 0xFD 探活
     * 一次判定：回环 or 校验 or 固定状态
     */
    fun rampProbe(): Boolean {
        port.setTimeout(5000)
        try {
            val ramp = ByteArray(FIRST_PACKET) { (it and 0xFF).toByte() }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[RAMP] 0xF1 无回显"); return false }
            port.write(be32(FIRST_PACKET))
            val e = port.readSome(4, 2000)
            log("[RAMP] 长度回显 ${e.size}B: ${e.joinToString("") { "%02X".format(it) }}")

            port.write(ramp)
            log("[RAMP] 已发斜坡 512 字节，开始排空到静默")

            val all = java.io.ByteArrayOutputStream()
            var reads = 0
            while (reads < 12) {
                val c = port.readSome(0x200, 500)
                if (c.isEmpty()) break
                all.write(c)
                log("[RAMP] 读 ${c.size}B: ${c.take(16).joinToString("") { "%02X".format(it) }}${if (c.size > 16) "..." else ""}")
                reads++
                if (all.size() >= 2048) break
            }
            val total = all.toByteArray()
            log("[RAMP] 排空合计 ${total.size} 字节")
            val ref = checksum(ramp)
            log("[RAMP] 斜坡 xor16=0x%04X".format(ref))
            if (total.size > FIRST_PACKET) {
                val trailer = total.copyOfRange(FIRST_PACKET, total.size)
                log("[RAMP] trailer ${trailer.size}B: ${trailer.take(16).joinToString("") { "%02X".format(it) }}")
                log("[RAMP] → 有 trailer：检查它是否随 payload 变化")
            } else if (total.size == FIRST_PACKET) {
                log("[RAMP] → 恰好 512 字节回显，无 trailer（纯回环）")
            } else {
                log("[RAMP] → 回显不完整 ${total.size}/512")
            }

            // 探活：0xFD 读芯片码
            log("[RAMP] 发送 0xFD 探活")
            port.write(byteArrayOf(0xFD.toByte()))
            val hw = port.readSome(4, 1500)
            log("[RAMP] 0xFD 应答 ${hw.size}B: ${hw.joinToString("") { "%02X".format(it) }}")
            if (hw.size == 4) {
                val code = ((hw[0].toInt() and 0xFF) shl 24) or ((hw[1].toInt() and 0xFF) shl 16) or
                        ((hw[2].toInt() and 0xFF) shl 8) or (hw[3].toInt() and 0xFF)
                log("[RAMP] 芯片码 0x%04X → BROM 已回到命令循环".format(code ushr 16))
            } else {
                log("[RAMP] 0xFD 无应答 → BROM 仍卡在接收态")
            }
            return total.size >= FIRST_PACKET
        } catch (ex: Exception) {
            log("[RAMP] 异常: ${ex.message}"); return false
        } finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /**
     * 回显型流程：每写一段就把回显排空，最后 0xD6 跳转
     * （ramp 实验证实：发 512 字节会被回显 544 字节，且 BROM 仍能响应 0xFD）
     */
    fun sendPreloaderEchoDrain(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE13] 长度缺失"); false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE13] 0xF1 无回显"); return false }
            log("[PRE13] 0xF1 OK，总长=0x%X".format(len))

            port.write(be32(FIRST_PACKET))
            val e1 = port.readSome(4, 2000)
            log("[PRE13] 首包长度回显 ${e1.size}B: ${e1.joinToString("") { "%02X".format(it) }}")

            port.write(file.copyOfRange(0, FIRST_PACKET))
            var d1 = drainToSilence(4096)
            log("[PRE13] 首包回显排空 $d1 字节")

            port.write(be32(len))
            val e2 = port.readSome(4, 2000)
            log("[PRE13] 总长回显 ${e2.size}B: ${e2.joinToString("") { "%02X".format(it) }}")

            var off = FIRST_PACKET
            while (off < len) {
                val n = minOf(CHUNK2, len - off)
                port.write(file, off, n)
                off += n
                val d = drainToSilence(0x20000)
                if (d > 0) log("[PRE13] 进度 $off/$len 回显 $d")
            }
            log("[PRE13] 全部写完，最后排空")
            val rest = drainToSilence(0x20000)
            log("[PRE13] 尾部回显 $rest 字节")
            return true
        } catch (e: Exception) { log("[PRE13] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 一直读到连续 500ms 无数据为止，返回总字节数 */
    private fun drainToSilence(cap: Int): Int {
        var total = 0
        var idle = 0
        while (total < cap && idle < 2) {
            val c = port.readSome(0x400, 500)
            if (c.isEmpty()) idle++ else { idle = 0; total += c.size }
        }
        return total
    }

    /** 每写 512 字节就排空一次回显（设备逐包回显，不排空会撑爆 IN 端点） */
    fun sendPreloaderPerPacket(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE14] 长度缺失"); false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE14] 0xF1 无回显"); return false }
            port.write(be32(FIRST_PACKET))
            val e1 = port.readSome(4, 2000)
            log("[PRE14] 长度回显 ${e1.size}B")

            var off = 0
            var packets = 0
            while (off < FIRST_PACKET) {
                val n = minOf(0x200, FIRST_PACKET - off)
                port.write(file, off, n); off += n; packets++
                val d = drainToSilence(4096)
                if (packets <= 2) log("[PRE14] 首包第${packets}块 回显 $d")
            }
            log("[PRE14] 首包完成，回显合计已排空")

            port.write(be32(len))
            val e2 = port.readSome(4, 2000)
            log("[PRE14] 总长回显 ${e2.size}B: ${e2.joinToString("") { "%02X".format(it) }}")

            var lastLog = 0
            while (off < len) {
                val n = minOf(0x200, len - off)
                port.write(file, off, n); off += n
                drainToSilence(2048)
                if (off - lastLog >= 0x10000) { lastLog = off; log("[PRE14] 进度 $off/$len") }
            }
            drainToSilence(8192)
            log("[PRE14] 全部写完 $len 字节")
            return true
        } catch (e: Exception) { log("[PRE14] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 逐包排空并校验回显长度，返回 false 表示错位 */
    fun sendPreloaderStrict(file: ByteArray): Boolean {
        port.setTimeout(5000)
        try {
            val len = sizeOf(file) ?: return run { log("[PRE15] 长度缺失"); false }
            if (!echo1(CMD_SEND_PRELOADER.toByte())) { log("[PRE15] 0xF1 无回显"); return false }
            port.write(be32(FIRST_PACKET))
            val e1 = port.readSome(4, 2000)
            log("[PRE15] 长度回显 ${e1.size}B: ${e1.joinToString("") { "%02X".format(it) }}")

            var off = 0
            var anomalies = 0
            while (off < len) {
                val n = minOf(0x200, len - off)
                port.write(file, off, n)
                off += n
                val d = drainCount(0x2000)
                if (d != n && d != n + 32) {
                    anomalies++
                    if (anomalies <= 5) log("[PRE15] 包@0x%X 回显 %d 字节（期望 %d 或 %d）".format(off, d, n, n + 32))
                }
                if (off == FIRST_PACKET) log("[PRE15] 首包完成（异常 $anomalies 次）")
                if (off % 0x10000 < 0x200 && off > 0x200) log("[PRE15] 进度 $off/$len")
            }
            val tail = drainCount(0x8000)
            log("[PRE15] 写完 $len 字节，异常 $anomalies 次，尾部回显 $tail")
            return anomalies == 0
        } catch (e: Exception) { log("[PRE15] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 排空并返回字节数 */
    private fun drainCount(cap: Int): Int {
        var total = 0; var idle = 0
        while (total < cap && idle < 1) {
            val c = port.readSome(0x400, 400)
            if (c.isEmpty()) idle++ else { idle = 0; total += c.size }
        }
        return total
    }

    /**
     * 用 0xD7 发 preloader 正文（去掉 0xF0 容器头），再 0xD5 跳转
     * 依据：agent 从 SPFT 反汇编给出 —— addr=0x201000, len=0x6291C-0xF0, sig=0x100
     */
    fun sendPreloaderViaD7(file: ByteArray, addr: Int = 0x00201000): Boolean {
        port.setTimeout(5000)
        try {
            val total = sizeOf(file) ?: return run { log("[PRE16] 长度缺失"); false }
            val body = file.copyOfRange(0xF0, total)
            log("[PRE16] 正文 %d 字节（去头 0xF0），目标 0x%08X".format(body.size, addr))

            port.write(byteArrayOf(0xD7.toByte()))
            if ((port.readByteOrNull()?.toInt() ?: 0) and 0xFF != 0xD7) { log("[PRE16] 0xD7 无回显"); return false }
            fun be(v: Int) = byteArrayOf(((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
                ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
            port.write(be(addr) + be(body.size) + be(0x100))
            val echo = port.readSome(8, 2000)
            log("[PRE16] 参数回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            if (echo.size < 8) { log("[PRE16] 参数回显不足"); return false }

            val st = readU16() ?: run { log("[PRE16] 状态超时"); return false }
            log("[PRE16] 状态 0x%04X".format(st))
            if (st >= 0x1000) { log("[PRE16] 被拒 0x%04X".format(st)); return false }

            var off = 0
            while (off < body.size) {
                val n = minOf(0x4000, body.size - off)
                port.write(body, off, n)
                off += n
                if (off % 0x2000 < n) port.writeZlp()
            }
            port.writeZlp()
            Thread.sleep(120)
            val ck = readU16() ?: run { log("[PRE16] 校验超时"); return false }
            val st2 = readU16() ?: run { log("[PRE16] 末尾状态超时"); return false }
            log("[PRE16] 校验 0x%04X 状态 0x%04X".format(ck, st2))
            if (st2 >= 0x1000) return false

            log("[PRE16] 发送 0xD5 跳转")
            port.write(byteArrayOf(0xD5.toByte()))
            if ((port.readByteOrNull()?.toInt() ?: 0) and 0xFF != 0xD5) { log("[PRE16] 0xD5 无回显"); return false }
            port.write(be(addr))
            val rb = port.readSome(4, 2000)
            log("[PRE16] 跳转回读 ${rb.size}B: ${rb.joinToString("") { "%02X".format(it) }}")
            return rb.size == 4
        } catch (e: Exception) { log("[PRE16] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 同 pre16，但每个 512 字节包后都补 ZLP（避免 OUT 缓冲停摆） */
    fun sendPreloaderViaD7Zlp(file: ByteArray, addr: Int = 0x00201000): Boolean {
        port.setTimeout(5000)
        try {
            val total = sizeOf(file) ?: return run { log("[PRE17] 长度缺失"); false }
            val body = file.copyOfRange(0xF0, total)
            log("[PRE17] 正文 %d 字节，目标 0x%08X（每包 ZLP）".format(body.size, addr))

            port.write(byteArrayOf(0xD7.toByte()))
            if ((port.readByteOrNull()?.toInt() ?: 0) and 0xFF != 0xD7) { log("[PRE17] 0xD7 无回显"); return false }
            fun be(v: Int) = byteArrayOf(((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
                ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
            port.write(be(addr) + be(body.size) + be(0x100))
            val echo = port.readSome(8, 2000)
            log("[PRE17] 参数回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            if (echo.size < 8) return false
            val st = readU16() ?: return run { log("[PRE17] 状态超时"); false }
            log("[PRE17] 状态 0x%04X".format(st))
            if (st >= 0x1000) return false

            var off = 0
            while (off < body.size) {
                val n = minOf(0x200, body.size - off)
                port.write(body, off, n)
                off += n
                val z = port.writeZlp()
                if (z < 0 && off < 0x4000) log("[PRE17] ZLP 失败 @$off r=$z")
                if (off % 0x10000 < 0x200) log("[PRE17] 进度 $off/${body.size}")
            }
            Thread.sleep(120)
            val ck = readU16() ?: run { log("[PRE17] 校验超时"); return false }
            val st2 = readU16() ?: run { log("[PRE17] 末尾状态超时"); return false }
            log("[PRE17] 校验 0x%04X 状态 0x%04X".format(ck, st2))
            if (st2 >= 0x1000) return false

            port.write(byteArrayOf(0xD5.toByte()))
            if ((port.readByteOrNull()?.toInt() ?: 0) and 0xFF != 0xD5) return run { log("[PRE17] 0xD5 无回显"); false }
            port.write(be(addr))
            val rb = port.readSome(4, 2000)
            log("[PRE17] 跳转回读 ${rb.size}B: ${rb.joinToString("") { "%02X".format(it) }}")
            return rb.size == 4
        } catch (e: Exception) { log("[PRE17] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 同 pre16，但每包后尝试读回显（若设备在回显，IN 满了就会让 OUT 停摆） */
    fun sendPreloaderViaD7Echo(file: ByteArray, addr: Int = 0x00201000): Boolean {
        port.setTimeout(5000)
        try {
            val total = sizeOf(file) ?: return run { log("[PRE18] 长度缺失"); false }
            val body = file.copyOfRange(0xF0, total)
            log("[PRE18] 正文 %d 字节，目标 0x%08X（每包后读回显）".format(body.size, addr))
            port.write(byteArrayOf(0xD7.toByte()))
            if ((port.readByteOrNull()?.toInt() ?: 0) and 0xFF != 0xD7) return run { log("[PRE18] 0xD7 无回显"); false }
            fun be(v: Int) = byteArrayOf(((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
                ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
            port.write(be(addr) + be(body.size) + be(0x100))
            val echo = port.readSome(8, 2000)
            log("[PRE18] 参数回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            if (echo.size < 8) return false
            val st = readU16() ?: return run { log("[PRE18] 状态超时"); false }
            log("[PRE18] 状态 0x%04X".format(st))
            if (st >= 0x1000) return false

            var off = 0
            var echoTotal = 0
            while (off < body.size) {
                val n = minOf(0x200, body.size - off)
                port.write(body, off, n)
                off += n
                val e = port.readSome(0x200, 250)
                if (e.isNotEmpty()) {
                    echoTotal += e.size
                    if (echoTotal <= 2048) log("[PRE18] 回显 ${e.size}B: ${e.joinToString("") { "%02X".format(it) }.take(32)}")
                }
                if (off % 0x10000 < 0x200) log("[PRE18] 进度 $off/${body.size} 回显累计 $echoTotal")
            }
            log("[PRE18] 数据写完，回显累计 $echoTotal")
            Thread.sleep(120)
            val ck = readU16() ?: run { log("[PRE18] 校验超时"); return false }
            val st2 = readU16() ?: run { log("[PRE18] 末尾状态超时"); return false }
            log("[PRE18] 校验 0x%04X 状态 0x%04X".format(ck, st2))
            if (st2 >= 0x1000) return false
            port.write(byteArrayOf(0xD5.toByte()))
            if ((port.readByteOrNull()?.toInt() ?: 0) and 0xFF != 0xD5) return run { log("[PRE18] 0xD5 无回显"); false }
            port.write(be(addr))
            val rb = port.readSome(4, 2000)
            log("[PRE18] 跳转回读 ${rb.size}B: ${rb.joinToString("") { "%02X".format(it) }}")
            return rb.size == 4
        } catch (e: Exception) { log("[PRE18] 异常: ${e.message}"); return false }
        finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** 0xD6：读 2×u16，只判第二个 */
    fun jump(): Boolean {
        port.setTimeout(5000)
        try {
            if (!echo1(CMD_JUMP_PRELOADER.toByte())) { log("[PRE] 0xD6 无回显"); return false }
            val a = readU16()
            val b = readU16()
            log("[PRE] 0xD6 状态: ${a?.let { "0x%04X".format(it) } ?: "超时"} / ${b?.let { "0x%04X".format(it) } ?: "超时"}")
            return b != null && b < 0x1000
        } catch (e: Exception) {
            log("[PRE] 跳转异常: ${e.message}"); return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }
}
