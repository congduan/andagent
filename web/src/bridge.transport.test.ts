import { afterEach, describe, expect, it, vi } from "vitest";
import { __internal } from "./bridge";

const receive = (id: string, type: string, fields = {}) =>
  __internal.handleEvent(JSON.stringify({ id, type, ...fields }));

function start(signal?: AbortSignal) {
  const llmRequestStart = vi.fn();
  const llmCancel = vi.fn();
  window.AndroidBridge = { llmRequestStart, llmCancel } as unknown as NonNullable<Window["AndroidBridge"]>;
  const response = __internal.bridgeFetch("https://example.test/v1", { signal });
  const id = llmRequestStart.mock.calls[0][0] as string;
  return { response, id, llmCancel };
}

afterEach(() => { delete window.AndroidBridge; vi.restoreAllMocks(); });

describe("LLM transport lifecycle", () => {
  it("cleans up a cancelled reader even if native cancellation throws", async () => {
    const controller = new AbortController();
    const remove = vi.spyOn(controller.signal, "removeEventListener");
    const { response, id, llmCancel } = start(controller.signal);
    receive(id, "llm.headers");
    const reader = (await response).body!.getReader();
    llmCancel.mockImplementation(() => { throw new Error("bridge gone"); });
    await expect(reader.cancel()).resolves.toBeUndefined();
    expect(remove).toHaveBeenCalledWith("abort", expect.any(Function));
    receive(id, "llm.chunk", { line: "late" });
    expect(await reader.read()).toEqual({ done: true, value: undefined });
  });

  it("rejects an aborted fetch even if native cancellation throws", async () => {
    const controller = new AbortController();
    const add = vi.spyOn(controller.signal, "addEventListener");
    const remove = vi.spyOn(controller.signal, "removeEventListener");
    const { response, id, llmCancel } = start(controller.signal);
    const rejection = expect(response).rejects.toMatchObject({ name: "AbortError" });
    llmCancel.mockImplementation(() => { throw new Error("bridge gone"); });
    const abort = add.mock.calls[0][1] as () => void;
    try {
      expect(() => abort()).not.toThrow();
      await rejection;
      expect(remove).toHaveBeenCalledWith("abort", abort);
    } finally {
      receive(id, "llm.error", { message: "cleanup" });
      await response.catch(() => undefined);
    }
  });

  it("rejects malformed response headers and releases the request", async () => {
    const controller = new AbortController();
    const remove = vi.spyOn(controller.signal, "removeEventListener");
    const { response, id, llmCancel } = start(controller.signal);
    const rejection = expect(response).rejects.toBeInstanceOf(TypeError);
    try {
      expect(() => receive(id, "llm.headers", { headers: { "bad header": "value" } })).not.toThrow();
      await rejection;
      expect(llmCancel).toHaveBeenCalledWith(id);
      expect(remove).toHaveBeenCalledWith("abort", expect.any(Function));
    } finally {
      receive(id, "llm.error", { message: "cleanup" });
      await response.catch(() => undefined);
    }
  });

  it.each([204, 205, 304])("accepts a bodyless HTTP %s response", async (status) => {
    const { response, id } = start();
    receive(id, "llm.headers", { status });
    receive(id, "llm.done");
    const result = await response;
    expect(result.status).toBe(status);
    expect(result.body).toBeNull();
  });

  it("keeps AbortError when native cancellation immediately emits completion", async () => {
    const controller = new AbortController();
    const { response, id, llmCancel } = start(controller.signal);
    llmCancel.mockImplementation(() => receive(id, "llm.done"));
    const rejection = expect(response).rejects.toMatchObject({ name: "AbortError" });
    controller.abort();
    await rejection;
  });

  it("preserves streamed lines and releases listeners on completion", async () => {
    const controller = new AbortController();
    const remove = vi.spyOn(controller.signal, "removeEventListener");
    const { response, id, llmCancel } = start(controller.signal);
    receive(id, "llm.headers");
    receive(id, "llm.chunks", { lines: ["data: first", "", "data: second"] });
    receive(id, "llm.done");
    expect(await (await response).text()).toBe("data: first\n\ndata: second\n");
    expect(remove).toHaveBeenCalledWith("abort", expect.any(Function));
    controller.abort();
    expect(llmCancel).not.toHaveBeenCalled();
  });
});
