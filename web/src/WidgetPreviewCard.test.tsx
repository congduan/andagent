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

describe("widget preview visibleIf", () => {
  it("hides and shows nodes from a STATIC source", async () => {
    render(<WidgetPreviewCard code={code({
      s: { type: "STATIC", value: { percent: "25" } },
    }, [
      { type: "TEXT", text: "shown-low", visibleIf: { source: "s", field: "percent", op: "gt", value: "20" } },
      { type: "TEXT", text: "hidden-high", visibleIf: { source: "s", field: "percent", op: "gt", value: "30" } },
      { type: "TEXT", text: "plain" },
    ])} />);
    expect(await screen.findByText("shown-low")).toBeTruthy();
    expect(screen.getByText("plain")).toBeTruthy();
    expect(screen.queryByText("hidden-high")).toBeNull();
  });

  it("matches Kotlin visibility edge cases", async () => {
    const sources = {
      s: {
        type: "STATIC",
        value: {
          num: "20.0",
          negZero: "-0",
          text: "abc",
          blank: "   ",
          tab: "\t \n",
          nbsp: "\u00a0",
          empty: "",
        },
      },
    };
    const visible: Array<[string, Record<string, unknown>]> = [
      ["eq-num", { source: "s", field: "num", op: "eq", value: "20" }],
      ["eq-negzero", { source: "s", field: "negZero", op: "eq", value: "0" }],
      ["lt-num", { source: "s", field: "num", op: "lt", value: "21" }],
      ["empty-blank", { source: "s", field: "blank", op: "empty" }],
      ["empty-tab", { source: "s", field: "tab", op: "empty" }],
      ["empty-empty", { source: "s", field: "empty", op: "empty" }],
      ["empty-missing", { source: "s", field: "missing", op: "empty" }],
      ["eq-missing-empty", { source: "s", field: "missing", op: "eq", value: "" }],
      ["notEmpty-nbsp", { source: "s", field: "nbsp", op: "notEmpty" }],
    ];
    const hidden: Array<[string, Record<string, unknown>]> = [
      ["ne-num", { source: "s", field: "num", op: "ne", value: "20" }],
      ["lt-text", { source: "s", field: "text", op: "lt", value: "5" }],
      ["lt-equal", { source: "s", field: "num", op: "lt", value: "20" }],
      ["empty-nbsp", { source: "s", field: "nbsp", op: "empty" }],
      ["notEmpty-blank", { source: "s", field: "blank", op: "notEmpty" }],
      ["notEmpty-missing", { source: "s", field: "missing", op: "notEmpty" }],
      ["eq-missing-zero", { source: "s", field: "missing", op: "eq", value: "0" }],
      ["ne-missing-empty", { source: "s", field: "missing", op: "ne", value: "" }],
    ];
    const children = [
      ...visible.map(([text, visibleIf]) => ({ type: "TEXT", text, visibleIf })),
      ...hidden.map(([text, visibleIf]) => ({ type: "TEXT", text, visibleIf })),
    ];
    render(<WidgetPreviewCard code={code(sources, children)} />);
    expect(await screen.findByText("eq-num")).toBeTruthy();
    for (const [text] of visible) expect(screen.getByText(text)).toBeTruthy();
    for (const [text] of hidden) expect(screen.queryByText(text)).toBeNull();
  });

  it("rejects visibleIf referencing an undefined source", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "TEXT", text: "x", visibleIf: { source: "nope", field: "x", op: "eq", value: "1" } },
    ])} />);
    expect(screen.getByText(/undefined data source nope|未定义的数据源 nope/)).toBeTruthy();
  });

  it("rejects root visibleIf", () => {
    const rootCode = JSON.stringify({
      name: "Preview",
      root: {
        type: "COLUMN",
        visibleIf: { source: "s", field: "x", op: "eq", value: "1" },
        children: [],
      },
      data: { sources: staticSources },
    });
    render(<WidgetPreviewCard code={rootCode} />);
    expect(screen.getByText(/Root node cannot use visibleIf|根节点不支持 visibleIf/)).toBeTruthy();
  });

  it("rejects malformed visibleIf values", () => {
    for (const bad of [
      { source: "s", field: "x", op: "contains" },
      { source: "s", field: "x", value: 123 },
      { source: "s", field: "x", value: "a".repeat(401) },
    ]) {
      cleanup();
      render(<WidgetPreviewCard code={code(staticSources, [
        { type: "TEXT", text: "x", visibleIf: bad },
      ])} />);
      expect(screen.getByText(
        /visibleIf\.op supports|visibleIf\.value must be a string|visibleIf\.value cannot exceed|visibleIf\.op 仅支持|visibleIf\.value 须为字符串|visibleIf\.value 不能超过/,
      )).toBeTruthy();
    }
    cleanup();
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "TEXT", text: "x", visibleIf: [] },
    ])} />);
    expect(screen.getByText(/visibleIf must be an object|visibleIf 须为对象/)).toBeTruthy();
  });

  it("names the offending field and format in visibleIf validation errors", () => {
    for (const [bad, pattern] of [
      [{ source: 1, field: "x" }, /visibleIf\.source must be a string|visibleIf\.source 须为字符串/],
      [{ source: "Bad-Key", field: "x" }, /visibleIf\.source format is invalid|visibleIf\.source 格式错误/],
      [{ source: "s", field: 1 }, /visibleIf\.field must be a string|visibleIf\.field 须为字符串/],
      [{ source: "s", field: "1bad" }, /visibleIf\.field format is invalid|visibleIf\.field 格式错误/],
      [{ source: "s", field: "x", op: 1 }, /visibleIf\.op must be a string|visibleIf\.op 须为字符串/],
    ] as Array<[Record<string, unknown>, RegExp]>) {
      cleanup();
      render(<WidgetPreviewCard code={code(staticSources, [
        { type: "TEXT", text: "x", visibleIf: bad },
      ])} />);
      expect(screen.getByText(pattern)).toBeTruthy();
    }
  });

  it("rejects explicit null visibleIf like Kotlin does", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "TEXT", text: "x", visibleIf: null },
    ])} />);
    expect(screen.getByText(/visibleIf must be an object|visibleIf 须为对象/)).toBeTruthy();
  });

  it("rejects visibleIf whose source is an inherited prototype key", () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "TEXT", text: "x", visibleIf: { source: "constructor", field: "x", op: "eq", value: "1" } },
    ])} />);
    expect(screen.getByText(/undefined data source constructor|未定义的数据源 constructor/)).toBeTruthy();
  });

  it("treats trailing-newline values as strings, not decimals", async () => {
    const sources = { s: { type: "STATIC", value: { nl: "1\n", one: "1" } } };
    render(<WidgetPreviewCard code={code(sources, [
      { type: "TEXT", text: "nl-eq-1", visibleIf: { source: "s", field: "nl", op: "eq", value: "1" } },
      { type: "TEXT", text: "nl-lt-5", visibleIf: { source: "s", field: "nl", op: "lt", value: "5" } },
      { type: "TEXT", text: "nl-eq-raw", visibleIf: { source: "s", field: "nl", op: "eq", value: "1\n" } },
      { type: "TEXT", text: "one-eq-1", visibleIf: { source: "s", field: "one", op: "eq", value: "1" } },
    ])} />);
    expect(await screen.findByText("one-eq-1")).toBeTruthy();
    expect(screen.getByText("nl-eq-raw")).toBeTruthy();
    expect(screen.queryByText("nl-eq-1")).toBeNull();
    expect(screen.queryByText("nl-lt-5")).toBeNull();
  });

  it("treats prototype-named fields as missing values", () => {
    const sources = { s: { type: "STATIC", value: { other: "1" } } };
    render(<WidgetPreviewCard code={code(sources, [
      { type: "TEXT", text: "hidden-ctor", visibleIf: { source: "s", field: "constructor", op: "notEmpty" } },
      { type: "TEXT", text: "shown-ctor", visibleIf: { source: "s", field: "constructor", op: "empty" } },
    ])} />);
    expect(screen.getByText("shown-ctor")).toBeTruthy();
    expect(screen.queryByText("hidden-ctor")).toBeNull();
  });

  it("uses an HTTP source sample in preview visibility", async () => {
    render(<WidgetPreviewCard code={code({
      s: { type: "HTTP", url: "https://example.com/data", sample: { flag: "yes" } },
    }, [
      { type: "TEXT", text: "http-visible", visibleIf: { source: "s", field: "flag", op: "eq", value: "yes" } },
    ])} />);
    expect(await screen.findByText("http-visible")).toBeTruthy();
    expect(screen.getByText(/HTTP source previews show sample or fallback values|HTTP 数据源预览显示示例\/兜底值/)).toBeTruthy();
  });

  it("saves canonical JSON with visibleIf", async () => {
    render(<WidgetPreviewCard code={code(staticSources, [
      { type: "TEXT", text: "conditional", visibleIf: { source: "s", field: "x", op: "eq", value: "1" } },
    ])} />);
    await screen.findByText("conditional");
    fireEvent.click(screen.getByRole("button", { name: /Save to widget library|保存到组件库/ }));
    expect(save).toHaveBeenCalledTimes(1);
    const saved = JSON.parse(save.mock.calls[0][0]) as {
      schemaVersion: number;
      root: { children: Array<{ visibleIf?: Record<string, string> }> };
    };
    expect(saved.schemaVersion).toBe(3);
    expect(saved.root.children[0].visibleIf).toEqual({ source: "s", field: "x", op: "eq", value: "1" });
  });
});