# R145① 定夺：不做全量 TCP 中继（VPN 保持 DNS-only 边界）

## 结论

R145①「全量 TCP 中继（用户态 TCP/IP 栈）」**不做**。本机 VPN 的定位固定为
「DNS 层观测与 hosts 拦截」：只接管发往虚拟 DNS 的流量，其它流量继续走物理网卡。
R145 至此收敛：② 载荷级抓包与加密落盘、③ 流量分析闭环、④ 分应用流量统计均已落地，
① 以本文档明确放弃并固化边界。

## 现状与代码证据

- `app/src/main/java/com/dc/andagent/vpn/AndagentVpnService.kt:213-215`：
  `Builder()` 只调用 `addAddress(TUN_ADDRESS, TUN_PREFIX)`、
  `addDnsServer(DNS_ADDRESS)`、`addRoute(DNS_ADDRESS, DNS_PREFIX)`，
  没有默认路由 `0.0.0.0/0`，也没有其它 `addRoute` / `allowFamily` 调用。
- `app/src/main/java/com/dc/andagent/vpn/AndagentVpnService.kt:60-65`：
  tun 接口地址 `10.111.222.2/32` 与虚拟 DNS `10.111.222.1/32` 分离，
  DNS 地址以 `/32` 单独路由进 tun。
- `app/src/main/java/com/dc/andagent/tools/VpnTools.kt:266`：
  `vpn_status` 返回 `tun.scope = "dns-only"`。
- `app/src/main/java/com/dc/andagent/vpn/PcapCaptureRules.kt:11-12` 与
  `app/src/main/java/com/dc/andagent/vpn/VpnTelemetry.kt:140-145`：
  pcap 缓冲上限为 4000 包 / 8 MiB，达到上限后停止追加（不淘汰旧包）；
  捕获范围仅限进入 tun 的 DNS 报文（`AndagentVpnService.kt:274-280` 只处理
  目的端口 53 的 UDP DNS 请求，`:364` 记录应答）。
- `app/src/main/java/com/dc/andagent/vpn/VpnAnalysisRules.kt:91-98`：
  `LIMITS` 为固定局限声明，经 `vpn_diag(summary)` 的 `limits` 原样返回；
  本轮新增第 6 条明确「未实现全量 TCP 中继」。

## 为什么不做

1. **用户态 TCP/IP 栈工作量与正确性风险高**：需要自行实现或引入成熟用户态
   TCP/IP 栈，涉及三次握手状态机、seq/ack 与重传/窗口管理、校验和与分片处理、
   TLS 字节流重组、上游 socket 的 `protect()` 防回环，以及出口路由与默认路由接管。
2. **接管默认路由后故障面从域名解析扩大到全部应用联网**：一旦把 `0.0.0.0/0`
   路由进 tun，中继链路异常或进程被杀可能让被接管应用无法联网（表现为
   「VPN 一开就没网」）；而 DNS-only 方案下 tun 只影响域名解析路径，故障面
   小得多（DNS 上游故障仍可能影响域名访问，与 v0.43.0 发布说明一致）。
3. **本机无真机回环，无法验证**：当前环境没有可用的真机回环测试条件，
   用户态栈的握手/重传/窗口/多连接并发行为无法在 JVM 单测中真实覆盖。
4. **收益递减**：DoH 普及与 ECH（Encrypted Client Hello）让明文 SNI 摘要的
   可见性持续下降，投入完整 TCP 中继换来的「域名级摘要」价值有限。
5. **核心诉求已有覆盖**：「哪个 App 偷流量」由 `vpn_traffic`（按应用上下行排行）、
   DNS 日志/拦截与 DNS 侧 pcap 共同覆盖，不需要全机流量过 VPN。

## 需求 → 现有能力覆盖矩阵

| 需求 | 现有能力 | 状态 |
| --- | --- | --- |
| 查 hosts 级广告/追踪拦截 | `vpn_hosts`（内置规则 + 自定义/远程导入 + 拦截应答风格） | 已覆盖 |
| 看某个域名解析记录/耗时 | `vpn_diag(action=dns)` / `vpn_diag(action=blocked)` | 已覆盖 |
| 按应用上下行排行 | `vpn_traffic`（NetworkStatsManager + 使用情况访问） | 已覆盖 |
| DNS 包级证据 | `vpn_start(payload_capture=true)` 后复现 → `vpn_diag(action=pcap)` 导出加密 pcap，返回 path 直传 `pcap_*` 自动解密解析（已有证据先分析，重启 `vpn_start` 会清空） | 已覆盖 |
| **非 DNS 流量包级内容（HTTP/HTTPS 等）** | — | **不支持（明确列出）** |

## 重新评估触发条件

满足以下任一条件时再重新评估全量 TCP 中继：

1. 用户明确要求抓取某个 App 的 HTTPS 内容，并接受「VPN 一开可能全机断网」的风险
   与真机多轮调试成本。
2. 系统提供原生 per-app 抓包能力，无需自行接管默认路由即可观测指定应用流量。
3. 具备可验证的真机测试环境，且存在能通过 JVM 单测 + 真机双测的成熟用户态
   TCP/IP 栈方案。
4. 现有 DNS 级观测（域名/拦截/解析耗时）已无法满足具体排障与审计需求
   （例如必须看到非 DNS 流量内容）。
5. 产品目标从「DNS 层观测与 hosts 拦截」升级为「全机流量透明代理」，且愿意承担
   相应的正确性、性能与合规成本。

## 影响面

- `VpnAnalysisRules.LIMITS`：新增第 6 条边界，`vpn_diag(summary).limits` 同步返回。
- `vpn_start` / `vpn_diag` 工具描述：补充「不做全量 TCP 中继、非 DNS 流量不经本 VPN」，
  Kotlin 与 web 工具描述保持逐字一致。
- 双端系统提示词：Kotlin `SettingsStore` 默认提示词与 web 中文/英文/原生默认提示词
  同步声明该边界，避免模型把 DNS 侧证据误述为全量流量观测。
