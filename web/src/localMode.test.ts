import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { BUILTIN_TOOL_NAMES } from "./agent";
import {
  LOCAL_MODE_TOOL_LIMIT,
  LOCAL_MODE_TOOL_NAMES,
  loadLocalMode,
  resetLocalModeCacheForTests,
  selectLocalModeTools,
  setLocalMode,
} from "./localMode";

type Bridge = { kvCall?: (name: string, argsJson: string) => string };
type Tool = { name: string; tag?: string };

function installBridge(kvCall?: (name: string, argsJson: string) => string): void {
  if (kvCall) {
    (window as unknown as { AndroidBridge?: Bridge }).AndroidBridge = { kvCall };
  } else {
    delete (window as unknown as { AndroidBridge?: Bridge }).AndroidBridge;
  }
}

beforeEach(() => {
  localStorage.clear();
  installBridge();
  resetLocalModeCacheForTests();
});

afterEach(() => {
  localStorage.clear();
  installBridge();
  resetLocalModeCacheForTests();
});

describe("R80④ local mode whitelist", () => {
  it("白名单恰好 20 个、无重复，且都是现有内置工具名", () => {
    expect(LOCAL_MODE_TOOL_LIMIT).toBe(20);
    expect(LOCAL_MODE_TOOL_NAMES).toHaveLength(20);
    expect(new Set(LOCAL_MODE_TOOL_NAMES).size).toBe(20);
    for (const name of LOCAL_MODE_TOOL_NAMES) {
      expect(BUILTIN_TOOL_NAMES).toContain(name);
    }
  });

  it("按白名单顺序输出、过滤未知与扩展工具、同名去重、缺失跳过", () => {
    const input: Tool[] = [
      { name: "wait", tag: "1" },
      { name: "mcp_custom", tag: "ext" },
      { name: "web_search", tag: "first" },
      { name: "get_time", tag: "t" },
      { name: "web_search", tag: "second" },
      { name: "file_read", tag: "f" },
    ];
    const out = selectLocalModeTools(input);
    expect(out.map((t) => t.name)).toEqual(["get_time", "file_read", "web_search", "wait"]);
    expect(out.find((t) => t.name === "web_search")?.tag).toBe("first");
    // 不修改入参
    expect(input.map((t) => t.name)).toEqual([
      "wait",
      "mcp_custom",
      "web_search",
      "get_time",
      "web_search",
      "file_read",
    ]);
  });

  it("空数组返回空，结果长度不超过上限", () => {
    expect(selectLocalModeTools([])).toEqual([]);
    const all = LOCAL_MODE_TOOL_NAMES.map((name) => ({ name }));
    const out = selectLocalModeTools([...all, ...all]);
    expect(out).toHaveLength(LOCAL_MODE_TOOL_LIMIT);
    expect(out.map((t) => t.name)).toEqual([...LOCAL_MODE_TOOL_NAMES]);
  });
});

describe("R80④ local mode persistence", () => {
  it("默认 false；setLocalMode(true) 镜像 localStorage 为 1 且可读回 true；false 反向", () => {
    expect(loadLocalMode()).toBe(false);
    expect(setLocalMode(true)).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
    expect(loadLocalMode()).toBe(true);
    expect(setLocalMode(false)).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("0");
    expect(loadLocalMode()).toBe(false);
  });

  it("有原生 KV：kv_get found:true value:true → true", () => {
    installBridge(() => JSON.stringify({ found: true, value: true }));
    expect(loadLocalMode()).toBe(true);
  });

  it("有原生 KV：kv_get 返回 ERROR: x 时回退 localStorage", () => {
    localStorage.setItem("andagent.local-mode", "1");
    installBridge(() => "ERROR: x");
    expect(loadLocalMode()).toBe(true);
  });

  it("有原生 KV：kv_get found:false 时回退 localStorage 镜像", () => {
    localStorage.setItem("andagent.local-mode", "1");
    installBridge(() => JSON.stringify({ found: false }));
    expect(loadLocalMode()).toBe(true);
  });

  it("有原生 KV：setLocalMode 走 kv_set（断言 namespace/key/value_json）并镜像 localStorage", () => {
    const calls: Array<{ name: string; args: Record<string, unknown> }> = [];
    installBridge((name, argsJson) => {
      calls.push({ name, args: JSON.parse(argsJson) as Record<string, unknown> });
      if (name === "kv_set") return JSON.stringify({ ok: true });
      return JSON.stringify({ found: false });
    });
    expect(setLocalMode(true)).toBe(true);
    expect(calls).toEqual([
      {
        name: "kv_set",
        args: { namespace: "llm_local", key: "local_mode", value_json: "true" },
      },
    ]);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
  });

  it("有原生 KV：kv_set 失败 → 返回 false、不写镜像，读回仍以 KV 权威值为准", () => {
    let kvValue = false;
    installBridge((name) => {
      if (name === "kv_get") return JSON.stringify({ found: true, value: kvValue });
      if (name === "kv_set") return JSON.stringify({ ok: false });
      return "ERROR: x";
    });
    localStorage.setItem("andagent.local-mode", "0");
    expect(loadLocalMode()).toBe(false);
    expect(setLocalMode(true)).toBe(false);
    // 不写镜像：避免出现「UI 勾上了但下一回合仍读 KV 旧值」的不一致
    expect(localStorage.getItem("andagent.local-mode")).toBe("0");
    expect(loadLocalMode()).toBe(false);

    // KV 有旧值 false、切换关闭方向，写失败同样返回 false 且镜像保持不变
    kvValue = true;
    localStorage.setItem("andagent.local-mode", "1");
    expect(setLocalMode(false)).toBe(false);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
    expect(loadLocalMode()).toBe(true);
  });

  it("有原生 KV：kv_set 成功 → 返回 true 并镜像 localStorage；镜像写失败不影响 KV 权威值", () => {
    installBridge((name) => {
      if (name === "kv_set") return JSON.stringify({ ok: true });
      return JSON.stringify({ found: false });
    });
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    try {
      expect(setLocalMode(true)).toBe(true);
    } finally {
      spy.mockRestore();
    }
  });

  it("无原生 KV：localStorage 写成功 → true，写失败 → false", () => {
    expect(setLocalMode(true)).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    try {
      expect(setLocalMode(false)).toBe(false);
    } finally {
      spy.mockRestore();
    }
  });

  it("Review 必修回归：KV 写成功但镜像写失败，后续 kv_get 失败仍读回刚保存的 true", () => {
    let kvValue = false;
    let kvDown = false;
    installBridge((name, argsJson) => {
      if (name === "kv_get") {
        return kvDown ? "ERROR: kv unavailable" : JSON.stringify({ found: true, value: kvValue });
      }
      if (name === "kv_set") {
        kvValue = (JSON.parse(argsJson) as { value_json: string }).value_json === "true";
        return JSON.stringify({ ok: true });
      }
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-mode", "0");
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    try {
      expect(setLocalMode(true)).toBe(true);
      // 镜像写失败：旧镜像保持 "0"
      expect(localStorage.getItem("andagent.local-mode")).toBe("0");
    } finally {
      spy.mockRestore();
    }
    // 镜像仍是旧值 "0" 且 kv_get 立即失败：必须靠最近权威值返回 true（不能静默读旧镜像）
    kvDown = true;
    expect(localStorage.getItem("andagent.local-mode")).toBe("0");
    expect(loadLocalMode()).toBe(true);
    // KV 恢复后可读到权威值 true，并顺手修复过期镜像
    kvDown = false;
    expect(loadLocalMode()).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
    // 镜像再被清成旧值时，KV 读成功也会修回来
    localStorage.setItem("andagent.local-mode", "0");
    expect(loadLocalMode()).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
    // 同页内再切成关闭同样适用
    expect(setLocalMode(false)).toBe(true);
    kvDown = true;
    expect(loadLocalMode()).toBe(false);
  });

  it("KV 读成功时修复过期镜像（镜像 0 而 KV 为 true → 镜像被改为 1）", () => {
    installBridge((name) => {
      if (name === "kv_get") return JSON.stringify({ found: true, value: true });
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-mode", "0");
    expect(loadLocalMode()).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
  });

  it("KV 值非布尔（如 \"true\" 字符串）视为非法数据，按回退链读镜像而非静默当关闭", () => {
    installBridge((name) => {
      if (name === "kv_get") return JSON.stringify({ found: true, value: "true" });
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-mode", "1");
    expect(loadLocalMode()).toBe(true);
    localStorage.setItem("andagent.local-mode", "0");
    expect(loadLocalMode()).toBe(false);
  });

  it("KV 返回非法 JSON / 抛错 / 非对象时不抛异常，按回退链取值", () => {
    installBridge((name) => {
      if (name === "kv_get") return "not-json";
      return "ERROR: unknown";
    });
    localStorage.setItem("andagent.local-mode", "1");
    expect(loadLocalMode()).toBe(true);

    installBridge(() => {
      throw new Error("bridge dead");
    });
    expect(loadLocalMode()).toBe(true);
    expect(setLocalMode(true)).toBe(false);

    installBridge(() => JSON.stringify("ok"));
    expect(loadLocalMode()).toBe(true);
  });
});
