# AndAgent v0.43.0

## 中文

本版包含两项功能：VPN 载荷级抓包开关与 pcap 私有目录加密落盘、流量分析闭环。

### 1. 载荷级抓包开关与加密 pcap 落盘（R145②）
- `vpn_start` 新增参数 `payload_capture`（初始值 `false`，设置会持久保存；省略参数沿用已保存值，显式传 `false` 可关闭）：元数据模式只保留 IPv4 头 + UDP 8 字节（五元组/长度），不存应用层载荷；`payload_capture=true` 才保留完整报文载荷。DNS 日志始终记录域名与结果，与 `payload_capture` 无关。抓包预算为 4000 包 / 8 MiB 保留报文字节（不含 pcap 头与加密开销），达到任一上限即停止追加。
- `vpn_diag(action=pcap)` 默认把 pcap 加密写入 app 私有目录 `filesDir/vpn/vpn-<时间戳>-<8 位随机片段>.pcap.enc`（AES-256-GCM，密钥由 Android Keystore 保管，无需存储权限）；同名已存在时自动加 `-2`/`-3` 后缀，绝不复用覆盖。导出明文到 `Download/andagent/vpn/` 必须同时传 `plaintext=true` 与 `confirm=true`。

### 2. 流量分析闭环（R145③）
- `vpn_diag(action=pcap)` 返回的加密 path 可直接传给 `pcap_summary` / `pcap_dns` / `pcap_http`，工具自动解密解析（无需先导出明文）。
- `vpn_diag(summary)` 新增 `payloadCapture`、`nextSteps`、`limits` 字段。
- VPN 已停止但仍有上次会话证据时，`nextSteps` 与 `advice` 都会先提示「先分析现有 DNS 日志 / pcap，再决定是否重启」（因为重新 `vpn_start` 会清空内存里的 DNS 日志与抓包缓冲，已导出的加密 pcap 文件仍保留）。

诚实边界：本版 VPN 只接管 DNS——只路由虚拟 DNS 地址 `10.111.222.1/32`，不是全机流量过 VPN；DNS 上游失败仍可能影响域名访问，且当前只处理 UDP DNS、不支持 TCP DNS 回退；DoH / 私人 DNS 会绕过抓包；DNS 日志的 client 是 tun 虚拟地址，无法归因到具体 App；元数据模式 pcap 不含应用层载荷；被拦截仅表示命中 hosts 规则，未被拦截不代表安全。全量 TCP 中继本版未做。

APK 由 tag 触发的 Release workflow 构建，使用 Gradle 的 dev 签名配置。

## English

This release includes two features: a payload-level capture switch with encrypted private pcap storage, and a traffic-analysis loop.

### 1. Payload-level capture switch and encrypted pcap storage (R145②)
- `vpn_start` adds `payload_capture` (initially `false`; the setting is persisted, omitting it keeps the saved value, and passing `false` explicitly turns payload capture off): by default metadata mode keeps only the IPv4 header plus the 8-byte UDP header (five-tuple/length) and does not store application payload; `payload_capture=true` keeps the full packet payload. DNS logs always record domains and results regardless of `payload_capture`. Capture budget is 4000 packets / 8 MiB of retained packet bytes (excluding pcap headers and encryption overhead); appending stops when either limit is hit.
- `vpn_diag(action=pcap)` writes pcap encrypted by default to the app-private directory `filesDir/vpn/vpn-<timestamp>-<8-char id>.pcap.enc` (AES-256-GCM with an Android Keystore key, no storage permission required); name collisions get `-2`/`-3` suffixes and existing archives are never reused or overwritten. Exporting plaintext to `Download/andagent/vpn/` requires both `plaintext=true` and `confirm=true`.

### 2. Traffic-analysis loop (R145③)
- The encrypted path returned by `vpn_diag(action=pcap)` can be passed directly to `pcap_summary` / `pcap_dns` / `pcap_http`; the tools decrypt and parse it automatically without exporting plaintext first.
- `vpn_diag(summary)` adds `payloadCapture`, `nextSteps`, and `limits` fields.
- When the VPN is stopped but evidence from the previous session remains, both `nextSteps` and `advice` first suggest analyzing the existing DNS logs / pcap before deciding whether to restart (since `vpn_start` clears the in-memory DNS log and capture buffer; already exported encrypted pcap files are kept).

Honest boundaries: the VPN intercepts DNS only — it routes just the virtual DNS address 10.111.222.1/32 and is not full-device traffic routing; upstream DNS failures can still affect domain access, and only UDP DNS is handled — there is no TCP DNS fallback; DoH / Private DNS bypass capture; DNS log clients are tun virtual addresses and cannot be attributed to a specific app; metadata-mode pcap contains no application payload; "blocked" only means a hosts rule matched, and not being blocked does not mean safe. Full TCP relay is not implemented in this release.

The downloadable APK is built by the tag-triggered Release workflow using Gradle's dev signing configuration.
