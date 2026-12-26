import { cleanup, render } from "@testing-library/react";
import { createElement } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import catalogJson from "../../app/src/main/assets/widget/catalog.json";
import { WidgetPreviewCard } from "./WidgetPreviewCard";
import { execTool } from "./bridge";
import { setLanguageMode, translate } from "./i18n";
import { findWidgetTemplate, widgetCatalogText, widgetTemplateIndexText, widgetTemplates } from "./widgetCatalog";

const EXPECTED_IDS = ["clock", "battery", "weather", "agenda", "sysmon", "countdown", "steps", "trend", "storage", "network"];

function scriptOf(templateId: string, sourceName: string): string {
  const t = findWidgetTemplate(templateId);
  const spec = t?.spec as { data?: { sources?: Record<string, { script?: string }> } } | undefined;
  const script = spec?.data?.sources?.[sourceName]?.script;
  expect(script).toBeTruthy();
  return script as string;
}

function runScript(
  script: string,
  ctx: unknown,
  tool: (name: string, argsJson: string) => string,
): Record<string, string> {
  const fn = new Function("andagent", "ctx", `${script}\nreturn refresh(ctx);`) as (
    andagent: { tool: (name: string, argsJson: string) => string },
    ctx: unknown,
  ) => Record<string, string>;
  return fn({ tool }, ctx);
}

beforeEach(() => {
  localStorage.clear();
  setLanguageMode("zh");
  delete window.AndroidBridge;
});

afterEach(() => {
  cleanup();
  localStorage.clear();
  delete window.AndroidBridge;
});

describe("widget catalog and templates", () => {
  it("exposes ten unique templates and case-insensitive lookup", () => {
    const templates = widgetTemplates();
    expect(templates).toHaveLength(10);
    const ids = templates.map((t) => t.id);
    expect(new Set(ids).size).toBe(10);
    expect(ids).toEqual(EXPECTED_IDS);
    const weather = findWidgetTemplate("weather");
    expect(weather).toBeTruthy();
    expect(weather?.id).toBe("weather");
    expect(findWidgetTemplate("WEATHER")?.id).toBe("weather");
    expect(findWidgetTemplate("  Weather  ")?.id).toBe("weather");
    expect(findWidgetTemplate("nope")).toBeUndefined();
    // Localized metadata follows the active language at call time.
    setLanguageMode("zh");
    const zhName = findWidgetTemplate("weather")?.name;
    setLanguageMode("en");
    const enName = findWidgetTemplate("weather")?.name;
    expect(zhName).toBe("天气");
    expect(enName).toBe("Weather");
  });

  it("renders every template in WidgetPreviewCard without validation errors", () => {
    for (const template of widgetTemplates()) {
      const spec = template.spec as { name: string };
      const view = render(createElement(WidgetPreviewCard, { code: JSON.stringify(template.spec) }));
      expect(view.container.querySelector(".chart-error-text")).toBeNull();
      expect(view.container.textContent).toContain(spec.name);
      view.unmount();
    }
  });

  it("renders isomorphic bilingual catalog text with all node and source types", () => {
    const zh = widgetCatalogText("zh");
    const en = widgetCatalogText("en");
    for (const text of [zh, en]) {
      for (const type of ["COLUMN", "ROW", "TEXT", "SPACER", "PROGRESS", "IMAGE", "GAUGE", "CHART"]) {
        expect(text).toContain(type);
      }
      for (const type of ["STATIC", "HTTP", "SCRIPT", "SYSTEM"]) {
        expect(text).toContain(type);
      }
      expect(text).toContain("WidgetSpec v3 catalog");
      expect(text).toContain("limits");
      expect(text).toContain("visibleIf");
      expect(text).toContain("deviceFacts");
      expect(text).toContain("temperatureC");
      expect(text).toContain("usedPercent");
      expect(text).toContain("connected");
      expect(text).toContain("BATTERY=percent,charging,status");
    }
    expect(zh).not.toBe(en);
    expect(zh).toContain("根节点只能是 COLUMN 或 ROW");
    expect(en).toContain("Root must be COLUMN or ROW");
    const index = widgetTemplateIndexText("zh");
    for (const id of EXPECTED_IDS) expect(index).toContain(id);
  });

  it("renders the bilingual catalog root line from root.note", () => {
    const zh = widgetCatalogText("zh");
    const en = widgetCatalogText("en");
    expect(zh).toContain("root: COLUMN|ROW — 根节点只能是 COLUMN 或 ROW");
    expect(en).toContain("root: COLUMN|ROW — Root must be COLUMN or ROW");
    expect(zh.split("\n").find((line) => line.startsWith("root:"))).not.toBe(
      en.split("\n").find((line) => line.startsWith("root:")),
    );
  });

  it("intercepts widget_generate with catalog, templates, and errors", async () => {
    const weather = await execTool("widget_generate", { template: "weather" });
    expect(weather.ok).toBe(true);
    expect(weather.result).toContain("temperature_2m");
    expect(weather.result).toContain("TEMPLATE weather");

    const catalog = await execTool("widget_generate", {});
    expect(catalog.ok).toBe(true);
    expect(catalog.result).toContain("WidgetSpec v3 catalog");
    for (const id of EXPECTED_IDS) expect(catalog.result).toContain(id);
  });

  it("returns ok:false with interpolated ids for unknown templates in zh and en", async () => {
    setLanguageMode("zh");
    const zh = await execTool("widget_generate", { template: "nope" });
    expect(zh.ok).toBe(false);
    expect(zh.result.startsWith("ERROR:")).toBe(true);
    expect(zh.result).toContain("nope");
    for (const id of EXPECTED_IDS) expect(zh.result).toContain(id);

    setLanguageMode("en");
    const en = await execTool("widget_generate", { template: "nope" });
    expect(en.ok).toBe(false);
    expect(en.result.startsWith("ERROR:")).toBe(true);
    expect(en.result).toContain("nope");
    expect(en.result).toContain("Unknown template");
    for (const id of EXPECTED_IDS) expect(en.result).toContain(id);
  });

  it("returns a complete catalog contract from widget_generate in zh and en", async () => {
    setLanguageMode("zh");
    const catalog = await execTool("widget_generate", {});
    expect(catalog.ok).toBe(true);
    expect(catalog.result).toContain("spec:");
    expect(catalog.result).toContain("schemaVersion");
    expect(catalog.result).toContain("background");
    expect(catalog.result).toContain("padding");
    expect(catalog.result).toContain("60 点");
    expect(catalog.result).toContain("ctx");
    expect(catalog.result).toContain("andagent.tool");
    expect(catalog.result).toContain(" — ");

    const en = widgetCatalogText("en");
    expect(en).toContain("spec:");
    expect(en).toContain("schemaVersion");
    expect(en).toContain("background");
    expect(en).toContain("padding");
    expect(en).toContain("60 points");
    expect(en).toContain("ctx");
    expect(en).toContain("andagent.tool");
    expect(en).toContain(" — ");
    expect(en).toContain("STEPS_TODAY requires Health Connect");
    expect(en).toContain("all other SYSTEM providers are permission-free");
    expect(en).not.toContain("permission-free device facts");
  });

  it("runs the agenda script with the local clock date and handles tool errors", () => {
    const script = scriptOf("agenda", "cal");
    const calls: Array<{ name: string; args: unknown }> = [];
    const ctx = {
      now: "2025-12-25T17:00:00Z",
      sources: { clk: { date: "2026-12-26", time: "01:00", timezone: "Asia/Shanghai" } },
    };
    const result = runScript(script, ctx, (name, argsJson) => {
      calls.push({ name, args: JSON.parse(argsJson) });
      return JSON.stringify({ count: 1, events: [{ title: "晨会", begin: "2026-12-26 09:30" }] });
    });
    expect(calls).toHaveLength(1);
    expect(calls[0].name).toBe("calendar_events");
    expect(calls[0].args).toEqual({ start: "2026-12-26 00:00", end: "2026-12-26 23:59" });
    expect(result).toEqual({ title: "晨会", time: "09:30", count: "1" });

    const denied = runScript(script, ctx, () => "ERROR: 权限未授予");
    expect(denied).toEqual({ title: "日程不可用", time: "--:--", count: "—" });

    const invalidShape = runScript(script, ctx, () => JSON.stringify({ events: "oops" }));
    expect(invalidShape).toEqual({ title: "日程不可用", time: "--:--", count: "—" });
    const noValidObjects = runScript(script, ctx, () => JSON.stringify({ events: [null] }));
    expect(noValidObjects).toEqual({ title: "日程不可用", time: "--:--", count: "—" });
    const arrayOnly = runScript(script, ctx, () => JSON.stringify({ events: [[]] }));
    expect(arrayOnly).toEqual({ title: "日程不可用", time: "--:--", count: "—" });
    const nestedArrays = runScript(script, ctx, () => JSON.stringify({ events: [[1], [2]] }));
    expect(nestedArrays).toEqual({ title: "日程不可用", time: "--:--", count: "—" });
    const mixedArrays = runScript(script, ctx, () =>
      JSON.stringify({ events: [[], { title: "评审", begin: "2026-12-26 14:00" }, [3]] }),
    );
    expect(mixedArrays).toEqual({ title: "评审", time: "14:00", count: "1" });

    const empty = runScript(script, ctx, () => JSON.stringify({ events: [] }));
    expect(empty).toEqual({ title: "今日暂无日程", time: "--:--", count: "0" });

    const badFields = runScript(script, ctx, () =>
      JSON.stringify({ events: [{ title: 123, begin: 456 }] }),
    );
    expect(badFields).toEqual({ title: "未命名", time: "--:--", count: "1" });

    const fallbackCalls: Array<{ start?: string }> = [];
    runScript(script, { now: "2025-12-25T17:00:00Z", sources: { clk: { date: "bad" } } }, (_name, argsJson) => {
      fallbackCalls.push(JSON.parse(argsJson) as { start?: string });
      return "ERROR: 权限未授予";
    });
    expect(fallbackCalls).toHaveLength(1);
    expect(fallbackCalls[0].start).toMatch(/^\d{4}-\d{2}-\d{2} 00:00$/);
    expect(fallbackCalls[0].start).not.toBe("2025-12-25 00:00");
  });

  it("runs the steps script and handles tool errors", () => {
    const script = scriptOf("steps", "steps");
    const result = runScript(script, {}, () =>
      JSON.stringify({ date: "2026-12-26", steps: 5230, timezone: "Asia/Shanghai", note: "" }),
    );
    expect(result).toEqual({ steps: "5230", pct: "65" });
    expect(runScript(script, {}, () => "ERROR: 权限未授予")).toEqual({});
  });

  it("runs the trend script and matches the template sample", () => {
    const script = scriptOf("trend", "hist");
    const daily = [4200, 5100, 3900, 6200, 5800, 7100, 5230].map((steps, i) => ({
      date: `2026-12-${20 + i}`,
      steps,
    }));
    const result = runScript(script, {}, () => JSON.stringify({ daily, total: 37530 }));
    const expected = {
      series: "4200,5100,3900,6200,5800,7100,5230",
      avgSeries: "4200,4650,4400,5067,5300,6367,6043",
      today: "5230",
      total: "37530",
    };
    expect(result).toEqual(expected);
    const t = findWidgetTemplate("trend");
    const sample = (t?.spec as { data: { sources: { hist: { sample: Record<string, string> } } } })
      .data.sources.hist.sample;
    expect(result).toEqual(sample);
  });

  it("rejects missing or invalid steps/trend script data instead of fabricating zeros", () => {
    const steps = scriptOf("steps", "steps");
    expect(runScript(steps, {}, () => JSON.stringify({ steps: null }))).toEqual({});
    expect(runScript(steps, {}, () => JSON.stringify({}))).toEqual({});
    expect(runScript(steps, {}, () => JSON.stringify({ steps: "" }))).toEqual({});
    expect(runScript(steps, {}, () => JSON.stringify({ steps: -5 }))).toEqual({});
    expect(runScript(steps, {}, () => JSON.stringify({ steps: false }))).toEqual({});
    expect(runScript(steps, {}, () => JSON.stringify({ steps: [] }))).toEqual({});
    expect(runScript(steps, {}, () => JSON.stringify({ steps: "   " }))).toEqual({});

    const trend = scriptOf("trend", "hist");
    expect(runScript(trend, {}, () => JSON.stringify({ daily: [{}] }))).toEqual({});
    expect(runScript(trend, {}, () => JSON.stringify({}))).toEqual({});
    expect(runScript(trend, {}, () => JSON.stringify({ daily: [] }))).toEqual({});
    expect(
      runScript(trend, {}, () => JSON.stringify({ daily: [{ steps: false }, { steps: [] }, { steps: "   " }] })),
    ).toEqual({});
    expect(
      runScript(trend, {}, () =>
        JSON.stringify({ daily: [{ steps: 100 }, { steps: 200 }], total: false }),
      ).total,
    ).toBe("300");

    const stepsHist = scriptOf("steps", "hist");
    expect(runScript(stepsHist, {}, () => JSON.stringify({ daily: [{}] }))).toEqual({});
    expect(runScript(stepsHist, {}, () => JSON.stringify({}))).toEqual({});
  });

  it("skips invalid history entries and computes trend total from valid values", () => {
    const trend = scriptOf("trend", "hist");
    const mixed = runScript(trend, {}, () =>
      JSON.stringify({
        daily: [{ steps: 100 }, { steps: null }, {}, { steps: "bad" }, { steps: -1 }, { steps: 200 }],
      }),
    );
    expect(mixed).toEqual({
      series: "100,200",
      avgSeries: "100,150",
      today: "200",
      total: "300",
    });
    const explicitTotal = runScript(trend, {}, () =>
      JSON.stringify({ daily: [{ steps: 100 }, { steps: null }, { steps: 200 }], total: 999 }),
    );
    expect(explicitTotal.total).toBe("999");

    const stepsHist = scriptOf("steps", "hist");
    const mixedHist = runScript(stepsHist, {}, () =>
      JSON.stringify({
        daily: [{ steps: 100 }, { steps: null }, {}, null, { steps: -1 }, { steps: "" }, { steps: "bad" }, { steps: 200 }],
      }),
    );
    expect(mixedHist).toEqual({ series: "100,200", today: "200" });
  });

  it("keeps only the last 60 valid history points for steps and trend", () => {
    const daily = Array.from({ length: 65 }, (_, i) => ({ steps: i + 1 }));
    const payload = JSON.stringify({ daily });

    const stepsHist = scriptOf("steps", "hist");
    const stepsResult = runScript(stepsHist, {}, () => payload);
    const stepsSeries = stepsResult.series.split(",");
    expect(stepsSeries).toHaveLength(60);
    expect(stepsSeries.slice(0, 2)).toEqual(["6", "7"]);
    expect(stepsSeries.slice(-2)).toEqual(["64", "65"]);
    expect(stepsResult.today).toBe("65");

    const trend = scriptOf("trend", "hist");
    const trendResult = runScript(trend, {}, () => payload);
    const trendSeries = trendResult.series.split(",");
    expect(trendSeries).toHaveLength(60);
    expect(trendSeries.slice(0, 2)).toEqual(["6", "7"]);
    expect(trendSeries.slice(-2)).toEqual(["64", "65"]);
    expect(trendResult.today).toBe("65");
    expect(trendResult.total).toBe("2130");
    expect(trendResult.avgSeries.split(",")).toHaveLength(60);
  });

  it("documents source schema hard limits and bilingual rules", () => {
    const catalog = catalogJson as unknown as {
      spec: { schema: { properties: { data: { properties: { sources: Record<string, unknown> } } } } };
      sources: Record<
        string,
        {
          schema: { properties: Record<string, Record<string, unknown>> };
          note: { zh: string; en: string };
        }
      >;
      rules: Array<{ zh: string; en: string }>;
    };
    const http = catalog.sources.HTTP.schema.properties;
    const headers = http.headers as {
      maxProperties: number;
      propertyNames: { pattern: string };
      additionalProperties: { type: string; maxLength: number };
    };
    expect(headers.maxProperties).toBe(8);
    expect(headers.propertyNames.pattern).toBe("^[A-Za-z0-9-]{1,64}$");
    expect(headers.additionalProperties.maxLength).toBe(512);
    const httpDepends = http.dependsOn as {
      maxItems: number;
      uniqueItems: boolean;
      items: { pattern: string };
    };
    expect(httpDepends.maxItems).toBe(8);
    expect(httpDepends.uniqueItems).toBe(true);
    expect(httpDepends.items.pattern).toBe("^[a-z][a-z0-9_]{0,31}$");
    const scriptDepends = catalog.sources.SCRIPT.schema.properties.dependsOn as {
      maxItems: number;
      uniqueItems: boolean;
    };
    expect(scriptDepends.maxItems).toBe(8);
    expect(scriptDepends.uniqueItems).toBe(true);

    const staticProps = catalog.sources.STATIC.schema.properties;
    const staticValue = staticProps.value as {
      maxProperties: number;
      minProperties: number;
      additionalProperties: { maxLength: number };
    };
    expect(staticValue.maxProperties).toBe(32);
    expect(staticValue.minProperties).toBe(1);
    expect(staticValue.additionalProperties.maxLength).toBe(400);
    for (const type of ["STATIC", "HTTP", "SCRIPT", "SYSTEM"]) {
      const props = catalog.sources[type].schema.properties;
      for (const key of ["value", "sample", "fallback"]) {
        const prop = props[key];
        if (!prop) continue;
        expect(prop.maxProperties, `${type}.${key}`).toBe(32);
        expect(
          (prop.additionalProperties as { maxLength: number }).maxLength,
          `${type}.${key}`,
        ).toBe(400);
      }
    }
    const dataSources = catalog.spec.schema.properties.data.properties.sources as {
      maxProperties: number;
      propertyNames: { pattern: string };
    };
    expect(dataSources.maxProperties).toBe(8);
    expect(dataSources.propertyNames.pattern).toBe("^[a-z][a-z0-9_]{0,31}$");

    const zhRules = catalog.rules.map((r) => r.zh).join("\n");
    const enRules = catalog.rules.map((r) => r.en).join("\n");
    expect(zhRules).toContain("dependsOn 最多 8 项");
    expect(zhRules).toContain("headers 最多 8 个");
    expect(enRules).toContain("at most 8 unique entries");
    expect(enRules).toContain("at most 8, names match");
    expect(catalog.sources.HTTP.note.zh).toContain("pick 后的对象所有字段必须是非 null 标量");
    expect(catalog.sources.HTTP.note.en).toContain("after pick, every field must be a non-null scalar");
  });

  it("keeps every template within node/depth limits and references defined source fields", () => {
    interface RawNode {
      type: string;
      binding?: string;
      source?: string;
      field?: string;
      visibleIf?: { source?: string; field?: string };
      children?: RawNode[];
    }
    interface RawSpec {
      root: RawNode;
      data?: {
        sources?: Record<
          string,
          {
            type?: string;
            sample?: Record<string, string>;
            value?: Record<string, string>;
            fallback?: Record<string, string>;
          }
        >;
      };
    }
    for (const template of widgetTemplates()) {
      const spec = template.spec as RawSpec;
      const nodes: RawNode[] = [];
      let maxDepth = 0;
      const visit = (node: RawNode, depth: number) => {
        nodes.push(node);
        maxDepth = Math.max(maxDepth, depth);
        for (const child of node.children ?? []) visit(child, depth + 1);
      };
      visit(spec.root, 1);
      expect(nodes.length, template.id).toBeGreaterThanOrEqual(6);
      expect(nodes.length, template.id).toBeLessThanOrEqual(16);
      expect(maxDepth, template.id).toBeLessThanOrEqual(3);
      const sources = spec.data?.sources ?? {};
      const keysOf = (name: string): Set<string> => {
        const source = sources[name];
        expect(source, `${template.id} source ${name}`).toBeTruthy();
        return new Set([
          ...Object.keys(source?.sample ?? {}),
          ...Object.keys(source?.value ?? {}),
          ...Object.keys(source?.fallback ?? {}),
        ]);
      };
      for (const node of nodes) {
        if (node.binding === "DATA") {
          expect(node.source, template.id).toBeTruthy();
          const keys = keysOf(node.source as string);
          expect(keys.has(node.field as string), `${template.id} ${node.source}.${node.field}`).toBe(true);
        }
        if (node.visibleIf) {
          const { source, field } = node.visibleIf;
          expect(source, template.id).toBeTruthy();
          const keys = keysOf(source as string);
          expect(keys.has(field as string), `${template.id} visibleIf ${source}.${field}`).toBe(true);
        }
      }
      if (template.id === "network") {
        expect(Object.values(sources).some((source) => source.type === "HTTP")).toBe(false);
      }
    }
  });

  it("rejects widget_generate when both spec_json and template are given without calling the bridge", async () => {
    const toolExec = vi.fn();
    window.AndroidBridge = { toolExec } as unknown as NonNullable<typeof window.AndroidBridge>;
    const result = await execTool("widget_generate", { spec_json: "{}", template: "clock" });
    expect(result.ok).toBe(false);
    expect(result.result).toBe(translate("widgetGenerateOneOf"));
    expect(toolExec).not.toHaveBeenCalled();
  });

  it("rejects validate_only without spec_json", async () => {
    const result = await execTool("widget_generate", { validate_only: "true" });
    expect(result.ok).toBe(false);
    expect(result.result).toBe(translate("widgetValidateNeedsSpec"));
  });

  it("returns a bilingual app-only error for spec_json without a device bridge", async () => {
    const zh = await execTool("widget_generate", { spec_json: "{}", validate_only: "true" });
    expect(zh.ok).toBe(false);
    expect(zh.result).toBe(translate("widgetSpecNeedsApp"));
    setLanguageMode("en");
    const en = await execTool("widget_generate", { spec_json: "{}", validate_only: "true" });
    expect(en.ok).toBe(false);
    expect(en.result).toBe(translate("widgetSpecNeedsApp"));
    expect(en.result).not.toBe(zh.result);
  });

  it("forwards spec_json to the native bridge when available", async () => {
    const toolExec = vi.fn((id: string, _name: string, _argsJson: string) => {
      window.__andagent?.receive(JSON.stringify({ type: "tool.result", id, ok: true, result: "VALID: ok" }));
    });
    window.AndroidBridge = { toolExec } as unknown as NonNullable<typeof window.AndroidBridge>;
    const args = { spec_json: '{"version":3}', validate_only: "true" };
    const result = await execTool("widget_generate", args);
    expect(result).toEqual({ ok: true, result: "VALID: ok" });
    expect(toolExec).toHaveBeenCalledOnce();
    expect(toolExec.mock.calls[0][1]).toBe("widget_generate");
    const forwarded = JSON.parse(toolExec.mock.calls[0][2]) as Record<string, unknown>;
    expect(forwarded.spec_json).toBe(args.spec_json);
    expect(forwarded.validate_only).toBe("true");
  });
});
