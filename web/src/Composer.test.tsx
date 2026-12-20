import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import App from "./App";
import { DEFAULT_SETTINGS, persistSettings } from "./bridge";
import { setLanguageMode } from "./i18n";

vi.mock("./Markdown", () => ({ MarkdownText: () => null }));
vi.mock("./Settings", () => ({ SettingsPanel: () => null }));

beforeEach(() => {
  localStorage.clear();
  setLanguageMode("zh");
  vi.stubGlobal(
    "ResizeObserver",
    class {
      observe() {}
      unobserve() {}
      disconnect() {}
    },
  );
  persistSettings({
    ...DEFAULT_SETTINGS,
    baseUrl: "http://127.0.0.1:8000/v1",
    apiKey: "test-key",
    model: "test-model",
  });
});

afterEach(async () => {
  cleanup();
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 20));
  });
  localStorage.clear();
  vi.unstubAllGlobals();
});

describe("Composer 布局", () => {
  it("输入框独占上方，工具条含附件/语音/发送按钮", async () => {
    render(<App />);
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 20));
    });

    const input = screen.getByPlaceholderText("有什么需要？直接说…");
    expect(input.classList.contains("composer-input")).toBe(true);

    const toolbar = document.querySelector(".composer-toolbar");
    expect(toolbar).toBeTruthy();

    const attach = screen.getByRole("button", { name: "添加图片" });
    const mic = screen.getByRole("button", { name: "语音输入" });
    const send = screen.getByRole("button", { name: "发送" });
    // 按钮都在底部工具条里，不再挤在输入框同一行。
    expect(toolbar!.contains(attach)).toBe(true);
    expect(toolbar!.contains(mic)).toBe(true);
    expect(toolbar!.contains(send)).toBe(true);
    expect(document.querySelector(".composer-tools-left")!.contains(attach)).toBe(true);
    expect(document.querySelector(".composer-tools-right")!.contains(mic)).toBe(true);
    expect(document.querySelector(".composer-tools-right")!.contains(send)).toBe(true);
  });

  it("点「+」弹出附件菜单，再点收起", async () => {
    render(<App />);
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 20));
    });

    const attach = screen.getByRole("button", { name: "添加图片" });
    fireEvent.click(attach);
    await waitFor(() => expect(screen.getByRole("menu")).toBeTruthy());
    expect(screen.getByRole("menuitem", { name: "从相册选择" })).toBeTruthy();
    expect(screen.getByRole("menuitem", { name: "拍照" })).toBeTruthy();

    fireEvent.click(attach);
    await waitFor(() => expect(screen.queryByRole("menu")).toBeNull());
  });
});
