import { beforeEach, describe, expect, it, vi } from "vitest";
import { AgentEngine } from "./agent";
import { DEFAULT_SETTINGS, type Settings } from "./bridge";
import { LOCAL_MODE_TOOL_NAMES, resetLocalModeCacheForTests } from "./localMode";
import { setLanguageMode } from "./i18n";

// R80④ 集成回归：本地模式开关在真实 AgentEngine + pi-agent-core 循环里确实生效——
// 发给模型的 tools 恰好是白名单 top-20（顺序同白名单）、systemPrompt 走精简版；
// 关闭时恢复全量工具；开关在下一回合生效；开关不改端点/模型。

type StreamSpec = { events: unknown[]; final: () => unknown };

const state = vi.hoisted(() => ({
  execTool: vi.fn<(...args: unknown[]) => Promise<{ ok: boolean; result: string }>>(),
  loadSettingsStrict: vi.fn<() => Settings | null>(),
  installLLMFetch: vi.fn<(baseUrl: string) => void>(),
  streams: [] as StreamSpec[],
  streamCount: 0,
  streamCalls: [] as Array<{ model: Record<string, unknown>; context: Record<string, any>; options: Record<string, any> }>,
}));

vi.mock("./bridge", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./bridge")>();
  return {
    ...actual,
    execTool: state.execTool,
    loadSettingsStrict: state.loadSettingsStrict,
    installLLMFetch: state.installLLMFetch,
  };
});

vi.mock("./pi", async () => {
  const pac = await import("@mariozechner/pi-agent-core");
  return {
    loadPi: async () => ({
      ...pac,
      stream: (model: Record<string, unknown>, context: Record<string, any>, options: Record<string, any>) => {
        state.streamCalls.push({
          model: { ...model, input: Array.isArray(model.input) ? [...(model.input as string[])] : model.input },
          context: {
            ...context,
            tools: Array.isArray(context.tools) ? [...(context.tools as Array<{ name: string }>)] : context.tools,
            messages: JSON.parse(JSON.stringify(context.messages ?? [])),
          },
          options: { ...options },
        });
        const spec = state.streams[Math.min(state.streamCount, state.streams.length - 1)];
        state.streamCount++;
        return {
          async *[Symbol.asyncIterator]() {
            for (const event of spec.events) yield event;
          },
          result: async () => spec.final(),
        };
      },
    }),
  };
});

const usage = {
  input: 1,
  output: 1,
  cacheRead: 0,
  cacheWrite: 0,
  totalTokens: 2,
  cost: { total: 0, input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
};

const assistantText = (text: string) =>
  ({
    role: "assistant",
    content: [{ type: "text", text }],
    api: "openai-completions",
    provider: "custom",
    model: "test-model",
    usage,
    stopReason: "stop",
    timestamp: 1000,
  }) as never;

const settings = (): Settings => ({
  ...DEFAULT_SETTINGS,
  baseUrl: "http://127.0.0.1:8766/v1",
  apiKey: "sk-test-local",
  model: "qwen-local-0.5b",
});

function toolNames(call: { context: Record<string, any> }): string[] {
  return (call.context.tools as Array<{ name: string }>).map((t) => t.name);
}

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  resetLocalModeCacheForTests();
  setLanguageMode("zh");
  state.execTool.mockReset();
  state.loadSettingsStrict.mockReset();
  state.installLLMFetch.mockReset();
  state.streams.length = 0;
  state.streamCount = 0;
  state.streamCalls.length = 0;
});

describe("R80④ 本地模式 · AgentEngine 实际请求", () => {
  it("开启本地模式：请求 tools 恰好是白名单 20 个（含顺序），systemPrompt 走精简版", async () => {
    localStorage.setItem("andagent.local-mode", "1");
    state.streams.push({ events: [], final: () => assistantText("你好") });

    const agent = new AgentEngine(settings());
    await agent.send("现在几点");

    expect(state.streamCalls).toHaveLength(1);
    const call = state.streamCalls[0];
    expect(toolNames(call)).toEqual([...LOCAL_MODE_TOOL_NAMES]);
    expect(toolNames(call)).toHaveLength(20);
    // 精简版不注入全量指南，也不宣称请求在本机执行
    const prompt = String(call.context.systemPrompt);
    expect(prompt).toContain("本地模式");
    expect(prompt).toContain("qwen-local-0.5b");
    expect(prompt).not.toContain("Glyphix");
    expect(prompt).not.toContain("请求发给本机");
    // 端点/模型未被开关改动
    expect(call.model.baseUrl).toBe("http://127.0.0.1:8766/v1");
    expect(call.model.id).toBe("qwen-local-0.5b");
    expect(agent.getSnapshot().error).toBeNull();
  });

  it("关闭本地模式：恢复全量工具（远超 20 个）与完整指南", async () => {
    state.streams.push({ events: [], final: () => assistantText("ok") });

    const agent = new AgentEngine(settings());
    await agent.send("你好");

    const call = state.streamCalls[0];
    const names = toolNames(call);
    expect(names.length).toBeGreaterThan(200);
    expect(names).toContain("model_switch");
    expect(names).toContain("llama_generate");
    expect(String(call.context.systemPrompt)).toContain("Glyphix");
  });

  it("开关按回合生效：第一回合全量，打开本地模式后下一回合 20 个", async () => {
    state.streams.push({ events: [], final: () => assistantText("first") });
    const agent = new AgentEngine(settings());
    await agent.send("第一回合");
    expect(toolNames(state.streamCalls[0]).length).toBeGreaterThan(200);

    localStorage.setItem("andagent.local-mode", "1");
    state.streams.push({ events: [], final: () => assistantText("second") });
    await agent.send("第二回合");
    expect(state.streamCalls).toHaveLength(2);
    expect(toolNames(state.streamCalls[1])).toEqual([...LOCAL_MODE_TOOL_NAMES]);
  });
});
