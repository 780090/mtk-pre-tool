# MTK 刷机协议知识库

> 最后更新：2026-12-13
> 来源：antumbra/penumbra Rust 源码、hacc crate、SP Flash Tool V6 (flash.dll) 逆向、实机测试
> 实机：OPPO A72 (MT6853/天玑720)、vivo S20 Pro (MT6989/天玑9300+)

---

## 1. 设备模式与 USB ID

| 模式 | VID:PID | 说明 |
|---|---|---|
| BROM | 0e8d:0003 | 芯片内置 ROM，最底层 |
| Preloader | 0e8d:2000 | 一级引导 |
| DA | 0e8d:2001 | 下载代理运行中 |
| Android (MTP) | 0e8d:201c | 已正常开机 |

**Android 侧 USB 访问实测**：
- `/dev/bus/usb/001/00X` **真实存在**（usbfs 已挂载），可从 root 访问
- 但 antumbra（Rust + libusb）在 Android 上必然报 `Read-only file system (os error 30)`（upstream bug）
- **正确路线：Android UsbManager / UsbDeviceConnection API**，实测握手成功

---

## 2. Preloader/BROM 命令表

| 命令 | 码 | 命令 | 码 |
|---|---|---|---|
| SendImage | 0x70 | Read16 | 0xD0 |
| BootImage | 0x71 | Read32 | 0xD1 |
| StayStill | 0x80 | Write16 | 0xD2 |
| SendDebugAuth | 0x88 | Write16NoEcho | 0xD3 |
| LegacyWrite | 0xA1 | Write32 | 0xD4 |
| LegacyRead | 0xA2 | **JumpDa** | **0xD5** |
| I2cInit | 0xB0 | JumpBl | 0xD6 |
| I2cDeinit | 0xB1 | **SendDa** | **0xD7** |
| I2cWrite8 | 0xB2 | GetTargetConfig | 0xD8 |
| I2cRead8 | 0xB3 | SendEppParam | 0xD9 |
| I2cSetSpeed | 0xB4 | SysRegionAccess | 0xDA |
| PwrInit | 0xC4 | Uart1LogEn | 0xDB |
| PwrDeinit | 0xC5 | Uart1SetBaudrate | 0xDC |
| PwrRead16 | 0xC6 | GetBromLog | 0xDD |
| PwrWrite16 | 0xC7 | JumpDa64 | 0xDE |
| CacheControl | 0xC8 | GetBromLogWithStatus | 0xDF |
| SendCert | 0xE0 | GetMeId | 0xE1 |
| **SendAuth** | **0xE2** | **SlaChallenge** | **0xE3** |
| GenExpirationId | 0xE4 | SendRootCert | 0xE5 |
| GetRootCertInfo | 0xE6 | **GetSocId** | **0xE7** |
| SendCertWithStatus | 0xE8 | Zeroization | 0xF0 |
| GetPlCap | 0xFB | **GetHwSwVer** | **0xFC** |
| **GetHwCode** | **0xFD** | GetPlVer | 0xFE |
| GetBrVer | 0xFF | | |

### 握手（已实测通过）
```
SEQ = [0xA0, 0x0A, 0x50, 0x05]
1. 非 BROM 时先写 SEQ[0]（打断 READY 刷屏）
2. 依次写入，期望回显 (byte XOR 0xFF)
3. 回显 == 0xA0 表示已握手，直接成功
4. 失败重试 5 次，每次重试前 drain + flush（drain 超时 50ms）
```

### 读芯片 ID（已实测）
```
echo([0xFD], 1)     写 1 字节 → 读 1 字节回显（必须相等）
read u16 BE         硬件代码（OPPO A72 = 0x0996）
read 1 byte status  0 = OK
```

### 读版本
```
echo([0xFC], 1) → 3 × u16 BE (hw_sub / hw_ver / sw_ver) → status
```

---

## 3. DA 容器格式（MTK_AllInOne_DA.bin，已实测验证）

### 头部 108 字节
| 偏移 | 大小 | 字段 | 实测 |
|---|---|---|---|
| 0 | 32 | id | "MTK_DOWNLOAD_AGENT" + NUL |
| 32 | 64 | desc | 空 |
| 96 | 4 | version u32 LE | 4 |
| **100** | 4 | **magic u32 LE** | **0x22668899** |
| **104** | 4 | **da_count u32 LE** | **50** |

> 踩坑：magic 在 100（96 是 version）；daCount 在 104。这两个偏移曾各踩一次。

### 条目：固定 220 字节 = 20 固定头 + 10 区域槽 × 20

```
+0   magic        u16  0xDADA
+2   hw_code      u16
+4   hw_sub_code  u16
+6   hw_ver       u16
+8   sw_ver       u16
+10  reserved     u16
+12  feature_set  u32
+16  entry_index  u16
+18  region_count u16
+20  regions[10]，每个 20 字节：
       +0  offset        u32
       +4  length        u32
       +8  addr          u32
       +12 region_length u32
       +16 sig_len       u32
```

### 区域选择规则
- region_count == 2 → da1=regions[0], da2=regions[1]
- 否则 → da1=regions[1], da2=regions[2]

### 实测：MT6853
```
@0x1cc8: hw=0x6853 sub=0x8A00 regions=3
region0: off=0xcafb5c len=0x270   addr=0x50000000 sig=0
region1: off=0xcafdd4 len=0x560d8 addr=0x00200000 sig=256  → DA1 352216B
region2: off=0xd05eb4 len=0x6a21c addr=0x40000000 sig=256  → DA2 434460B
```

### ⚠️ BROM hw_code ≠ DA hw_code
```
BROM 0x0996  →  DA 0x6853 (MT6853)
```
必须映射，否则永远找不到条目。

---

## 4. DA 容器内 50 个芯片条目（MTK_DA_V5.bin 实测）

| hw_code | sub | regions | 区域 0/1/2（偏移/不含签名大小@加载地址）|
|---|---|---|---|
| 0x2601 | 0x8A00 | 3 | 0x376c/0K@0x80010000 · 0x39e4/57K@0x02007000 · 0x1204c/155K@0x80000000 |
| 0x3967 | 0x8A00 | 3 | 0x3901c/0K@0x50000000 · 0x39294/181K@0x00200000 · 0x66844/255K@0x40000000 |
| 0x6570 | 0x8A00 | 3 | 0xa6554/0K@0x50000000 · 0xa67cc/92K@0x00200000 · 0xbdbcc/245K@0x80000000 |
| 0x6571 | 0x0000 | 3 | 0xfb4ac/0K@0x80010000 · 0xfb724/57K@0x02008000 · 0x109f34/216K@0x80000000 |
| 0x6572 | 0x0000 | 3 | 0x1403ac/0K@0x80010000 · 0x140624/58K@0x02007000 · 0x14f098/157K@0x80000000 |
| 0x6573 | 0x0000 | 3 | 0x176970/0K@0x90006000 · 0x176be8/87K@0x90005000 · 0x18c9fc/0K@0xF1000000 |
| 0x6575 | 0x0000 | 3 | 0x18e054/0K@0xC2010000 · 0x18e2cc/133K@0xC2000000 · 0x1afb30/0K@0xC2038000 |
| 0x6577 | 0x0000 | 3 | 0x1b1310/0K@0xC2010000 · 0x1b1588/133K@0xC2000000 · 0x1d2b50/0K@0xC2038000 |
| 0x6580 | 0x0000 | 3 | 0x1d4330/0K@0x50000000 · 0x1d45a8/68K@0x00200000 · 0x1e5990/230K@0x80000000 |
| 0x6582 | 0x0000 | 3 | 0x21f410/0K@0x80010000 · 0x21f688/50K@0x00200000 · 0x22c32c/161K@0x80000000 |
| 0x6583 | 0x0000 | 3 | 0x2549f0/0K@0x12020000 · 0x254c68/131K@0x12000000 · 0x275ca4/0K@0x82038000 |
| 0x6592 | 0x0000 | 3 | 0x279554/0K@0x80010000 · 0x2797cc/89K@0x00110000 · 0x290050/178K@0x80000000 |
| 0x6595 | 0x0000 | 3 | 0x2bccf0/0K@0x00210000 · 0x2bcf68/103K@0x00110000 · 0x2d6d58/227K@0x40000000 |
| 0x6725 | 0x8A00 | 3 | 0x30fd10/0K@0x50000000 · 0x30ff88/197K@0x00200000 · 0x341688/289K@0x40000000 |
| 0x6735 | 0x0000 | 3 | 0x389c4c/0K@0x50000000 · 0x389ec4/95K@0x00200000 · 0x3a1d9c/217K@0x40000000 |
| 0x6739 | 0x8A00 | 3 | 0x3d83c4/0K@0x50000000 · 0x3d863c/121K@0x00200000 · 0x3f6c4c/265K@0x40000000 |
| 0x6752 | 0x0000 | 3 | 0x439250/0K@0x50000000 · 0x4394c8/85K@0x00110000 · 0x44ea88/220K@0x40000000 |
| 0x6755 | 0x0000 | 3 | 0x485f88/0K@0x50000000 · 0x486200/215K@0x00200000 · 0x4bbff0/248K@0x40000000 |
| 0x6757 | 0x0000 | 3 | 0x4fa2d0/0K@0x50000000 · 0x4fa548/231K@0x00200000 · 0x534528/246K@0x40000000 |
| 0x6758 | 0x8A00 | 3 | 0x571ef8/0K@0x50000000 · 0x572170/240K@0x00200000 · 0x5ae310/331K@0x40000000 |
| 0x6761 | 0x8A00 | 3 | 0x601414/0K@0x50000000 · 0x60168c/233K@0x00200000 · 0x63bcbc/324K@0x40000000 |
| 0x6763 | 0x8A00 | 3 | 0x68d0c0/0K@0x50000000 · 0x68d338/243K@0x00200000 · 0x6ca368/316K@0x40000000 |
| 0x6765 | 0x8A00 | 3 | 0x71968c/0K@0x50000000 · 0x719904/231K@0x00200000 · 0x7538a4/324K@0x40000000 |
| 0x6768 | 0x8A00 | 3 | 0x7a4a38/0K@0x50000000 · 0x7a4cb0/251K@0x00200000 · 0x7e3cd0/352K@0x40000000 |
| 0x6771 | 0x8A00 | 3 | 0x83bf94/0K@0x50000000 · 0x83c20c/234K@0x00200000 · 0x876c3c/320K@0x40000000 |
| 0x6775 | 0x8A00 | 3 | 0x8c6e60/0K@0x50000000 · 0x8c70d8/176K@0x00200000 · 0x8f33cc/256K@0x40000000 |
| 0x6779 | 0x8A00 | 3 | 0x933514/0K@0x50000000 · 0x93378c/226K@0x00200000 · 0x96c35c/316K@0x40000000 |
| 0x6781 | 0x8A00 | 3 | 0x9bb800/0K@0x50000000 · 0x9bba78/215K@0x00200000 · 0x9f1ab8/308K@0x40000000 |
| 0x6785 | 0x8A00 | 3 | 0xa3ec0c/0K@0x50000000 · 0xa3ee84/231K@0x00200000 · 0xa78f44/326K@0x40000000 |
| 0x6795 | 0x0000 | 3 | 0xaca988/0K@0x00210000 · 0xacac00/98K@0x00110000 · 0xae35c8/221K@0x40000000 |
| 0x6797 | 0x0000 | 3 | 0xb1acc8/0K@0x50000000 · 0xb1af40/224K@0x00200000 · 0xb53240/251K@0x40000000 |
| 0x6799 | 0x8A00 | 3 | 0xb92310/0K@0x50000000 · 0xb92588/199K@0x00200000 · 0xbc4488/209K@0x40000000 |
| 0x6833 | 0x8A00 | 3 | 0xbf8a70/0K@0x50000000 · 0xbf8ce8/325K@0x00200000 · 0xc4a1f8/406K@0x40000000 |
| 0x6853 | 0x8A00 | 3 | 0xcafb5c/0K@0x50000000 · 0xcafdd4/343K@0x00200000 · 0xd05eb4/424K@0x40000000 |
| 0x6873 | 0x8A00 | 3 | 0xd700d8/0K@0x50000000 · 0xd70350/321K@0x00200000 · 0xdc0bf0/409K@0x40000000 |
| 0x6877 | 0x8A00 | 3 | 0xe27384/0K@0x50000000 · 0xe275fc/443K@0x00200000 · 0xe965ec/529K@0x40000000 |
| 0x6885 | 0x8A00 | 3 | 0xf1ac30/0K@0x50000000 · 0xf1aea8/323K@0x00200000 · 0xf6be58/411K@0x40000000 |
| 0x6893 | 0x8A00 | 3 | 0xfd2e9c/0K@0x50000000 · 0xfd3114/339K@0x00200000 · 0x1028204/427K@0x40000000 |
| 0x8127 | 0x0000 | 3 | 0x10931d8/0K@0x80010000 · 0x1093450/70K@0x00200000 · 0x10a4e80/225K@0x80000000 |
| 0x8135 | 0x0000 | 3 | 0x10dd74c/0K@0x12020000 · 0x10dd9c4/133K@0x12000000 · 0x10feffc/0K@0x82038000 |
| 0x8163 | 0x0000 | 3 | 0x1102a00/0K@0x50000000 · 0x1102c78/63K@0x00200000 · 0x1112bc8/248K@0x40000000 |
| 0x8167 | 0x8A00 | 3 | 0x1150f68/0K@0x50000000 · 0x11511e0/156K@0x00200000 · 0x1178370/342K@0x40000000 |
| 0x8168 | 0x8A00 | 3 | 0x11cde10/0K@0x50000000 · 0x11ce088/212K@0x00200000 · 0x1203248/303K@0x40000000 |
| 0x8173 | 0x0000 | 3 | 0x124f0c8/0K@0x00210000 · 0x124f340/93K@0x000C0000 · 0x1266a18/220K@0x40000000 |
| 0x8195 | 0x8A00 | 3 | 0x129db50/0K@0x50000000 · 0x129ddc8/338K@0x00200000 · 0x12f2778/434K@0x40000000 |
| 0x8512 | 0x8A00 | 3 | 0x135f08c/0K@0x50000000 · 0x135f304/181K@0x00110000 · 0x138cb14/235K@0x40000000 |
| 0x8518 | 0x8A00 | 3 | 0x13c7864/0K@0x50000000 · 0x13c7adc/197K@0x00200000 · 0x13f90dc/231K@0x40000000 |
| 0x8590 | 0x0000 | 3 | 0x1432e3c/0K@0x80010000 · 0x14330b4/59K@0x00200000 · 0x1442008/196K@0x80000000 |
| 0x8695 | 0x8A00 | 3 | 0x14734bc/0K@0x50000000 · 0x1473734/175K@0x00200000 · 0x149f6f4/289K@0x40000000 |
| 0x8696 | 0x8A00 | 3 | 0x14e7ec4/0K@0x50000000 · 0x14e813c/221K@0x00200000 · 0x151f8ec/325K@0x40000000 |

> 规律：新版芯片（0x65xx~0x69xx）多为 `regions=3`，addr 常见
> region1=0x00200000（DA1）、region2=0x40000000（DA2）；region0 是 0 长度的占位头。

---

## 5. BROM 安全流程（SP Flash Tool V6 flash.dll 逆向）

### flash.dll 来源
```
路径: wcp2_cleanroom/da/download_agent_main/sp_flashtool_v6/flash-lib-chimaera/flash/mt.bootrom/brom/boot_rom.cpp
PDB:  E:\Home\mtk14060\Workspace\AutoScript_V6_4.7\...\flash.pdb
```

### BROM 侧 XML 命令
```xml
<?xml version="1.0" encoding="utf-8"?>
<brom><version>1.0</version>
  <command>CMD:GET-HW-INFO</command>
  <arg><target_file>MEM://0x...</target_file></arg>
</brom>
```

### 完整连接流程（从字符串还原）
```
1. "preloader exist. connect." 或 "brom connection. not preloader."
2. 发送 Preloader —— 注意分两个包！
     1st package（带 checksum）+ 2nd package（带 checksum）
3. Jump to Preloader
4. BROM_CMD_GET_TARGET_CONFIG → 版本信息
5. "BROM said that Need AUTH file"  ← 判断是否需要授权
6. BROM_SCMD_SEND_CERT (0xE0) → 证书
7. BROM_SCMD_SEND_AUTH (0xE2) → auth 文件
8. BROM_SCMD_GET_ME_ID (0xE1)
9. BROM_SCMD_GET_SOC_ID (0xE7)
10. BROM_SCMD_SLA (0xE3) → SLA 挑战
11. 发送 DA（检查 "DA size bigger than SRAM size"）
12. Jump to DA
```

### 关键错误信息
| 字符串 | 含义 |
|---|---|
| DA size bigger than SRAM size | DA 超出 SRAM |
| DA data checksum mismatched | DA 校验失败 |
| Jump DA error: start address 0x%X maybe invalid | 跳转地址错 |
| BRom protocol error: ACK 0x%X != 0x%X | 应答不匹配 |
| preloader data(1st/2nd package) checksum mismatched | Preloader 分包校验失败 |

---

## 6. V5 (XFlash) DA 协议

### 包结构（12 字节头，全 LE）
```
+0  magic  u32  0xFEEEEEEF
+4  type   u32  (Flow=1 / Command=2 / Status=3)
+8  length u32  负载长度
```
- DA1 启动后设备回 **sync byte 0xC0**
- 关键命令：GetPacketLength / BootTo / Reboot / Shutdown / WriteFlash / ReadFlash / GetPartitionTable / DeviceCtrl / LinkCheck
- 包长度协商（write_pkt_len / read_pkt_len）在进入 DA 后先做

---

## 7. V6 (XML) DA 协议

### 会话框架
```xml
<command>CMD:START</command>
   ... 实际命令 ...
<command>CMD:END</command>
```

### 命令全集（17 个，来自 flash.dll）
| 命令 | 作用 |
|---|---|
| CMD:HOST-SUPPORTED-COMMANDS | 查询主机支持命令 |
| CMD:NOTIFY-INIT-HW | 通知硬件初始化 |
| CMD:SET-HOST-INFO | 设置主机信息（含 packet_length）|
| CMD:BOOT-TO | 跳转（`<at_address>0x...`）|
| CMD:CAN-HIGHER-USB-SPEED | 查询提速能力 |
| CMD:SWITCH-HIGHER-USB-SPEED | 切换高速 USB |
| CMD:DOWNLOAD-FILE | 下载（刷写）|
| CMD:UPLOAD-FILE | 上传（读分区）|
| CMD:PROGRESS-REPORT | 进度上报 |
| CMD:FILE-SYS-OPERATION | 文件系统操作 |
| CMD:READ-REGISTER | 读寄存器 |
| CMD:WRITE-REGISTER | 写寄存器 |
| CMD:RUN-PROGRAM | 运行程序 |
| CMD:RUN-LOADER | 运行加载器 |
| CMD:ACTION | 通用动作 |

### 命令 XML 样例（官方模板）
```xml
<?xml version="1.0" encoding="utf-8"?>
<da><version>1.0</version><command>CMD:BOOT-TO</command>
  <arg><at_address>0x...</at_address></arg></da>
```

---

## 8. 授权文件（auth）格式

`auth_sv5.auth`（2256 字节）实测结构 —— **与 preloader/DA 同一套 MMM 容器**：
```
0x00: MMM\x01 + 38 00 00 00 + "FILE_INFO" + 01 00 00 00 + 05 00 0c 02
      30 08 20 00 d0 08 00 00 00 00 04 00 d0 07 00 00 00 01 00 00
0x38: MMM\x01 + 98 07 05 00 + "MTK\0..." + 数据区（2190 字节）
```
- 可复用 MMM 模块解析器读取
- 通过 `SendAuth (0xE2)` 发给设备

---

## 9. 工具分析结论

| 工具 | 结论 |
|---|---|
| **flash.dll**（XIAOMIFLASH 包内） | ✅ 最有价值，SP Flash Tool V6 官方库，已提取完整流程 |
| auth_sv5.auth | ✅ MMM 容器格式，可直接用 |
| SLA_Challenge.dll | ✅ MTK 官方 SLA 实现 |
| vivo-all-in-one | ✅ 含 vivo 专用 fastboot（见下）|
| MTKAuthBypassTool31 | ⚠️ payload 只到 MT6768，**不支持 MT6853/MT6989** |
| 蓝绿厂伪回锁工具 | ✅ 29K .NET，改 AVB DER 标志位（OID_IMG/OID_HDR + FindBitsSlot）|
| NEEDUMTK V3 / NEBUMTK_OFFLINE | ❌ RAR5 头部加密（AES-256 + PBKDF2 32768），无密码不可解 |
| EEBBK_FlashKit | ❌ 加壳 + 反调试（检测 17 种调试器 + 虚拟机）|
| vivoUnlock/vendor.img | ❌ 529MB 全零占位文件 |

### vivo 专用 fastboot 隐藏命令
```
vivo_bsp unlock_vivo    解锁新 vivo 设备
vivo_bsp lock_vivo      回锁
bbk unlock_vivo         解锁老 vivo（BBK）
bbk lock_vivo           回锁
```
文件：`vivo-all-in-one/bin/vivoUnlock/fastboot.exe`

---

## 10. 加密压缩包（不可解，留档）

```
文件: NUBEMTK V3.exe / NEBUMTK_OFFLINE_SFX.previous(3).exe
格式: RAR5 + 头部加密
加密: AES-256-CBC
KDF:  PBKDF2-HMAC-SHA256, 32768 次迭代
salt: 3b439fed1530907cefa12204ce8927b8 (V3)
check: 0655c53978ecd5da252ac075
hashcat: -m 13000
  $rar5$32768$3b439fed1530907cefa12204ce8927b8$0655c53978ecd5da252ac075
  $rar5$32768$2f42026f88c6e2fd1021a37c57690352$0cca7925f89beb4aab21220a
```
已试 768 个候选密码 + rockyou 前 10 万，未命中。GPU 上跑全量 rockyou 约 10-20 分钟。

---

## 11. 本项目 App 架构现状

```
app/src/main/java/com/fastbootunlock/mtk/
├── MtkPort.kt           端口抽象
├── AndroidUsbPort.kt    UsbDeviceConnection 实现 ✅ 实测
├── PlProtocol.kt        握手/芯片识别     ✅ 实测（0x0996）
├── SocTable.kt          芯片表（BROM→DA 映射）
├── DaContainer.kt       DA 容器解析       ✅ Python 镜像验证通过
├── DaLoader.kt          DA 上传（待接线）
├── V5DaProtocol.kt      XFlash 协议
├── V6DaProtocol.kt      XML 协议
├── MtkDeviceManager.kt  高层封装
└── MainActivity.kt      测试 UI
```

### 待完成（M3）
1. Preloader 双包发送（1st + 2nd，各带 checksum）
2. PlProtocol 加 sendDa / jumpDa（按容器提取的 addr/len/sig_len）
3. DA1 启动后读 sync 0xC0
4. DA2 boot_to（0x40000000）
5. 进入 DA 后包长度协商 → 读分区表
6. BROM 授权流程（SEND_CERT / SEND_AUTH / SLA）
MD