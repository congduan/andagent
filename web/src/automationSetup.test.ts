import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  AUTOMATION_RUNTIME_TOKENS,
  AUTOMATION_SETUP_NAMESPACE,
  applyAutomationParams,
  editablePlaceholders,
  encodeAutomationConfig,
  normalizeParamKey,
  parseAutomationConfig,
  runAutomationTemplateConfigLocal,
  sanitizeFilledParams,
  templatePlaceholders,
  trimWs,
  validateParamValue,
  validateParams,
} from "./automationSetup";
import { automationTemplates, findAutomationTemplate, type AutomationTemplate } from "./automationTemplates";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";
import { DEFAULT_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT_EN, execTool } from "./bridge";
import { setLanguageMode } from "./i18n";

const cjk = /[\u4e00-\u9fff]/;
const storageKey = (id: string) => `andagent.automation_templates.${id}`;

type ToolDef = {
  name: string;
  description: string;
  parameters: { type: string; properties: Record<string, unknown>; required?: string[] };
};

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
});

afterEach(() => {
  localStorage.removeItem("andagent.language");
});

describe("R119② automationSetup · placeholders & normalization", () => {
  it("4 个模板占位符集合与出现顺序与资产一致，new_photo_archive 为空", () => {
    const byId = new Map(automationTemplates("en").map((t) => [t.id, t]));
    expect(templatePlaceholders(byId.get("wifi_home_backup")!)).toEqual([
      "HOME_WIFI_SSID",
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "NAS_REMOTE_DIR",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
    ]);
    expect(templatePlaceholders(byId.get("charger_night_backup")!)).toEqual([
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "NAS_REMOTE_DIR",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
      "CRON_TASK_ID",
    ]);
    expect(templatePlaceholders(byId.get("new_photo_archive")!)).toEqual([]);
    expect(templatePlaceholders(byId.get("meeting_dnd")!)).toEqual([
      "WINDOW_START_YYYY_MM_DD_HH_MM",
      "WINDOW_END_YYYY_MM_DD_HH_MM",
    ]);
  });

  it("运行时占位符只含 CRON_TASK_ID，不可编辑", () => {
    expect(AUTOMATION_RUNTIME_TOKENS).toEqual(["CRON_TASK_ID"]);
    const charger = findAutomationTemplate("charger_night_backup", "en")!;
    expect(templatePlaceholders(charger)).toContain("CRON_TASK_ID");
    expect(editablePlaceholders(charger)).not.toContain("CRON_TASK_ID");
    const wifi = findAutomationTemplate("wifi_home_backup", "en")!;
    expect(editablePlaceholders(wifi)).toContain("HOME_WIFI_SSID");
    const photo = findAutomationTemplate("new_photo_archive", "en")!;
    expect(editablePlaceholders(photo)).toEqual([]);
    const meeting = findAutomationTemplate("meeting_dnd", "en")!;
    expect(editablePlaceholders(meeting)).toEqual([
      "WINDOW_START_YYYY_MM_DD_HH_MM",
      "WINDOW_END_YYYY_MM_DD_HH_MM",
    ]);
  });

  it("normalizeParamKey：trim、剥尖括号、转大写", () => {
    expect(normalizeParamKey("<home_wifi_ssid>")).toBe("HOME_WIFI_SSID");
    expect(normalizeParamKey("  <Home_Wifi_Ssid>  ")).toBe("HOME_WIFI_SSID");
    expect(normalizeParamKey(" nas_remote_dir ")).toBe("NAS_REMOTE_DIR");
    expect(normalizeParamKey("<bad-key>")).toBe("BAD-KEY");
    expect(normalizeParamKey("<")).toBe("<");
  });

  it("validateParamValue：空值、400/401 边界、逐个禁用字符", () => {
    expect(validateParamValue("")).toBeNull();
    expect(validateParamValue("   ")).toBeNull();
    expect(validateParamValue("a".repeat(400))).toBeNull();
    expect(validateParamValue(` ${"a".repeat(400)} `)).toBeNull();
    expect(validateParamValue("a".repeat(401))).toBe("too_long");
    expect(validateParamValue("a".repeat(401))).toBe("too_long");
    for (const ch of ["<", ">", "'", '"', "\\", "`", "$", "\n", "\t", "\r", "\u0001", "\u007f"]) {
      expect(validateParamValue(`a${ch}b`), `禁用字符 ${JSON.stringify(ch)}`).toBe("bad_chars");
    }
    expect(validateParamValue("My Wifi /volume1/backup 2026-11-01 08:00")).toBeNull();
  });

  it("validateParams：未知键、运行时键、格式错误、空值删除语义", () => {
    const wifi = findAutomationTemplate("wifi_home_backup", "en")!;
    const unknown = validateParams(wifi, { NOPE: "x" });
    expect(unknown.ok).toBe(false);
    expect(unknown.errors).toEqual([{ key: "NOPE", code: "unknown_key" }]);

    const charger = findAutomationTemplate("charger_night_backup", "en")!;
    const runtime = validateParams(charger, { CRON_TASK_ID: "123" });
    expect(runtime.ok).toBe(false);
    expect(runtime.errors).toEqual([{ key: "CRON_TASK_ID", code: "runtime_key" }]);

    const badKey = validateParams(wifi, { "bad-key": "x" });
    expect(badKey.ok).toBe(false);
    expect(badKey.errors).toEqual([{ key: "BAD-KEY", code: "bad_key_format" }]);

    const long = validateParams(wifi, { HOME_WIFI_SSID: "x".repeat(401) });
    expect(long.errors).toEqual([{ key: "HOME_WIFI_SSID", code: "too_long" }]);

    const chars = validateParams(wifi, { HOME_WIFI_SSID: "it's" });
    expect(chars.errors).toEqual([{ key: "HOME_WIFI_SSID", code: "bad_chars" }]);

    const ok = validateParams(wifi, {
      "<home_wifi_ssid>": "  HomeWifi  ",
      NAS_REMOTE_DIR: "   ",
    });
    expect(ok.ok).toBe(true);
    expect(ok.normalized).toEqual({ HOME_WIFI_SSID: "HomeWifi", NAS_REMOTE_DIR: "" });

    const mixed = validateParams(wifi, { HOME_WIFI_SSID: "ok", UNKNOWN_KEY: "x" });
    expect(mixed.ok).toBe(false);
    expect(mixed.normalized).toEqual({ HOME_WIFI_SSID: "ok" });
  });
});

describe("R119② automationSetup · config codec & apply", () => {
  it("parseAutomationConfig 宽容默认值与损坏 JSON", () => {
    expect(parseAutomationConfig(null)).toEqual({ enabled: false, params: {}, updatedAt: 0 });
    expect(parseAutomationConfig(undefined)).toEqual({ enabled: false, params: {}, updatedAt: 0 });
    expect(parseAutomationConfig("")).toEqual({ enabled: false, params: {}, updatedAt: 0 });
    expect(parseAutomationConfig("{not json")).toEqual({ enabled: false, params: {}, updatedAt: 0 });
    expect(parseAutomationConfig("[]")).toEqual({ enabled: false, params: {}, updatedAt: 0 });
    expect(parseAutomationConfig('"str"')).toEqual({ enabled: false, params: {}, updatedAt: 0 });
    expect(parseAutomationConfig('{"enabled":"yes","params":{"A":1,"B":"ok"},"updatedAt":-5}')).toEqual({
      enabled: false,
      params: { B: "ok" },
      updatedAt: 0,
    });
    const cfg = { enabled: true, params: { HOME_WIFI_SSID: "HomeWifi" }, updatedAt: 1234 };
    expect(parseAutomationConfig(encodeAutomationConfig(cfg))).toEqual(cfg);
    expect(JSON.parse(encodeAutomationConfig(cfg))).toEqual({
      enabled: true,
      params: { HOME_WIFI_SSID: "HomeWifi" },
      updatedAt: 1234,
    });
  });

  it("applyAutomationParams：替换 args JSON、notes 不动、pending/missing/runtime 正确", () => {
    const wifi = findAutomationTemplate("wifi_home_backup", "en")!;
    const originalArgs = wifi.steps.map((s) => s.args);
    const applied = applyAutomationParams(wifi, {
      HOME_WIFI_SSID: "HomeWifi",
      NAS_REMOTE_DIR: "/volume1/backup",
    });
    expect(applied.error).toBeUndefined();
    expect(applied.missing).toEqual([
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
    ]);
    expect(applied.runtime).toEqual([]);
    expect(applied.steps).toHaveLength(wifi.steps.length);
    const first = applied.steps[0];
    expect(first.tool).toBe("sys_triggers_on");
    expect(JSON.parse(first.args)).toEqual({ wifi_ssid: "HomeWifi" });
    expect(first.pending).toEqual([]);
    const scriptStep = applied.steps.find((s) => s.tool === "script_save")!;
    expect(scriptStep.args).toContain("/volume1/backup");
    expect(scriptStep.args).not.toContain("<NAS_REMOTE_DIR>");
    expect(scriptStep.args).toContain("<LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH>");
    expect(scriptStep.pending).toEqual([
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "SSH_SESSION_NICKNAME",
    ]);
    const connectStep = applied.steps.find((s) => s.tool === "ssh_connect")!;
    expect(JSON.parse(connectStep.args)).toEqual({
      credential: "<SSH_CREDENTIAL_NICKNAME>",
      nickname: "<SSH_SESSION_NICKNAME>",
    });
    expect(connectStep.pending).toEqual(["SSH_CREDENTIAL_NICKNAME", "SSH_SESSION_NICKNAME"]);
    // notes 未被替换/改动，原始模板 args 未被 mutate
    expect(wifi.steps[0].note).toContain("<HOME_WIFI_SSID>");
    expect(wifi.steps.map((s) => s.args)).toEqual(originalArgs);
  });

  it("applyAutomationParams：无参数模板 args 字节级不变；运行时占位符保留并进 pending", () => {
    const photo = findAutomationTemplate("new_photo_archive", "en")!;
    const photoApplied = applyAutomationParams(photo, {});
    expect(photoApplied.error).toBeUndefined();
    expect(photoApplied.missing).toEqual([]);
    expect(photoApplied.runtime).toEqual([]);
    expect(photoApplied.steps.map((s) => s.args)).toEqual(photo.steps.map((s) => s.args));
    expect(photoApplied.steps.every((s) => s.pending.length === 0)).toBe(true);

    const charger = findAutomationTemplate("charger_night_backup", "en")!;
    const chargerApplied = applyAutomationParams(charger, {});
    expect(chargerApplied.runtime).toEqual(["CRON_TASK_ID"]);
    const runNow = chargerApplied.steps.find((s) => s.tool === "cron_run_now")!;
    expect(JSON.parse(runNow.args)).toEqual({ id: "<CRON_TASK_ID>" });
    expect(runNow.pending).toEqual(["CRON_TASK_ID"]);
  });

  it("applyAutomationParams：替换后 JSON 非法时返回 error", () => {
    const bad: AutomationTemplate = {
      id: "bad",
      title: "bad",
      summary: "",
      trigger: { type: "sys_event", detail: "" },
      steps: [{ tool: "x", args: '{"x":<HOME_WIFI_SSID>}', note: "" }],
      tools: ["x"],
      requires: { permissions: [], notes: "" },
      runtime: "semi_auto",
      boundary: "",
    };
    const res = applyAutomationParams(bad, { HOME_WIFI_SSID: "abc" });
    expect(res.error).toBeTruthy();
  });
});

describe("R119② automationSetup · local tool mirror", () => {
  it("list 初始全 disabled、filled=0，note 含诚实边界", () => {
    const res = runAutomationTemplateConfigLocal({ action: "list" }, { lang: "zh" });
    expect(res.ok).toBe(true);
    const obj = JSON.parse(res.result) as {
      count: number;
      templates: Array<{
        id: string;
        enabled: boolean;
        filled: number;
        editable: number;
        missing: string[];
        params: Record<string, string>;
        updatedAt: number;
      }>;
      note: string;
    };
    expect(obj.count).toBe(4);
    expect(obj.templates.map((t) => t.id)).toEqual([
      "wifi_home_backup",
      "charger_night_backup",
      "new_photo_archive",
      "meeting_dnd",
    ]);
    for (const t of obj.templates) {
      expect(t.enabled).toBe(false);
      expect(t.filled).toBe(0);
      expect(t.params).toEqual({});
      expect(t.updatedAt).toBe(0);
    }
    expect(obj.templates[0].editable).toBe(5);
    expect(obj.templates[0].missing).toEqual([
      "HOME_WIFI_SSID",
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "NAS_REMOTE_DIR",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
    ]);
    expect(obj.templates[2].editable).toBe(0);
    expect(obj.templates[2].missing).toEqual([]);
    expect(obj.note).toContain("不会自动执行");
    expect(obj.note).toContain("automation_templates");

    const en = runAutomationTemplateConfigLocal({ action: "list", lang: "en" });
    expect(cjk.test(en.result)).toBe(false);
    expect(en.result).toContain("never executes templates automatically");
  });

  it("set 合法参数写 localStorage，get 返回一致，支持部分合并与空值删除", () => {
    const now1 = () => 111;
    const set1 = runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: " WiFi_Home_Backup ",
        params_json: JSON.stringify({ "<home_wifi_ssid>": " HomeWifi ", NAS_REMOTE_DIR: "/volume1/backup" }),
        lang: "en",
      },
      { now: now1 },
    );
    expect(set1.ok).toBe(true);
    const saved = JSON.parse(set1.result) as {
      id: string;
      enabled: boolean;
      params: Record<string, string>;
      updatedAt: number;
      status: string;
      fields: Array<{ key: string; runtime: boolean; filled: boolean; value: string }>;
      missing: string[];
      pending: string[];
      note: string;
    };
    expect(saved.id).toBe("wifi_home_backup");
    expect(saved.enabled).toBe(false);
    expect(saved.status).toBe("saved");
    expect(saved.params).toEqual({ HOME_WIFI_SSID: "HomeWifi", NAS_REMOTE_DIR: "/volume1/backup" });
    expect(saved.updatedAt).toBe(111);
    expect(saved.missing).toEqual([
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
    ]);
    expect(saved.pending).toEqual([
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
    ]);
    expect(saved.fields.find((f) => f.key === "HOME_WIFI_SSID")).toEqual({
      key: "HOME_WIFI_SSID",
      runtime: false,
      filled: true,
      value: "HomeWifi",
    });

    const stored = JSON.parse(localStorage.getItem(storageKey("wifi_home_backup"))!);
    expect(stored).toEqual({
      enabled: false,
      params: { HOME_WIFI_SSID: "HomeWifi", NAS_REMOTE_DIR: "/volume1/backup" },
      updatedAt: 111,
    });

    // 部分合并 + 空值删除
    const set2 = runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: "wifi_home_backup",
        params_json: JSON.stringify({ NAS_REMOTE_DIR: "  ", HOME_WIFI_SSID: "NewWifi" }),
        enabled: true,
        lang: "en",
      },
      { now: () => 222 },
    );
    expect(set2.ok).toBe(true);
    const obj2 = JSON.parse(set2.result) as {
      enabled: boolean;
      params: Record<string, string>;
      updatedAt: number;
      status: string;
    };
    expect(obj2.enabled).toBe(true);
    expect(obj2.params).toEqual({ HOME_WIFI_SSID: "NewWifi" });
    expect(obj2.updatedAt).toBe(222);
    expect(obj2.status).toBe("saved");

    const got = runAutomationTemplateConfigLocal({ action: "get", id: "wifi_home_backup", lang: "en" });
    expect(got.ok).toBe(true);
    expect(JSON.parse(got.result)).toMatchObject({
      id: "wifi_home_backup",
      enabled: true,
      params: { HOME_WIFI_SSID: "NewWifi" },
      updatedAt: 222,
    });
  });

  it("get 对 charger 列出运行时字段 runtime=true/filled=false/value=\"\"", () => {
    const res = runAutomationTemplateConfigLocal({ action: "get", id: "charger_night_backup", lang: "en" });
    expect(res.ok).toBe(true);
    const obj = JSON.parse(res.result) as {
      fields: Array<{ key: string; runtime: boolean; filled: boolean; value: string }>;
      pending: string[];
      missing: string[];
      note: string;
    };
    const cron = obj.fields.find((f) => f.key === "CRON_TASK_ID")!;
    expect(cron).toEqual({ key: "CRON_TASK_ID", runtime: true, filled: false, value: "" });
    expect(obj.fields.filter((f) => f.runtime).map((f) => f.key)).toEqual(["CRON_TASK_ID"]);
    expect(obj.missing).not.toContain("CRON_TASK_ID");
    expect(obj.pending).toContain("CRON_TASK_ID");
    expect(obj.note).toContain("never executes templates automatically");
  });

  it("set 非法键整批拒绝且无部分写入（原子）", () => {
    runAutomationTemplateConfigLocal(
      { action: "set", id: "wifi_home_backup", params_json: JSON.stringify({ HOME_WIFI_SSID: "Old" }), lang: "en" },
      { now: () => 1 },
    );
    const before = localStorage.getItem(storageKey("wifi_home_backup"));
    const cases: Array<{ args: Record<string, unknown>; expect: string }> = [
      {
        args: { params_json: JSON.stringify({ HOME_WIFI_SSID: "New", NOPE: "x" }) },
        expect: "unknown parameter key NOPE",
      },
      {
        args: { params_json: JSON.stringify({ CRON_TASK_ID: "123" }) },
        expect: "runtime placeholder",
      },
      {
        args: { params_json: JSON.stringify({ HOME_WIFI_SSID: "x".repeat(401) }) },
        expect: "too long",
      },
      {
        args: { params_json: JSON.stringify({ HOME_WIFI_SSID: "it's" }) },
        expect: "forbidden characters",
      },
      {
        args: { params_json: JSON.stringify({ HOME_WIFI_SSID: "ok", "bad-key": "x" }) },
        expect: "invalid parameter key format",
      },
    ];
    for (const c of cases) {
      const res = runAutomationTemplateConfigLocal(
        { action: "set", id: "wifi_home_backup", ...c.args, lang: "en" },
        { now: () => 2 },
      );
      expect(res.ok).toBe(false);
      expect(res.result.startsWith("ERROR:")).toBe(true);
      expect(res.result).toContain(c.expect);
      expect(cjk.test(res.result)).toBe(false);
      expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBe(before);
    }
  });

  it("enable/disable 切换并持久化，updatedAt 使用注入时钟", () => {
    const en = runAutomationTemplateConfigLocal(
      { action: "enable", id: "meeting_dnd", lang: "en" },
      { now: () => 555 },
    );
    expect(en.ok).toBe(true);
    const enObj = JSON.parse(en.result) as { enabled: boolean; updatedAt: number; status: string };
    expect(enObj.enabled).toBe(true);
    expect(enObj.updatedAt).toBe(555);
    expect(enObj.status).toBe("enabled");
    const stored = JSON.parse(localStorage.getItem(storageKey("meeting_dnd"))!);
    expect(stored.enabled).toBe(true);
    expect(stored.updatedAt).toBe(555);

    const dis = runAutomationTemplateConfigLocal(
      { action: "disable", id: "meeting_dnd", lang: "en" },
      { now: () => 666 },
    );
    const disObj = JSON.parse(dis.result) as { enabled: boolean; updatedAt: number; status: string };
    expect(disObj.enabled).toBe(false);
    expect(disObj.updatedAt).toBe(666);
    expect(disObj.status).toBe("disabled");
  });

  it("preview 反映参数替换、missing、runtime、pending 且不写 KV", () => {
    runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: "wifi_home_backup",
        params_json: JSON.stringify({ HOME_WIFI_SSID: "HomeWifi", NAS_REMOTE_DIR: "/volume1/backup" }),
        lang: "en",
      },
      { now: () => 10 },
    );
    const before = localStorage.getItem(storageKey("wifi_home_backup"));
    const res = runAutomationTemplateConfigLocal({ action: "preview", id: "wifi_home_backup", lang: "en" });
    expect(res.ok).toBe(true);
    const obj = JSON.parse(res.result) as {
      id: string;
      title: string;
      enabled: boolean;
      missing: string[];
      runtime: string[];
      steps: Array<{ tool: string; args: string; pending: string[] }>;
      note: string;
    };
    expect(obj.id).toBe("wifi_home_backup");
    expect(obj.title).toBe("Home Wi-Fi auto backup to NAS");
    expect(obj.enabled).toBe(false);
    expect(obj.missing).toEqual([
      "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
      "SSH_SESSION_NICKNAME",
      "SSH_CREDENTIAL_NICKNAME",
    ]);
    expect(obj.runtime).toEqual([]);
    expect(obj.steps[0].tool).toBe("sys_triggers_on");
    expect(JSON.parse(obj.steps[0].args)).toEqual({ wifi_ssid: "HomeWifi" });
    expect(obj.steps[0].pending).toEqual([]);
    expect(obj.note).toContain("automation_templates");
    expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBe(before);

    const charger = JSON.parse(
      runAutomationTemplateConfigLocal({ action: "preview", id: "charger_night_backup", lang: "en" }).result,
    ) as { runtime: string[]; steps: Array<{ tool: string; pending: string[] }> };
    expect(charger.runtime).toEqual(["CRON_TASK_ID"]);
    expect(charger.steps.find((s) => s.tool === "cron_run_now")!.pending).toEqual(["CRON_TASK_ID"]);
  });

  it("未知 id / 缺少 id / 未知 action / params_json 非法：中英 ERROR 文案", () => {
    const unknownEn = runAutomationTemplateConfigLocal({ action: "get", id: "nope", lang: "en" });
    expect(unknownEn.ok).toBe(false);
    expect(unknownEn.result.startsWith("ERROR:")).toBe(true);
    expect(unknownEn.result).toContain("unknown template id=nope");
    for (const id of ["wifi_home_backup", "charger_night_backup", "new_photo_archive", "meeting_dnd"]) {
      expect(unknownEn.result).toContain(id);
    }
    expect(cjk.test(unknownEn.result)).toBe(false);

    const unknownZh = runAutomationTemplateConfigLocal({ action: "get", id: "nope", lang: "zh" });
    expect(unknownZh.result).toContain("未知模板 id=nope");

    const missingEn = runAutomationTemplateConfigLocal({ action: "get", lang: "en" });
    expect(missingEn.ok).toBe(false);
    expect(missingEn.result).toContain("requires id");
    expect(cjk.test(missingEn.result)).toBe(false);

    const badActionEn = runAutomationTemplateConfigLocal({ action: "remove", lang: "en" });
    expect(badActionEn.ok).toBe(false);
    expect(badActionEn.result).toContain("must be list/get/set/enable/disable/preview");
    expect(cjk.test(badActionEn.result)).toBe(false);

    const badActionZh = runAutomationTemplateConfigLocal({ action: "remove", lang: "zh" });
    expect(badActionZh.result).toContain("只能为 list/get/set/enable/disable/preview");

    for (const bad of ["{not json", "[]", '"str"', '{"HOME_WIFI_SSID":123}', '{"HOME_WIFI_SSID":true}']) {
      const res = runAutomationTemplateConfigLocal(
        { action: "set", id: "wifi_home_backup", params_json: bad, lang: "en" },
      );
      expect(res.ok, bad).toBe(false);
      expect(res.result.startsWith("ERROR:")).toBe(true);
      expect(cjk.test(res.result)).toBe(false);
    }
    const nonStringEn = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: '{"HOME_WIFI_SSID":123}',
      lang: "en",
    });
    expect(nonStringEn.result).toContain("must be strings");
    expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBeNull();
  });

  it("损坏 localStorage 宽容回落默认值，后续 set 可覆盖修复", () => {
    localStorage.setItem(storageKey("wifi_home_backup"), "{broken");
    const got = runAutomationTemplateConfigLocal({ action: "get", id: "wifi_home_backup", lang: "en" });
    expect(got.ok).toBe(true);
    const obj = JSON.parse(got.result) as { enabled: boolean; params: Record<string, string>; updatedAt: number };
    expect(obj.enabled).toBe(false);
    expect(obj.params).toEqual({});
    expect(obj.updatedAt).toBe(0);

    const list = JSON.parse(
      runAutomationTemplateConfigLocal({ action: "list", lang: "en" }).result,
    ) as { templates: Array<{ id: string; enabled: boolean; filled: number }> };
    const wifi = list.templates.find((t) => t.id === "wifi_home_backup")!;
    expect(wifi.enabled).toBe(false);
    expect(wifi.filled).toBe(0);

    const fixed = runAutomationTemplateConfigLocal(
      { action: "set", id: "wifi_home_backup", params_json: JSON.stringify({ HOME_WIFI_SSID: "Ok" }), lang: "en" },
      { now: () => 7 },
    );
    expect(fixed.ok).toBe(true);
    expect(JSON.parse(localStorage.getItem(storageKey("wifi_home_backup"))!).params).toEqual({
      HOME_WIFI_SSID: "Ok",
    });
  });

  it("execTool 本地拦截 automation_template_config（无 bridge 也持久化到 localStorage）", async () => {
    const res = await execTool("automation_template_config", {
      action: "set",
      id: "meeting_dnd",
      params_json: JSON.stringify({ WINDOW_START_YYYY_MM_DD_HH_MM: "2026-11-01 08:00" }),
    });
    expect(res.ok).toBe(true);
    expect(JSON.parse(localStorage.getItem(storageKey("meeting_dnd"))!).params).toEqual({
      WINDOW_START_YYYY_MM_DD_HH_MM: "2026-11-01 08:00",
    });
    const got = await execTool("automation_template_config", { action: "get", id: "meeting_dnd" });
    expect(got.ok).toBe(true);
    expect(JSON.parse(got.result).params.WINDOW_START_YYYY_MM_DD_HH_MM).toBe("2026-11-01 08:00");
    expect(AUTOMATION_SETUP_NAMESPACE).toBe("automation_templates");
  });

  it("默认语言跟随 currentLanguage，切换后即时生效", () => {
    setLanguageMode("zh");
    const zh = runAutomationTemplateConfigLocal({ action: "get", id: "nope" });
    expect(zh.result).toContain("未知模板");
    setLanguageMode("en");
    const en = runAutomationTemplateConfigLocal({ action: "get", id: "nope" });
    expect(en.result).toContain("unknown template");
    expect(cjk.test(en.result)).toBe(false);
  });
});

describe("R119② automationSetup · registration & prompts", () => {
  it("EXTRA_TOOL_DEFS 含 automation_template_config 且参数名齐全", () => {
    const tool = EXTRA_TOOL_DEFS.find((t) => t.name === "automation_template_config") as ToolDef | undefined;
    expect(tool).toBeDefined();
    expect(tool!.parameters.type).toBe("object");
    expect(Object.keys(tool!.parameters.properties).sort()).toEqual([
      "action",
      "enabled",
      "id",
      "lang",
      "params_json",
    ]);
    expect(tool!.parameters.required ?? []).toEqual([]);
    expect(tool!.description).toContain("automation_templates");
    expect(tool!.description).toContain("不会自动执行");
    expect(tool!.description).toContain("CRON_TASK_ID");
  });

  it("TOOL_META 有对应条目且非 destructive", () => {
    const meta = TOOL_META.automation_template_config;
    expect(meta).toBeDefined();
    expect(meta.label).toBeTruthy();
    expect(meta.labelEn).toBeTruthy();
    expect(meta.icon).toBe("sparkles");
    expect(meta.destructive).toBe(false);
    expect(TOOL_DESTRUCTIVE.has("automation_template_config")).toBe(false);
  });

  it("中英系统提示词包含 automation_template_config 与 a2ui 表单引导", () => {
    for (const prompt of [DEFAULT_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT_EN]) {
      expect(prompt).toContain("automation_template_config");
      expect(prompt).toContain("a2ui");
      expect(prompt).toContain("HOME_WIFI_SSID");
      expect(prompt).toContain("params_json");
      expect(prompt).toContain("preview");
    }
    expect(DEFAULT_SYSTEM_PROMPT).toContain("不会自动执行模板");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("never executes templates automatically");
  });
});

describe("R119② 必修修复 · proto / stored invalid / storage failure / trimWs", () => {
  it("params_json 含 __proto__ 整批拒绝且存储不变", () => {
    runAutomationTemplateConfigLocal(
      { action: "set", id: "wifi_home_backup", params_json: JSON.stringify({ HOME_WIFI_SSID: "Old" }), lang: "en" },
      { now: () => 1 },
    );
    const before = localStorage.getItem(storageKey("wifi_home_backup"));
    const res = runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: "wifi_home_backup",
        params_json: '{"HOME_WIFI_SSID":"New","__proto__":"x"}',
        lang: "en",
      },
      { now: () => 2 },
    );
    expect(res.ok).toBe(false);
    expect(res.result.startsWith("ERROR:")).toBe(true);
    expect(res.result).toContain("invalid parameter key format");
    expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBe(before);
  });

  it("parseAutomationConfig 忽略 __proto__/constructor/prototype 且不污染原型", () => {
    const cfg = parseAutomationConfig(
      '{"enabled":true,"params":{"__proto__":"x","constructor":"y","prototype":"z","HOME_WIFI_SSID":"ok"},"updatedAt":5}',
    );
    expect(cfg.params).toEqual({ HOME_WIFI_SSID: "ok" });
    expect(Object.prototype.hasOwnProperty.call(cfg.params, "__proto__")).toBe(false);
    expect(({} as Record<string, unknown>).x).toBeUndefined();
    expect(({} as Record<string, unknown>).y).toBeUndefined();
  });

  it("绕过 set 直接写 KV 的非法值：preview 报错，get/list 进 invalidParams/missing，set 可修复", () => {
    const raw = JSON.stringify({
      enabled: false,
      params: { NAS_REMOTE_DIR: "/bad'dir" },
      updatedAt: 1,
    });
    localStorage.setItem(storageKey("wifi_home_backup"), raw);

    const previewEn = runAutomationTemplateConfigLocal({ action: "preview", id: "wifi_home_backup", lang: "en" });
    expect(previewEn.ok).toBe(false);
    expect(previewEn.result.startsWith("ERROR:")).toBe(true);
    expect(previewEn.result).toContain(
      "stored value for <NAS_REMOTE_DIR> is invalid (bad_chars); please re-save it",
    );
    expect(cjk.test(previewEn.result)).toBe(false);
    const previewZh = runAutomationTemplateConfigLocal({ action: "preview", id: "wifi_home_backup", lang: "zh" });
    expect(previewZh.result).toContain("参数 <NAS_REMOTE_DIR> 的已保存值非法（bad_chars），请重新保存该参数");

    const got = JSON.parse(
      runAutomationTemplateConfigLocal({ action: "get", id: "wifi_home_backup", lang: "en" }).result,
    ) as {
      params: Record<string, string>;
      missing: string[];
      invalidParams: Array<{ key: string; code: string }>;
    };
    expect(got.params).not.toHaveProperty("NAS_REMOTE_DIR");
    expect(got.missing).toContain("NAS_REMOTE_DIR");
    expect(got.invalidParams).toEqual([{ key: "NAS_REMOTE_DIR", code: "bad_chars" }]);

    const list = JSON.parse(
      runAutomationTemplateConfigLocal({ action: "list", lang: "en" }).result,
    ) as {
      templates: Array<{
        id: string;
        filled: number;
        missing: string[];
        params: Record<string, string>;
        invalidParams: Array<{ key: string; code: string }>;
      }>;
    };
    const wifi = list.templates.find((t) => t.id === "wifi_home_backup")!;
    expect(wifi.filled).toBe(0);
    expect(wifi.params).not.toHaveProperty("NAS_REMOTE_DIR");
    expect(wifi.missing).toContain("NAS_REMOTE_DIR");
    expect(wifi.invalidParams).toEqual([{ key: "NAS_REMOTE_DIR", code: "bad_chars" }]);

    const repaired = runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: "wifi_home_backup",
        params_json: JSON.stringify({ NAS_REMOTE_DIR: "/volume1/backup" }),
        lang: "en",
      },
      { now: () => 2 },
    );
    expect(repaired.ok).toBe(true);
    const repairedObj = JSON.parse(repaired.result) as {
      params: Record<string, string>;
      invalidParams: unknown[];
    };
    expect(repairedObj.params).toEqual({ NAS_REMOTE_DIR: "/volume1/backup" });
    expect(repairedObj.invalidParams).toEqual([]);

    localStorage.setItem(storageKey("wifi_home_backup"), raw);
    const deleted = runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: "wifi_home_backup",
        params_json: JSON.stringify({ NAS_REMOTE_DIR: "" }),
        lang: "en",
      },
      { now: () => 3 },
    );
    expect(deleted.ok).toBe(true);
    const deletedObj = JSON.parse(deleted.result) as {
      params: Record<string, string>;
      invalidParams: unknown[];
    };
    expect(deletedObj.params).not.toHaveProperty("NAS_REMOTE_DIR");
    expect(deletedObj.invalidParams).toEqual([]);
  });

  it("sanitizeFilledParams 过滤非法旧值并保留合法值", () => {
    const wifi = findAutomationTemplate("wifi_home_backup", "en")!;
    const res = sanitizeFilledParams(wifi, {
      HOME_WIFI_SSID: " HomeWifi ",
      NAS_REMOTE_DIR: "/bad'dir",
      SSH_SESSION_NICKNAME: "   ",
    });
    expect(res.filled).toEqual({ HOME_WIFI_SSID: "HomeWifi" });
    expect(res.invalid).toEqual([{ key: "NAS_REMOTE_DIR", code: "bad_chars" }]);
  });

  it("localStorage 写入失败时 set/enable/disable 返回 ERROR 且不改旧配置", () => {
    runAutomationTemplateConfigLocal(
      { action: "set", id: "wifi_home_backup", params_json: JSON.stringify({ HOME_WIFI_SSID: "Old" }), lang: "en" },
      { now: () => 1 },
    );
    const before = localStorage.getItem(storageKey("wifi_home_backup"));
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota exceeded");
    });
    try {
      const setRes = runAutomationTemplateConfigLocal(
        { action: "set", id: "wifi_home_backup", params_json: JSON.stringify({ HOME_WIFI_SSID: "New" }), lang: "en" },
        { now: () => 2 },
      );
      expect(setRes.ok).toBe(false);
      expect(setRes.result).toBe("ERROR: local storage unavailable, config was not saved");

      const enableEn = runAutomationTemplateConfigLocal(
        { action: "enable", id: "wifi_home_backup", lang: "en" },
        { now: () => 3 },
      );
      expect(enableEn.ok).toBe(false);
      expect(enableEn.result).toBe("ERROR: local storage unavailable, config was not saved");

      const disableZh = runAutomationTemplateConfigLocal(
        { action: "disable", id: "wifi_home_backup", lang: "zh" },
        { now: () => 4 },
      );
      expect(disableZh.ok).toBe(false);
      expect(disableZh.result).toBe("ERROR: 本地存储不可用，配置未保存");
    } finally {
      spy.mockRestore();
    }
    expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBe(before);
    const got = JSON.parse(
      runAutomationTemplateConfigLocal({ action: "get", id: "wifi_home_backup", lang: "en" }).result,
    ) as { enabled: boolean; params: Record<string, string> };
    expect(got.enabled).toBe(false);
    expect(got.params).toEqual({ HOME_WIFI_SSID: "Old" });
  });

  it("trimWs 字符集与双端一致：裁剪全角/不换行空格，不裁剪 BOM", () => {
    expect(trimWs("\uFEFFHome")).toBe("\uFEFFHome");
    expect(trimWs("\u3000Home\u3000")).toBe("Home");
    expect(trimWs("\u00A0Home\u00A0")).toBe("Home");
    expect(trimWs("\uFEFF")).toBe("\uFEFF");
    expect(normalizeParamKey("\u3000home_wifi_ssid\u3000")).toBe("HOME_WIFI_SSID");
    const bad = validateParams(findAutomationTemplate("wifi_home_backup", "en")!, {
      "\uFEFFHOME_WIFI_SSID": "x",
    });
    expect(bad.ok).toBe(false);
    expect(bad.errors[0].code).toBe("bad_key_format");
  });

  it("仅 BOM 的值视为非空并可保存", () => {
    const res = runAutomationTemplateConfigLocal(
      {
        action: "set",
        id: "wifi_home_backup",
        params_json: JSON.stringify({ HOME_WIFI_SSID: "\uFEFF" }),
        lang: "en",
      },
      { now: () => 9 },
    );
    expect(res.ok).toBe(true);
    const obj = JSON.parse(res.result) as { params: Record<string, string> };
    expect(obj.params.HOME_WIFI_SSID).toBe("\uFEFF");
    const got = JSON.parse(
      runAutomationTemplateConfigLocal({ action: "get", id: "wifi_home_backup", lang: "en" }).result,
    ) as { params: Record<string, string>; missing: string[] };
    expect(got.params.HOME_WIFI_SSID).toBe("\uFEFF");
    expect(got.missing).not.toContain("HOME_WIFI_SSID");
  });

  it("仅 U+001C 的 params_json 不当缺省（与 Kotlin 一致报错且不写入）", () => {
    const res = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: "\u001C",
      lang: "en",
    });
    expect(res.ok).toBe(false);
    expect(res.result.startsWith("ERROR:")).toBe(true);
    expect(res.result).toContain("params_json");
    expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBeNull();
  });

  it("action/id 用显式 trimWs：U+0085 包裹可识别，U+001C 不裁剪", () => {
    const ok = runAutomationTemplateConfigLocal({ action: "\u0085LIST\u0085", lang: "en" });
    expect(ok.ok).toBe(true);
    expect(ok.result).toContain("wifi_home_backup");
    const bad = runAutomationTemplateConfigLocal({ action: "\u001Clist\u001C", lang: "en" });
    expect(bad.ok).toBe(false);
    expect(bad.result.startsWith("ERROR:")).toBe(true);
    const got = runAutomationTemplateConfigLocal({
      action: "get",
      id: "\u0085wifi_home_backup\u0085",
      lang: "en",
    });
    expect(got.ok).toBe(true);
    expect(got.result).toContain('"id":"wifi_home_backup"');
  });

  it("params_json 非字符串值（数字/布尔/数组/对象）与 Kotlin 一致整批拒绝且不写入；null 视为缺省", () => {
    const seeded = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: JSON.stringify({ HOME_WIFI_SSID: "Old" }),
      enabled: true,
      lang: "en",
    });
    expect(seeded.ok).toBe(true);
    const before = localStorage.getItem(storageKey("wifi_home_backup"));
    for (const bad of [123, true, ["HOME_WIFI_SSID"], { HOME_WIFI_SSID: "New" }] as unknown[]) {
      const res = runAutomationTemplateConfigLocal({
        action: "set",
        id: "wifi_home_backup",
        params_json: bad,
        enabled: false,
        lang: "en",
      } as unknown);
      expect(res.ok, String(bad)).toBe(false);
      expect(res.result.startsWith("ERROR:")).toBe(true);
      expect(res.result).toContain("params_json must be a JSON object string");
      expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBe(before);
    }
    const nullRes = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: null as unknown,
      enabled: true,
      lang: "en",
    });
    expect(nullRes.ok).toBe(true);
    const obj = JSON.parse(nullRes.result) as { enabled: boolean; params: Record<string, string> };
    expect(obj.enabled).toBe(true);
    expect(obj.params).toEqual({ HOME_WIFI_SSID: "Old" });
  });

  it("params_json 未加引号键被拒绝（与 Kotlin parseStrictJsonObject 同口径）", () => {
    const res = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: '{HOME_WIFI_SSID:"x"}',
      lang: "en",
    });
    expect(res.ok).toBe(false);
    expect(res.result).toContain("params_json must be a JSON object string");
    expect(localStorage.getItem(storageKey("wifi_home_backup"))).toBeNull();
  });

  it("enabled 语义与 Kotlin 一致：字符串 TRUE 生效，数字 1 忽略保留旧值", () => {
    const strTrue = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: JSON.stringify({ HOME_WIFI_SSID: "A" }),
      enabled: " TRUE ",
      lang: "en",
    });
    expect(strTrue.ok).toBe(true);
    expect((JSON.parse(strTrue.result) as { enabled: boolean }).enabled).toBe(true);

    const numIgnored = runAutomationTemplateConfigLocal({
      action: "set",
      id: "wifi_home_backup",
      params_json: JSON.stringify({ HOME_WIFI_SSID: "B" }),
      enabled: 1,
      lang: "en",
    });
    expect(numIgnored.ok).toBe(true);
    const saved = JSON.parse(numIgnored.result) as { enabled: boolean; params: Record<string, string> };
    expect(saved.enabled).toBe(true);
    expect(saved.params.HOME_WIFI_SSID).toBe("B");
  });

  it("enabled 取值表：非 boolean/字符串保留旧值，false 字符串/布尔关闭", () => {
    const setEnabled = (value: unknown): boolean => {
      const args: Record<string, unknown> = {
        action: "set",
        id: "wifi_home_backup",
        params_json: JSON.stringify({ HOME_WIFI_SSID: "A" }),
        lang: "en",
      };
      if (value !== undefined) args.enabled = value;
      const res = runAutomationTemplateConfigLocal(args);
      expect(res.ok).toBe(true);
      return (JSON.parse(res.result) as { enabled: boolean }).enabled;
    };
    // 旧值 false 时数字 1 不得被误转 true
    expect(setEnabled(1)).toBe(false);
    // 字符串 " FALSE "（trim 后）明确为 false
    expect(setEnabled(" FALSE ")).toBe(false);
    // 字符串 "1" 为 true
    expect(setEnabled("1")).toBe(true);
    // 空白字符串 / 数组 / 数字 / null 一律缺省，保留旧值 true
    expect(setEnabled("   ")).toBe(true);
    expect(setEnabled(["x"])).toBe(true);
    expect(setEnabled(0)).toBe(true);
    expect(setEnabled(null)).toBe(true);
    // 布尔 false 明确关
    expect(setEnabled(false)).toBe(false);
  });
});
