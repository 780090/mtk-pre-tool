// ============================================================
// V5DaProtocol.kt — MTK V5 (XFlash) DA 协议
// 翻译自 penumbra core/src/da/xflash/protocol.rs
// 关键常量:
//   MAGIC = 0xFEEEEEEF（包魔数）
//   DA1 启动同步字节 = 0xC0
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "V5DaProtocol"

/** V5 包魔数 */
private const val V5_MAGIC = 0xFEEEEEEF.toInt()

/** 包类型（DataType） */
enum class DataType(val code: Int) {
    Flow(0x01),
    Command(0x02),
    Status(0x03),
}

/** V5 命令（部分） */
enum class V5Cmd(val code: Int) {
    GetPacketLength(0x00),
    LinkCheck(0x01),
    Shutdown(0x02),
    BootTo(0x03),
    Reboot(0x04),
    DeviceCtrl(0x05),
    Init(0x06),
    SyncSignal(0x07),
    FormatFlash(0x08),
    WriteFlash(0x09),
    ReadFlash(0x0A),
    GetPartitionTable(0x0B),
    DeviceInfo(0x0C),
    Read16(0x0D),
    Write16(0x0E),
    GetError(0x0F),
}

/** 12 字节包头部 */
data class PacketHeader(
    val magic: Int = V5_MAGIC,
    val type: Int,
    val length: Int,
) {
    fun toBytes(): ByteArray {
        val b = ByteArray(12)
        // magic LE
        b[0] = (magic and 0xFF).toByte()
        b[1] = ((magic shr 8) and 0xFF).toByte()
        b[2] = ((magic shr 16) and 0xFF).toByte()
        b[3] = ((magic shr 24) and 0xFF).toByte()
        // type LE
        b[4] = (type and 0xFF).toByte()
        b[5] = ((type shr 8) and 0xFF).toByte()
        b[6] = ((type shr 16) and 0xFF).toByte()
        b[7] = ((type shr 24) and 0xFF).toByte()
        // length LE
        b[8] = (length and 0xFF).toByte()
        b[9] = ((length shr 8) and 0xFF).toByte()
        b[10] = ((length shr 16) and 0xFF).toByte()
        b[11] = ((length shr 24) and 0xFF).toByte()
        return b
    }
}

/**
 * V5 (XFlash) DA 协议实现
 */
class V5DaProtocol(private val port: MtkPort) {

    private var writePacketLen = 0x10000
    private var readPacketLen = 0x10000

    /** 发送数据包（自动加 12 字节头） */
    private fun send(data: ByteArray, type: Int = DataType.Flow.code) {
        val hdr = PacketHeader(type = type, length = data.size)
        port.write(hdr.toBytes())
        if (data.isNotEmpty()) port.write(data)
    }

    /** 读取响应（跳过头部，返回 payload） */
    private fun readResponse(): ByteArray {
        val hdr = port.readExact(12)
        val magic = le32(hdr, 0)
        if (magic != V5_MAGIC) {
            throw IllegalStateException("包魔数错误: 0x%08X".format(magic))
        }
        val len = le32(hdr, 8)
        if (len <= 0 || len > 16 * 1024 * 1024) {
            throw IllegalStateException("包长度异常: $len")
        }
        return port.readExact(len)
    }

    /** 发送命令并读响应 */
    fun sendCommand(cmd: V5Cmd): ByteArray {
        val cmdBytes = ByteArray(4)
        val c = cmd.code
        cmdBytes[0] = (c and 0xFF).toByte()
        cmdBytes[1] = ((c shr 8) and 0xFF).toByte()
        cmdBytes[2] = ((c shr 16) and 0xFF).toByte()
        cmdBytes[3] = ((c shr 24) and 0xFF).toByte()
        send(cmdBytes, DataType.Command.code)
        return readResponse()
    }

    /** 获取包长度（write/read） */
    fun getPacketLength(): Pair<Int, Int> {
        val resp = sendCommand(V5Cmd.GetPacketLength)
        if (resp.size < 8) throw IllegalStateException("GetPacketLength 响应过短")
        writePacketLen = le32(resp, 0)
        readPacketLen = le32(resp, 4)
        Log.i(TAG, "包长度: write=$writePacketLen read=$readPacketLen")
        return Pair(writePacketLen, readPacketLen)
    }

    /** 读分区表（返回 GPT 原始数据） */
    fun getPartitionTable(): ByteArray? {
        return try {
            // GetPartitionTable (0x0B)
            val cmd = ByteArray(4)
            val c = V5Cmd.GetPartitionTable.code
            cmd[0] = (c and 0xFF).toByte()
            send(cmd, DataType.Command.code)
            // 响应可能分多次读
            val resp = readResponse()
            Log.i(TAG, "分区表响应: ${resp.size} 字节")
            resp
        } catch (e: Exception) {
            Log.e(TAG, "getPartitionTable 失败: ${e.message}")
            null
        }
    }

    /** 读取闪存数据 */
    fun readFlash(offset: Long, size: Long): ByteArray? {
        return try {
            // FormatFlash/ReadFlash 参数: storage_type(u32) + partition_type(u32) + addr(u64) + size(u64)
            val params = ByteArray(24)
            // storage_type = 0 (unknown)
            le32Put(params, 0, 0)
            le32Put(params, 4, 0)
            le64Put(params, 8, offset)
            le64Put(params, 16, size)
            val cmd = ByteArray(4)
            val c = V5Cmd.ReadFlash.code
            cmd[0] = (c and 0xFF).toByte()
            send(cmd, DataType.Command.code)
            send(params)
            // 读数据（分块，按 readPacketLen）
            val out = ByteArray(size.toInt())
            var off = 0
            while (off < out.size) {
                val chunk = readResponse()
                System.arraycopy(chunk, 0, out, off, minOf(chunk.size, out.size - off))
                off += chunk.size
                if (chunk.size < readPacketLen) break
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "readFlash 失败: ${e.message}")
            null
        }
    }

    companion object {
        private fun le32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

        private fun le32Put(b: ByteArray, off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte()
            b[off + 1] = ((v shr 8) and 0xFF).toByte()
            b[off + 2] = ((v shr 16) and 0xFF).toByte()
            b[off + 3] = ((v shr 24) and 0xFF).toByte()
        }

        private fun le64Put(b: ByteArray, off: Int, v: Long) {
            for (i in 0 until 8) b[off + i] = ((v shr (i * 8)) and 0xFF).toByte()
        }
    }
}
