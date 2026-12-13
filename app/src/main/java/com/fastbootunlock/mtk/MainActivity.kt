package com.fastbootunlock.mtk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * MTK PreTool v3.1
 * 两种模式：
 *   ROOT   —— 用 su 读任意路径文件 / 设备信息
 *   普通   —— 仅通过 SAF 选择文件（无需权限）
 * 可选文件：DA 容器、刷机 XML
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val ACTION_USB_PERMISSION = "com.fastbootunlock.mtk.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView
    private lateinit var manager: MtkDeviceManager
    private val scope = CoroutineScope(Dispatchers.IO)

    private var useRoot = false
    private var daUri: Uri? = null
    private var xmlUri: Uri? = null

    private val pickDa = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            daUri = uri
            log("已选择 DA: ${queryName(uri)}")
        }
    }
    private val pickXml = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            xmlUri = uri
            log("已选择 XML: ${queryName(uri)}")
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null) {
                scope.launch { doConnect(dev) }
            } else log("USB 权限被拒绝")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        statusText = TextView(this).apply {
            textSize = 13f
            setPadding(36, 48, 36, 24)
            text = "MTK PreTool v3.1\n模式: 普通（USB 授权）\n"
        }
        val btnRoot = Button(this).apply {
            text = "切换 ROOT 模式"
            setOnClickListener {
                useRoot = !useRoot
                text = if (useRoot) "当前: ROOT 模式（点此切普通）" else "切换 ROOT 模式"
                log("\n>> 模式: ${if (useRoot) "ROOT" else "普通"}")
            }
        }
        val btnDa = Button(this).apply {
            text = "选择 DA 文件"
            setOnClickListener { pickDa.launch(arrayOf("*/*")) }
        }
        val btnXml = Button(this).apply {
            text = "选择刷机 XML"
            setOnClickListener { pickXml.launch(arrayOf("*/*")) }
        }
        val btnScan = Button(this).apply {
            text = "扫描并连接设备"
            setOnClickListener { scope.launch { scan() } }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusText)
            addView(btnRoot)
            addView(btnDa)
            addView(btnXml)
            addView(btnScan)
        }
        setContentView(ScrollView(this).apply { addView(root) })

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        manager = MtkDeviceManager(usbManager)

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(permissionReceiver, filter)
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        runOnUiThread { statusText.append("\n$msg") }
    }

    private fun queryName(uri: Uri): String = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && i >= 0) c.getString(i) else uri.lastPathSegment ?: "?"
        } ?: "?"
    } catch (e: Exception) { uri.lastPathSegment ?: "?" }

    /** 读文件：优先 SAF URI；否则按 ROOT/普通 模式读默认路径 */
    private fun readFile(uri: Uri?, defaultName: String): ByteArray? {
        if (uri != null) {
            return try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                log("读取所选文件失败: ${e.message}"); null
            }
        }
        val dir = getExternalFilesDir("da") ?: filesDir
        val f = File(dir, defaultName)
        if (f.exists() && f.canRead()) return f.readBytes()
        if (useRoot) {
            return rootCat(f.absolutePath) ?: rootCat("/sdcard/Download/DSH-Go/mtk-da/$defaultName")
        }
        log("缺少 $defaultName（请用「选择 DA 文件」或放到 ${f.parent}）")
        return null
    }

    /** su -c cat 读文件 */
    private fun rootCat(path: String): ByteArray? {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "cat '$path'"))
            val data = p.inputStream.readBytes()
            val err = p.errorStream.readBytes().toString(Charsets.UTF_8)
            p.waitFor()
            if (data.isEmpty()) {
                if (err.isNotEmpty()) log("ROOT 读取失败: $err")
                null
            } else data
        } catch (e: Exception) {
            log("ROOT 执行失败: ${e.message}")
            null
        }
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
        if (devices.isEmpty()) log("未找到设备\n检查 OTG 和目标是否在 BROM/preloader 模式")
    }

    private fun doConnect(device: UsbDevice) {
        log("\n== 连接设备 ==")
        when (val state = manager.connect(device)) {
            is ConnectionState.Connected -> {
                log("握手成功 ✓")
                log("芯片: ${state.soc.name}")
                log("硬件代码: 0x%04X".format(state.hwCode))
                log("代际: ${state.soc.generation}")
                manager.readVersion()?.let { log("版本: hw=${it.first} sw=${it.second}") }
                log("DA 文件: ${manager.daFileName(state.soc)}")

                // DA 文件
                val daBytes = readFile(daUri, manager.daFileName(state.soc)) ?: return
                log("DA: ${daBytes.size} 字节")

                val info = DaContainer.parse(daBytes)
                log("DA 容器: ${info.daCount} 条目" + if (!info.valid) " (${info.error})" else "")
                val entry = DaContainer.findEntry(daBytes, state.soc.daCode)
                if (entry != null) {
                    log("找到芯片 DA: hw=0x%04X regions=%d".format(entry.hwCode, entry.regionCount))
                    log("DA1=${DaContainer.extractDa1(daBytes, entry)?.size ?: 0} DA2=${DaContainer.extractDa2(daBytes, entry)?.size ?: 0}")
                } else log("容器里没有 0x%04X".format(state.soc.daCode))

                // XML（若选了）
                xmlUri?.let { u ->
                    val xml = try { contentResolver.openInputStream(u)?.use { it.readBytes() } } catch (e: Exception) { null }
                    if (xml != null) log("刷机 XML: ${xml.size} 字节 (${queryName(u)})")
                }

                // BROM 诊断
                try { log("[BROM] GetTargetConfig: ${PlProtocol(state.port).getTargetConfig() ?: "无响应"}") }
                catch (e: Exception) { log("[BROM] 异常: ${e.message}") }

                // 上传 DA
                log("\n=== 上传 DA ===")
                if (!manager.uploadDa(daBytes, state.soc) { msg -> log("  $msg") }) {
                    log("DA 上传失败 ✗"); return
                }
                log("DA 模式就绪 ✓")

                try {
                    if (state.soc.generation == "V6") {
                        log("GET-DA-INFO: ${if (V6DaProtocol(state.port).getDaInfo()) "OK" else "无响应"}")
                    } else {
                        val v5 = V5DaProtocol(state.port)
                        val pt = v5.getPacketLength()
                        log("包长度: write=${pt.first} read=${pt.second}")
                        log("DA 版本: ${v5.getDaVersion()}")
                    }
                } catch (e: Exception) { log("协议测试失败: ${e.message}") }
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
