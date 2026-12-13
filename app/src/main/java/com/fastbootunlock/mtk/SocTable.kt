// ============================================================
// SocTable.kt — MTK 芯片表（BROM hw_code -> DA dacode + 协议代际）
// 数据来源: mtkclient/config/brom_config.py（88 条真实映射）
// 重要: BROM 的 hw_code != DA 容器的 hw_code
//   实测 OPPO A72: BROM 0x0996 -> DA 0x6853 (MT6853/D720, XFLASH)
//   实测 S20 Pro:  BROM 0x1236 -> DA 0x1236 (MT6989/D9300+, XML)
// ============================================================
package com.fastbootunlock.mtk

data class SocInfo(
    val hwCode: Int,           // BROM get_hw_code 返回值
    val name: String,
    val generation: String,    // V5(XFLASH) / V6(XML) / Legacy
    val year: Int = 0,
    val daCode: Int = hwCode,  // DA 容器内的芯片代码
)

object SocTable {

    private val TABLE: Map<Int, SocInfo> = listOf(
        SocInfo(0x0907, "MT6983 Dimensity 9000/9000+", "V6", 0, 0x0907),
        SocInfo(0x1129, "MT6855 Dimensity 8100", "V6", 0, 0x1129),
        SocInfo(0x1172, "MT6895 Dimensity 8200", "V6", 0, 0x1172),
        SocInfo(0x1203, "MT6897 Dimensity 8300 Ultra", "V6", 0, 0x1203),
        SocInfo(0x1208, "MT6789/MT8781V MTK Helio G99", "V6", 0, 0x1208),
        SocInfo(0x1209, "MT6835V/ZA MTK Dimensity 6100+", "V6", 0, 0x1209),
        SocInfo(0x1229, "MT6886 Dimensity 7200 Ultra", "V6", 0, 0x1229),
        SocInfo(0x1236, "MT6989W Dimensity 9300 Plus", "V6", 0, 0x1236),
        SocInfo(0x1296, "MT6985 Dimensity 9200/9200+", "V6", 0, 0x1296),
        SocInfo(0x1357, "MT6991 Dimensity 9400 Ultra", "V6", 0, 0x1357),
        SocInfo(0x1375, "MT6878 Dimensity 7300", "V6", 0, 0x1375),
        SocInfo(0x1471, "MT6993 Dimensity 9500", "V6", 0, 0x1471),
        SocInfo(0x6899, "MT6899 Dimensity 8400 Turbo/Ultra", "V6", 0, 0x6899),
        SocInfo(0x0279, "MT6797/MT6767 Helio X23/X25/X27", "V5", 0, 0x6797),
        SocInfo(0x0321, "MT6735/T,MT8735A", "Legacy", 0, 0x6735),
        SocInfo(0x0326, "MT6755/MT6750/M/T/S Helio P10/P15/P18", "V5", 0, 0x6755),
        SocInfo(0x0335, "MT6737M/MT6735G", "Legacy", 0, 0x6735),
        SocInfo(0x0337, "MT6753", "Legacy", 0, 0x6735),
        SocInfo(0x0507, "MT6759 Helio P30", "Legacy", 0, 0x6758),
        SocInfo(0x0551, "MT6757/MT6757D Helio P20", "V5", 0, 0x6757),
        SocInfo(0x0562, "MT6799 Helio X30/X35", "V5", 0, 0x6799),
        SocInfo(0x0571, "MT0571", "Legacy", 0, 0x0571),
        SocInfo(0x0598, "ELBRUS/MT0598", "Legacy", 0, 0x0598),
        SocInfo(0x0601, "MT6750", "V5", 0, 0x6755),
        SocInfo(0x0633, "MT6570/MT8321", "V5", 0, 0x6570),
        SocInfo(0x0688, "MT6758 Helio P30", "V5", 0, 0x6758),
        SocInfo(0x0690, "MT6763 Helio P23", "V5", 0, 0x6763),
        SocInfo(0x0699, "MT6739/MT6731/MT8765", "V5", 0, 0x6739),
        SocInfo(0x0707, "MT6768/MT6769 Helio P65/G85 k68v1", "V5", 0, 0x6768),
        SocInfo(0x0717, "MT6761/MT6762/MT3369/MT8766B/MT8761/AC8259/AC8257 Helio A20/P22/A22/A25/G25", "V5", 0, 0x6761),
        SocInfo(0x0725, "MT6779 Helio P90 k79v1", "V5", 0, 0x6779),
        SocInfo(0x0766, "MT6765/MT8768t Helio P35/G35", "V5", 0, 0x6765),
        SocInfo(0x0788, "MT6771/MT8385/MT8183/MT8666 Helio P60/P70/G80", "V5", 0, 0x6771),
        SocInfo(0x0813, "MT6785 Helio G90", "V5", 0, 0x6785),
        SocInfo(0x0816, "MT6885/MT6883/MT6889/MT6880/MT6890 Dimensity 1000L/1000", "V5", 0, 0x6885),
        SocInfo(0x0886, "MT6873 Dimensity 800/820 5G", "V5", 0, 0x6873),
        SocInfo(0x0908, "MT8696", "V5", 0, 0x8696),
        SocInfo(0x0930, "MT8195 Chromebook", "V5", 0, 0x8195),
        SocInfo(0x0950, "MT6891/MT6893 Dimensity 1200", "V5", 0, 0x6893),
        SocInfo(0x0959, "MT6877/MT6877V/MT8791N Dimensity 900/1080/7050", "V5", 0, 0x6877),
        SocInfo(0x0989, "MT6833 Dimensity 700 5G k6833", "V5", 0, 0x6833),
        SocInfo(0x0992, "MT6880/MT6890 Modem", "V5", 0, 0x0992),
        SocInfo(0x0996, "MT6853 Dimensity 720 5G", "V5", 0, 0x6853),
        SocInfo(0x1066, "MT6781 Helio G96", "V5", 0, 0x6781),
        SocInfo(0x2523, "MT2523", "Legacy", 0, 0x2523),
        SocInfo(0x2601, "MT2601", "Legacy", 0, 0x2601),
        SocInfo(0x2625, "MT2625", "Legacy", 0, 0x2625),
        SocInfo(0x3967, "MT3967", "Legacy", 0, 0x3967),
        SocInfo(0x5932, "MT5932", "Legacy", 0, 0x5932),
        SocInfo(0x6225, "MT6225", "Legacy", 0, 0x6225),
        SocInfo(0x6226, "MT6226", "Legacy", 0, 0x6226),
        SocInfo(0x6236, "MT6236", "Legacy", 0, 0x6236),
        SocInfo(0x6238, "MT6238", "Legacy", 0, 0x6238),
        SocInfo(0x6253, "MT6253", "Legacy", 0, 0x6253),
        SocInfo(0x6255, "MT6255", "Legacy", 0, 0x6255),
        SocInfo(0x6256, "MT6256", "Legacy", 0, 0x6256),
        SocInfo(0x625A, "MT625a", "Legacy", 0, 0x625A),
        SocInfo(0x6261, "MT6261/MT2503", "Legacy", 0, 0x6261),
        SocInfo(0x6268, "MT6268", "Legacy", 0, 0x6268),
        SocInfo(0x6270, "MT6270", "Legacy", 0, 0x6270),
        SocInfo(0x6276, "MT6276", "Legacy", 0, 0x6276),
        SocInfo(0x6291, "MT6291", "Legacy", 0, 0x6291),
        SocInfo(0x6516, "MT6516", "Legacy", 0, 0x6516),
        SocInfo(0x6571, "MT6571", "Legacy", 0, 0x6571),
        SocInfo(0x6572, "MT6572", "Legacy", 0, 0x6572),
        SocInfo(0x6573, "MT6573/MT6260", "Legacy", 0, 0x6573),
        SocInfo(0x6575, "MT6575/MT8317", "Legacy", 0, 0x6575),
        SocInfo(0x6577, "MT6577", "Legacy", 0, 0x6577),
        SocInfo(0x6580, "MT6580", "Legacy", 0, 0x6580),
        SocInfo(0x6582, "MT6582/MT6574/MT8382", "Legacy", 0, 0x6582),
        SocInfo(0x6583, "MT6583/6589", "Legacy", 0, 0x6583),
        SocInfo(0x6592, "MT6592/MT8392", "Legacy", 0, 0x6592),
        SocInfo(0x6595, "MT6595", "Legacy", 0, 0x6595),
        SocInfo(0x6752, "MT6752", "Legacy", 0, 0x6752),
        SocInfo(0x6795, "MT6795 Helio X10", "Legacy", 0, 0x6795),
        SocInfo(0x7682, "MT7682", "Legacy", 0, 0x7682),
        SocInfo(0x7686, "MT7686", "Legacy", 0, 0x7686),
        SocInfo(0x8127, "MT8127/MT3367/AC8227L", "Legacy", 0, 0x8127),
        SocInfo(0x8135, "MT8135", "Legacy", 0, 0x8135),
        SocInfo(0x8163, "MT8163", "Legacy", 0, 0x8163),
        SocInfo(0x8167, "MT8167/MT8516/MT8362", "V5", 0, 0x8167),
        SocInfo(0x8168, "MT8168/MT6357", "V5", 0, 0x8168),
        SocInfo(0x8172, "MT8173", "Legacy", 0, 0x8173),
        SocInfo(0x8176, "MT8176", "Legacy", 0, 0x8173),
        SocInfo(0x8512, "MT8512", "V5", 0, 0x8512),
        SocInfo(0x8518, "MT8518 VoiceAssistant", "V5", 0, 0x8518),
        SocInfo(0x8590, "MT8590/MT7683/MT8521/MT7623", "Legacy", 0, 0x8590),
        SocInfo(0x8695, "MT8695", "V5", 0, 0x8695),
    ).associateBy { it.hwCode }

    fun lookup(hwCode: Int): SocInfo =
        TABLE[hwCode] ?: SocInfo(hwCode, "Unknown (0x%04X)".format(hwCode), "V5", 0, hwCode)

    fun all(): List<SocInfo> = TABLE.values.toList()
}
