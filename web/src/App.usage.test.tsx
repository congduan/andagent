import { act, cleanup, render } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import App from "./App";
import { DEFAULT_SETTINGS, persistSettings } from "./bridge";
import { SessionStore } from "./sessions";
import type { AgentSnapshot } from "./agent";

const state = vi.hoisted(() => ({ snapshot: null as AgentSnapshot | null, notify: () => {} }));
vi.mock("./agent", async (importOriginal) => ({
  ...await importOriginal<typeof import("./agent")>(),
  AgentEngine: class {
    isRunning = false;
    getSnapshot = () => state.snapshot!;
    subscribe = (listener: () => void) => {
      state.notify = listener;
      return () => { state.notify = () => {}; };
    };
    setSettings() {}
    // R151: App 挂载时注册设置变更回调（对话内 model_switch 后同步 React state）
    setSettingsListener() {}
  },
}));
vi.mock("./Markdown", () => ({ MarkdownText: () => null }));
vi.mock("./Settings", () => ({ SettingsPanel: () => null }));

beforeEach(() => {
  localStorage.clear();
  persistSettings({ ...DEFAULT_SETTINGS, baseUrl: "http://lan:11434/v1", model: "local-model" });
  vi.stubGlobal("ResizeObserver", class { observe() {} unobserve() {} disconnect() {} });
  state.snapshot = {
    messages: [], running: false, error: null, sessionId: "s_usage",
    sessions: [{ id: "s_usage", title: "Usage", updatedAt: 1 }],
    usage: { session: { input: 0, output: 0, totalTokens: 0 }, last: null },
  };
});
afterEach(() => { cleanup(); localStorage.clear(); vi.restoreAllMocks(); vi.unstubAllGlobals(); });

it("reads persisted usage on saves and switches, not on streaming deltas", () => {
  const load = vi.spyOn(SessionStore, "load").mockReturnValue([]);
  render(<App />);
  expect(load).toHaveBeenCalledTimes(1);
  load.mockClear();
  for (let i = 0; i < 10; i++) {
    act(() => {
      state.snapshot = {
        ...state.snapshot!, running: true,
        messages: [{ id: "live", role: "assistant", content: [{ type: "text", text: `delta ${i}` }], status: { type: "running" } }],
      };
      state.notify();
    });
  }
  expect(load).not.toHaveBeenCalled();
  act(() => {
    state.snapshot = { ...state.snapshot!, running: false, sessions: [{ id: "s_usage", title: "Usage", updatedAt: 2 }] };
    state.notify();
  });
  expect(load).toHaveBeenCalledTimes(1);
  expect(load).toHaveBeenLastCalledWith("s_usage");
  act(() => {
    state.snapshot = { ...state.snapshot!, sessionId: "s_other", messages: [] };
    state.notify();
  });
  expect(load).toHaveBeenCalledTimes(2);
  expect(load).toHaveBeenLastCalledWith("s_other");
});
