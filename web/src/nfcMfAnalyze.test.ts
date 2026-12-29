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
  return repoFile("app/src/main/java/com/dc/andagent/tools/NfcMifareAnalyzeTool.kt");
}

function kotlinAnalyzerSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/MifareCardAnalyzer.kt");
}

const LIMITS = [
  "只解析本地镜像文件，不连卡、不认证、不写卡；dump 时认证失败的扇区在镜像里是 0x00，与真正的空白扇区无法区分。",
  "仅支持 1024/2048/4096 字节的 MIFARE Classic 1K/2K/4K 镜像（16/32/40 扇区），其它大小或卡型（MINI、Ultralight、Plus、DESFire）不适用。",
  "访问位解读依据 NXP MF1S50YYX_V1 数据手册 Table 7/Table 8；反码校验失败只如实报 invalid，卡上真实存在格式非法的访问位会永久锁死该扇区；UID 布局只按 ATQA/SAK 位置判别，4 字节 / 7 字节两组标记同时匹配或都不匹配时 uidLayout 记为 unknown（7 字节 UID 的 BCC 本工具不校验，bccValid 为 null）",
  "值块识别是结构启发式（value/~value/value/addr/~addr/addr/~addr），不保证代表余额，也不识别任何厂商自定义数据格式。",
  "文本片段只提取可打印 ASCII（≥4 字符），不尝试 GBK/UTF-8/UTF-16 解码，也不推断门禁/考勤系统归属。",
  "Android 的 HostApduService（HCE）只能模拟 ISO 14443-4（ISO-DEP）卡片，MIFARE Classic 用 Crypto-1 认证无法用该接口模拟；本工具不提供写卡、克隆或模拟能力。",
  "仅可用于自己拥有的卡或获授权的安全测试：MIFARE Classic 的 Crypto-1 已被破解，禁止用于未授权卡片。",
];

describe("nfc_mf_analyze mirror alignment", () => {
  it("registers nfc_mf_analyze with exact parameter type/description and required dump_file", () => {
    const def = findTool("nfc_mf_analyze");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual(["dump_file", "sector", "include_data"]);
    expect(props.dump_file?.type).toBe("string");
    expect(props.dump_file?.description).toBe(
      "镜像文件绝对路径（/sdcard/...，典型为 nfc_mf_dump 返回的 dumpFile，如 /sdcard/Download/andagent/dumps/<uid>.bin）",
    );
    expect(props.sector?.type).toBe("integer");
    expect(props.sector?.description).toBe("可选：只分析该扇区（0 起）");
    expect(props.include_data?.type).toBe("boolean");
    expect(props.include_data?.description).toBe("是否输出每块 hex/ASCII（默认 true）");
    expect(def.parameters?.required).toEqual(["dump_file"]);
  });

  it("description matches Kotlin NfcMifareAnalyzeTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(kotlinDesc.length).toBeGreaterThanOrEqual(150);
    expect(kotlinDesc.length).toBeLessThanOrEqual(400);
    expect(kotlinDesc).not.toContain("\n");
    expect(findTool("nfc_mf_analyze").description).toBe(kotlinDesc);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["nfc_mf_analyze"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("MIFARE 镜像分析");
    expect(meta.labelEn).toBe("Analyze MIFARE dump");
    expect(meta.icon).toBe("wifi");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("nfc_mf_analyze")).toBe(false);
  });

  it("Kotlin parameter keys, constructors and descriptions match web exactly", () => {
    const source = kotlinToolSource();
    const matches = [
      ...source.matchAll(/"(\w+)"\s+to\s+(strParam|intParam|boolParam|numParam)\("([^"]+)"\)/g),
    ];
    expect(matches.length).toBe(3);
    const typeOf: Record<string, string> = {
      strParam: "string",
      intParam: "integer",
      boolParam: "boolean",
      numParam: "number",
    };
    const def = findTool("nfc_mf_analyze");
    expect(matches.map((m) => m[1])).toEqual(["dump_file", "sector", "include_data"]);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("Kotlin MifareCardAnalyzer source keeps all 7 limits verbatim", () => {
    const source = kotlinAnalyzerSource();
    expect(source).not.toContain("import android.");
    for (const limit of LIMITS) {
      expect(source).toContain(limit);
    }
  });

  it("MainActivity registers nfc_mf_analyze with NfcMifareAnalyzeTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(source).toContain('"nfc_mf_analyze" to NfcMifareAnalyzeTool()');
  });

  it("bridge prompt lines mention nfc_mf_analyze in both Chinese and English", () => {
    const bridge = repoFile("web/src/bridge.ts");
    const lines = bridge.split("\n").filter((l) => l.includes("nfc_mf_analyze"));
    expect(lines.length).toBeGreaterThanOrEqual(2);
    const zh = lines.find((l) => l.includes("nfc_mf_analyze（只读分析 dump 镜像"));
    const en = lines.find((l) => l.includes("nfc_mf_analyze (read-only analysis of a dump image"));
    expect(zh, "Chinese prompt line missing nfc_mf_analyze").toBeTruthy();
    expect(en, "English prompt line missing nfc_mf_analyze").toBeTruthy();
  });

  it("nfc_mf_analyze is not in LONG_TASK_TOOLS", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).not.toContain('LONG_TASK_TOOLS.add("nfc_mf_analyze")');
    const longTaskBlock = bridge.slice(bridge.indexOf("const LONG_TASK_TOOLS"), bridge.indexOf("LONG_TASK_TOOLS.add"));
    expect(longTaskBlock).not.toContain("nfc_mf_analyze");
  });
});
