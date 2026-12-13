// ============================================================
// DaContainer.kt — MTK_AllInOne_DA 容器解析器（精确版）
// 格式来源: hacc crate (shomykohai/hacc) src/da.rs
// 结构:
//   DaHeader (108字节): id[32] + desc[64] + version u32 + magic u32(0x22668899) + da_count u32
//   DaEntry: magic u16 + hw_code u16 + hw_sub u16 + hw_ver u16 + sw_ver u16
//            + reserved u16 + feature_set u32 + entry_index u16 + region_count u16
//            + regions[10] (每个20字节: offset u32 + length u32 + addr u32 + region_len u32 + sig_len u32)
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaContainer"

/** DA 区域 */
data class DaRegion(
    val offset: Int,
    val length: Int,
    val addr: Long,
    val regionLength: Int,
    val sigLen: Int,
)

/** DA 条目（对应一个芯片） */
data class DaEntry(
    val hwCode: Int,
    val hwSubCode: Int,
    val hwVer: Int,
    val swVer: Int,
    val regionCount: Int,
    val regions: List<DaRegion>,
)

/** 解析结果 */
data class DaContainerInfo(
    val valid: Boolean,
    val daCount: Int,
    val entries: List<DaEntry>,
    val error: String? = null,
)

object DaContainer {

    private const val HEADER_ID = "MTK_DOWNLOAD_AGENT"
    private const val DA_MAGIC = 0x22668899L
    private const val HEADER_SIZE = 108
    private const val MAX_REGIONS = 10
    private const val REGION_SIZE = 20
    private const val ENTRY_FIXED_SIZE = 20  // 到 region_count 的固定部分

    /** 解析 DA 容器 */
    fun parse(data: ByteArray): DaContainerInfo {
        if (data.size < HEADER_SIZE) {
            return DaContainerInfo(false, 0, emptyList(), "文件太小")
        }
        // 验证 id
        val id = String(data, 0, 32, Charsets.US_ASCII).trimEnd('\u0000')
        if (id != HEADER_ID) {
            return DaContainerInfo(false, 0, emptyList(), "id 不匹配: $id")
        }
        // 头部布局: id[32] + desc[64] = 96, 然后 version(96) + magic(100) + daCount(104)
        val version = le32(data, 96)
        val magic = le32(data, 100).toLong() and 0xFFFFFFFFL
        if (magic != DA_MAGIC) {
            return DaContainerInfo(false, 0, emptyList(), "magic 错误: 0x%08X".format(magic))
        }
        val daCount = le32(data, 104)
        Log.i(TAG, "容器有效: version=$version magic=0x%08X 条目=$daCount 大小=${data.size}".format(magic))

        val entries = mutableListOf<DaEntry>()
        var pos = HEADER_SIZE
        repeat(daCount) {
            if (pos + ENTRY_FIXED_SIZE > data.size) return@repeat
            val hwCode = le16(data, pos + 2)
            val hwSub = le16(data, pos + 4)
            val hwVer = le16(data, pos + 6)
            val swVer = le16(data, pos + 8)
            val regionCount = le16(data, pos + 18)
            val regions = mutableListOf<DaRegion>()
            var rpos = pos + ENTRY_FIXED_SIZE
            // 条目固定 220 字节 = 20 固定 + 10 区域槽
            repeat(minOf(regionCount, MAX_REGIONS)) {
                if (rpos + REGION_SIZE > data.size) return@repeat
                regions.add(DaRegion(
                    offset = le32(data, rpos),
                    length = le32(data, rpos + 4),
                    addr = le32(data, rpos + 8).toLong() and 0xFFFFFFFFL,
                    regionLength = le32(data, rpos + 12),
                    sigLen = le32(data, rpos + 16),
                ))
                rpos += REGION_SIZE
            }
            entries.add(DaEntry(hwCode, hwSub, hwVer, swVer, regionCount, regions))
            pos += 220  // 固定条目大小
        }
        Log.i(TAG, "解析到 ${entries.size} 个条目")
        return DaContainerInfo(true, daCount, entries)
    }

    /** 按芯片代码找 DA 条目 */
    fun findEntry(data: ByteArray, hwCode: Int): DaEntry? {
        val info = parse(data)
        if (!info.valid) return null
        return info.entries.firstOrNull { it.hwCode == hwCode }
    }

    /** 提取 DA1 数据（region 0 或 1） */
    fun extractDa1(data: ByteArray, entry: DaEntry): ByteArray? {
        if (entry.regions.isEmpty()) return null
        val idx = if (entry.regionCount == 2) 0 else 1
        val r = entry.regions.getOrNull(idx) ?: return null
        val end = r.offset + r.regionLength
        if (end > data.size) return null
        return data.copyOfRange(r.offset, end)
    }

    /** 提取 DA2 数据 */
    fun extractDa2(data: ByteArray, entry: DaEntry): ByteArray? {
        if (entry.regions.size < 2) return null
        val idx = if (entry.regionCount == 2) 1 else 2
        val r = entry.regions.getOrNull(idx) ?: return null
        val end = r.offset + r.regionLength
        if (end > data.size) return null
        return data.copyOfRange(r.offset, end)
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or
        ((b[off + 3].toInt() and 0xFF) shl 24)
}
