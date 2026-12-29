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
  return repoFile("app/src/main/java/com/dc/andagent/tools/UsbEthernetTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/UsbEthernetRules.kt");
}

describe("R163 usb_ethernet mirror alignment", () => {
  it("registers usb_ethernet with exact parameter types/descriptions and no required params", () => {
    const def = findTool("usb_ethernet");
    expect(def.parameters?.properties?.action?.type).toBe("string");
    expect(def.parameters?.properties?.action?.description).toBe(
      "status（默认）当前以太网连接与 USB 网卡候选 | list 全部 USB 设备与应用可见的网络接口",
    );
    expect(def.parameters?.properties?.sample_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.sample_ms?.description).toBe(
      "status 可选：采样窗口毫秒，默认 0 不采样；>0 时范围 500-10000，要求当前存在以太网接口，返回该接口窗口内 rx/tx 速率",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin UsbEthernetTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("usb_ethernet").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["usb_ethernet"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("USB 有线网卡");
    expect(meta.labelEn).toBe("USB Ethernet");
    expect(meta.icon).toBe("plug");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_ethernet")).toBe(false);
  });

  it("Kotlin UsbEthernetRules source keeps key VID/PID and driver facts", () => {
    const source = kotlinRulesSource();
    expect(source).toContain("0b95");
    expect(source).toContain("1790");
    expect(source).toContain("0bda");
    expect(source).toContain("8152");
    expect(source).toContain("cdc_ether");
    expect(source).toContain("gkiBuild");
    expect(source).not.toContain("import android.");
  });

  it("MainActivity registers usb_ethernet with UsbEthernetTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    const line = source
      .split("\n")
      .find((l) => l.includes('"usb_ethernet"'));
    expect(line, "usb_ethernet registration line not found").toBeTruthy();
    expect(line).toContain("UsbEthernetTool");
  });

  it("Kotlin parameter descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const strMatch = source.match(/strParam\("([^"]+)"\)/);
    const intMatch = source.match(/intParam\("([^"]+)"\)/);
    expect(strMatch, "strParam description not found").toBeTruthy();
    expect(intMatch, "intParam description not found").toBeTruthy();
    const def = findTool("usb_ethernet");
    expect(def.parameters?.properties?.action?.description).toBe(strMatch![1]);
    expect(def.parameters?.properties?.sample_ms?.description).toBe(intMatch![1]);
  });

  it("bridge marks usb_ethernet as a long task (sample_ms up to 10s)", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).toContain('LONG_TASK_TOOLS.add("usb_ethernet")');
  });
});
