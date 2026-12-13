# MTK 工具包全面分析报告

分析时间：2026-12-13
对象：2 个压缩包 + 5 个 EXE

---

## 一、XIAOMIFLASH_MTK_V6_V2_GFT.rar（39MB，⚠️ 下载不完整）

> 7z 报 "Unexpected end of archive"，但小文件全部成功提取

### 核心文件

| 文件 | 大小 | 说明 |
|---|---|---|
| **flash.dll** | 1.1MB | **MTK SP Flash Tool V6 官方刷机库**（最大发现！）|
| SLA_Challenge.dll | 7MB | MTK SLA 挑战应答实现 |
| SLA_Challenge-0/-1.dll | 24K/33K | 旧版 SLA 实现 |
| auth_sv5.auth | 2.2KB | **MTK 授权文件（MMM 容器格式）** |
| Auth.exe | 422KB | .NET 授权工具（VMProtect 保护）|
| config.ini | 148B | Base64 配置 |
| console_mode.xsd | 12KB | XML 控制台协议定义 |
| EFUSE-wanglei.txt | 1KB | eFuse 读取地址表 |
| mi/* | - | 小米账号授权（LoginPro + account_auth + VMProtectSDK）|

### config.ini 解码内容

```json
{
  "namatools": "XYNO COMPANY - MEDIATEK FLASH TOOLS V1",
  "linkserver": "https://api.yohanlabs.com/data5"
}
```

### EFUSE-wanglei.txt（eFuse 地址表）

```
EFUSE[0x11ee0070] = 0x0
EFUSE[0x11ee0808] = 0x3407d   ← 唯一已烧录的
...
```
这是某个机型的 eFuse 快照（用于判断安全启动状态/密钥位置）。

### ★ flash.dll 逆向出的完整协议（最重要）

这是 **SP Flash Tool V6 的官方 flash 库**，源码路径泄露：
```
wcp2_cleanroom/da/download_agent_main/sp_flashtool_v6/flash-lib-chimaera/flash/mt.bootrom/brom/boot_rom.cpp
```

**BROM 侧 XML 命令：**
```xml
<?xml version="1.0" encoding="utf-8"?>
<brom><version>1.0</version>
  <command>CMD:GET-HW-INFO</command>
  <arg><target_file>MEM://0x...</target_file></arg>
</brom>
```

**DA 侧 XML 命令全集（17 个）：**
| 命令 | 作用 |
|---|---|
| CMD:HOST-SUPPORTED-COMMANDS | 查询主机支持的命令 |
| CMD:NOTIFY-INIT-HW | 通知硬件初始化 |
| CMD:SET-HOST-INFO | 设置主机信息（含 packet_length）|
| CMD:BOOT-TO | 跳转到地址（`<at_address>0x...`）|
| CMD:CAN-HIGHER-USB-SPEED | 查询能否提速 |
| CMD:SWITCH-HIGHER-USB-SPEED | 切换高速 USB |
| CMD:DOWNLOAD-FILE | 下载文件（刷写）|
| CMD:UPLOAD-FILE | 上传文件（读取）|
| CMD:PROGRESS-REPORT | 进度上报 |
| CMD:FILE-SYS-OPERATION | 文件系统操作 |
| CMD:READ-REGISTER / WRITE-REGISTER | 读写寄存器 |
| CMD:RUN-PROGRAM / RUN-LOADER | 运行程序/加载器 |
| CMD:ACTION | 通用动作 |

**BROM 安全命令（SCMD）：**
```
BROM_CMD_GET_TARGET_CONFIG   → 读目标配置
BROM_SCMD_SEND_CERT          → 发送证书 (0xE0)
BROM_SCMD_SEND_AUTH          → 发送授权文件 (0xE2)
BROM_SCMD_GET_ME_ID          → 读 ME ID (0xE1)
BROM_SCMD_GET_SOC_ID         → 读 SoC ID (0xE7)
BROM_SCMD_SLA                → SLA 挑战 (0xE3)
BROM_CMD_MSG_DUMP_EX         → 读 BROM 日志
```

**完整连接流程（从字符串还原）：**
```
1. "preloader exist. connect."  或 "brom connection. not preloader."
2. 发送 Preloader（⚠️ 分两个包！1st package / 2nd package，各带 checksum）
3. Jump to Preloader
4. BROM_CMD_GET_TARGET_CONFIG → 读版本
5. "BROM said that Need AUTH file" ← 判断是否需要授权
6. BROM_SCMD_SEND_CERT → 发证书
7. BROM_SCMD_SEND_AUTH → 发 auth 文件
8. BROM_SCMD_GET_ME_ID / GET_SOC_ID
9. BROM_SCMD_SLA → SLA 挑战
10. 发送 DA（DA size bigger than SRAM size 检查）
11. Jump to DA
```

**关键错误码含义：**
- `[DA size bigger than SRAM size]` — DA 太大
- `DA data checksum mismatched` — DA 校验失败
- `Jump DA error: start address 0x%X maybe invalid` — 跳转地址错
- `BRom protocol error: ACK 0x%X != 0x%X` — 应答不匹配

### ★ auth_sv5.auth 结构（MMM 容器！）

```
0x00: MMM\x01 38 00 00 00 "FILE_INFO"
      + 01 00 00 00 05 00 0c 02 30 08 20 00 d0 08 00 00
      + 00 00 04 00 d0 07 00 00 00 01 00 00
0x38: MMM\x01 98 07 05 00 "MTK\0..." 
      + 数据区（2190 字节）
```

**这意味着：授权文件和 preloader/DA 用同一套 MMM 模块格式**，我们可以复用已有的 MMM 解析器。

---

## 二、vivo-all-in-one-v202611111012.7z（62MB）

### 组件清单

| 组件 | 功能 |
|---|---|
| **vivoWizTool** | 重启 fastbootd/fastboot、解锁、回锁、命令行 |
| **vivoBackup** | 提取系统分区（全机型）、提取 pad2 分区 |
| **vivoZipFlash** | 官方卡刷包 → fastboot 线刷包 |
| **vivoDepFlash** | 官方深刷包 → fastboot 线刷包 |
| **vivoDriver** | 驱动 |

### ★★★ 最大发现：vivo 专用 fastboot.exe

`bin/vivoUnlock/fastboot.exe`（869KB）包含 **vivo 隐藏解锁命令**：

```
vivo_bsp unlock_vivo    解锁新 vivo 设备 bootloader
vivo_bsp lock_vivo      回锁新 vivo 设备
bbk unlock_vivo         解锁老 vivo 设备（BBK）
bbk lock_vivo           回锁老 vivo 设备
```

**这就是"错弦序"工具用的 `fastboot verify unlock` 的底层命令家族。**

### 其他发现

- `bin/vivoUnlock/vendor.img` = **529MB 全零文件**（占位/模板，无实际内容）
- `BASE_PACKAGE/SukiSU_v4.3.0-r2_41150.apk` — KSU 管理器
- `BASE_PACKAGE/info.txt` — `PD2304_A_14.1.7.7.W10.V000L1`（这是另一机型 PD2304 的固件版本号）
- `vivoFixOem.bat` — 修复线刷后 OEM 分区不匹配
- `线刷必看.txt` — 刷机步骤：解锁 BL → 装驱动 → 进 fastboot → 运行线刷脚本

---

## 三、五个 EXE 分析

### 1. NUBEMTK V3.exe / NEBUMTK_OFFLINE_SFX.exe（58MB/61MB）

```
类型: WinRAR SFX (自解压)
状态: 🔒 加密压缩包（需要密码）
内嵌: USER32/GDI32/SHELL32 等系统 DLL 引用
```

**无法解包**——需要密码（一般来自购买授权）。

### 2. MTKAuthBypassTool31-联发科端口工具.exe（45MB）

```
类型: .NET (mscoree.dll)
内嵌: 每个芯片独立的 BROM payload
```

**支持的芯片 payload：**
```
mt6261_payload.bin    mt6572_payload.bin    mt6580_payload.bin
mt6582_payload.bin    mt6592_payload.bin    mt6595_payload.bin
mt6735_payload.bin    mt6737_payload.bin    mt6739_payload.bin
mt6753_payload.bin    mt6755_payload.bin    mt6757_payload.bin
mt6761_payload.bin    mt6763_payload.bin    mt6765_payload.bin
mt6768_payload.bin    ...
```

**功能：**
- BROM 模式绕过（kamakiri 类漏洞）
- FRP 锁绕过
- eMMC/UFS 读写（sdc.bin / userarea.bin / EXT_CSD）
- 分区表读取（pgpt.bin）

**⚠️ 对你的机器无用**：payload 只到 MT6768（Helio G85），
**没有 MT6853（天玑 720）和 MT6989（天玑 9300+）**——新芯片堵了这个洞。

### 3. EEBBK_FlashKit_Gui_2.1.0.exe（48MB）

```
类型: 原生 x64 程序（AEGIS01 保护壳）
状态: 🔒 有反调试 + 许可证校验
```

**反分析机制：**
```
检测工具: x64dbg, x32dbg, ollydbg, ida, idaq, windbg,
          cdb, ntsd, cheatengine, processhacker,
          procmon, procexp, scylla, importrec,
          dnspy, httptoolkit, oedbg, immunitydebugger
检测环境: VirtualBox, VMware
许可证:   license.dat (LOCALAPPDATA\EEBBK\run)
```

**无法静态分析**（加壳 + 反调试）。

### 4. 蓝绿厂天玑处理器伪回锁工具.exe（29KB）

```
类型: .NET (mscorlib v4.0.30319)
功能: 修改 AVB 证书结构实现"伪回锁"
```

**关键符号：**
```
Patch        → 补丁操作
Vendor       → 厂商区
DerItem      → DER 结构项
OID_IMG      → 镜像 OID
OID_HDR      → 头部 OID
FindBitsSlot → 查找标志位
TruthHdr     → 真实头
TruthImg     → 真实镜像
FindHashBlocks → 查找哈希块
HDR_LEN / EXT_MAGIC / MAX_DER_DEPTH
```

**原理**：解析 vbmeta 的 DER 编码证书链，找到 `OID_IMG`/`OID_HDR` 对应的标志位，
把 "已解锁" 标志改成 "已锁定"——**但实际仍是解锁状态**（所以叫"伪回锁"）。

**用途**：让某些检测 `ro.boot.flash.locked` 的 App（银行/支付/部分游戏）认为设备未解锁。

---

## 四、对我们项目的价值

### ✅ 直接可用

| 发现 | 用途 |
|---|---|
| **flash.dll 的 XML 命令全集** | 补全我们 V6DaProtocol 的命令表（现有 4 个 → 17 个）|
| **BROM 安全命令序列** | 实现 SLA 授权流程（若 vivo 需要）|
| **auth_sv5.auth = MMM 容器** | 复用现有 MMM 解析器读授权文件 |
| **"发送 Preloader 分两个包"** | 补全 BROM 引导流程（我们漏了这个细节）|
| **packet_length 协商在 SET-HOST-INFO** | 修正我们的 getPacketLength 实现 |

### ⚠️ 间接有用

| 发现 | 说明 |
|---|---|
| vivo fastboot 的 `vivo_bsp unlock_vivo` | 你已有自定义 LK，不需要 |
| 伪回锁工具原理 | 可选功能（隐藏解锁状态）|
| MTKAuthBypassTool payload | 老芯片专用，你的芯片不支持 |

### ❌ 无用

| 文件 | 原因 |
|---|---|
| NEBUMTK V3 / NEBUMTK_OFFLINE_SFX | 加密压缩包 |
| EEBBK_FlashKit | 加壳 + 反调试 |
| vivoUnlock/vendor.img | 全零占位文件 |

---

## 五、下一步建议

1. **补全 V6DaProtocol 命令表**（用 flash.dll 的 17 个命令）
2. **实现 BROM 的 SEND_CERT/SEND_AUTH**（发 auth_sv5.auth 的 MMM 容器）
3. **修正 Preloader 双包发送流程**（1st package + 2nd package，各带 checksum）
4. **把 auth_sv5.auth 打进 APK**（如需 vivo 授权时用）
