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
    fun getHwCode(): Int? {
        return try {
            if (!echoCmd(MtkCommand.GetHwCode.code)) return null
            val b = port.readExact(2)
            val hw = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
            if (!checkStatus()) return null
            hw
        } catch (e: Exception) {
            Log.e(TAG, "getHwCode 失败: ${e.message}")
            null
        }
    }

    /** echo 命令字节：发命令 + 读 1 字节回显 */
    private fun echoCmd(cmd: Int): Boolean {
        try {
            port.writeByte(cmd.toByte())
            val resp = port.readByteOrNull() ?: return false
            return resp == cmd.toByte()
        } catch (e: Exception) {
            Log.e(TAG, "echoCmd 失败: ${e.message}")
            return false
        }
    }

    /** 读状态字节，返回是否 OK（0）*/
    private fun checkStatus(): Boolean {
        val st = port.readByteOrNull()
        if (st == null) return false
        if (st != 0.toByte()) {
            Log.w(TAG, "命令状态异常: 0x%02X".format(st))
            return false
        }
        return true
    }

    /**
     * 读取版本信息
     * 协议: echo([0xFC],1) → 3× u16be → status
     */
    fun getHwSwVer(): Triple<Int, Int, Int>? {
        return try {
            if (!echoCmd(MtkCommand.GetHwSwVer.code)) return null
            val b = port.readExact(6)
            val hwSub = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
            val hwVer = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
            val swVer = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
            if (!checkStatus()) return null
            Triple(hwSub, hwVer, swVer)
        } catch (e: Exception) {
            Log.e(TAG, "getHwSwVer 失败: ${e.message}")
            null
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
