import { afterEach, beforeEach, describe, expect, it } from "vitest";
import templatesJson from "../../app/src/main/assets/automation/templates.json";
import {
  AUTOMATION_TEMPLATE_IDS,
  automationTemplateDetailJson,
  automationTemplateListJson,
  automationTemplates,
  findAutomationTemplate,
  runAutomationTemplates,
} from "./automationTemplates";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";
import { BUILTIN_TOOL_NAMES, buildSystemPrompt } from "./agent";
import { DEFAULT_SETTINGS, DEFAULT_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT_EN, execTool } from "./bridge";

type ToolDef = {
  name: string;
  description: string;
  parameters: { type: string; properties: Record<string, unknown>; required?: string[] };
};

const expectedIds = [
  "wifi_home_backup",
  "charger_night_backup",
  "new_photo_archive",
  "meeting_dnd",
];
const cjk = /[\u4e00-\u9fff]/;

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
});

afterEach(() => {
  localStorage.removeItem("andagent.language");
});

describe("R119① automation_templates · asset & localized views", () => {
  it("AUTOMATION_TEMPLATE_IDS 4 项且与 asset 一致，顺序固定无重复", () => {
    const assetIds = ((templatesJson as unknown as { templates: Array<{ id: string }> }).templates).map((t) => t.id);
    expect(AUTOMATION_TEMPLATE_IDS).toEqual(expectedIds);
    expect(assetIds).toEqual(expectedIds);
    expect(new Set(AUTOMATION_TEMPLATE_IDS).size).toBe(4);
  });

  it("每个模板中英字段非空且语言正确", () => {
    const zh = automationTemplates("zh");
    const en = automationTemplates("en");
    expect(zh.map((t) => t.id)).toEqual(expectedIds);
    expect(en.map((t) => t.id)).toEqual(expectedIds);
    for (let i = 0; i < zh.length; i++) {
      expect(zh[i].title.trim()).toBeTruthy();
      expect(zh[i].summary.trim()).toBeTruthy();
      expect(zh[i].trigger.detail.trim()).toBeTruthy();
      expect(zh[i].boundary.trim()).toBeTruthy();
      expect(cjk.test(zh[i].title)).toBe(true);
      expect(cjk.test(zh[i].summary)).toBe(true);
      expect(cjk.test(zh[i].boundary)).toBe(true);

      expect(en[i].title.trim()).toBeTruthy();
      expect(en[i].summary.trim()).toBeTruthy();
      expect(en[i].trigger.detail.trim()).toBeTruthy();
      expect(en[i].boundary.trim()).toBeTruthy();
      expect(cjk.test(en[i].title)).toBe(false);
      expect(cjk.test(en[i].summary)).toBe(false);
      expect(cjk.test(en[i].boundary)).toBe(false);

      expect(zh[i].steps.length).toBeGreaterThan(0);
      expect(en[i].steps.length).toBeGreaterThan(0);
      expect(zh[i].tools.length).toBeGreaterThan(0);
    }
  });

  it("findAutomationTemplate 归一化 id", () => {
    expect(findAutomationTemplate("  WiFi_Home_Backup ", "en")?.id).toBe("wifi_home_backup");
    expect(findAutomationTemplate("nope")).toBeUndefined();
  });

  it("脚本均为 IIFE 无顶层 return，模板不再使用 live_start", () => {
    const zh = automationTemplates("zh");
    for (const t of zh) {
      expect(t.tools).not.toContain("live_start");
      expect(t.steps.map((s) => s.tool)).not.toContain("live_start");
      for (const s of t.steps) {
        const args = JSON.parse(s.args) as { code?: unknown };
        if (typeof args.code !== "string") continue;
        const code = args.code.trim();
        expect(code.startsWith("return"), `${t.id}/${s.tool} 不得顶层 return`).toBe(false);
        expect(
          code.startsWith("(function") || code.startsWith("(()=>"),
          `${t.id}/${s.tool} 应为 IIFE`,
        ).toBe(true);
        expect(code.endsWith(")()"), `${t.id}/${s.tool} IIFE 收尾`).toBe(true);
      }
    }
    const wifi = zh.find((t) => t.id === "wifi_home_backup")!;
    expect(wifi.tools).toContain("cron_create");
    expect(wifi.tools).not.toContain("live_start");
    const charger = zh.find((t) => t.id === "charger_night_backup")!;
    expect(charger.tools).not.toContain("live_start");
  });

  it("脚本内 destructive 调用诚实说明不逐次确认", () => {
    const meetingZh = findAutomationTemplate("meeting_dnd", "zh")!;
    const meetingEn = findAutomationTemplate("meeting_dnd", "en")!;
    expect(meetingZh.boundary).toContain("不逐次确认");
    expect(meetingEn.boundary).toContain("without per-call confirmation");
    expect(meetingZh.boundary).toContain("dnd_permission");
    expect(meetingEn.boundary).toContain("dnd_permission");

    const photoZh = findAutomationTemplate("new_photo_archive", "zh")!;
    const photoEn = findAutomationTemplate("new_photo_archive", "en")!;
    expect(photoZh.boundary).toContain("不逐次确认");
    expect(photoEn.boundary).toContain("without per-call confirmation");
    expect(photoZh.boundary).toContain("file_move");
    expect(photoZh.boundary).toContain("content://");
    expect(photoEn.boundary).toContain("content://");
  });
});

describe("R119① automation_templates · tool registration & prompts", () => {
  it("EXTRA_TOOL_DEFS 定义参数与 Kotlin 一致（action/id/lang）", () => {
    const tool = EXTRA_TOOL_DEFS.find((t) => t.name === "automation_templates") as ToolDef | undefined;
    expect(tool).toBeDefined();
    expect(tool!.parameters.type).toBe("object");
    expect(Object.keys(tool!.parameters.properties).sort()).toEqual(["action", "id", "lang"]);
    expect(tool!.parameters.required ?? []).toEqual([]);
    expect(tool!.description).toContain("wifi_home_backup");
    expect(tool!.description).toContain("meeting_dnd");
    expect(tool!.description).toContain("不会自动执行");
    expect(tool!.description).toContain("cron 定时脚本轮询");
    expect(tool!.description).toContain("500ms");
    expect(tool!.description).toContain("外层等待 1500ms");
    expect(tool!.description).not.toContain("硬超时");
  });

  it("TOOL_META 有 label/labelEn/icon，非破坏性，BUILTIN 含且无重复", () => {
    const meta = TOOL_META.automation_templates;
    expect(meta).toBeDefined();
    expect(meta.label).toBeTruthy();
    expect(meta.labelEn).toBeTruthy();
    expect(meta.icon).toBeTruthy();
    expect(TOOL_DESTRUCTIVE.has("automation_templates")).toBe(false);
    expect(BUILTIN_TOOL_NAMES).toContain("automation_templates");
    const dups = BUILTIN_TOOL_NAMES.filter((n, i) => BUILTIN_TOOL_NAMES.indexOf(n) !== i);
    expect(dups).toEqual([]);
  });

  it("中英系统提示词与 buildSystemPrompt 都包含 automation_templates", () => {
    expect(DEFAULT_SYSTEM_PROMPT).toContain("automation_templates");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("automation_templates");
    expect(DEFAULT_SYSTEM_PROMPT).not.toContain("轮询/live");
    expect(DEFAULT_SYSTEM_PROMPT).toContain("cron 定时脚本轮询");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("cron scheduled script polling");
    expect(DEFAULT_SYSTEM_PROMPT).toContain("外层等待 1500ms");
    expect(DEFAULT_SYSTEM_PROMPT).not.toContain("硬超时");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("outer wait 1500ms");
    try {
      localStorage.setItem("andagent.language", "zh");
      const zhPrompt = buildSystemPrompt({ ...DEFAULT_SETTINGS, systemPrompt: DEFAULT_SYSTEM_PROMPT }, "");
      expect(zhPrompt).toContain("automation_templates");
      localStorage.setItem("andagent.language", "en");
      const enPrompt = buildSystemPrompt({ ...DEFAULT_SETTINGS, systemPrompt: DEFAULT_SYSTEM_PROMPT_EN }, "");
      expect(enPrompt).toContain("automation_templates");
    } finally {
      localStorage.removeItem("andagent.language");
    }
  });
});

describe("R119① automation_templates · local execution & errors", () => {
  it("detailJson 未知 id 返回 ERROR 且含可用 id 列表", () => {
    const res = automationTemplateDetailJson("nope");
    expect(res.startsWith("ERROR:")).toBe(true);
    expect(res).toContain("nope");
    for (const id of expectedIds) expect(res).toContain(id);
    expect(res).not.toContain('"steps"');
  });

  it("detailJson 命中大小写/空格并返回 steps", () => {
    const res = automationTemplateDetailJson(" WiFi_Home_Backup ", "en");
    const obj = JSON.parse(res) as { id: string; title: string; steps: unknown[] };
    expect(obj.id).toBe("wifi_home_backup");
    expect(obj.title).not.toMatch(cjk);
    expect(Array.isArray(obj.steps)).toBe(true);
    expect(obj.steps.length).toBeGreaterThan(0);
  });

  it("execTool 本地拦截 list（无 bridge 也 ok:true）", async () => {
    const res = await execTool("automation_templates", {});
    expect(res.ok).toBe(true);
    const obj = JSON.parse(res.result) as { count: number; templates: Array<{ id: string }> };
    expect(obj.count).toBe(4);
    expect(obj.templates.map((t) => t.id)).toEqual(expectedIds);
  });

  it("execTool 本地拦截 detail 未知 id 返回 ok:false ERROR", async () => {
    const res = await execTool("automation_templates", { action: "detail", id: "nope" });
    expect(res.ok).toBe(false);
    expect(res.result.startsWith("ERROR:")).toBe(true);
    for (const id of expectedIds) expect(res.result).toContain(id);
  });

  it("execTool 非法 action / detail 缺 id 返回 ERROR", async () => {
    const bad = await execTool("automation_templates", { action: "remove" });
    expect(bad.ok).toBe(false);
    expect(bad.result.startsWith("ERROR:")).toBe(true);
    expect(bad.result).toContain("remove");
    localStorage.setItem("andagent.language", "zh");
    const missing = await execTool("automation_templates", { action: "detail" });
    expect(missing.ok).toBe(false);
    expect(missing.result.startsWith("ERROR:")).toBe(true);
    expect(missing.result).toContain("需要 id");
  });
});

describe("R119① automation_templates · Codex review fixes (structure)", () => {
  type RawTemplate = {
    id: string;
    steps: Array<{ tool: string; args: string; note: { zh: string; en: string } }>;
    tools: string[];
    requires: { notes: { zh: string; en: string } };
  };
  const rawTemplates = (templatesJson as unknown as { templates: RawTemplate[] }).templates;

  it("共享字段 steps[].args 与脚本源码纯 ASCII（逐字符 <=0x7F）", () => {
    const isAscii = (s: string) => [...s].every((ch) => ch.codePointAt(0)! <= 0x7f);
    for (const t of rawTemplates) {
      for (let i = 0; i < t.steps.length; i++) {
        const argsText = t.steps[i].args;
        expect(isAscii(argsText), `${t.id}.steps[${i}] args 应仅含 ASCII`).toBe(true);
        expect(cjk.test(argsText), `${t.id}.steps[${i}] args 不应含 CJK`).toBe(false);
        const parsed = JSON.parse(argsText) as { code?: unknown };
        if (typeof parsed.code === "string") {
          expect(isAscii(parsed.code), `${t.id}.steps[${i}] 脚本源码应仅含 ASCII`).toBe(true);
          expect(cjk.test(parsed.code), `${t.id}.steps[${i}] 脚本源码不应含 CJK`).toBe(false);
        }
      }
    }
  });

  it("SSH 占位符拆分：四模板共享字段无 <SSH_NICKNAME>，两个上传模板含 credential/session 占位符", () => {
    expect(JSON.stringify(templatesJson)).not.toContain("<SSH_NICKNAME>");
    for (const t of rawTemplates) {
      for (const s of t.steps) {
        expect(s.args, `${t.id}/${s.tool} 共享字段不应含 <SSH_NICKNAME>`).not.toContain("<SSH_NICKNAME>");
      }
    }
    for (const id of ["wifi_home_backup", "charger_night_backup"]) {
      const en = findAutomationTemplate(id, "en")!;
      const allArgs = en.steps.map((s) => s.args).join("\n");
      expect(allArgs, `${id} 共享字段应含 <SSH_CREDENTIAL_NICKNAME>`).toContain("<SSH_CREDENTIAL_NICKNAME>");
      expect(allArgs, `${id} 共享字段应含 <SSH_SESSION_NICKNAME>`).toContain("<SSH_SESSION_NICKNAME>");
      const saveStep = en.steps.find((s) => s.tool === "script_save")!;
      const code = (JSON.parse(saveStep.args) as { code: string }).code;
      expect(code).toContain("session_id:'<SSH_SESSION_NICKNAME>'");
      expect(code).not.toContain("<SSH_NICKNAME>");

      const zh = findAutomationTemplate(id, "zh")!;
      const zhSaveNote = zh.steps.find((s) => s.tool === "script_save")!.note;
      for (const [label, text] of [
        [`${id}.requires.notes`, zh.requires.notes],
        [`${id}.script_save.note`, zhSaveNote],
      ] as const) {
        expect(text, `${label} 应含 credential`).toContain("credential");
        expect(
          text.includes("nickname") || text.includes("会话"),
          `${label} 应解释会话别名`,
        ).toBe(true);
        expect(text, `${label} 应含 <SSH_CREDENTIAL_NICKNAME>`).toContain("<SSH_CREDENTIAL_NICKNAME>");
        expect(text, `${label} 应含 <SSH_SESSION_NICKNAME>`).toContain("<SSH_SESSION_NICKNAME>");
      }
    }
  });

  it("photo/charger 文案含自身产物跳过与 24 小时窗口不自动重试说明", () => {
    const photoZh = findAutomationTemplate("new_photo_archive", "zh")!;
    const photoEn = findAutomationTemplate("new_photo_archive", "en")!;
    for (const text of [photoZh.summary, photoZh.boundary]) {
      expect(text).toContain("andagent_edit_");
      expect(text).toContain("AndAgent");
      expect(text).toContain("不会重复归档");
    }
    for (const text of [photoEn.summary, photoEn.boundary]) {
      expect(text).toContain("andagent_edit_");
      expect(text).toContain("AndAgent");
      expect(text.toLowerCase()).toContain("never re-archives");
    }
    const chargerZh = findAutomationTemplate("charger_night_backup", "zh")!;
    const chargerEn = findAutomationTemplate("charger_night_backup", "en")!;
    expect(chargerZh.boundary).toContain("不会自动在次日重试");
    expect(chargerZh.boundary).toContain("cron_run_now");
    expect(chargerZh.boundary).not.toContain("并在次日重试");
    expect(chargerEn.boundary).toContain("not retried automatically the next day");
    expect(chargerEn.boundary).not.toContain("retried the next day");
    for (const text of [chargerZh.summary, chargerZh.requires.notes]) {
      expect(text).not.toContain("次日重试");
    }
    for (const text of [chargerEn.summary, chargerEn.requires.notes]) {
      expect(text).not.toContain("retried the next day");
    }
  });

  it("en list/detail 完整输出无 CJK", () => {
    expect(cjk.test(automationTemplateListJson("en"))).toBe(false);
    for (const id of expectedIds) {
      const detail = automationTemplateDetailJson(id, "en");
      expect(detail.startsWith("ERROR:")).toBe(false);
      expect(cjk.test(detail), `${id} en detail 不应含 CJK`).toBe(false);
    }
  });

  it("en 错误文案无 CJK（未知 id / 缺 id / 非法 action）", () => {
    const unknown = automationTemplateDetailJson("nope", "en");
    const missing = automationTemplateDetailJson("", "en");
    const bad = runAutomationTemplates({ action: "remove", lang: "en" });
    for (const res of [unknown, missing, bad.result]) {
      expect(res.startsWith("ERROR:")).toBe(true);
      expect(cjk.test(res)).toBe(false);
    }
    expect(unknown).toContain("unknown template id=nope");
    expect(missing).toContain("requires id");
    expect(bad.result).toContain("must be list or detail");
    expect(bad.ok).toBe(false);
  });

  it("cron_create payload 等于同模板 script_save 的固定 ASCII .js 脚本名", () => {
    for (const t of rawTemplates) {
      const saveArgs = JSON.parse(t.steps.find((s) => s.tool === "script_save")!.args) as { name: string };
      const cronArgs = JSON.parse(t.steps.find((s) => s.tool === "cron_create")!.args) as { payload: string };
      expect(cronArgs.payload).toBe(saveArgs.name);
      expect(saveArgs.name.endsWith(".js")).toBe(true);
      expect(saveArgs.name).not.toContain("<");
      expect(cjk.test(saveArgs.name)).toBe(false);
    }
  });

  it("photo tools 不含 file_move；charger tools 含 battery_detail", () => {
    const photo = findAutomationTemplate("new_photo_archive", "en")!;
    expect(photo.tools).not.toContain("file_move");
    expect(photo.tools).toContain("album_photos");
    expect(photo.tools).toContain("image_edit");
    const charger = findAutomationTemplate("charger_night_backup", "en")!;
    expect(charger.tools).toContain("battery_detail");
    expect(charger.requires.notes).toContain("battery_detail");
  });
});

describe("R119① automation_templates · script behavior (executed in Node)", () => {
  type ToolStub = (args: any) => string;

  function makeRunner(
    tools: Record<string, ToolStub>,
    kvInit: Record<string, string> = {},
    now = 1_700_000_000_000,
  ) {
    const kv = new Map(Object.entries(kvInit));
    const calls: Array<{ name: string; args: any }> = [];
    const andagent = {
      tool(name: string, argsJson: string) {
        const a = JSON.parse(argsJson || "{}");
        calls.push({ name, args: a });
        const fn = tools[name];
        return fn ? fn(a) : "ERROR: no stub for " + name;
      },
      kv: {
        get: (ns: string, k: string) => kv.get(ns + "/" + k),
        set: (ns: string, k: string, v: string) => {
          kv.set(ns + "/" + k, v);
        },
      },
    };
    class FakeDate {
      static now() {
        return now;
      }
      getHours() {
        return new Date(now).getHours();
      }
    }
    const run = (code: string) =>
      new Function("andagent", "Date", "return (" + code + ")")(
        andagent,
        FakeDate,
      ) as Record<string, unknown>;
    return { run, calls, kv };
  }

  function scriptCode(id: string): string {
    const t = findAutomationTemplate(id, "en")!;
    const step = t.steps.find((s) => s.tool === "script_save")!;
    const args = JSON.parse(step.args) as { code: string };
    return args.code;
  }

  it("wifi: 上传成功推进水位，重复执行 idle，失败不推进，读取失败 read_error", () => {
    const code = scriptCode("wifi_home_backup");
    const now = 1_700_000_000_000;
    const ts = now - 60_000;
    const events = JSON.stringify({ events: [{ event: "wifi_connected", timestamp: ts }] });
    let uploadResult = "uploadedPath=/nas/backup-ok";
    const tools: Record<string, ToolStub> = {
      sys_triggers_read: () => events,
      ssh_upload: () => uploadResult,
    };

    const r1 = makeRunner(tools, {}, now);
    const first = r1.run(code);
    expect(first.status).toBe("uploaded");
    expect(r1.kv.get("wifi_backup/last_ts")).toBe(String(ts));
    const upCalls = r1.calls.filter((c) => c.name === "ssh_upload");
    expect(upCalls).toHaveLength(1);
    expect(upCalls[0].args.remote_path).toContain(`backup-${ts}-`);
    expect(upCalls[0].args.remote_path.endsWith(">")).toBe(true);
    expect(upCalls[0].args.overwrite).toBe(false);

    const second = r1.run(code);
    expect(second.status).toBe("idle");
    expect(r1.calls.filter((c) => c.name === "ssh_upload")).toHaveLength(1);

    uploadResult = "ERROR: no route";
    const r2 = makeRunner(tools, {}, now);
    const failed = r2.run(code);
    expect(failed.status).toBe("upload_failed");
    expect(r2.kv.get("wifi_backup/last_ts")).toBeUndefined();

    const r3 = makeRunner({ sys_triggers_read: () => "ERROR: denied" }, {}, now);
    expect(r3.run(code).status).toBe("read_error");
  });

  it("charger: charging 判断、夜间窗口、最后一条电源事件、水位与无事件分支", () => {
    const code = scriptCode("charger_night_backup");
    const nightNow = new Date(2026, 10, 1, 3, 0, 0).getTime();
    const ts1 = nightNow - 3_600_000;
    const ts2 = nightNow - 1_800_000;
    const okUpload = "uploadedPath=/nas/backup-ok";

    const notCharging = makeRunner(
      { battery_detail: () => JSON.stringify({ charging: false }) },
      {},
      nightNow,
    );
    expect(notCharging.run(code).status).toBe("not_charging");

    const unplugged = makeRunner(
      {
        battery_detail: () => JSON.stringify({ charging: true }),
        sys_triggers_read: () =>
          JSON.stringify({
            events: [
              { event: "power_connected", timestamp: ts1 },
              { event: "power_disconnected", timestamp: ts2 },
            ],
          }),
      },
      {},
      nightNow,
    );
    expect(unplugged.run(code).status).toBe("latest_power_event_unplugged");

    const chargingTools: Record<string, ToolStub> = {
      battery_detail: () => JSON.stringify({ charging: true }),
      sys_triggers_read: () =>
        JSON.stringify({ events: [{ event: "power_connected", timestamp: ts1 }] }),
      ssh_upload: () => okUpload,
    };
    const okRunner = makeRunner(chargingTools, {}, nightNow);
    const uploaded = okRunner.run(code);
    expect(uploaded.status).toBe("uploaded");
    expect(okRunner.kv.get("night_backup/last_ts")).toBe(String(ts1));
    expect(okRunner.run(code).status).toBe("idle");

    const noEvents = makeRunner(
      {
        battery_detail: () => JSON.stringify({ charging: true }),
        sys_triggers_read: () => JSON.stringify({ events: [] }),
      },
      {},
      nightNow,
    );
    expect(noEvents.run(code).status).toBe("no_charge_event");

    const daytime = new Date(2026, 10, 1, 10, 0, 0).getTime();
    const dayRunner = makeRunner(
      { battery_detail: () => JSON.stringify({ charging: true }) },
      {},
      daytime,
    );
    expect(dayRunner.run(code).status).toBe("outside_night_window");
  });

  it("photo: 新照片压缩写入 done_ids，二次 idle，失败重试且不调用 file_move", () => {
    const code = scriptCode("new_photo_archive");
    const photos = JSON.stringify({
      photos: [
        { id: "101", name: "a.jpg" },
        { id: "102", name: "b.jpg" },
      ],
    });
    const okEdit = JSON.stringify({ savedPath: "content://media/external/images/media/9" });

    const tools: Record<string, ToolStub> = {
      album_photos: () => photos,
      image_edit: () => okEdit,
    };
    const r1 = makeRunner(tools);
    const first = r1.run(code);
    expect(first.status).toBe("archived");
    expect(first.processed).toBe(2);
    expect(JSON.parse(r1.kv.get("photo_archive/done_ids")!)).toEqual(["101", "9", "102"]);
    const editCallsAfterFirst = r1.calls.filter((c) => c.name === "image_edit").length;
    expect(editCallsAfterFirst).toBe(2);
    const second = r1.run(code);
    expect(second.status).toBe("idle");
    expect(second.processed).toBe(0);
    expect(r1.calls.filter((c) => c.name === "image_edit").length).toBe(editCallsAfterFirst);
    expect(r1.calls.some((c) => c.name === "file_move")).toBe(false);

    // failure retry: first photo succeeds, second fails
    let failSecond = true;
    const retryTools: Record<string, ToolStub> = {
      album_photos: () => photos,
      image_edit: (a) => {
        if (a.source === "102" && failSecond) return "ERROR: 解码失败";
        return okEdit;
      },
    };
    const r2 = makeRunner(retryTools);
    const partial = r2.run(code);
    expect(partial.processed).toBe(1);
    expect(partial.failed).toBe(1);
    expect(JSON.parse(r2.kv.get("photo_archive/done_ids")!)).toEqual(["101", "9"]);

    failSecond = false;
    const beforeRetryCalls = r2.calls.length;
    const retried = r2.run(code);
    expect(retried.processed).toBe(1);
    expect(retried.failed).toBe(0);
    expect(JSON.parse(r2.kv.get("photo_archive/done_ids")!)).toEqual(["101", "9", "102"]);
    const newEditCalls = r2.calls.slice(beforeRetryCalls).filter((c) => c.name === "image_edit");
    expect(newEditCalls.map((c) => c.args.source)).toEqual(["102"]);
    expect(r2.calls.some((c) => c.name === "file_move")).toBe(false);
  });

  it("meeting: 长会议保持 active_until、第二轮 holding、结束后 disabled、失败不写状态、缺 endMs 视为非会议", () => {
    const code = scriptCode("meeting_dnd");
    const now = 1_700_000_000_000;
    const beginMs = now - 40 * 60_000;
    const endMs = now + 20 * 60_000;
    let events = JSON.stringify({ events: [{ beginMs, endMs }] });
    const dndCalls: Array<any> = [];
    const tools: Record<string, ToolStub> = {
      calendar_events: () => events,
      dnd_set: (a) => {
        dndCalls.push(a);
        return "WRITTEN: ok";
      },
    };

    const r1 = makeRunner(tools, {}, now);
    const enabled = r1.run(code);
    expect(enabled.status).toBe("enabled");
    expect(r1.kv.get("meeting_dnd/active")).toBe("1");
    expect(r1.kv.get("meeting_dnd/active_until")).toBe(String(endMs));
    const calCalls = r1.calls.filter((c) => c.name === "calendar_events");
    expect(calCalls[0].args.start).toBe(String(now - 43_200_000));
    expect(calCalls[0].args.end).toBe(String(now + 600_000));
    expect(dndCalls).toHaveLength(1);
    expect(dndCalls[0].mode).toBe("priority");

    events = JSON.stringify({ events: [] });
    const holding = r1.run(code);
    expect(holding.status).toBe("holding");
    expect(dndCalls).toHaveLength(1);

    const afterEndNow = endMs + 60_000;
    const kvAfter = Object.fromEntries(r1.kv);
    const r2 = makeRunner(tools, kvAfter, afterEndNow);
    const disabled = r2.run(code);
    expect(disabled.status).toBe("disabled");
    expect(r2.kv.get("meeting_dnd/active")).toBe("0");
    expect(r2.kv.get("meeting_dnd/active_until")).toBe("0");
    const offCalls = r2.calls.filter((c) => c.name === "dnd_set");
    expect(offCalls).toHaveLength(1);
    expect(offCalls[0].args.mode).toBe("off");

    const failRunner = makeRunner(
      {
        calendar_events: () => JSON.stringify({ events: [{ beginMs, endMs }] }),
        dnd_set: () => "ERROR: 未授予",
      },
      {},
      now,
    );
    const failed = failRunner.run(code);
    expect(failed.status).toBe("dnd_failed");
    expect(failRunner.kv.get("meeting_dnd/active")).toBeUndefined();

    const noEndRunner = makeRunner(
      {
        calendar_events: () => JSON.stringify({ events: [{ beginMs: now - 60_000 }] }),
        dnd_set: () => "WRITTEN: ok",
      },
      {},
      now,
    );
    const noEnd = noEndRunner.run(code);
    expect(noEnd.status).toBe("idle");
    expect(noEndRunner.calls.some((c) => c.name === "dnd_set")).toBe(false);
  });

  it("photo: 第二轮含首轮生成副本（name=andagent_edit_123.jpg / bucket=AndAgent）时跳过副本只处理新原图", () => {
    const code = scriptCode("new_photo_archive");
    const photos = JSON.stringify({
      photos: [
        { id: "999", name: "andagent_edit_123.jpg", bucket: "AndAgent" },
        { id: "1000", name: "andagent_edit_456.png", bucket: "Pictures" },
        { id: "1001", name: "new_original.jpg", bucket: "Camera" },
      ],
    });
    const editCalls: string[] = [];
    const r = makeRunner({
      album_photos: () => photos,
      image_edit: (a) => {
        editCalls.push(a.source);
        return JSON.stringify({ savedPath: "content://media/external/images/media/2001" });
      },
    });
    const res = r.run(code);
    expect(res.status).toBe("archived");
    expect(res.processed).toBe(1);
    expect(editCalls).toEqual(["1001"]);
    const done = JSON.parse(r.kv.get("photo_archive/done_ids")!) as string[];
    expect(done).toContain("1001");
    expect(done).toContain("2001");
    expect(done).not.toContain("999");
    expect(done).not.toContain("1000");
  });

  it("photo: savedPath 为 content://media/external/images/media/999 时把 999 记入 done_ids，下一轮该 id 被跳过", () => {
    const code = scriptCode("new_photo_archive");
    let round = 1;
    const editCalls: string[] = [];
    const r = makeRunner({
      album_photos: () =>
        round === 1
          ? JSON.stringify({ photos: [{ id: "101", name: "a.jpg", bucket: "Camera" }] })
          : JSON.stringify({ photos: [{ id: "999", name: "plain_999.jpg", bucket: "Camera" }] }),
      image_edit: (a) => {
        editCalls.push(a.source);
        return JSON.stringify({ savedPath: "content://media/external/images/media/999" });
      },
    });
    const first = r.run(code);
    expect(first.status).toBe("archived");
    expect(first.processed).toBe(1);
    expect(JSON.parse(r.kv.get("photo_archive/done_ids")!)).toEqual(["101", "999"]);

    round = 2;
    const second = r.run(code);
    expect(second.status).toBe("idle");
    expect(second.processed).toBe(0);
    expect(editCalls).toEqual(["101"]);
    expect(r.calls.filter((c) => c.name === "image_edit").map((c) => c.args.source)).toEqual(["101"]);
  });

  it("charger: 上传失败不推进水位；事件超出 24 小时窗口（无事件）时返回 no_charge_event 且不重试", () => {
    const code = scriptCode("charger_night_backup");
    const nightNow = new Date(2026, 10, 1, 3, 0, 0).getTime();
    const ts = nightNow - 3_600_000;
    const failRunner = makeRunner(
      {
        battery_detail: () => JSON.stringify({ charging: true }),
        sys_triggers_read: () =>
          JSON.stringify({ events: [{ event: "power_connected", timestamp: ts }] }),
        ssh_upload: () => "ERROR: no route",
      },
      {},
      nightNow,
    );
    const failed = failRunner.run(code);
    expect(failed.status).toBe("upload_failed");
    expect(failRunner.kv.get("night_backup/last_ts")).toBeUndefined();

    const nextDay = new Date(2026, 10, 2, 3, 0, 0).getTime();
    const nextDayRunner = makeRunner(
      {
        battery_detail: () => JSON.stringify({ charging: true }),
        sys_triggers_read: () => JSON.stringify({ events: [] }),
      },
      Object.fromEntries(failRunner.kv),
      nextDay,
    );
    const retried = nextDayRunner.run(code);
    expect(retried.status).toBe("no_charge_event");
    expect(nextDayRunner.kv.get("night_backup/last_ts")).toBeUndefined();
    expect(nextDayRunner.calls.filter((c) => c.name === "ssh_upload")).toHaveLength(0);
  });

  it("CONFIRM_REQUIRED 走失败分支：读取/上传不推进水位，photo 不记 done_ids", () => {
    const wifiCode = scriptCode("wifi_home_backup");
    const now = 1_700_000_000_000;
    const ts = now - 60_000;
    const events = JSON.stringify({ events: [{ event: "wifi_connected", timestamp: ts }] });

    const rRead = makeRunner(
      { sys_triggers_read: () => "CONFIRM_REQUIRED: 需要确认" },
      {},
      now,
    );
    const readRes = rRead.run(wifiCode);
    expect(readRes.status).toBe("read_error");
    expect(String(readRes.error)).toContain("CONFIRM_REQUIRED");
    expect(rRead.kv.get("wifi_backup/last_ts")).toBeUndefined();

    const rUp = makeRunner(
      {
        sys_triggers_read: () => events,
        ssh_upload: () => "CONFIRM_REQUIRED: 需要确认",
      },
      {},
      now,
    );
    const upRes = rUp.run(wifiCode);
    expect(upRes.status).toBe("upload_failed");
    expect(String(upRes.error)).toContain("CONFIRM_REQUIRED");
    expect(rUp.kv.get("wifi_backup/last_ts")).toBeUndefined();

    const rPhoto = makeRunner({
      album_photos: () =>
        JSON.stringify({ photos: [{ id: "101", name: "a.jpg", bucket: "Camera" }] }),
      image_edit: () => "CONFIRM_REQUIRED: 需要确认",
    });
    const photoRes = rPhoto.run(scriptCode("new_photo_archive"));
    expect(photoRes.status).toBe("idle");
    expect(photoRes.processed).toBe(0);
    expect(photoRes.failed).toBe(1);
    expect(rPhoto.kv.get("photo_archive/done_ids")).toBe("[]");
  });

  it("meeting: dnd_set 关闭返回非 WRITTEN: 时保留 active 状态且不写 off", () => {
    const code = scriptCode("meeting_dnd");
    const now = 1_700_000_000_000;
    const activeUntil = now - 60_000;
    const r = makeRunner(
      {
        calendar_events: () => JSON.stringify({ events: [] }),
        dnd_set: () => "ERROR: 未授予勿扰访问权限",
      },
      {
        "meeting_dnd/active": "1",
        "meeting_dnd/active_until": String(activeUntil),
      },
      now,
    );
    const res = r.run(code);
    expect(res.status).toBe("dnd_failed");
    expect(res.was_active).toBe(true);
    expect(r.kv.get("meeting_dnd/active")).toBe("1");
    expect(r.kv.get("meeting_dnd/active_until")).toBe(String(activeUntil));
    const calls = r.calls.filter((c) => c.name === "dnd_set");
    expect(calls).toHaveLength(1);
    expect(calls[0].args.mode).toBe("off");
  });
});

describe("R119② trimWs action/id", () => {
  it("U+0085 包裹的 action/id 可识别，U+001C 不裁剪", () => {
    const list = runAutomationTemplates({ action: "\u0085LIST\u0085", lang: "en" });
    expect(list.ok).toBe(true);
    expect(list.result).toContain("wifi_home_backup");
    const bad = runAutomationTemplates({ action: "\u001Clist\u001C", lang: "en" });
    expect(bad.ok).toBe(false);
    expect(bad.result.startsWith("ERROR:")).toBe(true);
    const detail = runAutomationTemplates({ action: "detail", id: "\u0085wifi_home_backup\u0085", lang: "en" });
    expect(detail.ok).toBe(true);
    expect(detail.result).toContain("wifi_home_backup");
    const blankId = runAutomationTemplates({ action: "detail", id: "\u0085 \u0085", lang: "en" });
    expect(blankId.ok).toBe(false);
    expect(blankId.result).toContain("requires id");
  });
});
