// ============================================================
// DaLoader.kt — SEND_DA / JUMP_DA（单一路径，u16 大端状态）
// 依据：mtkclient mtk_preloader.py、mtk_uartboot bootrom.rs、
//       bypass_utility device.py（状态与校验均为 u16 大端）
// 实测本机：参数回显 8 字节（addr+len），不回显 siglen；随后 2 字节状态
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaLoader"

class DaLoader(private val port: AndroidUsbPort) {

    companion object {
        /** UI 日志回调（由 MainActivity 设置） */
        var uiLog: ((String) -> Unit)? = null
        /** 设备 checksum 只算正文时自动记住 */
        @Volatile var bodyOnlyChecksum = false
        private fun log(msg: String) {
            Log.i(TAG, msg)
            runCatching { uiLog?.invoke(msg) }
        }
        const val CMD_SEND_DA = 0xD7
        const val CMD_JUMP_DA = 0xD5
        const val STATUS_SLA_REQUIRED = 0x1D0D
        const val STATUS_SEC_AUTH_FAIL = 0x7024
        const val CHUNK = 0x200      // 与 mtkclient 对齐：512 字节/包
        const val ZLP_EVERY = 0x2000
    }

    private fun ByteArray.toHex(max: Int = 16): String =
        take(max).joinToString("") { "%02X".format(it) }

    private fun errText(code: Int): String = when (code) {
        STATUS_SLA_REQUIRED -> "需要 SLA 授权"
        STATUS_SEC_AUTH_FAIL -> "DA 签名校验失败"
        0x7024 -> "SEC_AUTH_FAIL"
        else -> "未知错误码"
    }

    private fun be32At(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off+1].toInt() and 0xFF) shl 16) or
        ((b[off+2].toInt() and 0xFF) shl 8) or (b[off+3].toInt() and 0xFF)

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte())

    /** auth 后被 BROM 要求做 SLA（Xiaomi flash.dll 顺序：auth → 0xE3 挑战 → 签名 → 才允许 SEND_DA） */
    fun slaAfterAuth(): Boolean = handleBromSla()

    /** 等满 n 字节或超时，返回实际收到的（不抛异常） */
    private fun readByteArrayTimeout(n: Int, totalMs: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val end = System.currentTimeMillis() + totalMs
        while (out.size() < n && System.currentTimeMillis() < end) {
            try {
                val c = port.readSome(minOf(64, n - out.size()), 250)
                if (c.isNotEmpty()) out.write(c)
            } catch (_: Exception) {}
        }
        return out.toByteArray()
    }

    /** BROM SLA 挑战（对照 mtkclient mtk_preloader.py handle_sla isbrom=True） */
    private fun handleBromSla(): Boolean {
        for ((idx, key) in SlaKeys.BROM.withIndex()) {
            try {
                port.write(byteArrayOf(0xE3.toByte()))
                val e = port.readExact(1)
                val ev = e[0].toInt() and 0xFF
                if (ev != 0xE3) { log("[SLA] 0xE3 回显不符 0x%02X".format(ev)); return false }
                val st = readU16Be() ?: run { log("[SLA] 读状态失败"); return false }
                if (st == 0x7017) { log("[SLA] 状态 0x7017 → 视为通过"); return true }
                if (st > 0xFF) { log("[SLA] 状态错误 0x%04X".format(st)); return false }
                val clen = readU32Be() ?: run { log("[SLA] 读 challenge 长度失败"); return false }
                if (clen <= 0 || clen > 0x10000) { log("[SLA] challenge 长度异常 $clen"); return false }
                log("[SLA] key#$idx challenge 长度 $clen")
                val chal = readByteArrayTimeout(clen, 6000)
                if (chal.size < clen) {
                    log("[SLA] challenge 只收到 ${chal.size}/$clen B: " + chal.take(64).joinToString("") { "%02X".format(it) })
                    return false
                }
                log("[SLA] challenge ${chal.size}B: " + chal.take(32).joinToString("") { "%02X".format(it) } + "...")
                val resp = SlaKeys.bromChallenge(chal, key)
                if (resp.isEmpty()) { log("[SLA] key#$idx 计算失败"); return false }
                log("[SLA] key#$idx 响应 ${resp.size}B")
                port.write(le32(resp.size))
                val rlen = readU32Be() ?: run { log("[SLA] 读 rlen 失败"); return false }
                if (rlen != resp.size) { log("[SLA] rlen 不符 $rlen != ${resp.size}"); return false }
                val st2 = readU16Be() ?: run { log("[SLA] 读状态2失败"); return false }
                if (st2 > 0xFF) { log("[SLA] 响应前状态 0x%04X".format(st2)); return false }
                port.write(resp)
                val st3 = readU32Be() ?: run { log("[SLA] 读结果失败"); return false }
                if (st3 < 0xFF) { log("[SLA] ✓ 挑战通过 (key#$idx)"); return true }
                log("[SLA] key#$idx 被拒 (0x%X)，换下一个".format(st3))
            } catch (ex: Exception) {
                log("[SLA] 异常: ${ex::class.java.simpleName}: ${ex.message}")
                return false
            }
        }
        log("[SLA] 所有 key 都失败")
        return false
    }

    private fun be32(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    // 读 u16 大端（状态/校验）
    private fun readU16Be(): Int? {
        val b = try { port.readExact(2) } catch (e: Exception) {
            Log.e(TAG, "读 u16 失败: ${e.message}"); return null
        }
        return ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
    }

    // 读 u32 大端（地址回读）
    private fun readU32Be(): Int? {
        val b = try { port.readExact(4) } catch (e: Exception) { return null }
        return ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
               ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
    }

    /** 写数据并逐字节读回校验 */
    private fun echo(data: ByteArray): Boolean {
        return try {
            port.write(data)
            val back = ByteArray(data.size)
            var got = 0
            var skip = 0
            while (got < data.size) {
                val b = port.readByteOrNull() ?: break
                val v = b.toInt() and 0xFF
                // Preloader/V6 可能回 0xDC（未接受状态字节），跳过并重读
                if (v == 0xDC && skip < 8) { skip++; log("[DA] 跳过 0xDC（第 $skip 次）"); continue }
                back[got++] = b
            }
            if (got != data.size) {
                log("[DA] echo 只收到 $got/${data.size}: ${back.copyOf(got).toHex()}")
                return false
            }
            val ok = back.contentEquals(data)
            if (!ok) log("[DA] echo 不匹配 发=${data.toHex()} 收=${back.toHex()}")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "echo 异常: ${e.message}")
            false
        }
    }

    /** checksum 覆盖整段（正文+签名），与 mtkclient prepare_data 一致 */
    private fun prepareData(da: ByteArray, sigLen: Int): Pair<ByteArray, Int> {
        if (bodyOnlyChecksum && sigLen in 1 until da.size) {
            var body = da.copyOfRange(0, da.size - sigLen)
            if (body.size % 2 != 0) body += ByteArray(1)
            var c = 0; var i = 0
            while (i + 1 < body.size) {
                c = c xor ((body[i].toInt() and 0xFF) or ((body[i + 1].toInt() and 0xFF) shl 8)); i += 2
            }
            return Pair(da.copyOf(da.size).let { if (it.size % 2 != 0) it + ByteArray(1) else it }, c and 0xFFFF)
        }
        var data = da.copyOf(da.size)
        if (data.size % 2 != 0) data += ByteArray(1)
        var chk = 0
        var i = 0
        while (i + 1 < data.size) {
            chk = chk xor ((data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8))
            i += 2
        }
        return Pair(data, chk and 0xFFFF)
    }

    /**
     * SEND_DA（唯一路径，失败即返回，不再换模式重试）
     */
    fun sendDa(da: ByteArray, addr: Int, sigLen: Int): Boolean {
        port.setTimeout(5000)
        try {
            port.resetRx("sendDa 入口")
            val (data, chk) = prepareData(da, sigLen)
            log("[DA] SEND_DA addr=0x%08X len=%d sig=%d".format(addr, data.size, sigLen))

            if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { log("[DA] 0xD7 echo 失败"); return false }
            log("[DA] 0xD7 回显 OK")

            // 三个参数一次写成一个 12 字节 URB，避免设备按帧解析时半条命令
            port.write(be32(addr) + be32(data.size) + be32(sigLen))
            log("[DA] 参数已写(12B 单包)，等待回显")

            val p = port.readSome(8, 800)
            log("[DA] 回显 ${p.size}B: ${p.toHex()}")
            if (p.size < 8) { log("[DA] 回显不足 8 字节，放弃"); return false }
            val echoAddr = be32At(p, 0)
            if (echoAddr != addr) { log("[DA] 地址回显不符 0x%08X".format(echoAddr)); return false }
            val f2 = be32At(p, 4)
            if (f2 != data.size && f2 != sigLen && f2 != 0)
                log("[DA] 警告: 第二字段 0x%08X 不属于 {len,sig,0}".format(f2))

            // 状态字：12B 回显则另读 2B；8B 则短探 4B（可能是状态 2B，也可能是 sigLen 回显）
            var st: Int? = null
            if (p.size >= 12) st = readU16Be()
            else {
                val tail = port.readSome(4, 400)
                when (tail.size) {
                    4 -> st = readU16Be()
                    2 -> st = ((tail[0].toInt() and 0xFF) shl 8) or (tail[1].toInt() and 0xFF)
                    0 -> log("[DA] 无前置状态字（设备可能直接进数据阶段）")
                    else -> { log("[DA] 尾部 ${tail.size} 字节错位: ${tail.toHex()}"); return false }
                }
            }
            if (st != null) {
                log("[DA] 状态: 0x%04X".format(st))
                if (st == STATUS_SLA_REQUIRED) {
                    log("[DA] 0x1D0D：BROM SLA 挑战（0xE3）...")
                    if (!handleBromSla()) { log("[DA] SLA 挑战失败"); return false }
                    log("[DA] SLA 通过，继续上传 DA 数据")
                } else if (st > 0xFF) {
                    log("[DA] SEND_DA 被拒 0x%04X (%s)".format(st, errText(st)))
                    if (st == STATUS_SEC_AUTH_FAIL) log("[DA] DA 签名不被接受：换官方签名 DA（0x6853 已内置 OFFICIAL 版）")
                    return false
                }
            }
            return uploadData(data, chk, sigLen)
        } catch (e: Exception) {
            log("[DA] sendDa 异常: ${e::class.java.simpleName}: ${e.message}")
            port.resetRx("sendDa 异常")
            return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** 分块上传（512B/包，每 0x2000 补 ZLP，末尾 ZLP） */
    private fun uploadData(data: ByteArray, chk: Int, sigLen: Int): Boolean {
        port.setTimeout(8000)
        val pending = port.rxPending()
        if (pending != 0) log("[DA] 警告: 数据阶段前有 $pending 字节残留（可能被当成 checksum）")
        log("[DA] 数据段开始 ${data.size} 字节")
        var off = 0
        var nextLog = 64 * 1024
        while (off < data.size) {
            val n = minOf(CHUNK, data.size - off)
            port.write(data, off, n)
            off += n
            if (off >= nextLog) { log("[DA] 已发 $off/${data.size}"); nextLog += 64 * 1024 }
            if (off < data.size && off % ZLP_EVERY == 0) {
                val r = port.writeZlp()
                if (r < 0) log("[DA] ZLP 失败 r=$r")
            }
        }
        log("[DA] 数据段结束，发末尾 ZLP")
        val rz = port.writeZlp()
        if (rz < 0) log("[DA] 末尾 ZLP 失败 r=$rz")
        try { Thread.sleep(120) } catch (_: InterruptedException) {}

        log("[DA] 等待 checksum/status")
        var gotChk = readU16Be()
        if (gotChk == null) {
            // len 语义若是「正文长度」，设备还在等最后 256 字节签名 → 补发再读
            log("[DA] 校验超时，补发签名长度字节后重试")
            val from = (data.size - sigLen).coerceAtLeast(0)
            port.write(data, from, data.size - from)
            port.writeZlp()
            try { Thread.sleep(120) } catch (_: InterruptedException) {}
            gotChk = readU16Be()
        }
        if (gotChk == null) { log("[DA] checksum 读取失败（设备可能仍在等数据）"); return false }
        val status = readU16Be() ?: run { log("[DA] 上传状态读取失败"); return false }
        val chkBody = prepareData(data.copyOfRange(0, (data.size - sigLen).coerceAtLeast(0)), 0).second
        log("[DA] 上传结束: 收chk=0x%04X 全段=0x%04X 正文=0x%04X diff=0x%04X st=0x%04X(%s)".format(
            gotChk, chk, chkBody, gotChk xor chk, status,
            if (status <= 0xFF) "OK" else errText(status)))
        if (gotChk == chkBody && gotChk != chk) {
            bodyOnlyChecksum = true
            log("[DA] 学习: 设备 checksum 只算正文（后续自动切换）")
        }
        if (status > 0xFF) { log("[DA] 失败: 设备拒收 0x%04X (%s)".format(status, errText(status))); return false }
        return true
    }

    /** JUMP_DA：echo 0xD5 → 写 u32BE → 回读 u32BE → 状态 u16BE */
    fun jumpDa(addr: Int): Boolean {
        port.setTimeout(5000)
        try {
            if (!echo(byteArrayOf(CMD_JUMP_DA.toByte()))) { Log.e(TAG, "0xD5 echo 失败"); return false }
            port.write(be32(addr))
            val back = readU32Be() ?: run { Log.e(TAG, "回读地址失败"); return false }
            if (back != addr) { Log.e(TAG, "回读地址不符 0x%08X != 0x%08X".format(back, addr)); return false }
            val st = readU16Be() ?: run { Log.e(TAG, "跳转状态读取失败"); return false }
            Log.i(TAG, "JUMP_DA 状态: 0x%04X".format(st))
            try { Thread.sleep(100) } catch (_: InterruptedException) {}
            return st == 0
        } catch (e: Exception) {
            Log.e(TAG, "jumpDa 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** V5 DA1 启动握手 */
    fun bootDaV5(): Boolean {
        port.setTimeout(3000)
        try {
            val sync = try { port.readExact(1)[0].toInt() and 0xFF } catch (e: Exception) {
                log("[DA] 等 0xC0 超时（DA 没起来）"); return false
            }
            if (sync != 0xC0) { Log.e(TAG, "同步字节 0x%02X != 0xC0".format(sync)); return false }
            val v5 = V5DaProtocol(port)
            if (!v5.syncSignal()) { Log.e(TAG, "SYNC_SIGNAL 失败"); return false }
            if (!v5.setupEnvironment()) { Log.e(TAG, "SETUP_ENVIRONMENT 失败"); return false }
            if (!v5.setupHwInitParams()) { Log.e(TAG, "SETUP_HW_INIT 失败"); return false }
            return true
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    fun bootDaV6(): Boolean = V6DaProtocol(port).waitForDaStart(15000)
}
