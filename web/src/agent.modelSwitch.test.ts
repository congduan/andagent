import { beforeEach, describe, expect, it } from "vitest";
import { BUILTIN_TOOL_NAMES, buildSystemPrompt, midRunSwitchNote, modelSwitchNoticeFence, toUiMessages } from "./agent";
import { DEFAULT_SETTINGS, loadSettingsStrict } from "./bridge";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";

// R151: 对话内切换大模型（model hot-switch）——前端部分：
// 成功切换 → 纯展示 KV_LIST a2ui 通知卡；提示词注入当前模型名与 MODEL_GUIDE；
// 工具注册与元数据对齐（非破坏性）。

type UiMsg = { role: string; content: Array<{ type: string; text?: string }> };

const switchOk = JSON.stringify({
  ok: true,
  action: "switch",
  switched: true,
  nickname: "glm",
  model: "glm-4.7",
  baseUrlMasked: "https://api.z.ai/**",
  previousSavedAs: "prev-deepseek-v4.1-flash",
  note: "已写回当前设置；下一次模型请求即用新端点（key 不在此回执中）。",
});

const fenceJson = (fence: string) => JSON.parse(fence.replace(/```a2ui\n|\n```/g, "")) as {
  title: string;
  fields: Array<{ type: string; label?: string; items?: Array<{ k: string; v: string }> }>;
};

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
});

describe("R151 model_switch · a2ui 通知卡", () => {
  it("成功切换 → KV_LIST 纯展示卡，含模型名/昵称/备份名，不含 key 与完整端点", () => {
    const fence = modelSwitchNoticeFence("model_switch", switchOk, false);
    expect(fence).toBeTruthy();
    expect(fence!.startsWith("```a2ui\n")).toBe(true);
    const spec = fenceJson(fence!);
    expect(spec.title).toContain("glm-4.7");
    expect(spec.fields).toHaveLength(1);
    expect(spec.fields[0].type).toBe("KV_LIST");
    const text = JSON.stringify(spec);
    expect(text).toContain("glm-4.7");
    expect(text).toContain("glm");
    expect(text).toContain("prev-deepseek-v4.1-flash");
    expect(text).not.toContain("sk-");
    expect(text).not.toContain("/api/paas");
  });

  it("非 switch / 错误 / 非本工具 / 缺模型名 → null", () => {
    expect(modelSwitchNoticeFence("model_switch", JSON.stringify({ ok: true, switched: false, alreadyActive: true }), false)).toBeNull();
    expect(modelSwitchNoticeFence("model_switch", switchOk, true)).toBeNull();
    expect(modelSwitchNoticeFence("get_time", switchOk, false)).toBeNull();
    expect(modelSwitchNoticeFence("model_switch", "not json", false)).toBeNull();
    expect(modelSwitchNoticeFence("model_switch", JSON.stringify({ ok: true, switched: true, model: "  " }), false)).toBeNull();
  });

  it("toUiMessages：为 model_switch 成功结果注入一张卡且不重复", () => {
    const assistant = {
      role: "assistant",
      content: [{ type: "toolCall", id: "ms1", name: "model_switch", arguments: { action: "switch", target: "glm" } }],
      usage: { input: 1, output: 1 },
      stopReason: "toolUse",
      timestamp: 1000,
    } as never;
    const result = {
      role: "toolResult",
      toolCallId: "ms1",
      toolName: "model_switch",
      content: [{ type: "text", text: switchOk }],
      isError: false,
      timestamp: 1001,
    } as never;
    const ui = toUiMessages([assistant, result], null);
    const last = ui[ui.length - 1] as unknown as UiMsg;
    const cards = last.content.filter((p) => p.type === "text" && p.text?.includes("```a2ui"));
    expect(cards).toHaveLength(1);
    expect(cards[0].text).toContain("glm-4.7");

    // 失败结果不注入
    const failed = {
      role: "toolResult",
      toolCallId: "ms1",
      toolName: "model_switch",
      content: [{ type: "text", text: "ERROR: boom" }],
      isError: true,
      timestamp: 1001,
    } as never;
    const uiFail = toUiMessages([assistant, failed], null);
    const lastFail = uiFail[uiFail.length - 1] as unknown as UiMsg;
    expect(lastFail.content.filter((p) => p.type === "text" && p.text?.includes("```a2ui"))).toHaveLength(0);
  });
});

describe("R151 model_switch · 注册与提示词", () => {
  it("工具已注册且非破坏性（不弹确认闸）", () => {
    expect(BUILTIN_TOOL_NAMES).toContain("model_switch");
    expect(TOOL_META.model_switch?.label).toBeTruthy();
    expect(TOOL_META.model_switch?.icon).toBeTruthy();
    expect(TOOL_DESTRUCTIVE.has("model_switch")).toBe(false);
  });

  it("buildSystemPrompt 注入当前模型名与切换指引", () => {
    const prompt = buildSystemPrompt({ ...DEFAULT_SETTINGS, model: "deepseek-v4.1-flash", systemPrompt: "" }, "");
    expect(prompt).toContain("deepseek-v4.1-flash");
    expect(prompt).toContain("model_switch");
    // 未配置模型时不撒谎：显式标注未配置
    const empty = buildSystemPrompt({ ...DEFAULT_SETTINGS, model: "", systemPrompt: "" }, "");
    expect(empty).toMatch(/未配置|not configured/);
  });
});

describe("R151 review 必修回归 · F3/F7 纯函数", () => {
  it("midRunSwitchNote：未切换/相同/空目标返回 null；切换后中英双语说明当前模型", () => {
    expect(midRunSwitchNote("a", "a")).toBeNull();
    expect(midRunSwitchNote("a", " a ")).toBeNull();
    expect(midRunSwitchNote("a", "")).toBeNull();
    expect(midRunSwitchNote("", "")).toBeNull();

    localStorage.setItem("andagent.language", "zh");
    const zh = midRunSwitchNote("old-model", "glm-4.7");
    expect(zh).toBeTruthy();
    expect(zh).toContain("本轮中途已切换模型");
    expect(zh).toContain("glm-4.7");
    expect(zh).toContain("old-model");

    localStorage.setItem("andagent.language", "en");
    const en = midRunSwitchNote("old-model", "glm-4.7");
    expect(en).toBeTruthy();
    expect(en).toMatch(/switched mid-turn/i);
    expect(en).toContain("glm-4.7");
    localStorage.removeItem("andagent.language");
  });

  it("loadSettingsStrict：bridge 返回非法 JSON/缺 model/baseUrl/抛异常 → null；正常值 → 完整设置", () => {
    const install = (getSettings: () => string) => {
      (window as unknown as { AndroidBridge?: unknown }).AndroidBridge = { getSettings };
    };
    install(() => JSON.stringify({ model: "glm-4.7", baseUrl: "https://api.z.ai/v1", apiKey: "sk-test-1" }));
    const ok = loadSettingsStrict();
    expect(ok?.model).toBe("glm-4.7");
    expect(ok?.baseUrl).toBe("https://api.z.ai/v1");
    expect(ok?.apiKey).toBe("sk-test-1");
    expect(typeof ok?.systemPrompt).toBe("string");

    install(() => "not json");
    expect(loadSettingsStrict()).toBeNull();

    install(() => { throw new Error("bridge down"); });
    expect(loadSettingsStrict()).toBeNull();

    install(() => JSON.stringify({ model: "", baseUrl: "https://api.z.ai/v1", apiKey: "sk-test-1" }));
    expect(loadSettingsStrict()).toBeNull();

    install(() => JSON.stringify({ model: "glm-4.7", baseUrl: "", apiKey: "sk-test-1" }));
    expect(loadSettingsStrict()).toBeNull();

    install(() => JSON.stringify({ model: "glm-4.7", baseUrl: "https://api.z.ai/v1", apiKey: 123 }));
    expect(loadSettingsStrict()).toBeNull();

    // 无 bridge（浏览器预览）沿用 localStorage 逻辑，不返回 null
    delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
    const preview = loadSettingsStrict();
    expect(preview?.model).toBe(DEFAULT_SETTINGS.model);
  });
});
