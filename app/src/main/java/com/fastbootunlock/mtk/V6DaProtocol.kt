// ============================================================
// V6DaProtocol.kt — MTK V6 (XML) DA 协议（整包移植 mtkclient xmlflash）
// 参考: mtkclient/Library/DA/xmlflash/{xml_param.py, xml_cmd.py, xml_lib.py}
//   - xsend/xread 封包、ack 流程
//   - CMD:DOWNLOAD-FILE / CMD:UPLOAD-FILE 数据流
//   - BOOT-TO / DA2 上传、SLA、分区表、READ-FLASH / WRITE-FLASH
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "V6DaProtocol"

private const val V6_MAGIC = 0xFEEEEEEF.toInt()
private const val V6_DT_FLOW = 1
private const val V6_DT_MESSAGE = 2
private const val V6_XML_DECL = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
private const val V6_MAX_PACKET = 16 * 1024 * 1024

/** DA 发来的 CMD:DOWNLOAD-FILE：要 host 给它发数据（upload()） */
data class V6DwnFile(
    val checksum: String,
    val info: String,
    val sourceFile: String,
    val packetLength: Int,
)

/** DA 发来的 CMD:UPLOAD-FILE：DA 要把数据发给 host（download()） */
data class V6UpFile(
    val checksum: String,
    val info: String,
    val targetFile: String,
    val packetLength: Int,
)

/** DA 发来的 CMD:FILE-SYS-OPERATION */
data class V6FileSysOp(val key: String, val filePath: String)

/** GET-HW-INFO 解析出的存储信息 */
data class V6HwInfo(
    val storage: String,
    val blockSize: Int,
    val ramSize: Long = 0,
    val lu0Size: Long = 0,
    val lu1Size: Long = 0,
    val lu2Size: Long = 0,
    val lu3Size: Long = 0,
    val userSize: Long = 0,
) {
    val flashSize: Long get() = when (storage.uppercase()) {
        "UFS" -> maxOf(lu0Size, lu1Size, lu2Size, lu3Size)
        else -> userSize
    }
}

class V6DaProtocol(private val port: MtkPort) {

    var storageType: String = ""
        private set
    var blockSize: Int = 512
        private set
    var hwInfo: V6HwInfo? = null
        private set

    companion object {
        /** 由 getHwInfo() 更新，供之后新建的实例使用 */
        @Volatile var gStorageType: String = ""
        @Volatile var gBlockSize: Int = 512

        fun getLe16(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun getLe32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
        fun putLe32(b: ByteArray, o: Int, v: Int) {
            b[o] = (v and 0xFF).toByte()
            b[o + 1] = ((v shr 8) and 0xFF).toByte()
            b[o + 2] = ((v shr 16) and 0xFF).toByte()
            b[o + 3] = ((v shr 24) and 0xFF).toByte()
        }
    }

    // ---------- 小工具 ----------

    private fun r32(b: ByteArray, o: Int): Int = getLe32(b, o)
    private fun w32(b: ByteArray, o: Int, v: Int) = putLe32(b, o, v)

    private fun getField(data: String, field: String): String {
        val s = data.indexOf("<$field>")
        if (s < 0) return ""
        val e = data.indexOf("</$field>", s + field.length + 2)
        if (e < 0) return ""
        return data.substring(s + field.length + 2, e)
    }

    private fun hexOrDec(s: String): Long {
        val t = s.trim()
        if (t.isEmpty()) return 0
        if (t.startsWith("0x", true)) return t.substring(2).toLongOrNull(16) ?: 0
        return t.toLongOrNull(16) ?: 0
    }

    // ---------- 底层封包 ----------

    /** 发一个包（12B 头 + data） */
    fun xsend(data: ByteArray): Boolean = try {
        val hdr = ByteArray(12)
        w32(hdr, 0, V6_MAGIC); w32(hdr, 4, V6_DT_FLOW); w32(hdr, 8, data.size)
        port.write(hdr); port.write(data)
        true
    } catch (e: Exception) { Log.e(TAG, "xsend: ${e.message}"); false }

    /** 发文本（末尾自动补 NUL，长度含 NUL） */
    fun xsendText(text: String): Boolean =
        xsend(text.toByteArray(Charsets.UTF_8) + byteArrayOf(0))

    fun ack(): Boolean = xsend(byteArrayOf(0x4F, 0x4B, 0x00, 0x00))

    /** ack 数值：OK@0x…（python: xsend(f"OK@{hex(length)}\0")） */
    fun ackValue(length: Long): Boolean = xsendText("OK@0x%x\u0000".format(length))

    fun ackText(text: String): Boolean = xsendText("OK@$text\u0000")

    /** 读一个包；跳过 MESSAGE 包；返回 (datatype, length) */
    private fun xread(): Pair<Int, Int>? {
        var guard = 0
        while (guard++ < 100000) {
            val hdr = try { port.readExact(12) } catch (e: Exception) { return null }
            if (hdr.size < 12) return null
            val magic = r32(hdr, 0)
            if (magic != V6_MAGIC) { Log.e(TAG, "xread magic=0x%08X".format(magic)); return null }
            val type = r32(hdr, 4)
            var len = r32(hdr, 8)
            if (type == V6_DT_MESSAGE) {
                val prio = try { r32(port.readExact(4), 0) } catch (e: Exception) { 0 }
                len -= 4
                if (len in 0..V6_MAX_PACKET) {
                    val body = try {
                        if (len == 0) ByteArray(0) else port.readExact(len)
                    } catch (e: Exception) { ByteArray(0) }
                    Log.i(TAG, "[DA:$prio] ${String(body, Charsets.UTF_8).trimEnd('\u0000')}")
                }
                continue
            }
            if (type == V6_DT_FLOW) return Pair(type, len)
            if (len in 1..V6_MAX_PACKET) try { port.readExact(len) } catch (_: Exception) {}
        }
        return null
    }

    /** 读一条 FLOW 响应（跳过 MESSAGE 日志包），返回文本 */
    fun getResponse(): String {
        val h = xread() ?: return ""
        if (h.first != V6_DT_FLOW) return ""
        val len = h.second
        if (len < 0 || len > V6_MAX_PACKET) return ""
        val data = try {
            if (len == 0) ByteArray(0) else port.readExact(len)
        } catch (e: Exception) { return "" }
        return String(data, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun getResponseData(): ByteArray {
        val h = xread() ?: return ByteArray(0)
        if (h.first != V6_DT_FLOW) return ByteArray(0)
        val len = h.second
        if (len <= 0 || len > V6_MAX_PACKET) return ByteArray(0)
        return try { port.readExact(len) } catch (e: Exception) { ByteArray(0) }
    }

    /**
     * 读一条命令结果；返回 (command, result)。
     * result 可能是 String / ByteArray / V6DwnFile / V6UpFile / V6FileSysOp
     */
    fun getCommandResult(): Pair<String, Any?> {
        var data = getResponse()
        var cmd = getField(data, "command")
        if (cmd.isEmpty() && data.contains("OK@")) {
            val after = data.substringAfter("@")
            val length = after.removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: 0L
            ack()
            val sresp = getResponse()
            if (sresp.contains("OK")) {
                ack()
                val buf = ByteArrayOutputStream()
                var remaining = length
                var guard = 0
                while (remaining > 0 && guard++ < 100000) {
                    val chunk = getResponseData()
                    if (chunk.isEmpty()) break
                    remaining -= chunk.size
                    buf.write(chunk)
                }
                ack()
                return Pair("", buf.toByteArray())
            }
        }
        if (cmd == "CMD:PROGRESS-REPORT") {
            ack()
            var d = ""
            var guard = 0
            while (d != "OK!EOT" && guard++ < 1000) {
                d = getResponse()
                ack()
            }
            data = getResponse()
            cmd = getField(data, "command")
        }
        when (cmd) {
            "CMD:START" -> { ack(); return Pair(cmd, "START") }
            "CMD:DOWNLOAD-FILE" -> {
                val checksum = getField(data, "checksum")
                val info = getField(data, "info")
                val sourceFile = getField(data, "source_file")
                val pl = hexOrDec(getField(data, "packet_length")).toInt()
                ack()
                return Pair(cmd, V6DwnFile(checksum, info, sourceFile, if (pl > 0) pl else 0x1000))
            }
            "CMD:UPLOAD-FILE" -> {
                val checksum = getField(data, "checksum")
                val info = getField(data, "info")
                val targetFile = getField(data, "target_file")
                val pl = hexOrDec(getField(data, "packet_length")).toInt()
                ack()
                return Pair(cmd, V6UpFile(checksum, info, targetFile, pl))
            }
            "CMD:FILE-SYS-OPERATION" -> {
                val key = getField(data, "key")
                val fp = getField(data, "file_path")
                ack()
                return Pair(cmd, V6FileSysOp(key, fp))
            }
        }
        if (cmd == "CMD:END") {
            val result = getField(data, "result")
            if (data.contains("<message>") && result != "OK") {
                return Pair(cmd, getField(data, "message"))
            }
            return Pair(cmd, result)
        }
        return Pair(cmd, "")
    }

    /** 发一条 DA 命令并读响应（上游 xml_lib.send_command） */
    fun sendCommand(xmldata: String, noack: Boolean = false): Any? {
        if (!xsendText(xmldata)) return false
        val result = getResponse()
        if (result == "OK") {
            if (noack) return true
            val cr = getCommandResult()
            if (cr.first == "CMD:END") {
                if (cr.second != "OK") { Log.w(TAG, "CMD:END: ${cr.second}"); return false }
                ack()
                val sc = getCommandResult()
                if (sc.first == "CMD:START") return true
                return false
            }
            return cr.second
        }
        if (result == "ERR!UNSUPPORTED") {
            getCommandResult()
            ack()
            val t = getCommandResult()
            if (t.first == "CMD:START") return false
            return false
        }
        if (result.contains("ERR!")) return result
        return false
    }

    /** 上传数据给 DA（CMD:DOWNLOAD-FILE 之后调用） */
    fun upload(result: V6DwnFile, data: ByteArray, display: Boolean = true, raw: Boolean = false): Boolean {
        val packetLength = if (result.packetLength > 0) result.packetLength else 0x1000
        val sourceFile = result.sourceFile
        val length: Int = if (sourceFile.contains(":")) {
            hexOrDec(sourceFile.substringAfterLast(":"))
                .let { if (it <= 0) data.size.toLong() else it }.toInt()
        } else data.size
        if (length <= 0 || length > V6_MAX_PACKET) { Log.e(TAG, "upload: 长度异常 $length"); return false }
        ackValue(length.toLong())
        var resp = getResponse()
        if (resp != "OK") { Log.e(TAG, "upload: ACK len 被拒: $resp"); return false }
        var pos = 0
        var remaining = length
        var guard = 0
        while (remaining > 0 && guard++ < 200000) {
            ackValue(0)
            resp = getResponse()
            if (!resp.contains("OK")) { Log.e(TAG, "upload: ACK0 被拒: $resp"); return false }
            val n = minOf(packetLength, data.size - pos)
            if (n <= 0) break
            if (!xsend(data.copyOfRange(pos, pos + n))) return false
            resp = getResponse()
            if (!resp.contains("OK")) { Log.e(TAG, "upload: 数据块被拒: $resp"); return false }
            pos += n
            remaining -= packetLength
        }
        if (raw) ack()
        val cr = getCommandResult()
        ack()
        if (cr.first == "CMD:END" && cr.second == "OK") {
            val nx = getCommandResult()
            return nx.first == "CMD:START"
        }
        Log.e(TAG, "upload: 结束: ${cr.first} ${cr.second}")
        getCommandResult()
        return false
    }

    /** 下载 DA 发来的文件数据 */
    fun download(result: V6UpFile): ByteArray? {
        val resp = getResponse()
        if (!resp.contains("OK@")) { Log.e(TAG, "download: $resp"); return null }
        val length = hexOrDec(resp.substringAfter("@"))
        ack()
        val sresp = getResponse()
        if (!sresp.contains("OK")) return null
        ack()
        val buf = ByteArrayOutputStream()
        var remaining = length
        var guard = 0
        while (remaining > 0 && guard++ < 100000) {
            val chunk = getResponseData()
            if (chunk.isEmpty()) return null
            buf.write(chunk)
            remaining -= chunk.size
        }
        ack()
        return buf.toByteArray()
    }

    /** 流式下载（分块回调） */
    fun downloadRaw(result: V6UpFile, onChunk: (ByteArray) -> Unit): Boolean {
        val resp = getResponse()
        if (!resp.contains("OK@")) { Log.e(TAG, "downloadRaw: $resp"); return false }
        val length = hexOrDec(resp.substringAfter("@"))
        ack()
        val sresp = getResponse()
        if (!sresp.contains("OK")) return false
        ack()
        var remaining = length
        var guard = 0
        while (remaining > 0 && guard++ < 100000) {
            val chunk = getResponseData()
            if (chunk.isEmpty()) return false
            remaining -= chunk.size
            onChunk(chunk)
            ack()
            val r = getResponse()
            if (!r.contains("OK")) return false
            ack()
        }
        return true
    }

    // ---------- XML 命令构造 ----------

    private fun createCmd(cmd: String, content: Map<String, List<String>>? = null, version: String = "1.0"): String {
        val sb = StringBuilder()
        sb.append(V6_XML_DECL).append("<da><version>").append(version)
            .append("</version><command>CMD:").append(cmd).append("</command>")
        if (content != null) {
            for ((k, v) in content) {
                sb.append('<').append(k).append('>')
                for (s in v) sb.append(s)
                sb.append("</").append(k).append('>')
            }
        }
        sb.append("</da>")
        return sb.toString()
    }

    fun cmdNotifyInitHw(): String = createCmd("NOTIFY-INIT-HW")

    fun cmdHostSupportedCommands(cap: String = "CMD:DOWNLOAD-FILE^1@CMD:FILE-SYS-OPERATION^1@CMD:PROGRESS-REPORT^1@CMD:UPLOAD-FILE^1@"): String =
        createCmd("HOST-SUPPORTED-COMMANDS", mapOf("arg" to listOf(
            "<host_capability>$cap</host_capability>")))

    fun cmdSetRuntimeParameter(checksumLevel: String = "NONE", batteryExist: String = "AUTO-DETECT",
                               daLogLevel: String = "INFO", logChannel: String = "UART",
                               systemOs: String = "LINUX", version: String = "1.1",
                               initializeDram: Boolean = true): String =
        createCmd("SET-RUNTIME-PARAMETER", mapOf(
            "arg" to listOf(
                "<checksum_level>$checksumLevel</checksum_level>",
                "<battery_exist>$batteryExist</battery_exist>",
                "<da_log_level>$daLogLevel</da_log_level>",
                "<log_channel>$logChannel</log_channel>",
                "<system_os>$systemOs</system_os>"),
            "adv" to listOf("<initialize_dram>${if (initializeDram) "YES" else "NO"}</initialize_dram>")
        ), version)

    fun cmdBootTo(atAddr: Long, jmpAddr: Long, hostOffset: Long = 0x7fe83c09a04cL, length: Long): String =
        createCmd("BOOT-TO", mapOf("arg" to listOf(
            "<at_address>0x%x</at_address>".format(atAddr),
            "<jmp_address>0x%x</jmp_address>".format(jmpAddr),
            "<source_file>MEM://0x%x:0x%x</source_file>".format(hostOffset, length))))

    fun cmdReadPartitionTable(hostMemOffset: Long = 0x7fe83c538720L, length: Long = 0x200000L): String =
        createCmd("READ-PARTITION-TABLE", mapOf("arg" to listOf(
            "<target_file>MEM://0x%x:0x%x</target_file>".format(hostMemOffset, length))))

    fun cmdWriteFlash(partition: String = "EMMC-USER", offset: Long = 0,
                      hostOffset: Long = 0x8000000L, length: Long): String =
        createCmd("WRITE-FLASH", mapOf("arg" to listOf(
            "<partition>$partition</partition>",
            "<offset>0x%x</offset>".format(offset),
            "<source_file>MEM://0x%x:0x%x</source_file>".format(hostOffset, length))))

    fun cmdReadFlash(partition: String = "EMMC-USER", offset: Long = 0, length: Long): String =
        createCmd("READ-FLASH", mapOf("arg" to listOf(
            "<partition>$partition</partition>",
            "<offset>0x%x</offset>".format(offset),
            "<length>0x%x</length>".format(length),
            "<target_file>ROM_0</target_file>")))

    fun cmdEraseFlash(partition: String = "EMMC-USER", offset: Long = 0, length: Long): String =
        createCmd("ERASE-FLASH", mapOf("arg" to listOf(
            "<partition>$partition</partition>",
            "<offset>0x%x</offset>".format(offset),
            "<length>0x%x</length>".format(length))))

    fun cmdErasePartition(partition: String): String =
        createCmd("ERASE-PARTITION", mapOf("arg" to listOf("<partition>$partition</partition>")))

    fun cmdGetSysProperty(key: String = "DA.SLA", hostMemOffset: Long = 0x7fe83c138700L, length: Long = 0x200000L): String =
        createCmd("GET-SYS-PROPERTY", mapOf("arg" to listOf(
            "<key>$key</key>",
            "<target_file>MEM://0x%x:0x%x</target_file>".format(hostMemOffset, length))))

    fun cmdGetHwInfo(hostMemOffset: Long = 0x7fe83c138700L, length: Long = 0x200000L): String =
        createCmd("GET-HW-INFO", mapOf("arg" to listOf(
            "<target_file>MEM://0x%x:0x%x</target_file>".format(hostMemOffset, length))))

    fun cmdGetDevInfo(hostMemOffset: Long = 0x8000000L, length: Long = 0x100000L): String =
        createCmd("SECURITY-GET-DEV-FW-INFO", mapOf("arg" to listOf(
            "<target_file>MEM://0x%x:0x%x</target_file>".format(hostMemOffset, length))))

    fun cmdGetDaInfo(memOffset: Long = 0x2000000L, memLength: Long = 0x20000L): String =
        createCmd("GET-DA-INFO", mapOf("arg" to listOf(
            "<target_file>MEM://0x%x:0x%x</target_file>".format(memOffset, memLength))))

    fun cmdCanHigherUsbSpeed(hostMemOffset: Long = 0x7fe8463ed240L, length: Long = 0x40L): String =
        createCmd("CAN-HIGHER-USB-SPEED", mapOf("arg" to listOf(
            "<target_file>MEM://0x%x:0x%x</target_file>".format(hostMemOffset, length))))

    fun cmdSetHostInfo(hostInfo: String = ""): String {
        val hi = if (hostInfo.isEmpty())
            SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).format(Date()) else hostInfo
        return createCmd("SET-HOST-INFO", mapOf("arg" to listOf("<info>$hi</info>")))
    }

    fun cmdEmmcControl(function: String = "GET-RPMB-STATUS",
                       memOffset: Long = 0x7fe83c338710L, memLength: Long = 0x200000L): String =
        createCmd("EMMC-CONTROL", mapOf("arg" to listOf(
            "<function>$function</function>",
            "<target_file>MEM://0x%x:0x%x</target_file>".format(memOffset, memLength))))

    fun cmdSecuritySetFlashPolicy(hostOffset: Long = 0x8000000L, length: Long = 0x100000L): String =
        createCmd("SECURITY-SET-FLASH-POLICY", mapOf("arg" to listOf(
            "<source_file>MEM://0x%x:0x%x</source_file>".format(hostOffset, length))))

    fun cmdSecuritySetAllInOneSignature(hostOffset: Long = 0x8000000L, length: Long = 0x100000L,
                                        filename: String? = null): String =
        createCmd("SECURITY-SET-ALLINONE-SIGNATURE", mapOf("arg" to listOf(
            "<source_file>${filename ?: "MEM://0x%x:0x%x".format(hostOffset, length)}</source_file>")))

    fun cmdReboot(disconnect: Boolean = false): String =
        createCmd("REBOOT", mapOf("arg" to listOf(
            "<action>${if (disconnect) "DISCONNECT" else "IMMEDIATE"}</action>")))

    fun cmdReadReg(bitWidth: Int = 32, baseAddress: Long = 0x1000,
                   memOffset: Long = 0x8000000L, memLength: Long = 0x4L): String =
        createCmd("READ-REGISTER", mapOf("arg" to listOf(
            "<bit_width>$bitWidth</bit_width>",
            "<base_address>0x%x</base_address>".format(baseAddress),
            "<target_file>MEM://0x%x:0x%x</target_file>".format(memOffset, memLength))))

    fun cmdWriteReg(bitWidth: Int = 32, baseAddress: Long = 0x1000,
                    memOffset: Long = 0x8000000L, memLength: Long = 0x4L): String =
        createCmd("WRITE-REGISTER", mapOf("arg" to listOf(
            "<bit_width>$bitWidth</bit_width>",
            "<base_address>0x%x</base_address>".format(baseAddress),
            "<source_file>MEM://0x%x:0x%x</source_file>".format(memOffset, memLength))))

    fun cmdGetDownloadedImageFeedback(memOffset: Long = 0x2000000L, memLength: Long = 0x20000L): String =
        createCmd("GET-DOWNLOADED-IMAGE-FEEDBACK", mapOf("arg" to listOf(
            "<target_file>MEM://0x%x:0x%x</target_file>".format(memOffset, memLength))))

    // ---------- 高层流程 ----------

    fun setupEnv(): Any? = sendCommand(cmdSetRuntimeParameter())

    fun setupHwInit(): Boolean {
        sendCommand(cmdHostSupportedCommands())
        sendCommand(cmdNotifyInitHw())
        return true
    }

    fun setupHostInfo(): Any? = sendCommand(cmdSetHostInfo())

    fun changeUsbSpeed(): Boolean {
        val r = sendCommand(cmdCanHigherUsbSpeed())
        if (r == false) return false
        return true
    }

    /** DA1 跳转后等 CMD:START → ack → 初始化序列 */
    fun waitForDaStart(timeoutMs: Int = 15000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            port.setTimeout(2000)
            while (System.currentTimeMillis() < deadline) {
                val cr = getCommandResult()
                if (cr.first == "CMD:START" || cr.second == "START") {
                    setupEnv()
                    setupHwInit()
                    setupHostInfo()
                    return true
                }
            }
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
        Log.e(TAG, "等待 CMD:START 超时")
        return false
    }

    /** 发送 BOOT-TO 并把 DA2 数据上传（CMD:DOWNLOAD-FILE 流） */
    fun bootTo(addr: Long, data: ByteArray): Boolean {
        val res = sendCommand(cmdBootTo(addr, addr, length = data.size.toLong()))
        if (res is V6DwnFile) return upload(res, data)
        Log.e(TAG, "bootTo 响应异常: $res")
        return false
    }

    /**
     * 加载 DA2：BOOT-TO → upload → setup_hw_init → CAN-HIGHER-USB-SPEED
     * → checkSla → getHwInfo（= xml_lib.upload_da 的 DA2 段）
     */
    fun loadDa2(da2: ByteArray, atAddr: Long = 0x40000000L): Boolean {
        if (!bootTo(atAddr, da2)) { Log.e(TAG, "boot_to 失败"); return false }
        Log.i(TAG, "DA2 已启动")
        setupHwInit()
        changeUsbSpeed()
        val sla = checkSla()
        Log.i(TAG, "DA XML SLA=${sla?.let { if (it) "enabled" else "disabled" } ?: "unknown"}")
        getHwInfo()
        return true
    }

    /** 读一个系统属性（字节） */
    fun getSysProperty(key: String = "DA.SLA", length: Long = 0x200000L): ByteArray? {
        val r = sendCommand(cmdGetSysProperty(key, length = length), noack = true)
        if (r != true) { Log.w(TAG, "GET-SYS-PROPERTY($key) 被拒: $r"); return null }
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile ?: return null
        val data = download(up) ?: return null
        val cr2 = getCommandResult()
        ack()
        if (cr2.second != "OK") return null
        val cr3 = getCommandResult()
        if (cr3.second != "START") return null
        return data
    }

    /** DA.SLA 开/关；null=未知 */
    fun checkSla(): Boolean? {
        val data = getSysProperty("DA.SLA") ?: return null
        val text = String(data, Charsets.UTF_8)
        val i = text.indexOf("item key=")
        if (i < 0) return null
        val rest = text.substring(i + 8)
        val gt = rest.indexOf('>')
        val lt = rest.indexOf('<', if (gt >= 0) gt else 0)
        if (gt < 0 || lt < 0) return null
        return rest.substring(gt + 1, lt) != "DISABLED"
    }

    /** 读设备固件安全信息（rnd/hrid/socid） */
    fun getDevInfo(): Map<String, String>? {
        val r = sendCommand(cmdGetDevInfo(), noack = true)
        if (r != true) return null
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile ?: return null
        val data = download(up) ?: return null
        val cr2 = getCommandResult()
        ack()
        if (cr2.second != "OK") return null
        val cr3 = getCommandResult()
        if (cr3.second != "START") return null
        val text = String(data, Charsets.UTF_8)
        val out = HashMap<String, String>()
        for (k in listOf("rnd", "hrid", "socid")) {
            val v = getField(text, k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    /** GET-HW-INFO：存储类型 / 块大小 / 各 LUN 大小 */
    fun getHwInfo(): Boolean {
        val r = sendCommand(cmdGetHwInfo(), noack = true)
        if (r != true) { Log.w(TAG, "GET-HW-INFO 被拒: $r"); return false }
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile ?: run {
            Log.w(TAG, "GET-HW-INFO: ${cr.first} ${cr.second}"); return false
        }
        val data = download(up) ?: return false
        val cr2 = getCommandResult()
        ack()
        if (cr2.second != "OK") { Log.w(TAG, "GET-HW-INFO END: ${cr2.second}"); return false }
        val cr3 = getCommandResult()
        if (cr3.second != "START") return false
        val xml = String(data, Charsets.UTF_8)
        val storage = getField(xml, "storage")
        storageType = storage
        gStorageType = storage
        var bs = hexOrDec(getField(xml, "block_size")).toInt()
        if (bs <= 0) bs = 512
        blockSize = bs
        gBlockSize = bs
        val info = V6HwInfo(
            storage = storage,
            blockSize = bs,
            ramSize = hexOrDec(getField(xml, "ram_size")),
            lu0Size = hexOrDec(getField(xml, "lua0_size")),
            lu1Size = hexOrDec(getField(xml, "lua1_size")),
            lu2Size = hexOrDec(getField(xml, "lua2_size")),
            lu3Size = hexOrDec(getField(xml, "lua3_size")),
            userSize = hexOrDec(getField(xml, "user_size")),
        )
        hwInfo = info
        Log.i(TAG, "hw_info: storage=$storage block=%d flash=%d".format(bs, info.flashSize))
        return true
    }

    /** 默认分区类型（XML 的 <partition> 值） */
    fun defaultPartType(): String = when (storageType.uppercase().ifEmpty { gStorageType.uppercase() }) {
        "UFS" -> "UFS-LUA2"
        "NAND" -> "NAND-WHOLE"
        "NOR" -> "NOR-WHOLE"
        else -> "EMMC-USER"
    }

    /** 读分区表（XML）→ PartInfo（start/size 为字节） */
    fun readPartitionTable(): List<PartInfo>? {
        val r = sendCommand(cmdReadPartitionTable(), noack = true)
        if (r != true) { Log.w(TAG, "READ-PARTITION-TABLE 被拒: $r"); return null }
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile ?: run {
            Log.w(TAG, "READ-PARTITION-TABLE: ${cr.first} ${cr.second}"); return null
        }
        val data = download(up) ?: return null
        val cr2 = getCommandResult()
        ack()
        if (cr2.second != "OK") { Log.w(TAG, "分区表 END: ${cr2.second}"); return null }
        val cr3 = getCommandResult()
        if (cr3.second != "START") return null
        val xml = String(data, Charsets.UTF_8)
        val out = ArrayList<PartInfo>()
        for (item in xml.split("<pt>")) {
            val name = getField(item, "name")
            if (name.isEmpty()) continue
            val start = hexOrDec(getField(item, "start"))
            val size = hexOrDec(getField(item, "size"))
            if (size <= 0) continue
            out.add(PartInfo(name, start, size, out.size))
        }
        return out
    }

    /** 读闪存（offset/length 字节），分块回调 */
    fun readFlash(offset: Long, length: Long, onChunk: (ByteArray) -> Unit): Boolean {
        val partType = defaultPartType()
        val r = sendCommand(cmdReadFlash(partType, offset, length), noack = true)
        if (r != true) { Log.w(TAG, "READ-FLASH 被拒: $r"); return false }
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile ?: run {
            Log.w(TAG, "READ-FLASH: ${cr.first} ${cr.second}"); return false
        }
        if (!downloadRaw(up, onChunk)) return false
        val cr2 = getCommandResult()
        if (cr2.second == "START") return true
        if (cr2.first == "CMD:END") {
            ack()
            val cr3 = getCommandResult()
            if (cr3.second == "START") return true
        }
        Log.w(TAG, "READ-FLASH 收尾: ${cr2.first} ${cr2.second}")
        return false
    }

    /** 写闪存（offset 字节）；数据按 512 对齐 */
    fun writeFlash(offset: Long, data: ByteArray): Boolean {
        val partType = defaultPartType()
        var d = data
        if (d.size % 512 != 0) {
            val pad = ByteArray(512 - d.size % 512)
            d = d + pad
        }
        val length = d.size.toLong()
        val r = sendCommand(cmdWriteFlash(partType, offset, length = length), noack = true)
        if (r != true) { Log.w(TAG, "WRITE-FLASH 被拒: $r"); return false }
        val cr = getCommandResult()
        val fs = cr.second as? V6FileSysOp ?: run {
            Log.w(TAG, "WRITE-FLASH: ${cr.first} ${cr.second}"); return false
        }
        if (fs.key != "FILE-SIZE") { Log.w(TAG, "WRITE-FLASH key=${fs.key}"); return false }
        ackValue(length)
        val cr2 = getCommandResult()
        val dw = cr2.second as? V6DwnFile ?: run {
            Log.w(TAG, "WRITE-FLASH 无 DOWNLOAD-FILE: ${cr2.first} ${cr2.second}"); return false
        }
        return upload(dw, d, raw = true)
    }

    fun eraseFlash(offset: Long, length: Long): Boolean {
        val r = sendCommand(cmdEraseFlash(defaultPartType(), offset, length))
        return r == true
    }

    /** 读 DA 信息（以 UPLOAD-FILE 方式返回） */
    fun getDaInfo(): Boolean {
        val r = sendCommand(cmdGetDaInfo(), noack = true)
        if (r != true) { Log.w(TAG, "GET-DA-INFO 被拒: $r"); return false }
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile ?: return false
        val data = download(up) ?: return false
        val cr2 = getCommandResult()
        ack()
        if (cr2.second != "OK") return false
        val cr3 = getCommandResult()
        if (cr3.second != "START") return false
        Log.i(TAG, "DA info: " + String(data, Charsets.UTF_8))
        return true
    }

    /** 生命周期状态（部分 DA） */
    fun checkLifecycle(): Boolean? {
        val r = sendCommand(cmdEmmcControl("LIFE-CYCLE-STATUS"), noack = true)
        if (r != true) return null
        val cr = getCommandResult()
        val up = cr.second as? V6UpFile
        if (up == null) {
            if (cr.first == "CMD:END") { ack(); getCommandResult() }
            return null
        }
        val data = download(up) ?: return null
        val cr2 = getCommandResult()
        ack()
        if (cr2.second == "OK") {
            val cr3 = getCommandResult()
            if (cr3.second == "START") return data.contentEquals(byteArrayOf(0x4F, 0x4B, 0x00))
        }
        return null
    }

    fun shutdown(): Boolean {
        val r = sendCommand(cmdReboot(false))
        return r == true
    }
}
