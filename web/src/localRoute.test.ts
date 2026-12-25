import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  DEFAULT_LOCAL_ROUTE_MODE,
  isOffline,
  loadLocalRouteMode,
  parseLocalRouteMode,
  parseLocalServerStatus,
  readLocalServerStatus,
  resetLocalRouteCacheForTests,
  resolveLocalRoute,
  setLocalRouteMode,
  type LocalServerInfo,
} from "./localRoute";

const mockExecTool = vi.hoisted(() => vi.fn<(name: string, args: unknown) => Promise<{ ok: boolean; result: string }>>());
vi.mock("./bridge", () => ({ execTool: mockExecTool }));

type Bridge = { kvCall?: (name: string, argsJson: string) => string };

function installBridge(kvCall?: (name: string, argsJson: string) => string): void {
  if (kvCall) {
    (window as unknown as { AndroidBridge?: Bridge }).AndroidBridge = { kvCall };
  } else {
    delete (window as unknown as { AndroidBridge?: Bridge }).AndroidBridge;
  }
}

const TOKEN = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718";
const MODEL = "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf";

function statusJson(patch: Record<string, unknown> = {}): string {
  return JSON.stringify({
    running: true,
    port: 8766,
    baseUrl: "http://127.0.0.1:8766/v1",
    apiKey: TOKEN,
    model: MODEL,
    sseMode: "post-generation-chunked",
    maxTokensCap: 512,
    promptTokenBudget: 1500,
    hint: "...",
    ...patch,
  });
}

const SERVER: LocalServerInfo = {
  baseUrl: "http://127.0.0.1:8766/v1",
  apiKey: TOKEN,
  model: MODEL,
};

beforeEach(() => {
  localStorage.clear();
  installBridge();
  resetLocalRouteCacheForTests();
  mockExecTool.mockReset();
  Object.defineProperty(navigator, "onLine", { value: true, configurable: true });
});

afterEach(() => {
  localStorage.clear();
  installBridge();
  resetLocalRouteCacheForTests();
  mockExecTool.mockReset();
  Object.defineProperty(navigator, "onLine", { value: true, configurable: true });
});

describe("R80⑤ parseLocalRouteMode", () => {
  it("接受三种合法值，trim + 小写规范化", () => {
    expect(parseLocalRouteMode("cloud")).toBe("cloud");
    expect(parseLocalRouteMode("local")).toBe("local");
    expect(parseLocalRouteMode("auto")).toBe("auto");
    expect(parseLocalRouteMode("  LOCAL ")).toBe("local");
    expect(parseLocalRouteMode("Auto")).toBe("auto");
  });

  it("非法值与非字符串一律 undefined", () => {
    expect(parseLocalRouteMode("")).toBeUndefined();
    expect(parseLocalRouteMode("offline")).toBeUndefined();
    expect(parseLocalRouteMode("local ")).toBe("local");
    expect(parseLocalRouteMode(" local mode ")).toBeUndefined();
    expect(parseLocalRouteMode(null)).toBeUndefined();
    expect(parseLocalRouteMode(undefined)).toBeUndefined();
    expect(parseLocalRouteMode(1)).toBeUndefined();
    expect(parseLocalRouteMode(true)).toBeUndefined();
    expect(parseLocalRouteMode({ mode: "local" })).toBeUndefined();
    expect(parseLocalRouteMode(["local"])).toBeUndefined();
  });
});

describe("R80⑤ loadLocalRouteMode", () => {
  it("默认 cloud；无桥读镜像；镜像非法视为读不到", () => {
    expect(DEFAULT_LOCAL_ROUTE_MODE).toBe("cloud");
    expect(loadLocalRouteMode()).toBe("cloud");

    localStorage.setItem("andagent.local-route", "local");
    expect(loadLocalRouteMode()).toBe("local");

    localStorage.setItem("andagent.local-route", "auto");
    expect(loadLocalRouteMode()).toBe("auto");

    localStorage.setItem("andagent.local-route", "bogus");
    expect(loadLocalRouteMode()).toBe("cloud");
  });

  it("原生 KV 权威：kv_get found:true value:local → 返回 local 并修镜像", () => {
    const calls: Array<{ name: string; args: Record<string, unknown> }> = [];
    installBridge((name, argsJson) => {
      calls.push({ name, args: JSON.parse(argsJson) as Record<string, unknown> });
      if (name === "kv_get") return JSON.stringify({ found: true, value: "local" });
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-route", "cloud");
    expect(loadLocalRouteMode()).toBe("local");
    expect(localStorage.getItem("andagent.local-route")).toBe("local");
    expect(calls[0]).toEqual({
      name: "kv_get",
      args: { namespace: "llm_local", key: "route_mode" },
    });
  });

  it("原生 KV found:false 时读镜像", () => {
    installBridge((name) => {
      if (name === "kv_get") return JSON.stringify({ found: false });
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-route", "auto");
    expect(loadLocalRouteMode()).toBe("auto");
  });

  it("KV 值非法/读失败/抛错 → lastKnown → 镜像 → 默认 cloud", () => {
    let kvRaw = JSON.stringify({ found: true, value: "auto" });
    installBridge((name) => {
      if (name === "kv_get") return kvRaw;
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-route", "cloud");
    expect(loadLocalRouteMode()).toBe("auto");

    // KV 返回非法值：优先最近权威值 lastKnown（auto），不是镜像 cloud
    kvRaw = JSON.stringify({ found: true, value: "bogus" });
    expect(loadLocalRouteMode()).toBe("auto");

    // KV 返回 ERROR / 非法 JSON：同样回退 lastKnown
    kvRaw = "ERROR: kv down";
    expect(loadLocalRouteMode()).toBe("auto");
    kvRaw = "not-json";
    expect(loadLocalRouteMode()).toBe("auto");

    // 桥抛错：同样回退 lastKnown
    installBridge(() => {
      throw new Error("bridge dead");
    });
    expect(loadLocalRouteMode()).toBe("auto");

    // 清掉 lastKnown 后回退镜像，再清镜像回退默认 cloud
    resetLocalRouteCacheForTests();
    localStorage.setItem("andagent.local-route", "local");
    installBridge(() => JSON.stringify({ found: true, value: "bogus" }));
    expect(loadLocalRouteMode()).toBe("local");

    localStorage.clear();
    expect(loadLocalRouteMode()).toBe("cloud");
  });

  it("KV 成功读后若后续读失败且镜像写失败，仍靠 lastKnown 返回权威值", () => {
    let kvDown = false;
    installBridge((name) => {
      if (name === "kv_get") {
        return kvDown ? "ERROR: kv down" : JSON.stringify({ found: true, value: "local" });
      }
      return "ERROR: unknown";
    });
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    try {
      expect(loadLocalRouteMode()).toBe("local");
    } finally {
      spy.mockRestore();
    }
    kvDown = true;
    expect(loadLocalRouteMode()).toBe("local");
  });
});

describe("R80⑤ setLocalRouteMode", () => {
  it("有桥：kv_set ok → true、写镜像并断言 kvCall 参数", () => {
    const calls: Array<{ name: string; args: Record<string, unknown> }> = [];
    installBridge((name, argsJson) => {
      calls.push({ name, args: JSON.parse(argsJson) as Record<string, unknown> });
      if (name === "kv_set") return JSON.stringify({ ok: true });
      return JSON.stringify({ found: false });
    });
    expect(setLocalRouteMode("local")).toBe(true);
    expect(calls).toEqual([
      {
        name: "kv_set",
        args: { namespace: "llm_local", key: "route_mode", value_json: JSON.stringify("local") },
      },
    ]);
    expect(localStorage.getItem("andagent.local-route")).toBe("local");
    expect(loadLocalRouteMode()).toBe("local");
  });

  it("有桥：kv_set ok:false → false 且镜像不变", () => {
    installBridge((name) => {
      if (name === "kv_get") return JSON.stringify({ found: true, value: "cloud" });
      if (name === "kv_set") return JSON.stringify({ ok: false });
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-route", "cloud");
    expect(setLocalRouteMode("auto")).toBe(false);
    expect(localStorage.getItem("andagent.local-route")).toBe("cloud");
    expect(loadLocalRouteMode()).toBe("cloud");
  });

  it("非法 mode → false 且不调用 kv_set、不写镜像", () => {
    const calls: string[] = [];
    installBridge((name) => {
      calls.push(name);
      return JSON.stringify({ ok: true });
    });
    expect(setLocalRouteMode("bogus" as never)).toBe(false);
    expect(calls).toEqual([]);
    expect(localStorage.getItem("andagent.local-route")).toBeNull();
  });

  it("无桥：只看镜像写入；写失败返回 false 不抛", () => {
    expect(setLocalRouteMode("auto")).toBe(true);
    expect(localStorage.getItem("andagent.local-route")).toBe("auto");
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    try {
      expect(setLocalRouteMode("local")).toBe(false);
    } finally {
      spy.mockRestore();
    }
    expect(localStorage.getItem("andagent.local-route")).toBe("auto");
  });
});

describe("R80⑤ isOffline", () => {
  it("onLine false / connection.type none 为离线", () => {
    expect(isOffline({ onLine: false })).toBe(true);
    expect(isOffline({ onLine: true })).toBe(false);
    expect(isOffline({ connection: { type: "none" } })).toBe(true);
    expect(isOffline({ onLine: true, connection: { type: "none" } })).toBe(true);
    expect(isOffline({ onLine: true, connection: { type: "wifi" } })).toBe(false);
    expect(isOffline({})).toBe(false);
  });

  it("不传参时取全局 navigator（默认在线；onLine=false 离线；无 connection 不报错）", () => {
    expect(isOffline()).toBe(false);
    Object.defineProperty(navigator, "onLine", { value: false, configurable: true });
    expect(isOffline()).toBe(true);
    Object.defineProperty(navigator, "onLine", { value: true, configurable: true });
    expect(isOffline()).toBe(false);
  });
});

describe("R80⑤ parseLocalServerStatus", () => {
  it("合法完整 JSON → 提取 baseUrl/apiKey/model", () => {
    expect(parseLocalServerStatus(statusJson())).toEqual(SERVER);
  });

  it("running 不为 true → null", () => {
    expect(parseLocalServerStatus(statusJson({ running: false }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ running: "true" }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ running: undefined }))).toBeNull();
  });

  it("model 空 / 全空格 / 超长 / 含控制字符 → null", () => {
    expect(parseLocalServerStatus(statusJson({ model: "" }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ model: "   " }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ model: "x".repeat(201) }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ model: "bad\nname" }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ model: "bad\u007fname" }))).toBeNull();
    expect(parseLocalServerStatus(statusJson({ model: 123 }))).toBeNull();
  });

  it("baseUrl 非回环 / 非 http / 端口越界 / 尾斜杠 / 带路径或 userinfo → null", () => {
    const badUrls = [
      "https://api.example.com/v1",
      "http://192.168.1.5:8766/v1",
      "http://127.0.0.1.evil.com:8766/v1",
      "http://127.0.0.1:8766/v1/",
      "http://localhost:8766/v1",
      "http://127.0.0.1:80/v1",
      "http://127.0.0.1:1023/v1",
      "http://127.0.0.1:70000/v1",
      "http://127.0.0.1:8766/v1/chat",
      "http://user:pass@127.0.0.1:8766/v1",
      "https://127.0.0.1:8766/v1",
      "http://[::1]:8766/v1",
      "",
    ];
    for (const baseUrl of badUrls) {
      expect(parseLocalServerStatus(statusJson({ baseUrl }))).toBeNull();
    }
  });

  it("apiKey 含空白/换行/空串/超 256/非字符串 → null", () => {
    const badKeys: unknown[] = [
      "",
      "has space",
      "line\nbreak",
      "tab\tkey",
      "a".repeat(257),
      "中文密钥",
      123,
      null,
    ];
    for (const apiKey of badKeys) {
      expect(parseLocalServerStatus(statusJson({ apiKey }))).toBeNull();
    }
    expect(parseLocalServerStatus(statusJson({ apiKey: "a".repeat(256) }))).not.toBeNull();
  });

  it("非 JSON / 数组 / null / 字符串 → null", () => {
    expect(parseLocalServerStatus("not-json")).toBeNull();
    expect(parseLocalServerStatus("[]")).toBeNull();
    expect(parseLocalServerStatus(JSON.stringify([{ running: true }]))).toBeNull();
    expect(parseLocalServerStatus("null")).toBeNull();
    expect(parseLocalServerStatus('"ok"')).toBeNull();
  });
});

describe("R80⑤ readLocalServerStatus", () => {
  it("execTool ok + 合法 JSON → info，且以 llama_server_status({}) 调用", async () => {
    mockExecTool.mockResolvedValue({ ok: true, result: statusJson() });
    await expect(readLocalServerStatus()).resolves.toEqual(SERVER);
    expect(mockExecTool).toHaveBeenCalledWith("llama_server_status", {});
  });

  it("ok:false / ERROR: 开头 / 非法 JSON → null", async () => {
    mockExecTool.mockResolvedValue({ ok: false, result: statusJson() });
    await expect(readLocalServerStatus()).resolves.toBeNull();

    mockExecTool.mockResolvedValue({ ok: true, result: "ERROR: 设备桥不可用" });
    await expect(readLocalServerStatus()).resolves.toBeNull();

    mockExecTool.mockResolvedValue({ ok: true, result: "not-json" });
    await expect(readLocalServerStatus()).resolves.toBeNull();
  });

  it("execTool reject → null（不抛）", async () => {
    mockExecTool.mockRejectedValue(new Error("bridge dead"));
    await expect(readLocalServerStatus()).resolves.toBeNull();
  });
});

describe("R80⑤ resolveLocalRoute", () => {
  it("cloud：返回 cloud/cloud-mode 且不调用 readServer", async () => {
    const readServer = vi.fn(async () => SERVER);
    await expect(resolveLocalRoute("cloud", { offline: true, readServer })).resolves.toEqual({
      kind: "cloud",
      reason: "cloud-mode",
    });
    expect(readServer).not.toHaveBeenCalled();
  });

  it("auto + 在线：返回 cloud/auto-online 且不调用 readServer", async () => {
    const readServer = vi.fn(async () => SERVER);
    await expect(resolveLocalRoute("auto", { offline: false, readServer })).resolves.toEqual({
      kind: "cloud",
      reason: "auto-online",
    });
    expect(readServer).not.toHaveBeenCalled();
  });

  it("local + 有 server：返回 local/local-mode 并带 server", async () => {
    const readServer = vi.fn(async () => SERVER);
    await expect(resolveLocalRoute("local", { offline: false, readServer })).resolves.toEqual({
      kind: "local",
      reason: "local-mode",
      server: SERVER,
    });
    expect(readServer).toHaveBeenCalledTimes(1);
  });

  it("local + 无 server：unavailable/local-mode-no-server，绝不返回 cloud", async () => {
    const readServer = vi.fn(async () => null);
    const decision = await resolveLocalRoute("local", { offline: false, readServer });
    expect(decision).toEqual({ kind: "unavailable", reason: "local-mode-no-server" });
    expect(decision.kind).not.toBe("cloud");
    expect(readServer).toHaveBeenCalledTimes(1);
  });

  it("auto + 离线 + 有 server：local/offline-fallback", async () => {
    const readServer = vi.fn(async () => SERVER);
    await expect(resolveLocalRoute("auto", { offline: true, readServer })).resolves.toEqual({
      kind: "local",
      reason: "offline-fallback",
      server: SERVER,
    });
    expect(readServer).toHaveBeenCalledTimes(1);
  });

  it("auto + 离线 + 无 server：unavailable/auto-offline-no-server", async () => {
    const readServer = vi.fn(async () => null);
    await expect(resolveLocalRoute("auto", { offline: true, readServer })).resolves.toEqual({
      kind: "unavailable",
      reason: "auto-offline-no-server",
    });
  });

  it("readServer 抛错按 null 处理 → unavailable", async () => {
    const readServer = vi.fn(async () => {
      throw new Error("boom");
    });
    await expect(resolveLocalRoute("local", { offline: false, readServer })).resolves.toEqual({
      kind: "unavailable",
      reason: "local-mode-no-server",
    });
    await expect(resolveLocalRoute("auto", { offline: true, readServer })).resolves.toEqual({
      kind: "unavailable",
      reason: "auto-offline-no-server",
    });
  });

  it("未知/非法 mode 按 cloud 处理且不调用 readServer", async () => {
    const readServer = vi.fn(async () => SERVER);
    await expect(resolveLocalRoute("weird" as never, { offline: true, readServer })).resolves.toEqual({
      kind: "cloud",
      reason: "cloud-mode",
    });
    expect(readServer).not.toHaveBeenCalled();
  });

  it("默认使用 readLocalServerStatus：execTool 返回合法状态时 local 可用", async () => {
    mockExecTool.mockResolvedValue({ ok: true, result: statusJson() });
    await expect(resolveLocalRoute("local", { offline: false })).resolves.toEqual({
      kind: "local",
      reason: "local-mode",
      server: SERVER,
    });
    expect(mockExecTool).toHaveBeenCalledWith("llama_server_status", {});
  });
});
