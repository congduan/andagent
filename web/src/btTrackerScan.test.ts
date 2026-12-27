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

/** 读取 Kotlin TrackerScanTool 源码（支持从仓库根或 web/ 目录运行）。 */
function kotlinToolSource(): string {
  const rel = "app/src/main/java/com/dc/andagent/tools/TrackerScanTool.kt";
  const candidates = [resolve(process.cwd(), "..", rel), resolve(process.cwd(), rel)];
  const path = candidates.find((p) => existsSync(p)) ?? candidates[0];
  return readFileSync(path, "utf8");
}

describe("R156 bt_tracker_scan mirror alignment", () => {
  it("registers bt_tracker_scan with integer duration_ms and no required params", () => {
    const def = findTool("bt_tracker_scan");
    expect(def.parameters?.properties?.duration_ms?.type).toBe("integer");
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin TrackerScanTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("bt_tracker_scan").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["bt_tracker_scan"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("追踪器扫描");
    expect(meta.labelEn).toBe("Tracker scan");
    expect(meta.icon).toBe("antenna");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("bt_tracker_scan")).toBe(false);
  });

  it("description keeps tracking and Google Find My Device boundary statements", () => {
    const desc = String(findTool("bt_tracker_scan").description ?? "");
    expect(desc).toContain("不判断是否正在被跟踪");
    expect(desc).toContain("Google Find My Device");
  });
});
