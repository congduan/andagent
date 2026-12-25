import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { buildSystemPrompt } from "./agent";
import { DEFAULT_SETTINGS } from "./bridge";
import { setLanguageMode } from "./i18n";

type Bridge = {
  memoryPrompt?: (query: string) => string;
  skillPrompt?: () => string;
};

const settings = {
  ...DEFAULT_SETTINGS,
  baseUrl: "http://127.0.0.1:8080/v1",
  model: "qwen-local-0.5b",
};

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  setLanguageMode("zh");
});

afterEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  setLanguageMode("zh");
});

describe("R80④ buildSystemPrompt local mode", () => {
  it("localMode=true：只含语言指南、模型名与本地模式说明，省略默认长提示与全部指南", () => {
    const prompt = buildSystemPrompt(settings, "", true);
    expect(prompt).toContain("本地模式");
    expect(prompt).toContain("当前模型：qwen-local-0.5b");
    expect(prompt).toContain("get_time");
    expect(prompt).toContain("wait");
    // 不断言请求发往本机：开关只精简提示与工具，不改端点
    expect(prompt).not.toContain("请求发给本机");
    expect(prompt).not.toContain("Glyphix");
    expect(prompt).not.toContain("结构化表单卡");
    // 默认内置长提示被省略
    expect(prompt).not.toContain(DEFAULT_SETTINGS.systemPrompt.slice(0, 30));
  });

  it("localMode=true：云端配置下同样只精简提示，不误称请求在本机执行", () => {
    const cloud = { ...settings, baseUrl: "https://api.example.com/v1", model: "deepseek-v4.1-flash" };
    const prompt = buildSystemPrompt(cloud, "", true);
    expect(prompt).toContain("当前模型：deepseek-v4.1-flash");
    expect(prompt).toContain("本地模式（精简提示与工具）");
    expect(prompt).not.toContain("请求发给本机");
    expect(prompt).not.toContain("small on-device model (0.5B class)");
  });

  it("localMode=true：默认提示首尾带空白时仍识别为默认并被省略", () => {
    const prompt = buildSystemPrompt({ ...settings, systemPrompt: `  ${DEFAULT_SETTINGS.systemPrompt}\n` }, "", true);
    expect(prompt).not.toContain(DEFAULT_SETTINGS.systemPrompt.slice(0, 30));
    expect(prompt).toContain("本地模式");
  });

  it("localMode=true：不注入 memoryPrompt/skillPrompt 的结果", () => {
    (window as unknown as { AndroidBridge?: Bridge }).AndroidBridge = {
      memoryPrompt: () => "MEMORY_SENTINEL_XYZ",
      skillPrompt: () => "SKILL_SENTINEL_XYZ",
    };
    const prompt = buildSystemPrompt(settings, "查询记忆", true);
    expect(prompt).not.toContain("MEMORY_SENTINEL_XYZ");
    expect(prompt).not.toContain("SKILL_SENTINEL_XYZ");
  });

  it("localMode=true：自定义 systemPrompt 保留", () => {
    const prompt = buildSystemPrompt({ ...settings, systemPrompt: "自定义提示词XYZ" }, "", true);
    expect(prompt).toContain("自定义提示词XYZ");
    expect(prompt).toContain("本地模式");
  });

  it("localMode=false：与既有全量行为一致（包含 Glyphix 等指南与默认提示）", () => {
    const prompt = buildSystemPrompt(settings, "", false);
    expect(prompt).toContain("Glyphix");
    expect(prompt).toContain("结构化表单卡");
    expect(prompt).toContain(DEFAULT_SETTINGS.systemPrompt.slice(0, 30));
  });

  it("不传第三参时读取 loadLocalMode()：localStorage 为 1 走精简，清理后走全量", () => {
    localStorage.setItem("andagent.local-mode", "1");
    const trimmed = buildSystemPrompt(settings, "");
    expect(trimmed).toContain("本地模式");
    expect(trimmed).not.toContain("Glyphix");

    localStorage.clear();
    const full = buildSystemPrompt(settings, "");
    expect(full).toContain("Glyphix");
    expect(full).not.toContain("本地模式：");
  });
});
