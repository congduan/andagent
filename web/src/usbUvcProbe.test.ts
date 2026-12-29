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
  return repoFile("app/src/main/java/com/dc/andagent/tools/UvcProbeTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/UvcDescriptor.kt");
}

describe("R167 usb_uvc_probe mirror alignment", () => {
  it("registers usb_uvc_probe with exact parameter type/description and no required params", () => {
    const def = findTool("usb_uvc_probe");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual(["action", "device_id", "vid_pid"]);
    expect(props.action?.type).toBe("string");
    expect(props.action?.description).toBe(
      "list 列出 UVC 视频类候选设备（不打开设备、不触发权限弹窗）| probe（默认）读取指定（或唯一）UVC 摄像头的 USB 配置描述符并解析视频能力",
    );
    expect(props.device_id?.type).toBe("integer");
    expect(props.device_id?.description).toBe(
      "usb_uvc_probe(action=list) 返回的 deviceId；与 vid_pid 二选一，均省略时要求只有唯一 UVC 设备",
    );
    expect(props.vid_pid?.type).toBe("string");
    expect(props.vid_pid?.description).toBe(
      "USB 设备 VID:PID（4 位十六进制冒号分隔，如 046d:0825）；多台同型号时改用 device_id",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin UvcProbeTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("usb_uvc_probe").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["usb_uvc_probe"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("UVC 摄像头探测");
    expect(meta.labelEn).toBe("USB UVC probe");
    expect(meta.icon).toBe("camera");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_uvc_probe")).toBe(false);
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
    const def = findTool("usb_uvc_probe");
    expect(matches.map((m) => m[1])).toEqual(["action", "device_id", "vid_pid"]);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("Kotlin UvcDescriptor source is pure JVM and keeps key identifiers", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    expect(source).toContain("guidToString");
    expect(source).toContain("selectCandidate");
    expect(source).toContain("cameraControlNames");
    expect(source).toContain("processingControlNames");
    expect(source).toContain("LIMITS");
    expect(source).toContain("feasibility");
    expect(source).toContain("parseArgs");
  });

  it("MainActivity registers usb_uvc_probe with UvcProbeTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    const line = source
      .split("\n")
      .find((l) => l.includes('"usb_uvc_probe"'));
    expect(line, "usb_uvc_probe registration line not found").toBeTruthy();
    expect(line).toContain("UvcProbeTool");
  });

  it("Kotlin UvcDescriptorTest has at least 60 @Test cases", () => {
    const source = repoFile("app/src/test/java/com/dc/andagent/tools/UvcDescriptorTest.kt");
    const count = (source.match(/@Test\b/g) ?? []).length;
    expect(count).toBeGreaterThanOrEqual(60);
  });
});
