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
  return repoFile("app/src/main/java/com/dc/andagent/tools/SensorProbeTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/SensorProbeRules.kt");
}

describe("R164 sensor_probe mirror alignment", () => {
  it("registers sensor_probe with exact parameter types/descriptions and no required params", () => {
    const def = findTool("sensor_probe");
    expect(def.parameters?.properties?.action?.type).toBe("string");
    expect(def.parameters?.properties?.action?.description).toBe(
      "level（默认）水平仪 | metal 磁力计铁磁扰动探测",
    );
    expect(def.parameters?.properties?.window_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.window_ms?.description).toBe(
      "level 可选：采样窗口毫秒，默认 600，范围 100-3000；仅 action=level",
    );
    expect(def.parameters?.properties?.baseline_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.baseline_ms?.description).toBe(
      "metal 可选：基线采样窗口毫秒，默认 1500，范围 500-5000；仅 action=metal",
    );
    expect(def.parameters?.properties?.duration_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.duration_ms?.description).toBe(
      "metal 可选：探测采样窗口毫秒，默认 3000，范围 500-15000；仅 action=metal",
    );
    expect(def.parameters?.properties?.threshold_ut?.type).toBe("number");
    expect(def.parameters?.properties?.threshold_ut?.description).toBe(
      "metal 可选：矢量差报警阈值（µT），默认 8.0，范围 0.5-100.0；仅 action=metal",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin SensorProbeTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("sensor_probe").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["sensor_probe"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("传感器探测");
    expect(meta.labelEn).toBe("Sensor probe");
    expect(meta.icon).toBe("compass");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("sensor_probe")).toBe(false);
  });

  it("Kotlin SensorProbeRules source is pure JVM and keeps key identifiers", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    expect(source).toContain("MIN_BASELINE_UT");
    expect(source).toContain("tiltFromGravity");
    expect(source).toContain("analyzeMetal");
    expect(source).toContain("LIMITS");
  });

  it("MainActivity registers sensor_probe with SensorProbeTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    const line = source
      .split("\n")
      .find((l) => l.includes('"sensor_probe"'));
    expect(line, "sensor_probe registration line not found").toBeTruthy();
    expect(line).toContain("SensorProbeTool");
  });

  it("bridge marks sensor_probe in both device capability lines", () => {
    const bridge = repoFile("web/src/bridge.ts");
    const lines = bridge.split("\n").filter((l) => l.includes("sensor_read / sensor_probe / location_get"));
    expect(lines.length).toBeGreaterThanOrEqual(2);
    const zh = lines.find((l) => l.includes("- 设备状态："));
    const en = lines.find((l) => l.includes("- Device:"));
    expect(zh, "Chinese device capability line missing sensor_probe").toBeTruthy();
    expect(en, "English device capability line missing sensor_probe").toBeTruthy();
  });

  it("bridge marks sensor_probe as a long-task tool (baseline + duration serial windows)", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).toContain('LONG_TASK_TOOLS.add("sensor_probe")');
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly (all five params)", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(5);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      numParam: "number",
    };
    const def = findTool("sensor_probe");
    const keys = ["action", "window_ms", "baseline_ms", "duration_ms", "threshold_ut"];
    expect(matches.map((m) => m[1])).toEqual(keys);
    matches.forEach((m) => {
      const key = m[1];
      expect(key).toBe(keys[matches.indexOf(m)]);
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    });
  });
});
