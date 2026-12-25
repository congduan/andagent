import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WidgetPreviewCard } from "./WidgetPreviewCard";
import { execTool, widgetSave } from "./bridge";

vi.mock("./bridge", () => ({ execTool: vi.fn(), hasBridge: () => false, widgetSave: vi.fn() }));
const execute = vi.mocked(execTool);
const save = vi.mocked(widgetSave);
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

beforeEach(() => { execute.mockReset(); save.mockReset(); save.mockReturnValue("1"); });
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

const staticSources = { s: { type: "STATIC", value: { x: "1" } } };

describe("widget preview v3 nodes", () => {
  it("renders a gauge with the value from a STATIC source", async () => {
    render(<WidgetPreviewCard code={code({
      stat: { type: "STATIC", value: { percent: "73" } },
    }, [
      { type: "GAUGE", binding: "DATA", source: "stat", field: "percent", value: 10 },
    ])} />);
    const gauge = await screen.findByRole("img");
    await waitFor(() => expect(gauge.getAttribute("aria-valuenow")).toBe("73"));
    expect(gauge.getAttribute("aria-label")).toBe("73%");
  });

  it("renders a chart polyline with one point per sample", async () => {
    const view = render(<WidgetPreviewCard code={code({
      stat: { type: "STATIC", value: { series: "1,2,3,9" } },
    }, [
      { type: "CHART", binding: "DATA", source: "stat", field: "series" },
    ])} />);
    const chart = await screen.findByRole("img", { name: "9" });
    expect(chart.getAttribute("class")).toBe("wp-chart");
    const line = view.container.querySelector("polyline");
    expect(line).toBeTruthy();
    expect((line?.getAttribute("points") ?? "").trim().split(/\s+/)).toHaveLength(4);
  });

  it("renders an image placeholder instead of a fake image", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "IMAGE", binding: "LITERAL", image: "content://com.example/image/1" },
    ])} />);
    expect(screen.getByText(/Image \(shown in the app only\)|图片（仅 App 内显示）/)).toBeTruthy();
  });

  it("saves canonical JSON with schemaVersion 3 and height", async () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "IMAGE", binding: "LITERAL", image: "content://com.example/image/1", height: 40 },
    ])} />);
    await screen.findByText(/Image \(shown in the app only\)|图片（仅 App 内显示）/);
    fireEvent.click(screen.getByRole("button", { name: /Save to widget library|保存到组件库/ }));
    expect(save).toHaveBeenCalledTimes(1);
    const saved = JSON.parse(save.mock.calls[0][0]) as {
      schemaVersion: number;
      root: { children: Array<{ type: string; height?: number; image?: string }> };
    };
    expect(saved.schemaVersion).toBe(3);
    expect(saved.root.children[0].height).toBe(40);
    expect(saved.root.children[0].image).toBe("content://com.example/image/1");
  });

  it("rejects a CHART with LITERAL binding", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "CHART", binding: "LITERAL" },
    ])} />);
    expect(screen.getByText(/Chart requires a data source binding|图表需要绑定数据源/)).toBeTruthy();
  });

  it("rejects an IMAGE with an https URI", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "IMAGE", binding: "LITERAL", image: "https://example.com/a.png" },
    ])} />);
    expect(screen.getByText(/Image must be a content:\/\/ or android\.resource:\/\/ URI|图片须为 content:\/\/ 或 android\.resource:\/\/ 地址/)).toBeTruthy();
  });

  it("rejects fractional or string heights like Kotlin does", () => {
    for (const bad of [24.5, "40", null]) {
      cleanup();
      render(<WidgetPreviewCard code={code(staticSources, [
        { type: "GAUGE", binding: "LITERAL", value: 10, height: bad },
      ])} />);
      expect(screen.getByText(/Height must be an integer|高度须为整数/)).toBeTruthy();
    }
  });

  it("rejects a non-string image field like Kotlin does", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "IMAGE", binding: "LITERAL", image: 123 },
    ])} />);
    expect(screen.getByText(/Image must be a string|image 须为字符串/)).toBeTruthy();
  });

  it("drops non-decimal tokens and keeps precision like Kotlin", async () => {
    const view = render(<WidgetPreviewCard code={code({
      stat: { type: "STATIC", value: { series: "0x10,100000000,100000001,100000002" } },
    }, [
      { type: "CHART", binding: "DATA", source: "stat", field: "series" },
    ])} />);
    const chart = await screen.findByRole("img", { name: "100000002" });
    expect(chart).toBeTruthy();
    const pairs = (view.container.querySelector("polyline")?.getAttribute("points") ?? "").trim().split(/\s+/);
    expect(pairs).toHaveLength(3);
    const ys = pairs.map((p) => Number(p.split(",")[1]));
    expect(ys[0] > ys[1] && ys[1] > ys[2]).toBe(true);
  });

  it("drops out-of-range chart samples and keeps coordinates finite", async () => {
    const view = render(<WidgetPreviewCard code={code({
      stat: { type: "STATIC", value: { series: "1e40,2,3" } },
    }, [
      { type: "CHART", binding: "DATA", source: "stat", field: "series", color: "#80FF0000" },
    ])} />);
    const chart = await screen.findByRole("img", { name: "3" });
    expect(chart.getAttribute("class")).toBe("wp-chart");
    const line = view.container.querySelector("polyline");
    expect((line?.getAttribute("points") ?? "").trim().split(/\s+/)).toHaveLength(2);
    expect(line?.getAttribute("stroke")).toBe("#FF000080");
    for (const pair of (line?.getAttribute("points") ?? "").trim().split(/\s+/)) {
      const [x, y] = pair.split(",").map(Number);
      expect(Number.isFinite(x) && Number.isFinite(y)).toBe(true);
      expect(x).toBeGreaterThanOrEqual(0);
      expect(x).toBeLessThanOrEqual(100);
      expect(y).toBeGreaterThanOrEqual(0);
      expect(y).toBeLessThanOrEqual(32);
    }
  });

  it("uses the same ASCII whitespace set as Kotlin for series and image URIs", async () => {
    const empty = render(<WidgetPreviewCard code={code({
      stat: { type: "STATIC", value: { series: "1\u00a02" } },
    }, [
      { type: "CHART", binding: "DATA", source: "stat", field: "series" },
    ])} />);
    await screen.findByRole("img", { name: /No data|暂无数据/ });
    expect(empty.container.querySelector("polyline")).toBeNull();
    cleanup();
    // NBSP is not ASCII whitespace, so both ends accept this URI (Kotlin WidgetNodeRules test mirrors it).
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "IMAGE", binding: "LITERAL", image: "content://a/\u00a0" },
    ])} />);
    expect(screen.getByText(/Image \(shown in the app only\)|图片（仅 App 内显示）/)).toBeTruthy();
  });
});