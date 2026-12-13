# MTKPreTool 开发进度（2026-12-14 02:15）

## 已验证通过
- BROM 握手（SEQ 0xA0 0A 50 05）
- 0xFD 读芯片 / 0xFC 读版本 / 0xD8 目标配置 / 0xE7 SOC_ID
- SEND_DA(0xD7) 全流程：参数回显 8B、状态 0x0000、352,456 字节数据、checksum 精确匹配（diff=0）
- 0xF1 preloader：命令存在，长度回显正确（0006291C），首包 512 字节被设备接收并**回显**
- 终端日志可长按复制

## 当前阻塞
### OPPO A72 (MT6853, BROM 0x0003)
- 配置位：SBC=开 SLA=关 DAA=开
- SEND_DA 数据完美但 status=0x7017 (DAA_Security_Error)
- 官方 MTK 签名 DA 与 mtkclient DA 均被拒 → 需要 OPPO 签名材料或 BROM 漏洞利用
- 0xF1 preloader 路线：长度回显 OK、首包 512B 被接收并回显；排空回显后读到的校验/状态不符（0x007C / 0x219F），语义未定

### vivo S20 Pro (MT6989, Preloader 0x2000)
- 可进 preloader 模式（PL 模式按 mtkclient 不发 auth）
- 已内置 DA_BR_MT6989.bin（0x1236，官方签名）
- 尚未测试

## 下一步（按优先级）
1. vivo PL 模式 upload 全链路验证
2. OPPO：0xF1 帧语义最后确认（回显 vs 校验顺序）
3. 若仍失败：移植 kamakiri BROM 漏洞（ctrl_transfer 0x21/0x20 原语 + payload）
4. 分区工具已在代码里（parts/dump/flash），等 DA 跑通即可用
