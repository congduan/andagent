import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MessageCopyButton } from "./MessageCopyButton";
import { setLanguageMode } from "./i18n";

const writeText = vi.fn<(text: string) => Promise<void>>();

beforeEach(() => {
  setLanguageMode("zh");
  writeText.mockReset().mockResolvedValue(undefined);
  Object.defineProperty(navigator, "clipboard", {
    value: { writeText },
    configurable: true,
  });
});

afterEach(() => {
  cleanup();
  delete (document as unknown as { execCommand?: unknown }).execCommand;
});

describe("MessageCopyButton", () => {
  test("点击后写入剪贴板并切换为「已复制」", async () => {
    render(<MessageCopyButton text="你好，世界" />);
    const button = screen.getByRole("button", { name: "复制" });
    await act(async () => {
      fireEvent.click(button);
    });
    expect(writeText).toHaveBeenCalledWith("你好，世界");
    await waitFor(() => expect(screen.getByRole("button", { name: "已复制" })).toBeTruthy());
  });

  test("空文本不渲染按钮", () => {
    const { container } = render(<MessageCopyButton text="   " />);
    expect(container.firstChild).toBeNull();
  });

  test("复制失败时提示「复制失败」", async () => {
    writeText.mockRejectedValue(new Error("denied"));
    render(<MessageCopyButton text="abc" />);
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: "复制" }));
    });
    await waitFor(() => expect(screen.getByRole("button", { name: "复制失败" })).toBeTruthy());
  });

  test("英文模式文案切换为 Copy / Copied", async () => {
    setLanguageMode("en");
    render(<MessageCopyButton text="hello" />);
    const button = screen.getByRole("button", { name: "Copy" });
    await act(async () => {
      fireEvent.click(button);
    });
    await waitFor(() => expect(screen.getByRole("button", { name: "Copied" })).toBeTruthy());
  });
});
