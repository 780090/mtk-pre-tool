// ============================================================
// DaContainer.kt — MTK_AllInOne_DA 容器解析
// 格式来源: mtkclient/Library/DA/daconfig.py（EntryRegion/DA 类）
//   头部 0x68(104) 字节 + da_count(u32 LE @104)  → 总计 108
//   条目步长 0xDC(220) = 20 固定头 + 10 区域槽 × 20
//   区域字段: m_buf(off) / m_len(含签名总长) / m_start_addr / m_start_offset / m_sig_len
//   ⚠️ 切片长度用 m_len（不是 m_len - sig_len）
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaContainer"

/** 区域（对应 mtkclient EntryRegion）*/
data class DaRegion(
    val offset: Int,        // m_buf
    val length: Int,        // m_len（含签名）
    val addr: Int,          // m_start_addr（加载地址）
    val startOffset: Int,   // m_start_offset
    val sigLen: Int,        // m_sig_len
)

/** 条目（对应 mtkclient DA）*/
data class DaEntry(
    val hwCode: Int,
    val hwSubCode: Int,
    val hwVer: Int,
    val swVer: Int,
    val regionCount: Int,
    val regions: List<DaRegion>,
)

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
    private const val ENTRY_SIZE = 220      // 0xDC
    private const val MAX_REGIONS = 10
    private const val REGION_SIZE = 20
    private const val MAX_DA_COUNT = 4096   // 合理性上限

    fun parse(data: ByteArray): DaContainerInfo {
        if (data.size < HEADER_SIZE) return DaContainerInfo(false, 0, emptyList(), "文件太小")
        val id = String(data, 0, 32, Charsets.US_ASCII).trimEnd('\u0000')
        if (id != HEADER_ID) return DaContainerInfo(false, 0, emptyList(), "id 不匹配: $id")

        val version = le32(data, 96)
        val magic = le32(data, 100).toLong() and 0xFFFFFFFFL
        if (magic != DA_MAGIC) {
            return DaContainerInfo(false, 0, emptyList(),
                "magic 错误: 0x%08X（期望 0x%08X）".format(magic, DA_MAGIC))
        }
        val daCount = le32(data, 104)
        if (daCount <= 0 || daCount > MAX_DA_COUNT) {
            return DaContainerInfo(false, 0, emptyList(), "da_count 异常: $daCount")
        }
        Log.i(TAG, "容器有效: version=$version 条目=$daCount 大小=${data.size}")

        val entries = ArrayList<DaEntry>(daCount)
        var pos = HEADER_SIZE
        for (i in 0 until daCount) {
            if (pos + REGION_SIZE > data.size) break
            val em = le16(data, pos)
            if (em != 0xDADA) {
                Log.w(TAG, "条目 $i magic=0x%04X 非 0xDADA，停止解析".format(em))
                break
            }
            val hw = le16(data, pos + 2)
            val sub = le16(data, pos + 4)
            val hwv = le16(data, pos + 6)
            val swv = le16(data, pos + 8)
            val rc = le16(data, pos + 18)
            val regions = ArrayList<DaRegion>(minOf(rc, MAX_REGIONS))
            var rp = pos + REGION_SIZE
            for (r in 0 until minOf(rc, MAX_REGIONS)) {
                if (rp + REGION_SIZE > data.size) break
                regions.add(DaRegion(
                    offset = le32(data, rp),
                    length = le32(data, rp + 4),
                    addr = le32(data, rp + 8),
                    startOffset = le32(data, rp + 12),
                    sigLen = le32(data, rp + 16),
                ))
                rp += REGION_SIZE
            }
            entries.add(DaEntry(hw, sub, hwv, swv, rc, regions))
            pos += ENTRY_SIZE
        }
        Log.i(TAG, "解析到 ${entries.size} 条目")
        return DaContainerInfo(true, daCount, entries)
    }

    fun findEntry(data: ByteArray, hwCode: Int): DaEntry? =
        parse(data).entries.firstOrNull { it.hwCode == hwCode }

    /** 提取 DA1（region_count==2 用 [0]，否则 [1]）*/
    fun extractDa1(data: ByteArray, e: DaEntry): ByteArray? =
        slice(data, e.regions.getOrNull(if (e.regionCount == 2) 0 else 1))

    /** 提取 DA2（region_count==2 用 [1]，否则 [2]）*/
    fun extractDa2(data: ByteArray, e: DaEntry): ByteArray? =
        slice(data, e.regions.getOrNull(if (e.regionCount == 2) 1 else 2))

    /** 按 m_len 切片（含签名），并做边界校验 */
    private fun slice(data: ByteArray, r: DaRegion?): ByteArray? {
        if (r == null) return null
        if (r.offset < 0 || r.length <= 0) return null
        if (r.offset.toLong() + r.length.toLong() > data.size.toLong()) {
            Log.w(TAG, "区域越界: off=0x%X len=0x%X size=0x%X".format(r.offset, r.length, data.size))
            return null
        }
        return data.copyOfRange(r.offset, r.offset + r.length)
    }

    private fun le16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
        ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
}
