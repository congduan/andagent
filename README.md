# andagent

[简体中文](README.zh-CN.md) · English

[![CI](https://github.com/congduan/andagent/actions/workflows/ci.yml/badge.svg)](https://github.com/congduan/andagent/actions/workflows/ci.yml) [![Release](https://github.com/congduan/andagent/actions/workflows/release.yml/badge.svg)](https://github.com/congduan/andagent/actions/workflows/release.yml) [![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

An on-device AI assistant for Android. It calls device capabilities directly from the conversation — files, media store, calendar, Bluetooth/Wi-Fi, sensors, NFC, screen, shell, databases — and renders the results inline as rich cards: charts, images, maps, audio/video, tables, and widget previews.

- **Frontend**: `web/` — React 19 + `@assistant-ui/react` + `@mariozechner/pi-ai`, bundled with Vite and shipped inside the APK for offline use.
- **Native layer**: `app/` — a Kotlin full-screen WebView shell, the tool registry, and permission / system-API bridging.
- **Model**: any OpenAI-compatible endpoint. Requests are proxied through native OkHttp (to bypass WebView CORS) and streamed back over SSE; a single turn allows up to 200 tool rounds.
- **Version**: `0.63.0` (versionCode 94), `applicationId = com.dc.andagent`. `app/build.gradle.kts` is authoritative.

## Screenshots

| | | |
|---|---|---|
| ![Home with suggested prompts](screenshots/Screenshot_2026-11-07-00-52-50-57_4125a5ea215eda4541496596fa5ea51d.jpg) | ![QuickJS tool call with reasoning](screenshots/Screenshot_2026-11-07-00-53-19-21_4125a5ea215eda4541496596fa5ea51d.jpg) | ![Battery status and ECharts card](screenshots/Screenshot_2026-11-07-00-53-50-67_4125a5ea215eda4541496596fa5ea51d.jpg) |
| *Home with suggested prompts* | *QuickJS tool call with reasoning* | *Battery status and ECharts card* |
| ![NFC read in progress](screenshots/Screenshot_2026-11-07-00-54-56-36_4125a5ea215eda4541496596fa5ea51d.jpg) | ![NFC read result](screenshots/Screenshot_2026-11-07-00-55-16-48_4125a5ea215eda4541496596fa5ea51d.jpg) | ![Clipboard tool](screenshots/Screenshot_2026-11-07-00-55-42-85_4125a5ea215eda4541496596fa5ea51d.jpg) |
| *NFC read in progress* | *NFC read result (MIFARE Classic)* | *Clipboard tool* |
| ![Embedded Termux: Python 3.14](screenshots/Screenshot_2026-11-07-00-56-45-14_4125a5ea215eda4541496596fa5ea51d.jpg) | ![Python script test results](screenshots/Screenshot_2026-11-07-00-56-58-10_4125a5ea215eda4541496596fa5ea51d.jpg) | ![shell_exec](screenshots/Screenshot_2026-11-07-00-57-33-45_4125a5ea215eda4541496596fa5ea51d.jpg) |
| *Embedded Termux: Python 3.14* | *Python script test results* | *shell_exec* |
| ![Vibration tool with destructive badge](screenshots/Screenshot_2026-11-07-00-58-11-83_4125a5ea215eda4541496596fa5ea51d.jpg) | ![Live sensor chart card](screenshots/Screenshot_2026-11-07-01-01-34-82_4125a5ea215eda4541496596fa5ea51d.jpg) | ![SSH execution on a remote server](screenshots/Screenshot_2026-11-07-01-10-02-68_4125a5ea215eda4541496596fa5ea51d.jpg) |
| *Vibration tool with destructive badge* | *Live sensor chart card* | *SSH execution on a remote server* |

## How it works

```
User ⇄ WebView (React + assistant-ui + pi-ai)
       │  AndroidBridge  (JS ⇄ Kotlin)
       ├─ llmFetchStart/llmCancel → OkHttp → OpenAI-compatible endpoint (SSE stream back)
       └─ toolExec(name, argsJson) → Kotlin tool registry → system APIs / ADB / Termux / QuickJS
```

The WebView loads `https://appassets.androidplatform.net/assets/web/index.html` through `WebViewAssetLoader`: `/assets/**` maps to APK assets and `/local/**` is a read-only mapping to the app's external files directory (media playback, with Range/206 support and path-traversal protection). All JS/CSS/wasm is local — no CDN — but LLM requests and map cards still require network access.

## Capabilities

`MainActivity.kt` registers the native tool catalog. Each implements the `Tool` interface in `tools/Tool.kt` (JSON Schema parameters plus a `destructive` marker):

| Domain | Count | Representative tools |
|---|---|---|
| Device / system info | 31 | `get_time`, `device_info`, `battery_detail`, `clipboard_read/write`, `notify_send`, `app_list`, `open_uri`, `telephony_info`, `audio_state`, `torch`, `hotspot` |
| Files / media store / image editing | 28 | `file_list/read/write/search/download`, `file_copy/move/delete`, `album_photos`, `image_edit/preview/collage`, `saf_tree_*`, `storage_scan` |
| Calendar / alarms / timers / cron | 14 | `calendar_list/events/add/delete`, `alarm_set`, `timer_set`, `countdown`, `cron_create/list/toggle/delete/run_now` |
| Calls / location / recording / contacts / SMS | 8 | `phone_call`, `sms_send/read`, `location_get`, `mic_record`, `contacts_search`, `provider_query` |
| Audio analysis / system playback capture | 4 | `audio_spectrum` (16 kHz mono FFT peaks: dominant/top-8 Hz for buzzers and motor noise, 500..10000 ms), `audio_level` (peak/RMS dBFS noise verdict, 200..5000 ms), `system_audio_record` / `system_audio_record_stop` (Android 10+ AudioPlaybackCapture + MediaProjection, 44.1 kHz stereo PCM16 → WAV or AAC-LC 128 kbps M4A, optional single-app filter, DRM/opted-out apps capture as silence) |
| Cellular signal / data quota | 8 | `cell_info` (RSRP/RSRQ/SS-RS* per SIM, LTE real bandwidth, NR bands), `cell_scan` (`requestNetworkScan`, needs a system permission — degrades honestly), `nr_bandwidth` (NR-ARFCN→MHz, FR1/FR2, SA/NSA), `data_policy` (Data Saver, `NetworkPolicyManager` probe, `NetworkStatsManager` usage, quota projection), `gnss_status` (GNSS satellite diagnostics, open sky + location switch required), `location_stream` (GPS/NETWORK track with distance & speed), `sim_subscription` (dual-SIM read-only; reports switchCapability=false honestly), `telephony_signal` (continuous dBm/level sampling, up to 100 samples) |
| Bluetooth / Wi-Fi | 11 | `bt_scan/connect/toggle`, `wifi_connect/saved_list/forget/toggle`, `wifi_info` |
| BLE tracker scan | 1 | `bt_tracker_scan` (read-only scan window; identifies public tracker-network broadcast signatures, no device connections) |
| BLE health profiles | 1 | `ble_health` (Weight Scale 0x181D / Blood Pressure 0x1810 / Body Composition 0x181B GATT reads; writes only the CCCD subscription descriptor, SI-normalized measurements) |
| BLE HID input | 1 | `ble_hid_read` (BLE HOGP remote/selfie-stick/keyboard input read: scans for HID service 0x1812 or connects by address, reads Report Map 0x2A4B / Report 0x2A4D (or Boot keyboard input 0x2A22), writes only the CCCD subscription descriptor, decodes keyboard/consumer/button fields from the report descriptor or returns raw report hex) |
| BLE environment sensors | 1 | `bt_env_scan` (read-only BLE scan window decoding BTHome v2 service data 0xFCD2: temperature/humidity/pressure/CO2/TVOC/PM/light/voltage/current/power/energy/binary sensors/button events; no connections, no pairing, no GATT writes) |
| USB HID input | 2 | `usb_hid_list` (enumerate HID interfaces and interrupt IN endpoints without opening devices), `usb_hid_read` (reads keyboard/numpad input reports with boot-protocol key decoding or raw report hex; sends HID class control requests and standard GET_DESCRIPTOR(Report), no output reports) |
| USB power meter | 1 | `usb_power_meter` (RDTech UM24C/UM25C/UM34C over classic Bluetooth SPP: lists bonded devices with UM candidates, samples a read-only window by sending only the `0xF0` read command — no screen switches, no data-group clears, no setting changes, no pairing, no storage; UM34C frames are checksum-verified and bad frames dropped, UM24C/UM25C have no checksum) |
| USB Ethernet (read-only) | 1 | `usb_ethernet` (read-only USB Ethernet adapter and Ethernet connection observation: lists USB NIC candidates classified by interface class/subclass/protocol and VID/PID with upstream GKI build notes, system Ethernet networks (Transport=Ethernet) with IP/DNS/MTU/bandwidth/metered/VPN, app-visible interface summaries with sysfs link speed and API 31+ TrafficStats byte counts, optional byte-rate sampling window; never opens/claims USB devices, never changes network settings, never captures packets, writes nothing) |
| USB UVC camera | 2 | `usb_uvc_probe` (read-only USB UVC camera capability probe: `action=list` enumerates video-class 0x0E devices without opening them or triggering a permission prompt; `action=probe` (default) opens the selected device after USB permission and reads the raw configuration descriptor (index 0) via standard GET_DESCRIPTOR — bcdUvc, clock frequency, camera/input/output terminals, selector/processing/extension units with control-bit names (camera focal values are device-defined units), streaming interfaces and alternate settings with formats (uncompressed GUID + bits per pixel, MJPEG, MPEG2TS, DV, frame-based, stream-based) and frames (resolution, discrete or continuous fps ranges, bitrate, default interval, still image / fixed frame rate); reports feasibility bulk_capture_possible / isochronous_only / no_streaming_endpoint / no_uvc_interface; never claims interfaces, never sends UVC class requests, never streams, writes nothing; Android has no isochronous transfer API), `usb_uvc_capture` (captures MJPEG stills from a USB UVC camera over a bulk IN endpoint and saves them to the system gallery under Pictures/AndAgentUvc: requests USB permission via otg_request(permission=usb), reads the configuration descriptor, negotiates format/frame/interval with VS_PROBE_CONTROL GET_CUR → SET_CUR → GET_CUR readback and submits with VS_COMMIT_CONTROL SET_CUR using the 34-byte UVC 1.1 control structure, then reassembles frames from UVC payload headers (FID switching and EOF, dropping ERR/corrupt-header/over-8MB/truncated frames) and validates JPEG SOI/EOI before writing; supports 1..10 frames (default 1) and timeout_ms 1000..30000 (default 8000), defaults to the first MJPEG format and its largest frame, is MJPEG-only with no transcoding, rejects negotiated dwMaxPayloadTransferSize outside 512..16384 bytes before commit, rejects isochronous-only devices explicitly, non-destructive, no network, API 26-28 needs storage permission) |
| USB temp/humidity sensor | 1 | `usb_env_sensor` (read-only USB TEMPer-family HID temperature/humidity sensor: `action=list` enumerates TEMPer-family candidates without opening devices or prompting permission; `action=read` after otg_request(permission=usb) opens and claims the interface, sends the firmware query `01 86 ff 01 00 00 00 00` and data query `01 80 33 01 00 00 00 00` as 8-byte HID output reports (interrupt OUT when present, otherwise control SET_REPORT), collects interrupt IN reports until 200 ms idle or timeout_ms, reads the firmware string and decodes internal/external temperature and humidity from a 7-entry firmware-prefix table (signed big-endian ÷100 or ÷256, SHT20 formula for TEMPer1F_H1V1.5F, `0x4E 0x20` means no sensor), reports recognized=false with raw hex for unknown firmware, does not write device configuration/settings, no files, no network; serial TEMPer (1a86:5523, 1a86:e025) uses `usb_serial`; protocol compiled from public documentation, not verified on a physical device; one instantaneous reading per call, accuracy depends on probe and USB plug self-heating; hobby reference only) |
| Local VPN (VpnService, no root) | 7 | `vpn_start/stop/status` (DNS-only tun, one system consent), `vpn_split` (per-app allow/deny list), `vpn_hosts` (hosts-level ad blocking, remote list import), `vpn_traffic` (per-app usage via `NetworkStatsManager`), `vpn_diag` (DNS log, blocked ranking, pcap export) |
| Sensor probe (level / metal detector) | 1 | `sensor_probe` (read-only, zero-permission: accelerometer spirit level — tilt/roll/pitch, normalized bubble offset, window direction-spread noise and verdict; magnetometer ferromagnetic disturbance probe — baseline vs. probe vector delta with peak/threshold/accuracy, verdict none/weak/strong; no calibration, not a real metal detector) |
| Gait analysis | 1 | `gait_analyze` (read-only, zero-permission: accelerometer gait window — step count, cadence, step-interval stats/CV, per-step amplitude, motion std, regularity and verdict; peaks on acceleration magnitude vs. a ±400 ms local mean, 0.5 m/s² minimum amplitude, 250 ms refractory; no left/right foot, no medical gait analysis, not calibrated against the system step counter) |
| Temperature curve | 1 | `temp_curve` (read-only, zero-permission: samples temperature every interval_ms over a duration_ms window from the ambient temperature sensor when present or the battery temperature otherwise — battery temperature is not air temperature; least-squares slope in °C/min, r2, linearity, trend consistency, max step, half-way time, verdict stable/cooling/heating/fluctuating; no calibration, not for food safety/medical/metrology) |
| Ambient light watch | 1 | `light_watch` (read-only, zero-permission, non-destructive: `action=status` (default) reads current lux, illuminance band, threshold state, optional proximity raw/maxRange/state and the latest KV event; `action=monitor` samples inside a duration_ms window with a hysteresis + debounce threshold state machine and records became_bright/became_dark/proximity_near/proximity_far events; `action=history` reads recent events from the local light_events KV channel; status waits up to 1500 ms for the first light reading; not a background listener (window max 30 s), sensors are mostly uncalibrated and often saturate in strong light, proximity is near/far only and not converted to centimeters, events are only stored in local KV — no notifications, no automatic actions) |
| Tilt level & metal detect | 1 | `tilt_level` (read-only, zero-permission, non-destructive: `action=status` (default) reads brief accelerometer and magnetometer readings and returns tiltDeg (angle between the body +Z screen normal and vertical up, 0=screen up horizontal, 180=screen down horizontal), pitchDeg/rollDeg (+Y/+X elevation angles, positive means that side is raised), lowSideDeg (azimuth of the lower side in the body XY plane, 0=+X low, 90=+Y low, null when horizontal or fully inverted), levelState (tiltDeg <= tolerance_deg means level, otherwise tilted), magnetic field magnitude, the stored KV baseline and metal offset; `action=measure` samples inside a duration_ms window and returns tilt min/max/mean/std, mean pitch/roll, levelRatio, magnetic field min/max/mean and metal peak/disturbed; `action=calibrate` writes the current magnetic field magnitude into the local KV `tilt_level/magnet_baseline`; `action=clear` deletes it; angles keep 1 decimal place and magnetic fields keep 2 decimal places while decisions use unrounded values, samples with \|a\| < 1.0 m/s² are ignored; not calibrated, affected by ferromagnetic objects/grip posture/speakers, metal disturbance cannot identify metal type or convert to distance, for hobby reference only) |
| Sensors / health | 4 | `sensor_list/read`, `steps_today/history` |
| Screen capture / recording (MediaProjection) | 6 | `screen_capture`, `screen_record`, `screen_record_stop`, `screen_record_list`, `screen_record_h264`, `screenshot_quick` |
| Termux / shell | 4 | `termux_setup`, `shell_exec`, `pkg_install`, `apt_status` |
| QuickJS scripting | 8 | `js_eval`, `script_save/run/list/...`, `json_fix` |
| SQLite | 8 | `db_create/exec/query/...`, `db_gui` |
| Document generation | 3 | `docx_create`, `pptx_create`, `xlsx_create` |
| Home-screen widgets | 2 | `widget_generate`, `widget_save_and_pin` |
| NFC | 19 | `nfc_status/read/write_text/write_uri/write_raw/hce_status` (NDEF+HCE), `nfc_mf_dump`, `nfc_mf_write_block`, `nfc_ul_read`, `nfc_ul_write_page`, `nfc_keys_manage` (MIFARE Classic/Ultralight deep read-write), `nfc_iso_dep_info`, `nfc_iso_dep_transceive` (ISO-DEP APDUs: transit/access/DESFire/eMRTD, privacy-gated), `nfc_felica_info`, `nfc_felica_transceive`, `nfc_felica_read_blocks` (FeliCa: Suica/PASMO style cards), `nfc_trigger` (NFC sticker shortcut trigger: binds a tag UID to a local preset prompt; sticker NDEF carries only name/id), `nfc_mf_analyze` (read-only analysis of a local MIFARE Classic dump image: 1K/2K/4K layout, access bits/permissions, value blocks, printable ASCII text snippets, and why HCE cannot emulate Classic), `hce_demo` (compliant demo-grade HCE static APDU response rules: stores 1..16 static prefix/exact APDU rules in local SharedPreferences hce_demo/rules and returns fixed response bytes + SW; built-in legacy fallback when no rules; read-only simulation via action=test; fixed AID F0010203040506, cannot emulate MIFARE Classic or set/fake card UID, not for bank/transit/access credentials) |
| Embedded web page in chat | 1 | `web_embed` |
| ZIP archives | 5 | `zip_create/list/extract/add/test` |
| Email (SMTP) | 3 | `email_send`, `email_verify`, `email_draft` |
| F-Droid / APK install | 3 | `fdroid_search`, `fdroid_download`, `app_install` |
| Web search / read | 2 | `web_search`, `web_read` |
| Intents | 3 | `intent_send`, `intent_resolve`, `intent_broadcast` |
| WebView DevTools | 5 | `devtools_status/debugging/eval/console/screenshot` |
| Layered memory / LiveLoop | — | Core and archived memory, continuous background work |
| Camera (capture / manual / depth) | 9 | `camera_capture` (manual ISO/shutter/EV/focus, ultrawide/tele/macro lens switch, optical zoom ratio), `camera_raw` (RAW_SENSOR → DNG + Bayer preview), `camera_depth` (DEPTH16 PNG/colormap/PLY point cloud), `camera_stream` (ImageAnalysis luma/motion/QR frame analytics), `camera_extension` (OEM night/HDR/bokeh), `camera_record`, `camera_scan`, `camera_info`, `camera_overlay_*` |
| Camera overlay / scheduled work | — | Floating preview, chat camera card, cron management |

Other features:

- **Rich rendering**: Markdown fenced blocks dispatch `chart` (ECharts), `photos`, `image`, `kv`, `geo`, `audio`, `video`, `camera`, and `widget` cards, plus highlight.js syntax highlighting and GFM tables.
- **Script engine**: QuickJS runs on a dedicated thread (64 MB memory limit, native interrupt-based timeout) and exposes the `andagent.tool/docx/pptx/xlsx/db/log` JS API. Scripts live in the app's external `scripts/` directory with path-traversal checks.
- **Home-screen widgets**: declarative `WidgetSpec v3` with text, progress, image, gauge and chart nodes, STATIC / HTTP / SYSTEM / SCRIPT data sources and WorkManager-scheduled refreshes.
- **Database browser**: `dbgui/` provides a read-only SQL UI built on sql.js + Grid.js.
- **Document generation**: hand-written OOXML in pure Kotlin for docx/pptx/xlsx.
- **Layered memory**: core memories stay in context; relevant archived memories are retrieved as needed.
- **LiveLoop**: agent work can continue across scheduled wakeups and resume with stored context.
- **Scheduled tasks**: cron tasks can be created, paused, enabled, and inspected in Settings.
- **Camera overlay**: camera preview can float over the conversation for multimodal tasks.
- **Multi-session drawer, reasoning display, voice input, conversation export, dynamic permissions**: implemented in the frontend and bridge layers.

## Quick start

### Prerequisites

| Item | Requirement |
|---|---|
| JDK | 17 |
| Android SDK / compileSdk | SDK 34 |
| NDK / CMake | `26.1.10909125` / `3.22.1` (native code in `app/src/main/cpp`) |
| Gradle | 8.9 (use the bundled `./gradlew`; no installation needed) |
| Node.js | 20+; only needed to rebuild the frontend |
| Device | Android 8.0+ (minSdk 26); embedded Termux is `arm64-v8a` only |

Create `local.properties` at the repository root pointing to your Android SDK (already ignored by `.gitignore`):

```properties
sdk.dir=/Users/<you>/Library/Android/sdk
```

### Build and install

```bash
./gradlew assembleDebug          # output: app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew test                   # JVM unit tests (JUnit4 + Robolectric)
```

`preBuild` automatically runs `buildWeb` (`npm ci` + `npm run build`), writing output to `app/src/main/assets/web` and `app/src/main/assets/dbgui`. If npm is missing or installation/build fails, the task prints a message and exits with `exit 0`, falling back to the **pre-built assets committed to the repository** — so an Android-only environment can still produce an APK.

To work on the frontend separately:

```bash
cd web
npm ci
npm run dev       # Vite dev server with a fake AndroidBridge
npm run build     # esbuild bundles pi-ai + tsc --noEmit + Vite + dbgui + copy sql-wasm.wasm
```

`npm run dev` loads `web/src/devMockBridge.ts` (dev only; stripped from production builds) so the chat flow works on a PC: tools return placeholder JSON that you can override in `localStorage["andagent.dev.mock.tools"]`, and LLM requests go straight from the browser to the configured endpoint (CORS must allow the dev origin). Native-only surfaces (secure KV, widgets, Termux, screen capture, SSH credentials) report "App only" instead of pretending to work. Set `VITE_ANDAGENT_MOCK_BRIDGE=0` to preview without a bridge — then tool execution and the LLM proxy are unavailable and settings fall back to `localStorage`. Debuggable APKs can be inspected with `chrome://inspect`.

### First-run configuration

On first launch, if no model is configured, **Connect a model** opens automatically.
Choose a provider preset or a custom OpenAI-compatible endpoint, enter your key,
and fetch the model list or type a model ID. **Test and save** sends a short
request to verify tool calling (a small provider charge may apply). If listing
fails, enter the model ID manually and test again, or **Save without testing**.
Ollama and LM Studio allow an empty key; replace `localhost` with your computer's
LAN IP when connecting from the phone.

Choose **Later** to skip the first-run guide. The chat header's model button,
the unconfigured banner, and **Settings › Model configuration** always reopen it.
Existing valid configurations bypass onboarding. Provider presets include public
endpoint addresses; selected model settings and API keys are saved only on the device.
This setup flow follows [Mika's model connection flow](https://github.com/wangzan101/Mika/blob/main/docs/models.en.md)
and the local iOS-Agent implementation.

Alternatively, put your settings in `config.json` in the phone's `Download` directory:

```json
{
  "baseUrl": "https://your-openai-compatible-endpoint/v1",
  "apiKey": "your-api-key",
  "model": "your-model-id"
}
```

```bash
adb push config.json /sdcard/Download/config.json
# Android 11+ can deny direct reads of the public Downloads dir. Keep an
# identical copy in the app's private external files dir (no permission needed):
adb push config.json /sdcard/Android/data/com.dc.andagent/files/config.json
```

`SettingsStore` looks for `config.json` on startup and whenever the WebView
reads settings: public `Download/` (File API, then MediaStore), then the app's
private external files dir. `systemPrompt` is optional and overrides the
built-in prompt. Values from the file take precedence over
`SharedPreferences`; reopening Settings re-imports them. On Android 13+ the
public `Download/` copy is usually unreadable without "All files access", so
after editing it, re-run the second `adb push` to sync the private copy (or
grant all-files access, which makes the public file authoritative). Keep
`config.json` out of version control — it holds a plaintext credential. If no
config is present, use the model setup guide instead;
values are stored only in local `SharedPreferences`, never in web assets.
If you switch to the in-app setup, update or remove an existing config file to
prevent it from overriding your saved settings on the next settings read.

| Field | Notes |
|---|---|
| Base URL | OpenAI-compatible endpoint; **do not** append `/chat/completions` |
| API Key | Read from `Download/config.json`, or entered in Settings |
| Model ID | Model identifier from your provider |
| System Prompt | Defines the assistant's identity and behavior; optional in the config file |

`android:usesCleartextTraffic="true"` also allows self-hosted `http://` endpoints.

## Optional capabilities and permissions

The manifest declares many permissions, but **most are requested on demand via `PermissionBroker` when a tool is actually invoked**; only media-read and microphone (`RECORD_AUDIO`) permissions are requested at startup. The voice-input button uses `getUserMedia()` inside the WebView, so `WebChromeClient.onPermissionRequest` bridges the WebView's audio-capture request to the same runtime grant. The `destructive` marker denotes write operations the model should confirm with the user first, and the frontend highlights those tool cards with a "write" badge.

| Capability | Prerequisite |
|---|---|
| Regular tools | The corresponding runtime permission (calendar, location, microphone, notifications, media, phone/SMS, etc.) |
| Screenshots / recording | Grant the system MediaProjection prompt once (Settings → Screen capture) |
| Wi-Fi / Bluetooth advanced control | Toggle from the system settings pages (no silent toggling) |
| Step history | Health Connect and its permission grant |
| NFC read / write | NFC-capable device; foreground dispatch, confirmation before writing |
| External Termux `RUN_COMMAND` | Termux installed and authorized; grant via `adb shell pm grant com.dc.andagent com.termux.permission.RUN_COMMAND` |
| Embedded Termux userland | `arm64-v8a` device; see below |

Caveats: `targetSdk = 28` retains the legacy storage/permission model and is not suitable for Play Store distribution. The Release workflow produces an installable debug-signed APK; it has no production signing key or minification. CI runs web and Android builds and tests.

## Project layout

```
app/
  build.gradle.kts                 # Android config, buildWeb / downloadBootstrap tasks
  src/main/java/com/dc/andagent/
    MainActivity.kt                # WebView shell and native tool registry
    bridge/                        # AgentBridge / DbGuiBridge / PermissionBroker
    tools/                         # Tool implementations (30+ files)
    script/                        # QuickJS engine, JS API, js_eval
    shell/                         # Termux env/installer, memfd exec
    widget/                        # Widget spec, renderer, data sources, refresh scheduling
    docs/                          # Hand-written OOXML generators
    ui/SettingsStore.kt            # SharedPreferences settings
  src/main/cpp/                    # memexec / scriptinterrupt native code (CMake)
  src/main/assets/
    web/                           # Committed pre-built frontend output
    dbgui/                         # Read-only SQLite browser (incl. sql-wasm.wasm)
    bootstrap/                     # Embedded Termux bootstrap-aarch64.zip
    vendor/                        # scrcpy-server + license
  libs/README.md                   # QuickJS vendor jar / .so provenance and hashes
web/
  src/                             # App / agent (tool schemas) / bridge / cards
  dbgui/                           # Separate entry point for the database browser
  scripts/build-pi.mjs             # esbuild pre-bundles pi-ai → pi-bundle.js
scripts/rewrite_termux_bootstrap.py
ATTRIBUTION.md                     # Termux code adaptation and license notes
ROADMAP-TODO.md                    # Progress, backlog, and milestones
```

### Adding a tool

1. Implement `Tool` in `app/src/main/java/com/dc/andagent/tools/` (`name` / `description` / `parameters` / `destructive` / `execute`).
2. Register it in the `tools.putAll(mapOf(...))` block in `MainActivity.kt`.
3. Add the matching JSON Schema in `web/src/agent.ts` — **both sides must stay in sync**, otherwise the model cannot see or call the tool.
4. If a new permission is required, update `AndroidManifest.xml` and request it through `PermissionBroker.ensure(...)`.

Bridge protocol: JS → Kotlin via `window.AndroidBridge.*` (`toolExec`, `llmFetchStart`, `getSettings`, `requestPermissions`, ...); Kotlin → JS via a single JSON message to `window.__andagent.receive(json)`, with event types such as `llm.headers/chunk/chunks/done/error`, `tool.result`, `permission.result`, and `notice`.

## Embedded Termux userland

`termux_setup` installs `app/src/main/assets/bootstrap/bootstrap-aarch64.zip` into the
app-private `files/usr` directory. The archive was derived from the official bootstrap
by rewriting text file paths only: `/data/data/com.termux` →
`/data/user/0/com.dc.andagent`. ELF binaries are byte-for-byte unchanged.
Current archive SHA-256: `62a92f2f6c9433f721232b24f11be2d09b76149608122694364a6957f2d69809`.
Original official archive SHA-256: `5a1429b6c68ee3bdc17b5fd6e47ba42933ec924cd7283fe74992574e1d5badae`.

Installation validates dash and bash as the ready gate; `pkg list-installed` is a
soft probe reported in the backend status, so a broken apt/dpkg no longer disables
the shell backend. `shell_exec` tries the persistent bash session, direct exec,
memfd in order, then falls back to the Termux App bridge; each failure
carries the underlying stderr. ELF files still contain the official compile-time
paths, so `TermuxEnv` writes an `APT_CONFIG` file that redirects every apt
directory to the embedded prefix (including `Acquire::https::CaInfo` → the bundled
`cert.pem` and `DPkg::Options` `--instdir`/`--admindir`), sets `DPKG_ADMINDIR` and
`SSL_CERT_FILE`/`CURL_CA_BUNDLE`, and creates the `apt/lists`, `apt/archives`,
`sources.list.d` and solver directories the bootstrap archive omits. Because `.deb`
archives hardcode `/data/data/com.termux/...` install paths, dpkg unpacks through a
symlinked shadow dir (`files/data/data/com.termux/files/usr` → the embedded prefix).
`apt update`, `pkg install` and `pkg files` have been verified end to end on a device.
`./gradlew downloadBootstrap` verifies the official archive hash and runs
`scripts/rewrite_termux_bootstrap.py`. After updating the upstream version, refresh both
the official and derived hashes and re-check the residual-path list.
This maintenance task depends on GNU `sha256sum`, so macOS needs coreutils installed;
normal builds always package the checked-in archive and do not need this task.
The full porting record and residual path list are in `/tmp/andagent-r5-run.md`.

## Third-party components and licenses

AndAgent is licensed under [Apache-2.0](LICENSE). Third-party attribution:

- `THIRD-PARTY-NOTICES.md` — consolidated component versions, licenses, sources, and copyright notices
- `ATTRIBUTION.md` — Termux code adaptation (MIT / Apache-2.0 / GPLv3 notes) and the derived bootstrap
- `app/libs/README.md` — QuickJS Android wrapper 3.2.0 (Apache-2.0) and per-ABI SHA-256 hashes
- `app/src/main/assets/dbgui/THIRD_PARTY_LICENSES.txt` — sql.js, Grid.js
- `app/src/main/assets/vendor/scrcpy-LICENSE.txt` — scrcpy server 2.7

Progress, backlog, and milestones are tracked in `ROADMAP-TODO.md`.

## Star history

Star history chart will be added after the public release.

## Contributors

[GitHub automatically lists contributors](https://github.com/congduan/andagent/graphs/contributors). Contributions are welcome; see [CONTRIBUTING.md](CONTRIBUTING.md).
