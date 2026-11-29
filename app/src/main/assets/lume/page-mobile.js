/* derived from lume website/playground/page.js @ 0bf91078d5ad9fa9534ea304034693d11c80bf5a */
/* Mobile-trimmed app picker, touch loop, and optional native bridge hook for AndAgent WebView. */
(() => {
  const examples = [
    ["counter", "\uff0b", "Counter", "\u8ba1\u6570\u5668", "Tap-driven counter", "\u70b9\u51fb\u8ba1\u6570", "square"],
    ["clock", "\u25f7", "Clock", "\u65f6\u949f", "Time and alarms", "\u65f6\u95f4\u4e0e\u95f9\u949f", "round"],
    ["clock_round", "12", "Round clock", "\u5706\u5c4f\u65f6\u949f", "Round analog clock", "\u5706\u5c4f\u6a21\u62df\u8868\u76d8", "round"],
    ["dashboard_round", "N", "Round dashboard", "\u5706\u5c4f\u4eea\u8868", "Relative heading and level", "\u76f8\u5bf9\u65b9\u4f4d\u548c\u6c34\u5e73\u4eea", "round"],
    ["games_snake", "\u25a6", "Snake", "\u8d2a\u5403\u86c7", "Swipe to steer", "\u6ed1\u52a8\u63a7\u5236\u65b9\u5411", "square"],
    ["games_2048", "\u25a3", "2048", "2048", "Merge the tiles", "\u5408\u5e76\u65b9\u5757", "square"],
    ["games_breakout", "\u25c9", "Breakout", "\u6253\u7816\u5757", "Arcade paddle game", "\u8857\u673a\u6321\u677f\u6e38\u620f", "square"],
    ["mario", "\u2605", "Mario", "\u9a6c\u91cc\u5965", "Platform demo", "\u5e73\u53f0\u6e38\u620f\u6f14\u793a", "square"],
    ["calculator", "\uff1d", "Calculator", "\u8ba1\u7b97\u5668", "Everyday arithmetic", "\u65e5\u5e38\u8fd0\u7b97", "square"],
    ["weather", "\u2601", "Weather", "\u5929\u6c14", "Forecast with sample data", "\u6a21\u62df\u5929\u6c14\u6570\u636e", "round"],
    ["music_player", "\u266b", "Music player", "\u97f3\u4e50\u64ad\u653e\u5668", "Playback with sample tracks", "\u6a21\u62df\u66f2\u76ee\u64ad\u653e", "round"],
    ["storybook", "\u2605", "StoryBook", "\u513f\u7ae5\u7ed8\u672c", "Three-page sample story or TF story pack", "\u4e09\u9875\u793a\u4f8b\u6545\u4e8b\u6216 TF \u6545\u4e8b\u5305", "square"],
    ["ipod_music", "\u25c9", "Wheel Music", "\u8f6c\u76d8\u97f3\u4e50", "ClickWheel UI demo, no audio", "\u8f6c\u76d8\u754c\u9762\u6f14\u793a\uff0c\u65e0\u97f3\u9891", "round"],
    ["dashboard", "\u25a5", "Dashboard", "\u4eea\u8868\u76d8", "Live-style gauges", "\u52a8\u6001\u4eea\u8868", "round"],
    ["gravity_ball", "\u25cf", "Gravity ball", "\u91cd\u529b\u7403", "Motion experiment", "\u8fd0\u52a8\u5b9e\u9a8c", "square"],
    ["typewriter", "\u2328", "Typewriter", "\u6253\u5b57\u673a", "Animated text", "\u6587\u5b57\u52a8\u753b", "square"],
    ["heart_curve", "\u2665", "Heart curve", "\u5fc3\u5f62\u66f2\u7ebf", "Canvas drawing", "\u753b\u5e03\u7ed8\u56fe", "round"],
    ["speedometer", "\u2301", "Speedometer", "\u901f\u5ea6\u8868", "Motion display", "\u8fd0\u52a8\u663e\u793a", "round"],
    ["power_demo", "\u26a1", "Power demo", "\u7535\u6e90\u6f14\u793a", "Power state UI", "\u7535\u6e90\u72b6\u6001\u754c\u9762", "square"],
    ["watchface", "\u25f4", "Watchface", "\u8868\u76d8", "Five faces", "\u4e94\u79cd\u8868\u76d8", "round"],
    ["games_tetris", "\u259a", "Tetris", "\u4fc4\u7f57\u65af\u65b9\u5757", "Pan, rotate, drop", "\u62d6\u52a8\u65cb\u8f6c\u964d\u843d", "square"],
    ["game_of_life", "\u25e6", "Game of Life", "\u751f\u547d\u6e38\u620f", "Cellular automata", "\u7ec6\u80de\u81ea\u52a8\u673a", "round"],
    ["pet", "\u1d54", "Desktop pet", "\u684c\u9762\u5ba0\u7269", "Feed and pet it", "\u5582\u517b\u4e0e\u629a\u6478", "square"],
    ["async_demo", "\u21bb", "Async demo", "\u5f02\u6b65\u6f14\u793a", "async / await", "\u5f02\u6b65Await", "square"],
    ["piano", "\u266c", "Piano", "\u94a2\u7434", "Two-octave touch piano", "\u53cc\u516b\u5ea6\u89e6\u5c4f\u94a2\u7434", "square"],
    ["compass", "\u2299", "Heading dial", "\u65b9\u4f4d\u4eea\u8868", "Inertial heading, no magnetometer", "\u60ef\u6027\u65b9\u4f4d\uff0c\u65e0\u78c1\u529b\u8ba1", "round"],
    ["skyfire", "\u2708", "Skyfire", "\u6253\u98de\u673a", "Vertical shooter", "\u7eb5\u5411\u5f39\u5e55\u5c04\u51fb", "square"],
    ["skycombat", "3D", "SkyCombat 3D", "\u4f53\u611f\u7a7a\u6218", "Tilt and fire in 3D", "\u503e\u659c\u7784\u51c6\uff0c\u70b9\u51fb\u5f00\u706b", "square"],
    ["luna", "\u25d0", "Luna", "\u6708\u7403", "Explore the real lunar surface", "\u6d4f\u89c8\u771f\u5b9e\u6708\u9762", "round"],
    ["invaders", "\u25b4", "Invaders", "\u592a\u7a7a\u4fb5\u7565\u8005", "Arcade-style shooter", "\u8857\u673a\u98ce\u683c\u5c04\u51fb", "square"],
    ["frogger", "\u2726", "Frogger", "\u8fc7\u6cb3\u9752\u86d9", "Road and river crossing", "\u516c\u8def\u6cb3\u9053\u7a7f\u8d8a", "square"],
    ["abc123", "A", "ABC 123", "\u5b57\u6bcd\u6570\u5b57\u5361", "Tap-to-learn alphabet cards", "\u70b9\u51fb\u5b66\u4e60\u5b57\u6bcd\u6570\u5b57", "square"],
    ["sokoban", "\u25a3", "Sokoban", "\u63a8\u7bb1\u5b50", "10 puzzles, swipe to push", "\u5341\u5173\u63a8\u7bb1\u5b50", "square"],
    ["lcd_dual", "\u25eb", "LCD dual", "\u53cc\u5c4f LCD", "Segment-LCD catch & dodge", "\u5e7d\u7075\u6bb5\u63a5\u9762\u5305\u4e0e\u95ea\u907f", "round"],
    ["memory", "\u25b8", "Memory Match", "\u8bb0\u5fc6\u7ffb\u724c", "4x4 pair-matching card game", "4x4 \u914d\u5bf9\u7ffb\u724c", "square"],
    ["minesweeper", "\u2738", "Minesweeper", "\u626b\u96f7", "10x10 grid, tap dig + long-press flag", "10x10 \u626b\u96f7\uff1a\u70b9\u5f00 + \u957f\u6309\u63d2\u65d7", "square"],
    ["golf", "\u25c9", "Golf", "\u8ff7\u4f60\u9ad8\u5c14\u592b", "Swing golf, 10 procedural holes", "\u4f53\u611f\u6325\u6746\uff0c10 \u4e2a\u7a0b\u5e8f\u5316\u7403\u6d1e", "round"],
    ["scroller", "\u25a4", "Scroller", "\u6a2a\u5411\u5377\u8f74", "Retained-sprite side scroller", "\u7cbe\u7075 blit \u6a2a\u5411\u5377\u8f74", "square"],
    ["raycast", "\u25c8", "Raycast 3D", "\u5c04\u7ebf\u8ff7\u5bab", "Raycast maze shooter", "\u7b2c\u4e00\u4eba\u79f0\u5c04\u7ebf\u8ff7\u5bab\u5c04\u51fb", "square"],
    ["fishtank", "\u25c9", "Fishtank", "\u7535\u5b50\u9c7c\u7f38", "Procedural aquarium with feeding", "\u7a0b\u5e8f\u5316\u9c7c\u7fa4 + \u6295\u5582\u4e92\u52a8", "square"],
    ["particles", "o", "Fluid Particles", "\u6d41\u4f53\u7c92\u5b50", "IMU gravity + touch velocity field", "IMU \u91cd\u529b + \u89e6\u6478\u901f\u5ea6\u573a", "square"],
    ["plasma", "\u25c9", "Plasma", "\u7b49\u79bb\u5b50\u5c4f\u4fdd", "Tilt the lava; tap to change theme", "\u503e\u659c\u7194\u5ca9\uff0c\u70b9\u51fb\u5207\u6362\u4e3b\u9898", "round"],
    ["voice_assistant", "\u25ce", "Voice Assistant", "\u8bed\u97f3\u52a9\u624b", "Push-to-talk walkie-talkie demo", "\u6309\u4f4f\u8bf4\u8bdd\u5bf9\u8bb2\u673a\u6f14\u793a", "square"],
    ["spectrum_music", "\u266b", "Spectrum Music", "\u9891\u8c31\u97f3\u4e50\u76d2", "Radial live and demo spectrum", "\u9ea6\u514b\u98ce\u4e0e\u6f14\u793a\u5f84\u5411\u9891\u8c31", "round"],
    ["ble_uart", "B", "BLE UART", "\u84dd\u7259\u4e32\u53e3", "BLE link lifecycle with stub radio", "\u6a21\u62df\u84dd\u7259\u8fde\u63a5\u6d41\u7a0b", "square"],
    ["spectrum", "\u25a5", "Spectrum", "\u97f3\u9891\u9891\u8c31", "Microphone spectrum with browser stub", "\u6a21\u62df\u9ea6\u514b\u98ce\u9891\u8c31", "round"],
    ["svg_icon", "\u25c7", "SVG icon", "SVG \u56fe\u6807", "Vector icon rendering", "\u77e2\u91cf\u56fe\u6807\u6e32\u67d3", "square"],
    ["gestures", "\u2197", "Gestures", "\u624b\u52bf", "Tap, swipe, hold and pan", "\u70b9\u51fb\u3001\u6ed1\u52a8\u3001\u957f\u6309\u4e0e\u62d6\u52a8", "square"],
    ["aurora_clock", "o", "Aurora Clock", "\u6781\u5149\u65f6\u949f", "Flowing ribbons and time", "\u6d41\u52a8\u6781\u5149\u4e0e\u65f6\u95f4", "round"],
    ["flapdot", "b", "Flapdot", "\u62cd\u62cd\u9e1f", "One-tap arcade flyer", "\u4e00\u952e\u8857\u673a\u98de\u884c", "square"],
    ["wordring", "WR", "Word Ring", "\u5b57\u6bcd\u73af", "Tap-only 5-letter word game", "\u70b9\u9009\u5b57\u6bcd\u7684 5 \u5b57\u6bcd\u731c\u8bcd", "round"],
    ["image_gallery", "IM", "Image Gallery", "\u56fe\u7247\u753b\u5eca", "TF-card photos with Fs fallback", "TF \u5361\u56fe\u7247\uff0c\u56de\u9000\u5230 Fs", "round"],
    ["files", "FS", "File Manager", "\u6587\u4ef6\u7ba1\u7406\u5668", "Browse directories and preview text", "\u6d4f\u89c8\u76ee\u5f55\u5e76\u9884\u89c8\u6587\u672c", "round"],
    ["adc_meter", "AD", "ADC Meter", "\u7535\u538b\u8868", "ADC1 pin and attenuation voltage readout", "ADC1 \u5f15\u811a\u4e0e\u8870\u51cf\u6863\u4f4d\u7535\u538b\u8bfb\u6570", "round"],
    ["crypto_check", "CR", "Crypto Check", "\u52a0\u5bc6\u6821\u9a8c", "SHA-256, HMAC, CRC32 and AES loopback", "SHA-256\u3001HMAC\u3001CRC32 \u4e0e AES \u56de\u73af", "round"],
    ["archive_view", "AR", "Archive Viewer", "\u538b\u7f29\u5305\u67e5\u770b", "DEFLATE inflate of embedded payloads", "\u5185\u7f6e DEFLATE \u6570\u636e\u89e3\u538b\u5c55\u793a", "round"],
    ["img_view", "SC", "Image Scaler", "\u56fe\u50cf\u7f29\u653e", "RGB565 nearest / bilinear zoom demo", "RGB565 \u6700\u8fd1\u90bb\u4e0e\u53cc\u7ebf\u6027\u7f29\u653e", "round"],
    ["vec_demo", "V2", "Vector Physics", "\u5411\u91cf\u7269\u7406", "lume.math integrate and dot particles", "lume.math \u79ef\u5206\u4e0e\u70b9\u79ef\u7c92\u5b50", "round"],
    ["settings", "ST", "Settings", "\u7cfb\u7edf\u8bbe\u7f6e", "WiFi, BLE, volume and power settings", "WiFi\u3001\u84dd\u7259\u3001\u97f3\u91cf\u4e0e\u7535\u6e90\u8bbe\u7f6e", "round"],
    ["hr_monitor", "HR", "HR Monitor", "\u5fc3\u7387\u5e7f\u64ad", "BLE peripheral streams simulated heart rate", "BLE \u5916\u8bbe\u5e7f\u64ad\u6a21\u62df\u5fc3\u7387", "round"],
    ["keyboard_demo", "KB", "Keyboard Demo", "\u952e\u76d8\u6f14\u793a", "QWERTY soft keyboard input demo", "QWERTY \u8f6f\u952e\u76d8\u8f93\u5165\u6f14\u793a", "square"],
    ["wordle", "WD", "Wordle", "\u731c\u8bcd\u6e38\u620f", "Five letters, six tries, on-screen keyboard", "5 \u5b57\u6bcd 6 \u6b21\u673a\u4f1a\u7684\u5c4f\u5e55\u952e\u76d8\u731c\u8bcd", "square"],
    ["controls_demo", "UI", "Controls Demo", "\u63a7\u4ef6\u6f14\u793a", "Switch, Slider and Progress shell controls", "\u5f00\u5173\u3001\u6ed1\u5757\u4e0e\u8fdb\u5ea6\u6761\u63a7\u4ef6", "round"],
    ["timer_kit", "TM", "Timer Kit", "\u8ba1\u65f6\u5de5\u5177", "Countdown and stopwatch via shell controls", "\u57fa\u4e8e shell \u63a7\u4ef6\u7684\u5012\u8ba1\u65f6\u4e0e\u79d2\u8868", "round"],
    ["control_center", "CC", "Control Center", "\u63a7\u5236\u4e2d\u5fc3", "Quick settings cards in a safe area", "\u5b89\u5168\u533a\u5185\u7684\u5feb\u6377\u8bbe\u7f6e\u5361\u7247", "round"],
    ["launcher_grid", "LG", "Launcher Grid", "\u5e94\u7528\u5bab\u683c", "3x3 app grid built with shell.Launcher", "shell.Launcher \u7684 3x3 \u5e94\u7528\u5bab\u683c", "round"],
    ["minigolf", "GF", "Mini Golf", "\u8ff7\u4f60\u9ad8\u5c14\u592b", "Drag or IMU swing putting demo", "\u62d6\u62fd\u6216\u4f53\u611f\u6325\u6746\u63a8\u6746\u6f14\u793a", "round"],
    ["color_demo", "CL", "Color Studio", "\u8c03\u8272\u53f0", "ColorPicker tint saved to KV", "ColorPicker \u8c03\u8272\u5e76\u5b58\u5165 KV", "round"],
    ["mochi", "MC", "Mochi", "\u5409\u7965\u7269", "Programmatic Canvas mascot expressions", "Canvas \u7ed8\u5236\u7684\u5409\u7965\u7269\u8868\u60c5\u6f14\u793a", "square"],
    ["shell_demo", "SB", "Shell Demo", "\u5916\u58f3\u7ec4\u4ef6", "StatusBar and EdgeNavigation demo", "\u72b6\u6001\u680f\u4e0e\u8fb9\u7f18\u5bfc\u822a\u6f14\u793a", "round"],
    ["sparkline_demo", "SP", "Sparkline", "\u8ff7\u4f60\u6298\u7ebf\u56fe", "Canvas mini line charts with shell.Sparkline", "shell.Sparkline \u8ff7\u4f60\u6298\u7ebf\u56fe", "square"],
    ["app_manager", "AM", "App Manager", "\u5e94\u7528\u7ba1\u7406", "Two-tap uninstall from the installed app list via browser stub", "\u6d4f\u89c8\u5668\u6869\u5e94\u7528\u5217\u8868\uff1a\u53cc\u51fb\u786e\u8ba4\u5378\u8f7d", "square"],
    ["imu_poll", "IM", "IMU Poll", "\u60ef\u6027\u91c7\u6837", "Poll raw X/Y/Z axes at 1 Hz; browser stub reports unavailable", "1 Hz \u8f6e\u8be2 X/Y/Z \u539f\u59cb\u8f74\uff1b\u6d4f\u89c8\u5668\u6869\u663e\u793a\u4e0d\u53ef\u7528", "square"],
    ["fitness", "\u25ce", "Fitness", "\u8fd0\u52a8\u73af", "Triple activity rings with IMU step estimation and simulated HR", "\u4e09\u73af\u8fd0\u52a8\u4eea\u8868\uff1aIMU \u8ba1\u6b65\u8fd1\u4f3c\u4e0e\u6a21\u62df\u5fc3\u7387", "round"],
    ["simon", "SM", "Simon", "\u897f\u8499", "Four-pad colour sequence memory; best round saved to KV", "\u56db\u8272\u5e8f\u5217\u8bb0\u5fc6\uff1b\u6700\u4f73\u8f6e\u6570\u5b58\u5165 KV", "round"],
    ["device_monitor", "DM", "Device Monitor", "\u8bbe\u5907\u76d1\u63a7", "PMIC rails, die temp, IMU, WiFi/BLE and storage gauges", "PMIC \u7535\u538b\u3001\u82af\u7247\u6e29\u5ea6\u3001IMU\u3001WiFi/BLE \u4e0e\u5b58\u50a8\u4eea\u8868\u76d8", "round"],
    ["ai_chat", "AI", "AI Chat", "AI \u5bf9\u8bdd", "Three-prompt chat client; browser shows a labelled demo reply", "\u4e09\u6761\u9884\u8bbe\u63d0\u95ee\u7684\u5bf9\u8bdd\u5ba2\u6237\u7aef\uff1b\u6d4f\u89c8\u5668\u663e\u793a\u6807\u6ce8\u7684\u6f14\u793a\u56de\u590d", "square"],
    ["web_config", "WC", "Web Config", "\u7f51\u9875\u914d\u7f6e", "LAN web form to set card mode and start letter", "\u5c40\u57df\u7f51\u7f51\u9875\u8868\u5355\u8bbe\u7f6e\u5361\u7247\u6a21\u5f0f\u4e0e\u8d77\u59cb\u5b57\u6bcd", "square"],
    ["ws_echo", "WS", "WebSocket Echo", "WebSocket \u56de\u663e", "WebSocket echo via the scoped browser stub", "\u6d4f\u89c8\u5668\u6869\u4e0a\u7684 WebSocket \u56de\u663e\u6f14\u793a", "square"]
  ];

  const touchMath = window.LumeTouchMath || {
    logicalScreenForShape: shape => (shape === 'round' ? { w: 466, h: 466 } : { w: 480, h: 480 }),
    computeScale: (wrapW, logicalW) => (wrapW > 0 && logicalW > 0 ? wrapW / logicalW : 1),
    mapClientToLogical: (cx, cy, rect, screen) => {
      if (!rect || !(rect.width > 0) || !(rect.height > 0)) return { x: 0, y: 0, scaleX: 1, scaleY: 1 };
      const scaleX = rect.width / screen.w;
      const scaleY = rect.height / screen.h;
      return { x: (cx - rect.left) / scaleX, y: (cy - rect.top) / scaleY, scaleX, scaleY };
    },
  };

  function catalogNames() {
    const sources = window.LUME_SOURCES || {};
    const names = examples.map(entry => entry[0]).filter(name => Object.hasOwn(sources, name));
    const seen = new Set(names);
    for (const name of Object.keys(sources)) {
      if (!seen.has(name)) {
        names.push(name);
        seen.add(name);
      }
    }
    return names;
  }

  function meta(name) {
    return examples.find(entry => entry[0] === name) || [name, '?', name, name, name, name, 'square'];
  }

  function appShape(name) {
    const entry = examples.find(item => item[0] === name);
    return entry && entry[6] === 'round' ? 'round' : 'square';
  }

  const device = document.querySelector('#device');
  const wrap = document.querySelector('.device-wrap');
  const shapeButtons = [...document.querySelectorAll('[data-screen-shape]')];
  const safeToggle = document.querySelector('#safe-area-toggle');
  const list = document.querySelector('#app-list');
  const errorBox = document.querySelector('#error');
  const title = document.querySelector('#app-title');
  const langToggle = document.querySelector('#lang-toggle');
  const restartButton = document.querySelector('#restart');
  const searchInput = document.querySelector('#app-search');
  const appCount = document.querySelector('#app-count');
  const bridgeBadge = document.querySelector('#bridge-badge');

  let logicalScreen = touchMath.logicalScreenForShape('square');
  let currentShape = 'square';
  let lastScale = 1;
  let session = null;
  let current = 'counter';
  let generation = 0;
  let lang = 'en';
  const gestures = new Set();

  const bridgeState = {
    available: false,
    ping: null,
    batteryLevel: -1,
    vibrateCalls: 0,
    lastVibrateMs: 0,
  };

  function probeBridge() {
    const bridge = window.LumeBridge;
    if (!bridge) return;
    bridgeState.available = true;
    try {
      if (typeof bridge.ping === 'function') {
        bridgeState.ping = String(bridge.ping());
      }
    } catch (_) { /* ignore bridge probe error */ }
    try {
      if (typeof bridge.getBatteryLevel === 'function') {
        const level = Number(bridge.getBatteryLevel());
        if (Number.isFinite(level)) bridgeState.batteryLevel = level;
      }
    } catch (_) { /* ignore battery read error */ }
    updateBridgeBadge();
  }

  function updateBridgeBadge() {
    if (!bridgeBadge) return;
    if (!bridgeState.available) {
      bridgeBadge.hidden = true;
      return;
    }
    bridgeBadge.hidden = false;
    const prefix = lang === 'zh' ? '\u539f\u751f\u6865' : 'Native bridge';
    if (bridgeState.batteryLevel >= 0 && bridgeState.batteryLevel <= 100) {
      bridgeBadge.textContent = `${prefix} \u00b7 ${bridgeState.batteryLevel}%`;
    } else {
      bridgeBadge.textContent = `${prefix} OK`;
    }
  }

  function triggerHaptic(ms) {
    const bridge = window.LumeBridge;
    if (!bridge || typeof bridge.vibrate !== 'function') return;
    try {
      const ok = bridge.vibrate(ms);
      if (ok !== false) {
        bridgeState.vibrateCalls += 1;
        bridgeState.lastVibrateMs = ms;
      }
    } catch (_) { /* never crash UI on haptic error */ }
  }

  function showError(error) {
    errorBox.hidden = false;
    errorBox.textContent = error && error.stack ? error.stack : String(error);
  }

  function resize() {
    device.style.width = logicalScreen.w + 'px';
    device.style.height = logicalScreen.h + 'px';
    lastScale = touchMath.computeScale(wrap.clientWidth, logicalScreen.w);
    device.style.transform = `scale(${lastScale})`;
  }

  function setShape(shape, opts) {
    const options = opts || {};
    const next = shape === 'round' ? 'round' : 'square';
    const changed = next !== currentShape;
    currentShape = next;
    const round = next === 'round';
    logicalScreen = touchMath.logicalScreenForShape(next);
    wrap.classList.toggle('round', round);
    shapeButtons.forEach(button => {
      button.setAttribute('aria-pressed', String(button.dataset.screenShape === next));
    });
    device.setAttribute('aria-label', round ? 'Lume round screen' : 'Lume rounded square screen');
    if (safeToggle) {
      safeToggle.hidden = !round;
      if (!round) {
        wrap.classList.remove('show-safe');
        safeToggle.setAttribute('aria-pressed', 'false');
      }
    }
    resize();
    if (options.restart && changed && session && Object.hasOwn(window.LUME_APPS || {}, current)) {
      startScript(window.LUME_APPS[current]);
    }
  }

  const renderer = new LumeRenderer(device, event => {
    try {
      if (event.type === 'press') {
        triggerHaptic(15);
        if (session) session.press(event.id);
      }
      if (event.type === 'scroll' && session) {
        session.scroll(event.id, event.y);
      }
    } catch (error) {
      showError(error);
    }
  });

  function startScript(script) {
    generation += 1;
    if (session) {
      session.destroy();
      session = null;
    }
    renderer.reset();
    gestures.clear();
    errorBox.hidden = true;
    errorBox.textContent = '';
    const mine = generation;
    try {
      const preset = (window.LUME_DEMO_PRESETS && window.LUME_DEMO_PRESETS[current]) || {};
      session = LumePlaygroundSession(script, {
        screen: { w: logicalScreen.w, h: logicalScreen.h },
        ...preset,
        onMessage: message => {
          if (mine !== generation) return;
          if (message[0] === 'gesture') gestures.add(message[1]);
          if (message[0] === 'remove') gestures.delete(message[1]);
          renderer.apply(message);
        },
        onError: showError,
      });
    } catch (error) {
      showError(error);
    }
  }

  function updateTitle() {
    const entry = meta(current);
    title.textContent = lang === 'zh' ? entry[3] : entry[2];
  }

  function select(name, opts) {
    const options = opts || {};
    const apps = window.LUME_APPS || {};
    if (!Object.hasOwn(apps, name)) {
      showError(new Error('Missing bundle: ' + name));
      return;
    }
    current = name;
    setShape(appShape(name), { restart: false });
    updateTitle();
    list.querySelectorAll('button.app-item').forEach(button => {
      button.setAttribute('aria-current', String(button.dataset.app === name));
    });
    startScript(apps[name]);
    if (options.scrollTop && window.scrollY > 40) {
      window.scrollTo({ top: 0, behavior: 'smooth' });
    }
  }

  function applyLanguage() {
    document.documentElement.lang = lang;
    document.querySelectorAll('[data-en][data-zh]').forEach(el => {
      el.textContent = lang === 'zh' ? el.dataset.zh : el.dataset.en;
    });
    document.querySelectorAll('[data-placeholder-en][data-placeholder-zh]').forEach(el => {
      el.placeholder = lang === 'zh' ? el.dataset.placeholderZh : el.dataset.placeholderEn;
    });
    if (langToggle) {
      langToggle.textContent = lang === 'en' ? '\u4e2d\u6587' : 'EN';
    }
    updateTitle();
    updateBridgeBadge();
    renderList();
  }

  function renderList() {
    const zh = lang === 'zh';
    const query = searchInput ? searchInput.value.trim().toLowerCase() : '';
    const allNames = catalogNames();
    const visibleNames = query
      ? allNames.filter(name => {
          const entry = meta(name);
          const hay = (name + ' ' + entry[2] + ' ' + entry[3] + ' ' + entry[4] + ' ' + entry[5]).toLowerCase();
          return hay.includes(query);
        })
      : allNames;

    list.replaceChildren();
    const frag = document.createDocumentFragment();
    for (const name of visibleNames) {
      const entry = meta(name);
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'app-item';
      button.dataset.app = name;
      button.setAttribute('aria-current', String(name === current));

      const symbol = document.createElement('span');
      symbol.className = 'app-icon';
      symbol.textContent = entry[1];

      const copy = document.createElement('span');
      copy.className = 'app-copy';
      const strong = document.createElement('strong');
      strong.textContent = zh ? entry[3] : entry[2];
      const small = document.createElement('small');
      small.textContent = zh ? entry[5] : entry[4];
      copy.append(strong, small);

      const tag = document.createElement('span');
      tag.className = 'app-shape-tag';
      const isRound = entry[6] === 'round';
      tag.textContent = zh
        ? (isRound ? '\u5706' : '\u65b9')
        : (isRound ? 'Round' : 'Square');

      button.append(symbol, copy, tag);
      button.addEventListener('click', () => select(name, { scrollTop: true }));
      frag.append(button);
    }
    list.append(frag);

    if (appCount) {
      if (query) {
        appCount.textContent = `${visibleNames.length} / ${allNames.length}`;
      } else {
        appCount.textContent = zh ? `${allNames.length} \u4e2a` : `${allNames.length} apps`;
      }
    }
  }

  function gestureId(target) {
    let element = target && target.closest ? target.closest('[data-node-id]') : null;
    while (element && device.contains(element)) {
      const id = Number(element.dataset.nodeId);
      if (gestures.has(id)) return id;
      element = element.parentElement;
    }
    return null;
  }

  let pointer = null;
  function dispatch(kind, e) {
    if (!pointer || !session) return;
    const mapped = touchMath.mapClientToLogical(e.clientX, e.clientY, wrap.getBoundingClientRect(), logicalScreen);
    try {
      session.gesture(pointer.id, kind, mapped.x, mapped.y, performance.now(), 0, 0);
    } catch (error) {
      showError(error);
    }
  }

  device.addEventListener('pointerdown', e => {
    const id = gestureId(e.target);
    if (id == null) return;
    pointer = { id, pointerId: e.pointerId };
    try { device.setPointerCapture(e.pointerId); } catch (_) { /* synthetic event */ }
    dispatch(0, e);
  });
  device.addEventListener('pointermove', e => {
    if (pointer && pointer.pointerId === e.pointerId) dispatch(1, e);
  });
  device.addEventListener('pointerup', e => {
    if (pointer && pointer.pointerId === e.pointerId) {
      dispatch(2, e);
      pointer = null;
    }
  });
  device.addEventListener('pointercancel', e => {
    if (pointer && pointer.pointerId === e.pointerId) pointer = null;
  });

  shapeButtons.forEach(button => {
    button.addEventListener('click', () => setShape(button.dataset.screenShape, { restart: true }));
  });

  if (safeToggle) {
    safeToggle.addEventListener('click', () => {
      const on = !wrap.classList.contains('show-safe');
      wrap.classList.toggle('show-safe', on);
      safeToggle.setAttribute('aria-pressed', String(on));
    });
  }

  if (langToggle) {
    langToggle.addEventListener('click', () => {
      lang = lang === 'en' ? 'zh' : 'en';
      applyLanguage();
    });
  }

  if (searchInput) {
    searchInput.addEventListener('input', renderList);
  }

  if (restartButton) {
    restartButton.addEventListener('click', () => {
      const apps = window.LUME_APPS || {};
      if (Object.hasOwn(apps, current)) startScript(apps[current]);
    });
  }

  if (typeof ResizeObserver === 'function') {
    new ResizeObserver(resize).observe(wrap);
  } else {
    window.addEventListener('resize', resize);
  }

  window.__lumeMobileState = () => ({
    current,
    shape: currentShape,
    logicalScreen: { w: logicalScreen.w, h: logicalScreen.h },
    scale: lastScale,
    catalogCount: catalogNames().length,
    bridge: { ...bridgeState },
  });

  probeBridge();

  const params = new URLSearchParams(location.search);
  const requestedApp = params.get('app');
  if (requestedApp && Object.hasOwn(window.LUME_APPS || {}, requestedApp)) {
    current = requestedApp;
  }

  applyLanguage();
  select(current, { scrollTop: false });
})();
