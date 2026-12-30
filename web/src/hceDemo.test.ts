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
  return repoFile("app/src/main/java/com/dc/andagent/tools/HceDemoTool.kt");
}

function kotlinRulesSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/HceRules.kt");
}

const LIMITS = [
  "只能被 ISO-DEP 读卡器按 APDU 访问，AID 固定 F0010203040506（安装时静态注册，不能增改 AID），无法模拟 MIFARE Classic 等非 ISO-DEP 卡，也无法设置或伪造卡片 UID（由系统分配）。",
  "只做单条 APDU 的静态前缀/全等匹配并返回固定数据，不支持加密认证、密钥、多轮状态机、链式响应或写卡，不能用于模拟银行卡、公交卡、门禁系统或任何真实支付/门禁凭证。",
  "规则存在本机 SharedPreferences（hce_demo/rules，最多 16 条、JSON 不超过 8KB），无规则或规则损坏时回退内置 legacy 应答（SELECT AID 或第二字节（INS）为 00 返回 ANDAGENT+9000，其余 6A82）。",
  "规则非空时 SELECT AID 本身也按规则表匹配，若规则未覆盖 SELECT 命令读卡器会直接收到 6A82；匹配是按入站 APDU 字节的前缀/全等静态判断，不解析 ISO 7816 语义。",
  "响应数据最长 256 字节、SW 固定 2 字节，不支持扩展长度 APDU 的分段；Android 单次 APDU 响应上限由系统/读卡器决定。",
  "部分机型没有 HCE 硬件/系统不支持或 NFC 关闭时无法被读卡器访问（status 的 hceSupported/nfcEnabled 只反映查询瞬间），能否被唤起还取决于读卡器选择的 AID 与系统默认支付应用设置。",
  "仅用于测试自己拥有或开发中的读卡器/系统（合规演示），不得用于未授权的门禁、支付或身份凭证；工具只写本机规则、不联网、不落其他文件、不发起 NFC 读写。",
];

const PARAM_KEYS = ["action", "rules", "apdu"];

describe("hce_demo mirror alignment", () => {
  it("registers hce_demo with exact 3 parameter keys, types and descriptions", () => {
    const def = findTool("hce_demo");
    const props = def.parameters?.properties ?? {};
    expect(Object.keys(props)).toEqual(PARAM_KEYS);
    expect(props.action?.type).toBe("string");
    expect(props.rules?.type).toBe("string");
    expect(props.apdu?.type).toBe("string");
    expect(props.action?.description).toBe(
      "action：status（默认）查看 HCE 支持状态与已配置规则 | set 保存 1-16 条静态 APDU 应答规则 | clear 清空规则并回退 legacy 应答 | test 本地模拟一条 APDU 的匹配结果",
    );
    expect(props.rules?.description).toBe(
      "action=set 时必填：规则 JSON 数组字符串，1-16 条，每项 {match,matchMode,response,sw}；match 为 2-261 字节十六进制，matchMode 为 prefix（默认）或 exact，response 为 0-256 字节十六进制，sw 为 2 字节十六进制（默认 9000）",
    );
    expect(props.apdu?.description).toBe(
      "action=test 时必填：待模拟的入站 APDU 十六进制字符串（可含空白与大小写，字节数 4-261）",
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("description matches Kotlin HceDemoTool exactly", () => {
    const source = kotlinToolSource();
    const match = source.match(/override val description\s*=\s*"([^"]+)"/);
    expect(match, "Kotlin description not found").toBeTruthy();
    const kotlinDesc = match![1];
    expect(kotlinDesc.length).toBeGreaterThanOrEqual(400);
    expect(kotlinDesc).not.toContain("\n");
    expect(kotlinDesc).not.toContain("$");
    expect(kotlinDesc).toContain("prefix");
    expect(kotlinDesc).toContain("9000");
    expect(kotlinDesc).toContain("6A82");
    expect(kotlinDesc).toContain("F0010203040506");
    expect(kotlinDesc).toContain("MIFARE Classic");
    expect(findTool("hce_demo").description).toBe(kotlinDesc);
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
    const def = findTool("hce_demo");
    expect(matches.map((m) => m[1])).toEqual(PARAM_KEYS);
    for (const m of matches) {
      const key = m[1];
      expect(def.parameters?.properties?.[key]?.type).toBe(typeOf[m[2]]);
      expect(def.parameters?.properties?.[key]?.description).toBe(m[3]);
    }
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["hce_demo"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("HCE 演示卡");
    expect(meta.labelEn).toBe("HCE demo card");
    expect(meta.icon).toBe("wifi");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("hce_demo")).toBe(false);
  });

  it("MainActivity registers hce_demo with HceDemoTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(source).toContain('"hce_demo" to HceDemoTool(appContext)');
    expect(source).toContain("import com.dc.andagent.tools.HceDemoTool");
  });

  it("bridge keeps hce_demo off the long-task list and mentions it in both prompt lines", () => {
    const bridge = repoFile("web/src/bridge.ts");
    expect(bridge).not.toContain('LONG_TASK_TOOLS.add("hce_demo")');
    const longTaskBlock = bridge.slice(bridge.indexOf("const LONG_TASK_TOOLS"), bridge.indexOf("LONG_TASK_TOOLS.add"));
    expect(longTaskBlock).not.toContain("hce_demo");
    const zh = bridge.split("\n").find((l) => l.includes("- NFC：") && l.includes("/ hce_demo"));
    const en = bridge.split("\n").find((l) => l.includes("- NFC:") && l.includes("/ hce_demo"));
    expect(zh, "Chinese prompt line missing / hce_demo").toBeTruthy();
    expect(en, "English prompt line missing / hce_demo").toBeTruthy();
  });

  it("Kotlin HceRules keeps exactly the 7 limits verbatim and has no android imports", () => {
    const source = kotlinRulesSource();
    expect(source).not.toContain("import android.");
    const block = source.match(/val LIMITS: List<String> = listOf\(([\s\S]*?)\n    \)/);
    expect(block, "LIMITS block not found").toBeTruthy();
    const extracted = [...block![1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    expect(extracted).toEqual(LIMITS);
    expect(LIMITS.length).toBe(7);
    expect(LIMITS[0]).toContain("F0010203040506");
    expect(LIMITS[1]).toContain("银行卡");
    expect(LIMITS[2]).toContain("hce_demo/rules");
    expect(LIMITS[3]).toContain("6A82");
    expect(LIMITS[4]).toContain("256");
    expect(LIMITS[5]).toContain("hceSupported/nfcEnabled");
    expect(LIMITS[6]).toContain("不联网");
  });
});
