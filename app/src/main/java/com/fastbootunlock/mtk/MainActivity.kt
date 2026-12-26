package com.fastbootunlock.mtk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import java.io.File

/**
 * MTK PreTool v10.15
 * 流程：选文件(可选) → 开始 → 监听 USB → 连上进入终端
 */
class MainActivity : AppCompatActivity() {

    private fun verName(): String =
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

    companion object {
        private const val TAG = "MainActivity"
        private const val ACTION_USB_PERMISSION = "com.fastbootunlock.mtk.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private lateinit var term: TextView
    private lateinit var scroll: ScrollView
    private lateinit var cmdInput: EditText
    private lateinit var btnStart: Button
    private lateinit var btnDa: Button
    private lateinit var btnXml: Button
    private lateinit var btnImg: Button
    private lateinit var btnMode: Button
    private lateinit var manager: MtkDeviceManager
    private val scope = CoroutineScope(
        Dispatchers.IO + kotlinx.coroutines.SupervisorJob() +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "协程异常: ${e.message}")
            runOnUiThread { term.append("\n[!] 异常: ${e.message}") }
        })

    private var useRoot = false
    private var daUri: Uri? = null
    private var xmlUri: Uri? = null
    private var authUri: Uri? = null
    @Volatile private var antumbraActive = false
    @Volatile private var tombActive = false
    @Volatile private var antumbraProc: Process? = null
    @Volatile private var holdAutoConnect = false   // 暂停自动连接（让 antumbra 先握手）
    @Volatile private var pendingAutoAnt: String? = null   // antw: 下次设备接入时自动跑的 antumbra 参数
    @Volatile private var running = false
    @Volatile private var connected = false
    private var soc: SocInfo? = null
    private var daBytesCache: ByteArray? = null
    private var daCacheKey: String? = null
    @Volatile private var uploadBusy = false
    @Volatile private var autoUpload = false    // 默认不自动上传，先让用户选命令
    @Volatile private var portDirty = false      // 上次命令失败，设备状态未知
    private val requested = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    private val connecting = java.util.concurrent.atomic.AtomicBoolean(false)
    private var pollJob: kotlinx.coroutines.Job? = null
    private var monitorJob: kotlinx.coroutines.Job? = null
    private var keepAliveJobRef: kotlinx.coroutines.Job? = null
    @Volatile private var keepAliveEnabled = false   // 实测 0x80 会让 BROM 停止响应
    @Volatile private var autoCopy = true            // 自动把终端日志复制到剪贴板
    private val copyHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val copyJob = Runnable { copyLogToClipboard() }

    private fun copyLogToClipboard() {
        try {
            val cb = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cb.setPrimaryClip(android.content.ClipData.newPlainText("mtk_log", term.text.toString()))
        } catch (_: Exception) {}
    }

    private val pickDa = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { daUri = uri; daBytesCache = null; refreshButtons(); term("已选择 DA: ${queryName(uri)} (自定义)") }
    }
    private val pickImg = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val b = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (b != null) {
                    selectedImage = b
                    val imgFile = java.io.File(filesDir, "selected_image.img")
                    imgFile.writeBytes(b)
                    pendingImagePath = imgFile.absolutePath
                    term("已选镜像: ${b.size} 字节")
                    runOnUiThread { btnImg.text = "镜像: ${b.size / 1024} KB" }
                }
            } catch (e: Exception) { term("读取镜像失败: ${e.message}") }
        }
    }

    private val pickXml = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { xmlUri = uri; refreshButtons(); term("已选择 XML: ${queryName(uri)}") }
    }

    private val pickAuth = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { authUri = uri; term("已选择 auth: ${queryName(uri)}") }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && dev != null) requestOrConnect(dev) else term("USB 权限被拒绝")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (dev != null && dev.vendorId == 0x0E8D) {
                        term("\n*** 检测到 MTK 设备接入: PID=0x%04X ***".format(dev.productId))
                        val auto = pendingAutoAnt
                        if (auto != null) {
                            pendingAutoAnt = null
                            term("自动执行 antumbra: $auto")
                            scope.launch { runAntumbra(auto) }
                        } else requestOrConnect(dev)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 保持屏幕常亮：息屏会触发系统 suspend/freeze（dmesg 的 OOM killer disabled/enabled），
        // 主机进入休眠会中断 USB OTG 连接，导致传输/漏洞利用中途失败
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val mono = Typeface.MONOSPACE
        term = TextView(this).apply {
            typeface = mono
            textSize = 11f
            setTextColor(Color.parseColor("#33FF66"))
            setBackgroundColor(Color.parseColor("#0A0A0A"))
            setPadding(24, 24, 24, 24)
            text = "MTK PreTool v${verName()}  [终端]\n"
            setTextIsSelectable(true)       // 可长按选择复制
            setOnLongClickListener {
                val cb = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cb.setPrimaryClip(android.content.ClipData.newPlainText("mtk_log", text.toString()))
                android.widget.Toast.makeText(this@MainActivity, "已复制全部日志", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
        }
        scroll = ScrollView(this).apply { addView(term) }

        btnMode = Button(this).apply {
            text = "模式: 普通 (点击切 ROOT)"
            setOnClickListener {
                useRoot = !useRoot
                text = if (useRoot) "模式: ROOT" else "模式: 普通 (点击切 ROOT)"
                term(">> 切换到 ${if (useRoot) "ROOT" else "普通"} 模式")
                if (useRoot) scope.launch { checkRoot() }
            }
        }
        btnDa = Button(this).apply { text = "DA: 默认"; setOnClickListener { pickDa.launch(arrayOf("*/*")) } }
        btnXml = Button(this).apply { text = "XML: 未选"; setOnClickListener { pickXml.launch(arrayOf("*/*")) } }
        btnImg = Button(this).apply { text = "镜像: 未选"; setOnClickListener { pickImg.launch(arrayOf("*/*")) } }
        btnStart = Button(this).apply {
            text = "开始"
            setOnClickListener { if (!running) startListening() else term("已在运行中") }
        }

        cmdInput = EditText(this).apply {
            hint = "输入命令后回车 (help 查看)"
            typeface = mono
            textSize = 12f
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setOnEditorActionListener { _, _, _ -> runCommand(text.toString()); text.clear(); true }
        }

        val fileRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fileRow.addView(btnDa, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fileRow.addView(btnXml, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fileRow.addView(btnImg, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(btnMode)
            addView(fileRow)
            addView(btnStart)
            addView(cmdInput)
        }
        setContentView(root)

        DaLoader.uiLog = { msg -> term(msg) }
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        manager = MtkDeviceManager(usbManager)

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(usbReceiver, filter)
    }

    // ---------- UI 辅助 ----------

    private fun ts(): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())

    private fun term(msg: String) {
        Log.i(TAG, msg)
        val line = if (msg.startsWith("> ")) msg else "[${ts()}] $msg"
        runOnUiThread {
            term.append("\n$line")
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            if (autoCopy) { copyHandler.removeCallbacks(copyJob); copyHandler.postDelayed(copyJob, 300) }
        }
    }

    private fun refreshButtons() {
        runOnUiThread {
            btnDa.text = if (daUri == null) "DA: 默认(自动选)" else "DA: ${queryName(daUri!!)}"
            btnXml.text = if (xmlUri == null) "XML: 未选" else "XML: ${queryName(xmlUri!!)}"
        }
    }

    private fun queryName(uri: Uri): String = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && i >= 0) c.getString(i) else uri.lastPathSegment ?: "?"
        } ?: "?"
    } catch (e: Exception) { uri.lastPathSegment ?: "?" }

    // ---------- 开始 / 监听 ----------

    private fun startListening() {
        running = true
        connected = false
        btnStart.text = "监听中... (等待设备)"
        term("\n=== 开始监听 USB ===")
        term("模式: ${if (useRoot) "ROOT" else "普通"}")
        term("DA: ${if (daUri == null) "默认(按芯片自动选)" else queryName(daUri!!)}")
        term("XML: ${if (xmlUri == null) "未选(不启用)" else queryName(xmlUri!!)}")
        term("请让目标机进入 BROM/Preloader 并接上 OTG")
        scanOnce()
        monitorJob?.cancel(); monitorJob = startMonitor()
    }

    /** 实时监视：每秒检查设备列表，掉线/上线都提示 */
    private fun startMonitor(): kotlinx.coroutines.Job {
        return scope.launch {
            var lastSet = mutableSetOf<String>()

            repeat(3600) {
                if (!running) return@launch
                val devs = manager.scan()
                val cur = devs.map { "${it.deviceId}:${it.productId}" }.toMutableSet()
                val added = cur - lastSet
                val removed = lastSet - cur
                if (added.isNotEmpty()) {
                    added.forEach { k ->
                        val pid = k.split(":")[1].toIntOrNull() ?: 0
                        term("● 设备上线 PID=0x%04X%s".format(pid, when (pid) {
                            0x0003 -> " (BROM)"; 0x2000 -> " (Preloader)"; 0x2001 -> " (DA)"; 0x201C -> " (Android)"; else -> ""
                        }))
                    }
                    devs.forEach { requestOrConnect(it) }
                    if (keepAliveEnabled && (keepAliveJobRef == null || keepAliveJobRef?.isActive != true)) keepAliveJobRef = startKeepAlive()
                }
                if (removed.isNotEmpty()) {
                    if (cur.isEmpty()) {
                        term("○ 设备已断开")
                        connected = false
                        manager.disconnect()
                        requested.clear()
                        soc = null
                        daBytesCache = null
                    daCacheKey = null
                        runOnUiThread { btnStart.text = "监听中... (等待设备)" }
                    }
                }
                // 仅当设备真的消失才允许重连
                if (cur.isEmpty() && lastSet.isNotEmpty()) connected = false
                lastSet = cur
                kotlinx.coroutines.delay(500)
            }
        }
    }

    /** 每秒发 0x80 保持设备在线（防掉线） */
    private fun startKeepAlive(): kotlinx.coroutines.Job {
        return scope.launch {
            var fails = 0
            while (running) {
                kotlinx.coroutines.delay(500)
                val pl = manager.protocolOrNull()        // 每轮重新取（重连后是新对象）
                val port = manager.activePortOrNull()
                if (pl == null || port == null) continue
                // tx 内拿不到锁就跳过，绝不打断正在进行的命令
                val got = port.tryTransaction { pl.stayStill() }
                if (got) { fails = 0; Log.d(TAG, "keepalive OK") }
                else { fails++; Log.d(TAG, "keepalive fail $fails") }
            }
        }
    }

    /** 每 2 秒扫描一次，直到连上 */
    private fun startPollLoop(): kotlinx.coroutines.Job {
        return scope.launch {
            repeat(300) {
                if (connected || !running) return@launch
                val devs = manager.scan()
                if (devs.isNotEmpty()) { devs.forEach { requestOrConnect(it) } }
                kotlinx.coroutines.delay(2000)
            }
            term("监听超时（10 分钟）")
        }
    }

    private fun scanOnce() {
        scope.launch {
            val devices = manager.scan()
            if (devices.isEmpty()) {
                term("当前无 MTK 设备，等待插入...")
            } else {
                devices.forEach { requestOrConnect(it) }
            }
        }
    }

    private fun requestOrConnect(dev: UsbDevice) {
        if (connected) return
        if (antumbraActive) return            // antumbra 运行中，别抢设备
        if (holdAutoConnect) return           // hold: 暂停自动连接，留给 antumbra 先握手
        if (uploadBusy || connecting.get()) return   // 上传中绝不重连
        if (usbManager.hasPermission(dev)) {
            if (connecting.compareAndSet(false, true)) {
                scope.launch {
                    try { doConnect(dev) } finally { connecting.set(false) }
                }
            }
            return
        }
        // 同一设备只请求一次，避免弹窗风暴
        if (requested.add(dev.deviceId)) {
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            usbManager.requestPermission(dev, pi)
            term("等待 USB 授权(仅一次)...")
        }
    }

    // ---------- 连接流程 ----------

    private fun doConnect(device: UsbDevice) {
        if (connected) return
        if (antumbraActive) return
        term("\n=== 连接设备 ===")
        when (val st = manager.connect(device)) {
            is ConnectionState.Connected -> {
                connected = true
                portDirty = false
                soc = st.soc
                runOnUiThread { btnStart.text = "已连接: ${st.soc.name}" }
                term("握手成功 ✓")
                term("芯片: ${st.soc.name}")
                term("硬件代码: 0x%04X".format(st.hwCode))
                term("代际: ${st.soc.generation}")
                term("输入 help 查看命令")
                if (!autoUpload) {
                    term("已就绪（自动上传已关闭，输入 upload / pre / sec 等命令）")
                    return
                }
                term("自动上传已开启")
                val t0 = System.currentTimeMillis()
                scope.launch {
                    try {
                        // 先在锁外把 DA 读好（22MB inflate 很慢，别占着端口）
                        val pre = try { loadDa() } catch (e: Exception) { null }
                        if (pre == null) { term("DA 文件读取失败"); return@launch }
                        term("DA 已预载: ${pre.size} 字节")
                        withExclusive {
                            val pl = manager.protocolOrNull()
                            val hw = try { pl?.getHwCode() } catch (e: Exception) { null }
                            term("通道自检 0xFD: ${hw?.let { "0x%04X".format(it) } ?: "失败"}")
                            if (hw != null) doUploadDa(pre) else term("通道不可用，请拔插重试")
                        }
                    }
                    finally { term("upload 流程耗时 ${System.currentTimeMillis() - t0} ms") }
                }
            }
            is ConnectionState.Error -> {
                term("错误: ${st.message}（继续监听）")
                runOnUiThread { btnStart.text = "监听中... (等待设备)" }
            }
            else -> {}
        }
    }

    // ---------- 终端命令 ----------

    private fun runCommand(raw: String) {
        val full = raw.trim()
        val toks = full.split(Regex("\\s+"))
        val cmd = toks[0].lowercase()
        if (cmd.isEmpty()) return
        lastArg = toks.getOrNull(1)
        term("> $raw")
        when (cmd) {
            "help" -> term("""
命令:
 probe    BROM 探测（0xD8 / 0xD7 参数回显）
 probe2   0xD7 不回显模式（发参数直接读状态）
 probe3   0xD7 参数分3段写(带间隔) → 读12字节
 probe4   0xD7 参数3段连写(无间隔) → 逐段读4字节
 probe5   0xD7 → 读8字节回显 → 读4字节状态
 probe6   0xFD 与 0xD7 写能力对照
 probe8   假 DA 演练（len=0x400，验证数据/校验/状态链路）
 sec      读安全配置（SBC/SLA/DAA）+ SOC_ID
 auto     切换「连上自动上传」（默认关）
 pre      上传 preloader（0xF1，长度大端）并跳转
 prele    同上但长度用小端
 pre2     不等待长度应答，直接发数据
 pre3     先发长度+数据，再读回显（回显滞后型）
 pre4     SPFT 顺序：0x200 + 回显(等3s) + 校验 + 状态
 pre5     同上但首包长度传总长
 reboot   重启本机（需要 root）
 pre6     长度=总长，一次发完全部
 pre7     先读长度回显，再发数据
 pre8     同 pre7 但每 0x2000 插 ZLP
 pre10    SPFT 原序（首包 0x200 + 双次回显）
 pre11    首包后先排空数据回显，再读校验/状态
 bypass   运行 kamakiri 漏洞绕过 DAA
 ramp     斜坡实验：判定 0xF1 是回环/校验/固定状态
 pre13    回显型流程：每段写完排空回显
 pre14    逐包回显：每 512 字节写一次并排空
 pre15    逐包排空 + 回显长度校验（诊断错位）
 pre16    0xD7 发 preloader 正文（去 0xF0 头）+ 0xD5
 pre17    同 pre16，但每 512 字节补 ZLP
 raw      执行 seq.txt 指令序列（免编译）
 kaddr    设置寄存器基址（kaddr EE6C / kaddr EF24）
 kscan    扫描寄存器基址范围
 ant      直通 antumbra：ant pgpt / ant download boot xxx.img
 pgpt     显示分区表（等价 ant pgpt）
 readpart 读分区：readpart boot
 writepart 写分区：writepart boot（先用「镜像」按钮选文件）
 pre18    0xD7 + 每包后读回显
 plen     诊断：发任意长度值看回显是否跟随（plen 300）
 re       强制目标机复位（跳到地址 0；旧名 tgtreset 也可用）
 parts    列出分区（需先进 DA 模式）
 dump     读分区：dump 名称 或 dump 序号
 flash    刷分区：flash 名称（选文件后写入）
 info     芯片/版本信息
 da       解析并显示 DA 容器
 auth     选择 auth_sv6.auth 授权文件（BROM DAA，0xE2 发送）
 hold     暂停/恢复自动连接（让 antumbra 先握手；vivo Preloader 用）
 antw <args> 武装：下次设备接入时自动执行 antumbra <args>（抢 Preloader 窗口用）
 tomb     看 /data/tombstones 崩溃栈：tomb（最新） / tomb 2（第2新） / tomb list
 cdc [baud dataBits stopBits parity dtr rts]  查看/设置 USB 串口参数（dataBits 5-8；停止位 1/2/15=1.5；校验 0无1奇2偶3mark4space；dtr/rts 1/0/on/off）
 upload   上传 DA1+DA2 并进入 DA 模式
 ver      V5: 读 DA 版本
 gpt      V5: 读分区表
 xml      显示已选 XML 信息
 mode     ROOT/普通 切换
 ka       keep-alive 开关（默认关）
 autocopy 自动复制终端日志到剪贴板 开关（默认开）
 clear    清屏
""".trimIndent())
            "clear" -> runOnUiThread { term.text = "MTK PreTool v${verName()}  [终端]\n" }
            "antw" -> {
                val a = full.removePrefix("antw").trim()
                if (a.isEmpty()) term("用法: antw <antumbra 参数…>  例: antw -d /sdcard/…/DA.bin -p /sdcard/…/pre.bin pgpt")
                else {
                    pendingAutoAnt = a
                    holdAutoConnect = true
                    term("已武装：下一次 MTK 设备接入时自动执行 antumbra；已暂停自动连接。现在插线即可")
                }
            }
            "hold" -> {
                holdAutoConnect = !holdAutoConnect
                if (holdAutoConnect) {
                    try { manager.disconnect() } catch (_: Exception) {}
                    connected = false
                    term("已暂停自动连接 —— 现在插线不会自动握手，antumbra 可以先连；再输 hold 恢复")
                } else term("已恢复自动连接")
            }
            "autocopy" -> {
                autoCopy = !autoCopy
                term("自动复制日志到剪贴板: ${if (autoCopy) "开" else "关"}")
            }
            "ka" -> {
                keepAliveEnabled = !keepAliveEnabled
                if (keepAliveEnabled) keepAliveJobRef = startKeepAlive()
                else { keepAliveJobRef?.cancel(); keepAliveJobRef = null }
                term("keep-alive: ${if (keepAliveEnabled) "开" else "关"}")
            }
            "mode" -> term("当前模式: ${if (useRoot) "ROOT" else "普通"}")
            "info" -> {
                val s = soc ?: run { term("未连接"); return }
                term("芯片: ${s.name} hw=0x%04X da=0x%04X 代际=${s.generation}".format(s.hwCode, s.daCode))
            }
            "xml" -> {
                val u = xmlUri ?: run { term("未选择 XML"); return }
                val size = try { contentResolver.openInputStream(u)?.use { it.readBytes().size } } catch (e: Exception) { -1 }
                term("XML: ${queryName(u)} (${size} 字节)")
            }
            "da" -> scope.launch { doParseDa(showOnly = true) }
            "auth" -> { if (authUri == null) pickAuth.launch(arrayOf("*/*")) else term("auth 已选: ${queryName(authUri!!)}（输入 noauth 清除）") }
            "cdc" -> scope.launch { doCdcCommand(toks) }
            "noauth" -> { authUri = null; term("已清除 auth 选择") }
            "upload" -> scope.launch {
                withExclusive {
                    if (!ensureChannel()) { term("通道不可用，请拔插重试"); return@withExclusive }
                    doUploadDa()
                    if (soc?.generation == "V6") manager.invalidateBromProtocol()
                }
            }
            "ver" -> scope.launch { withExclusive { doVer() } }
            "gpt" -> scope.launch { withExclusive { doGpt() } }
            "probe" -> scope.launch { withExclusive { doProbe() } }
            "probe2" -> scope.launch { withExclusive { doProbe2() } }
            "probe3" -> scope.launch { withExclusive { doProbe3() } }
            "probe4" -> scope.launch { withExclusive { doProbe4() } }
            "probe5" -> scope.launch { withExclusive { doProbe5() } }
            "probe6" -> scope.launch { withExclusive { doProbe6() } }
            "probe8" -> scope.launch { withExclusive { doProbe8() } }
            "sec" -> scope.launch { withExclusive { doSec() } }
            "auto" -> { autoUpload = !autoUpload; term("自动上传: ${if (autoUpload) "开" else "关"}") }
            "pre" -> scope.launch { withExclusive { doSendPreloader(false) } }
            "prele" -> scope.launch { withExclusive { doSendPreloader(true) } }
            "pre2" -> scope.launch { withExclusive { doSendPreloaderNoWait() } }
            "pre3" -> scope.launch { withExclusive { doSendPreloaderEchoAfter() } }
            "pre4" -> scope.launch { withExclusive { doPreStd(0x200, 3000) } }
            "pre5" -> scope.launch { withExclusive { doPreStd(0x6291C, 3000) } }
            "reboot" -> doRebootHost()
            "tomb" -> doTomb(toks)
            "pre6" -> scope.launch { withExclusive { doPreTotalFirst() } }
            "pre7" -> scope.launch { withExclusive { doPreEchoFirst() } }
            "pre8" -> scope.launch { withExclusive { doPre8() } }
            "pre10" -> scope.launch { withExclusive { doPre10() } }
            "pre11" -> scope.launch { withExclusive { doPre11() } }
            "bypass" -> scope.launch { doBypass() }
            "ramp" -> scope.launch { doRamp() }
            "pre13" -> scope.launch { withExclusive { doPre13() } }
            "pre14" -> scope.launch { withExclusive { doPre14() } }
            "pre15" -> scope.launch { withExclusive { doPre15() } }
            "pre16" -> scope.launch { withExclusive { doPre16() } }
            "pre17" -> scope.launch { withExclusive { doPre17() } }
            "raw" -> scope.launch { doRawSeq() }
            "kscan" -> scope.launch { doKscan() }
            "ant" -> scope.launch { runAntumbra(full.removePrefix("ant").trim()) }
            "pgpt" -> scope.launch { runAntumbra("pgpt") }
            "readpart" -> scope.launch { runAntumbra("upload ${lastArg ?: ""} /sdcard/Download/DSH-Go/dump_${lastArg ?: "part"}.img") }
            "writepart" -> scope.launch { runAntumbra("download ${lastArg ?: ""} ${pendingImagePath ?: ""}") }
            "kaddr" -> {
                val v = lastArg ?: "EF24"
                val f = java.io.File("/sdcard/Download/DSH-Go/kaddr.txt")
                f.parentFile?.mkdirs(); f.writeText(v)
                term("已设置寄存器基址: 0x${v.removePrefix("0x").removePrefix("0X")}（下次 bypass 生效）")
            }
            "pre18" -> scope.launch { withExclusive { doPre18() } }
            "plen" -> scope.launch { withExclusive { doProbeLen() } }
            "re" -> scope.launch { doTargetReset() }
            "tgtreset" -> scope.launch { doTargetReset() }
            "parts" -> scope.launch { withExclusive { doListParts() } }
            "dump" -> scope.launch { withExclusive { doDumpPart() } }
            "flash" -> scope.launch { withExclusive { doFlashPart() } }
            else -> term("未知命令: $raw （help 查看）")
        }
    }

    /** 验证 su 是否可用（会触发 Magisk/SuperSU 授权弹窗） */
    private fun checkRoot() {
        try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
            val done = p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) { p.destroy(); term("✗ ROOT 验证超时（授权弹窗是否被忽略？）"); return }
            if (out.contains("uid=0")) term("✓ ROOT 已授权: $out")
            else term("✗ ROOT 未授权: ${out.ifEmpty { "无输出" }}")
        } catch (e: Exception) {
            term("✗ ROOT 不可用: ${e.message}")
        }
    }

    /** 读文件顺序：SAF 选择 > 内置 assets > app 目录 > root */
    private fun readFile(uri: Uri?, defaultName: String): ByteArray? {
        // 用户自选优先
        if (uri != null) {
            try {
                contentResolver.openInputStream(uri)?.use { return it.readBytes() }
            } catch (e: Exception) { term("读取所选文件失败: ${e.message}") }
        }
        // 其次内置资源
        try {
            val a = assets.open("fw/$defaultName")
            val b = a.use { it.readBytes() }
            if (b.isNotEmpty()) {
                Log.i(TAG, "使用内置 $defaultName (${b.size} 字节)")
                return b
            }
        } catch (_: Exception) { /* 没有内置就用后面的 */ }

        if (uri != null) {
            return try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                term("读取所选文件失败: ${e.message}"); null
            }
        }
        val dir = getExternalFilesDir("da") ?: filesDir
        val f = File(dir, defaultName)
        if (useRoot) {
            // ROOT 模式：强制用 su 读（能读任意路径）
            val r = rootCat(f.absolutePath)
                ?: rootCat("/sdcard/Download/DSH-Go/mtk-da/$defaultName")
                ?: rootCat("/sdcard/Download/DSH-Go/$defaultName")
            if (r != null) { term("ROOT 读取成功: ${r.size} 字节"); return r }
            term("ROOT 读取失败，回退普通读取")
        }
        if (f.exists() && f.canRead()) return try { f.readBytes() } catch (e: Exception) { null }
        term("缺少 $defaultName（请用「选择 DA 文件」或放到 ${f.parent}）")
        return null
    }

    /** su -c cat 读任意路径 */
    private fun rootCat(path: String): ByteArray? {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "cat '$path'"))
            val data = p.inputStream.readBytes()
            val finished = p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) { p.destroy(); term("ROOT 读取超时: $path"); return null }
            val err = p.errorStream.readBytes().toString(Charsets.UTF_8).trim()
            if (data.isEmpty()) {
                if (err.isNotEmpty()) term("ROOT 读取失败($path): $err")
                null
            } else data
        } catch (e: Exception) {
            term("ROOT 执行失败: ${e.message}")
            null
        }
    }

    /** 命令期间独占端口，keep-alive 自动让路 */
    /** 上传前确保通道可用：发 0xFD 校验，失败则重新握手 */
    private fun ensureChannel(): Boolean {
        val pl = manager.protocolOrNull() ?: return false
        val hw = try { pl.getHwCode() } catch (e: Exception) { null }
        if (hw != null) return true
        term("通道失效，重新握手...")
        repeat(2) {
            try { if (pl.handshake()) { term("重新握手成功"); return true } } catch (e: Exception) {}
            Thread.sleep(300)
        }
        return false
    }

    private fun withExclusive(block: () -> Unit) {
        val p = manager.activePortOrNull()
        if (p == null) { term("端口未连接"); return }
        if (portDirty) {
            term("⚠ 上次命令失败，设备状态未知 —— 请先拔插或输入 re 复位")
            return
        }
        try { p.transaction { block() } } catch (e: Exception) { term("命令异常: ${e.message}") }
    }

    private fun loadDa(bytes: ByteArray? = null): ByteArray? {
        if (bytes != null) return bytes
        val s = soc ?: run { term("未连接"); return null }
        val name = manager.daOverride ?: manager.daFileName(s)
        val key = name
        if (daCacheKey == key) daBytesCache?.let { return it }
        term("读取 DA: $name")
        val data = readFile(daUri, name) ?: return null
        daBytesCache = data
        daCacheKey = key
        term("DA 已加载: $name (${data.size} 字节)")
        return data
    }

    private fun doParseDa(showOnly: Boolean) {
        val data = loadDa() ?: return
        val info = DaContainer.parse(data)
        term("DA: ${data.size} 字节 | 容器 ${info.daCount} 条目" + if (!info.valid) " (${info.error})" else "")
        val s = soc ?: return
        val e = DaContainer.findEntry(data, s.daCode) ?: run {
            term("容器里没有 0x%04X".format(s.daCode)); return
        }
        term("芯片条目 hw=0x%04X regions=%d".format(e.hwCode, e.regionCount))
        e.regions.forEachIndexed { i, r ->
            term("  r$i off=0x%X len=%d addr=0x%08X sig=%d".format(r.offset, r.length, r.addr, r.sigLen))
        }
        if (showOnly) return
    }

    private fun doUploadDa(preloaded: ByteArray? = null) {
        if (uploadBusy) { term("上传进行中"); return }
        uploadBusy = true
        try { doUploadDaInner(preloaded) } finally { uploadBusy = false }
    }

    private fun doUploadDaInner(preloaded: ByteArray?) {
        val data = preloaded ?: loadDa() ?: return
        val s = soc ?: run { term("未连接"); return }
        term("=== 上传 DA ===")
        val auth = authUri?.let { uri ->
            term("读取 auth: ${queryName(uri)}")
            readFile(uri, "")
        }
        val ok = manager.uploadDa(data, s, auth) { msg -> term("  $msg") }
        term(if (ok) "DA 模式就绪 ✓" else "DA 上传失败 ✗")
    }

    /** cdc [baud dataBits stopBits parity dtr rts]：查看/修改 V6·PL 的 USB 串口参数并立即下发 */
    private fun doCdcCommand(toks: List<String>) {
        val a = toks.drop(1)
        val old = UsbCdcConfig.cfg
        if (a.isNotEmpty()) {
            var baud = old.baud; var data = old.dataBits
            var stop = old.stopBits; var par = old.parity
            var dtr = old.dtr; var rts = old.rts
            fun bad(msg: String) { term("参数错误: $msg") }
            a.getOrNull(0)?.let { v ->
                val n = v.toIntOrNull() ?: return bad("baud 必须是整数: $v")
                if (n <= 0) return bad("baud 必须 > 0")
                baud = n
            }
            a.getOrNull(1)?.let { v ->
                val n = v.toIntOrNull() ?: return bad("dataBits 必须是整数: $v")
                if (n !in 5..8) return bad("dataBits 只支持 5-8")
                data = n
            }
            a.getOrNull(2)?.let { v ->
                val n = v.toIntOrNull() ?: return bad("stopBits 必须是整数: $v")
                if (n != 1 && n != 2 && n != 15) return bad("stopBits 只支持 1 / 2 / 15(=1.5)")
                stop = n
            }
            a.getOrNull(3)?.let { v ->
                val n = v.toIntOrNull() ?: return bad("parity 必须是整数: $v")
                if (n !in 0..4) return bad("parity 只支持 0-4")
                par = n
            }
            a.getOrNull(4)?.let { v ->
                val b = when (v.lowercase()) { "1", "on", "true" -> true; "0", "off", "false" -> false; else -> null }
                if (b == null) return bad("dtr 只支持 1/0/on/off/true/false: $v")
                dtr = b
            }
            a.getOrNull(5)?.let { v ->
                val b = when (v.lowercase()) { "1", "on", "true" -> true; "0", "off", "false" -> false; else -> null }
                if (b == null) return bad("rts 只支持 1/0/on/off/true/false: $v")
                rts = b
            }
            UsbCdcConfig.cfg = UsbCdcConfig.Cfg(baud, data, stop, par, dtr, rts)
        }
        term("CDC 参数: $UsbCdcConfig")
        val p = manager.activePortOrNull()
        if (p == null) { term("端口未连接，参数将在下次连接时生效"); return }
        val ok = withExclusiveResult(p) { UsbCdcConfig.apply(p) }
        term(if (ok) "CDC 设置已下发 ✓" else "CDC 设置下发失败 ✗")
    }

    /** 拿指定端口的锁跑一段有返回值的操作（失败返回 false） */
    private fun withExclusiveResult(p: AndroidUsbPort, block: () -> Boolean): Boolean {
        if (p !== manager.activePortOrNull()) { term("端口已变化，请重试"); return false }
        return try { p.transaction { block() } } catch (e: Exception) { term("命令异常: ${e.message}"); false }
    }

    /**
     * BROM 探测：确认命令通道 + SEND_DA 参数宽度
     * 1) 0xFD 重读芯片（通道自检）
     * 2) 0xD8 GetTargetConfig
     * 3) 0xD7 + 4 字节地址 → 等 1.5s 回显
     * 4) 若没回显，再补 4 字节（共 8 字节）→ 等 1.5s
     */
    private fun doProbe() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val pl = manager.protocolOrNull() ?: run { term("协议未建立"); return }
        term("— 0xFD 自检: 芯片 0x%04X".format(pl.getHwCode() ?: -1))
        term("— 0xD8 GetTargetConfig: ${pl.getTargetConfig() ?: "无响应"}")
        term("— 0xD7 探测")
        port.setTimeout(1500)
        try {
            port.write(byteArrayOf(0xD7.toByte()))
            val e1 = port.readByteOrNull()
            term("  echo(0xD7) = ${e1?.let { "0x%02X".format(it) } ?: "无"}")
            if (e1 == null) return
            // 试 4 字节大端
            port.write(byteArrayOf(0x00, 0x20, 0x00, 0x00))
            val g = ArrayList<String>()
            for (i in 0 until 4) {
                val b = port.readByteOrNull() ?: break
                g.add("%02X".format(b))
            }
            term("  4字节地址回显: ${if (g.isEmpty()) "无" else g.joinToString("")}")
            if (g.isEmpty()) {
                // 再补 4 字节，试 8 字节地址
                port.write(byteArrayOf(0x00, 0x00, 0x00, 0x00))
                val g2 = ArrayList<String>()
                for (i in 0 until 4) {
                    val b = port.readByteOrNull() ?: break
                    g2.add("%02X".format(b))
                }
                term("  补4字节后回显: ${if (g2.isEmpty()) "无" else g2.joinToString("")}")
            }
        } catch (e: Exception) {
            term("  probe 异常: ${e.message}")
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** 不回显模式：0xD7 + 参数(不回显) → 读 4 字节状态 */
    private fun doProbe2() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        port.setTimeout(3000)
        try {
            port.write(byteArrayOf(0xD7.toByte()))
            val e = port.readByteOrNull()
            term("echo(0xD7) = ${e?.let { "0x%02X".format(it) } ?: "无"}")
            if (e == null) return
            // 0x00200000 / 0x560D8 / 0x100 直发
            port.write(byteArrayOf(0x00, 0x20, 0x00, 0x00))
            port.write(byteArrayOf(0x00, 0x05, 0x60, 0xD8.toByte()))
            port.write(byteArrayOf(0x00, 0x00, 0x01, 0x00))
            val b = try { port.readExact(4) } catch (ex: Exception) { null }
            term("状态: ${b?.joinToString("") { "%02X".format(it) } ?: "无响应"}")
            if (b != null) {
                val le = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
                         ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)
                term("  解析(LE)=0x%X%s".format(le, if (le == 0x1D0D) " ← SLA 授权" else if (le == 0) " ← OK!" else ""))
            }
        } catch (e: Exception) {
            term("probe2 异常: ${e.message}")
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** probe3：0xD7 → 分3段写参数 → 读满12字节回显（复刻 probe2 唯一成功方式） */
    private fun doProbe3() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        port.setTimeout(5000)
        try {
            port.write(byteArrayOf(0xD7.toByte()))
            val e = port.readByteOrNull()
            term("echo(0xD7) = ${e?.let { "0x%02X".format(it) } ?: "无"}")
            if (e == null) return
            port.write(byteArrayOf(0x00, 0x20, 0x00, 0x00)); Thread.sleep(10)
            port.write(byteArrayOf(0x00, 0x05, 0x60, 0xD8.toByte())); Thread.sleep(10)
            port.write(byteArrayOf(0x00, 0x00, 0x01, 0x00))
            val sb = StringBuilder()
            for (i in 0 until 12) {
                val b = port.readByteOrNull() ?: break
                sb.append("%02X".format(b))
            }
            term("12字节回显: ${if (sb.isEmpty()) "无" else sb}")
        } catch (e: Exception) {
            term("probe3 异常: ${e.message}")
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** probe4：3 段连写（无 sleep），然后分 3 次各读 4 字节，看设备到底回几段 */
    private fun doProbe4() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        port.setTimeout(3000)
        try {
            port.write(byteArrayOf(0xD7.toByte()))
            val e = port.readByteOrNull()
            term("echo(0xD7) = ${e?.let { "0x%02X".format(it) } ?: "无"}")
            if (e == null) return
            // 三段连写，中间不 sleep（probe2 的成功方式）
            port.write(byteArrayOf(0x00, 0x20, 0x00, 0x00))
            port.write(byteArrayOf(0x00, 0x05, 0x60, 0xD8.toByte()))
            port.write(byteArrayOf(0x00, 0x00, 0x01, 0x00))
            for (k in 1..3) {
                val b = try { port.readExact(4) } catch (ex: Exception) { null }
                term("第${k}段: ${b?.joinToString("") { "%02X".format(it) } ?: "超时"}")
                if (b == null) break
            }
        } catch (e: Exception) {
            term("probe4 异常: ${e.message}")
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** probe5：连写 12 字节 → 读 8 字节回显 → 读 4 字节状态（不发数据，只探测） */
    private fun doProbe5() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        port.setTimeout(3000)
        try {
            port.write(byteArrayOf(0xD7.toByte()))
            val e = port.readByteOrNull()
            term("echo(0xD7) = ${e?.let { "0x%02X".format(it) } ?: "无"}")
            if (e == null) return
            port.write(byteArrayOf(0x00, 0x20, 0x00, 0x00))
            port.write(byteArrayOf(0x00, 0x05, 0x60, 0xD8.toByte()))
            port.write(byteArrayOf(0x00, 0x00, 0x01, 0x00))
            val b8 = try { port.readExact(8) } catch (ex: Exception) { null }
            term("8字节回显: ${b8?.joinToString("") { "%02X".format(it) } ?: "超时"}")
            val st = try { port.readExact(4) } catch (ex: Exception) { null }
            if (st != null) {
                val le = (st[0].toInt() and 0xFF) or ((st[1].toInt() and 0xFF) shl 8) or
                         ((st[2].toInt() and 0xFF) shl 16) or ((st[3].toInt() and 0xFF) shl 24)
                term("状态: ${st.joinToString("") { "%02X".format(it) }} (LE=0x%X)%s".format(
                    le, if (le == 0x1D0D) " ← SLA 授权" else if (le == 0) " ← OK!" else ""))
            } else term("状态: 超时")
        } catch (e: Exception) {
            term("probe5 异常: ${e.message}")
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** probe6：同一会话里先 0xFD（已知可用）再 0xD7，对比写能力 */
    private fun doProbe6() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val pl = manager.protocolOrNull() ?: run { term("协议未建立"); return }
        port.setTimeout(3000)
        try {
            val hw = pl.getHwCode()
            term("0xFD 读芯片: ${hw?.let { "0x%04X".format(it) } ?: "失败"}")
            port.setTimeout(3000)
            try {
                port.write(byteArrayOf(0xD7.toByte()))
                val e = port.readByteOrNull()
                term("0xD7 写成功，回显: ${e?.let { "0x%02X".format(it) } ?: "无"}")
            } catch (ex: Exception) {
                term("0xD7 写失败: ${ex.message}")
            }
        } finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    private fun doSendPreloaderNoWait() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        val file = raw.copyOf(size)
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderNoWait(file)) { portDirty = true; term("上传失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    /**
     * 通用指令序列执行器（免编译试协议）
     * seq.txt 每行一条：
     *   W:DD                写十六进制字节
     *   R:n                 最长读 n 字节（打印 hex）
     *   S:n                 读满 n 字节
     *   Z                   发 ZLP
     *   D:ms                延时
     *   F:/path             之后的数据从文件读取
     *   B:file:off:len      从文件指定范围读并写出
     *   L:tag               打印标记
     */
    private fun doPre18() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderViaD7Echo(raw)) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            term("已跳转，等待重枚举")
        }
    }

    private fun doRawSeq() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val f = java.io.File("/sdcard/Download/DSH-Go/seq.txt")
        if (!f.exists()) { term("缺 seq.txt"); return }
        var dataFile: ByteArray? = null
        withExclusive {
            f.readLines().forEachIndexed { idx, rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                try {
                    when {
                        line.startsWith("CI:") || line.startsWith("CO:") -> {
                            val p2 = line.substring(3).split(":")
                            val reqType = p2[0].toInt(16)
                            val request = p2[1].toInt(16)
                            val value = p2[2].toInt(16)
                            val index = p2[3].toInt(16)
                            if (line.startsWith("CI:")) {
                                val len = p2[4].toInt()
                                val buf = ByteArray(len)
                                val n = port.rawConnection().controlTransfer(reqType, request, value, index, buf, 0, len, 2000)
                                term("[RAW] CI n=$n: ${buf.joinToString("") { "%02X".format(it) }}")
                            } else {
                                val hex = p2[4].replace(" ", "")
                                val buf = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                                val n = port.rawConnection().controlTransfer(reqType, request, value, index, buf, 0, buf.size, 2000)
                                term("[RAW] CO 发送 ${buf.size}B n=$n")
                            }
                        }
                        line.startsWith("H:") -> {
                            val ep = line.removePrefix("H:").toInt(16)
                            port.clearHalt(ep); term("[RAW] clearHalt 0x%02X".format(ep))
                        }
                        line == "Z" -> { port.writeZlp(); term("[RAW] ZLP") }
                        line.startsWith("D:") -> {
                            val ms = line.removePrefix("D:").toLong()
                            Thread.sleep(ms); term("[RAW] 延时 $ms ms")
                        }
                        line.startsWith("L:") -> term("[RAW] ${line.removePrefix("L:")}")
                        line.startsWith("F:") -> {
                            val pth = line.removePrefix("F:")
                            dataFile = java.io.File(pth).readBytes()
                            term("[RAW] 载入 $pth ${dataFile!!.size} 字节")
                        }
                        line.startsWith("W:") -> {
                            val hex = line.removePrefix("W:").replace(" ", "")
                            val b = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                            port.write(b)
                            term("[RAW] 写 ${b.size}B: ${b.joinToString("") { "%02X".format(it) }.take(32)}")
                        }
                        line.startsWith("S:") || line.startsWith("R:") -> {
                            val full = line.startsWith("S:")
                            val n = line.substring(2).toInt()
                            val got = if (full) {
                                try { port.readExact(n) } catch (e: Exception) { ByteArray(0) }
                            } else port.readSome(n, 1500)
                            term("[RAW] 读 ${got.size}/$n: ${got.joinToString("") { "%02X".format(it) }.take(64)}")
                        }
                        line.startsWith("B:") -> {
                            val parts = line.removePrefix("B:").split(":")
                            val df = dataFile ?: java.io.File(parts[0]).readBytes().also { dataFile = it }
                            val off = parts.getOrNull(1)?.toInt(16) ?: 0
                            val len = parts.getOrNull(2)?.toInt(16) ?: (df.size - off)
                            port.write(df, off, len)
                            term("[RAW] 写块 off=0x%X len=%d".format(off, len))
                        }
                    }
                } catch (e: Exception) {
                    term("[RAW] 第${idx + 1}行失败: ${e.message}")
                    return@withExclusive
                }
            }
        }
    }

    private fun doPre17() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderViaD7Zlp(raw)) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPre16() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderViaD7(raw)) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPre15() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderStrict(raw.copyOf(size))) { portDirty = true; term("失败或错位 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPre14() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderPerPacket(raw.copyOf(size))) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPre13() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderEchoDrain(raw.copyOf(size))) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    /** 解压内置 antumbra 且返回路径 */
    private fun ensureAntumbra(): java.io.File? {
        val f = java.io.File(filesDir, "antumbra")
        val verFile = java.io.File(filesDir, "antumbra.version")
        val curVer = try {
            // versionCode 恒为 1（build.gradle 没改），用 lastUpdateTime 当版本标记
            packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
        } catch (_: Exception) { "" }
        val savedVer = try { if (verFile.exists()) verFile.readText().trim() else "" } catch (_: Exception) { "" }
        if (f.exists() && f.length() > 1_000_000 && curVer.isNotEmpty() && savedVer == curVer) return f
        return try {
            assets.open("fw/antumbra").use { input ->
                f.outputStream().use { out -> input.copyTo(out) }
            }
            f.setExecutable(true)
            try { verFile.writeText(curVer) } catch (_: Exception) {}
            term("已解压 antumbra: ${f.length()} 字节")
            f
        } catch (e: Exception) { term("解压 antumbra 失败: ${e.message}"); null }
    }

    /** 按 shell 规则切参数（支持单/双引号和反斜杠） */
    private fun splitArgs(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote = '\u0000'
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (quote != '\u0000') {
                when {
                    c == quote -> quote = '\u0000'
                    c == '\\' && quote == '"' && i + 1 < s.length -> { i++; cur.append(s[i]) }
                    else -> cur.append(c)
                }
            } else when {
                c == '\'' || c == '"' -> quote = c
                c.isWhitespace() -> { if (cur.isNotEmpty()) { out.add(cur.toString()); cur.clear() } }
                c == '\\' && i + 1 < s.length -> { i++; cur.append(s[i]) }
                else -> cur.append(c)
            }
            i++
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    /** 用 su 执行 antumbra 并把输出实时打到终端 */
    private fun runAntumbra(args: String) {
        val bin = ensureAntumbra() ?: return
        if (!useRoot) { term("需要 ROOT 模式（antumbra 要访问 /dev/bus/usb）"); return }
        // 单飞：同一时间只允许一个 antumbra
        synchronized(this) {
            if (antumbraActive) { term("antumbra 正在运行，等它结束再试"); return }
            antumbraActive = true
        }
        // 停 keep-alive、断开 App 自己的 USB 连接（顺序：先置 flag 再断开）
        keepAliveJobRef?.cancel(); keepAliveJobRef = null
        try { manager.disconnect() } catch (_: Exception) {}
        connected = false
        // antumbra 启动时会 Config::load() → Config::save() → create_dir_all(dirs::config_dir()/antumbra)
        // Android app 的 HOME 是 /（只读）→ EROFS。必须把 HOME/XDG_CONFIG_HOME 指到可写目录
        val dir = bin.parentFile.absolutePath
        // 清掉上一次 antumbra 的持久化状态（.antumbra_state → flash_mode=1 会让下次跳过
        // init/exploit，直接当 DA 模式用，分区表读不出来）
        java.io.File(dir).listFiles()?.forEach { if (it.name.startsWith(".antumbra_state")) it.delete() }
        // 参数逐个 shell 引号，避免空格/分号把 sh 命令拆错
        val quoted = splitArgs(args).joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val cmd = "cd \"$dir\" && HOME=\"$dir\" TMPDIR=\"$dir\" XDG_CONFIG_HOME=\"$dir/.config\" setsid \"${bin.absolutePath}\" $quoted"
        term("> su -c $cmd")
        scope.launch {
            try {
                // antumbra 会在当前目录创建 antumbra.log；app 进程默认 cwd 是 /（只读）
                // → 必须把工作目录设到可写目录
                val p = ProcessBuilder("su", "-c", cmd)
                    .directory(bin.parentFile)
                    .redirectErrorStream(true).start()
                antumbraProc = p
                p.inputStream.bufferedReader().use { r ->
                    var line: String?
                    while (r.readLine().also { line = it } != null) {
                        val l = line ?: continue
                        runOnUiThread { term.append(l + "\n") }
                    }
                }
                val code = p.waitFor()
                term("antumbra 退出码: $code")
                runOnUiThread { copyLogToClipboard() }
            } catch (e: Exception) { term("执行失败: ${e.message}") }
            finally { antumbraProc = null; antumbraActive = false }
        }
    }

    private fun doKscan() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val args = lastArg
        val from = args?.toIntOrNull(16) ?: 0xEE00
        val to = 0xF000
        term("扫描寄存器基址 0x%X ~ 0x%X".format(from, to))
        val kam = Kamakiri(port.rawConnection(), port)
        Kamakiri.uiLog = { msg -> term(msg) }
        withExclusive {
            val hit = kam.scanRegBase(from, to)
            if (hit != null) {
                java.io.File("/sdcard/Download/DSH-Go/kaddr.txt").writeText("%X".format(hit))
                term("已自动写入 kaddr.txt = 0x%X，请再跑 bypass".format(hit))
            } else term("没扫到，可能需要换扫描范围")
        }
    }

    private fun doRamp() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        withExclusive {
            bp.wdtOff()
            bp.rampProbe()
        }
    }

    /** 运行 kamakiri payload 绕过安全校验 */
    private fun doBypass() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val payloadName = if (soc?.daCode == 0x6853) "mt6853_payload.bin" else "generic_patcher_payload.bin"
        var payload: ByteArray? = null
        try { payload = assets.open("fw/$payloadName").use { it.readBytes() } } catch (_: Exception) {}
        if (payload == null) { term("缺 payload: $payloadName"); return }
        term("payload: $payloadName (${payload.size} 字节)")
        val kam = Kamakiri(port.rawConnection(), port)
        Kamakiri.uiLog = { msg -> term(msg) }
        withExclusive {
            val ok = kam.runPayload(payload)
            if (!ok) { portDirty = true; term("漏洞利用失败 —— 拔插重试"); return@withExclusive }
            term("payload 已执行，重新握手...")
            try { manager.protocolOrNull()?.handshake() } catch (e: Exception) { term("握手失败: ${e.message}") }
            term("现在可以再试 upload")
        }
    }

    private fun doPre11() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderDrainEcho(raw.copyOf(size))) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPre10() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderSpft(raw.copyOf(size))) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPre8() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderWithZlp(raw.copyOf(size))) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPreEchoFirst() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderEchoFirst(raw.copyOf(size))) { portDirty = true; term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doPreTotalFirst() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderTotalFirst(raw.copyOf(size))) { term("失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doProbeLen() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val v = lastArg?.toIntOrNull(16) ?: 0x300
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        val hdr = raw?.copyOfRange(0, 0x200)
        withExclusive {
            val echo = bp.probeLenEcho(v, true, hdr)
            term("回显值=${echo?.let { "0x%X".format(it) } ?: "无"}（发送 0x%X）".format(v))
            if (echo == v) term("→ 回显跟随长度：继续喂数据即可（走 pre6）")
            else if (echo == 0x200) term("→ 回显固定 0x200：这是状态码，不是回显")
        }
    }

    private fun doPreStd(firstLen: Int, echoWait: Long) {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderStd(raw.copyOf(size), firstLen, echoWait)) { term("上传失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    private fun doSendPreloaderEchoAfter() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader"); return }
        val bp = BromPreloader(port)
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: return
        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloaderEchoAfterData(raw.copyOf(size))) { term("上传失败 —— 拔插重试"); return@withExclusive }
            if (!bp.jump()) { term("跳转失败"); return@withExclusive }
            term("已跳转，等待重枚举 0x22D9:0006 / 0x0E8D:2000")
        }
    }

    /** 上传 preloader（0xF1 两包）并跳转（0xD6） */
    private fun doSendPreloader(le: Boolean = false) {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val name = if (soc?.daCode == 0x1236) "preloader_b.img" else "preloader_raw_b.img"
        var raw: ByteArray? = null
        try { raw = assets.open("fw/$name").use { it.readBytes() } } catch (_: Exception) {}
        if (raw == null) { term("缺 preloader（内置无 $name）"); return }

        val bp = BromPreloader(port, le)
        term("字节序: ${if (le) "LE" else "BE"}")
        BromPreloader.uiLog = { msg -> term(msg) }
        val size = bp.sizeOf(raw) ?: raw.size
        val addr = bp.loadAddrOf(raw) ?: 0x00201000
        term("preloader: $name 头部长度=0x%X 装载地址=0x%08X".format(size, addr))
        if (size <= 0 || size > raw.size) { term("头部长度异常，放弃"); return }
        val file = raw.copyOf(size)
        term("发送 %d 字节（首包 0x200 + 剩余）".format(file.size))

        withExclusive {
            bp.wdtOff()
            if (!bp.sendPreloader(file)) {
                portDirty = true
                term("preloader 上传失败 —— 请拔插重试（不要继续发命令）")
                return@withExclusive
            }
            term("跳转 0xD6 ...")
            if (!bp.jump()) { term("跳转被拒/超时"); return@withExclusive }
            term("已跳转，等设备重枚举（0x22D9:0006 优先，其次 0x0E8D:2000）")
        }
    }

    /** 重启本机（应用运行的这台手机），需要 root */
    private fun doRebootHost() {
        if (!useRoot) { term("需要 ROOT 模式"); return }
        term("正在重启本机...")
        try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot"))
            p.waitFor()
        } catch (e: Exception) {
            term("重启失败: ${e.message}")
        }
    }

    /** 看本机 /data/tombstones 里的 native 崩溃栈（需 root） */
    private fun doTomb(args: List<String>) {
        if (!useRoot) { term("需要 ROOT 模式"); return }
        if (tombActive) { term("tomb 正在跑，等它结束"); return }
        val a = args.getOrNull(1)?.lowercase()
        val script: String
        if (a == "list" || a == "ls") {
            script = "ls -lt /data/tombstones 2>&1 | grep -v '\\.pb$' | head -n 30"
        } else {
            val n = if (a == null) 1 else (a.toIntOrNull() ?: 0)
            if (n < 1 || n > 200) { term("用法: tomb [序号 1-200] / tomb list"); return }
            script = "f=\$(ls -t /data/tombstones/tombstone* 2>/dev/null | grep -v '\\.pb$' | sed -n '" + n + "p'); " +
                "if [ -z \"\$f\" ]; then echo '没有找到 tombstone（/data/tombstones，已过滤 .pb）'; ls -l /data/tombstones 2>&1 | head -n 20; exit 0; fi; " +
                "echo \"== \$f ==\"; ls -l \"\$f\"; echo '----- 前 200 行 -----'; head -n 200 \"\$f\""
        }
        tombActive = true
        term("tomb: 读取 /data/tombstones ...")
        scope.launch {
            try {
                val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                val watchdog = launch { kotlinx.coroutines.delay(15000); if (p.isAlive) p.destroy() }
                runOnUiThread { term.append("\n") }
                p.inputStream.bufferedReader().use { r ->
                    r.forEachLine { l -> runOnUiThread { term.append(l + "\n") } }
                }
                watchdog.cancel()
                term("tomb 退出码: ${p.waitFor()}")
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            } catch (e: Exception) { term("tomb 失败: ${e.message}") }
            finally { tombActive = false }
        }
    }

    /** 复位目标：断开端口并停发流量，等 BROM 看门狗自动复位 */
    private fun doTargetReset() {
        term("断开端口并停发流量（BROM 在等数据时只能靠断电复位）")
        try { manager.disconnect() } catch (_: Exception) {}
        connected = false
        portDirty = false
        term("如果 10 秒内没有自动重新上线：请拔线 → 长按电源 15 秒 → 重新进 BROM")
    }

    // ---------- 分区操作（需 DA 模式） ----------
    private var parts: List<PartInfo> = emptyList()
    private var lastArg: String? = null
    private var selectedImage: ByteArray? = null
    private var pendingImagePath: String? = null

    private fun doListParts() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        if (soc?.generation == "V6") {
            val list = V6DaProtocol(port).readPartitionTable()
            if (list == null) { term("V6 读分区表失败（需已进入 DA 模式）"); return }
            parts = list
            term("V6 分区表: ${parts.size} 个（start/size 字节）")
            parts.take(60).forEach { p ->
                term("  %2d %-20s %s @0x%X".format(p.index, p.name, PartTable.humanSize(p.size), p.start))
            }
            if (parts.size > 60) term("  ... 共 ${parts.size} 个")
            return
        }
        val v5 = V5DaProtocol(port)
        val raw = v5.getPartitionTable()
        if (raw == null) { term("读分区表失败（需已进入 DA 模式）"); return }
        parts = PartTable.parse(raw)
        term("分区表: ${parts.size} 个")
        parts.take(60).forEach { p ->
            term("  %2d %-20s %s".format(p.index, p.name, PartTable.humanSize(p.size)))
        }
        if (parts.size > 60) term("  ... 共 ${parts.size} 个")
    }

    private fun findPart(arg: String): PartInfo? =
        parts.firstOrNull { it.name.equals(arg, true) }
            ?: arg.toIntOrNull()?.let { i -> parts.firstOrNull { it.index == i } }

    private fun doDumpPart() {
        val arg = lastArg ?: run { term("用法: dump <分区名|序号>"); return }
        if (parts.isEmpty()) { term("先运行 parts"); return }
        val p = findPart(arg) ?: run { term("没找到分区: $arg"); return }
        val port = manager.activePortOrNull() ?: return
        if (soc?.generation == "V6") {
            val out = java.io.File(Environment.getExternalStorageDirectory(), "Download/DSH-Go/dump_${p.name}.img")
            try {
                out.parentFile?.mkdirs()
                var written = 0L
                val ok = java.io.FileOutputStream(out).use { fos ->
                    V6DaProtocol(port).readFlash(p.start, p.size) { chunk -> fos.write(chunk); written += chunk.size }
                }
                if (!ok) { term("V6 读取失败"); return }
                term("已保存: ${out.absolutePath} ($written 字节)")
            } catch (e: Exception) { term("保存失败: ${e.message}") }
            return
        }
        term("读取 ${p.name} (${PartTable.humanSize(p.size)}) ...")
        val data = V5DaProtocol(port).readPartition(p.start, p.size) { done ->
            if (done % (4L * 1024 * 1024) < 0x10000) term("  已读 ${PartTable.humanSize(done)}")
        }
        if (data == null) { term("读取失败"); return }
        val out = java.io.File(Environment.getExternalStorageDirectory(), "Download/DSH-Go/dump_${p.name}.img")
        try { out.parentFile?.mkdirs(); out.writeBytes(data); term("已保存: ${out.absolutePath} (${data.size} 字节)") }
        catch (e: Exception) { term("保存失败: ${e.message}") }
    }

    private fun doFlashPart() {
        val arg = lastArg ?: run { term("用法: flash <分区名|序号>（先用「选择镜像」按钮选文件）"); return }
        if (parts.isEmpty()) { term("先运行 parts"); return }
        val p = findPart(arg) ?: run { term("没找到分区: $arg"); return }
        val img = selectedImage ?: run { term("请先点「选择镜像」选一个 .img"); return }
        if (img.size > p.size) { term("镜像 ${img.size} 字节 > 分区 ${p.size} 字节，拒绝"); return }
        val port = manager.activePortOrNull() ?: return
        if (soc?.generation == "V6") {
            term("V6 写入 ${p.name} ← ${img.size} 字节 ...")
            val ok = V6DaProtocol(port).writeFlash(p.start, img)
            term(if (ok) "写入成功 ✓" else "写入失败 ✗")
            return
        }
        term("写入 ${p.name} ← ${img.size} 字节 ...")
        val ok = V5DaProtocol(port).writePartition(p.start, img) { done ->
            if (done % (4L * 1024 * 1024) < 0x10000) term("  已写 ${PartTable.humanSize(done)}")
        }
        term(if (ok) "写入成功 ✓" else "写入失败 ✗")
    }

    /** sec：读目标配置与 SOC_ID，判断是否需要授权 */
    private fun doSec() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val pl = manager.protocolOrNull() ?: run { term("协议未建立"); return }
        port.setTimeout(3000)
        try {
            val cfg = pl.getTargetConfig()
            term("目标配置(0xD8): ${cfg ?: "无响应"}")
            if (cfg != null && cfg.length >= 8) {
                val v = cfg.substring(0, 8).toLongOrNull(16) ?: 0L
                fun bit(n: Int) = if ((v shr n) and 1L == 1L) "开" else "关"
                term("  SBC=${bit(0)} SLA=${bit(1)} DAA=${bit(2)} SWJTAG=${bit(3)}")
            }
            val soc = pl.getSocId()
            term("SOC_ID: ${soc ?: "无响应（或被拒）"}")
        } catch (e: Exception) {
            term("sec 异常: ${e.message}")
        } finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    /** probe8：1KB 假数据走完整 SEND_DA（安全，不执行） */
    private fun doProbe8() {
        val port = manager.activePortOrNull() ?: run { term("端口未连接"); return }
        val n = 0x400
        val payload = ByteArray(n) { (it and 0xFF).toByte() }
        fun be(v: Int) = byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
        port.setTimeout(3000)
        try {
            port.write(byteArrayOf(0xD7.toByte()))
            val e = port.readByteOrNull()
            term("echo(0xD7)=${e?.let { "0x%02X".format(it) } ?: "无"}")
            port.write(be(0x00200000) + be(n) + be(0))
            val echo = port.readSome(8, 800)
            term("回显 ${echo.size}B: ${echo.joinToString("") { "%02X".format(it) }}")
            port.write(payload)
            port.writeZlp()
            Thread.sleep(150)
            val cs = port.readSome(4, 3000)
            term("校验/状态 ${cs.size}B: ${cs.joinToString("") { "%02X".format(it) }}")
            term("残留=${port.rxPending()}")
        } catch (ex: Exception) {
            term("probe8 异常: ${ex.message}")
        } finally { port.setTimeout(MtkTimeouts.MAX_TIMEOUT) }
    }

    private fun doVer() {
        val s = soc ?: run { term("未连接"); return }
        if (s.generation == "V6") {
            term("GET-DA-INFO: ${if (V6DaProtocol(manager.activePortOrNull() ?: return).getDaInfo()) "OK" else "无响应"}")
        } else {
            val port = manager.activePortOrNull() ?: run { term("端口为空"); return }
            term("DA 版本: ${V5DaProtocol(port).getDaVersion()}")
        }
    }

    private fun doGpt() {
        val s = soc ?: run { term("未连接"); return }
        val port = manager.activePortOrNull() ?: run { term("端口为空"); return }
        if (s.generation == "V6") {
            val list = V6DaProtocol(port).readPartitionTable()
            if (list == null) { term("V6 读分区表失败"); return }
            parts = list
            term("V6 分区表: ${parts.size} 个")
            parts.take(20).forEach { p ->
                term("  %2d %-20s %s".format(p.index, p.name, PartTable.humanSize(p.size)))
            }
            return
        }
        val t = V5DaProtocol(port).getPartitionTable()
        term(if (t != null) "分区表: ${t.size} 字节" else "分区表读取失败")
    }

    override fun onDestroy() {
        try { copyLogToClipboard() } catch (_: Exception) {}
        super.onDestroy()
        running = false
        pollJob?.cancel(); monitorJob?.cancel(); keepAliveJobRef?.cancel()
        // 不在 onDestroy 里杀 antumbra：Activity 被回收时 destroy() 会把 antumbra 一并结束（退出码 137）
        scope.cancel()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        manager.disconnect()
    }
}
