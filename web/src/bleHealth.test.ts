import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";

type ToolDef = {
  name: string;
  description?: string;
  parameters?: {
    properties?: Record<string, { type?: string; enum?: string[]; description?: string }>;
    required?: string[];
  };
};

const defs = EXTRA_TOOL_DEFS as unknown as ToolDef[];
const findTool = (name: string): ToolDef => {
  const def = defs.find((t) => t.name === name);
  expect(def, `missing tool ${name}`).toBeTruthy();
  return def as ToolDef;
};

function repoFile(rel: string): string {
  const candidates = [resolve(process.cwd(), "..", rel), resolve(process.cwd(), rel)];
  const path = candidates.find((p) => existsSync(p)) ?? candidates[0];
  return readFileSync(path, "utf8");
}

/** 读取 Kotlin BleHealthTool 源码（支持从仓库根或 web/ 目录运行）。 */
function kotlinToolSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/BleHealthTool.kt");
}

describe("R157 ble_health mirror alignment", () => {
  it("registers ble_health with expected parameter schema and no required params", () => {
    const def = findTool("ble_health");
    const props = def.parameters?.properties;
    expect(props?.service?.type).toBe("string");
    expect(props?.service?.enum).toEqual(["auto", "weight", "blood_pressure", "body_composition"]);
    expect(props?.address?.type).toBe("string");
    expect(props?.duration_ms?.type).toBe("integer");
    expect(props?.listen_ms?.type).toBe("integer");
    expect(def.parameters?.required).toEqual([]);

    const source = kotlinToolSource();
    const enumMatch = source.match(
      /"service"\s+to\s+buildJsonObject\s*\{[\s\S]*?put\("enum",\s*JsonArray\(listOf\(([\s\S]*?)\)\.map/,
    );
    expect(enumMatch, "Kotlin service enum not found").toBeTruthy();
    const kotlinEnum = [...enumMatch![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(kotlinEnum).toEqual(props?.service?.enum);
  });

  it("parameter descriptions match Kotlin BleHealthTool exactly", () => {
    const source = kotlinToolSource();
    const def = findTool("ble_health");
    const props = def.parameters?.properties;
    const extract = (helper: string, name: string): string | undefined => {
      const direct = source.match(new RegExp(`"${name}"\\s+to\\s+${helper}\\("([^"]+)"\\)`));
      if (direct) return direct[1];
      const block = source.match(
        new RegExp(`"${name}"\\s+to\\s+buildJsonObject\\s*\\{[\\s\\S]*?put\\("description",\\s*"([^"]+)"\\)`),
      );
      return block?.[1];
    };
    const cases: Array<[string, string]> = [
      ["service", "strParam"],
      ["address", "strParam"],
      ["duration_ms", "intParam"],
      ["listen_ms", "intParam"],
    ];
    for (const [name, helper] of cases) {
      const expected = extract(helper, name);
      expect(expected, `Kotlin description not found for ${name}`).toBeTruthy();
      expect(props?.[name]?.description, `missing description for ${name}`).toBeTruthy();
      expect(props?.[name]?.description).toBe(expected);
    }
  });

  it("description matches Kotlin BleHealthTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("ble_health").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["ble_health"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("健康档案读取");
    expect(meta.labelEn).toBe("BLE health read");
    expect(meta.icon).toBe("bluetooth");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("ble_health")).toBe(false);
  });

  it("description keeps vendor-private, medical-diagnosis and CCCD boundary statements", () => {
    const desc = String(findTool("ble_health").description ?? "");
    expect(desc).toContain("厂商私有协议");
    expect(desc).toContain("不构成医疗诊断");
    expect(desc).toContain("CCCD 描述符");
    expect(desc).toContain("不主动调用配对 API");
  });

  it("is registered as a long-task tool", () => {
    const source = repoFile("web/src/bridge.ts");
    expect(source).toMatch(/^[ \t]*LONG_TASK_TOOLS\.add\("ble_health"\)/m);
  });
});
