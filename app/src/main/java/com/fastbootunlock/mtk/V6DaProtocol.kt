// ============================================================
// V6DaProtocol.kt — MTK V6 (XML) 协议完整实现
// 命令表来源：SP Flash Tool V6 flash.dll 逆向
//   wcp2_cleanroom/da/download_agent_main/sp_flashtool_v6/
//   flash-lib-chimaera/flash/mt.bootrom/brom/boot_rom.cpp
// ============================================================
package com.fastbootunlock.mtk

import android.util.Log

private const val TAG = "V6DaProtocol"

/** V6 DA 命令全集（17 个，官方 flash.dll）*/
enum class V6Cmd(val tag: String) {
    HOST_SUPPORTED_COMMANDS("CMD:HOST-SUPPORTED-COMMANDS"),
    NOTIFY_INIT_HW("CMD:NOTIFY-INIT-HW"),
    SET_HOST_INFO("CMD:SET-HOST-INFO"),
    BOOT_TO("CMD:BOOT-TO"),
    CAN_HIGHER_USB_SPEED("CMD:CAN-HIGHER-USB-SPEED"),
    SWITCH_HIGHER_USB_SPEED("CMD:SWITCH-HIGHER-USB-SPEED"),
    DOWNLOAD_FILE("CMD:DOWNLOAD-FILE"),
    UPLOAD_FILE("CMD:UPLOAD-FILE"),
    PROGRESS_REPORT("CMD:PROGRESS-REPORT"),
    FILE_SYS_OPERATION("CMD:FILE-SYS-OPERATION"),
    READ_REGISTER("CMD:READ-REGISTER"),
    WRITE_REGISTER("CMD:WRITE-REGISTER"),
    RUN_PROGRAM("CMD:RUN-PROGRAM"),
    RUN_LOADER("CMD:RUN-LOADER"),
    ACTION("CMD:ACTION"),
    // BROM 侧
    GET_HW_INFO("CMD:GET-HW-INFO"),
}

/** BROM 硬件信息（GET-HW-INFO 响应）*/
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
    /** 是否需要授权才能继续 */
    val needAuth: Boolean get() = securityDaAuth || securitySla
    override fun toString(): String =
        "hw=0x%04X sub=0x%04X hwv=0x%04X swv=0x%04X 安全启动=%s DA授权=%s SLA=%s"
            .format(hwCode, hwSubCode, hwVersion, swVersion,
                    yn(securityBoot), yn(securityDaAuth), yn(securitySla))
    private fun yn(b: Boolean) = if (b) "是" else "否"
}

/**
 * V6 (XML) 协议实现
 *
 * 命令格式：
 *   <?xml version="1.0" encoding="utf-8"?>
 *   <da><version>1.0</version><command>CMD:XXX</command><arg>...</arg></da>
 * BROM 命令用 <brom> 根节点。
 * 会话用 <command>CMD:START</command> / <command>CMD:END</command> 包裹。
 */
class V6DaProtocol(private val port: MtkPort) {

    companion object {
        const val CMD_START = "<command>CMD:START</command>"
        const val CMD_END = "<command>CMD:END</command>"
        private const val XML_DECL = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
        private const val ACK_TIMEOUT_MS = 5000
        private const val MAX_ACK_BYTES = 1_000_000
    }

    private val rxBuf = StringBuilder()

    // ---------- 基础收发 ----------

    /** 发送原始文本 */
    private fun sendRaw(s: String): Boolean = try {
        Log.d(TAG, "[TX] ${s.take(160)}")
        port.write(s.toByteArray(Charsets.UTF_8))
        true
    } catch (e: Exception) {
        Log.e(TAG, "发送失败: ${e.message}")
        false
    }

    /** 读到指定结束标记为止（返回累计内容） */
    private fun readUntil(endTag: String, timeoutMs: Int = ACK_TIMEOUT_MS): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val b = port.readByteOrNull() ?: continue
            rxBuf.append(b.toInt().toChar())
            if (rxBuf.length > MAX_ACK_BYTES) break
            if (rxBuf.endsWith(endTag)) {
                val out = rxBuf.toString()
                rxBuf.clear()
                Log.d(TAG, "[RX] ${out.take(160)}")
                return out
            }
        }
        val out = rxBuf.toString()
        rxBuf.clear()
        if (out.isNotEmpty()) Log.w(TAG, "[RX超时] ${out.take(160)}")
        return out
    }

    /** 建立命令会话 */
    fun cmdStart(): Boolean = sendRaw(CMD_START) && readUntil("</command>").isNotEmpty()

    /** 结束命令会话 */
    fun cmdEnd(): Boolean = sendRaw(CMD_END)

    // ---------- XML 构造 ----------

    /** 构造 DA 命令 XML */
    private fun buildDa(cmd: V6Cmd, arg: String = ""): String {
        val argPart = if (arg.isEmpty()) "<arg></arg>" else "<arg>$arg</arg>"
        return "$XML_DECL<da><version>1.0</version><command>${cmd.tag}</command>$argPart</da>"
    }

    /** 构造 BROM 命令 XML */
    private fun buildBrom(cmd: V6Cmd, arg: String): String =
        "$XML_DECL<brom><version>1.0</version><command>${cmd.tag}</command><arg>$arg</arg></brom>"

    /** 发送 DA 命令并等 ACK（返回响应 XML 文本）*/
    fun execDa(cmd: V6Cmd, arg: String = ""): String {
        if (!cmdStart()) return ""
        sendRaw(buildDa(cmd, arg))
        val resp = readUntil("</da>").ifEmpty { readUntil("</command>", 1500) }
        cmdEnd()
        return resp
    }

    // ---------- 具体命令 ----------

    /** 查询主机支持的命令 */
    fun hostSupportedCommands(capability: String = "1.0"): String =
        execDa(V6Cmd.HOST_SUPPORTED_COMMANDS, "<host_capability>$capability</host_capability>")

    /** 通知硬件初始化 */
    fun notifyInitHw(): String = execDa(V6Cmd.NOTIFY_INIT_HW)

    /** 设置主机信息（含 packet_length）*/
    fun setHostInfo(writePktLen: Int, readPktLen: Int): String =
        execDa(V6Cmd.SET_HOST_INFO,
            "<info><packet_length><write>$writePktLen</write><read>$readPktLen</read></packet_length></info>")

    /** 跳转到地址 */
    fun bootTo(addr: Long): String =
        execDa(V6Cmd.BOOT_TO, "<at_address>0x%X</at_address>".format(addr))

    /** 查询能否提速 */
    fun canHigherUsbSpeed(): String = execDa(V6Cmd.CAN_HIGHER_USB_SPEED, "<target_file>MEM://0x0</target_file>")

    /** 切换高速 USB */
    fun switchHigherUsbSpeed(): String = execDa(V6Cmd.SWITCH_HIGHER_USB_SPEED)

    /** 下载文件到分区（刷写）*/
    fun downloadFile(partition: String, size: Long): String =
        execDa(V6Cmd.DOWNLOAD_FILE,
            "<partition>$partition</partition><size>0x%X</size>".format(size))

    /** 上传文件（读分区）*/
    fun uploadFile(partition: String, size: Long): String =
        execDa(V6Cmd.UPLOAD_FILE,
            "<partition>$partition</partition><size>0x%X</size>".format(size))

    /** 进度上报 */
    fun progressReport(percent: Int): String =
        execDa(V6Cmd.PROGRESS_REPORT, "<progress>$percent</progress>")

    /** 文件系统操作（MKDIR/EXISTS/REMOVE...）*/
    fun fileSysOp(op: String, path: String): String =
        execDa(V6Cmd.FILE_SYS_OPERATION,
            "<operation>$op\u0000</operation><filename>$path\u0000</filename>")

    /** 读寄存器 */
    fun readRegister(addr: Long, len: Int = 4): String =
        execDa(V6Cmd.READ_REGISTER,
            "<address>0x%X</address><length>0x%X</length>".format(addr, len))

    /** 写寄存器 */
    fun writeRegister(addr: Long, value: Long): String =
        execDa(V6Cmd.WRITE_REGISTER,
            "<address>0x%X</address><value>0x%X</value>".format(addr, value))

    /** 运行程序 */
    fun runProgram(addr: Long, size: Long): String =
        execDa(V6Cmd.RUN_PROGRAM,
            "<target_file>MEM://0x%X</target_file><size>0x%X</size>".format(addr, size))

    /** 运行加载器 */
    fun runLoader(addr: Long, size: Long): String =
        execDa(V6Cmd.RUN_LOADER,
            "<target_file>MEM://0x%X</target_file><size>0x%X</size>".format(addr, size))

    // ---------- BROM 层 ----------

    /**
     * BROM 查询硬件信息（V6 设备在 BROM 阶段即可用）
     * 返回解析后的 BromHwInfo，失败返回 null
     */
    fun bromGetHwInfo(): BromHwInfo? {
        val xml = buildBrom(V6Cmd.GET_HW_INFO, "<target_file>MEM://0x0</target_file>")
        if (!sendRaw(xml)) return null
        val resp = readUntil("</brom_hw_info>", 4000)
        if (resp.isEmpty()) return null
        return parseBromHwInfo(resp)
    }

    /** 解析 <brom_hw_info> 响应 */
    fun parseBromHwInfo(xml: String): BromHwInfo? {
        fun tag(name: String): String? {
            val s = xml.indexOf("<$name>")
            val e = xml.indexOf("</$name>")
            if (s < 0 || e < 0 || e <= s) return null
            return xml.substring(s + name.length + 2, e)
        }
        fun num(name: String): Int = tag(name)?.removePrefix("0x")?.toIntOrNull(16) ?: 0
        fun bool(name: String): Boolean {
            val v = tag(name)?.lowercase() ?: return false
            return v == "true" || v == "1" || v == "yes"
        }
        if (tag("chip_hw_code") == null) {
            Log.w(TAG, "响应不是 brom_hw_info: ${xml.take(200)}")
            return null
        }
        return BromHwInfo(
            hwCode = num("chip_hw_code"),
            hwSubCode = num("chip_hw_sub_code"),
            hwVersion = num("chip_hw_version"),
            swVersion = num("chip_sw_version"),
            meId = tag("me_id") ?: "",
            socId = tag("soc_id") ?: "",
            securityBoot = bool("security_boot_enabled"),
            securityDaAuth = bool("security_da_auth_enabled"),
            securitySla = bool("security_sla_enabled"),
        )
    }
}
