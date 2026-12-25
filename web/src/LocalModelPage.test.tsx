import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { setLanguageMode } from "./i18n";

const mocks = vi.hoisted(() => ({ execTool: vi.fn() }));
vi.mock("./bridge", () => ({ execTool: mocks.execTool }));

import { LocalModelPage } from "./LocalModelPage";
import { resetLocalModeCacheForTests } from "./localMode";
import { resetLocalRouteCacheForTests } from "./localRoute";

const RECOMMENDED = "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf";

type StatusPatch = Partial<{
  loaded: string;
  busy: boolean;
  totalMemoryBytes: number;
  availableMemoryBytes: number;
  downloadName: string;
  downloadBytes: number;
  downloadTotalBytes: number;
  models: Array<{ name: string; bytes: number }>;
}>;

function statusJson(patch: StatusPatch = {}): string {
  return JSON.stringify({
    loaded: "",
    busy: false,
    totalMemoryBytes: 8 * 1024 * 1024 * 1024,
    availableMemoryBytes: 2 * 1024 * 1024 * 1024,
    recommendedName: RECOMMENDED,
    recommendedUrl: "https://example.invalid/model.gguf",
    downloadName: "",
    downloadBytes: 0,
    downloadTotalBytes: -1,
    models: [],
    ...patch,
  });
}

const TWO_MODELS = [
  { name: "a.gguf", bytes: 400 * 1024 * 1024 },
  { name: "b.gguf", bytes: 1024 },
];

beforeEach(() => {
  localStorage.clear();
  setLanguageMode("zh");
  mocks.execTool.mockReset();
  resetLocalModeCacheForTests();
  resetLocalRouteCacheForTests();
});

afterEach(() => {
  cleanup();
  mocks.execTool.mockReset();
  localStorage.clear();
  resetLocalModeCacheForTests();
  resetLocalRouteCacheForTests();
});

describe("LocalModelPage", () => {
  it("进入即读取状态并渲染已加载模型、内存与模型列表", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") {
        return { ok: true, result: statusJson({ loaded: "a.gguf", models: TWO_MODELS }) };
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf · 已加载")).toBeTruthy());
    expect(screen.getByText(RECOMMENDED)).toBeTruthy();
    expect(screen.getByText("2.0 GB / 8.0 GB")).toBeTruthy();
    expect(screen.getByText("400.0 MB")).toBeTruthy();
    expect(screen.getByText("1.0 KB")).toBeTruthy();
    expect(mocks.execTool).toHaveBeenCalledWith("llama_status", {});
    // 诚实边界：路由、端点限制（非逐 token / 忽略 tools / 不改写云端配置）必须在页面上可见
    expect(screen.getByText(/不是逐 token/)).toBeTruthy();
    expect(screen.getByText(/三档路由/)).toBeTruthy();
  });

  it("未加载模型时提示未加载、生成按钮禁用、空列表提示", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("尚未加载模型")).toBeTruthy());
    expect(screen.getByText("还没有本地模型，先下载推荐模型")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "卸载" })).toBeNull();
    const gen = screen.getByRole("button", { name: "生成" }) as HTMLButtonElement;
    expect(gen.disabled).toBe(true);
  });

  it("下载推荐模型：调用 llama_model_download({})，飞行中禁用并按 status 展示真实进度", async () => {
    let started = false;
    let resolveDownload: (v: { ok: boolean; result: string }) => void = () => {};
    const pending = new Promise<{ ok: boolean; result: string }>((resolve) => {
      resolveDownload = resolve;
    });
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") {
        return {
          ok: true,
          result: statusJson(started ? {
            downloadName: RECOMMENDED,
            downloadBytes: 100 * 1024 * 1024,
            downloadTotalBytes: 400 * 1024 * 1024,
          } : {}),
        };
      }
      if (name === "llama_model_download") {
        started = true;
        return pending;
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage pollMs={10} />);
    await waitFor(() => expect(screen.getByText(RECOMMENDED)).toBeTruthy());

    fireEvent.click(screen.getByRole("button", { name: "下载推荐模型" }));
    await waitFor(() => {
      expect(mocks.execTool).toHaveBeenCalledWith("llama_model_download", {});
    });
    const busyBtn = screen.getByRole("button", { name: "正在下载…" }) as HTMLButtonElement;
    expect(busyBtn.disabled).toBe(true);
    await waitFor(() => expect(screen.getByText(`正在下载 ${RECOMMENDED} · 已下载 100.0 MB / 400.0 MB`)).toBeTruthy());

    resolveDownload({ ok: true, result: `OK: 已下载 ${RECOMMENDED} (419430400 字节)` });
    await waitFor(() => expect(screen.getByRole("button", { name: "下载推荐模型" })).toBeTruthy());
    expect(screen.getByText(`已下载 ${RECOMMENDED} (419430400 字节)`)).toBeTruthy();
    // 状态被多次轮询（≥ mount 一次 + 轮询 + 结束回读）
    const statusCalls = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    expect(statusCalls).toBeGreaterThanOrEqual(3);
  });

  it("加载模型：调用 llama_load({name}) 并回读状态刷新为已加载", async () => {
    let loaded = "";
    mocks.execTool.mockImplementation(async (name: string, args: { name?: string }) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ loaded, models: TWO_MODELS }) };
      if (name === "llama_load") {
        loaded = args?.name ?? "";
        return { ok: true, result: `OK: 已加载 ${loaded}；上下文 2048；线程 4` };
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf")).toBeTruthy());
    fireEvent.click(screen.getAllByRole("button", { name: "加载" })[0]);
    await waitFor(() => expect(mocks.execTool).toHaveBeenCalledWith("llama_load", { name: "a.gguf" }));
    await waitFor(() => expect(screen.getByText("a.gguf · 已加载")).toBeTruthy());
    expect(screen.getByText("已加载 a.gguf；上下文 2048；线程 4")).toBeTruthy();
  });

  it("卸载按钮只在已加载模型行出现，点击调用 llama_unload({})", async () => {
    let loaded = "a.gguf";
    mocks.execTool.mockImplementation(async (name: string, args: { name?: string }) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ loaded, models: TWO_MODELS }) };
      if (name === "llama_load") {
        loaded = args?.name ?? "";
        return { ok: true, result: `OK: 已加载 ${loaded}` };
      }
      if (name === "llama_unload") {
        loaded = "";
        return { ok: true, result: "OK: 模型已卸载" };
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf · 已加载")).toBeTruthy());
    const unloadButtons = screen.getAllByRole("button", { name: "卸载" });
    expect(unloadButtons.length).toBe(1);
    fireEvent.click(unloadButtons[0]);
    await waitFor(() => expect(mocks.execTool).toHaveBeenCalledWith("llama_unload", {}));
    await waitFor(() => expect(screen.getByText("尚未加载模型")).toBeTruthy());
  });

  it("删除需页面内二次确认：第一次点击不调工具，第二次才调 llama_model_delete", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ models: TWO_MODELS }) };
      if (name === "llama_model_delete") return { ok: true, result: "OK: 已删除 a.gguf" };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf")).toBeTruthy());
    const deletes = screen.getAllByRole("button", { name: "删除" });
    expect(deletes.length).toBe(2);
    fireEvent.click(deletes[0]);
    expect(mocks.execTool).not.toHaveBeenCalledWith("llama_model_delete", expect.anything());
    expect(screen.getByRole("button", { name: "确认删除" })).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "确认删除" }));
    await waitFor(() => expect(mocks.execTool).toHaveBeenCalledWith("llama_model_delete", { name: "a.gguf" }));
    await waitFor(() => expect(screen.getByText("已删除 a.gguf")).toBeTruthy());
  });

  it("删除确认后点取消不删除", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ models: TWO_MODELS }) };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf")).toBeTruthy());
    fireEvent.click(screen.getAllByRole("button", { name: "删除" })[0]);
    fireEvent.click(screen.getByRole("button", { name: "取消" }));
    expect(screen.queryByRole("button", { name: "确认删除" })).toBeNull();
    expect(mocks.execTool).not.toHaveBeenCalledWith("llama_model_delete", expect.anything());
  });

  it("生成测试：已加载时调用 llama_generate 并展示文本与速度", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ loaded: "a.gguf", models: TWO_MODELS }) };
      if (name === "llama_generate") {
        return { ok: true, result: JSON.stringify({ text: "你好，世界", tokens: 20, tokensPerSecond: 5.04 }) };
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf · 已加载")).toBeTruthy());
    fireEvent.change(screen.getByPlaceholderText(/翻译成英文/), { target: { value: "你好" } });
    const run = screen.getByRole("button", { name: "生成" }) as HTMLButtonElement;
    expect(run.disabled).toBe(false);
    fireEvent.click(run);
    await waitFor(() => expect(mocks.execTool).toHaveBeenCalledWith("llama_generate", { prompt: "你好", max_tokens: 128 }));
    await waitFor(() => expect(screen.getByText("你好，世界")).toBeTruthy());
    expect(screen.getByText("20 tokens · 5.0 tok/s")).toBeTruthy();
  });

  it("下载失败时上屏剥掉 ERROR: 前缀的原因", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      if (name === "llama_model_download") return { ok: false, result: "ERROR: HTTP 403 Forbidden" };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage pollMs={10} />);
    await waitFor(() => expect(screen.getByText(RECOMMENDED)).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "下载推荐模型" }));
    await waitFor(() => expect(screen.getByText("HTTP 403 Forbidden")).toBeTruthy());
    expect(screen.queryByText(/^ERROR:/)).toBeNull();
  });

  it("状态读取失败时展示错误且不崩溃", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: false, result: "ERROR: 设备桥不可用" };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("设备桥不可用")).toBeTruthy());
    expect(screen.getByText("读取状态失败")).toBeTruthy();
  });

  it("外部忙态（status.busy=true）：展示忙提示、动作按钮全禁用且不触发工具，刷新仍可用", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") {
        return { ok: true, result: statusJson({ loaded: "a.gguf", busy: true, models: TWO_MODELS }) };
      }
      return { ok: true, result: "OK: 不应被调用" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("本地模型正在执行任务，请等待完成")).toBeTruthy());
    const download = screen.getByRole("button", { name: "下载推荐模型" }) as HTMLButtonElement;
    const unload = screen.getByRole("button", { name: "卸载" }) as HTMLButtonElement;
    const del = screen.getAllByRole("button", { name: "删除" })[0] as HTMLButtonElement;
    const gen = screen.getByRole("button", { name: "生成" }) as HTMLButtonElement;
    for (const btn of [download, unload, del, gen]) expect(btn.disabled).toBe(true);
    fireEvent.click(unload);
    fireEvent.click(del);
    expect(mocks.execTool).not.toHaveBeenCalledWith("llama_unload", expect.anything());
    expect(mocks.execTool).not.toHaveBeenCalledWith("llama_model_delete", expect.anything());
    // 外部忙态下刷新按钮仍可用，用来查询任务是否结束
    const refresh = screen.getByRole("button", { name: "刷新状态" }) as HTMLButtonElement;
    expect(refresh.disabled).toBe(false);
    const before = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    fireEvent.click(refresh);
    await waitFor(() => {
      const after = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
      expect(after).toBeGreaterThan(before);
    });
  });

  it("加载飞行中按钮切「加载中…」并禁用，仅目标行生效", async () => {
    let resolveLoad: (v: { ok: boolean; result: string }) => void = () => {};
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ models: TWO_MODELS }) };
      if (name === "llama_load") {
        return new Promise<{ ok: boolean; result: string }>((resolve) => {
          resolveLoad = resolve;
        });
      }
      if (name === "llama_unload") return { ok: true, result: "OK: 模型已卸载" };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf")).toBeTruthy());
    fireEvent.click(screen.getAllByRole("button", { name: "加载" })[0]);
    await waitFor(() => expect(screen.getByRole("button", { name: "加载中…" })).toBeTruthy());
    const loading = screen.getByRole("button", { name: "加载中…" }) as HTMLButtonElement;
    expect(loading.disabled).toBe(true);
    // 非目标行仍显示「加载」但同样禁用
    const other = screen.getByRole("button", { name: "加载" }) as HTMLButtonElement;
    expect(other.disabled).toBe(true);
    resolveLoad({ ok: true, result: "OK: 已加载 a.gguf；上下文 2048；线程 4" });
    await waitFor(() => expect(screen.getByRole("button", { name: "加载" })).toBeTruthy());
    expect(screen.queryByRole("button", { name: "加载中…" })).toBeNull();
  });

  it("卸载后停止进度轮询（不泄漏定时器）", async () => {
    let started = false;
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") {
        return { ok: true, result: statusJson(started ? { downloadName: RECOMMENDED, downloadBytes: 1024 } : {}) };
      }
      if (name === "llama_model_download") {
        started = true;
        return new Promise(() => {});
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    const view = render(<LocalModelPage pollMs={10} />);
    await waitFor(() => expect(screen.getByText(RECOMMENDED)).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "下载推荐模型" }));
    await waitFor(() => expect(screen.getByText("正在下载…")).toBeTruthy());
    await new Promise((r) => setTimeout(r, 40));
    view.unmount();
    const afterUnmount = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    await new Promise((r) => setTimeout(r, 60));
    const later = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    expect(later).toBe(afterUnmount);
  });

  it("空闲时不反复轮询：仅在挂载时读一次状态", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage pollMs={10} />);
    await waitFor(() => expect(screen.getByText("尚未加载模型")).toBeTruthy());
    await new Promise((r) => setTimeout(r, 60));
    const calls = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    expect(calls).toBe(1);
  });

  it("下载飞行中「刷新状态」仍可点击并重新查询状态（页面不锁死）", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      if (name === "llama_model_download") return new Promise<{ ok: boolean; result: string }>(() => {});
      return { ok: false, result: "ERROR: 未知工具" };
    });
    // pollMs 拉长到 100s，确保下方状态请求增量只可能来自手动刷新
    render(<LocalModelPage pollMs={100000} />);
    await waitFor(() => expect(screen.getByText(RECOMMENDED)).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "下载推荐模型" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "正在下载…" })).toBeTruthy());
    const refresh = screen.getByRole("button", { name: "刷新状态" }) as HTMLButtonElement;
    expect(refresh.disabled).toBe(false);
    const before = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    fireEvent.click(refresh);
    await waitFor(() => {
      const after = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
      expect(after).toBeGreaterThan(before);
    });
  });

  it("状态返回不可解析时上屏「读取状态失败」", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: "OK: hello" };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("读取状态失败")).toBeTruthy());
    expect(screen.getByText("OK: hello")).toBeTruthy();
  });

  it("生成结果不可解析时上屏「生成结果无法解析」", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ loaded: "a.gguf", models: TWO_MODELS }) };
      if (name === "llama_generate") return { ok: true, result: "OK: 无内容" };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf · 已加载")).toBeTruthy());
    fireEvent.change(screen.getByPlaceholderText(/翻译成英文/), { target: { value: "你好" } });
    fireEvent.click(screen.getByRole("button", { name: "生成" }));
    await waitFor(() => expect(screen.getByText("生成结果无法解析")).toBeTruthy());
  });

  it("本地模式开关：默认未勾选，点击后勾选并写 localStorage 为 1，再次点击恢复 0", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    const box = screen.getByRole("checkbox", { name: /开启本地模式/ }) as HTMLInputElement;
    expect(box.checked).toBe(false);
    fireEvent.click(box);
    expect(box.checked).toBe(true);
    expect(localStorage.getItem("andagent.local-mode")).toBe("1");
    fireEvent.click(box);
    expect(box.checked).toBe(false);
    expect(localStorage.getItem("andagent.local-mode")).toBe("0");
  });

  it("本地模式开关：localStorage 写入失败时不翻转并展示保存失败", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    const spy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("quota");
    });
    try {
      render(<LocalModelPage />);
      const box = screen.getByRole("checkbox", { name: /开启本地模式/ }) as HTMLInputElement;
      fireEvent.click(box);
      expect(box.checked).toBe(false);
      expect(screen.getByText("保存本地模式开关失败，请重试")).toBeTruthy();
    } finally {
      spy.mockRestore();
    }
  });

  it("本地模式开关：有原生 KV 桥时以 KV 为权威（初值来自 kv_get、点击走 kv_set、失败时不翻转）", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    let kvValue = true;
    let kvOk = true;
    const calls: Array<{ name: string; args: Record<string, unknown> }> = [];
    const w = window as unknown as { AndroidBridge?: unknown };
    const previous = w.AndroidBridge;
    w.AndroidBridge = {
      kvCall: (name: string, argsJson: string) => {
        const args = JSON.parse(argsJson) as Record<string, unknown>;
        calls.push({ name, args });
        if (name === "kv_get") return JSON.stringify({ found: true, value: kvValue });
        if (name === "kv_set") {
          if (!kvOk) return JSON.stringify({ ok: false });
          kvValue = args.value_json === "true";
          return JSON.stringify({ ok: true });
        }
        return "ERROR: unknown";
      },
    };
    try {
      render(<LocalModelPage />);
      const box = screen.getByRole("checkbox", { name: /开启本地模式/ }) as HTMLInputElement;
      // 初值来自 KV（true），不是 localStorage
      expect(box.checked).toBe(true);
      expect(localStorage.getItem("andagent.local-mode")).toBe("1");
      // 关闭：走 kv_set，成功翻转
      fireEvent.click(box);
      expect(box.checked).toBe(false);
      expect(calls.filter((c) => c.name === "kv_set").pop()?.args).toEqual({
        namespace: "llm_local",
        key: "local_mode",
        value_json: "false",
      });
      expect(localStorage.getItem("andagent.local-mode")).toBe("0");
      // kv_set 失败：不翻转 + 展示错误
      kvOk = false;
      fireEvent.click(box);
      expect(box.checked).toBe(false);
      expect(screen.getByText("保存本地模式开关失败，请重试")).toBeTruthy();
    } finally {
      if (previous === undefined) delete w.AndroidBridge;
      else w.AndroidBridge = previous;
    }
  });

  it("三档路由 UI：默认云端选中，三个选项都渲染", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    const cloud = screen.getByRole("radio", { name: "云端大模型（默认）" }) as HTMLInputElement;
    const local = screen.getByRole("radio", { name: "本地小模型（隐私模式）" }) as HTMLInputElement;
    const auto = screen.getByRole("radio", { name: "断网自动回落本地" }) as HTMLInputElement;
    expect(cloud.checked).toBe(true);
    expect(local.checked).toBe(false);
    expect(auto.checked).toBe(false);
  });

  it("三档路由：无原生桥时点击「本地小模型」写镜像且无错误", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    render(<LocalModelPage />);
    const local = screen.getByRole("radio", { name: "本地小模型（隐私模式）" }) as HTMLInputElement;
    fireEvent.click(local);
    expect(local.checked).toBe(true);
    expect(localStorage.getItem("andagent.local-route")).toBe("local");
    expect(screen.queryByText("保存路由模式失败，请重试")).toBeNull();
  });

  it("三档路由：有原生 KV 桥时以 KV 为权威（初值来自 kv_get，点击走 kv_set）", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    const calls: Array<{ name: string; args: Record<string, unknown> }> = [];
    const w = window as unknown as { AndroidBridge?: unknown };
    const previous = w.AndroidBridge;
    w.AndroidBridge = {
      kvCall: (name: string, argsJson: string) => {
        const args = JSON.parse(argsJson) as Record<string, unknown>;
        calls.push({ name, args });
        if (name === "kv_get") return JSON.stringify({ found: true, value: "auto" });
        if (name === "kv_set") return JSON.stringify({ ok: true });
        return "ERROR: unknown";
      },
    };
    try {
      render(<LocalModelPage />);
      const auto = screen.getByRole("radio", { name: "断网自动回落本地" }) as HTMLInputElement;
      expect(auto.checked).toBe(true);
      fireEvent.click(screen.getByRole("radio", { name: "本地小模型（隐私模式）" }));
      expect(calls.filter((c) => c.name === "kv_set").pop()?.args).toEqual({
        namespace: "llm_local",
        key: "route_mode",
        value_json: JSON.stringify("local"),
      });
      expect(localStorage.getItem("andagent.local-route")).toBe("local");
    } finally {
      if (previous === undefined) delete w.AndroidBridge;
      else w.AndroidBridge = previous;
    }
  });

  it("三档路由：kv_set 失败时展示保存失败且选中项不变", async () => {
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson() };
      return { ok: false, result: "ERROR: 未知工具" };
    });
    const w = window as unknown as { AndroidBridge?: unknown };
    const previous = w.AndroidBridge;
    w.AndroidBridge = {
      kvCall: (name: string) => {
        if (name === "kv_get") return JSON.stringify({ found: true, value: "cloud" });
        if (name === "kv_set") return JSON.stringify({ ok: false });
        return "ERROR: unknown";
      },
    };
    try {
      render(<LocalModelPage />);
      const cloud = screen.getByRole("radio", { name: "云端大模型（默认）" }) as HTMLInputElement;
      expect(cloud.checked).toBe(true);
      fireEvent.click(screen.getByRole("radio", { name: "本地小模型（隐私模式）" }));
      expect(cloud.checked).toBe(true);
      expect(screen.getByText("保存路由模式失败，请重试")).toBeTruthy();
      expect(localStorage.getItem("andagent.local-route")).not.toBe("local");
    } finally {
      if (previous === undefined) delete w.AndroidBridge;
      else w.AndroidBridge = previous;
    }
  });

  it("动作结束时组件已卸载：不再追加状态请求", async () => {
    let resolveLoad: (v: { ok: boolean; result: string }) => void = () => {};
    mocks.execTool.mockImplementation(async (name: string) => {
      if (name === "llama_status") return { ok: true, result: statusJson({ models: TWO_MODELS }) };
      if (name === "llama_load") {
        return new Promise<{ ok: boolean; result: string }>((resolve) => {
          resolveLoad = resolve;
        });
      }
      return { ok: false, result: "ERROR: 未知工具" };
    });
    const view = render(<LocalModelPage />);
    await waitFor(() => expect(screen.getByText("a.gguf")).toBeTruthy());
    fireEvent.click(screen.getAllByRole("button", { name: "加载" })[0]);
    await waitFor(() => expect(screen.getByRole("button", { name: "加载中…" })).toBeTruthy());
    const beforeUnmount = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    view.unmount();
    resolveLoad({ ok: true, result: "OK: 已加载 a.gguf" });
    await new Promise((r) => setTimeout(r, 30));
    const after = mocks.execTool.mock.calls.filter((c) => c[0] === "llama_status").length;
    expect(after).toBe(beforeUnmount);
  });
});
