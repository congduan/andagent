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
  return repoFile("app/src/main/java/com/dc/andagent/tools/LightWatchTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/LightWatchRules.kt");
}

const LIMITS = [
  "只在 duration_ms 窗口内定时采样（最长 30 秒），不是后台常驻监听；窗口之外的光线变化不会被记录，持续自动化需 cron/live 反复调用 monitor 或读 history。",
  "环境光传感器多数未经校准、强光段常饱和封顶，lux 绝对值与分档只是粗略参考，不能用于计量、摄影曝光或健康判断。",
  "分档区间与默认阈值（dark_lux=20 / bright_lux=100 lx）是经验值，受机型、贴膜、遮挡与手机朝向影响很大，需按现场调整阈值。",
  "阈值判定带滞回：只有 lux < dark_lux 才判转暗、lux >= bright_lux 才判转亮，落在 [dark_lux, bright_lux) 滞回带内的样本不改变状态；防抖不保证恰好在 debounce_ms 生效——候选需在首次越过阈值后持续满足至少 debounce_ms，并在之后的某次评估（受 sample_ms 与调度延迟影响）提交，期间回摆即取消候选；窗口结束时未提交的候选不补发。",
  "接近传感器多为二元输出（0 或最大距离），单位与量程因机型而异；本工具只区分 near/far（raw < maxRange 为 near）并原样回显 raw 与 maxRange，不换算厘米。部分机型接近与光感共用开孔，遮挡会互相影响。",
  "事件只写入本机 KV 通道 light_events（latest + history，history 由 EventHistory 维护上限 100 条、约 60KB），写入失败不单独上报（可用 action=history 回读确认），不推送系统通知、不自动执行任何动作、不落文件。",
  "窗口内没有有效光感读数（设备无环境光传感器、传感器被占用或异常）时提前报错不生成 JSON；status 只反映调用瞬间的读数，初始状态由首个样本直接判定且不算事件。",
];

const PARAM_KEYS = ["action", "duration_ms", "sample_ms", "dark_lux", "bright_lux", "debounce_ms", "duration_min"];

describe("light_watch mirror alignment", () => {
  it("registers light_watch with exact 7 parameter keys, types and descriptions", () => {
    const def = findTool("light_watch");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual(PARAM_KEYS);
    expect(props.action?.type).toBe("string");
    expect(props.duration_ms?.type).toBe("integer");
    expect(props.sample_ms?.type).toBe("integer");
    expect(props.dark_lux?.type).toBe("number");
    expect(props.bright_lux?.type).toBe("number");
    expect(props.debounce_ms?.type).toBe("integer");
    expect(props.duration_min?.type).toBe("integer");
    expect(props.action?.description).toBe(
      "action：status（默认）读当前光线与接近状态 | monitor 窗口内采样并记录阈值事件 | history 读 light_events 事件历史",
    );
    expect(props.duration_ms?.description).toBe("monitor 可选：采样窗口毫秒，默认 10000，范围 1000-30000");
    expect(props.sample_ms?.description).toBe("monitor 可选：评估间隔毫秒，默认 100，范围 50-1000");
    expect(props.dark_lux?.description).toBe(
      "status/monitor 可选：转暗阈值（lux），低于它并持续 debounce_ms 判为变暗，默认 20，范围 0-10000，必须小于 bright_lux",
    );
    expect(props.bright_lux?.description).toBe(
      "status/monitor 可选：转亮阈值（lux），不低于它（>=）并持续 debounce_ms 判为变亮，默认 100，范围 1-200000",
    );
    expect(props.debounce_ms?.description).toBe(
      "status/monitor 可选：防抖毫秒，候选状态需持续这么久才提交并产生事件，默认 800，范围 0-10000",
    );
    expect(props.duration_min?.description).toBe("history 可选：读取最近多少分钟的事件，默认 10，范围 1-1440");
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin LightWatchTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(kotlinDesc.length).toBeGreaterThanOrEqual(400);
    expect(kotlinDesc).not.toContain("\n");
    expect(kotlinDesc).not.toContain("$");
    expect(kotlinDesc).toContain("不是后台常驻监听");
    expect(kotlinDesc).toContain("dark_lux=20");
    expect(kotlinDesc).toContain("bright_lux=100");
    expect(kotlinDesc).toContain("debounce_ms=800");
    expect(kotlinDesc).toContain("raw < maxRange");
    expect(kotlinDesc).toContain("light_events");
    expect(findTool("light_watch").description).toBe(kotlinDesc);
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|boolParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(7);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      boolParam: "boolean",
      numParam: "number",
    };
    const def = findTool("light_watch");
    expect(matches.map((m) => m[1])).toEqual(PARAM_KEYS);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["light_watch"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("环境光监测");
    expect(meta.labelEn).toBe("Ambient light watch");
    expect(meta.icon).toBe("zap");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("light_watch")).toBe(false);
  });

  it("MainActivity registers light_watch with LightWatchTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(source).toContain('"light_watch" to LightWatchTool(appContext)');
    expect(source).toContain("import com.dc.andagent.tools.LightWatchTool");
  });

  it("bridge keeps light_watch off the long-task list and mentions it in both prompt lines", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).not.toContain('LONG_TASK_TOOLS.add("light_watch")');
    const longTaskBlock = bridge.slice(bridge.indexOf("const LONG_TASK_TOOLS"), bridge.indexOf("LONG_TASK_TOOLS.add"));
    expect(longTaskBlock).not.toContain("light_watch");
    const zh = bridge.split("\n").find((l) => l.includes("- 设备状态：") && l.includes("/ light_watch"));
    const en = bridge.split("\n").find((l) => l.includes("- Device:") && l.includes("/ light_watch"));
    expect(zh, "Chinese prompt line missing / light_watch").toBeTruthy();
    expect(en, "English prompt line missing / light_watch").toBeTruthy();
  });

  it("Kotlin LightWatchRules keeps exactly the 7 limits verbatim and has no android imports", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    const block = source.match(/val LIMITS: List<String> = listOf\(([\s\S]*?)\n    \)/);
    expect(block, "LIMITS block not found").toBeTruthy();
    const extracted = [...block![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(extracted).toEqual(LIMITS);
    expect(LIMITS.length).toBe(7);
    expect(LIMITS[0]).toContain("不是后台常驻监听");
    expect(LIMITS[4]).toContain("raw < maxRange");
    expect(LIMITS[5]).toContain("light_events");
  });
});
