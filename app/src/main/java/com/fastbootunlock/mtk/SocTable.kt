// ============================================================
// SocTable.kt — 天玑 SoC 识别表（按 get_hw_code 返回的硬件代码）
// 数据来源: MTK BROM 硬件代码 + 公开资料
// ============================================================
package com.fastbootunlock.mtk

/** 芯片信息 */
data class SocInfo(
    val hwCode: Int,
    val name: String,
    val generation: String,   // V5 / V6
    val year: Int,
)

object SocTable {

    /** 硬件代码 → SoC 信息 */
    private val TABLE: Map<Int, SocInfo> = listOf(
        // ===== 天玑 7 系 =====
        SocInfo(0x0996, "Dimensity 720", "V5", 2020),   // OPPO A72 实测值
        SocInfo(0x6833, "Dimensity 700", "V5", 2020),
        SocInfo(0x6855, "Dimensity 800U", "V5", 2020),
        SocInfo(0x6873, "Dimensity 800", "V5", 2020),
        SocInfo(0x6857, "Dimensity 810", "V5", 2021),
        SocInfo(0x6835, "Dimensity 1080", "V5", 2022),
        SocInfo(0x6877, "Dimensity 900", "V5", 2021),
        SocInfo(0x6879, "Dimensity 920", "V5", 2021),
        SocInfo(0x6878, "Dimensity 7025", "V6", 2023),
        SocInfo(0x6876, "Dimensity 6100+", "V6", 2023),
        // ===== 天玑 8 系 =====
        SocInfo(0x1200, "Dimensity 1200", "V5", 2021),
        SocInfo(0x1203, "Dimensity 1300", "V5", 2022),
        SocInfo(0x1201, "Dimensity 8100", "V5", 2022),
        SocInfo(0x1202, "Dimensity 8200", "V5", 2022),
        SocInfo(0x1205, "Dimensity 8300", "V6", 2023),
        SocInfo(0x1206, "Dimensity 8400", "V6", 2024),
        SocInfo(0x1207, "Dimensity 8500", "V6", 2025),
        // ===== 天玑 9 系 =====
        SocInfo(0x6895, "Dimensity 9000", "V5", 2021),
        SocInfo(0x6897, "Dimensity 9200", "V5", 2022),
        SocInfo(0x6899, "Dimensity 9300", "V6", 2023),
        SocInfo(0x6989, "Dimensity 9300+", "V6", 2024),
        SocInfo(0x6991, "Dimensity 9400", "V6", 2024),
        SocInfo(0x6993, "Dimensity 9500", "V6", 2025),
        // ===== 中低端/平板 =====
        SocInfo(0x6765, "Helio G25", "V5", 2020),
        SocInfo(0x6768, "Helio G35/G37", "V5", 2020),
        SocInfo(0x6769, "Helio G70/G80", "V5", 2020),
        SocInfo(0x6762, "Helio G85", "V5", 2020),
        SocInfo(0x6785, "Helio G95", "V5", 2020),
        SocInfo(0x6795, "Helio P10", "Legacy", 2015),
        SocInfo(0x6797, "Helio X20/X25", "Legacy", 2016),
        SocInfo(0x6883, "Helio G90", "V5", 2019),
        SocInfo(0x6885, "Helio G90T", "V5", 2019),
    ).associateBy { it.hwCode }

    /** 查询芯片 */
    fun lookup(hwCode: Int): SocInfo =
        TABLE[hwCode] ?: SocInfo(hwCode, "Unknown (0x%04X)".format(hwCode), "V5", 0)

    /** 全部已知芯片 */
    fun all(): List<SocInfo> = TABLE.values.toList()
}
