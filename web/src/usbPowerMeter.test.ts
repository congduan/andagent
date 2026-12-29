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
  return repoFile("app/src/main/java/com/dc/andagent/tools/UsbPowerMeterTool.kt");
}

function kotlinCodecSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/UmMeterCodec.kt");
}

describe("R162 usb_power_meter mirror alignment", () => {
  it("registers usb_power_meter with exact parameter types/descriptions and no required params", () => {
    const def = findTool("usb_power_meter");
    expect(def.parameters?.properties?.action?.type).toBe("string");
    expect(def.parameters?.properties?.action?.description).toBe(
      "list（默认）列出已配对蓝牙设备 | read 连接读取采样",
    );
    expect(def.parameters?.properties?.mac?.type).toBe("string");
    expect(def.parameters?.properties?.mac?.description).toBe(
      "read 可选：目标设备 MAC；省略时自动选择唯一已配对的 UM24C/UM25C/UM34C",
    );
    expect(def.parameters?.properties?.duration_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.duration_ms?.description).toBe(
      "read 采样窗口毫秒，默认 5000，范围 1000-30000",
    );
    expect(def.parameters?.properties?.interval_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.interval_ms?.description).toBe(
      "read 采样间隔毫秒，默认 1000，范围 500-5000",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin UsbPowerMeterTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("usb_power_meter").description).toBe(kotlinDesc);
  });

  it("description keeps read-only SPP and model boundary statements", () => {
    const desc = String(findTool("usb_power_meter").description ?? "");
    expect(desc).toContain("UM24C/UM25C/UM34C");
    expect(desc).toContain("经典蓝牙 SPP");
    expect(desc).toContain("0xF0");
    expect(desc).toContain("checksumErrors");
    expect(desc).toContain("TC66C");
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["usb_power_meter"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("USB 功率计");
    expect(meta.labelEn).toBe("USB power meter");
    expect(meta.icon).toBe("plug");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_power_meter")).toBe(false);
  });

  it("bridge marks usb_power_meter as a long task tool", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).toContain('LONG_TASK_TOOLS.add("usb_power_meter")');
  });

  it("Kotlin UmMeterText.LIMITS has at least 7 honest boundaries with key phrases", () => {
    const source = kotlinCodecSource();
    const match = source.match(/object UmMeterText\s*\{[\s\S]*?val LIMITS[\s\S]*?listOf\(([\s\S]*?)\n\s*\)/);
    expect(match, "UmMeterText.LIMITS not found").toBeTruthy();
    const body = match![1];
    const items = Array.from(body.matchAll(/"([^"]+)"/g)).map((m) => m[1]);
    expect(items.length).toBeGreaterThanOrEqual(7);
    expect(body).toContain("0x0963");
    expect(body).toContain("0x0d4c");
    expect(body).toContain("经典蓝牙 SPP");
    expect(body).toContain("0xF0");
    expect(body).toContain("checksumErrors");
    expect(body).toContain("BLUETOOTH_CONNECT");
  });

  it("UmMeterCodec stays pure JVM without android imports", () => {
    const codec = kotlinCodecSource();
    expect(codec).not.toContain("import android.");
    expect(codec).toContain("object UmMeterCodec");
    expect(codec).toContain("class UmFramer");
    expect(codec).toContain("object UmMeterStats");
    expect(codec).toContain("0x0963");
    expect(codec).toContain("0x09C9");
    expect(codec).toContain("0x0D4C");
  });
});
