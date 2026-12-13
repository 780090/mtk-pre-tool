// ============================================================
// V6DaProtocol.kt — MTK V6 (XML) DA 协议
// 翻译自 penumbra core/src/da/xml/
// 协议特点：XML 文档式命令（vs V5 的二进制包）
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "V6DaProtocol"

/**
 * V6 (XML) DA 协议
 *
 * 命令流程:
 *   1. 发 <command>CMD:START</command> → 等 ACK
 *   2. 发实际命令 XML（如 <da><command>CMD:UPLOAD-FILE</command>...</da>）→ 等 ACK
 *   3. 发 <command>CMD:END</command> → 等 ACK
 */
class V6DaProtocol(private val port: MtkPort) {

    companion object {
        const val CMD_START = "<command>CMD:START</command>"
        const val CMD_END = "<command>CMD:END</command>"
        const val CMD_DOWNLOAD_FILE = "CMD:DOWNLOAD-FILE"
        const val CMD_UPLOAD_FILE = "CMD:UPLOAD-FILE"
        const val CMD_PROGRESS_REPORT = "CMD:PROGRESS-REPORT"
    }

    /** 发送 XML 并读 ACK */
    fun sendXml(xml: String): Boolean {
        return try {
            Log.d(TAG, "[TX] ${xml.take(120)}")
            port.write(xml.toByteArray(Charsets.UTF_8))
            readAck()
        } catch (e: Exception) {
            Log.e(TAG, "sendXml 失败: ${e.message}")
            false
        }
    }

    /** 读 ACK（V6 的 ACK 是 XML 文本） */
    private fun readAck(): Boolean {
        return try {
            // 读直到遇到 <ack> 或 <command> 响应
            val buf = StringBuilder()
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline) {
                val b = port.readByteOrNull() ?: break
                buf.append(b.toInt().toChar())
                if (buf.endsWith("</ack>") || buf.endsWith("</command>") || buf.endsWith(">")) {
                    if (buf.contains("ack") || buf.length > 10) {
                        Log.d(TAG, "[RX] ${buf.take(120)}")
                        return true
                    }
                }
            }
            Log.w(TAG, "ACK 超时或为空")
            false
        } catch (e: Exception) {
            Log.e(TAG, "readAck 失败: ${e.message}")
            false
        }
    }

    /** 建立命令会话（START） */
    fun cmdStart(): Boolean = sendXml(CMD_START)

    /** 结束命令会话（END） */
    fun cmdEnd(): Boolean = sendXml(CMD_END)

    /** 读分区表 */
    fun getPartitionTable(): String? {
        return try {
            if (!cmdStart()) return null
            val cmd = "<da><command>CMD:UPLOAD-FILE</command>" +
                    "<filename>gpt_main0.bin</filename>" +
                    "<offset>0</offset><size>0x10000</size></da>"
            port.write(cmd.toByteArray(Charsets.UTF_8))
            val resp = readAll()
            cmdEnd()
            resp
        } catch (e: Exception) {
            Log.e(TAG, "getPartitionTable 失败: ${e.message}")
            null
        }
    }

    /** 读全部可用数据（带超时） */
    private fun readAll(): String {
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline) {
            val b = port.readByteOrNull() ?: continue
            sb.append(b.toInt().toChar())
            if (sb.length > 1_000_000) break
        }
        Log.i(TAG, "读取 ${sb.length} 字符")
        return sb.toString()
    }
}
