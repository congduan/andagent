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

/** 读取 Kotlin BleHidTool 源码（支持从仓库根或 web/ 目录运行）。 */
function kotlinToolSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/BleHidTool.kt");
}

describe("R159 ble_hid_read mirror alignment", () => {
  it("registers ble_hid_read with expected parameter schema and mirrors Kotlin required handling", () => {
    const def = findTool("ble_hid_read");
    const props = def.parameters?.properties;
    expect(Object.keys(props ?? {}).sort()).toEqual(
      ["address", "decode", "duration_ms", "listen_ms", "max_reports"].sort(),
    );
    expect(props?.address?.type).toBe("string");
    expect(props?.duration_ms?.type).toBe("integer");
    expect(props?.listen_ms?.type).toBe("integer");
    expect(props?.max_reports?.type).toBe("integer");
    expect(props?.decode?.type).toBe("string");
    expect(props?.decode?.enum).toEqual(["auto", "raw"]);

    // Kotlin `schemaOf(...)`（无 required 参数）在 required 为空时省略 required 字段，
    // 因此 web 定义也不得出现 required 键，才是逐字镜像。
    const source = kotlinToolSource();
    const schemaBlock = source.match(/override val parameters = schemaOf\(([\s\S]*?)\n    \)/);
    expect(schemaBlock, "Kotlin schemaOf block not found").toBeTruthy();
    expect(schemaBlock![1]).not.toMatch(/\brequired\b/);
    expect("required" in (def.parameters ?? {})).toBe(false);

    const enumMatch = source.match(
      /"decode"\s+to\s+buildJsonObject\s*\{[\s\S]*?put\("enum",\s*JsonArray\(listOf\(([\s\S]*?)\)\.map/,
    );
    expect(enumMatch, "Kotlin decode enum not found").toBeTruthy();
    const kotlinEnum = [...enumMatch![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(kotlinEnum).toEqual(props?.decode?.enum);
  });

  it("parameter descriptions match Kotlin BleHidTool exactly", () => {
    const source = kotlinToolSource();
    const def = findTool("ble_hid_read");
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
      ["address", "strParam"],
      ["duration_ms", "intParam"],
      ["listen_ms", "intParam"],
      ["max_reports", "intParam"],
      ["decode", "buildJsonObject"],
    ];
    for (const [name, helper] of cases) {
      const expected = extract(helper, name);
      expect(expected, `Kotlin description not found for ${name}`).toBeTruthy();
      expect(props?.[name]?.description, `missing description for ${name}`).toBeTruthy();
      expect(props?.[name]?.description).toBe(expected);
    }
  });

  it("description matches Kotlin BleHidTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("ble_hid_read").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["ble_hid_read"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("BLE 遥控器按键读取");
    expect(meta.labelEn).toBe("BLE HID input read");
    expect(meta.icon).toBe("keyboard");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("ble_hid_read")).toBe(false);
  });

  it("description keeps HOGP, read-only, degradation and honest-boundary statements", () => {
    const desc = String(findTool("ble_hid_read").description ?? "");
    expect(desc).toContain("0x1812");
    expect(desc).toContain("0x2A4B");
    expect(desc).toContain("0x2A4D");
    expect(desc).toContain("0x2A22");
    expect(desc).toContain("pressed/released");
    expect(desc).toContain("CCCD 0x2902");
    expect(desc).toContain("不主动调用配对 API");
    expect(desc).toContain("不切换 Boot 协议模式");
    expect(desc).toContain("退化为原始十六进制");
    expect(desc).toContain("厂商私有报告");
    expect(desc).toContain("只读不模拟按键");
  });

  it("is registered as a long-task tool", () => {
    const source = repoFile("web/src/bridge.ts");
    expect(source).toMatch(/^[ \t]*LONG_TASK_TOOLS\.add\("ble_hid_read"\)/m);
  });
});
