// ============================================================
// DaContainer.kt — MTK_AllInOne_DA 容器解析器
// 结构（基于 MTK_DA_V5.bin 实测）:
//   [0x00] "MTK_DOWNLOAD_AGENT" 总头
//   [0x??] 多个模块块: "MMM\x01" + \x38\0\0\0 + "FILE_INFO" + ...
//   每个模块块后有 ARM 代码段（DA 本体）
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "DaContainer"

/** 容器中的单个 DA 模块 */
data class DaModule(
    val offset: Int,
    val size: Int,
    val isFileInfo: Boolean,
)

/** 解析结果 */
data class DaParseResult(
    val valid: Boolean,
    val totalSize: Int,
    val modules: List<DaModule>,
    val error: String? = null,
)

/**
 * MTK_AllInOne_DA 容器解析器
 *
 * 已知事实（实测 MTK_DA_V5.bin）:
 * - 头部 16 字节: "MTK_DOWNLOAD_AGENT"
 * - 模块魔数: 0x4D4D4D01 ("MMM\x01") 或 0x4D4D4D00 ("MMM\x00")
 * - FILE_INFO 块: "38 00 00 00" + "FILE_INFO"
 * - 每个芯片的 DA = 若干模块的组合
 */
object DaContainer {

    private val MAGIC_HEADER = "MTK_DOWNLOAD_AGENT".toByteArray()
    private val MAGIC_MMM = byteArrayOf(0x4D, 0x4D, 0x4D)         // "MMM"
    private val MAGIC_FILE_INFO = "FILE_INFO".toByteArray()

    /** 验证是否是 MTK DA 容器 */
    fun isValid(data: ByteArray): Boolean {
        if (data.size < 32) return false
        for (i in MAGIC_HEADER.indices) {
            if (data[i] != MAGIC_HEADER[i]) return false
        }
        return true
    }

    /** 解析容器结构 */
    fun parse(data: ByteArray): DaParseResult {
        if (!isValid(data)) {
            return DaParseResult(false, data.size, emptyList(), "头部魔数不匹配（不是 MTK DA 容器）")
        }
        Log.i(TAG, "容器有效: ${data.size} 字节")

        val modules = mutableListOf<DaModule>()

        // 扫描所有 "MMM" 块（4D 4D 4D 0x00 或 0x01）
        var i = 0
        while (i < data.size - 8) {
            if (data[i] == MAGIC_MMM[0] && data[i + 1] == MAGIC_MMM[1] && data[i + 2] == MAGIC_MMM[2]) {
                val subType = data[i + 3].toInt() and 0xFF
                // 检查是否是 FILE_INFO 块
                val hasFileInfo = i + 16 < data.size &&
                    data[i + 8] == 'F'.code.toByte() &&
                    data[i + 9] == 'I'.code.toByte() &&
                    data[i + 10] == 'L'.code.toByte() &&
                    data[i + 11] == 'E'.code.toByte()

                if (hasFileInfo) {
                    modules.add(DaModule(i, 0, true))
                    Log.d(TAG, "MMM 模块 @ 0x%x (sub=%d, FILE_INFO)".format(i, subType))
                }
                i += 4
            } else {
                i++
            }
        }

        Log.i(TAG, "找到 ${modules.size} 个候选模块")
        return DaParseResult(true, data.size, modules)
    }

    /**
     * 查找指定芯片的 DA（TODO: 精确的 hw_code 匹配需要完整的容器格式）
     * 当前版本返回整个容器（供上层按 hw_code 匹配后使用）
     */
    fun findForChip(data: ByteArray, hwCode: Int): ByteArray? {
        if (!isValid(data)) return null
        // TODO: 实现 hw_code 匹配逻辑（需要知道容器索引表格式）
        Log.i(TAG, "查找芯片 0x%04X 的 DA（当前返回全体）".format(hwCode))
        return data
    }
}
