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
        statusText.text = "MTK PreTool v2.5\n\n初始化..."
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
                    // ===== 1) DA 容器解析 =====
                    var da1: ByteArray? = null
                    var da2: ByteArray? = null
                    var r1: DaRegion? = null
                    var r2: DaRegion? = null
                    try {
                        val daBytes = assets.open("da/MTK_DA_V5.bin").readBytes()
                        val info = DaContainer.parse(daBytes)
                        if (!info.valid) log("解析失败: ${info.error}")
                        log("DA 容器: ${info.daCount} 条目")
                        val entry = DaContainer.findEntry(daBytes, state.soc.daCode)
                        if (entry != null) {
                            log("找到芯片 DA: hw=0x%04X regions=%d".format(entry.hwCode, entry.regionCount))
                            da1 = DaContainer.extractDa1(daBytes, entry)
                            da2 = DaContainer.extractDa2(daBytes, entry)
                            r1 = entry.regions.getOrNull(if (entry.regionCount == 2) 0 else 1)
                            r2 = entry.regions.getOrNull(if (entry.regionCount == 2) 1 else 2)
                            log("DA1=${da1?.size ?: 0} @0x%08X sig=%d".format(r1?.addr ?: 0, r1?.sigLen ?: 0))
                            log("DA2=${da2?.size ?: 0} @0x%08X".format(r2?.addr ?: 0))
                        } else log("容器里没有 0x%04X".format(state.soc.daCode))
                    } catch (e: Exception) {
                        log("DA 解析失败: ${e.message}")
                    }

                    // ===== 2) DA_BR 自检（只解析）=====
                    try {
                        val br = assets.open("da/DA_BR.bin").readBytes()
                        val bi = DaContainer.parse(br)
                        if (bi.valid && bi.entries.isNotEmpty()) {
                            val e = bi.entries[0]
                            log("[DA_BR] hw=0x%04X regions=%d DA1=%d DA2=%d".format(
                                e.hwCode, e.regionCount,
                                DaContainer.extractDa1(br, e)?.size ?: 0,
                                DaContainer.extractDa2(br, e)?.size ?: 0))
                        } else log("[DA_BR] 解析失败: ${bi.error}")
                    } catch (e: Exception) { log("[DA_BR] ${e.message}") }

                    // ===== 3) 上传 DA 并进入 DA 模式 =====
                    log("\n=== 上传 DA ===")
                    val ok = manager.uploadDa(this@MainActivity, state.soc) { msg -> log("  $msg") }
                    if (!ok) {
                        log("DA 上传失败 ✗")
                        return@launch
                    }
                    log("DA 模式就绪 ✓")

                    // ===== 4) DA 已就绪，测试协议 =====
                    try {
                        if (state.soc.generation == "V6") {
                            val v6 = V6DaProtocol(state.port)
                            val info = v6.getDaInfo()
                            log("GET-DA-INFO: ${if (info) "OK" else "无响应"}")
                            v6.readPartitionTable()
                            log("READ-PARTITION-TABLE 已发送")
                        } else {
                            val v5 = V5DaProtocol(state.port)
                            val pt = v5.getPacketLength()
                            log("包长度: write=${pt.first} read=${pt.second}")
                            val ver = v5.getDaVersion()
                            log("DA 版本: $ver")
                        }
                    } catch (e: Exception) {
                        log("协议测试失败: ${e.message}")
                    }
                } catch (e: Exception) {
                    log("连接流程异常: ${e.message}")
                }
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
