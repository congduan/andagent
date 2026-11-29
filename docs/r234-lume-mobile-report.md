# R234: Lume Mobile Playground in AndAgent WebView

## 1. Summary

This delivery implements **Route A (WebView container)** for running Lume Playground apps inside AndAgent on Android without modifying AndAgent's main chat UI, `AgentBridge`, or existing tools.

- **Upstream Lume baseline (read-only)**: `~/lume @ 0bf91078d5ad9fa9534ea304034693d11c80bf5a`
- **AndAgent baseline**: `main @ 6456f04` (`v0.38.0`, `versionCode = 67` — **unchanged**)
- **Branch**: `r234-lume-mobile`

| Phase | Scope | Result | Evidence |
| --- | --- | --- | --- |
| Phase 1 | Trimmed assets (79 apps), mobile UI, sync script, touch math tests, `LumePlaygroundActivity`, debug APK | **PASS** | `app/build/outputs/apk/debug/app-debug.apk` (73 MB), `artifacts/r234/touch-math-test.log`, `artifacts/r234/gradle-assemble-debug.log` |
| Phase 2 | Playwright mobile verification (`412x915` Pixel 7 + `375x812` compact) via local HTTP server | **PASS** | `artifacts/r234/playwright-verify.json`, 4 screenshots in `artifacts/r234/` |
| Phase 3 | Native bridge first needle (`LumeBridge`: `ping`, `vibrate`, `getBatteryLevel`) — connectivity proof only | **PASS** | `artifacts/r234/LumeBridgeTest.xml` (5/5), Playwright mock round-trip in `artifacts/r234/playwright-verify.json` |

---

## 2. Architecture Selection: Standalone `LumePlaygroundActivity` vs Main UI Deep-Link

Before writing code, `MainActivity.kt` (1,651 lines), `AndroidManifest.xml`, and `web/src/` were inspected:

1. `MainActivity` hosts a React + assistant-ui WebView served via `WebViewAssetLoader` (`https://appassets.androidplatform.net/assets/web/index.html`) with `AgentBridge` (`window.AndroidBridge`) exposing 100+ privileged Android tools.
2. `MainActivity` already claims the broad `<data android:scheme="andagent" />` intent filter.
3. Lume Playground is plain DOM + Canvas JS (`prelude.js`, `renderer.js`, `runtime.js`, `sources.js`, `apps/*.js`) with no React dependency.

### Decision: Standalone `LumePlaygroundActivity` + Isolated `LumeBridge`

| Criterion | Standalone `LumePlaygroundActivity` (Chosen) | Load inside `MainActivity` / React UI (Rejected) |
| --- | --- | --- |
| Main feature zero-intrusion | Touches **only** `AndroidManifest.xml`; `MainActivity.kt`, `AgentBridge.kt`, `tools/`, and `web/src/` untouched | Requires modifying `MainActivity.kt` and/or React navigation (`App.tsx`/`Drawer.tsx`) |
| Security / capability isolation | Dedicated `WebView` with **only** `window.LumeBridge` (non-privileged) | Shares `MainActivity` WebView/origin with privileged `AndroidBridge` |
| Conversation state preservation | Main chat session remains intact on the back stack | Navigating main WebView unloads React chat state |
| Intent routing clarity | Dedicated `lume://playground` scheme + `com.dc.andagent.action.LUME_PLAYGROUND` (no conflict with `andagent://`) | Ambiguous intent resolution with `MainActivity`'s wildcard `andagent://` filter |

### Launching on Device (ADB / Deep Link)

```bash
# Direct component launch
adb shell am start -n com.dc.andagent/.lume.LumePlaygroundActivity

# Explicit custom action
adb shell am start -a com.dc.andagent.action.LUME_PLAYGROUND

# Deep link directly to a specific Lume app (sanitized ^[A-Za-z0-9_-]{1,64}$)
adb shell am start -a android.intent.action.VIEW -d "lume://playground?app=watchface"
```

---

## 3. Asset Manifest & Sync Script

Empirical verification against `~/lume @ 0bf9107` showed **79** runnable apps in both `website/playground/sources.js` (`LUME_SOURCES`) and `website/playground/apps/*.js` (`LUME_APPS`) with exact 1:1 parity (up from the earlier 74-app estimate).

### Assets Packaged in `app/src/main/assets/lume/` (87 files, 2.6 MB uncompressed)

| Path | Size | Origin / Role |
| --- | --- | --- |
| `index.html` | 6.7 KB | New mobile-first single-column shell (preview top, list bottom, bilingual `data-en`/`data-zh`, zero external links) |
| `playground.css` | 6.4 KB | Standalone mobile dark theme CSS (all tokens self-contained, `--safe-top` inset support, >=56px touch targets) |
| `page-mobile.js` | 26 KB | Derived from `lume/website/playground/page.js @ 0bf91078d5ad9fa9534ea304034693d11c80bf5a` (pure ASCII; Editor/Firmware/localStorage removed; r226 per-app auto-shape preserved; optional `LumeBridge` hook) |
| `touch-math.js` | 1.4 KB | Pure UMD module for responsive scale & client-to-logical touch coordinate mapping |
| `prelude.js` | 69 KB | Synced verbatim from `~/lume/website/playground/prelude.js` |
| `runtime.js` | 38 KB | Synced verbatim from `~/lume/website/playground/runtime.js` |
| `renderer.js` | 15 KB | Synced verbatim from `~/lume/website/playground/renderer.js` |
| `sources.js` | 1.1 MB | Synced verbatim from `~/lume/website/playground/sources.js` (authoritative 79-app catalog) |
| `apps/*.js` (79 files) | 1.4 MB | Synced verbatim from `~/lume/website/playground/apps/*.js` |

**Explicitly excluded** (verified absent in `app-debug.apk` via `unzip -l`):
- `vendor/esbuild.js` and `vendor/esbuild.wasm`
- `sources/*.js` raw individual files
- Upstream desktop `index.html`, `page.js`, `playground.css`, `../assets/style.css`, `../assets/site.js`

### Sync Script Usage (`scripts/sync-lume-playground.sh`)

```bash
# Default source: $LUME_DIR or ~/lume
./scripts/sync-lume-playground.sh

# Explicit Lume repo path
./scripts/sync-lume-playground.sh /path/to/lume
```

The script copies `prelude.js`, `runtime.js`, `renderer.js`, `sources.js`, replaces `apps/*.js` cleanly (removing stale bundles), and deterministically regenerates the sorted `<script defer src="apps/*.js"></script>` block between `<!-- LUME_APPS_START -->` and `<!-- LUME_APPS_END -->` in `app/src/main/assets/lume/index.html`. Re-running produces identical output (idempotent).

---

## 4. Touch Coordinate Math & Unit Tests

Mobile screens narrower than 480 px scale `#device` down via CSS `transform: scale(wrapWidth / logicalWidth)` anchored at `transform-origin: top left`:

- **Square mode**: `logicalScreen = { w: 480, h: 480 }`
- **Round mode (r226/r229)**: `logicalScreen = { w: 466, h: 466 }`
- **Scale**: `scale = wrap.clientWidth / logicalScreen.w` (guarded to `1` if `<= 0` or non-finite)
- **Gesture mapping**:
  - `scaleX = rect.width / logicalScreen.w`, `scaleY = rect.height / logicalScreen.h`
  - `x = (clientX - rect.left) / scaleX`, `y = (clientY - rect.top) / scaleY`

### Verification Results

- **JS Touch Math (`node scripts/test-lume-touch-math.js`)**: **6/6 PASS** (`artifacts/r234/touch-math-test.log`)
  - Covers `375px` square, `412px` square/round, `480px`/`466px` native, swipe deltas, and zero-rect `NaN` guards.
- **Kotlin Bridge & URL Sanitizer (`./gradlew :app:testDebugUnitTest --tests "com.dc.andagent.lume.*"`)**: **5/5 PASS** (`artifacts/r234/LumeBridgeTest.xml`)
  - Covers `LumeBridge.ping()`, `vibrate()` clamping (`1..500 ms`), exception safety, `getBatteryLevel()` range checks, and `LumePlaygroundActivity.buildLaunchUrl()` path/XSS sanitization.

---

## 5. Build & Playwright Verification

### Gradle Build

- Pre-build disk check: `/` had `3.0G` free; `~/.gradle` was `167M`.
- Command: `./gradlew :app:assembleDebug --no-daemon` -> **EXIT 0** (`artifacts/r234/gradle-assemble-debug.log`).
- Output APK: `app/build/outputs/apk/debug/app-debug.apk` (**73 MB**, signed with repo dev keystore, verified **87** `assets/lume/` entries and **0** `vendor/` entries inside APK).

### Playwright Mobile Emulation (`node scripts/verify-lume-mobile.js`)

Served `app/src/main/assets/lume/` over local HTTP (`127.0.0.1`), tested with Playwright `devices['Pixel 7']`:

| Suite | Viewport | Apps Rendered | Min Item Height | Square Scale | Round Scale | Counter Tap (`0 -> 2`) | Watchface Auto-Round | Page/HTTP Errors | Screenshots |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Pixel 7 + Mock `LumeBridge` | `412x915` | 79 / 79 | 60.0 px (>=48 px) | `0.7542` (362 px) | `0.7768` (362 px) | PASS (`2`) | PASS (`466x466`) | 0 / 0 | `artifacts/r234/mobile-412x915-counter.png`, `artifacts/r234/mobile-412x915-watchface-round.png` |
| Compact Mobile Fallback | `375x812` | 79 / 79 | 60.0 px (>=48 px) | `0.6771` (325 px) | `0.6974` (325 px) | PASS (`2`) | PASS (`466x466`) | 0 / 0 | `artifacts/r234/mobile-375x812-counter.png`, `artifacts/r234/mobile-375x812-watchface-round.png` |

Additional assertions passed:
- Zero horizontal overflow (`scrollWidth <= viewportWidth`) on both viewports.
- Bilingual toggle (`#lang-toggle`) switches `lang="zh"` and localized Chinese app titles/descriptions.
- Mock `LumeBridge` round-trip verified in `412x915`: `ping()` JSON handshake returned, `#bridge-badge` displayed `Native bridge · 84%`, and tapping Counter's `Add one` button twice triggered `LumeBridge.vibrate(15)` twice.

---

## 6. Phase 3: Native Bridge First Needle & Future `LumeBridge` Protocol Draft

> **Scope note**: `LumeBridge` v1 (`ping`, `vibrate`, `getBatteryLevel`) is strictly a **JS <-> Kotlin bridge connectivity proof**, NOT a commitment to full hardware emulation inside the WebView container.

### Current v1 Surface (`com.dc.andagent.lume.LumeBridge`)

```ts
interface LumeBridgeV1 {
  ping(): string;                 // '{"ok":true,"bridge":"lume","version":1}'
  vibrate(durationMs: number): boolean; // clamped 1..500 ms, never-crash
  getBatteryLevel(): number;      // 0..100 or -1 when unavailable
}
```

### Future `LumeBridge` v2 Protocol Draft (Design Reference)

If Lume Mobile progresses beyond the static playground into a richer host runtime, `LumeBridge` should stay strictly isolated from `AgentBridge` and evolve along a capability-scoped JSON/typed protocol:

1. **Capability Negotiation**: `capabilities(): string` returning JSON feature flags (`{ haptics, battery, imu, kv, audio, ble }`) so `runtime.js` can selectively wire real host providers while keeping honest browser-stub fallbacks (`-3` / `null`) for unsupported peripherals.
2. **PMIC / Power Adapter** (feeds `lume.pmic.*`): `getPowerState(): string` -> `{ battPercent, battVoltageMv, usbConnected, chargingStatus, thermalC }` polled at low rate (<=1 Hz) with TTL cache to avoid IPC chatter.
3. **IMU Sensor Stream** (feeds `lume.imu.read()`): `startImu(hz)` / `stopImu()` + `readImuLatest(): string` (pull-based latest sample from a Kotlin `AtomicReference`, avoiding per-sample `evaluateJavascript` flooding; automatically unregistered in `Activity.onPause()`).
4. **Scoped KV Persistence** (feeds `lume.storage.kv.*`): `kvGet(appId, key)` / `kvSet(appId, key, json)` / `kvRemove(appId, key)` backed by an isolated `SharedPreferences("lume_kv_<appId>")` with strict per-app key/value byte limits (e.g., 64 KB/app).
5. **Haptics**: `vibratePattern(timingsJson)` with total-duration cap (<=1000 ms) and rate limiting.
6. **Security Invariants**:
   - Never expose `AgentBridge`, filesystem paths, arbitrary HTTP, or Android system intents to Lume apps.
   - Keep `LumePlaygroundActivity` locked to `https://appassets.androidplatform.net` in `shouldOverrideUrlLoading`.
   - Validate and clamp every argument on the Kotlin side before touching Android services.

---

## 7. Honest Boundaries (Browser Emulation != Real Device)

All Phase 2 interactive checks were executed in **headless Playwright Chromium on Linux** serving `assets/lume/` over local HTTP, with `LumeBridge` mocked in JS and unit-tested on JVM/Robolectric. This explicitly does **not** prove real-device Android WebView behavior:

- **Deferred to real Android device installation & testing**:
  - Actual Android System WebView version differences (CSS `aspect-ratio`, `ResizeObserver`, `setPointerCapture`, `backdrop-filter`).
  - Real touch latency, multi-finger edge cases, and swipe gesture feel (especially canvas games like Snake/Tetris/Golf).
  - Real `Vibrator` / `VibratorManager` haptic feel and `BatteryManager` readings on physical hardware.
  - Display cutout / gesture navigation insets (`--safe-top` and bottom padding) across OEM skins.
  - Frame pacing, CPU/thermal load, and battery drain under continuous 50 Hz `setInterval(api.tick, 20)` execution.
  - Real-world launch latency of loading 79 deferred app bundle `<script>` tags from APK assets via `WebViewAssetLoader`.
