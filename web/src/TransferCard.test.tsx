import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { TransferHost, updateTransferCard, type TransferCardEvent } from "./TransferCard";
import { setLanguageMode } from "./i18n";

beforeEach(() => {
  localStorage.clear();
  setLanguageMode("zh");
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  localStorage.clear();
  delete window.AndroidBridge;
});

describe("transfer card", () => {
  it("aggregates pending -> progress -> done and ignores invalid events", () => {
    const pending = updateTransferCard([], {
      type: "transfer.pending", key: "id1", name: "a.bin", direction: "receive",
      bytes: 0, total: 100, percent: 0, from: "192.168.1.9",
    }, 1000);
    expect(pending).toHaveLength(1);
    expect(pending[0]).toMatchObject({ idKey: "receive\0id1", from: "192.168.1.9", percent: 0 });

    const progress = updateTransferCard(pending, {
      type: "transfer.progress", key: "id1", name: "a.bin", direction: "receive",
      bytes: 50, total: 100, percent: 50,
    }, 2000);
    expect(progress).toHaveLength(1);
    expect(progress[0]).toMatchObject({ percent: 50, bytes: 50, total: 100 });

    const done = updateTransferCard(progress, {
      type: "transfer.done", key: "id1", name: "a.bin", direction: "receive",
      ok: true, bytes: 2_097_152, total: 4_194_304, percent: 100, savedPath: "/sdcard/a.bin",
    }, 3000);
    expect(done[0]).toMatchObject({
      percent: 100, savedPath: "/sdcard/a.bin", bytes: 2_097_152, total: 4_194_304, ok: true,
    });

    const invalidType = { type: "bogus", key: "id1", name: "a.bin", direction: "receive" } as unknown as TransferCardEvent;
    expect(updateTransferCard(done, invalidType, 4000)).toBe(done);
    const noKey = { type: "transfer.progress", key: "", name: "a.bin", direction: "receive" } as unknown as TransferCardEvent;
    expect(updateTransferCard(done, noKey, 4000)).toBe(done);
    const badDirection = { type: "transfer.progress", key: "id1", name: "a.bin", direction: "up" } as unknown as TransferCardEvent;
    expect(updateTransferCard(done, badDirection, 4000)).toBe(done);
  });

  it("keeps send and receive rows with the same key separate", () => {
    let rows = updateTransferCard([], {
      type: "transfer.progress", key: "same", name: "send.bin", direction: "send",
      bytes: 10, total: 100, percent: 10,
    }, 1000);
    rows = updateTransferCard(rows, {
      type: "transfer.progress", key: "same", name: "recv.bin", direction: "receive",
      bytes: 20, total: 100, percent: 20,
    }, 2000);
    expect(rows).toHaveLength(2);
    expect(rows[0].name).toBe("recv.bin");
    expect(rows[1].name).toBe("send.bin");
  });

  it("renders pending buttons and accepts via the native bridge", () => {
    const resolve = vi.fn(() => JSON.stringify({ ok: true }));
    window.AndroidBridge = { resolveTransferPending: resolve } as unknown as NonNullable<typeof window.AndroidBridge>;
    render(<TransferHost />);
    fireEvent(window, new CustomEvent("andagent:transfer", {
      detail: {
        type: "transfer.pending", key: "id1", name: "a.bin", direction: "receive",
        bytes: 0, total: 2048, percent: 0, from: "192.168.1.9", session: "0123456789abcdef",
      },
    }));
    expect(screen.getByText("来自 192.168.1.9")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "接受" }));
    expect(resolve).toHaveBeenCalledWith("id1", true, "0123456789abcdef");
    expect(screen.getByRole("progressbar").getAttribute("aria-valuenow")).toBe("0");
    expect(screen.queryByRole("button", { name: "接受" })).toBeNull();
  });

  it("rejects via the native bridge and shows the rejected state", () => {
    const resolve = vi.fn(() => JSON.stringify({ ok: true }));
    window.AndroidBridge = { resolveTransferPending: resolve } as unknown as NonNullable<typeof window.AndroidBridge>;
    render(<TransferHost />);
    fireEvent(window, new CustomEvent("andagent:transfer", {
      detail: {
        type: "transfer.pending", key: "id2", name: "b.bin", direction: "receive",
        bytes: 0, total: 1024, percent: 0,
      },
    }));
    fireEvent.click(screen.getByRole("button", { name: "拒绝" }));
    expect(resolve).toHaveBeenCalledWith("id2", false, "");
    expect(screen.getByText("已拒绝")).toBeTruthy();
  });

  it("shows a failure hint when native rejects the action", () => {
    const resolve = vi.fn(() => JSON.stringify({ ok: false, reason: "unknown_id" }));
    window.AndroidBridge = { resolveTransferPending: resolve } as unknown as NonNullable<typeof window.AndroidBridge>;
    render(<TransferHost />);
    fireEvent(window, new CustomEvent("andagent:transfer", {
      detail: {
        type: "transfer.pending", key: "id3", name: "c.bin", direction: "receive",
        bytes: 0, total: 1024, percent: 0,
      },
    }));
    fireEvent.click(screen.getByRole("button", { name: "接受" }));
    expect(resolve).toHaveBeenCalledWith("id3", true, "");
    expect(screen.getByText("操作失败，可在对话里用 transfer_accept 重试")).toBeTruthy();
    expect(screen.getByRole("button", { name: "接受" })).toBeTruthy();
  });

  it("renders progress and a completed path with copy button", () => {
    render(<TransferHost />);
    fireEvent(window, new CustomEvent("andagent:transfer", {
      detail: {
        type: "transfer.progress", key: "k1", name: "c.zip", direction: "receive",
        bytes: 1_048_576, total: 2_097_152, percent: 50,
      },
    }));
    expect(screen.getByRole("progressbar").getAttribute("aria-valuenow")).toBe("50");
    expect(screen.getByText("1.0 MB / 2.0 MB")).toBeTruthy();
    fireEvent(window, new CustomEvent("andagent:transfer", {
      detail: {
        type: "transfer.done", key: "k1", name: "c.zip", direction: "receive",
        ok: true, savedPath: "/sdcard/c.zip",
      },
    }));
    expect(screen.getByText("/sdcard/c.zip")).toBeTruthy();
    expect(screen.getByRole("button", { name: "复制路径" })).toBeTruthy();
  });

  it("uses bytes and total from a done event without prior progress", () => {
    const rows = updateTransferCard([], {
      type: "transfer.done", key: "direct", name: "direct.bin", direction: "receive",
      ok: true, bytes: 2_097_152, total: 4_194_304, percent: 100,
    }, 1000);
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({
      percent: 100, bytes: 2_097_152, total: 4_194_304, ok: true,
    });
    render(<TransferHost />);
    fireEvent(window, new CustomEvent("andagent:transfer", {
      detail: {
        type: "transfer.done", key: "direct", name: "direct.bin", direction: "receive",
        ok: true, bytes: 2_097_152, total: 4_194_304, percent: 100,
      },
    }));
    expect(screen.getByText("2.0 MB / 4.0 MB")).toBeTruthy();
  });

  it("keeps failed done percent and falls back to previous bytes when absent", () => {
    let rows = updateTransferCard([], {
      type: "transfer.progress", key: "fail1", name: "fail.bin", direction: "receive",
      bytes: 50, total: 100, percent: 50,
    }, 1000);
    rows = updateTransferCard(rows, {
      type: "transfer.done", key: "fail1", name: "fail.bin", direction: "receive",
      ok: false, reason: "size_mismatch", percent: 42,
    }, 2000);
    expect(rows[0]).toMatchObject({ percent: 42, bytes: 50, total: 100, ok: false });

    const failedDirect = updateTransferCard([], {
      type: "transfer.done", key: "fail2", name: "fail2.bin", direction: "receive",
      ok: false, reason: "network_error", percent: 42, bytes: 10, total: 20,
    }, 3000);
    expect(failedDirect[0]).toMatchObject({ percent: 42, bytes: 10, total: 20, ok: false });

    const doneNoPayload = updateTransferCard([{
      ...rows[0], type: "transfer.progress", idKey: "receive\0fallback", key: "fallback",
      name: "fallback.bin", bytes: 30, total: 60, percent: 50,
    }], {
      type: "transfer.done", key: "fallback", name: "fallback.bin", direction: "receive",
      ok: true,
    }, 4000);
    expect(doneNoPayload.find(row => row.key === "fallback")).toMatchObject({
      percent: 100, bytes: 30, total: 60, ok: true,
    });
  });

  it("keeps all active rows and caps only done rows at three", () => {
    let rows = updateTransferCard([], {
      type: "transfer.pending", key: "p1", name: "p1.bin", direction: "receive",
      bytes: 0, total: 10, percent: 0,
    }, 1000);
    for (let i = 2; i <= 5; i++) {
      rows = updateTransferCard(rows, {
        type: "transfer.pending", key: `p${i}`, name: `p${i}.bin`, direction: "receive",
        bytes: 0, total: 10, percent: 0,
      }, 1000 + i);
    }
    expect(rows).toHaveLength(5);
    expect(rows.map(row => row.key).sort()).toEqual(["p1", "p2", "p3", "p4", "p5"]);

    let mixed = updateTransferCard([], {
      type: "transfer.pending", key: "active1", name: "active1.bin", direction: "receive",
      bytes: 0, total: 10, percent: 0,
    }, 1000);
    mixed = updateTransferCard(mixed, {
      type: "transfer.progress", key: "active2", name: "active2.bin", direction: "send",
      bytes: 5, total: 10, percent: 50,
    }, 2000);
    for (let i = 1; i <= 5; i++) {
      mixed = updateTransferCard(mixed, {
        type: "transfer.done", key: `d${i}`, name: `d${i}.bin`, direction: "receive",
        ok: true, bytes: 10, total: 10, percent: 100,
      }, 3000 + i);
    }
    expect(mixed.filter(row => row.type !== "transfer.done")).toHaveLength(2);
    expect(mixed.filter(row => row.type === "transfer.done")).toHaveLength(3);
    expect(mixed.slice(0, 2).map(row => row.key).sort()).toEqual(["active1", "active2"]);
  });

  it("auto-dismisses done cards with fake timers", () => {
    vi.useFakeTimers();
    try {
      render(<TransferHost />);
      fireEvent(window, new CustomEvent("andagent:transfer", {
        detail: {
          type: "transfer.done", key: "k2", name: "d.zip", direction: "receive",
          ok: true, savedPath: "/sdcard/d.zip",
        },
      }));
      expect(screen.getByText("/sdcard/d.zip")).toBeTruthy();
      act(() => { vi.advanceTimersByTime(4000); });
      expect(screen.queryByText("/sdcard/d.zip")).toBeNull();
    } finally {
      vi.useRealTimers();
    }
  });
});
