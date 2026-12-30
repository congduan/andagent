import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

function scriptDir() {
  return fileURLToPath(new URL(".", import.meta.url));
}
function websiteDir() {
  return join(resolve(scriptDir(), "../.."), "website");
}
function agentEntry() {
  return resolve(scriptDir(), "../src/agent.ts");
}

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
  const { build } = await import("esbuild");
  const tempDir = mkdtempSync(join(tmpdir(), "andagent-tools-"));
  try {
    const bundlePath = join(tempDir, "agent.cjs");
    const runnerPath = join(tempDir, "runner.cjs");
    await build({
      entryPoints: [agentEntry()],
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

export const COUNT_TEMPLATES = {
  T1: 'data-count-target="{n}">{n} tools',
  T2: "with {n} native tools and your choice",
  T3: "<span>{n} native tools</span>",
  T4: 'data-en="{n} native tools" data-zh="{n} 个原生工具">{n} native tools',
  T5: 'data-en="Search all {n} tools →" data-zh="搜索全部 {n} 个工具 →">Search all {n} tools →',
  T6: 'data-en="{n} tools. What can you make them do?" data-zh="{n} 个工具，能玩出什么？">{n} tools. What can you make them do?',
  T7: "Showing {n} of {n} tools",
};

// 每页应用并校验的最低模板出现次数；与真实页面文案对账。
export const PAGE_COUNT_TEMPLATES = {
  "index.html": { T1: 1, T2: 1, T3: 1, T4: 1, T5: 1 },
  "guide.html": { T2: 1 },
  "tools.html": { T2: 1, T7: 1 },
  "playbook.html": { T2: 1, T6: 1 },
  "scenarios.html": {},
  "faq.html": { T2: 1 },
  "404.html": { T2: 1 },
};

const TOOL_CATALOG_START = "<!-- tool-catalog:start -->";
const TOOL_CATALOG_END = "<!-- tool-catalog:end -->";

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function templateRegExp(template) {
  return new RegExp(template.split("{n}").map(escapeRegExp).join("(\\d+)"), "g");
}

function locateMarker(html, page, marker) {
  const first = html.indexOf(marker);
  if (first < 0) throw new Error(`${page}: ${marker} marker not found`);
  if (html.indexOf(marker, first + marker.length) >= 0) {
    throw new Error(`${page}: ${marker} marker appears more than once`);
  }
  return first;
}

export function applyCountTemplates(html, total) {
  let out = html;
  for (const template of Object.values(COUNT_TEMPLATES)) {
    const replacement = template.replaceAll("{n}", String(total));
    out = out.replace(templateRegExp(template), replacement);
  }
  return out;
}

export function renderToolsPage(html, total, grouped) {
  const startIndex = locateMarker(html, "tools.html", TOOL_CATALOG_START);
  const endIndex = locateMarker(html, "tools.html", TOOL_CATALOG_END);
  if (endIndex < startIndex) {
    throw new Error(
      "tools.html: <!-- tool-catalog:start --> marker must appear before <!-- tool-catalog:end -->",
    );
  }

  const hero = `<section class="page-hero container"><p class="eyebrow">TOOL CATALOG</p><h1 data-en="${total} tools. One conversation." data-zh="${total} 个工具，一段对话。">${total} tools. One conversation.</h1><p data-en="Names are taken from the current Kotlin registry and bundled API tool definitions. Availability depends on device, Android permissions and optional integrations." data-zh="名称来自当前 Kotlin 注册表和内置 API 工具定义。具体可用性取决于设备、Android 权限及可选集成。">Names are taken from the current Kotlin registry and bundled API tool definitions. Availability depends on device, Android permissions and optional integrations.</p></section>`;
  const heroRe = /<section class="page-hero container">.*?<\/section>/;
  if (!heroRe.test(html)) throw new Error("tools.html: hero section not found");

  const countRe = /<span class="count" data-search-count aria-live="polite">[^<]*<\/span>/;
  if (!countRe.test(html)) throw new Error("tools.html: search count element not found");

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

  let out =
    html.slice(0, startIndex + TOOL_CATALOG_START.length) +
    `\n${groupSections}\n` +
    html.slice(endIndex);

  out = out.replace(heroRe, hero);
  out = out.replace(
    countRe,
    `<span class="count" data-search-count aria-live="polite">Showing ${total} of ${total} tools</span>`,
  );
  return out;
}

function assertTemplateMinimums(page, html) {
  const required = PAGE_COUNT_TEMPLATES[page] ?? {};
  for (const [id, minimum] of Object.entries(required)) {
    const template = COUNT_TEMPLATES[id];
    if (!template) throw new Error(`${page}: unknown count template ${id}`);
    const found = [...html.matchAll(templateRegExp(template))].length;
    if (found < minimum) {
      throw new Error(`${page}: expected at least ${minimum} occurrence(s) of ${id} (${template}), found ${found}`);
    }
  }
}

const COUNT_SCAN_RE = /(?<!\d)(\d+)\s*(?:native tools\b|tools\b|个原生工具|个工具)/g;
const DATA_COUNT_TARGET_RE = /data-count-target="(\d+)"/g;

function assertNoUncoveredCounts(page, html, total) {
  for (const match of html.matchAll(COUNT_SCAN_RE)) {
    if (Number(match[1]) !== total) {
      throw new Error(`${page}: uncovered tool count "${match[0]}" (expected ${total})`);
    }
  }
  for (const match of html.matchAll(DATA_COUNT_TARGET_RE)) {
    if (Number(match[1]) !== total) {
      throw new Error(`${page}: uncovered data-count-target "${match[0]}" (expected ${total})`);
    }
  }
}

export function syncToolCounts(page, html, total) {
  assertTemplateMinimums(page, html);
  const out = applyCountTemplates(html, total);
  assertNoUncoveredCounts(page, out, total);
  return out;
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
    const filePath = join(websiteDir(), page);
    let html = readFileSync(filePath, "utf8");
    if (page === "tools.html") {
      html = renderToolsPage(html, total, grouped);
    }
    if (page === "index.html") {
      html = stripHeroNoteVersion(html);
    }
    html = syncToolCounts(page, html, total);
    const versionMatch = html.match(VERSION_RE);
    if (versionMatch) {
      throw new Error(`${page}: version string still present: ${versionMatch[0]}`);
    }
    expected.set(page, html);
  }

  let diffs = 0;
  for (const page of PAGES) {
    const filePath = join(websiteDir(), page);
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

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  await main();
}
