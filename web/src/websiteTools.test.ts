import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { BUILTIN_TOOL_NAMES } from "./agent";

const PAGES = ["index.html", "guide.html", "tools.html", "playbook.html", "scenarios.html", "faq.html", "404.html"];
// 首页与工具目录页必须出现工具总数文案，避免计数断言在空集合上恒真。
const PAGES_WITH_TOOL_COUNT = ["index.html", "tools.html"];

const EXPECTED_GROUPS = [
  { id: "system", en: "System & apps" },
  { id: "files", en: "Files & media" },
  { id: "calendar", en: "Calendar & schedules" },
  { id: "connectivity", en: "Connectivity & hardware" },
  { id: "network", en: "Network & web" },
  { id: "sensors", en: "Sensors & health" },
  { id: "screen", en: "Screen & input" },
  { id: "nfc", en: "NFC" },
  { id: "shell", en: "Shell & scripting" },
  { id: "data", en: "Data & memory" },
  { id: "docs", en: "Documents & widgets" },
  { id: "messaging", en: "Messages & automation" },
  { id: "usb", en: "USB & OTG" },
  { id: "llm", en: "Local LLM" },
  { id: "transfer", en: "Device transfer" },
  { id: "glyphix", en: "Glyphix watches" },
];

const REQUIRED_PLACEMENTS: Record<string, string[]> = {
  usb: ["usb_uvc_capture", "usb_serial_open", "otg_request", "esp_flash", "lume_flash", "canon_shutter"],
  nfc: ["nfc_mf_analyze", "nfc_iso_dep_transceive", "hce_demo"],
  llm: ["llama_generate", "llama_server_start"],
  transfer: ["transfer_send", "transfer_nfc_read"],
  glyphix: ["glyphix_build", "watchface_push"],
  connectivity: [
    "wifi_info",
    "bt_scan",
    "ble_health",
    "ir_send_raw",
    "airpods_battery",
    "esim_status",
    "location_get",
    "telephony_info",
  ],
  network: [
    "vpn_start",
    "pcap_dns",
    "mqtt_pub",
    "miio_discover",
    "lan_scan",
    "upnp_describe",
    "http_request",
    "web_search",
    "web_read",
    "web_embed",
  ],
  sensors: [
    "sensor_probe",
    "light_watch",
    "tilt_level",
    "temp_curve",
    "thermo_scan",
    "health_spo2",
    "gait_analyze",
    "mic_record",
    "speech_recognize",
    "battery_electrical",
  ],
  screen: ["screen_capture", "a11y_click", "screenshot_quick", "display_mode"],
  shell: [
    "adb_shell",
    "ssh_connect",
    "devtools_eval",
    "fdroid_search",
    "script_run",
    "shell_exec",
    "pkg_install",
    "credential_list",
  ],
  data: ["db_query", "kv_get", "memory_add", "live_start"],
  docs: ["docx_create", "pdf_generate", "widget_generate", "qr_generate"],
  messaging: ["email_send", "sms_send", "contacts_search", "phone_call", "automation_templates"],
  files: [
    "file_read",
    "album_photos",
    "image_edit",
    "zip_create",
    "saf_tree_read",
    "ocr_text",
    "media_library",
    "camera_capture",
    "camera_overlay_show",
    "mic_list",
  ],
  calendar: ["calendar_add", "alarm_set", "cron_create", "timer_set", "geofence_on"],
  system: [
    "device_info",
    "api_torch_set",
    "torch",
    "clipboard_read",
    "app_list",
    "shortcut_create",
    "tile_set",
    "notify_send",
    "intent_send",
    "sys_triggers_on",
    "open_settings",
    "model_switch",
    "get_time",
    "wait",
    "tts",
    "tts_to_file",
  ],
};

function repoFile(rel: string): string {
  const candidates = [resolve(process.cwd(), "..", rel), resolve(process.cwd(), rel)];
  const path = candidates.find((candidate) => existsSync(candidate)) ?? candidates[0];
  return readFileSync(path, "utf8");
}

function decodeHtml(text: string): string {
  return text
    .replaceAll("&amp;", "&")
    .replaceAll("&lt;", "<")
    .replaceAll("&gt;", ">")
    .replaceAll("&quot;", '"');
}

type ParsedGroup = {
  en: string;
  zh: string;
  declared: number;
  names: string[];
  rowLabels: string[];
};

function parseToolGroups(html: string): ParsedGroup[] {
  const groupRe =
    /<section class="tool-group"><h2><span data-en="([^"]*)" data-zh="([^"]*)">[^<]*<\/span><small>(\d+)<\/small><\/h2><table class="tool-table" aria-label="[^"]*"><tbody>(.*?)<\/tbody><\/table><\/section>/g;
  const groups: ParsedGroup[] = [];
  for (const match of html.matchAll(groupRe)) {
    const body = match[4];
    const rows = [...body.matchAll(/<tr><td><code>([^<]+)<\/code><\/td><td>([^<]+)<\/td><\/tr>/g)];
    groups.push({
      en: decodeHtml(match[1]),
      zh: decodeHtml(match[2]),
      declared: Number(match[3]),
      names: rows.map((row) => row[1]),
      rowLabels: rows.map((row) => row[2]),
    });
  }
  return groups;
}

const toolsHtml = repoFile("website/tools.html");
const parsedGroups = parseToolGroups(toolsHtml);

describe("website tool catalog", () => {
  it("lists exactly the registry tool names without missing, extra or duplicate entries", () => {
    const parsedNames = parsedGroups.flatMap((group) => group.names);
    const builtinSet = new Set(BUILTIN_TOOL_NAMES);
    const parsedSet = new Set(parsedNames);
    const missing = BUILTIN_TOOL_NAMES.filter((name) => !parsedSet.has(name));
    const extra = [...parsedSet].filter((name) => !builtinSet.has(name));
    const duplicateCount = parsedNames.length - parsedSet.size;
    const builtinDuplicateCount = BUILTIN_TOOL_NAMES.length - builtinSet.size;

    expect(missing, `missing from tools.html: ${missing.join(", ")}`).toEqual([]);
    expect(extra, `extra in tools.html: ${extra.join(", ")}`).toEqual([]);
    expect(duplicateCount, "duplicate rows in tools.html").toBe(0);
    expect(builtinDuplicateCount, "duplicate names in BUILTIN_TOOL_NAMES").toBe(0);
    expect(parsedSet.size).toBe(BUILTIN_TOOL_NAMES.length);
  });

  it("keeps group counts, order, non-empty groups and total in sync", () => {
    expect(parsedGroups.map((group) => group.en)).toEqual(EXPECTED_GROUPS.map((group) => group.en));
    for (const group of parsedGroups) {
      expect(group.names.length, `${group.en} should not be empty`).toBeGreaterThan(0);
      expect(group.declared, `${group.en} declared count`).toBe(group.names.length);
      expect(group.names, `${group.en} rows should be sorted by tool name`).toEqual([...group.names].sort());
      expect(group.rowLabels, `${group.en} row numbers`).toEqual(
        group.names.map((_, index) => String(index + 1).padStart(2, "0")),
      );
    }
    const total = parsedGroups.reduce((sum, group) => sum + group.names.length, 0);
    expect(total).toBe(BUILTIN_TOOL_NAMES.length);
  });

  it("uses the real tool total in every count phrase across website pages", () => {
    const total = BUILTIN_TOOL_NAMES.length;
    const countRe = /(?<!\d)(\d{1,4})\s*(native tools|tools|个原生工具|个工具)/g;
    const hitsByPage = new Map<string, number>();
    for (const page of PAGES) {
      const html = repoFile(`website/${page}`);
      let hits = 0;
      for (const match of html.matchAll(countRe)) {
        hits += 1;
        expect(Number(match[1]), `${page}: ${match[0]}`).toBe(total);
      }
      for (const match of html.matchAll(/data-count-target="(\d+)"/g)) {
        hits += 1;
        expect(Number(match[1]), `${page}: data-count-target`).toBe(total);
      }
      hitsByPage.set(page, hits);
    }
    for (const page of PAGES_WITH_TOOL_COUNT) {
      expect(hitsByPage.get(page) ?? 0, `${page} should state the tool total`).toBeGreaterThan(0);
    }
    const showing = [...toolsHtml.matchAll(/Showing (\d+) of (\d+) tools/g)];
    expect(showing.length).toBeGreaterThan(0);
    for (const match of showing) {
      expect(Number(match[1]), "Showing shown count").toBe(total);
      expect(Number(match[2]), "Showing total count").toBe(total);
    }
  });

  it("does not hardcode a version string in website pages", () => {
    for (const page of PAGES) {
      const versions = repoFile(`website/${page}`).match(/v\d+\.\d+\.\d+/g) ?? [];
      expect(versions, `${page} version strings`).toEqual([]);
    }
  });

  it("computes the search counter from rendered rows instead of a hardcoded total", () => {
    const js = repoFile("website/assets/site.js");
    expect(js).not.toContain("251");
    expect(js).not.toContain("256");
    expect(js).toContain("rows.length");
    expect(js).toMatch(/rows\.length\+' 个工具'/);
    expect(js).toMatch(/rows\.length\+' tools'/);
  });

  it("places tools in the expected groups", () => {
    const groupByName = new Map(parsedGroups.map((group, index) => [EXPECTED_GROUPS[index].id, group]));
    for (const [groupId, names] of Object.entries(REQUIRED_PLACEMENTS)) {
      const group = groupByName.get(groupId);
      expect(group, `group ${groupId}`).toBeTruthy();
      for (const name of names) {
        expect(group!.names, `${name} should be in ${groupId}`).toContain(name);
      }
    }
  });
});
