import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { beforeEach, describe, expect, it } from "vitest";
import { BUILTIN_TOOL_NAMES } from "./agent";
import {
  COUNT_TEMPLATES,
  PAGE_COUNT_TEMPLATES,
  applyCountTemplates,
  renderToolsPage,
  syncToolCounts,
} from "../scripts/build-site-tools.mjs";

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

  it("brackets the generated tool catalog with explicit markers", () => {
    const startMarker = "<!-- tool-catalog:start -->";
    const endMarker = "<!-- tool-catalog:end -->";
    expect(toolsHtml.split(startMarker).length - 1).toBe(1);
    expect(toolsHtml.split(endMarker).length - 1).toBe(1);
    const start = toolsHtml.indexOf(startMarker);
    const end = toolsHtml.indexOf(endMarker);
    expect(start).toBeGreaterThanOrEqual(0);
    expect(end).toBeGreaterThan(start);
    const inner = toolsHtml.slice(start + startMarker.length, end).trim();
    expect(inner).not.toContain("page-hero");
    expect(inner).not.toContain("<footer");
    expect(inner).not.toContain("</main>");
    expect(inner.startsWith('<section class="tool-group">')).toBe(true);
    expect(inner.endsWith("</section>")).toBe(true);
    expect(inner.replace(/<section class="tool-group">.*?<\/section>/gs, "").trim()).toBe("");
    expect(parseToolGroups(inner).length).toBe(EXPECTED_GROUPS.length);
  });

  it("rewrites only whitelisted count templates", () => {
    const untouched = "<p>We have 10 tools in the box</p>";
    expect(applyCountTemplates(untouched, 462)).toBe(untouched);
    expect(applyCountTemplates('<strong data-count-target="1">1 tools</strong>', 462)).toBe(
      '<strong data-count-target="462">462 tools</strong>',
    );
    expect(applyCountTemplates("<p>with 7 native tools and your choice</p>", 462)).toBe(
      "<p>with 462 native tools and your choice</p>",
    );
    const mixed = `${untouched}<p>with 7 native tools and your choice</p>`;
    expect(applyCountTemplates(mixed, 462)).toBe(
      `${untouched}<p>with 462 native tools and your choice</p>`,
    );
  });

  it("matches page template minimums against the real pages", () => {
    expect(Object.keys(PAGE_COUNT_TEMPLATES).sort()).toEqual([...PAGES].sort());
    for (const page of PAGES) {
      const html = repoFile(`website/${page}`);
      const required = PAGE_COUNT_TEMPLATES[page] ?? {};
      for (const [id, template] of Object.entries(COUNT_TEMPLATES)) {
        const re = new RegExp(
          template
            .split("{n}")
            .map((part) => part.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"))
            .join("(\\d+)"),
          "g",
        );
        const found = [...html.matchAll(re)].length;
        if (found > 0) {
          expect(required[id], `${page} should declare minimum for ${id}`).toBeGreaterThanOrEqual(1);
        }
        const minimum = required[id] ?? 0;
        expect(found, `${page} ${id}`).toBeGreaterThanOrEqual(minimum);
      }
    }
  });

  it("exercises the generator's own template and uncovered-count validation", () => {
    const total = BUILTIN_TOOL_NAMES.length;
    const indexHtml = repoFile("website/index.html");

    // 真实页面在 syncToolCounts 下原样通过（幂等）。
    expect(syncToolCounts("index.html", indexHtml, total)).toBe(indexHtml);

    // 缺少任一必需模板（如删掉 meta description 的 T2）必须抛错。
    const withoutMeta = indexHtml.replace(
      /content="andagent is an open-source[^"]*with \d+ native tools and your choice of model endpoint\."/,
      'content="andagent is an open-source on-device AI agent for Android."',
    );
    expect(withoutMeta).not.toBe(indexHtml);
    expect(() => syncToolCounts("index.html", withoutMeta, total)).toThrow(
      /index\.html: expected at least 1 occurrence\(s\) of T2/,
    );

    // 白名单之外的计数文案（无论新旧）必须显式报错而不是被静默改写。
    expect(() =>
      syncToolCounts("index.html", indexHtml.replace("</footer>", "<p>We have 10 tools in the box</p></footer>"), total),
    ).toThrow(/index\.html: uncovered tool count "10 tools"/);
    expect(() =>
      syncToolCounts("index.html", indexHtml.replace("</footer>", "<p>All 10000 tools</p></footer>"), total),
    ).toThrow(/index\.html: uncovered tool count "10000 tools"/);

    // 普通英文词不误伤（tools 需词边界）。
    const toolsmiths = indexHtml.replace("</footer>", "<p>10 toolsmiths</p></footer>");
    expect(syncToolCounts("index.html", toolsmiths, total)).toBe(toolsmiths);

    // 白名单内陈旧计数（含多 {n} 捕获）会被统一改写为当前 total。
    const stale = '<strong data-count-target="999">999 tools</strong>';
    expect(syncToolCounts("index.html", `${indexHtml.replace('<strong data-count-target="462">462 tools</strong>', stale)}`, total)).toBe(
      indexHtml,
    );
  });

  it("rejects malformed tool catalog markers", () => {
    const base = [
      '<section class="page-hero container"><p>TOOL CATALOG</p></section>',
      '<span class="count" data-search-count aria-live="polite">Showing 0 of 0 tools</span>',
      "<!-- tool-catalog:start -->",
      '<section class="tool-group"><h2>x</h2></section>',
      "<!-- tool-catalog:end -->",
      "</div></main>",
    ].join("\n");
    const grouped = new Map<string, string[]>(EXPECTED_GROUPS.map((group) => [group.id, ["sample_tool"]]));
    expect(renderToolsPage(base, 1, grouped)).toContain("<!-- tool-catalog:start -->");
    expect(() => renderToolsPage(base.replace("<!-- tool-catalog:start -->", ""), 1, grouped)).toThrow(
      /tools\.html: <!-- tool-catalog:start --> marker not found/,
    );
    expect(() => renderToolsPage(base.replace("<!-- tool-catalog:end -->", ""), 1, grouped)).toThrow(
      /tools\.html: <!-- tool-catalog:end --> marker not found/,
    );
    expect(() =>
      renderToolsPage(
        base.replace("<!-- tool-catalog:start -->", "<!-- tool-catalog:start -->\n<!-- tool-catalog:start -->"),
        1,
        grouped,
      ),
    ).toThrow(/tools\.html: <!-- tool-catalog:start --> marker appears more than once/);
    expect(() =>
      renderToolsPage(
        base.replace(
          /<!-- tool-catalog:start -->[\s\S]*?<!-- tool-catalog:end -->/,
          "<!-- tool-catalog:end -->\n<!-- tool-catalog:start -->",
        ),
        1,
        grouped,
      ),
    ).toThrow(/tools\.html: <!-- tool-catalog:start --> marker must appear before <!-- tool-catalog:end -->/);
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

const SITE_JS = repoFile("website/assets/site.js");

function buildToolsDom(groups: { title: string; rows: string[] }[]): string {
  const groupHtml = groups
    .map((group) => {
      const rows = group.rows
        .map((name, index) => `<tr><td><code>${name}</code></td><td>${String(index + 1).padStart(2, "0")}</td></tr>`)
        .join("");
      return `<section class="tool-group"><h2>${group.title}</h2><table class="tool-table"><tbody>${rows}</tbody></table></section>`;
    })
    .join("");
  return `<header class="site-header"><button type="button" data-lang-toggle>EN / 中</button></header><input data-tool-search><span data-search-count></span>${groupHtml}`;
}

function runSiteScript(domHtml: string): void {
  document.body.innerHTML = domHtml;
  new Function(SITE_JS)();
}

function typeSearch(value: string): void {
  const search = document.querySelector<HTMLInputElement>("[data-tool-search]")!;
  search.value = value;
  search.dispatchEvent(new Event("input", { bubbles: true }));
}

const THREE_ROWS = [
  { title: "System & apps", rows: ["wifi_info", "nfc_demo"] },
  { title: "Network & web", rows: ["http_request"] },
];

describe("site.js tool search behavior", () => {
  beforeEach(() => {
    localStorage.clear();
    document.documentElement.lang = "en";
    document.body.innerHTML = "";
    if (typeof window.matchMedia !== "function") {
      Object.defineProperty(window, "matchMedia", {
        configurable: true,
        writable: true,
        value: () => ({ matches: false, addEventListener() {}, removeEventListener() {} }),
      });
    }
    delete (window as unknown as { IntersectionObserver?: unknown }).IntersectionObserver;
  });

  it("counts rendered rows instead of a hardcoded total", () => {
    runSiteScript(buildToolsDom(THREE_ROWS));
    const status = document.querySelector("[data-search-count]")!;
    expect(status.textContent).toBe("Showing 3 of 3 tools");
  });

  it("filters rows and groups by tool name", () => {
    runSiteScript(buildToolsDom(THREE_ROWS));
    const status = document.querySelector("[data-search-count]")!;
    typeSearch("nfc");
    expect(status.textContent).toBe("Showing 1 of 3 tools");
    const rows = [...document.querySelectorAll<HTMLTableRowElement>(".tool-table tr")];
    const groups = [...document.querySelectorAll<HTMLElement>(".tool-group")];
    expect(rows.map((row) => row.hidden)).toEqual([true, false, true]);
    expect(groups.map((group) => group.hidden)).toEqual([false, true]);
  });

  it("matches every row in a group when the group title matches", () => {
    runSiteScript(buildToolsDom(THREE_ROWS));
    const status = document.querySelector("[data-search-count]")!;
    typeSearch("system");
    expect(status.textContent).toBe("Showing 2 of 3 tools");
    const rows = [...document.querySelectorAll<HTMLTableRowElement>(".tool-table tr")];
    const groups = [...document.querySelectorAll<HTMLElement>(".tool-group")];
    expect(rows.map((row) => row.hidden)).toEqual([false, false, true]);
    expect(groups.map((group) => group.hidden)).toEqual([false, true]);
  });

  it("restores the full count when the search input is cleared", () => {
    runSiteScript(buildToolsDom(THREE_ROWS));
    const status = document.querySelector("[data-search-count]")!;
    typeSearch("nfc");
    expect(status.textContent).toBe("Showing 1 of 3 tools");
    typeSearch("");
    expect(status.textContent).toBe("Showing 3 of 3 tools");
    expect([...document.querySelectorAll<HTMLTableRowElement>(".tool-table tr")].map((row) => row.hidden)).toEqual([
      false,
      false,
      false,
    ]);
  });

  it("updates the count text when switching language, including filtered state", () => {
    runSiteScript(buildToolsDom(THREE_ROWS));
    const status = document.querySelector("[data-search-count]")!;
    const toggle = document.querySelector<HTMLButtonElement>("[data-lang-toggle]")!;
    toggle.click();
    expect(status.textContent).toBe("显示 3 / 3 个工具");
    typeSearch("nfc");
    expect(status.textContent).toBe("显示 1 / 3 个工具");
    toggle.click();
    expect(status.textContent).toBe("Showing 1 of 3 tools");
  });

  it("derives the count from a different number of rendered rows", () => {
    runSiteScript(
      buildToolsDom([
        { title: "System & apps", rows: ["a_tool", "b_tool", "c_tool"] },
        { title: "Network & web", rows: ["d_tool", "e_tool"] },
      ]),
    );
    const status = document.querySelector("[data-search-count]")!;
    expect(status.textContent).toBe("Showing 5 of 5 tools");
  });
});
