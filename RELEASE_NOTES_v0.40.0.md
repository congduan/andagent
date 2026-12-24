# AndAgent v0.40.0

## 中文

本版新增 R81 双机互传：同一局域网发现、NFC 碰一碰配对与对话流进度卡（真机联调待验证）。

- 局域网设备发现：`transfer_discover` 通过 NSD/mDNS（`_andagent._tcp.`）广播与发现设备；`transfer_listen` 新增 `advertised`、`serviceName`、`advertiseError` 字段。
- NFC 碰一碰配对：新增 `transfer_nfc_write` 与 `transfer_nfc_read`，使用 NDEF MIME `application/vnd.andagent.transfer+json` 写入一次性配对码；默认不写长期令牌，写入令牌需 `confirm=true`。
- 对话流进度卡：`transfer.*` 事件汇与 web 端 `TransferCard` 浮层卡片，展示进度、待确认与失败状态，支持复制路径及接受/拒绝操作；事件字段白名单不包含配对码、令牌或 SHA-256。
- 传输核心（R81a）：新增 `transfer_listen`、`transfer_send`、`transfer_accept`、`transfer_pair`、`transfer_history` 五个工具，定义 `andagent-transfer/1` 协议，支持断点续传、SHA-256 校验、确认闸、长期令牌、外发白名单与绝对期限，并提供 `transfer_trust` 隔离。

## English

This release adds R81 peer-to-peer transfer: LAN discovery, NFC tap-to-pair, and in-chat progress cards (on-device two-device verification still pending).

- LAN device discovery: `transfer_discover` advertises and discovers via NSD/mDNS (`_andagent._tcp.`); `transfer_listen` gains `advertised`, `serviceName`, and `advertiseError`.
- NFC tap-to-pair: new `transfer_nfc_write` and `transfer_nfc_read` tools using NDEF MIME `application/vnd.andagent.transfer+json` with a one-time pairing code; long-lived tokens are not written by default and require `confirm=true`.
- In-chat progress cards: a `transfer.*` event bus and web `TransferCard` overlay showing progress, pending confirmation, and failures, with path copy and accept/reject actions; the event field allowlist excludes pairing codes, tokens, and SHA-256.
- Transfer core (R81a): five tools (`transfer_listen`, `transfer_send`, `transfer_accept`, `transfer_pair`, `transfer_history`), the `andagent-transfer/1` protocol, resumable transfers, SHA-256 verification, a confirmation gate, long-lived tokens, outbound allowlists and absolute deadlines, plus `transfer_trust` isolation.

The downloadable APK is built by the tag-triggered Release workflow and is debug-signed for direct installation.
