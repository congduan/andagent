import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";

type ToolDef = {
  name: string;
  description?: string;
  parameters?: {
    properties?: Record<string, { type?: string; description?: string }>;
    required?: string[];
  };
};

const defs = EXTRA_TOOL_DEFS as unknown as ToolDef[];
const findTool = (name: string): ToolDef => {
  const def = defs.find((t) => t.name === name);
  expect(def, `missing tool ${name}`).toBeTruthy();
  return def as ToolDef;
};

/** 读取仓库内文件（支持从仓库根或 web/ 目录运行）。 */
function repoFile(rel: string): string {
  const candidates = [resolve(process.cwd(), "..", rel), resolve(process.cwd(), rel)];
  const path = candidates.find((p) => existsSync(p)) ?? candidates[0];
  return readFileSync(path, "utf8");
}

function kotlinToolSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/TempCurveTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/TempCurveRules.kt");
}

describe("R166 temp_curve mirror alignment", () => {
  it("registers temp_curve with exact parameter type/description and no required params", () => {
    const def = findTool("temp_curve");
    expect(def.parameters?.properties?.duration_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.duration_ms?.description).toBe(
      "采样窗口毫秒，默认 60000，范围 5000-600000",
    );
    expect(def.parameters?.properties?.interval_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.interval_ms?.description).toBe(
      "采样间隔毫秒，默认 1000，范围 200-10000，且必须小于 duration_ms",
    );
    expect(def.parameters?.properties?.source?.type).toBe("string");
    expect(def.parameters?.properties?.source?.description).toBe(
      "温度来源：auto（默认）有环境温度传感器就用，否则用电池温度 | ambient 环境温度传感器 | battery 电池温度",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin TempCurveTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("temp_curve").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["temp_curve"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("温度曲线");
    expect(meta.labelEn).toBe("Temperature curve");
    expect(meta.icon).toBe("thermometer");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("temp_curve")).toBe(false);
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(3);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      numParam: "number",
    };
    const def = findTool("temp_curve");
    expect(matches.map((m) => m[1])).toEqual(["duration_ms", "interval_ms", "source"]);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("Kotlin TempCurveRules source is pure JVM and keeps key identifiers", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    expect(source).toContain("fun analyze");
    expect(source).toContain("fun parseArgs");
    expect(source).toContain("LIMITS");
    expect(source).toContain("STABLE_DELTA");
    expect(source).toContain("linearityFor");
    expect(source).toContain("verdictFor");
    expect(source).toContain("halfDropMs");
    expect(source).toContain("trendConsistencyPct");
  });

  it("MainActivity registers temp_curve with TempCurveTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    const line = source
      .split("\n")
      .find((l) => l.includes('"temp_curve"'));
    expect(line, "temp_curve registration line not found").toBeTruthy();
    expect(line).toContain("TempCurveTool");
  });

  it("bridge marks temp_curve in both device capability lines and adds it to LONG_TASK_TOOLS", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).toContain('LONG_TASK_TOOLS.add("temp_curve")');
    const lines = bridge.split("\n").filter((l) => l.includes("sensor_read / sensor_probe / location_get"));
    expect(lines.length).toBeGreaterThanOrEqual(2);
    const zh = lines.find((l) => l.includes("- 设备状态："));
    const en = lines.find((l) => l.includes("- Device:"));
    expect(zh, "Chinese device capability line missing sensor_probe").toBeTruthy();
    expect(en, "English device capability line missing sensor_probe").toBeTruthy();
    expect(zh).toContain("temp_curve");
    expect(en).toContain("temp_curve");
  });

  it("Kotlin TempCurveTool source keeps key output fields and sampling identifiers", () => {
    const source = kotlinToolSource();
    expect(source).toContain("TYPE_AMBIENT_TEMPERATURE");
    expect(source).toContain("ACTION_BATTERY_CHANGED");
    expect(source).toContain("EXTRA_TEMPERATURE");
    expect(source).toContain("halfDropMs");
    expect(source).toContain("trendConsistencyPct");
    expect(source).toContain("requestedSource");
    expect(source).toContain("slopeCPerMin");
    expect(source).toContain("verdictText");
    expect(source).toContain("sourceNote");
    expect(source).toContain("LIMITS");
  });
});
