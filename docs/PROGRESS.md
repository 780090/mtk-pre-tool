# MTKPreTool 进度（2026-12-14 03:15）

## 目标
手机 OTG 刷 MTK 砖机（无 PC）。当前主攻 OPPO A72 (MT6853)，vivo S20 Pro (MT6989) 备用。

## 已彻底验证
- BROM 握手 / 0xFD 读芯片 / 0xFC 版本 / 0xD8 安全配置 / 0xE7 SOC_ID
- **DA 上传：352,456 字节传输完成，checksum 精确匹配 (diff=0)**
- **preloader 上传（0xD7, 去 0xF0 头）：403,500 字节传输完成，设备返回 checksum 0xDC94 = 本地计算值**
- 结论：**协议与数据通路完全正确**，卡在设备端安全校验

## OPPO 安全状态（0xD8 = 0x000000E5）
SBC=开 SLA=关 **DAA=开** SWJTAG=关

## 阻塞点：0x7017 (DAA_Security_Error)
- DA 上传：数据 OK → 末尾 status 0x7017
- preloader 上传：数据 OK → 末尾 status 0x7017
- 换 MTK 官方签名 DA 仍 0x7017 → 设备只认 OPPO 签名材料

## 漏洞利用（kamakiri2）现状
- GET_LINE_CODING 正常：`80 25 00 00 00 00 08`
- SET_LINE_CODING 12 字节溢出**被接受**（返回 12）
- 但 0xDA (BROM_REGISTER_ACCESS) 始终无回显 → 任意读写原语未建立
- 推测：溢出改写的返回地址不对（`brom_register_access` 元组两个候选 0xEE6C / 0xEF24 未验证）

## 下一步（明天）
1. `bypass` 换用 0xEE6C 那组地址再试
2. 若仍失败：用 `raw` + `seq.txt` 快速迭代（免编译）
3. 备选：vivo PL 模式（不发 auth）跑通全链路，验证 V6 代码
4. 分区工具代码已就绪（parts/dump/flash），DA 一通即可用

## 代码要点
- `DaLoader.sendDa`：12 字节参数单包 → 8 字节回显 → u16 状态 → 512B 分块 + ZLP → u16 checksum + u16 status
- `BromPreloader`：多种 preloader 上传变体（pre/pre2…pre18）
- `Kamakiri`：linecode + 12B 溢出 + 0xDA 读写
- 命令 `raw` 读 /sdcard/Download/DSH-Go/seq.txt，可免编译测试新序列


## 2026-12-14 03:35 收尾结论

- `kscan` 扫到 0xEE6C 但为**误报**：单独探测时 0xDA 无回显，说明该基址并未真正打开寄存器访问
- 两种候选基址 + 全范围扫描均无法让 `0xDA (BROM_REGISTER_ACCESS)` 回显
- 判断：**该机 BROM 已修补 kamakiri2 溢出**（2020 年 MT6853 后期版本存在修复），
  或 resume 地址表与本机 BROM 版本不匹配（需 dump BROM 才能定位，而 dump 又依赖漏洞 → 死循环）

## 明天优先级
1. vivo S20 Pro PL 模式（PID 0x2000）跑 upload —— 审计确认 PL 模式不发 auth，是唯一已知可用路径
2. 若 vivo 通，先实现分区读写闭环，再回头处理 OPPO
3. OPPO 若要继续：只能找 OPPO 签名 DA / auth（付费工具带），或换更新 mtkclient 尝试 carbonara 类漏洞
