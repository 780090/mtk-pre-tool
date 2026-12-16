// ============================================================
// PlProtocol.kt — MTK Preloader/BROM 握手协议
// 完整翻译自 penumbra core/src/preloader/protocol.rs
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "PlProtocol"

/** Preloader / BROM 命令表（对应 Rust Command enum） */
enum class MtkCommand(val code: Int) {
    SendImage(0x70),
    BootImage(0x71),
    StayStill(0x80),
    SendDebugAuth(0x88),
    LegacyWrite(0xA1),
    LegacyRead(0xA2),
    I2cInit(0xB0), I2cDeinit(0xB1), I2cWrite8(0xB2), I2cRead8(0xB3), I2cSetSpeed(0xB4),
    PwrInit(0xC4), PwrDeinit(0xC5), PwrRead16(0xC6), PwrWrite16(0xC7), CacheControl(0xC8),
    Read16(0xD0), Read32(0xD1), Write16(0xD2), Write16NoEcho(0xD3), Write32(0xD4),
    JumpDa(0xD5), JumpBl(0xD6), SendDa(0xD7), GetTargetConfig(0xD8),
    SendEppParam(0xD9), SysRegionAccess(0xDA), Uart1LogEn(0xDB),
    Uart1SetBaudrate(0xDC), GetBromLog(0xDD), JumpDa64(0xDE), GetBromLogWithStatus(0xDF),
    SendCert(0xE0), GetMeId(0xE1), SendAuth(0xE2), SlaChallenge(0xE3),
    GenExpirationId(0xE4), SendRootCert(0xE5), GetRootCertInfo(0xE6), GetSocId(0xE7), SendCertWithStatus(0xE8),
    Zeroization(0xF0), GetPlCap(0xFB), GetHwSwVer(0xFC), GetHwCode(0xFD), GetPlVer(0xFE), GetBrVer(0xFF);
}

/** 握手状态 */
sealed class HandshakeResult {
    object Ok : HandshakeResult()
    data class Error(val message: String) : HandshakeResult()
}

/**
 * Preloader 协议（对应 Rust PlProtocol）
 *
 * 握手流程：
 * 1. Preloader 连接时 USB 端口不断刷 "READY"，先发一个 0xA0 打断
 * 2. 发 SEQ = A0 0A 50 05，每个字节期待回显 (byte ^ 0xFF)
 * 3. 若回显是 0xA0 说明已经握手过（幂等）
 * 4. 失败重试 5 次
 */
class PlProtocol(private val port: MtkPort) {

    /** 最近一次 sendAuth 的失败原因（成功时为空串） */
    @Volatile var authError: String = ""

    companion object {
        // 握手魔数序列（对应 Rust SEQ）
        private val SEQ = byteArrayOf(0xA0.toByte(), 0x0A, 0x50, 0x05)

        private const val HANDSHAKE_RETRIES = 5
    }

    /**
     * 执行握手
     * @return true = 握手成功
     */
    fun handshake(): Boolean {
        Log.i(TAG, "开始握手...")

        // Preloader 模式：先发 0xA0 打断 READY 刷屏
        if (port.connectionType != ConnectionType.BROM) {
            try {
                port.writeByte(SEQ[0])
            } catch (e: Exception) {
                Log.e(TAG, "写入初始字节失败: ${e.message}")
                return false
            }
        }

        port.setTimeout(MtkTimeouts.MAX_TIMEOUT)

        repeat(HANDSHAKE_RETRIES) { attempt ->
            if (handshakeSeq()) {
                // 清空缓冲区（限时，防死循环）
                drain(200)
                port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
                Log.i(TAG, "握手成功（第 ${attempt + 1} 次尝试）")
                return true
            }

            Log.d(TAG, "握手第 ${attempt + 1} 次失败，重试中")
            Thread.sleep(10)

            drain(200)
            try { port.flush() } catch (_: Exception) {}
        }

        Log.e(TAG, "握手失败：$HANDSHAKE_RETRIES 次重试均未成功")
        return false
    }

    /** 限时排空接收缓冲 */
    private fun drain(maxMs: Long) {
        val old = MtkTimeouts.DRAIN_TIMEOUT
        port.setTimeout(old)
        val deadline = System.currentTimeMillis() + maxMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (port.readByteOrNull() == null) break
            }
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** 单次握手序列 */
    private fun handshakeSeq(): Boolean {
        for (b in SEQ) {
            try {
                port.writeByte(b)
            } catch (e: Exception) {
                Log.d(TAG, "写字节失败: ${e.message}")
                return false
            }

            val resp = port.readByteOrNull() ?: return false
            val expected = (b.toInt() xor 0xFF).toByte()

            when {
                resp == expected -> continue                    // 正常回显
                resp == SEQ[0] -> {                             // 已握手过
                    Log.d(TAG, "设备已握手，幂等返回")
                    return true
                }
                else -> {
                    Log.d(TAG, "握手回显不符: 期望 0x%02x 实收 0x%02x".format(expected, resp))
                    return false
                }
            }
        }
        return true
    }

    /**
     * 读取硬件代码（芯片 ID）
     * MT6989 = 0x6989（天玑 9300+）
     */
    /**
     * 读取硬件代码（芯片 ID）
     * 协议（antumbra 原版）:
     *   echo([0xFD], 1)        → 发命令 + 读 1 字节回显
     *   read_u16_be()          → 读 2 字节硬件代码（大端）
     *   status_ok              → 读 1 字节状态（0=OK）
     */
    /**
     * 读取硬件代码
     * 权威实现 (mtkclient mtk_preloader.get_hwcode):
     *   sendcmd(0xFD, 4) → unpack(">HH") → (hwcode, hwver)
     * 注意：共 4 字节，无额外状态字节
     */
    fun getHwCode(): Int? {
        return try {
            if (!echoCmd(MtkCommand.GetHwCode.code)) {
                Log.e(TAG, "0xFD echo 失败")
                return null
            }
            val b = port.readExact(4)
            val hw = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
            hwVer = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
            hw
        } catch (e: Exception) {
            Log.e(TAG, "getHwCode 失败: ${e.message}")
            null
        }
    }

    /** 最近一次读到的硬件版本 */
    var hwVer: Int = 0
        private set

    /**
     * 读取硬件/软件版本
     * 权威实现: sendcmd(0xFC, 8) → unpack(">HHHH") → (hw_sub, hw_ver, sw_ver, _)
     */
    fun getHwSwVer(): Triple<Int, Int, Int>? {
        return try {
            if (!echoCmd(MtkCommand.GetHwSwVer.code)) return null
            val b = port.readExact(8)
            val hwSub = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
            val hwV = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
            val swV = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
            Triple(hwSub, hwV, swV)
        } catch (e: Exception) {
            Log.e(TAG, "getHwSwVer 失败: ${e.message}")
            null
        }
    }

    /**
     * echo 一个命令字节：写 1 字节 → 读 1 字节 → 必须相同
     * （mtkclient Port.echo 的行为）
     */
    private fun echoCmd(cmd: Int): Boolean {
        return try {
            port.writeByte(cmd.toByte())
            // Preloader 模式会周期吐 0xDC（波特率切换/心跳）；最多跳 8 个噪声字节
            var tries = 0
            while (tries++ < 8) {
                val resp = port.readByteOrNull() ?: return false
                val v = resp.toInt() and 0xFF
                if (v == 0xDC) { Log.d(TAG, "跳过 0xDC 噪声"); continue }
                if (v == (cmd and 0xFF)) return true
                Log.w(TAG, "echo 不匹配: 期望 0x%02X 实收 0x%02X".format(cmd, v))
                return false
            }
            false
        } catch (e: Exception) {
            Log.e(TAG, "echoCmd 异常: ${e.message}")
            false
        }
    }

    /**
     * 读目标配置（0xD8）
     * 返回前 8 字节的十六进制；无响应返回 null
     */
    fun getTargetConfig(): String? {
        return try {
            if (!echoCmd(MtkCommand.GetTargetConfig.code)) {
                Log.w(TAG, "0xD8 echo 失败")
                return null
            }
            port.setTimeout(2000)
            val cfg = port.readExact(4)
            val st = try { port.readExact(2) } catch (e: Exception) { ByteArray(2) }
            cfg.joinToString("") { "%02X".format(it) } + " st=" + st.joinToString("") { "%02X".format(it) }
        } catch (e: Exception) {
            Log.w(TAG, "getTargetConfig: ${e.message}")
            null
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /**
     * 保持在线（0x80 StayStill），防止 BROM/Preloader 超时掉线
     * MTKAuthBypassTool 等工具靠这个把设备"钉住"
     */
    fun stayStill(): Boolean {
        // BROM 下 0x80 是 dead-loop/reset，只在 Preloader 模式使用
        if (port.connectionType != ConnectionType.PRELOADER) return false
        return try {
            echoCmd(MtkCommand.StayStill.code)
        } catch (e: Exception) {
            false
        }
    }

    /** 读 SOC_ID（0xE7），返回 32 字节十六进制 */
    fun getSocId(): String? {
        return try {
            if (!echoCmd(MtkCommand.GetSocId.code)) { Log.w(TAG, "0xE7 echo 失败"); return null }
            port.setTimeout(3000)
            val b = port.readExact(32)
            b.joinToString("") { "%02X".format(it) }
        } catch (e: Exception) {
            Log.w(TAG, "getSocId: ${e.message}"); null
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /**
     * 发送 auth 文件（0xE2 SEND_AUTH）—— 对照 mtkclient mtk_preloader.send_auth()
     *   echo 0xE2 → u32BE len → u32BE 回读长度（须等于 len）→ u16BE 状态（≤0xFF 继续）
     *   → 写数据（512 字节/包）→ ZLP → 等 35ms → u16BE crc → u16BE 状态（≤0xFF 成功）
     */
    fun sendAuth(authData: ByteArray): Boolean {
        authError = ""
        return try {
            if (!echoCmd(MtkCommand.SendAuth.code)) {
                authError = "echo 0xE2 无响应/被拒"
                Log.e(TAG, "0xE2 echo 失败"); return false
            }
            val len = authData.size
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
            port.write(byteArrayOf(
                (len ushr 24).toByte(), (len ushr 16).toByte(),
                (len ushr 8).toByte(), len.toByte()))
            val rl = port.readExact(4)
            val rlen = ((rl[0].toInt() and 0xFF) shl 24) or ((rl[1].toInt() and 0xFF) shl 16) or
                       ((rl[2].toInt() and 0xFF) shl 8) or (rl[3].toInt() and 0xFF)
            if (rlen != len) {
                authError = "长度回读不符: 期望 $len 实收 $rlen"
                Log.e(TAG, "sendAuth 长度不符: 期望 $len 回读 $rlen"); return false
            }
            val s1 = port.readExact(2)
            val st1 = ((s1[0].toInt() and 0xFF) shl 8) or (s1[1].toInt() and 0xFF)
            if (st1 > 0xFF) {
                authError = "阶段1 状态 0x%04X%s".format(st1, if (st1 == 0x1D0C) "（无需授权）" else "")
                Log.e(TAG, "sendAuth 状态 0x%04X%s".format(st1, if (st1 == 0x1D0C) "（无需授权）" else ""))
                return false
            }
            var off = 0
            while (off < len) {
                val n = minOf(512, len - off)
                port.write(authData.copyOfRange(off, off + n))
                off += n
            }
            (port as? AndroidUsbPort)?.writeZlp()
            Thread.sleep(35)
            port.readExact(2)                                   // crc
            val s2 = port.readExact(2)
            val st2 = ((s2[0].toInt() and 0xFF) shl 8) or (s2[1].toInt() and 0xFF)
            val ok = st2 <= 0xFF
            if (!ok) authError = "阶段2 状态 0x%04X".format(st2)
            Log.i(TAG, "sendAuth 状态 0x%04X%s".format(st2, if (ok) " ✓" else ""))
            ok
        } catch (e: Exception) {
            authError = "异常: ${e.message}"
            Log.e(TAG, "sendAuth 异常: ${e.message}")
            false
        }
    }

    fun echo(data: ByteArray): Boolean {
        return try {
            port.write(data)
            val buf = port.readExact(data.size)
            buf.contentEquals(data)
        } catch (e: Exception) {
            Log.e(TAG, "echo 失败: ${e.message}")
            false
        }
    }
}
