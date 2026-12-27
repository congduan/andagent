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

/** 读取 Kotlin UsbHidTools 源码（支持从仓库根或 web/ 目录运行）。 */
function kotlinToolSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/UsbHidTools.kt");
}

/** 读取 Kotlin HidReportDescriptor 源码（校验其为纯 JVM）。 */
function kotlinDescriptorSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/usb/HidReportDescriptor.kt");
}

function kotlinDescription(source: string, tool: string): string {
  const match = source.match(new RegExp(`"${tool}"\\s*->\\s*"([^"]+)"`));
  expect(match, `Kotlin description not found for ${tool}`).toBeTruthy();
  return match![1];
}

describe("R158 usb_hid mirror alignment", () => {
  it("registers usb_hid_list with no parameters and no required params", () => {
    const def = findTool("usb_hid_list");
    expect(def.parameters?.required).toEqual([]);
    expect(def.parameters?.properties).toEqual({});
  });

  it("registers usb_hid_read with expected parameter schema and no required params", () => {
    const def = findTool("usb_hid_read");
    const props = def.parameters?.properties;
    expect(props?.device_id?.type).toBe("integer");
    expect(props?.vid_pid?.type).toBe("string");
    expect(props?.interface?.type).toBe("integer");
    expect(props?.duration_ms?.type).toBe("integer");
    expect(props?.max_reports?.type).toBe("integer");
    expect(props?.decode?.type).toBe("string");
    expect(props?.decode?.enum).toEqual(["auto", "keyboard", "raw"]);
    expect(def.parameters?.required).toEqual([]);

    const source = kotlinToolSource();
    const enumMatch = source.match(
      /"decode"\s+to\s+buildJsonObject\s*\{[\s\S]*?put\("enum",\s*JsonArray\(listOf\(([\s\S]*?)\)\.map/,
    );
    expect(enumMatch, "Kotlin decode enum not found").toBeTruthy();
    const kotlinEnum = [...enumMatch![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(kotlinEnum).toEqual(props?.decode?.enum);
  });

  it("usb_hid_read parameter descriptions match Kotlin UsbHidTools exactly", () => {
    const source = kotlinToolSource();
    const props = findTool("usb_hid_read").parameters?.properties;
    const extract = (helper: string, name: string): string | undefined => {
      const direct = source.match(new RegExp(`"${name}"\\s+to\\s+${helper}\\("([^"]+)"\\)`));
      if (direct) return direct[1];
      const block = source.match(
        new RegExp(`"${name}"\\s+to\\s+buildJsonObject\\s*\\{[\\s\\S]*?put\\("description",\\s*"([^"]+)"\\)`),
      );
      return block?.[1];
    };
    const cases: Array<[string, string]> = [
      ["device_id", "intParam"],
      ["vid_pid", "strParam"],
      ["interface", "intParam"],
      ["duration_ms", "intParam"],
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

  it("tool descriptions match Kotlin UsbHidTools exactly", () => {
    const source = kotlinToolSource();
    for (const tool of ["usb_hid_list", "usb_hid_read"]) {
      const expected = kotlinDescription(source, tool);
      expect(findTool(tool).description, `description mismatch for ${tool}`).toBe(expected);
    }
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const listMeta = TOOL_META["usb_hid_list"];
    expect(listMeta).toBeTruthy();
    expect(listMeta.label).toBe("HID 设备列表");
    expect(listMeta.labelEn).toBe("USB HID list");
    expect(listMeta.icon).toBe("plug");
    expect(listMeta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_hid_list")).toBe(false);

    const readMeta = TOOL_META["usb_hid_read"];
    expect(readMeta).toBeTruthy();
    expect(readMeta.label).toBe("读取 HID 输入");
    expect(readMeta.labelEn).toBe("Read HID input");
    expect(readMeta.icon).toBe("keyboard");
    expect(readMeta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_hid_read")).toBe(false);
  });

  it("keeps HidReportDescriptor.kt pure JVM (no android imports)", () => {
    const source = kotlinDescriptorSource();
    expect(source).not.toMatch(/^\s*import\s+android\./m);
    expect(source).toContain("object HidReportDescriptor");
    expect(source).toContain("object HidKeyboard");
  });

  it("registers both tools in MainActivity", () => {
    const main = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(main).toMatch(/"usb_hid_list"\s+to\s+UsbHidTool\(/);
    expect(main).toMatch(/"usb_hid_read"\s+to\s+UsbHidTool\(/);
    expect(main).toContain("import com.dc.andagent.tools.UsbHidTool");
  });
});
