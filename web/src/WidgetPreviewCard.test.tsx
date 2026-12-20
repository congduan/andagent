import { act, cleanup, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WidgetPreviewCard } from "./WidgetPreviewCard";
import { execTool } from "./bridge";

vi.mock("./bridge", () => ({ execTool: vi.fn(), hasBridge: () => false, widgetSave: vi.fn() }));
const execute = vi.mocked(execTool);
const code = (sources: Record<string, unknown>, children: unknown[] = []) => JSON.stringify({
  name: "Preview", root: { type: "COLUMN", children }, data: { sources },
});
const batteryCode = code({
  level: { type: "SYSTEM", system: "BATTERY" },
  detail: { type: "SYSTEM", system: "BATTERY_DETAIL" },
}, [
  { type: "TEXT", binding: "BATTERY", text: "Battery: " },
  { type: "TEXT", binding: "DATA", source: "level", field: "percent", text: "Level: " },
  { type: "TEXT", binding: "DATA", source: "detail", field: "temperature", text: "Temp: " },
]);

beforeEach(() => { execute.mockReset(); });
afterEach(cleanup);

describe("widget preview source lifecycle", () => {
  it("shares one battery read between bindings and data sources", async () => {
    execute.mockResolvedValue({ ok: true, result: JSON.stringify({ percent: 73, temperature: 32 }) });
    render(<WidgetPreviewCard code={batteryCode} />);
    expect(await screen.findByText("Temp: 32")).toBeTruthy();
    expect(screen.getByText("Battery: 73%")).toBeTruthy();
    expect(screen.getByText("Level: 73")).toBeTruthy();
    expect(execute).toHaveBeenCalledTimes(1);
  });

  it("uses each source fallback when the shared read fails", async () => {
    execute.mockResolvedValue({ ok: false, result: "ERROR: unavailable" });
    render(<WidgetPreviewCard code={code({
      a: { type: "SYSTEM", system: "BATTERY", sample: { percent: "sample" } },
      b: { type: "SYSTEM", system: "BATTERY_DETAIL", fallback: { percent: "fallback" } },
    }, [
      { type: "TEXT", binding: "DATA", source: "a", field: "percent" },
      { type: "TEXT", binding: "DATA", source: "b", field: "percent" },
    ])} />);
    expect(await screen.findByText("fallback")).toBeTruthy();
    expect(screen.getByText("sample")).toBeTruthy();
    expect(execute).toHaveBeenCalledTimes(1);
  });

  it("aborts in-flight work on unmount and never starts later script sources", async () => {
    let complete!: (result: { ok: boolean; result: string }) => void;
    execute.mockImplementation(() => new Promise(resolve => { complete = resolve; }));
    const view = render(<WidgetPreviewCard code={code({
      device: { type: "SYSTEM", system: "DEVICE_INFO" },
      script: { type: "SCRIPT", script: "function refresh() { return {}; }" },
    })} />);
    const signal = execute.mock.calls[0][4];
    expect(signal).toBeInstanceOf(AbortSignal);
    view.unmount();
    expect(signal!.aborted).toBe(true);
    await act(async () => complete({ ok: true, result: "device" }));
    expect(execute).toHaveBeenCalledTimes(1);
  });

  it("aborts a replaced spec without aborting its replacement", async () => {
    execute.mockImplementation(() => new Promise(() => {}));
    const view = render(<WidgetPreviewCard code={batteryCode} />);
    const previous = execute.mock.calls[0][4];
    view.rerender(<WidgetPreviewCard code={code({ device: { type: "SYSTEM", system: "DEVICE_INFO" } })} />);
    expect(previous?.aborted).toBe(true);
    const current = execute.mock.calls[1][4];
    expect(current?.aborted).toBe(false);
    view.unmount();
    expect(current?.aborted).toBe(true);
  });
});
