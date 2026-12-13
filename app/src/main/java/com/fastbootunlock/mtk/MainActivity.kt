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
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * MTK PreTool 主界面
 * 自动检测 MTK preloader/BROM → 握手 → 读取芯片信息
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val ACTION_USB_PERMISSION = "com.fastbootunlock.mtk.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView
    private var activePort: AndroidUsbPort? = null
    private val scope = CoroutineScope(Dispatchers.IO)

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            log("USB 权限: granted=$granted")
            if (granted && device != null) connectDevice(device)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(32, 64, 32, 32)
            text = "MTK PreTool v1.0\n\n等待 MTK 设备连接...\n"
        }
        setContentView(statusText)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(permissionReceiver, filter)
        }

        scope.launch { scanAndConnect() }
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        runOnUiThread { statusText.append("\n$msg") }
    }

    private fun scanAndConnect() {
        val devices = usbManager.deviceList.values.filter { it.vendorId == 0x0E8D }
        log("找到 ${devices.size} 个 MTK 设备")
        devices.forEach { dev ->
            log("  VID=0x%04X PID=0x%04X".format(dev.vendorId, dev.productId))
            if (usbManager.hasPermission(dev)) {
                connectDevice(dev)
            } else {
                val pi = PendingIntent.getBroadcast(
                    this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                    PendingIntent.FLAG_MUTABLE
                )
                usbManager.requestPermission(dev, pi)
            }
        }
    }

    private fun connectDevice(device: UsbDevice) {
        scope.launch {
            val port = AndroidUsbPort.open(usbManager, device) ?: run {
                log("无法打开端口")
                return@launch
            }
            activePort = port
            log("端口打开: ${port.connectionType}")

            val pl = PlProtocol(port)
            if (!pl.handshake()) {
                log("握手失败")
                return@launch
            }
            log("握手成功 ✓")

            val hw = pl.getHwCode()
            log("芯片硬件代码: 0x%04X".format(hw ?: -1))
            if (hw == 0x6989) log("识别为 MT6989 (天玑9300)")

            val ver = pl.getHwSwVer()
            log("版本: $ver")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
        activePort?.close()
    }
}
