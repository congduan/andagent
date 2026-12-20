import { afterEach, describe, expect, it, vi } from "vitest";
import { __internal, execTool } from "./bridge";

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  delete window.AndroidBridge;
});

describe("tool bridge timeout", () => {
  it("gives SSH transfers 30 minutes and keeps ordinary tools at 65 seconds", async () => {
    vi.useFakeTimers();
    const toolExec = vi.fn();
    const cancelTool = vi.fn();
    window.AndroidBridge = { toolExec, cancelTool } as unknown as NonNullable<typeof window.AndroidBridge>;
    const download = execTool("ssh_download", {});
    const read = execTool("file_read", {});
    await vi.advanceTimersByTimeAsync(65_000);
    expect(await read).toEqual({ ok: false, result: "ERROR: 工具执行超时（60s）" });
    expect(toolExec).toHaveBeenCalledTimes(2);
    expect(cancelTool).toHaveBeenCalledExactlyOnceWith(toolExec.mock.calls[1][0]);
    await vi.advanceTimersByTimeAsync(1_735_000);
    expect(await download).toEqual({ ok: false, result: "ERROR: 长任务超时（30min）" });
    expect(cancelTool).toHaveBeenCalledTimes(2);
    expect(cancelTool).toHaveBeenLastCalledWith(toolExec.mock.calls[0][0]);
  });

  it("keeps the timeout result when cancellation synchronously sends a native result", async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    const remove = vi.spyOn(controller.signal, "removeEventListener");
    const cancelTool = vi.fn((id: string) => {
      __internal.handleEvent(JSON.stringify({ type: "tool.result", id, ok: false, result: "native cancelled" }));
    });
    window.AndroidBridge = { toolExec: vi.fn(), cancelTool } as unknown as NonNullable<typeof window.AndroidBridge>;
    const result = execTool("file_read", {}, "timeout-test", 25, controller.signal);
    await vi.advanceTimersByTimeAsync(25);
    expect(await result).toEqual({ ok: false, result: "ERROR: 工具执行超时（60s）" });
    expect(remove).toHaveBeenCalledWith("abort", expect.any(Function));
    controller.abort();
    expect(cancelTool).toHaveBeenCalledTimes(1);
  });

  it("settles on timeout even when native cancellation throws", async () => {
    vi.useFakeTimers();
    const cancelTool = vi.fn(() => { throw new Error("bridge detached"); });
    window.AndroidBridge = { toolExec: vi.fn(), cancelTool } as unknown as NonNullable<typeof window.AndroidBridge>;
    const result = execTool("file_read", {}, undefined, 25);
    await vi.advanceTimersByTimeAsync(25);
    expect(await result).toEqual({ ok: false, result: "ERROR: 工具执行超时（60s）" });
    expect(cancelTool).toHaveBeenCalledTimes(1);
  });
});
