import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { UserMessageActions } from "./UserMessageActions";
import { setLanguageMode } from "./i18n";

beforeEach(() => {
  localStorage.clear();
  setLanguageMode("zh");
});

afterEach(() => {
  cleanup();
  localStorage.clear();
});

describe("UserMessageActions", () => {
  it("可编辑时显示复制/编辑/重试三个按钮并触发回调", () => {
    const onEdit = vi.fn();
    const onRetry = vi.fn();
    render(<UserMessageActions text="你好" canEdit onEdit={onEdit} onRetry={onRetry} />);
    expect(screen.getByRole("button", { name: "复制" })).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "编辑" }));
    expect(onEdit).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole("button", { name: "重试" }));
    expect(onRetry).toHaveBeenCalledOnce();
  });

  it("生成中只保留复制按钮", () => {
    render(<UserMessageActions text="你好" canEdit={false} onEdit={() => {}} onRetry={() => {}} />);
    expect(screen.getByRole("button", { name: "复制" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "编辑" })).toBeNull();
    expect(screen.queryByRole("button", { name: "重试" })).toBeNull();
  });

  it("空文本（纯图片消息）不显示复制，仍可编辑与重试", () => {
    render(<UserMessageActions text="   " canEdit onEdit={() => {}} onRetry={() => {}} />);
    expect(screen.queryByRole("button", { name: "复制" })).toBeNull();
    expect(screen.getByRole("button", { name: "编辑" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "重试" })).toBeTruthy();
  });
});
