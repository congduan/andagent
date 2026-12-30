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
  return repoFile("app/src/main/java/com/dc/andagent/tools/UvcCaptureTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/UvcCaptureRules.kt");
}

describe("R173 usb_uvc_capture mirror alignment", () => {
  it("registers usb_uvc_capture with exact parameter type/description and no required params", () => {
    const def = findTool("usb_uvc_capture");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual([
      "device_id",
      "vid_pid",
      "format_index",
      "frame_index",
      "frames",
      "timeout_ms",
    ]);
    expect(props.device_id?.type).toBe("integer");
    expect(props.device_id?.description).toBe(
      "usb_uvc_probe(action=list) 返回的 deviceId；与 vid_pid 二选一，均省略时要求只有唯一 UVC 设备",
    );
    expect(props.vid_pid?.type).toBe("string");
    expect(props.vid_pid?.description).toBe(
      "USB 设备 VID:PID（4 位十六进制冒号分隔，如 046d:0825）；多台同型号时改用 device_id",
    );
    expect(props.format_index?.type).toBe("integer");
    expect(props.format_index?.description).toBe(
      "可选：视频流接口描述符里的格式索引（MJPEG 格式，省略时选第一个 MJPEG 格式）",
    );
    expect(props.frame_index?.type).toBe("integer");
    expect(props.frame_index?.description).toBe(
      "可选：该格式里的帧索引（省略时选最大分辨率帧）",
    );
    expect(props.frames?.type).toBe("integer");
    expect(props.frames?.description).toBe("可选：要保存的照片张数 1-10，默认 1");
    expect(props.timeout_ms?.type).toBe("integer");
    expect(props.timeout_ms?.description).toBe(
      "可选：本次采集的总超时毫秒数 1000-30000，默认 8000",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin UvcCaptureTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("usb_uvc_capture").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["usb_uvc_capture"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("UVC 摄像头拍照");
    expect(meta.labelEn).toBe("USB UVC capture");
    expect(meta.icon).toBe("camera");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_uvc_capture")).toBe(false);
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(6);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      numParam: "number",
    };
    const def = findTool("usb_uvc_capture");
    expect(matches.map((m) => m[1])).toEqual([
      "device_id",
      "vid_pid",
      "format_index",
      "frame_index",
      "frames",
      "timeout_ms",
    ]);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("Kotlin UvcCaptureRules source is pure JVM and keeps key identifiers", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    expect(source).not.toContain(": Tool");
    expect(source).toContain("isCompleteJpeg");
    expect(source).toContain("UvcFrameAssembler");
    expect(source).toContain("parseArgs");
    expect(source).toContain("pickStreamingTarget");
    expect(source).toContain("pickFormat");
    expect(source).toContain("pickFrame");
    expect(source).toContain("LIMITS");
  });

  it("Kotlin UvcCaptureTool registers name, is non-destructive and uses UvcCaptureRules.LIMITS", () => {
    const source = kotlinToolSource();
    expect(source).toContain('override val name = "usb_uvc_capture"');
    expect(source).toContain("override val destructive = false");
    expect(source).toContain("UvcCaptureRules.LIMITS");
    expect(source).toContain("permissions.ensure");
    expect(source).toContain("Pictures");
    expect(source).toContain("AndAgentUvc");
  });

  it("MainActivity registers usb_uvc_capture with UvcCaptureTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    const line = source
      .split("\n")
      .find((l) => l.includes('"usb_uvc_capture"'));
    expect(line, "usb_uvc_capture registration line not found").toBeTruthy();
    expect(line).toContain("UvcCaptureTool");
    expect(line).toContain("permissionBroker");
  });

  it("Kotlin UvcCaptureRulesTest has at least 40 @Test cases", () => {
    const source = repoFile("app/src/test/java/com/dc/andagent/tools/UvcCaptureRulesTest.kt");
    const count = (source.match(/@Test\b/g) ?? []).length;
    expect(count).toBeGreaterThanOrEqual(40);
  });
});
