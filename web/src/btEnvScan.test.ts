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
  return repoFile("app/src/main/java/com/dc/andagent/tools/BtEnvTool.kt");
}

function kotlinCodecSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/BtEnvCodec.kt");
}

describe("R160 bt_env_scan mirror alignment", () => {
  it("registers bt_env_scan with integer duration_ms and no required params", () => {
    const def = findTool("bt_env_scan");
    expect(def.parameters?.properties?.duration_ms?.type).toBe("integer");
    expect(def.parameters?.properties?.duration_ms?.description).toBe(
      "扫描窗口毫秒，默认 8000，范围 1000-30000",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin BtEnvTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(findTool("bt_env_scan").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["bt_env_scan"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("环境传感器扫描");
    expect(meta.labelEn).toBe("Environment sensor scan");
    expect(meta.icon).toBe("thermometer");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("bt_env_scan")).toBe(false);
  });

  it("description keeps BTHome v2 and read-only boundary statements", () => {
    const desc = String(findTool("bt_env_scan").description ?? "");
    expect(desc).toContain("BTHome v2");
    expect(desc).toContain("不连接");
    expect(desc).toContain("加密");
    expect(desc).toContain("MiBeacon");
  });

  it("bridge marks bt_env_scan as a long task tool", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).toContain('LONG_TASK_TOOLS.add("bt_env_scan")');
  });

  it("Kotlin BtEnvText.LIMITS has at least 5 honest boundaries with key phrases", () => {
    const source = kotlinCodecSource();
    const match = source.match(/object BtEnvText\s*\{[\s\S]*?val LIMITS[\s\S]*?listOf\(([\s\S]*?)\n\s*\)/);
    expect(match, "BtEnvText.LIMITS not found").toBeTruthy();
    const body = match![1];
    const items = Array.from(body.matchAll(/"([^"]+)"/g)).map((m) => m[1]);
    expect(items.length).toBeGreaterThanOrEqual(5);
    expect(body).toContain("BTHome v2");
    expect(body).toContain("加密");
    expect(body).toContain("0xFE95");
    expect(body).toContain("0xFDCD");
    expect(body).toContain("未知 object id");
    expect(body).toContain("RSSI");
    expect(body).toContain("最新一帧");
  });

  it("BtEnvCodec stays pure JVM without android imports", () => {
    const codec = kotlinCodecSource();
    expect(codec).not.toContain("import android.");
    expect(codec).toContain("object BthomeCodec");
    expect(codec).toContain("class BtEnvSession");
  });
});
