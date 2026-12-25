import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AgentEngine } from "./agent";
import { DEFAULT_SETTINGS, type Settings } from "./bridge";
import { LOCAL_MODE_TOOL_NAMES, resetLocalModeCacheForTests } from "./localMode";
import { resetLocalRouteCacheForTests } from "./localRoute";
import { SessionStore } from "./sessions";
import { setLanguageMode } from "./i18n";

// R80⑤ 集成回归：三档路由（cloud/local/auto）+ 断网自动回落 在真实 AgentEngine +
// pi-agent-core 循环里生效——本地路由改本轮 liveSettings（不改写云端设置）、自动精简
// 提示与工具 top-20、端点未就绪如实报错绝不回落云端；按回合求值。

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

const CLOUD_BASE = "https://api.example.com/v1";
const LOCAL_BASE = "http://127.0.0.1:8766/v1";
const LOCAL_TOKEN = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718";
const LOCAL_MODEL = "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf";

const cloudSettings = (): Settings => ({
  ...DEFAULT_SETTINGS,
  baseUrl: CLOUD_BASE,
  apiKey: "sk-cloud",
  model: "cloud-m",
});

const unconfiguredSettings = (): Settings => ({
  ...DEFAULT_SETTINGS,
  baseUrl: "",
  apiKey: "",
  model: "",
});

function localStatus(patch: Record<string, unknown> = {}): string {
  return JSON.stringify({
    running: true,
    port: 8766,
    baseUrl: LOCAL_BASE,
    apiKey: LOCAL_TOKEN,
    model: LOCAL_MODEL,
    sseMode: "post-generation-chunked",
    maxTokensCap: 512,
    promptTokenBudget: 1500,
    hint: "...",
    ...patch,
  });
}

function mockServer(patch: Record<string, unknown> = {}): void {
  state.execTool.mockImplementation(async (...args: unknown[]) => {
    if (args[0] === "llama_server_status") return { ok: true, result: localStatus(patch) };
    return { ok: false, result: "ERROR: unknown tool" };
  });
}

function toolNames(call: { context: Record<string, any> }): string[] {
  return (call.context.tools as Array<{ name: string }>).map((t) => t.name);
}

function uiTexts(messages: Array<{ content?: unknown }>): string[] {
  return messages.map((m) => {
    if (typeof m.content === "string") return m.content;
    if (Array.isArray(m.content)) {
      return (m.content as Array<{ type?: string; text?: string }>)
        .filter((p) => p.type === "text")
        .map((p) => p.text ?? "")
        .join("");
    }
    return "";
  });
}

function pendingStatus(): { resolve: (patch?: Record<string, unknown>) => void } {
  let resolve!: (value: { ok: boolean; result: string }) => void;
  state.execTool.mockImplementation((...args: unknown[]) => {
    if (args[0] === "llama_server_status") {
      return new Promise((r) => {
        resolve = r;
      });
    }
    return Promise.resolve({ ok: false, result: "ERROR: unknown tool" });
  });
  return {
    resolve: (patch: Record<string, unknown> = {}) => resolve({ ok: true, result: localStatus(patch) }),
  };
}

function setupSession(settings: Settings, sessionId = "s_local"): { agent: AgentEngine; uiId: string } {
  SessionStore.save(sessionId, [
    { role: "user", content: "旧问题", timestamp: Date.now() },
    assistantText("旧回复"),
  ]);
  const agent = new AgentEngine(settings);
  agent.switchSession(sessionId);
  const uiId = agent.getSnapshot().messages.filter((m) => m.role === "user")[0].id ?? "";
  return { agent, uiId };
}

function setOnline(on: boolean): void {
  Object.defineProperty(navigator, "onLine", { value: on, configurable: true });
}

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  resetLocalModeCacheForTests();
  resetLocalRouteCacheForTests();
  setLanguageMode("zh");
  setOnline(true);
  state.execTool.mockReset();
  state.loadSettingsStrict.mockReset();
  state.installLLMFetch.mockReset();
  state.streams.length = 0;
  state.streamCount = 0;
  state.streamCalls.length = 0;
});

afterEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  resetLocalModeCacheForTests();
  resetLocalRouteCacheForTests();
  setOnline(true);
});

describe("R80⑤ 三档路由 · AgentEngine 实际请求", () => {
  it("路由=local：走本机端点与 token、自动本地模式 top-20、不改写云端设置", async () => {
    localStorage.setItem("andagent.local-route", "local");
    mockServer();
    const saveSettings = vi.fn();
    (window as unknown as { AndroidBridge?: unknown }).AndroidBridge = { saveSettings };
    state.streams.push({ events: [], final: () => assistantText("你好") });

    const agent = new AgentEngine(cloudSettings());
    await agent.send("现在几点");

    expect(state.streamCalls).toHaveLength(1);
    const call = state.streamCalls[0];
    expect(call.model.baseUrl).toBe(LOCAL_BASE);
    expect(call.model.id).toBe(LOCAL_MODEL);
    expect(call.options.apiKey).toBe(LOCAL_TOKEN);
    const prompt = String(call.context.systemPrompt);
    expect(prompt).toContain("本地模式");
    expect(prompt).not.toContain("Glyphix");
    expect(toolNames(call)).toEqual([...LOCAL_MODE_TOOL_NAMES]);
    expect(toolNames(call)).toHaveLength(20);
    // 回合开始装本机端点，回合结束 finally 恢复当前云端配置的代理。
    expect(state.installLLMFetch.mock.calls).toEqual([[LOCAL_BASE], [CLOUD_BASE]]);
    expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {});
    // 只读端点状态：不写 KV / 不保存设置（本轮 liveSettings 只在内存里）
    expect(state.execTool.mock.calls.map((c) => c[0])).toEqual(["llama_server_status"]);
    expect(saveSettings).not.toHaveBeenCalled();
    expect(agent.getSnapshot().error).toBeNull();

    // 随后切回云端仍以原云端设置工作（未被本地回合改写）。
    localStorage.setItem("andagent.local-route", "cloud");
    state.streams.push({ events: [], final: () => assistantText("云端回复") });
    await agent.send("再来一次");
    expect(state.streamCalls).toHaveLength(2);
    expect(state.streamCalls[1].model.baseUrl).toBe(CLOUD_BASE);
    expect(state.streamCalls[1].model.id).toBe("cloud-m");
    expect(saveSettings).not.toHaveBeenCalled();
  });

  it("路由=cloud：不查询端点状态，走云端端点、全量工具与完整提示", async () => {
    state.streams.push({ events: [], final: () => assistantText("ok") });

    const agent = new AgentEngine(cloudSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(1);
    const call = state.streamCalls[0];
    expect(call.model.baseUrl).toBe(CLOUD_BASE);
    expect(call.model.id).toBe("cloud-m");
    expect(call.options.apiKey).toBe("sk-cloud");
    expect(toolNames(call).length).toBeGreaterThan(200);
    expect(String(call.context.systemPrompt)).toContain("Glyphix");
    expect(state.execTool).not.toHaveBeenCalled();
    expect(agent.getSnapshot().error).toBeNull();
  });

  it("路由=auto + 在线：不查询端点状态，走云端", async () => {
    localStorage.setItem("andagent.local-route", "auto");
    setOnline(true);
    state.streams.push({ events: [], final: () => assistantText("online") });

    const agent = new AgentEngine(cloudSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(1);
    expect(state.streamCalls[0].model.baseUrl).toBe(CLOUD_BASE);
    expect(state.execTool).not.toHaveBeenCalled();
    expect(agent.getSnapshot().error).toBeNull();
  });

  it("路由=auto + 离线 + 端点就绪：自动回落本地", async () => {
    localStorage.setItem("andagent.local-route", "auto");
    setOnline(false);
    mockServer();
    state.streams.push({ events: [], final: () => assistantText("offline-local") });

    const agent = new AgentEngine(cloudSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(1);
    const call = state.streamCalls[0];
    expect(call.model.baseUrl).toBe(LOCAL_BASE);
    expect(call.model.id).toBe(LOCAL_MODEL);
    expect(call.options.apiKey).toBe(LOCAL_TOKEN);
    expect(toolNames(call)).toEqual([...LOCAL_MODE_TOOL_NAMES]);
    expect(state.installLLMFetch).toHaveBeenCalledWith(LOCAL_BASE);
    expect(agent.getSnapshot().error).toBeNull();
  });

  it("路由=auto + 离线 + 端点未就绪：报错「离线」、不发起请求、不追加用户消息", async () => {
    localStorage.setItem("andagent.local-route", "auto");
    setOnline(false);
    mockServer({ running: false });
    state.streams.push({ events: [], final: () => assistantText("should-not-run") });

    const agent = new AgentEngine(cloudSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(0);
    const snap = agent.getSnapshot();
    expect(snap.error).toContain("离线");
    expect(snap.messages).toHaveLength(0);
  });

  it("路由=local + 端点未就绪：报错「本地路由已开启」、绝不回落云端", async () => {
    localStorage.setItem("andagent.local-route", "local");
    mockServer({ running: false });
    state.streams.push({ events: [], final: () => assistantText("should-not-run") });

    const agent = new AgentEngine(cloudSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(0);
    let snap = agent.getSnapshot();
    expect(snap.error).toContain("本地路由已开启");
    expect(snap.messages).toHaveLength(0);

    // 端点状态工具返回 ERROR 同样不可用
    state.execTool.mockResolvedValue({ ok: false, result: "ERROR: 设备桥不可用" });
    const agent2 = new AgentEngine(cloudSettings());
    await agent2.send("你好");
    expect(state.streamCalls).toHaveLength(0);
    snap = agent2.getSnapshot();
    expect(snap.error).toContain("本地路由已开启");
    expect(snap.messages).toHaveLength(0);
  });

  it("云端未配置 + 路由=local + 端点就绪：仍能成功发起请求（允许不配云端）", async () => {
    localStorage.setItem("andagent.local-route", "local");
    mockServer();
    state.streams.push({ events: [], final: () => assistantText("local-only") });

    const agent = new AgentEngine(unconfiguredSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(1);
    const call = state.streamCalls[0];
    expect(call.model.baseUrl).toBe(LOCAL_BASE);
    expect(call.model.id).toBe(LOCAL_MODEL);
    expect(call.options.apiKey).toBe(LOCAL_TOKEN);
    expect(agent.getSnapshot().error).toBeNull();
  });

  it("云端未配置 + 路由=cloud：保持既有「还没有连接大模型」报错", async () => {
    state.streams.push({ events: [], final: () => assistantText("should-not-run") });

    const agent = new AgentEngine(unconfiguredSettings());
    await agent.send("你好");

    expect(state.streamCalls).toHaveLength(0);
    const snap = agent.getSnapshot();
    expect(snap.error).toContain("还没有连接大模型");
    expect(snap.messages).toHaveLength(0);
    expect(state.execTool).not.toHaveBeenCalled();
  });

  it("按回合生效：第一回合云端，切到 local 后第二回合走本地端点", async () => {
    state.streams.push({ events: [], final: () => assistantText("first") });
    const agent = new AgentEngine(cloudSettings());
    await agent.send("第一回合");
    expect(state.streamCalls).toHaveLength(1);
    expect(state.streamCalls[0].model.baseUrl).toBe(CLOUD_BASE);
    expect(state.execTool).not.toHaveBeenCalled();

    localStorage.setItem("andagent.local-route", "local");
    mockServer();
    state.streams.push({ events: [], final: () => assistantText("second") });
    await agent.send("第二回合");
    expect(state.streamCalls).toHaveLength(2);
    expect(state.streamCalls[1].model.baseUrl).toBe(LOCAL_BASE);
    expect(state.streamCalls[1].model.id).toBe(LOCAL_MODEL);
    expect(state.installLLMFetch.mock.calls).toEqual([[LOCAL_BASE], [CLOUD_BASE]]);
  });

  it("local→cloud 恢复代理：本地回合结束恢复云端 baseUrl，下一回合云端不重装", async () => {
    localStorage.setItem("andagent.local-route", "local");
    mockServer();
    state.streams.push({ events: [], final: () => assistantText("本地回复") });
    const agent = new AgentEngine(cloudSettings());
    await agent.send("本地回合");
    expect(state.streamCalls).toHaveLength(1);
    expect(state.streamCalls[0].model.baseUrl).toBe(LOCAL_BASE);
    expect(state.installLLMFetch.mock.calls).toEqual([[LOCAL_BASE], [CLOUD_BASE]]);

    localStorage.setItem("andagent.local-route", "cloud");
    state.streams.push({ events: [], final: () => assistantText("云端回复") });
    await agent.send("云端回合");
    expect(state.streamCalls).toHaveLength(2);
    expect(state.streamCalls[1].model.baseUrl).toBe(CLOUD_BASE);
    // 云端回合不新增 local 安装（总调用仍 2 次）。
    expect(state.installLLMFetch.mock.calls).toEqual([[LOCAL_BASE], [CLOUD_BASE]]);
  });

  it("auto 离线回落本地 → 恢复在线切云端", async () => {
    localStorage.setItem("andagent.local-route", "auto");
    setOnline(false);
    mockServer();
    state.streams.push({ events: [], final: () => assistantText("离线本地") });
    const agent = new AgentEngine(cloudSettings());
    await agent.send("离线回合");
    expect(state.streamCalls).toHaveLength(1);
    expect(state.streamCalls[0].model.baseUrl).toBe(LOCAL_BASE);
    expect(state.installLLMFetch.mock.calls).toEqual([[LOCAL_BASE], [CLOUD_BASE]]);

    setOnline(true);
    state.streams.push({ events: [], final: () => assistantText("在线云端") });
    await agent.send("在线回合");
    expect(state.streamCalls).toHaveLength(2);
    expect(state.streamCalls[1].model.baseUrl).toBe(CLOUD_BASE);
    expect(state.installLLMFetch.mock.calls).toEqual([[LOCAL_BASE], [CLOUD_BASE]]);
  });

  it("路由查询等待期 stop 可取消", async () => {
    localStorage.setItem("andagent.local-route", "local");
    const pending = pendingStatus();
    state.streams.push({ events: [], final: () => assistantText("should-not-run") });
    const agent = new AgentEngine(cloudSettings());
    const p = agent.send("你好");
    await vi.waitFor(() => expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {}));
    expect(agent.getSnapshot().running).toBe(true);
    agent.stop();
    pending.resolve();
    await p;
    expect(state.streamCalls).toHaveLength(0);
    const snap = agent.getSnapshot();
    expect(snap.messages).toHaveLength(0);
    expect(snap.running).toBe(false);
    expect(snap.error).toBeNull();
  });

  it("路由查询等待期删除当前会话不串写", async () => {
    localStorage.setItem("andagent.local-route", "local");
    const pending = pendingStatus();
    state.streams.push({ events: [], final: () => assistantText("should-not-run") });
    const agent = new AgentEngine(cloudSettings());
    const p = agent.send("你好");
    await vi.waitFor(() => expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {}));
    const oldId = agent.getSnapshot().sessionId;
    agent.deleteSession(oldId);
    pending.resolve();
    await p;
    expect(state.streamCalls).toHaveLength(0);
    const snap = agent.getSnapshot();
    expect(snap.sessionId).not.toBe(oldId);
    expect(snap.messages).toHaveLength(0);
    expect(snap.error).toBeNull();
  });

  it("并发 send：第二个直接返回不再进入查询", async () => {
    localStorage.setItem("andagent.local-route", "local");
    const pending = pendingStatus();
    state.streams.push({ events: [], final: () => assistantText("回复") });
    const agent = new AgentEngine(cloudSettings());
    const p1 = agent.send("一");
    await vi.waitFor(() => expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {}));
    const p2 = agent.send("二");
    await p2;
    expect(state.execTool).toHaveBeenCalledTimes(1);
    pending.resolve();
    await p1;
    expect(state.streamCalls).toHaveLength(1);
    const userTexts = uiTexts(agent.getSnapshot().messages.filter((m) => m.role === "user"));
    expect(userTexts).toEqual(["一"]);
  });

  it("resendFrom：云端未配置 + 路由=local + 端点就绪 → 截断并本地重发", async () => {
    localStorage.setItem("andagent.local-route", "local");
    mockServer();
    state.streams.push({ events: [], final: () => assistantText("新回复") });
    const { agent, uiId } = setupSession(unconfiguredSettings());
    const ok = await agent.editAndResend(uiId, "新问题");
    expect(ok).toBe(true);
    expect(state.streamCalls).toHaveLength(1);
    expect(state.streamCalls[0].model.baseUrl).toBe(LOCAL_BASE);
    const texts = uiTexts(agent.getSnapshot().messages);
    expect(texts).not.toContain("旧问题");
    expect(texts).toContain("新问题");
    expect(agent.getSnapshot().error).toBeNull();
  });

  it("resendFrom：云端已配置 + 路由=local + 端点未就绪 → 不截断历史、如实报错", async () => {
    localStorage.setItem("andagent.local-route", "local");
    mockServer({ running: false });
    const { agent, uiId } = setupSession(cloudSettings());
    const ok = await agent.editAndResend(uiId, "新问题");
    expect(ok).toBe(false);
    expect(state.streamCalls).toHaveLength(0);
    const texts = uiTexts(agent.getSnapshot().messages);
    expect(texts).toContain("旧问题");
    expect(texts).toContain("旧回复");
    expect(agent.getSnapshot().error).toContain("本地路由已开启");
    const stored = SessionStore.load("s_local");
    expect(stored).toHaveLength(2);
    expect(uiTexts(stored)).toEqual(["旧问题", "旧回复"]);
  });

  it("resendFrom 路由查询等待期切换会话：返回 false、不截断任何会话、不发请求", async () => {
    localStorage.setItem("andagent.local-route", "local");
    SessionStore.save("s_local", [
      { role: "user", content: "旧问题", timestamp: Date.now() },
      assistantText("旧回复"),
    ]);
    SessionStore.save("s_other", [
      { role: "user", content: "别的会话", timestamp: Date.now() },
      assistantText("别的回复"),
    ]);
    const pending = pendingStatus();
    const agent = new AgentEngine(cloudSettings());
    agent.switchSession("s_local");
    const uiId = agent.getSnapshot().messages.filter((m) => m.role === "user")[0].id ?? "";
    const p = agent.editAndResend(uiId, "新问题");
    await vi.waitFor(() => expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {}));
    agent.switchSession("s_other");
    pending.resolve();
    expect(await p).toBe(false);
    expect(state.streamCalls).toHaveLength(0);
    const texts = uiTexts(agent.getSnapshot().messages);
    expect(texts).toContain("别的会话");
    expect(texts).toContain("别的回复");
    expect(texts).not.toContain("新问题");
    const stored = SessionStore.load("s_local");
    expect(stored).toHaveLength(2);
    expect(uiTexts(stored)).toEqual(["旧问题", "旧回复"]);
  });

  it("resendFrom 路由查询等待期另一轮 send 已启动：返回 false、不截断、不写重复", async () => {
    localStorage.setItem("andagent.local-route", "local");
    let resolveEdit!: (value: { ok: boolean; result: string }) => void;
    let statusCalls = 0;
    state.execTool.mockImplementation((...args: unknown[]) => {
      if (args[0] === "llama_server_status") {
        statusCalls++;
        if (statusCalls === 1) {
          return new Promise((r) => {
            resolveEdit = r;
          });
        }
        return Promise.resolve({ ok: true, result: localStatus() });
      }
      return Promise.resolve({ ok: false, result: "ERROR: unknown tool" });
    });
    const { agent, uiId } = setupSession(cloudSettings());
    const p1 = agent.editAndResend(uiId, "新问题");
    await vi.waitFor(() => expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {}));
    let releaseFinal!: () => void;
    const gate = new Promise<void>((r) => {
      releaseFinal = r;
    });
    state.streams.push({ events: [], final: async () => { await gate; return assistantText("并发回复"); } });
    const p2 = agent.send("另一条");
    await vi.waitFor(() => {
      expect(agent.getSnapshot().running).toBe(true);
      expect(uiTexts(agent.getSnapshot().messages)).toContain("另一条");
    });
    resolveEdit({ ok: true, result: localStatus() });
    expect(await p1).toBe(false);
    expect(state.streamCalls).toHaveLength(1);
    const texts = uiTexts(agent.getSnapshot().messages);
    expect(texts).toContain("旧问题");
    expect(texts).toContain("另一条");
    expect(texts).not.toContain("新问题");
    expect(agent.getSnapshot().error).toBeNull();
    releaseFinal();
    await p2;
    expect(agent.getSnapshot().running).toBe(false);
    expect(uiTexts(agent.getSnapshot().messages)).toContain("并发回复");
  });

  it("resendFrom 路由查询等待期另一轮编辑重发已完成：返回 false、不覆盖新历史、不额外请求", async () => {
    localStorage.setItem("andagent.local-route", "local");
    let resolveFirst!: (value: { ok: boolean; result: string }) => void;
    let statusCalls = 0;
    state.execTool.mockImplementation((...args: unknown[]) => {
      if (args[0] === "llama_server_status") {
        statusCalls++;
        if (statusCalls === 1) {
          return new Promise((r) => {
            resolveFirst = r;
          });
        }
        return Promise.resolve({ ok: true, result: localStatus() });
      }
      return Promise.resolve({ ok: false, result: "ERROR: unknown tool" });
    });
    state.streams.push({ events: [], final: () => assistantText("第二次回复") });
    const { agent, uiId } = setupSession(cloudSettings());
    const p1 = agent.editAndResend(uiId, "第一次编辑");
    await vi.waitFor(() => expect(state.execTool).toHaveBeenCalledWith("llama_server_status", {}));
    // 等待期内第二轮编辑重发完整跑完（running 已回落 false、sessionId 未变、下标 0 仍是 user）。
    expect(await agent.editAndResend(uiId, "第二次编辑")).toBe(true);
    expect(state.streamCalls).toHaveLength(1);
    resolveFirst({ ok: true, result: localStatus() });
    expect(await p1).toBe(false);
    // 首次重发不得覆盖第二轮的新历史，也不得再发一次请求。
    expect(state.streamCalls).toHaveLength(1);
    const texts = uiTexts(agent.getSnapshot().messages);
    expect(texts).toEqual(["第二次编辑", "第二次回复"]);
    expect(texts).not.toContain("第一次编辑");
    expect(agent.getSnapshot().error).toBeNull();
    expect(uiTexts(SessionStore.load("s_local"))).toEqual(["第二次编辑", "第二次回复"]);
  });

  it("resendFrom：云端已配置 + 路由=cloud → 截断历史并走云端（回归）", async () => {
    state.streams.push({ events: [], final: () => assistantText("新回复") });
    const { agent, uiId } = setupSession(cloudSettings());
    const ok = await agent.editAndResend(uiId, "新问题");
    expect(ok).toBe(true);
    expect(state.streamCalls).toHaveLength(1);
    expect(state.streamCalls[0].model.baseUrl).toBe(CLOUD_BASE);
    expect(uiTexts(agent.getSnapshot().messages)).toEqual(["新问题", "新回复"]);
    expect(agent.getSnapshot().error).toBeNull();
  });
});
