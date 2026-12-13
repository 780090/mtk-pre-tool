// ============================================================
// V6DaProtocol.kt — MTK V6 (XML) 协议
// 参考: mtkclient/Library/DA/xmlflash/{xml_lib.py, xml_cmd.py}
//   包 = 12 字节头(magic, type=1, len) + UTF-8 文本 + NUL
//   len = 文本字节数 + 1（含结尾 NUL）
//   会话: CMD:START → 命令 → ack → CMD:END
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "V6DaProtocol"

/** BROM/DA 硬件信息 */
data class BromHwInfo(
    val hwCode: Int = 0,
    val hwSubCode: Int = 0,
    val hwVersion: Int = 0,
    val swVersion: Int = 0,
    val meId: String = "",
    val socId: String = "",
    val securityBoot: Boolean = false,
    val securityDaAuth: Boolean = false,
    val securitySla: Boolean = false,
) {
    val needAuth: Boolean get() = securityDaAuth || securitySla
    override fun toString(): String =
        "hw=0x%04X sub=0x%04X 安全启动=%s DA授权=%s SLA=%s"
            .format(hwCode, hwSubCode, yn(securityBoot), yn(securityDaAuth), yn(securitySla))
    private fun yn(b: Boolean) = if (b) "是" else "否"
}

private const val V6_MAGIC = 0xFEEEEEEF.toInt()
private const val V6_TYPE_FLOW = 1
private const val V6_TYPE_MESSAGE = 2
private const val V6_XML_DECL = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"

class V6DaProtocol(private val port: MtkPort) {

    // ---------- 底层收发 ----------

    /** 发 XML（12 字节头 + UTF-8 + NUL，len = 字节数+1） */
    fun sendXml(xml: String): Boolean = try {
        val body = xml.toByteArray(Charsets.UTF_8) + 0
        val hdr = ByteArray(12)
        putLe32(hdr, 0, V6_MAGIC)
        putLe32(hdr, 4, V6_TYPE_FLOW)
        putLe32(hdr, 8, body.size)
        port.write(hdr)
        port.write(body)
        Log.d(TAG, "[TX] ${xml.take(140)}")
        true
    } catch (e: Exception) {
        Log.e(TAG, "sendXml: ${e.message}")
        false
    }

    /** 读一个包，返回 (type, text)；超时返回 null */
    private fun readPacket(timeoutMs: Int): Pair<Int, String>? {
        port.setTimeout(timeoutMs.toLong())
        return try {
            val hdr = port.readExact(12)
            val magic = getLe32(hdr, 0)
            val type = getLe32(hdr, 4)
            val len = getLe32(hdr, 8)
            if (magic != V6_MAGIC) {
                Log.e(TAG, "包 magic 错误: 0x%08X".format(magic))
                return null
            }
            var realLen = len
            if (type == V6_TYPE_MESSAGE) {
                // MESSAGE 包是 16 字节头：多 4 字节 priority，且 length 含这 4 字节
                try { port.readExact(4) } catch (e: Exception) { return null }
                realLen = len - 4
            }
            if (realLen < 0 || realLen > 8 * 1024 * 1024) return null
            val body = if (realLen > 0) port.readExact(realLen) else ByteArray(0)
            val text = String(body, Charsets.UTF_8).trim('\u0000')
            if (type == V6_TYPE_MESSAGE) Log.i(TAG, "[DA] $text")
            Pair(type, text)
        } catch (e: Exception) {
            Log.w(TAG, "读包失败: ${e.message}")
            null
        } finally {
            port.setTimeout(MtkTimeouts.MAX_TIMEOUT)
        }
    }

    /** 发 ack（OK\0） */
    /** ack：header.len=4，body = 'O','K',0,0（mtkclient xsend("OK\0")） */
    fun ack(): Boolean = try {
        val body = byteArrayOf(0x4F, 0x4B, 0x00, 0x00)
        val hdr = ByteArray(12)
        putLe32(hdr, 0, V6_MAGIC)
        putLe32(hdr, 4, V6_TYPE_FLOW)
        putLe32(hdr, 8, body.size)
        port.write(hdr); port.write(body)
        Log.d(TAG, "[TX] ACK(4B)")
        true
    } catch (e: Exception) { Log.e(TAG, "ack: ${e.message}"); false }

    /** 读协议响应（跳过日志包） */
    fun getResponse(timeoutMs: Int = 5000): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val (type, text) = readPacket(1500) ?: continue
            if (type == V6_TYPE_FLOW) return text
        }
        return null
    }

    /** 从响应里取 <command> 值 */
    fun fieldCommand(xml: String): String {
        val s = xml.indexOf("<command>")
        val e = xml.indexOf("</command>")
        if (s < 0 || e <= s) return ""
        return xml.substring(s + 9, e)
    }

    // ---------- 命令构造 ----------

    fun buildDa(cmd: String, arg: String = ""): String {
        val argPart = if (arg.isEmpty()) "" else "<arg>$arg</arg>"
        return "$V6_XML_DECL<da><version>1.0</version><command>CMD:$cmd</command>$argPart</da>"
    }

    fun buildBrom(cmd: String, arg: String): String =
        "$V6_XML_DECL<brom><version>1.0</version><command>CMD:$cmd</command><arg>$arg</arg></brom>"

    /** 发命令并等 CMD:END 确认 */
    fun sendCommand(xml: String): Boolean {
        if (!sendXml(xml)) return false
        val r1 = getResponse() ?: return false
        if (!r1.contains("OK")) Log.w(TAG, "响应非 OK: ${r1.take(120)}")

        var guard = 0
        while (guard++ < 200) {
            val r = getResponse() ?: return false
            when (val c = fieldCommand(r)) {
                "CMD:END" -> {
                    ack()
                    // CMD:END 之后 DA 会再发一个 CMD:START，必须读掉，否则后面全部错位
                    val after = getResponse(3000)
                    Log.d(TAG, "END 后收到: ${after?.take(80) ?: "无"}")
                    return true
                }
                "CMD:PROGRESS-REPORT" -> {
                    ack()   // 只 ack，绝不重发命令
                }
                else -> {
                    Log.w(TAG, "命令结果: $c")
                    return c.isNotEmpty()
                }
            }
        }
        return false
    }

    // ---------- DA 命令 ----------

    fun notifyInitHw(): Boolean = sendCommand(buildDa("NOTIFY-INIT-HW"))

    fun hostSupportedCommands(cap: String =
        "CMD:DOWNLOAD-FILE^1@CMD:FILE-SYS-OPERATION^1@CMD:PROGRESS-REPORT^1@CMD:UPLOAD-FILE^1@"): Boolean =
        sendCommand(buildDa("HOST-SUPPORTED-COMMANDS", "<host_capability>$cap</host_capability>"))

    fun setRuntimeParameter(logLevel: String = "INFO", logChannel: String = "UART",
                            systemOs: String = "LINUX", version: String = "1.1",
                            battery: String = "AUTO-DETECT", initDram: Boolean = true): Boolean =
        sendCommand(buildDa("SET-RUNTIME-PARAMETER",
            "<checksum_level>NONE</checksum_level>" +
            "<battery_exist>$battery</battery_exist>" +
            "<da_log_level>$logLevel</da_log_level>" +
            "<log_channel>$logChannel</log_channel>" +
            "<system_os>$systemOs</system_os>" +
            "<version>$version</version>" +
            "<initialize_dram>${if (initDram) "TRUE" else "FALSE"}</initialize_dram>"))

    fun setHostInfo(info: String = ""): Boolean =
        sendCommand(buildDa("SET-HOST-INFO", if (info.isEmpty()) "" else "<info>$info</info>"))

    // ---- 分区/闪存操作 ----
    fun readPartitionTable(hostOffset: Long = 0x8000000, length: Int = 0x200000): Boolean =
        sendCommand(buildDa("READ-PARTITION-TABLE",
            "<host_mem_offset>0x%X</host_mem_offset><length>0x%X</length>".format(hostOffset, length)))

    fun writePartition(partition: String, hostOffset: Long, length: Long): Boolean =
        sendCommand(buildDa("WRITE-PARTITION",
            "<partition>%s</partition>".format(partition) +
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))

    fun readPartition(partition: String, hostOffset: Long, length: Long): Boolean =
        sendCommand(buildDa("READ-PARTITION",
            "<partition>%s</partition>".format(partition) +
            "<target_file>MEM://0x%X:0x%X</target_file>".format(hostOffset, length)))

    fun erasePartition(partition: String): Boolean =
        sendCommand(buildDa("ERASE-PARTITION", "<partition>$partition</partition>"))

    fun readFlash(addr: Long, length: Long): Boolean =
        sendCommand(buildDa("READ-FLASH",
            "<address>0x%X</address><length>0x%X</length>".format(addr, length)))

    fun writeFlash(addr: Long, length: Long, hostOffset: Long): Boolean =
        sendCommand(buildDa("WRITE-FLASH",
            "<address>0x%X</address><length>0x%X</length>".format(addr, length) +
            "<source_file>MEM://0x%X</source_file>".format(hostOffset)))

    fun eraseFlash(addr: Long, length: Long): Boolean =
        sendCommand(buildDa("ERASE-FLASH",
            "<address>0x%X</address><length>0x%X</length>".format(addr, length)))

    // ---- 安全（vivo 授权核心）----
    /** 索要授权令牌（SECURITY-GET-AUTH-TOKEN）*/
    fun securityGetAuthToken(hostOffset: Long = 0x8000000, length: Int = 0x100000): Boolean =
        sendCommand(buildDa("SECURITY-GET-AUTH-TOKEN",
            "<target_file>MEM://0x%X:0x%X</target_file>".format(hostOffset, length)))

    /** 写入授权应答（SECURITY-WRITE-AUTH）*/
    fun securityWriteAuth(hostOffset: Long = 0x8000000, length: Int = 0x100000): Boolean =
        sendCommand(buildDa("SECURITY-WRITE-AUTH",
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))

    /** 设置刷写策略（关闭/放开鉴权）*/
    fun securitySetFlashPolicy(hostOffset: Long = 0x8000000, length: Int = 0x100000): Boolean =
        sendCommand(buildDa("SECURITY-SET-FLASH-POLICY",
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))

    /** 设置 AllInOne 签名 */
    fun securitySetAllInOneSignature(hostOffset: Long = 0x8000000, length: Int = 0x100000): Boolean =
        sendCommand(buildDa("SECURITY-SET-ALLINONE-SIGNATURE",
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))

    /** 读设备固件安全信息（返回 SLA 挑战 rnd/hrid/socid）*/
    fun securityGetDevFwInfo(hostOffset: Long = 0x8000000, length: Int = 0x100000): Boolean =
        sendCommand(buildDa("SECURITY-GET-DEV-FW-INFO",
            "<target_file>MEM://0x%X:0x%X</target_file>".format(hostOffset, length)))

    /** 写私有证书 */
    fun writePrivateCert(hostOffset: Long, length: Long): Boolean =
        sendCommand(buildDa("WRITE-PRIVATE-CERT",
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))

    // ---- 信息查询 ----
    fun getDaInfo(): Boolean = sendCommand(buildDa("GET-DA-INFO"))
    fun getSysProperty(name: String = "ro.boot.verifiedbootstate"): Boolean =
        sendCommand(buildDa("GET-SYS-PROPERTY", "<name>$name</name>"))
    fun getDownloadedImageFeedback(): Boolean = sendCommand(buildDa("GET-DOWNLOADED-IMAGE-FEEDBACK"))
    fun getHwInfo(hostOffset: Long = 0x8000000, length: Int = 0x200000): Boolean =
        sendCommand(buildDa("GET-HW-INFO",
            "<target_file>MEM://0x%X:0x%X</target_file>".format(hostOffset, length)))

    // ---- 调试/控制 ----
    fun debugUfs(): Boolean = sendCommand(buildDa("DEBUG:UFS"))
    fun debugDramRepair(hostOffset: Long = 0x10000, length: Int = 0x1000): Boolean =
        sendCommand(buildDa("DEBUG:DRAM-REPAIR",
            "<mem_offset>0x%X</mem_offset><mem_length>0x%X</mem_length>".format(hostOffset, length)))
    fun ramTest(startAddr: Long = 0x4000000, length: Int = 0x100000): Boolean =
        sendCommand(buildDa("RAM-TEST",
            "<start_address>0x%X</start_address><length>0x%X</length>".format(startAddr, length)))
    fun emmcControl(op: String): Boolean = sendCommand(buildDa("EMMC-CONTROL", "<operation>$op</operation>"))
    fun setBootMode(mode: String = "testmode"): Boolean =
        sendCommand(buildDa("SET-BOOT-MODE", "<mode>$mode</mode>"))
    fun setRsc(hostOffset: Long, length: Long): Boolean =
        sendCommand(buildDa("SET-RSC", "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))
    fun readEfuse(hostOffset: Long = 0x11EE0000, length: Int = 0x200): Boolean =
        sendCommand(buildDa("READ-EFUSE",
            "<target_file>MEM://0x%X:0x%X</target_file>".format(hostOffset, length)))
    fun writeEfuse(hostOffset: Long, length: Long): Boolean =
        sendCommand(buildDa("WRITE-EFUSE",
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))
    fun reboot(disconnect: Boolean = false): Boolean =
        sendCommand(buildDa("REBOOT", "<disconnect>${if (disconnect) "TRUE" else "FALSE"}</disconnect>"))
    fun flashAll(): Boolean = sendCommand(buildDa("FLASH-ALL"))
    fun fileSysOperation(op: String, path: String): Boolean =
        sendCommand(buildDa("FILE-SYS-OPERATION",
            "<operation>$op</operation><filename>$path</filename>"))

    /**
     * 加载 DA2：BOOT-TO → 应答 DOWNLOAD-FILE → 分块发送 → CMD:END → CMD:START
     * da2 必须已剥掉签名
     */
    fun loadDa2(da2: ByteArray, atAddr: Long = 0x40000000L): Boolean {
        if (!bootTo(atAddr, atAddr, 0, da2.size.toLong())) { Log.e(TAG, "BOOT-TO 失败"); return false }
        // 等 DA 发 DOWNLOAD-FILE 请求
        var pktLength = 0x1000
        var started = false
        var guard = 0
        while (guard++ < 50 && !started) {
            val r = getResponse(5000) ?: return false
            val c = fieldCommand(r)
            if (c == "CMD:DOWNLOAD-FILE") {
                val m = Regex("packet_length[^0-9]*([0-9]+)").find(r)
                if (m != null) m.groupValues[1].toIntOrNull()?.let { if (it > 0) pktLength = it }
                started = true
            } else if (c != "CMD:PROGRESS-REPORT") {
                Log.w(TAG, "等 DOWNLOAD-FILE 时收到: $c")
            }
        }
        if (!started) { Log.e(TAG, "没收到 DOWNLOAD-FILE"); return false }
        Log.i(TAG, "DA2 下载开始，包长 ${pktLength}，总长 ${da2.size}")

        var off = 0
        fun ackValue(v: Int): Boolean {
            val s = "OK@0x%X".format(v)
            return try {
                val body = (s + "\u0000").toByteArray(Charsets.UTF_8)
                val hdr = ByteArray(12)
                putLe32(hdr, 0, V6_MAGIC); putLe32(hdr, 4, V6_TYPE_FLOW); putLe32(hdr, 8, body.size)
                port.write(hdr); port.write(body)
                val r = getResponse(5000) ?: return false
                r.contains("OK")
            } catch (e: Exception) { false }
        }
        if (!ackValue(da2.size)) { Log.e(TAG, "首个 OK@len 失败"); return false }
        while (off < da2.size) {
            val n = minOf(pktLength, da2.size - off)
            if (!ackValue(0)) { Log.e(TAG, "OK@0 失败 @$off"); return false }
            try { port.write(da2.copyOfRange(off, off + n)) } catch (e: Exception) { Log.e(TAG, "写块失败: ${e.message}"); return false }
            off += n
            if (off % (pktLength * 8) == 0 || off >= da2.size) Log.i(TAG, "DA2 进度 $off/${da2.size}")
        }
        // 结束
        if (!sendCommand(buildDa("END"))) return false
        // 第二次初始化
        hostSupportedCommands()
        notifyInitHw()
        Log.i(TAG, "DA2 加载完成 ✓")
        return true
    }

    fun bootTo(atAddr: Long, jmpAddr: Long, hostOffset: Long, length: Long): Boolean =
        sendCommand(buildDa("BOOT-TO",
            "<at_address>0x%X</at_address><jmp_address>0x%X</jmp_address>".format(atAddr, jmpAddr) +
            "<source_file>MEM://0x%X:0x%X</source_file>".format(hostOffset, length)))

    fun canHigherUsbSpeed(hostOffset: Long = 0x8000000, length: Long = 0x40): Boolean =
        sendCommand(buildDa("CAN-HIGHER-USB-SPEED",
            "<target_file>MEM://0x%X:0x%X</target_file>".format(hostOffset, length)))

    fun readRegister(bitWidth: Int, baseAddr: Long, memOffset: Long): Boolean =
        sendCommand(buildDa("READ-REGISTER",
            "<bit_width>$bitWidth</bit_width><base_address>0x%X</base_address>".format(baseAddr) +
            "<mem_offset>0x%X</mem_offset>".format(memOffset)))

    fun writeRegister(bitWidth: Int, baseAddr: Long, value: Long): Boolean =
        sendCommand(buildDa("WRITE-REGISTER",
            "<bit_width>$bitWidth</bit_width><base_address>0x%X</base_address>".format(baseAddr) +
            "<value>0x%X</value>".format(value)))

    // ---------- 启动握手 ----------

    /** 等 DA 发来 CMD:START（DA1 跳转成功后） */
    fun waitForDaStart(timeoutMs: Int = 15000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val (type, text) = readPacket(2000) ?: continue
            if (type != V6_TYPE_FLOW) continue
            Log.i(TAG, "DA 启动消息: ${text.take(120)}")
            if (text.contains("CMD:START")) {
                ack()
                /// 初始化序列（与 mtkclient xml_lib.upload_da1 一致）
                setRuntimeParameter()
                hostSupportedCommands()
                notifyInitHw()
                setHostInfo()
                return true
            }
        }
        Log.e(TAG, "等待 CMD:START 超时")
        return false
    }

    // ---------- BROM 层 ----------

    /** BROM 查询硬件信息（V6 设备在 BROM 阶段可用） */
    fun bromGetHwInfo(): BromHwInfo? {
        if (!sendXml(buildBrom("GET-HW-INFO", "<target_file>MEM://0x0:0x0</target_file>"))) return null
        val deadline = System.currentTimeMillis() + 5000
        val sb = StringBuilder()
        while (System.currentTimeMillis() < deadline) {
            val (_, text) = readPacket(1500) ?: continue
            sb.append(text)
            if (text.contains("</brom_hw_info>") || text.contains("</brom>")) break
        }
        if (sb.isEmpty()) return null
        return parseBromHwInfo(sb.toString())
    }

    /** 解析 brom_hw_info 响应 */
    fun parseBromHwInfo(xml: String): BromHwInfo? {
        fun tag(n: String): String? {
            val s = xml.indexOf("<$n>"); val e = xml.indexOf("</$n>")
            if (s < 0 || e <= s) return null
            return xml.substring(s + n.length + 2, e)
        }
        fun num(n: String): Int = tag(n)?.removePrefix("0x")?.removePrefix("0X")?.toIntOrNull(16) ?: 0
        fun bool(n: String): Boolean {
            val v = tag(n)?.lowercase() ?: return false
            return v == "true" || v == "1" || v == "yes"
        }
        if (tag("chip_hw_code") == null && !xml.contains("hw_info")) {
            Log.w(TAG, "非 hw_info 响应: ${xml.take(160)}")
            return null
        }
        return BromHwInfo(
            hwCode = num("chip_hw_code"), hwSubCode = num("chip_hw_sub_code"),
            hwVersion = num("chip_hw_version"), swVersion = num("chip_sw_version"),
            meId = tag("me_id") ?: "", socId = tag("soc_id") ?: "",
            securityBoot = bool("security_boot_enabled"),
            securityDaAuth = bool("security_da_auth_enabled"),
            securitySla = bool("security_sla_enabled"),
        )
    }

    // ---------- 工具 ----------
    companion object {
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
}
