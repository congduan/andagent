import { beforeEach, describe, expect, it, vi } from "vitest";
import { AgentEngine } from "./agent";
import { DEFAULT_SETTINGS } from "./bridge";

// pi-agent-core 循环接入回归：用真实 pi-agent-core 的 runAgentLoopContinue 驱动，
// 只替换模型流（stream）与工具执行（execTool），验证事件映射到会话消息/草稿的行为。

type StreamSpec = {
  events: unknown[];
  waitAfterEvents?: () => Promise<void>;
  final: () => unknown;
};

const state = vi.hoisted(() => ({
  execTool: vi.fn<(...args: unknown[]) => Promise<{ ok: boolean; result: string }>>(),
  streams: [] as StreamSpec[],
  streamCount: 0,
  gate: { release: () => {}, wait: (): Promise<void> => Promise.resolve() },
}));

vi.mock("./bridge", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./bridge")>();
  return { ...actual, execTool: state.execTool };
});

vi.mock("./pi", async () => {
  const pac = await import("@mariozechner/pi-agent-core");
  return {
    loadPi: async () => ({
      ...pac,
      stream: () => {
        const spec = state.streams[Math.min(state.streamCount, state.streams.length - 1)];
        state.streamCount++;
        return {
          async *[Symbol.asyncIterator]() {
            for (const event of spec.events) yield event;
            if (spec.waitAfterEvents) await spec.waitAfterEvents();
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

const partialAssistant = (text: string) =>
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

const testSettings = () => ({
  ...DEFAULT_SETTINGS,
  baseUrl: "http://127.0.0.1:8000/v1",
  apiKey: "test-key",
  model: "test-model",
});

const internalMessages = (agent: AgentEngine): Array<Record<string, any>> =>
  (agent as unknown as { messages: Array<Record<string, any>> }).messages;

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  state.execTool.mockReset().mockResolvedValue({ ok: true, result: "{\"time\":\"12:00\"}" });
  state.streams.length = 0;
  state.streamCount = 0;
});

describe("AgentEngine · pi-agent-core 循环", () => {
  it("工具轮 → 工具结果 → 最终回复，消息按序落盘", async () => {
    state.streams.push(
      {
        events: [],
        final: () => assistant([{ type: "toolCall", id: "t1", name: "get_time", arguments: {} }], "toolUse", 1000),
      },
      { events: [], final: () => assistant([{ type: "text", text: "完成" }], "stop", 1001) },
    );
    const agent = new AgentEngine(testSettings());
    await agent.send("几点了");

    expect(state.execTool).toHaveBeenCalledTimes(1);
    expect(state.execTool.mock.calls[0][0]).toBe("get_time");
    const roles = internalMessages(agent).map((m) => m.role);
    expect(roles).toEqual(["user", "assistant", "toolResult", "assistant"]);
    const toolResult = internalMessages(agent)[2];
    expect(toolResult.toolCallId).toBe("t1");
    expect(toolResult.content[0].text).toContain("12:00");
    expect(toolResult.isError).toBe(false);
    expect(agent.getSnapshot().error).toBeNull();
    expect(agent.getSnapshot().running).toBe(false);
  });

  it("达到 200 轮上限停止并给出提示（不再无限循环）", async () => {
    state.streams.push({
      events: [],
      final: () => assistant([{ type: "toolCall", id: "t1", name: "get_time", arguments: {} }], "toolUse", 1000),
    });
    const agent = new AgentEngine(testSettings());
    await agent.send("一直调用");

    expect(state.execTool).toHaveBeenCalledTimes(200);
    expect(agent.getSnapshot().error).toContain("200 轮上限");
  });

  it("流式停止：保留已见文本，落 aborted 消息", async () => {
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    state.streams.push({
      events: [
        { type: "start", partial: partialAssistant("") },
        { type: "text_delta", contentIndex: 0, delta: "你好", partial: partialAssistant("你好") },
      ],
      waitAfterEvents: () => gate,
      final: () => assistant([{ type: "text", text: "你好" }], "aborted", 1000),
    });
    const agent = new AgentEngine(testSettings());
    const turn = agent.send("说句话");
    await vi.waitFor(() => {
      expect(agent.getSnapshot().messages.length).toBeGreaterThan(1);
    });
    agent.stop();
    release();
    await turn;

    const messages = internalMessages(agent);
    const last = messages[messages.length - 1];
    expect(last.role).toBe("assistant");
    expect(last.stopReason).toBe("aborted");
    expect(last.content.some((p: Record<string, any>) => p.type === "text" && p.text === "你好")).toBe(true);
    expect(agent.getSnapshot().running).toBe(false);
  });
});
