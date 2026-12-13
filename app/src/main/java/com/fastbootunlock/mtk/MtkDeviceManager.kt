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
        val p = AndroidUsbPort.open(usbManager, device)
            ?: return ConnectionState.Error("无法打开端口（检查权限/端点）")
        port = p
        Log.i(TAG, "端口打开: ${p.connectionType}")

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
        val soc = SocTable.lookup(hw)
        Log.i(TAG, "芯片: ${soc.name} (0x%04X)".format(hw))

        return ConnectionState.Connected(p, soc, hw)
    }

    /** 读芯片版本 */
    fun readVersion(): Triple<Int, Int, Int>? = protocol?.getHwSwVer()

    /** 获取 DA 文件名（按芯片代际） */
    fun daFileName(soc: SocInfo): String = when (soc.generation) {
        "V5" -> "MTK_DA_V5.bin"
        "V6" -> "MTK_DA_V6.bin"
        else -> "MTK_DA_V5.bin"  // 老芯片先用 V5
    }

    /** 上传 DA（M3 核心，谨慎调用） */
    fun uploadDa(context: Context, soc: SocInfo): Boolean {
        val p = port ?: return false
        val daName = daFileName(soc)
        val daBytes = try {
            context.assets.open("da/$daName").readBytes()
        } catch (e: Exception) {
            Log.e(TAG, "读取 DA assets 失败: ${e.message}")
            return false
        }
        Log.i(TAG, "DA: $daName (${daBytes.size} 字节), 目标: ${soc.name}")
        return DaLoader(p).uploadAndBoot(daBytes)
    }

    /** 断开 */
    fun disconnect() {
        port?.close()
        port = null
        protocol = null
    }
}
