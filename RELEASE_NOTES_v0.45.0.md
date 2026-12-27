# AndAgent v0.45.0

## 中文

本版新增一个只读工具 `bt_tracker_scan`（R156），用于按公开 BLE 广播签名识别附近的追踪网络设备。

### BLE 反跟踪扫描工具（R156）

- 新增单个只读工具 `bt_tracker_scan`，执行一次扫描窗口，不连接任何设备，也不写入设备。参数 `duration_ms` 为扫描窗口毫秒数，默认 8000，范围 1000-30000（越界会被夹到该区间）。
- 按公开广播签名识别，判定顺序为：Apple `0x004C`（载荷以 `0x12 0x19` 开头；按状态字节的 `0x30` 类型位区分 AirTag / 第三方 Apple Find My 网络配件 / 类型未知的 Find My 设备，并按高 2 位解出电量档位 `full` / `medium` / `low` / `very_low`，同时返回原始 `statusByte`）→ Samsung SmartTag `0xFD5A`（服务数据 `(首字节 & 0xF8) == 0x10`）→ Samsung Find My Mobile / SmartThings Find `0xFD69`（服务数据或仅广播 `0xFD69` 服务 UUID）→ Tile `0xFEED`（服务数据前两字节为 `0x02 0x00`）→ Chipolo `0xFE33`（服务 UUID 或服务数据）→ PebbleBee `0xFA25`（服务 UUID 或服务数据）。
- 同一扫描窗口内按 `kind|identity` 归并（无载荷派生身份时回落到大写 MAC，再退回 `unknown`），每个条目返回 `kind` / `label` / `vendor` / `identity` / `identitySource`（`payload` 或 `mac`）/ `sightings` / `bestRssi` / `minRssi` / `lastRssi` / `firstSeenMs` / `lastSeenMs` / 最近 MAC 与名称，以及 Apple 设备的 `battery` / `statusByte`；列表按 `bestRssi` 降序、再按 `sightings` 降序、再按 `kind` 字典序，最后按 `identity ?: mac ?: ""` 升序排列。时间字段为扫描开始后的相对毫秒（单调时钟）。
- 报告同时返回 `scannedMs`、`devicesSeen`、`trackerCount`、`unknownDevices`（窗口内出现过的去重 MAC 数减去命中追踪器的去重 MAC 数，下限为 0），单条广播处理异常时附带 `handlerErrors` 计数；始终附带 5 条 `limits` 边界说明，`trackerCount` 为 0 时附带空结果引导 `guide`。
- 权限：Android 12（API 31）及以上在运行时请求 `BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT` 与 `ACCESS_FINE_LOCATION`；更低版本在运行时仅请求 `ACCESS_FINE_LOCATION`（旧版本仍依赖 Manifest 已声明的 `BLUETOOTH`/`BLUETOOTH_ADMIN`）。权限被拒绝、蓝牙未开启或不支持 BLE、扫描失败回调（带错误码）以及扫描主流程捕获的非取消异常返回明确的 `ERROR:` 文本；单条广播处理失败不中断扫描，计入报告中的 `handlerErrors`。
- 工具描述与 Kotlin 侧逐字一致；参数 schema 语义一致（Kotlin 侧无必填参数时省略 `required` 字段，web 侧显式写为空数组）；并新增元数据与只读标记校验。

诚实边界：本工具只反映本次扫描窗口内现场收到的广播，不做跨时间、跨地点的关联，不能判断是否正在被跟踪；Apple 类型位 `0x20` 只能判定为 Find My 网络配件，无法分辨具体品牌型号；广播身份与地址会轮换，`identity` 仅用于同一窗口内归并；Google Find My Device 网络（`0xFEAA`，与 Eddystone 共用 UUID）未纳入识别以免误报；未命中已知签名的广播只计入 `unknownDevices`，不做猜测性归类；RSSI 仅表示相对远近，不能用于精确定位。本版仅有单元测试验证（含字节级正负例、归并排序与并发快照一致性），真机上的实际命中、电量档位解析、权限拒绝与蓝牙关闭路径仍待实测。

APK 由 tag 触发的 Release workflow 构建，使用 Gradle 的 dev 签名配置。

## English

This release adds a single read-only tool, `bt_tracker_scan` (R156), which identifies nearby tracker-network devices from public BLE broadcast signatures.

### BLE tracker scan tool (R156)

- Adds a single read-only tool, `bt_tracker_scan`, that runs one scan window without connecting to or writing to any device. Its `duration_ms` parameter sets the window in milliseconds, default 8000, range 1000-30000 (out-of-range values are clamped).
- Recognition follows public broadcast signatures in this order: Apple `0x004C` (payload prefixed with `0x12 0x19`; the `0x30` type bits of the status byte distinguish AirTag / third-party Apple Find My network accessory / Find My device of unknown type, and the top two bits decode the battery level `full` / `medium` / `low` / `very_low`, with the raw `statusByte` also returned) → Samsung SmartTag `0xFD5A` (first service-data byte satisfies `(firstByte & 0xF8) == 0x10`) → Samsung Find My Mobile / SmartThings Find `0xFD69` (service data, or a broadcast `0xFD69` service UUID alone) → Tile `0xFEED` (service data starting with `0x02 0x00`) → Chipolo `0xFE33` (service UUID or service data) → PebbleBee `0xFA25` (service UUID or service data).
- Within one scan window, sightings are merged by `kind|identity` (falling back to the uppercase MAC when no payload-derived identity exists, then to `unknown`). Each entry returns `kind` / `label` / `vendor` / `identity` / `identitySource` (`payload` or `mac`) / `sightings` / `bestRssi` / `minRssi` / `lastRssi` / `firstSeenMs` / `lastSeenMs` / the latest MAC and name, plus `battery` / `statusByte` for Apple devices; the list is sorted by `bestRssi` descending, then `sightings` descending, then `kind` lexicographically, and finally `identity ?: mac ?: ""` ascending. Time fields are relative milliseconds since scan start (monotonic clock).
- The report also returns `scannedMs`, `devicesSeen`, `trackerCount`, and `unknownDevices` (distinct MACs seen in the window minus distinct MACs that hit a tracker, clamped at 0); `handlerErrors` is included only when a broadcast handler failed. It always includes the five `limits` boundary statements, and includes the empty-result `guide` when `trackerCount` is 0.
- Permissions: on Android 12 (API 31) and above it requests `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, and `ACCESS_FINE_LOCATION` at runtime; on lower versions it requests only `ACCESS_FINE_LOCATION` at runtime (older versions still rely on `BLUETOOTH`/`BLUETOOTH_ADMIN` declared in the manifest). Permission denial, Bluetooth off/unsupported BLE, scan failure callback (with an error code), and non-cancellation exceptions caught in the main scan flow return explicit `ERROR:` text; failures while handling an individual broadcast do not abort the scan and are counted in the report's `handlerErrors`.
- The tool description is character-for-character identical to the Kotlin side; the parameter schema is semantically equivalent (the Kotlin side omits `required` when there are no required parameters, while the web side writes an empty array), with metadata and read-only marker checks added.

Honest boundaries: this tool reflects only broadcasts received during the current scan window; it does not correlate across time or locations and cannot determine whether you are being tracked. Apple type bit `0x20` can only be classified as a Find My network accessory, not a specific brand/model. Broadcast identities and addresses rotate, and `identity` is only used for merging within the same window. Google Find My Device (`0xFEAA`, shared with Eddystone) is deliberately excluded to avoid false positives. Broadcasts that match no known signature are only counted in `unknownDevices` and are not speculatively classified. RSSI indicates relative distance only and cannot be used for precise positioning. This release is verified by unit tests only (byte-level positive/negative cases, merge ordering, and concurrent snapshot consistency); real-device actual hits, battery-level decoding, permission-denied, and Bluetooth-off paths remain untested on hardware.

The downloadable APK is built by the tag-triggered Release workflow using Gradle's dev signing configuration.
