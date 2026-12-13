package com.fastbootunlock.mtk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val ACTION_USB_PERMISSION = "com.fastbootunlock.mtk.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView
    private lateinit var manager: MtkDeviceManager
    private val scope = CoroutineScope(Dispatchers.IO)

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                scope.launch { doConnect(device) }
            } else log("USB 权限被拒绝")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusText = TextView(this).apply { textSize = 13f; setPadding(40, 80, 40, 40) }
        setContentView(ScrollView(this).apply { addView(statusText) })
        statusText.text = "MTK PreTool v1.9\n\n初始化..."
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        manager = MtkDeviceManager(usbManager)

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(permissionReceiver, filter)

        scope.launch { scan() }
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        runOnUiThread { statusText.append("\n$msg") }
    }

    private fun scan() {
        log("\n== 扫描 MTK 设备 ==")
        val devices = manager.scan()
        log("找到 ${devices.size} 个设备")
        devices.forEach { dev ->
            log("VID=0x%04X PID=0x%04X".format(dev.vendorId, dev.productId))
            if (usbManager.hasPermission(dev)) scope.launch { doConnect(dev) }
            else {
                val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
                usbManager.requestPermission(dev, pi)
            }
        }
        if (devices.isEmpty()) log("未找到设备\n请检查：\n1. USB-OTG 连接\n2. 目标设备是否在 BROM/preloader 模式")
    }

    private fun doConnect(device: UsbDevice) {
        log("\n== 连接设备 ==")
        when (val state = manager.connect(device)) {
            is ConnectionState.Connected -> {
                log("握手成功 ✓")
                log("芯片: ${state.soc.name}")
                log("硬件代码: 0x%04X".format(state.hwCode))
                log("代际: ${state.soc.generation}")
                val v = manager.readVersion()
                if (v != null) log("版本: hw=${v.first} sw=${v.second}")
                log("\nDA 文件: ${manager.daFileName(state.soc)}")
                log("准备就绪（DA 上传待启用）")
                // M3: 按代际选择协议
                try {
                    // 先测试 DA 容器解析
                    try {
                        val daBytes = assets.open("da/MTK_DA_V5.bin").readBytes()
                        val info = DaContainer.parse(daBytes)
                        if (!info.valid) log("解析失败原因: ${info.error}")
                        log("DA 容器: ${info.daCount} 条目")
                        val entry = DaContainer.findEntry(daBytes, state.soc.daCode)
                        if (entry != null) {
                            log("找到芯片 DA: hw=0x%04X regions=${'$'}{entry.regionCount}".format(entry.hwCode))
                            val da1 = DaContainer.extractDa1(daBytes, entry)
                            val da2 = DaContainer.extractDa2(daBytes, entry)
                            log("DA1=${'$'}{da1?.size ?: 0} DA2=${'$'}{da2?.size ?: 0}")
                        } else log("DA 容器里没有 0x%04X".format(state.soc.daCode))
                    } catch (e: Exception) {
                        log("DA 解析失败: ${'$'}{e.message}")
                    }
                    if (state.soc.generation == "V6") {
                        log("使用 V6 (XML) 协议")
                        val v6 = V6DaProtocol(state.port)
                        // 1) BROM 层：查询硬件信息 + 安全状态
                        val hw = v6.bromGetHwInfo()
                        if (hw != null) {
                            log("BROM 信息: $hw")
                            log("需要授权: ${if (hw.needAuth) "是" else "否"}")
                            if (hw.socId.isNotEmpty()) log("SoC ID: ${hw.socId.take(32)}")
                        } else log("BROM GET-HW-INFO 无响应（可能不支持 XML）")
                        // 2) DA 层：会话 + 支持命令
                        if (v6.cmdStart()) {
                            log("V6 会话建立 ✓")
                            val sup = v6.hostSupportedCommands()
                            log("支持命令: ${sup.take(200)}")
                            v6.cmdEnd()
                        } else log("V6 CMD:START 失败")
                    } else {
                        log("使用 V5 (XFlash) 协议")
                        val v5 = V5DaProtocol(state.port)
                        val pt = v5.getPacketLength()
                        log("包长度: write=${pt.first} read=${pt.second}")
                        val table = v5.getPartitionTable()
                        if (table != null) log("分区表读取成功: ${table.size} 字节")
                        else log("分区表读取失败")
                    }
                } catch (e: Exception) {
                    log("协议测试失败: ${e.message}")
                }
                // M3: DA 上传（暂不自动执行，需要手动触发）
            }
            is ConnectionState.Error -> log("错误: ${state.message}")
            else -> log("未知状态")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
        manager.disconnect()
    }
}
