# AndAgent v0.44.0

## 中文

本版包含两项改动：ADB 浮窗投屏的横竖屏切换（R108④）与 VPN DNS-only 边界的文档/描述/提示词固化（R145①）。

### 1. 投屏浮窗横竖屏切换（R108④）
- 浮窗工具条导航组新增第 4 个按钮「旋转屏幕」：向目标机发送 scrcpy 控制消息 type 11（rotate device，单字节无载荷）。按 scrcpy v2.7 服务端实现，该命令请求目标机切到与当前方向相反的横竖朝向（横向 ↔ 纵向），并不依次轮转 0°/90°/180°/270° 四个角度。该按钮仅在可操控且非拖动模式下可用；拖动模式下工具条整体隐藏，仅观看模式下按钮置灰。
- 目标机旋转后 scrcpy-server 会重发 config 包；本版解析 config 中 H.264 SPS（支持 Baseline/Main/High、frame cropping，完整消费 VUI/HRD 并校验 rbsp_trailing_bits；检测到非法/截断输入或解析异常时返回无尺寸，不崩溃）得到真实视频尺寸，只有尺寸变化时才重建解码器，并把新的视频宽高回写给浮窗（用于触控映射与 letterbox 计算；不改外框窗口尺寸）。
- 工具条画质按钮标签压缩为两字「高清/标清」（数字档位移入无障碍描述），使 4 个按钮在 196dp 宽度预算内单行排布。

### 2. VPN DNS-only 边界固化（R145①）
- 明确不做全量 TCP 中继（决策文档 `docs/vpn-tcp-relay-decision.md`：结论、代码证据、不做理由、需求覆盖矩阵、重新评估触发条件）；当前不在实现范围内，文档列出的触发条件出现时可再评估。
- `VpnAnalysisRules.LIMITS` 新增第 6 条「未实现全量 TCP 中继：非 DNS 流量（HTTP/HTTPS 等）不经过本 VPN，hosts 拦截与 pcap 都看不到它们」，该清单经 `vpn_diag(summary)` 返回；`vpn_start` / `vpn_diag` 两个工具的描述同步说明该边界。
- Kotlin 默认系统提示词与 web 端默认提示词同口径同步：web `NATIVE_DEFAULT_SYSTEM_PROMPT` 与 Kotlin 默认提示词逐字符相等（有回归用例校验），web 中文/英文提示词与该边界语义一致。

诚实边界：投屏旋转目前只有单元测试验证，真机上的横竖屏切换、旋转后画面与触控映射跟随、拖动模式下工具条隐藏与按钮不可用仍待实测；浮窗投屏依赖目标机 Android 5.0+ 与无线调试开启。VPN 只接管 DNS，不是全机流量路由；全量 TCP 中继本版未实现，当前不在范围内。

APK 由 tag 触发的 Release workflow 构建，使用 Gradle 的 dev 签名配置。

## English

This release contains two changes: screen rotation for the ADB mirror overlay (R108④) and hardening of the VPN DNS-only boundary in docs, tool descriptions, and system prompts (R145①).

### 1. Mirror overlay screen rotation (R108④)
- The overlay toolbar navigation group gets a fourth button, "Rotate screen": it sends scrcpy control message type 11 (rotate device, a single byte with no payload). Per the scrcpy v2.7 server implementation, this requests the target device to switch to the opposite portrait/landscape orientation (landscape ↔ portrait); it does not cycle through all four angles 0°/90°/180°/270°. The button is enabled only when control is available and not in drag (passthrough) mode; in drag mode the toolbar is hidden entirely, and in view-only mode the button is greyed out.
- After rotation the scrcpy-server re-sends a codec config packet; this release parses the H.264 SPS in that config (Baseline/Main/High, frame cropping, full VUI/HRD consumption with rbsp_trailing_bits validation; detected invalid/truncated input or parse exceptions yield no dimensions instead of crashing) to get the real video dimensions. The decoder is rebuilt only when the size actually changes, and the new video width/height is fed back to the overlay (used for touch mapping and letterbox math; the outer window is not resized).
- The quality button label is shortened to two Chinese characters ("高清" 1200 / "标清" 800, the numeric level moved into its accessibility description) so four buttons fit on one row within the 196dp budget (187dp estimated).

### 2. VPN DNS-only boundary hardening (R145①)
- Full TCP relay is explicitly not implemented (decision document `docs/vpn-tcp-relay-decision.md`: conclusion, code evidence, reasons, requirement coverage matrix, re-evaluation triggers); it is currently out of scope and may be re-evaluated if the documented trigger conditions arise.
- `VpnAnalysisRules.LIMITS` gains a sixth entry: no full TCP relay — non-DNS traffic (HTTP/HTTPS etc.) does not go through this VPN, and neither hosts blocking nor pcap can see it. This list is returned by `vpn_diag(summary)`; the descriptions of both `vpn_start` and `vpn_diag` are updated to state the boundary.
- The Kotlin default system prompt and the web default prompts are kept aligned: web `NATIVE_DEFAULT_SYSTEM_PROMPT` is character-for-character equal to the Kotlin default prompt (checked by a regression test), and the Chinese/English web prompts state the same boundary semantically.

Honest boundaries: rotation is covered by unit tests only — real-device portrait/landscape switching, overlay/touch mapping following the rotation, and the hidden toolbar / disabled button in drag mode remain untested on hardware; overlay mirroring requires the target on Android 5.0+ with wireless debugging enabled. The VPN intercepts DNS only and is not full-device traffic routing; full TCP relay is not implemented in this release and is currently out of scope.

The downloadable APK is built by the tag-triggered Release workflow using Gradle's dev signing configuration.
