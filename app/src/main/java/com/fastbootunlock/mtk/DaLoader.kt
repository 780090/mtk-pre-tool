// ============================================================
// DaLoader.kt — DA1 上传 / 跳转 / DA 启动握手
// 参考 mtkclient: mtk_preloader.py (send_da/jump_da/prepare_data/upload_data)
//                 xflash_lib.py (upload_da1) / xml_lib.py (upload_da1)
// 关键点：
//   * 所有 echo 都必须在端口事务内完成（避免 keep-alive 抢读）
//   * 零长度包 = ZLP，必须真的发一次空 transfer
//   * 状态码必须 == 0 才算成功
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaLoader"

class DaLoader(private val port: AndroidUsbPort) {

    companion object {
        const val CMD_SEND_DA = 0xD7
        const val CMD_JUMP_DA = 0xD5
        const val STATUS_SLA_REQUIRED = 0x1D0D
        const val CHUNK = 0x2000
        const val ECHO_TIMEOUT = 3000L
    }

    private var savedTimeout = MtkTimeouts.MAX_TIMEOUT

    private fun ByteArray.toHex(max: Int = 16): String =
        take(max).joinToString("") { "%02X".format(it) }

    /** 保存当前超时（真实值），结束时恢复 */
    private fun saveTimeout() { savedTimeout = port.currentTimeout() }
    private fun restoreTimeout() { port.setTimeout(savedTimeout) }

    // ---------- 基础 echo ----------

    /** 写数据并逐字节读回校验；失败时排空残留，避免流错位 */
    private fun echo(data: ByteArray): Boolean {
        return try {
            port.write(data)
            val back = ByteArray(data.size)
            var got = 0
            while (got < data.size) {
                val b = port.readByteOrNull() ?: break
                back[got++] = b
            }
            if (got != data.size) {
                Log.e(TAG, "echo 只收到 $got/${data.size}: ${back.copyOf(got).toHex()}")
                drainQuiet(150)
                return false
            }
            val ok = back.contentEquals(data)
            if (!ok) Log.e(TAG, "echo 不匹配 发=${data.toHex()} 收=${back.toHex()}")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "echo 异常: ${e.message}")
            drainQuiet(150)
            false
        }
    }

    /** 读 u32（大端），用于回读地址 */
    private fun readU32Be(): Int? {
        val b = try { port.readExact(4) } catch (e: Exception) { return null }
        return ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
               ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
    }

    /** 读 u32（小端），用于状态码 */
    private fun readU32Le(): Int? {
        val b = try { port.readExact(4) } catch (e: Exception) { return null }
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
               ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)
    }

    private fun drainQuiet(ms: Long) {
        val old = 20L
        try { port.setTimeout(old) } catch (_: Exception) {}
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            if (port.readByteOrNull() == null) break
        }
    }

    private fun be32(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    // ---------- 数据准备 ----------

    /** mtkclient prepare_data：正文 + 签名，奇数补 0，checksum = u16 LE 异或 */
    private fun prepareData(daData: ByteArray, sigLen: Int): Pair<ByteArray, Int> {
        val d = daData.copyOf()
        var data = d
        if (data.size % 2 != 0) data = data + ByteArray(1)
        var chk = 0
        var i = 0
        while (i + 1 < data.size) {
            chk = chk xor ((data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8))
            i += 2
        }
        return Pair(data, chk and 0xFFFF)
    }

    // ---------- 上传 ----------

    /**
     * 智能发送：先试「逐参数回显」，失败再试「不回显」模式
     * （不同 BROM 版本对 SEND_DA 参数的回显行为不同）
     */
    fun sendDa(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        if (sendDaNoStatus(da1, addr, sigLen)) return true
        Log.w(TAG, "noStatus 模式失败，回退 read8 模式")
        drainQuiet(300)
        if (sendDaRead8(da1, addr, sigLen)) return true
        Log.w(TAG, "read8 模式失败，回退流水线模式")
        drainQuiet(300)
        if (sendDaPipelined(da1, addr, sigLen)) return true
        Log.w(TAG, "流水线模式失败，回退逐参数模式")
        drainQuiet(300)
        if (sendDaEcho(da1, addr, sigLen)) return true
        Log.w(TAG, "再回退「不回显」模式")
        drainQuiet(300)
        return sendDaNoEcho(da1, addr, sigLen)
    }

    /**
     * 实测最佳模式（probe5 证据）：
     *   写 0xD7 → 读回显 → 连写 addr/len/sig → 读 8 字节回显(addr+len)
     *   → 直接上传数据（本设备没有前置状态字）→ 读 checksum + status
     */
    private fun sendDaNoStatus(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            val ts0 = System.currentTimeMillis()
            val (data, chk) = prepareData(da1, sigLen)
            Log.i(TAG, "[NS] 准备数据 ${System.currentTimeMillis()-ts0}ms size=${data.size}")
            if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { Log.e(TAG, "[NS] 0xD7 echo 失败"); return false }
            Log.i(TAG, "[NS] 0xD7 回显 OK ${System.currentTimeMillis()-ts0}ms")
            port.write(be32(addr))
            port.write(be32(data.size))
            port.write(be32(sigLen))

            val back = ByteArray(8)
            var got = 0
            while (got < 8) {
                val b = port.readByteOrNull() ?: break
                back[got++] = b
            }
            Log.i(TAG, "[NS] 回显 $got/8: ${back.copyOf(got).toHex()}")
            if (got < 8) { drainQuiet(200); return false }
            val echoAddr = ((back[0].toInt() and 0xFF) shl 24) or ((back[1].toInt() and 0xFF) shl 16) or
                           ((back[2].toInt() and 0xFF) shl 8) or (back[3].toInt() and 0xFF)
            val echoLen = ((back[4].toInt() and 0xFF) shl 24) or ((back[5].toInt() and 0xFF) shl 16) or
                          ((back[6].toInt() and 0xFF) shl 8) or (back[7].toInt() and 0xFF)
            if (echoAddr != addr) { Log.e(TAG, "[NS] 地址不符"); drainQuiet(200); return false }
            if (echoLen != data.size) Log.w(TAG, "[NS] 长度回显 %d != %d".format(echoLen, data.size))

            // 直接上传（本设备无前置状态字）
            Log.i(TAG, "[NS] 开始上传 ${data.size} 字节")
            port.setTimeout(10000)
            return uploadData(data, chk)
        } catch (e: Exception) {
            Log.e(TAG, "[NS] 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    /**
     * 实测模式（probe4 证据）：
     *   写 0xD7 → 读回显 → 连写 addr/len/sig → 读 8 字节回显(addr+len) → 读 4 字节状态
     *   设备不回显 siglen，只回 addr + len
     */
    private fun sendDaRead8(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            val (data, chk) = prepareData(da1, sigLen)
            if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { Log.e(TAG, "[R8] 0xD7 echo 失败"); return false }

            port.write(be32(addr))
            port.write(be32(data.size))
            port.write(be32(sigLen))

            // 读 8 字节回显（addr + len）
            val back = ByteArray(8)
            var got = 0
            while (got < 8) {
                val b = port.readByteOrNull() ?: break
                back[got++] = b
            }
            Log.i(TAG, "[R8] 回显 $got/8: ${back.copyOf(got).toHex()}")
            if (got < 4) { drainQuiet(200); return false }
            val echoAddr = ((back[0].toInt() and 0xFF) shl 24) or ((back[1].toInt() and 0xFF) shl 16) or
                           ((back[2].toInt() and 0xFF) shl 8) or (back[3].toInt() and 0xFF)
            if (echoAddr != addr) {
                Log.e(TAG, "[R8] 地址回显不符 0x%08X != 0x%08X".format(echoAddr, addr))
                drainQuiet(200); return false
            }

            val st = readU32Le() ?: run { Log.e(TAG, "[R8] 状态读取失败"); return false }
            Log.i(TAG, "[R8] 状态: 0x%X".format(st))
            if (st == STATUS_SLA_REQUIRED) { Log.e(TAG, "[R8] 需要 SLA 授权"); return false }
            if (st != 0 && st > 0xFF) { Log.e(TAG, "[R8] 拒绝 0x%X".format(st)); drainQuiet(200); return false }
            if (st != 0 && st <= 0xFF) Log.w(TAG, "[R8] 状态非零但继续: 0x%X".format(st))

            return uploadData(data, chk)
        } catch (e: Exception) {
            Log.e(TAG, "[R8] 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    /**
     * 流水线模式（实测 BROM 行为）：
     *   写 0xD7 → 读回显 0xD7 → 一次写 12 字节参数 → 读 12 字节回显 → 读 4 字节状态
     * probe2 实测：设备会把 addr 回显出来，但只有在参数写完后才回。
     */
    private fun sendDaPipelined(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            val (data, chk) = prepareData(da1, sigLen)
            if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { Log.e(TAG, "[P] 0xD7 echo 失败"); return false }

            val params = be32(addr) + be32(data.size) + be32(sigLen)
            port.setTimeout(5000)
            // probe2 实测：必须分 3 段 4 字节写，一次写 12 字节设备不回显
            port.write(be32(addr))
            port.write(be32(data.size))
            port.write(be32(sigLen))
            val back = ByteArray(12)
            var got = 0
            while (got < 12) {
                val b = port.readByteOrNull() ?: break
                back[got++] = b
            }
            if (got != 12) {
                Log.e(TAG, "[P] 参数回显只收到 $got/12: ${back.copyOf(got).toHex()}")
                drainQuiet(200)
                return false
            }
            if (!back.contentEquals(params)) {
                Log.e(TAG, "[P] 回显不匹配 发=${params.toHex()} 收=${back.toHex()}")
                drainQuiet(200)
                return false
            }
            val st = readU32Le() ?: run { Log.e(TAG, "[P] 状态读取失败"); return false }
            Log.i(TAG, "[P] 状态: 0x%X".format(st))
            if (st == STATUS_SLA_REQUIRED) { Log.e(TAG, "[P] 需要 SLA 授权"); return false }
            if (st != 0) { Log.e(TAG, "[P] 被拒绝 0x%X".format(st)); return false }
            return uploadData(data, chk)
        } catch (e: Exception) {
            Log.e(TAG, "[P] 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    /** 模式 A：逐参数回显（mtkclient 标准行为） */
    private fun sendDaEcho(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            val (data, chk) = prepareData(da1, sigLen)
            Log.i(TAG, "SendDa addr=0x%08X size=%d sig=%d".format(addr, data.size, sigLen))

            if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { Log.e(TAG, "0xD7 echo 失败"); return false }
            if (!echo(be32(addr))) { Log.e(TAG, "addr echo 失败"); return false }
            if (!echo(be32(data.size))) { Log.e(TAG, "len echo 失败"); return false }
            if (!echo(be32(sigLen))) { Log.e(TAG, "sigLen echo 失败"); return false }

            val st = readU32Le() ?: run { Log.e(TAG, "读状态失败"); return false }
            Log.i(TAG, "SendDa 状态: 0x%X".format(st))
            if (st == STATUS_SLA_REQUIRED) { Log.e(TAG, "设备要求 SLA 授权"); return false }
            if (st != 0) { Log.e(TAG, "SendDa 被拒绝: 0x%X".format(st)); return false }

            return uploadData(data, chk)
        } catch (e: Exception) {
            Log.e(TAG, "sendDa 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    /** 模式 B：只 echo 命令字节，参数直接发，然后读 4 字节状态 */
    private fun sendDaNoEcho(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            val (data, chk) = prepareData(da1, sigLen)
            if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { Log.e(TAG, "[B] 0xD7 echo 失败"); return false }
            port.write(be32(addr))
            port.write(be32(data.size))
            port.write(be32(sigLen))
            val st = readU32Le() ?: run { Log.e(TAG, "[B] 状态读取失败"); return false }
            Log.i(TAG, "[B] 状态: 0x%X".format(st))
            if (st == STATUS_SLA_REQUIRED) { Log.e(TAG, "[B] 需要 SLA 授权"); return false }
            if (st != 0) { Log.e(TAG, "[B] 被拒绝 0x%X".format(st)); return false }
            return uploadData(data, chk)
        } catch (e: Exception) {
            Log.e(TAG, "[B] 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    /** 分块上传 + 结尾校验（每 0x2000 补 ZLP） */
    private fun uploadData(data: ByteArray, chk: Int): Boolean {
        port.setTimeout(5000)
        var off = 0
        while (off < data.size) {
            val n = minOf(CHUNK, data.size - off)
            port.write(data.copyOfRange(off, off + n))
            off += n
            if (off % CHUNK == 0) port.write(ByteArray(0))   // ZLP
        }
        port.write(ByteArray(0))                              // 结束 ZLP
        try { Thread.sleep(120) } catch (_: InterruptedException) {}

        val gotChk = readU32Le() ?: run { Log.e(TAG, "读校验失败"); return false }
        val status = readU32Le() ?: run { Log.e(TAG, "读上传状态失败"); return false }
        Log.i(TAG, "上传完成 chk=0x%04X(期望0x%04X) status=0x%X".format(gotChk, chk, status))
        return status == 0
    }

    /** 跳转到 DA（回读地址按大端比较） */
    fun jumpDa(addr: Int): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            if (!echo(byteArrayOf(CMD_JUMP_DA.toByte()))) { Log.e(TAG, "0xD5 echo 失败"); return false }
            port.write(be32(addr))
            val back = readU32Be() ?: run { Log.e(TAG, "读回地址失败"); return false }
            if (back != addr) {
                Log.e(TAG, "回读地址不符: 0x%08X != 0x%08X".format(back, addr))
                return false
            }
            val st = readU32Le() ?: run { Log.e(TAG, "读跳转状态失败"); return false }
            Log.i(TAG, "JumpDa 状态: 0x%X".format(st))
            try { Thread.sleep(100) } catch (_: InterruptedException) {}
            return st == 0
        } catch (e: Exception) {
            Log.e(TAG, "jumpDa 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    // ---------- DA1 启动 ----------

    /** V5：读 0xC0 → SYNC → SETUP_ENV → SETUP_HW_INIT（返回值必须校验） */
    fun bootDaV5(): Boolean {
        saveTimeout()
        port.setTimeout(5000)
        try {
            val sync = try { port.readExact(1)[0].toInt() and 0xFF } catch (e: Exception) {
                Log.e(TAG, "读同步字节失败: ${e.message}"); return false
            }
            if (sync != 0xC0) { Log.e(TAG, "同步字节 0x%02X != 0xC0".format(sync)); return false }
            Log.i(TAG, "DA1 同步 0xC0 ✓")
            val v5 = V5DaProtocol(port)
            if (!v5.syncSignal()) { Log.e(TAG, "SYNC_SIGNAL 失败"); return false }
            if (!v5.setupEnvironment()) { Log.e(TAG, "SETUP_ENVIRONMENT 失败"); return false }
            if (!v5.setupHwInitParams()) { Log.e(TAG, "SETUP_HW_INIT 失败"); return false }
            return true
        } finally {
            port.setTimeout(savedTimeout)
        }
    }

    /** V6：等 DA 发 CMD:START 并完成初始化 */
    fun bootDaV6(): Boolean = V6DaProtocol(port).waitForDaStart(15000)
}
