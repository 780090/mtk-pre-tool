// ============================================================
// DaLoader.kt — DA1 上传 + 跳转 + DA 启动握手
// 参考: mtkclient/Library/mtk_preloader.py (send_da / jump_da / prepare_data / upload_data)
//       xflash_lib.py (upload_da1) / xml_lib.py (upload_da1)
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaLoader"

/**
 * DA 上传器
 *
 * send_da 报文（全部 echo 校验）：
 *   0xD7 → u32BE addr → u32BE len(data) → u32BE sigLen → 读 u32LE 状态
 *   然后分块上传 data（≤0x2000 补零包），最后 rword 取 checksum + 状态
 *
 * jump_da 报文：
 *   0xD5 → u32BE addr → 读回 u32（须等于 addr）→ 读 u32 状态
 */
class DaLoader(private val port: MtkPort) {

    companion object {
        const val CMD_SEND_DA = 0xD7
        const val CMD_JUMP_DA = 0xD5
        const val STATUS_SLA_REQUIRED = 0x1D0D
        const val CHUNK = 0x2000
        const val ECHO_TIMEOUT = 3000L
    }

    // ---------- 基础 echo ----------

    /**
     * 写数据并读回等长校验（逐字节，带日志）
     * 失败时打印实际收到的字节，便于定位
     */
    private fun echo(data: ByteArray): Boolean {
        port.setTimeout(ECHO_TIMEOUT)
        try {
            port.write(data)
            val back = ByteArray(data.size)
            var got = 0
            while (got < data.size) {
                val b = port.readByteOrNull() ?: break
                back[got++] = b
            }
            if (got != data.size) {
                Log.e(TAG, "echo 只收到 $got/${data.size} 字节: ${back.copyOf(got).toHex()}")
                return false
            }
            val ok = back.contentEquals(data)
            if (!ok) Log.e(TAG, "echo 不匹配: 发 ${data.toHex()} 收 ${back.toHex()}")
            return ok
        } catch (e: Exception) {
            Log.e(TAG, "echo 异常: ${e.message}")
            return false
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

    /** echo 一个 u32（大端） */
    private fun echoU32(v: Int): Boolean {
        val b = ByteArray(4)
        b[0] = ((v ushr 24) and 0xFF).toByte()
        b[1] = ((v ushr 16) and 0xFF).toByte()
        b[2] = ((v ushr 8) and 0xFF).toByte()
        b[3] = (v and 0xFF).toByte()
        return echo(b)
    }

    /** 读 u32（小端） */
    private fun readU32Le(): Int {
        val b = port.readExact(4)
        return (b[0].toInt() and 0xFF) or
               ((b[1].toInt() and 0xFF) shl 8) or
               ((b[2].toInt() and 0xFF) shl 16) or
               ((b[3].toInt() and 0xFF) shl 24)
    }

    // ---------- 数据准备 ----------

    /**
     * 按 mtkclient prepare_data：
     *   data = body + sig；奇数长度补 1 字节
     *   checksum = 所有 u16 LE 的异或
     */
    private fun prepareData(daData: ByteArray, sigLen: Int): Pair<ByteArray, Int> {
        val body = if (sigLen in 1 until daData.size)
            daData.copyOfRange(0, daData.size - sigLen) else daData
        val sig = if (sigLen in 1 until daData.size)
            daData.copyOfRange(daData.size - sigLen, daData.size) else ByteArray(0)
        var data = body + sig
        if (data.size % 2 != 0) data += 0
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
     * 上传 DA1 并跳转
     * @param da1 区域数据（含签名，长度 = region.length）
     * @param addr 加载地址（region.addr）
     * @param sigLen 签名长度（region.sigLen）
     */
    fun sendDa(da1: ByteArray, addr: Int, sigLen: Int): Boolean {
        port.setTimeout(5000)
        val (data, chk) = prepareData(da1, sigLen)
        Log.i(TAG, "SendDa: addr=0x%08X size=%d sig=%d".format(addr, data.size, sigLen))

        if (!echo(byteArrayOf(CMD_SEND_DA.toByte()))) { Log.e(TAG, "0xD7 echo 失败"); return false }
        if (!echoU32(addr)) { Log.e(TAG, "addr echo 失败"); return false }
        if (!echoU32(data.size)) { Log.e(TAG, "len echo 失败"); return false }
        if (!echoU32(sigLen)) { Log.e(TAG, "sigLen echo 失败"); return false }

        val st = readU32Le()
        if (st == STATUS_SLA_REQUIRED) {
            Log.e(TAG, "设备要求 SLA 授权（0x1D0D）")
            return false
        }
        if (st < 0 || st > 0xFF) {
            Log.e(TAG, "SendDa 状态异常: 0x%X".format(st))
            return false
        }
        return uploadData(data, chk)
    }

    /** 分块上传数据 + 结尾校验 */
    private fun uploadData(data: ByteArray, chk: Int): Boolean {
        port.setTimeout(5000)
        var off = 0
        while (off < data.size) {
            val n = minOf(CHUNK, data.size - off)
            port.write(data.copyOfRange(off, off + n))
            off += n
            // 每 0x2000 字节补一个零长度包（上游行为）
            if (off % CHUNK == 0) port.write(ByteArray(0))
            if (off % (CHUNK * 8) == 0) Log.i(TAG, "上传 $off/${data.size}")
        }
        port.write(ByteArray(0))   // 结束零包
        try { Thread.sleep(120) } catch (_: InterruptedException) {}

        val gotChk = readU32Le()
        val status = readU32Le()
        Log.i(TAG, "上传完成: chk=0x%04X(期望0x%04X) status=0x%X".format(gotChk, chk, status))
        port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        return status == 0
    }

    /** 跳转到 DA */
    fun jumpDa(addr: Int): Boolean {
        if (!echo(byteArrayOf(CMD_JUMP_DA.toByte()))) { Log.e(TAG, "0xD5 echo 失败"); return false }
        val a = ByteArray(4)
        a[0] = ((addr ushr 24) and 0xFF).toByte()
        a[1] = ((addr ushr 16) and 0xFF).toByte()
        a[2] = ((addr ushr 8) and 0xFF).toByte()
        a[3] = (addr and 0xFF).toByte()
        port.write(a)
        val back = readU32Le()
        if (back != addr) {
            Log.e(TAG, "跳转回读不符: 0x%08X != 0x%08X".format(back, addr))
            return false
        }
        val st = readU32Le()
        Log.i(TAG, "JumpDa 状态: 0x%X".format(st))
        Thread.sleep(100)
        return st == 0 || st == 0x0
    }

    // ---------- DA1 启动（V5 / V6 两种） ----------

    /**
     * V5(XFlash) DA1 启动：
     *   读 1 字节 == 0xC0 → SYNC_SIGNAL → SETUP_ENVIRONMENT → SETUP_HW_INIT_PARAMS
     *   → 读回 SYNC_SIGNAL
     */
    fun bootDaV5(): Boolean {
        port.setTimeout(5000)
        val sync = port.readExact(1)[0].toInt() and 0xFF
        if (sync != 0xC0) {
            Log.e(TAG, "DA1 同步字节错误: 0x%02X（期望 0xC0）".format(sync))
            return false
        }
        Log.i(TAG, "DA1 同步 0xC0 ✓")
        val v5 = V5DaProtocol(port)
        if (!v5.syncSignal()) return false
        v5.setupEnvironment()
        v5.setupHwInitParams()
        Log.i(TAG, "V5 DA 启动完成")
        return true
    }

    /**
     * V6(XML) DA1 启动：等 DA 发来 CMD:START
     */
    fun bootDaV6(): Boolean {
        port.setTimeout(8000)
        val v6 = V6DaProtocol(port)
        return v6.waitForDaStart()
    }
}
