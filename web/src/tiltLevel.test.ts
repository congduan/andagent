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
  return repoFile("app/src/main/java/com/dc/andagent/tools/TiltLevelTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/TiltLevelRules.kt");
}

const LIMITS = [
  "加速度计读数是重力与运动加速度的叠加：运动、抖动、振动或手部晃动会污染倾角与 pitch/roll，测量时请保持机身静止；|a| < 1.0 m/s²（自由落体或异常）的样本会被忽略。",
  "tiltDeg 是机身 +Z（屏幕法线）与竖直向上方向的夹角（0°=屏朝上水平，180°=屏朝下水平）；pitchDeg/rollDeg 是 +Y/+X 轴相对水平面的仰角（-90°..90°），绕 Z 轴的水平转向不影响它们，也不代表罗盘方位。",
  "角度输出保留 1 位小数、磁场保留 2 位小数，但 level/tilted 与金属扰动判定均用未舍入原值；tolerance_deg 默认 1.0° 只是经验阈值，手机外壳与传感器零点偏差会使读数偏移，需要精确水平请先用已知平面核对。",
  "只在 duration_ms 窗口内定时采样（最长 30 秒），不是后台常驻监听；ticks 是实际评估次数（按 sample_ms 计划偏移评估并在窗口末再评估一次，受调度延迟影响），每次评估用当时缓存的最新读数；窗口内没有有效加速度计样本时提前报错不生成 JSON。",
  "磁力计读数受地磁倾角、附近铁磁物体、扬声器/磁吸配件与握持姿态影响；基线仅存本机 KV tilt_level/magnet_baseline（calibrate 写入、clear 删除），校准时应远离金属与磁吸配件，换保护壳或移动到新环境后需重新 calibrate。",
  "金属扰动只按磁场总量相对基线的偏移百分比判断（|deltaPct| >= metal_threshold_pct 记为 disturbed），不能区分金属种类、不能换算距离或定位，也不能发现不扰动磁场的非铁磁金属；不是安检或探测仪表，仅供玩机参考。",
  "倾角与磁场仅供个人参考，不用于工程测绘、施工定位、医疗或任何安全用途；status 只反映调用瞬间读数，measure 只统计窗口内样本；stdTiltDeg 是总体标准差（除以样本数），只有 1 个样本时为 0.0 不代表稳定。",
];

const PARAM_KEYS = ["action", "duration_ms", "sample_ms", "tolerance_deg", "metal_threshold_pct"];

describe("tilt_level mirror alignment", () => {
  it("registers tilt_level with exact 5 parameter keys, types and descriptions", () => {
    const def = findTool("tilt_level");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual(PARAM_KEYS);
    expect(props.action?.type).toBe("string");
    expect(props.duration_ms?.type).toBe("integer");
    expect(props.sample_ms?.type).toBe("integer");
    expect(props.tolerance_deg?.type).toBe("number");
    expect(props.metal_threshold_pct?.type).toBe("number");
    expect(props.action?.description).toBe(
      "action：status（默认）读当前倾角/水平与磁场 | measure 窗口内采样统计（倾角极值/均值/标准差、磁场与金属扰动） | calibrate 把当前磁场总量存为基线 | clear 删除已存基线",
    );
    expect(props.duration_ms?.description).toBe("measure 可选：采样窗口毫秒，默认 3000，范围 1000-30000");
    expect(props.sample_ms?.description).toBe("measure 可选：评估间隔毫秒，默认 100，范围 50-1000");
    expect(props.tolerance_deg?.description).toBe(
      "status/measure 可选：判为水平（level）的倾角上限（度），tiltDeg <= tolerance_deg 记 level，默认 1.0，范围 0.1-15",
    );
    expect(props.metal_threshold_pct?.description).toBe(
      "status/measure 可选：金属扰动阈值（相对基线偏移百分比），|deltaPct| >= 该值记为 disturbed，默认 15，范围 1-100",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin TiltLevelTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(kotlinDesc.length).toBeGreaterThanOrEqual(400);
    expect(kotlinDesc).not.toContain("\n");
    expect(kotlinDesc).not.toContain("$");
    expect(kotlinDesc).toContain("只读传感器、零权限");
    expect(kotlinDesc).toContain("tiltDeg");
    expect(kotlinDesc).toContain("lowSideDeg");
    expect(kotlinDesc).toContain("thresholdPct");
    expect(kotlinDesc).toContain("tilt_level/magnet_baseline");
    expect(findTool("tilt_level").description).toBe(kotlinDesc);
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
    const def = findTool("tilt_level");
    expect(matches.map((m) => m[1])).toEqual(PARAM_KEYS);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["tilt_level"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("水平仪与金属探测");
    expect(meta.labelEn).toBe("Tilt level & metal detect");
    expect(meta.icon).toBe("compass");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("tilt_level")).toBe(false);
  });

  it("MainActivity registers tilt_level with TiltLevelTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(source).toContain('"tilt_level" to TiltLevelTool(appContext)');
    expect(source).toContain("import com.dc.andagent.tools.TiltLevelTool");
  });

  it("bridge keeps tilt_level off the long-task list and mentions it in both prompt lines", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).not.toContain('LONG_TASK_TOOLS.add("tilt_level")');
    const longTaskBlock = bridge.slice(bridge.indexOf("const LONG_TASK_TOOLS"), bridge.indexOf("LONG_TASK_TOOLS.add"));
    expect(longTaskBlock).not.toContain("tilt_level");
    const zh = bridge.split("\n").find((l) => l.includes("- 设备状态：") && l.includes("/ light_watch / tilt_level"));
    const en = bridge.split("\n").find((l) => l.includes("- Device:") && l.includes("/ light_watch / tilt_level"));
    expect(zh, "Chinese prompt line missing / tilt_level").toBeTruthy();
    expect(en, "English prompt line missing / tilt_level").toBeTruthy();
  });

  it("Kotlin TiltLevelRules keeps exactly the 7 limits verbatim and has no android imports", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    const block = source.match(/val LIMITS: List<String> = listOf\(([\s\S]*?)\n    \)/);
    expect(block, "LIMITS block not found").toBeTruthy();
    const extracted = [...block![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(extracted).toEqual(LIMITS);
    expect(LIMITS.length).toBe(7);
    expect(LIMITS[0]).toContain("|a| < 1.0 m/s²");
    expect(LIMITS[4]).toContain("tilt_level/magnet_baseline");
    expect(LIMITS[5]).toContain("metal_threshold_pct");
  });
});
