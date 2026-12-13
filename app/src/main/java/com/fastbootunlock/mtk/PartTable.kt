// ============================================================
// PartTable.kt — 解析 DA 返回的分区表（GPT/EMMC 通用）
// 结构：每个条目 0x38 字节，name[0x24] + 其它字段；末尾跟总条目数
// ============================================================
package com.fastbootunlock.mtk

data class PartInfo(
    val name: String,
    val start: Long,
    val size: Long,
    val index: Int,
)

object PartTable {

    /** 从 DA 原始返回里切出分区名与起止（按 mtkclient 的 0x38 步长） */
    fun parse(raw: ByteArray): List<PartInfo> {
        if (raw.size < 0x38) return emptyList()
        val list = mutableListOf<PartInfo>()
        var off = 0
        var idx = 0
        while (off + 0x38 <= raw.size) {
            val nameEnd = (off until off + 0x24).firstOrNull {
                raw[it] == 0.toByte()
            } ?: (off + 0x24)
            val name = String(raw, off, nameEnd - off, Charsets.UTF_8).trim()
            if (name.isEmpty() || name.any { it.code !in 0x20..0x7E }) { off += 0x38; continue }
            // mtkclient: 0x24 处是 start(4) / 0x28 处是 size(4)? 先按常见布局读
            val start = le32(raw, off + 0x24).toLong() and 0xFFFFFFFFL
            val size = le32(raw, off + 0x28).toLong() and 0xFFFFFFFFL
            list.add(PartInfo(name, start, size, idx++))
            off += 0x38
        }
        return list
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    fun humanSize(v: Long): String = when {
        v >= 1L shl 30 -> "%.2f GB".format(v / (1L shl 30).toDouble())
        v >= 1L shl 20 -> "%.1f MB".format(v / (1L shl 20).toDouble())
        v >= 1L shl 10 -> "%.1f KB".format(v / (1L shl 10).toDouble())
        else -> "$v B"
    }
}
