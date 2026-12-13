// ============================================================
// DaLoader.kt — DA（Download Agent）上传与启动
// 翻译自 penumbra core/src/da/xflash/protocol.rs (V5)
// 参考: da/protocol.rs MAGIC=0xFEEEEEEF
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaLoader"

/**
 * V5 (XFlash) DA 上传器
 *
 * 流程（对应 Rust upload_da + boot_to）：
 * 1. SendDa (0xD7)：发送 DA1 地址+长度
 * 2. 分块发送 DA1 数据（每块 16KB）
 * 3. JumpDa/BootTo (0xD5)：跳转到 DA2 入口
 * 4. 等待同步信号（status=0）
 */
class DaLoader(private val port: MtkPort) {

    companion object {
        /** V5/V6 包魔数 */
        const val MAGIC = 0xFEEEEEEF.toInt()

        /** DA 分块大小 */
        const val CHUNK = 16384

        /** DA 加载地址（MTK 约定） */
        const val DA_ADDR = 0x4B000000L
    }

    /**
     * 上传并启动 DA
     * @param daBytes DA 文件内容（已解压的 DA1/DA2）
     * @return true = 成功进入 DA 模式
     */
    fun uploadAndBoot(daBytes: ByteArray): Boolean {
        Log.i(TAG, "开始上传 DA: ${daBytes.size} 字节 → 0x%08X".format(DA_ADDR))

        // 1. SendDa 命令：地址(8字节) + 长度(8字节)
        if (!sendDaCommand(DA_ADDR, daBytes.size.toLong())) {
            Log.e(TAG, "SendDa 命令失败")
            return false
        }

        // 2. 分块发送 DA 数据
        if (!sendDaData(daBytes)) {
            Log.e(TAG, "DA 数据发送失败")
            return false
        }

        // 3. 等待设备确认
        if (!waitForAck("DA 接收")) return false

        // 4. JumpDa：跳转到 DA 入口
        if (!jumpDa(DA_ADDR)) {
            Log.e(TAG, "JumpDa 失败")
            return false
        }

        // 5. 等待 DA 启动同步信号
        if (!waitForSync()) {
            Log.e(TAG, "DA 启动同步失败")
            return false
        }

        Log.i(TAG, "DA 上传并启动成功！")
        return true
    }

    /** SendDa (0xD7) */
    private fun sendDaCommand(addr: Long, size: Long): Boolean {
        return try {
            val buf = ByteArray(17)
            buf[0] = MtkCommand.SendDa.code.toByte()
            // 地址 8 字节大端
            for (i in 0 until 8) buf[1 + i] = ((addr shr (56 - i * 8)) and 0xFF).toByte()
            // 长度 8 字节大端
            for (i in 0 until 8) buf[9 + i] = ((size shr (56 - i * 8)) and 0xFF).toByte()
            port.write(buf)
            true
        } catch (e: Exception) {
            Log.e(TAG, "sendDaCommand: ${e.message}")
            false
        }
    }

    /** 分块发送 DA 数据 */
    private fun sendDaData(data: ByteArray): Boolean {
        var offset = 0
        val total = data.size
        while (offset < total) {
            val len = minOf(CHUNK, total - offset)
            val chunk = data.copyOfRange(offset, offset + len)
            try {
                port.write(chunk)
            } catch (e: Exception) {
                Log.e(TAG, "DA 分块发送失败 @ $offset: ${e.message}")
                return false
            }
            offset += len
            if (offset % (CHUNK * 8) == 0 || offset == total) {
                Log.i(TAG, "DA 上传进度: $offset/$total (${offset * 100 / total}%)")
            }
        }
        return true
    }

    /** JumpDa (0xD5) */
    private fun jumpDa(addr: Long): Boolean {
        return try {
            val buf = ByteArray(9)
            buf[0] = MtkCommand.JumpDa.code.toByte()
            for (i in 0 until 8) buf[1 + i] = ((addr shr (56 - i * 8)) and 0xFF).toByte()
            port.write(buf)
            true
        } catch (e: Exception) {
            Log.e(TAG, "jumpDa: ${e.message}")
            false
        }
    }

    /** 等待设备 ACK */
    private fun waitForAck(stage: String): Boolean {
        return try {
            val resp = port.readByteOrNull()
            if (resp != null && resp == 0x00.toByte()) {
                Log.i(TAG, "$stage 确认 OK")
                true
            } else {
                Log.w(TAG, "$stage 异常响应: $resp")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "$stage 读确认失败: ${e.message}")
            false
        }
    }

    /** 等待 DA 启动同步信号（0x00 + 状态） */
    private fun waitForSync(): Boolean {
        return try {
            port.setTimeout(5000)
            val buf = port.readExact(2)
            val status = buf[1].toInt() and 0xFF
            if (status == 0) {
                Log.i(TAG, "DA 同步信号 OK")
                true
            } else {
                Log.e(TAG, "DA 启动失败: 状态码 $status")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "等待 DA 同步超时: ${e.message}")
            false
        } finally {
            port.setTimeout(MtkTimeouts.MIN_TIMEOUT)
        }
    }
}
