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
  return repoFile("app/src/main/java/com/dc/andagent/tools/GaitTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/GaitRules.kt");
}

describe("R165 gait_analyze mirror alignment", () => {
  it("registers gait_analyze with exact parameter type/description and no required params", () => {
    const def = findTool("gait_analyze");
    expect(def.parameters?.properties?.duration_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.duration_ms?.description).toBe(
      "采样窗口毫秒，默认 10000，范围 3000-30000",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin GaitTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("gait_analyze").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["gait_analyze"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("步态检测");
    expect(meta.labelEn).toBe("Gait analysis");
    expect(meta.icon).toBe("activity");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("gait_analyze")).toBe(false);
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(1);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      numParam: "number",
    };
    const key = matches[0][1];
    expect(key).toBe("duration_ms");
    const def = findTool("gait_analyze");
    expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[matches[0][2]]);
    expect(def.parameters?.properties?.[key]?.description).toBe(matches[0][3]);
  });

  it("Kotlin GaitRules source is pure JVM and keeps key identifiers", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    expect(source).toContain("analyze");
    expect(source).toContain("parseArgs");
    expect(source).toContain("LIMITS");
    expect(source).toContain("MIN_STEP_AMPLITUDE");
    expect(source).toContain("cadenceBand");
  });

  it("MainActivity registers gait_analyze with GaitTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    const line = source
      .split("\n")
      .find((l) => l.includes('"gait_analyze"'));
    expect(line, "gait_analyze registration line not found").toBeTruthy();
    expect(line).toContain("GaitTool");
  });

  it("bridge marks gait_analyze in both device capability lines and keeps it off the long-task list (max 30s < 65s budget)", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).not.toContain('LONG_TASK_TOOLS.add("gait_analyze")');
    const longTaskBlock = bridge.slice(bridge.indexOf("const LONG_TASK_TOOLS"), bridge.indexOf("LONG_TASK_TOOLS.add"));
    expect(longTaskBlock).not.toContain("gait_analyze");
    const lines = bridge.split("\n").filter((l) => l.includes("sensor_read / sensor_probe / location_get"));
    expect(lines.length).toBeGreaterThanOrEqual(2);
    const zh = lines.find((l) => l.includes("- 设备状态："));
    const en = lines.find((l) => l.includes("- Device:"));
    expect(zh, "Chinese device capability line missing sensor_probe").toBeTruthy();
    expect(en, "English device capability line missing sensor_probe").toBeTruthy();
    expect(zh).toContain("gait_analyze");
    expect(en).toContain("gait_analyze");
  });

  it("GaitTool schemaOf declares only duration_ms", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.map((m) => m[1])).toEqual(["duration_ms"]);
    expect(source).not.toContain("window_ms");
  });
});
