import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";

const SCRIPT_DIR = fileURLToPath(new URL(".", import.meta.url));
const REPO_ROOT = resolve(SCRIPT_DIR, "../..");
const WEBSITE_DIR = join(REPO_ROOT, "website");
const AGENT_ENTRY = resolve(SCRIPT_DIR, "../src/agent.ts");

const GROUPS = [
  { id: "system", en: "System & apps", zh: "系统与应用" },
  { id: "files", en: "Files & media", zh: "文件与媒体" },
  { id: "calendar", en: "Calendar & schedules", zh: "日历与计划" },
  { id: "connectivity", en: "Connectivity & hardware", zh: "连接与硬件" },
  { id: "network", en: "Network & web", zh: "网络与网页" },
  { id: "sensors", en: "Sensors & health", zh: "传感器与健康" },
  { id: "screen", en: "Screen & input", zh: "屏幕与输入" },
  { id: "nfc", en: "NFC", zh: "NFC" },
  { id: "shell", en: "Shell & scripting", zh: "Shell 与脚本" },
  { id: "data", en: "Data & memory", zh: "数据与记忆" },
  { id: "docs", en: "Documents & widgets", zh: "文档与小组件" },
  { id: "messaging", en: "Messages & automation", zh: "消息与自动化" },
  { id: "usb", en: "USB & OTG", zh: "USB 与 OTG 外设" },
  { id: "llm", en: "Local LLM", zh: "本地大模型" },
  { id: "transfer", en: "Device transfer", zh: "设备互传" },
  { id: "glyphix", en: "Glyphix watches", zh: "Glyphix 手表" },
];

// 有序规则，首个命中生效；每个名字必须且只能落入一个组。
const RULES = [
  { id: "glyphix", re: /^(?:glyphix_|watchface_)/ },
  { id: "llm", re: /^llama_/ },
  { id: "transfer", re: /^transfer_/ },
  { id: "usb", re: /^(?:usb_|otg_|esp_|lume_|canon_)/ },
  { id: "nfc", re: /^(?:nfc_|hce_)/ },
  {
    id: "shell",
    re: /^(?:adb_|ssh_|devtools_|fdroid_|script_|credential_|(?:shell_exec|pkg_install|termux_setup|apt_status|js_eval|json_fix)$)/,
  },
  { id: "network", re: /^(?:(?:vpn|pcap|mqtt|miio|lan|upnp|web)_|http_request$)/ },
  {
    id: "connectivity",
    re: /^(?:(?:wifi|bt|ble|ir|airpods|esim|location|telephony|cell|gnss|sim)_|(?:nr_bandwidth|hotspot|airplane|data_usage|data_policy)$)/,
  },
  {
    id: "sensors",
    re: /^(?:(?:sensor|thermo|health|steps|gait)_|(?:light_watch|tilt_level|temp_curve|mic_record|speech_recognize|battery_electrical|significant_motion|heart_rate|thermal_status|audio_spectrum|audio_level|audio_record_ex)$)/,
  },
  { id: "calendar", re: /^(?:(?:calendar|alarm|timer|cron|geofence)_|countdown$)/ },
  {
    id: "files",
    re: /^(?:(?:file|album|image|media|camera|saf_tree|zip|archive)_|(?:mic_list|zstd_compress|ocr_text|storage_scan|open_folder)$)/,
  },
  { id: "docs", re: /^(?:docx_|pdf_|pptx_|xlsx_|widget_|qr_)/ },
  {
    id: "messaging",
    re: /^(?:(?:email|sms|contacts|call_log|automation|notif_events)_|(?:phone_call|notif_permission|provider_query)$)/,
  },
  { id: "data", re: /^(?:(?:db|kv|memory|live)_)/ },
  { id: "screen", re: /^(?:screen_|a11y_|screenshot_|display_|brightness_)/ },
  {
    id: "system",
    re: /^(?:(?:api|audio|app|clipboard|clip_events|shortcut|tile|intent|dnd|sys_triggers)_|system_audio_record(?:_stop)?$|(?:get_time|wait|device_info|battery_detail|model_switch|notify_send|open_settings|open_uri|tts|tts_to_file|ringtone_set|wallpaper_set|vibrate|vibrate_waveform|torch|volume_dnd|installed_app_details|usage_stats|biometric_check|apk_extract|android_reflect|spatial_audio)$)/,
  },
];

const PAGES = ["index.html", "guide.html", "tools.html", "playbook.html", "scenarios.html", "faq.html", "404.html"];
const VERSION_RE = /v\d+\.\d+\.\d+/;

function escapeHtml(text) {
  return text
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;");
}

async function loadToolNames() {
  const tempDir = mkdtempSync(join(tmpdir(), "andagent-tools-"));
  try {
    const bundlePath = join(tempDir, "agent.cjs");
    const runnerPath = join(tempDir, "runner.cjs");
    await build({
      entryPoints: [AGENT_ENTRY],
      bundle: true,
      platform: "node",
      format: "cjs",
      outfile: bundlePath,
      logLevel: "silent",
    });
    const runner = `
const store = new Map();
globalThis.localStorage = {
  getItem: (key) => (store.has(key) ? store.get(key) : null),
  setItem: (key, value) => { store.set(key, String(value)); },
  removeItem: (key) => { store.delete(key); },
  clear: () => { store.clear(); },
};
globalThis.window = {
  addEventListener() {},
  removeEventListener() {},
  matchMedia() { return { matches: false, addEventListener() {}, removeEventListener() {} }; },
  location: { href: "http://localhost/" },
};
globalThis.document = {
  querySelector() { return null; },
  querySelectorAll() { return []; },
  addEventListener() {},
  createElement() { return { style: {}, setAttribute() {}, appendChild() {} }; },
  documentElement: { dataset: {}, lang: "" },
  body: { appendChild() {} },
};
const mod = require(${JSON.stringify(bundlePath)});
console.log(JSON.stringify(mod.BUILTIN_TOOL_NAMES));
`;
    writeFileSync(runnerPath, runner);
    const stdout = execFileSync(process.execPath, [runnerPath], { encoding: "utf8" });
    const line = stdout
      .split(/\r?\n/)
      .map((item) => item.trim())
      .reverse()
      .find((item) => item.startsWith("["));
    if (!line) {
      throw new Error(`Could not read BUILTIN_TOOL_NAMES from bundled agent (stdout: ${stdout.trim()})`);
    }
    const names = JSON.parse(line);
    if (!Array.isArray(names) || names.some((name) => typeof name !== "string" || name.length === 0)) {
      throw new Error("BUILTIN_TOOL_NAMES is not a non-empty string array");
    }
    return names;
  } finally {
    rmSync(tempDir, { recursive: true, force: true });
  }
}

function groupToolNames(names) {
  const duplicates = [...new Set(names.filter((name, index) => names.indexOf(name) !== index))];
  if (duplicates.length > 0) {
    console.error(`Duplicate tool names in registry: ${duplicates.join(", ")}`);
    process.exit(1);
  }
  const grouped = new Map(GROUPS.map((group) => [group.id, []]));
  const unmatched = [];
  for (const name of names) {
    const rule = RULES.find((item) => item.re.test(name));
    if (!rule) {
      unmatched.push(name);
      continue;
    }
    grouped.get(rule.id).push(name);
  }
  if (unmatched.length > 0) {
    console.error(`Unmatched tool names (${unmatched.length}): ${unmatched.sort().join(", ")}`);
    process.exit(1);
  }
  for (const group of GROUPS) {
    const list = grouped.get(group.id);
    list.sort();
    if (list.length === 0) {
      console.error(`Empty tool group: ${group.id}`);
      process.exit(1);
    }
  }
  return grouped;
}

function renderToolsPage(html, total, grouped) {
  const hero = `<section class="page-hero container"><p class="eyebrow">TOOL CATALOG</p><h1 data-en="${total} tools. One conversation." data-zh="${total} 个工具，一段对话。">${total} tools. One conversation.</h1><p data-en="Names are taken from the current Kotlin registry and bundled API tool definitions. Availability depends on device, Android permissions and optional integrations." data-zh="名称来自当前 Kotlin 注册表和内置 API 工具定义。具体可用性取决于设备、Android 权限及可选集成。">Names are taken from the current Kotlin registry and bundled API tool definitions. Availability depends on device, Android permissions and optional integrations.</p></section>`;
  const heroRe = /<section class="page-hero container">.*?<\/section>/;
  if (!heroRe.test(html)) throw new Error("tools.html: hero section not found");
  let out = html.replace(heroRe, hero);

  const countRe = /<span class="count" data-search-count aria-live="polite">[^<]*<\/span>/;
  if (!countRe.test(out)) throw new Error("tools.html: search count element not found");
  out = out.replace(
    countRe,
    `<span class="count" data-search-count aria-live="polite">Showing ${total} of ${total} tools</span>`,
  );

  const groupSections = GROUPS.map((group) => {
    const list = grouped.get(group.id);
    const rows = list
      .map((name, index) => {
        const label = String(index + 1).padStart(2, "0");
        return `<tr><td><code>${name}</code></td><td>${label}</td></tr>`;
      })
      .join("");
    const en = escapeHtml(group.en);
    const zh = escapeHtml(group.zh);
    return `<section class="tool-group"><h2><span data-en="${en}" data-zh="${zh}">${en}</span><small>${list.length}</small></h2><table class="tool-table" aria-label="${en} tools"><tbody>${rows}</tbody></table></section>`;
  }).join("");

  const firstGroup = out.indexOf('<section class="tool-group"');
  const tailMarker = "</div></main>";
  const tailIndex = out.lastIndexOf(tailMarker);
  if (firstGroup < 0 || tailIndex < 0 || tailIndex < firstGroup) {
    throw new Error("tools.html: tool group container not found");
  }
  return out.slice(0, firstGroup) + groupSections + out.slice(tailIndex);
}

function syncToolCounts(html, total) {
  return html
    .replace(/Showing \d+ of \d+ tools/g, `Showing ${total} of ${total} tools`)
    .replace(/data-count-target="\d+"/g, `data-count-target="${total}"`)
    .replace(/\b\d{2,4}\s+native tools\b/g, `${total} native tools`)
    .replace(/\b\d{2,4}\s+tools\b/g, `${total} tools`)
    .replace(/\d{2,4}\s*个原生工具/g, `${total} 个原生工具`)
    .replace(/\d{2,4}\s*个工具/g, `${total} 个工具`);
}

function stripHeroNoteVersion(html) {
  const noteRe = /<p class="hero-note">[\s\S]*?<\/p>/;
  const match = html.match(noteRe);
  if (!match) throw new Error("index.html: hero-note not found");
  const cleaned = match[0]
    .replace(/v\d+\.\d+\.\d+\s+source\s*·\s*/g, "")
    .replace(/源码版本\s*\d+(?:\.\d+)*\s*·\s*/g, "");
  return html.replace(noteRe, cleaned);
}

async function main() {
  const checkOnly = process.argv.includes("--check");
  const names = await loadToolNames();
  const total = names.length;
  const grouped = groupToolNames(names);

  console.log(`Registry tools: ${total}`);
  console.log(`Groups: ${GROUPS.length}`);
  for (const group of GROUPS) {
    console.log(`  ${group.id} (${group.en}): ${grouped.get(group.id).length}`);
  }

  const expected = new Map();
  for (const page of PAGES) {
    const filePath = join(WEBSITE_DIR, page);
    let html = readFileSync(filePath, "utf8");
    if (page === "tools.html") {
      html = renderToolsPage(html, total, grouped);
    }
    if (page === "index.html") {
      html = stripHeroNoteVersion(html);
    }
    html = syncToolCounts(html, total);
    const versionMatch = html.match(VERSION_RE);
    if (versionMatch) {
      throw new Error(`${page}: version string still present: ${versionMatch[0]}`);
    }
    expected.set(page, html);
  }

  let diffs = 0;
  for (const page of PAGES) {
    const filePath = join(WEBSITE_DIR, page);
    const current = readFileSync(filePath, "utf8");
    const next = expected.get(page);
    if (current === next) continue;
    diffs += 1;
    if (checkOnly) {
      let index = 0;
      while (index < current.length && index < next.length && current[index] === next[index]) index += 1;
      const start = Math.max(0, index - 40);
      console.log(
        `${page}: differs at offset ${index}\n  current: ${JSON.stringify(current.slice(start, index + 80))}\n  expected: ${JSON.stringify(next.slice(start, index + 80))}`,
      );
    } else {
      writeFileSync(filePath, next);
      console.log(`updated ${page}`);
    }
  }

  if (checkOnly) {
    if (diffs > 0) {
      console.error(`Website is out of sync (${diffs} file${diffs === 1 ? "" : "s"} differ). Run node web/scripts/build-site-tools.mjs to update.`);
      process.exit(1);
    }
    console.log("Website tool catalog is in sync.");
  } else {
    console.log(diffs === 0 ? "No website changes needed." : `Updated ${diffs} file${diffs === 1 ? "" : "s"}.`);
  }
}

await main();
