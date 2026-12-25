// ============================================================
// MtkDeviceManager.kt — MTK 设备管理器（高层封装）
// 负责：设备检测 → 握手 → 芯片识别 → DA 选择
// ============================================================
package com.fastbootunlock.mtk

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log

private const val TAG = "MtkDeviceManager"

/** 连接状态 */
sealed class ConnectionState {
    object Idle : ConnectionState()
    data class DeviceFound(val dev: UsbDevice) : ConnectionState()
    data class Connected(val port: AndroidUsbPort, val soc: SocInfo, val hwCode: Int) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

/** V6/Preloader 的 USB CDC 串口参数（可在终端用 cdc 命令调整） */
object UsbCdcConfig {
    data class Cfg(
        val baud: Int = 921600,
        val dataBits: Int = 8,
        val stopBits: Int = 1,   // 1 / 1.5(15) / 2
        val parity: Int = 0,     // 0 无 1 奇 2 偶 3 mark 4 space
        val dtr: Boolean = true,
        val rts: Boolean = true,
    )

    /** 不可变快照，一次性替换，避免多字段并发读到混合值 */
    @Volatile var cfg: Cfg = Cfg()

    fun apply(p: AndroidUsbPort, interfaceId: Int = 0): Boolean =
        p.cdcInit(interfaceId, cfg.baud, cfg.dataBits, cfg.stopBits, cfg.parity, cfg.dtr, cfg.rts)

    override fun toString(): String = cfg.toString()
}

/**
 * MTK 设备管理器
 * 用法:
 *   val mgr = MtkDeviceManager(usbManager)
 *   mgr.scan()            // 扫描设备
 *   mgr.connect(device)   // 连接并握手
 *   mgr.identify()        // 读芯片 ID
 */
class MtkDeviceManager(private val usbManager: UsbManager) {

    private var port: AndroidUsbPort? = null
    private var protocol: PlProtocol? = null

    /** 扫描已连接的 MTK 设备 */
    fun scan(): List<UsbDevice> =
        usbManager.deviceList.values.filter { it.vendorId == 0x0E8D }

    /** 连接设备并握手 */
    fun connect(device: UsbDevice): ConnectionState {
        android.util.Log.i("MtkDeviceManager", "connect() deviceId=${device.deviceId} pid=0x%04X".format(device.productId))
        // 先释放旧连接，避免 fd 泄漏
        try { port?.let { p0 -> p0.transaction { p0.close() } } } catch (_: Exception) {}
        port = null
        protocol = null
        val p = AndroidUsbPort.open(usbManager, device)
            ?: return ConnectionState.Error("无法打开端口（检查权限/端点）")
        port = p
        Log.i(TAG, "端口打开: ${p.connectionType}")

        // 握手前也下发一次 CDC 线路设置（mtkclient: Port.py run_handshake 开头就做）
        runCatching { UsbCdcConfig.apply(p) }
        Thread.sleep(20)
        val pl = PlProtocol(p)
        if (!pl.handshake()) {
            p.close()
            port = null
            return ConnectionState.Error("握手失败")
        }
        Log.i(TAG, "握手成功")
        protocol = pl

        val hw = pl.getHwCode() ?: run {
            p.close(); port = null
            return ConnectionState.Error("读取芯片 ID 失败")
        }
        // CDC-ACM 线路状态：Preloader/V6 设备必须先设线路参数 + RTS，否则写类命令被拒
        runCatching { UsbCdcConfig.apply(p) }
        Thread.sleep(50)
        val soc = SocTable.lookup(hw)
        Log.i(TAG, "芯片: ${soc.name} (0x%04X)".format(hw))

        return ConnectionState.Connected(p, soc, hw)
    }

    /** 读芯片版本 */
    fun readVersion(): Triple<Int, Int, Int>? = protocol?.getHwSwVer()

    /** 获取 DA 文件名（按芯片代际） */
    fun daFileName(soc: SocInfo): String = when {
        soc.daCode == 0x1236 -> "DA_BR_MT6989.bin"        // MT6989 官方签名
        soc.daCode == 0x6853 -> "DA_MT6853_OFFICIAL.bin"  // MT6853 官方签名（SPFT v5.2208）
        soc.generation == "V5" -> "MTK_DA_V5.bin"
        soc.generation == "V6" -> "MTK_DA_V6.bin"
        else -> "MTK_DA_V5.bin"
    }

    /** 可选：覆盖 DA 文件（测试用，如 DA_BR.bin） */
    var daOverride: String? = null

    /**
     * 上传 DA 并进入 DA 模式（完整流程）
     *
     * 1. 读 assets DA 容器 → 解析 → 按 soc.daCode 找条目
     * 2. 提取 DA1（regions[1]）→ sendDa → jumpDa
     * 3. V5: 读 0xC0 → SYNC → SETUP_ENV → SETUP_HW_INIT → bootTo(DA2)
     *    V6: 等 CMD:START → 初始化序列
     */
    fun uploadDa(daBytes: ByteArray, soc: SocInfo, authBytes: ByteArray? = null, progress: (String) -> Unit = {}): Boolean {
        val p = port ?: run { progress("端口未连接"); return false }
        progress("DA 容器: ${daBytes.size} 字节")

        val entry = DaContainer.findEntry(daBytes, soc.daCode)
        if (entry == null) {
            progress("容器里没有芯片 0x%04X".format(soc.daCode))
            return false
        }
        val r0chk = entry.regions.getOrNull(if (entry.regionCount == 2) 0 else 1)
        if (r0chk != null && r0chk.length - r0chk.sigLen != r0chk.startOffset)
            progress("警告: 容器条目自校验不符 len-sig=%d start=%d".format(r0chk.length - r0chk.sigLen, r0chk.startOffset))
        val da1 = DaContainer.extractDa1(daBytes, entry)
        val da2 = DaContainer.extractDa2(daBytes, entry)
        if (da1 == null) { progress("DA1 提取失败"); return false }
        val r1 = entry.regions.getOrNull(if (entry.regionCount == 2) 0 else 1)
        val r2 = entry.regions.getOrNull(if (entry.regionCount == 2) 1 else 2)
        progress("DA1=${da1.size} @0x%08X sig=%d".format(r1?.addr ?: 0, r1?.sigLen ?: 0))

        val loader = DaLoader(p)
        val addr1 = r1!!.addr
        val sig1 = r1!!.sigLen

        // 整条流程一个事务：SEND_DA → JUMP_DA → DA 启动握手（中间不留缝）
        val ok = p.transaction {
            // BROM 且 DAA 开启：先 0xE2 发 auth（在 SEND_DA 之前，对照 mtkclient）
            if (authBytes != null && p.connectionType == ConnectionType.BROM) {
                progress("发送 auth（0xE2）${authBytes.size} 字节...")
                val authProto = PlProtocol(p)
                val okAuth = authProto.sendAuth(authBytes)
                progress(if (okAuth) "auth 已接受 ✓" else "auth 未接受: ${authProto.authError}（继续尝试 DA）")
                if (okAuth) progress(loader.probeSlaAfterAuth())
            }
            if (!loader.sendDa(da1, addr1, sig1)) { progress("DA1 上传失败"); return@transaction false }
            progress("DA1 已上传，跳转中...")
            Thread.sleep(100)
            if (!loader.jumpDa(addr1)) { progress("JUMP_DA 失败"); return@transaction false }
            when (soc.generation) {
                "V6" -> {
                    if (!loader.bootDaV6()) { progress("V6 DA 启动失败"); return@transaction false }
                    progress("V6 DA1 已启动 ✓")
                    val d2 = da2
                    val reg2 = r2
                    if (d2 != null && reg2 != null) {
                        val stripped = if (reg2.sigLen in 1 until d2.size)
                            d2.copyOfRange(0, d2.size - reg2.sigLen) else d2
                        progress("加载 DA2 ${stripped.size} 字节 → 0x%08X".format(reg2.addr))
                        if (!V6DaProtocol(p).loadDa2(stripped, reg2.addr.toLong() and 0xFFFFFFFFL)) {
                            progress("DA2 加载失败"); return@transaction false
                        }
                        progress("DA2 已加载 ✓")
                    }
                }
                else -> {
                    if (!loader.bootDaV5()) { progress("V5 DA1 启动失败"); return@transaction false }
                    progress("DA1 已启动 ✓")
                    val d2 = da2
                    val reg2 = r2
                    if (d2 != null && reg2 != null) {
                        progress("上传 DA2 (${d2.size} 字节) → 0x%08X".format(reg2.addr))
                        if (!V5DaProtocol(p).bootTo(reg2.addr.toLong() and 0xFFFFFFFFL, d2)) {
                            progress("DA2 上传失败"); return@transaction false
                        }
                        progress("DA2 已加载 ✓")
                    }
                }
            }
            true
        }
        return ok
    }

    /** 进入 DA 模式后，BROM 协议对象失效，清掉避免误发 0xFD */
    fun invalidateBromProtocol() { protocol = null }

    /** 当前 Preloader 协议对象（keep-alive 用） */
    fun protocolOrNull(): PlProtocol? = protocol

    /** 当前端口（终端命令用） */
    fun activePortOrNull(): AndroidUsbPort? = port

    /** 断开 */
    fun disconnect() {
        port?.close()
        port = null
        protocol = null
    }
}
