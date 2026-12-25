import { beforeEach, describe, expect, it, vi } from "vitest";
import { AgentEngine } from "./agent";
import { DEFAULT_SETTINGS, type Settings } from "./bridge";

// R151 review 必修回归（F1/F2/F3/F7）：对话内 model_switch 在真实 pi-agent-core 循环里的生效链——
// 同一回合下一轮请求必须走新端点/新 key（含 LLM fetch 代理端点重装），图像能力与系统提示纠正每轮求值，
// 原生已切换但运行配置刷新失败时如实报错并停止后续请求。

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
        // model 对象会被热切换就地改写（Object.assign，pi 每轮读同一对象），
        // context.messages 也会随回合推进变化——这里按调用时刻快照，才能断言每一轮实际发出的配置。
        state.streamCalls.push({
          model: { ...model, input: Array.isArray(model.input) ? [...(model.input as string[])] : model.input },
          context: { ...context, messages: JSON.parse(JSON.stringify(context.messages ?? [])) },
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

const assistant = (content: unknown[], stopReason: string, timestamp = 1000) =>
  ({
    role: "assistant",
    content,
    api: "openai-completions",
    provider: "custom",
    model: "test-model",
    usage,
    stopReason,
    timestamp,
  }) as never;

const startSettings = (): Settings => ({
  ...DEFAULT_SETTINGS,
  baseUrl: "http://127.0.0.1:8000/v1",
  apiKey: "sk-test-old",
  model: "test-model",
});

const freshSettings = (): Settings => ({
  ...DEFAULT_SETTINGS,
  baseUrl: "https://api.z.ai/api/paas/v4",
  apiKey: "sk-test-new",
  model: "glm-4.7",
});

const switchOk = JSON.stringify({
  ok: true,
  action: "switch",
  switched: true,
  nickname: "glm",
  model: "glm-4.7",
  baseUrlMasked: "https://api.z.ai/**",
  previousSavedAs: "prev-test-model",
  note: "",
});

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  state.execTool.mockReset();
  state.loadSettingsStrict.mockReset();
  state.installLLMFetch.mockReset();
  state.streams.length = 0;
  state.streamCount = 0;
  state.streamCalls.length = 0;
});

describe("R151 model_switch · 同回合热切换生效链", () => {
  it("切换后第二轮请求用新端点/新 key，重装 LLM 代理，宿主与提示词逐轮同步", async () => {
    state.streams.push(
      { events: [], final: () => assistant([{ type: "toolCall", id: "ms1", name: "model_switch", arguments: { action: "switch", target: "glm" } }], "toolUse", 1000) },
      { events: [], final: () => assistant([{ type: "text", text: "已切换完成" }], "stop", 1001) },
    );
    state.execTool.mockResolvedValue({ ok: true, result: switchOk });
    state.loadSettingsStrict.mockReturnValue(freshSettings());

    const agent = new AgentEngine(startSettings());
    const listener = vi.fn();
    agent.setSettingsListener(listener);
    await agent.send("换 glm 跑这个任务");

    // 两轮请求都发出（工具轮 + 最终回复）
    expect(state.streamCalls).toHaveLength(2);
    const first = state.streamCalls[0];
    const second = state.streamCalls[1];

    // F1: 跨端点切换后 LLM fetch 代理端点重装为新 baseUrl（否则请求落到裸 fetch 会 CORS 失败）
    expect(state.installLLMFetch).toHaveBeenCalledWith("https://api.z.ai/api/paas/v4");

    // 第二轮请求就地更新后的 model 对象 + 新 key
    expect(first.model.baseUrl).toBe("http://127.0.0.1:8000/v1");
    expect(first.model.id).toBe("test-model");
    expect(second.model.baseUrl).toBe("https://api.z.ai/api/paas/v4");
    expect(second.model.id).toBe("glm-4.7");
    expect(second.options.apiKey).toBe("sk-test-new");
    expect(first.options.apiKey).toBe("sk-test-old");

    // F2: 宿主（App）收到新设置，设置页草稿不会再用旧三元组
    expect(listener).toHaveBeenCalledTimes(1);
    expect(listener.mock.calls[0][0].model).toBe("glm-4.7");
    expect(listener.mock.calls[0][0].baseUrl).toBe("https://api.z.ai/api/paas/v4");

    // F3: 第一轮无纠正说明；切换后第二轮最前面注入一条 user 纠正说明（只发给模型）
    const firstMsgs = first.context.messages as Array<{ role: string; content: unknown }>;
    expect(JSON.stringify(firstMsgs)).not.toMatch(/本轮中途已切换模型|switched mid-turn/);
    const secondMsgs = second.context.messages as Array<{ role: string; content: unknown }>;
    expect(secondMsgs[0].role).toBe("user");
    expect(String(secondMsgs[0].content)).toMatch(/本轮中途已切换模型|switched mid-turn/);
    expect(String(secondMsgs[0].content)).toContain("glm-4.7");
    // 说明只进 LLM 上下文，不进会话消息（会话消息里仍是 user/assistant/toolResult 结构）
    const persisted = (agent as unknown as { messages: Array<{ role: string }> }).messages.map((m) => m.role);
    expect(persisted).toEqual(["user", "assistant", "toolResult", "assistant"]);

    expect(agent.getSnapshot().error).toBeNull();
  });

  it("同回合切到视觉模型后，图像能力按当前模型每轮求值", async () => {
    state.streams.push(
      { events: [], final: () => assistant([{ type: "toolCall", id: "ms1", name: "model_switch", arguments: { action: "switch", target: "glm" } }], "toolUse", 1000) },
      { events: [], final: () => assistant([{ type: "text", text: "ok" }], "stop", 1001) },
    );
    state.execTool.mockResolvedValue({ ok: true, result: switchOk });
    // glm-4v 命中 visionCapable 启发式；起始 test-model 不命中
    state.loadSettingsStrict.mockReturnValue({ ...freshSettings(), model: "glm-4v" });

    const agent = new AgentEngine(startSettings());
    await agent.send("换 glm 看图");
    expect(state.streamCalls).toHaveLength(2);
    expect(state.streamCalls[0].model.input).toEqual(["text"]);
    expect(state.streamCalls[1].model.input).toEqual(["text", "image"]);
  });

  it("F7: 原生已切换但运行配置刷新失败 → 工具报错、不发后续请求、error 如实报告", async () => {
    state.streams.push(
      { events: [], final: () => assistant([{ type: "toolCall", id: "ms1", name: "model_switch", arguments: { action: "switch", target: "glm" } }], "toolUse", 1000) },
      { events: [], final: () => assistant([{ type: "text", text: "不应发生" }], "stop", 1001) },
    );
    state.execTool.mockResolvedValue({ ok: true, result: switchOk });
    state.loadSettingsStrict.mockReturnValue(null);

    const agent = new AgentEngine(startSettings());
    const listener = vi.fn();
    agent.setSettingsListener(listener);
    await agent.send("换 glm");

    // 不再用旧配置发起第二轮请求
    expect(state.streamCalls).toHaveLength(1);
    // 不通知宿主、不重装代理（设置没刷新成功）
    expect(listener).not.toHaveBeenCalled();
    expect(state.installLLMFetch).not.toHaveBeenCalled();
    // 工具结果如实标错
    const messages = (agent as unknown as { messages: Array<{ role: string; isError?: boolean; content?: unknown }> }).messages;
    const toolResult = messages.find((m) => m.role === "toolResult");
    expect(toolResult?.isError).toBe(true);
    expect(JSON.stringify(toolResult?.content)).toMatch(/运行配置刷新失败|refreshing the runtime configuration failed/);
    // 回合级 error 也如实给出
    expect(agent.getSnapshot().error).toMatch(/运行配置刷新失败|refreshing the runtime configuration failed/);
    expect(agent.getSnapshot().running).toBe(false);
  });
});
