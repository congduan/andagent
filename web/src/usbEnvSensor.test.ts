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
  return repoFile("app/src/main/java/com/dc/andagent/tools/UsbEnvSensorTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/UsbTempSensorRules.kt");
}

const LIMITS = [
  "只支持 TEMPer 系列 HID 型号（VID:PID 0c45:7401、0c45:7402、413d:2107）：串口版（1a86:5523、1a86:e025）与其他温湿度计、CO2 传感器不在支持范围，串口版请用 usb_serial 按文本协议读取；未列出的 VID:PID 不会出现在 list 候选里。",
  "协议按公开资料整理实现（固件查询 01 86 ff 01 00 00 00 00、数据查询 01 80 33 01 00 00 00 00，16 位大端有符号数按固件对应除数换算，0x4E 0x20 视为无传感器哨兵），未在本机真机验证；无中断 OUT 端点时改用控制传输 SET_REPORT(wValue=0x0201)，个别内核或 ROM 可能不接受；固件标识不在已知前缀表时只返回 firmware、firmwareHex 与 dataHex，不解释温湿度。",
  "需要 USB Host（OTG 转接头或直连）与显式 USB 授权：list 不打开设备、不触发权限弹窗，read 前必须先 otg_request(permission=usb)；read 会向设备发送上述两条厂商输出报告，不要用于未确认型号的设备。",
  "每次调用只取一次瞬时读数，不连续监测、不记日志、不写文件、不联网；timeout_ms 只限制每次查询等待报告的总时长，空闲判定固定 200ms，设备响应慢或需要预热时可能收到不完整数据；固件查询 0 字节立即报错，1..8 字节最多重试 10 次，最坏耗时约 11 倍 timeout_ms（默认约 22 秒）。",
  "读数精度取决于设备与探头：除数为 100 时分辨率 0.01 °C、除数为 256 时约 0.004 °C，但探头本身精度、USB 插头与手机自热、线缆与环境气流都会造成偏差；湿度探头未针对本机校准。",
  "外接温湿度只在解算表含外接字段的型号（TEMPer2、TEMPerX、TEMPerHUM 等）出现，单一探头型号对应字段为 null；0x4E 0x20 哨兵或数据长度不足同样按 null 处理，不代表 0。",
  "仅用于玩机与个人参考，不能用于医疗、食品、冷链、工业计量或任何需要校准的场合；设备必须未被其他 App 占用，claimInterface 失败或接口无中断 IN 端点时直接报错不重试。",
];

const PARAM_KEYS = ["action", "device_id", "vid_pid", "interface", "timeout_ms"];

describe("usb_env_sensor mirror alignment", () => {
  it("registers usb_env_sensor with exact 5 parameter keys, types and descriptions", () => {
    const def = findTool("usb_env_sensor");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual(PARAM_KEYS);
    expect(props.action?.type).toBe("string");
    expect(props.device_id?.type).toBe("integer");
    expect(props.vid_pid?.type).toBe("string");
    expect(props.interface?.type).toBe("integer");
    expect(props.timeout_ms?.type).toBe("integer");
    expect(props.action?.description).toBe(
      "action：list（默认）枚举 TEMPer 系列 USB 候选设备（不打开设备、不触发权限弹窗） | read 读取已授权 TEMPer HID 设备的温湿度",
    );
    expect(props.device_id?.description).toBe(
      "read 可选：usb_env_sensor(action=list) 返回的 deviceId；与 vid_pid 二选一",
    );
    expect(props.vid_pid?.description).toBe(
      "read 可选：USB 设备 VID:PID（4 位十六进制，如 0c45:7402）；多台同型号时改用 device_id",
    );
    expect(props.interface?.description).toBe(
      "read 可选：接口索引（候选设备 interfaces[].index）；省略时优先选带中断 IN 端点的 HID 接口",
    );
    expect(props.timeout_ms?.description).toBe(
      "read 可选：每次查询等待报告的总上限毫秒，默认 2000，范围 200-10000",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin UsbEnvSensorTool exactly and has no newline or dollar sign", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(kotlinDesc.length).toBeGreaterThanOrEqual(400);
    expect(kotlinDesc).not.toContain("\n");
    expect(kotlinDesc).not.toContain("$");
    expect(kotlinDesc).toContain("TEMPer1F_H1V1.5F");
    expect(kotlinDesc).toContain("SHT20");
    expect(findTool("usb_env_sensor").description).toBe(kotlinDesc);
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|boolParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(5);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      boolParam: "boolean",
      numParam: "number",
    };
    const def = findTool("usb_env_sensor");
    expect(matches.map((m) => m[1])).toEqual(PARAM_KEYS);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["usb_env_sensor"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("USB 温湿度计");
    expect(meta.labelEn).toBe("USB temp/humidity sensor");
    expect(meta.icon).toBe("thermometer");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("usb_env_sensor")).toBe(false);
  });

  it("MainActivity registers usb_env_sensor with UsbEnvSensorTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(source).toContain('"usb_env_sensor" to UsbEnvSensorTool(appContext)');
    expect(source).toContain("import com.dc.andagent.tools.UsbEnvSensorTool");
  });

  it("bridge puts usb_env_sensor on the long-task list and mentions it in both prompt lines", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).toContain('LONG_TASK_TOOLS.add("usb_env_sensor")');
    const zh = bridge
      .split("\n")
      .find((l) => l.includes("- 设备状态：") && l.includes("/ light_watch / tilt_level / usb_env_sensor"));
    const en = bridge
      .split("\n")
      .find((l) => l.includes("- Device:") && l.includes("/ light_watch / tilt_level / usb_env_sensor"));
    expect(zh, "Chinese prompt line missing / usb_env_sensor").toBeTruthy();
    expect(en, "English prompt line missing / usb_env_sensor").toBeTruthy();
  });

  it("Kotlin UsbTempSensorRules keeps exactly the 7 limits verbatim and has no android imports", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    const block = source.match(/val LIMITS: List<String> = listOf\(([\s\S]*?)\n    \)/);
    expect(block, "LIMITS block not found").toBeTruthy();
    const extracted = [...block![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(extracted).toEqual(LIMITS);
    expect(LIMITS.length).toBe(7);
    expect(LIMITS[0]).toContain("0c45:7401");
    expect(LIMITS[1]).toContain("0x4E 0x20");
    expect(LIMITS[6]).toContain("claimInterface");
  });
});
