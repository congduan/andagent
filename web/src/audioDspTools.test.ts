import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join, resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";

type ToolDef = {
  name: string;
  description?: string;
  parameters?: {
    type?: string;
    properties?: Record<string, { type?: string; description?: string }>;
    required?: string[];
  };
};

const defs = EXTRA_TOOL_DEFS as unknown as ToolDef[];
const findTool = (name: string): ToolDef => {
  const def = defs.find((t) => t.name === name);
  expect(def, `缺少工具定义 ${name}`).toBeTruthy();
  return def as ToolDef;
};

/** 读取仓库内文件（支持从仓库根或 web/ 目录运行）。 */
function repoFile(rel: string): string {
  const candidates = [resolve(process.cwd(), "..", rel), resolve(process.cwd(), rel)];
  const path = candidates.find((p) => existsSync(p)) ?? candidates[0];
  return readFileSync(path, "utf8");
}

function repoRoot(): string {
  const candidates = [resolve(process.cwd(), ".."), process.cwd()];
  const path = candidates.find((p) => existsSync(join(p, "app/src/main/java")));
  expect(path, "找不到仓库根目录（缺少 app/src/main/java）").toBeTruthy();
  return path as string;
}

function collectFiles(dir: string, suffix: string): string[] {
  const out: string[] = [];
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) {
      out.push(...collectFiles(full, suffix));
    } else if (entry.endsWith(suffix)) {
      out.push(full);
    }
  }
  return out;
}

/** 按 Kotlin 转义规则解码单个字符串字面量内容。 */
function decodeKotlinString(raw: string): string {
  return raw.replace(/\\(u[0-9a-fA-F]{4}|.)/g, (_all, esc: string) => {
    if (esc.length === 5 && esc[0] === "u") {
      return String.fromCharCode(parseInt(esc.slice(1), 16));
    }
    switch (esc) {
      case "n":
        return "\n";
      case "r":
        return "\r";
      case "t":
        return "\t";
      case "b":
        return "\b";
      case "'":
        return "'";
      case '"':
        return '"';
      case "\\":
        return "\\";
      case "$":
        return "$";
      default:
        return esc;
    }
  });
}

/** 按 Kotlin 转义规则解码并拼接源码片段中的所有字符串字面量。 */
function kotlinStringLiterals(source: string): string {
  const literals = [...source.matchAll(/"((?:\\.|[^"\\])*)"/g)].map((m) =>
    decodeKotlinString(m[1]),
  );
  return literals.join("");
}

/**
 * 从 Kotlin 类源码中还原 `override val description =` 的字符串字面量拼接结果。
 * 支持跨行 `+` 拼接，按 Kotlin 转义规则解码。
 */
function kotlinConcatDescription(source: string, className: string): string {
  const classIndex = source.indexOf(`class ${className}`);
  expect(classIndex, `Kotlin 中找不到类 ${className}`).toBeGreaterThanOrEqual(0);
  const tail = source.slice(classIndex);
  const rhsMatch = tail.match(/override\s+val\s+description\s*=\s*([\s\S]*?)\n\s*override\s+val\s+parameters/);
  expect(rhsMatch, `${className} 的 description 未找到`).toBeTruthy();
  return kotlinStringLiterals(rhsMatch![1]);
}

/** 抽取 `when (name)` 中某个分支的字符串字面量拼接结果。 */
function kotlinWhenBranchDescription(source: string, key: string): string {
  const keyMatch = new RegExp(`"${key}"\\s*->`).exec(source);
  expect(keyMatch, `Kotlin when 分支中找不到 ${key}`).toBeTruthy();
  const start = keyMatch!.index + keyMatch![0].length;
  const rest = source.slice(start);
  const endMatch = rest.match(/\n\s*(?:"[a-z0-9_]+"|else)\s*->/);
  const branch = endMatch ? rest.slice(0, endMatch.index) : rest;
  return kotlinStringLiterals(branch);
}

/** 截取 Kotlin 类体：从 `class X` 后第一个 `{` 到与之配对的 `}`（跳过字符串/字符字面量）。 */
function kotlinClassBody(source: string, className: string): string {
  const classIndex = source.indexOf(`class ${className}`);
  expect(classIndex, `Kotlin 中找不到类 ${className}`).toBeGreaterThanOrEqual(0);
  const open = source.indexOf("{", classIndex);
  expect(open, `Kotlin 中找不到类 ${className} 的类体开始`).toBeGreaterThanOrEqual(0);
  let depth = 0;
  let inString = false;
  let inChar = false;
  for (let i = open; i < source.length; i++) {
    const ch = source[i];
    if (inString) {
      if (ch === "\\") i++;
      else if (ch === '"') inString = false;
    } else if (inChar) {
      if (ch === "\\") i++;
      else if (ch === "'") inChar = false;
    } else if (ch === '"') {
      inString = true;
    } else if (ch === "'") {
      inChar = true;
    } else if (ch === "{") {
      depth++;
    } else if (ch === "}") {
      depth--;
      if (depth === 0) return source.slice(open + 1, i);
    }
  }
  throw new Error(`Kotlin 类 ${className} 的类体未闭合`);
}

/** 返回 openIdx 处开括号对应的闭括号下标（跳过字符串/字符/原始字符串字面量）。 */
function matchDelimiter(text: string, openIdx: number, open: string, close: string): number {
  let depth = 0;
  let i = openIdx;
  while (i < text.length) {
    const ch = text[i];
    if (ch === '"' && text.startsWith('"""', i)) {
      const end = text.indexOf('"""', i + 3);
      i = end < 0 ? text.length : end + 3;
      continue;
    }
    if (ch === '"' || ch === "'") {
      const quote = ch;
      i++;
      while (i < text.length) {
        if (text[i] === "\\") {
          i += 2;
          continue;
        }
        if (text[i] === quote) {
          i++;
          break;
        }
        i++;
      }
      continue;
    }
    if (ch === open) {
      depth++;
    } else if (ch === close) {
      depth--;
      if (depth === 0) return i;
    }
    i++;
  }
  return -1;
}

type KotlinParamCtor = "intParam" | "strParam" | "boolParam";
type KotlinParam = { ctor: KotlinParamCtor; type: string; description: string };
type KotlinSchema = Record<string, KotlinParam>;

const CTOR_TYPE: Record<KotlinParamCtor, string> = {
  intParam: "integer",
  strParam: "string",
  boolParam: "boolean",
};

/**
 * 从 Kotlin 类源码解析 `override val parameters = schemaOf(...)` 的参数表。
 * 仅接受 `"<name>" to (intParam|strParam|boolParam)("<desc>")` 条目（允许换行/尾随逗号）；
 * 括号内出现其它语法（如 `required = ...`、`nullableIntParam`）时抛错并打印完整内容。
 */
function extractKotlinSchema(source: string, className: string): KotlinSchema {
  const body = kotlinClassBody(source, className);
  const decl = /override\s+val\s+parameters\s*=\s*schemaOf\s*\(/.exec(body);
  if (!decl) throw new Error(`Kotlin 类 ${className} 中找不到 override val parameters = schemaOf(...)`);
  const open = decl.index + decl[0].length - 1;
  const close = matchDelimiter(body, open, "(", ")");
  if (close < 0) throw new Error(`Kotlin 类 ${className} 的 schemaOf(...) 未闭合`);
  const content = body.slice(open + 1, close);

  const entryRe =
    /"((?:\\.|[^"\\])*)"\s+to\s+(intParam|strParam|boolParam)\s*\(\s*"((?:\\.|[^"\\])*)"\s*\)/g;
  const params: KotlinSchema = {};
  for (const m of content.matchAll(entryRe)) {
    const name = decodeKotlinString(m[1]);
    const ctor = m[2] as KotlinParamCtor;
    if (name in params) {
      throw new Error(`Kotlin 类 ${className} 的参数 ${name} 重复定义：${content}`);
    }
    params[name] = {
      ctor,
      type: CTOR_TYPE[ctor],
      description: decodeKotlinString(m[3]),
    };
  }
  entryRe.lastIndex = 0;
  const residual = content.replace(entryRe, " ").replace(/[\s,]/g, "");
  if (residual.length > 0) {
    throw new Error(
      `Kotlin 类 ${className} 的 schemaOf 中存在无法识别的参数语法：${residual}\n完整内容：${content}`,
    );
  }
  return params;
}

type WebSchema = {
  properties?: Record<string, { type?: string; description?: string }>;
  required?: string[];
};

/** 比较 web parameters 与 Kotlin schemaOf 参数表，返回差异列表（空数组表示完全一致）。 */
function compareSchemaWithKotlin(web: WebSchema, kotlin: KotlinSchema): string[] {
  const diffs: string[] = [];
  const props = web.properties ?? {};
  const webKeys = new Set(Object.keys(props));
  const kotlinKeys = new Set(Object.keys(kotlin));
  for (const key of kotlinKeys) {
    if (!webKeys.has(key)) diffs.push(`web 缺少参数 ${key}`);
  }
  for (const key of webKeys) {
    if (!kotlinKeys.has(key)) diffs.push(`web 多出参数 ${key}`);
  }
  for (const key of [...webKeys].filter((k) => kotlinKeys.has(k)).sort()) {
    const webProp = props[key];
    const kotlinProp = kotlin[key];
    if (webProp?.type !== kotlinProp.type) {
      diffs.push(`参数 ${key} 类型不一致：web=${webProp?.type} Kotlin=${kotlinProp.type}`);
    }
    if (webProp?.description !== kotlinProp.description) {
      diffs.push(
        `参数 ${key} 描述不一致：web=${JSON.stringify(webProp?.description)} Kotlin=${JSON.stringify(
          kotlinProp.description,
        )}`,
      );
    }
  }
  if ((web.required ?? []).length > 0) {
    diffs.push(`web required 应为空，实际为 ${JSON.stringify(web.required)}`);
  }
  return diffs;
}

const AUDIO_TOOL_NAMES = [
  "audio_spectrum",
  "audio_level",
  "system_audio_record",
  "system_audio_record_stop",
];

describe("audio DSP tools alignment", () => {
  it("4 个音频工具定义在 EXTRA_TOOL_DEFS 中", () => {
    for (const name of AUDIO_TOOL_NAMES) {
      findTool(name);
    }
  });

  it("4 个音频工具的完整 schema 与 Kotlin 定义逐字对齐", () => {
    const dspSource = repoFile("app/src/main/java/com/dc/andagent/tools/DspTools.kt");
    const sysSource = repoFile("app/src/main/java/com/dc/andagent/tools/SystemAudioCapture.kt");
    // DspTools 在 when (name) 内共用单一定义；SystemAudioCapture 两个类各有一份 schema。
    const dspSchema = extractKotlinSchema(dspSource, "DspTools");
    const kotlinSchemas: Record<string, KotlinSchema> = {
      audio_spectrum: dspSchema,
      audio_level: dspSchema,
      system_audio_record: extractKotlinSchema(sysSource, "SystemAudioRecordTool"),
      system_audio_record_stop: extractKotlinSchema(sysSource, "SystemAudioRecordStopTool"),
    };
    for (const name of AUDIO_TOOL_NAMES) {
      const def = findTool(name);
      const params = def.parameters;
      expect(params?.type, `${name} parameters.type 应为 object`).toBe("object");
      const diffs = compareSchemaWithKotlin(params ?? {}, kotlinSchemas[name]);
      expect(diffs, `${name} 与 Kotlin schema 不一致：\n${diffs.join("\n")}`).toEqual([]);
    }
    expect(Object.keys(kotlinSchemas.system_audio_record_stop)).toEqual([]);
  });

  it("Kotlin schema 解析与比较能识别增删参数、描述变更与非预期语法", () => {
    const source = [
      "class SampleTool : Tool {",
      "  override val parameters = schemaOf(",
      '    "alpha" to intParam("甲\\n说明"),',
      '    "beta" to strParam("乙"),',
      "  )",
      "}",
    ].join("\n");
    const web: WebSchema = {
      properties: {
        alpha: { type: "integer", description: "甲\n说明" },
        beta: { type: "string", description: "乙" },
      },
      required: [],
    };
    const schema = extractKotlinSchema(source, "SampleTool");
    expect(schema.alpha.type).toBe("integer");
    expect(schema.beta.type).toBe("string");
    expect(compareSchemaWithKotlin(web, schema)).toEqual([]);

    const extraSource = source.replace(
      '"beta" to strParam("乙"),',
      '"beta" to strParam("乙"),\n    "gamma" to boolParam("丙"),',
    );
    expect(compareSchemaWithKotlin(web, extractKotlinSchema(extraSource, "SampleTool")).join("\n")).toContain(
      "gamma",
    );

    const missingSource = source.replace('    "beta" to strParam("乙"),\n', "");
    expect(
      compareSchemaWithKotlin(web, extractKotlinSchema(missingSource, "SampleTool")).join("\n"),
    ).toContain("beta");

    const changedDesc = source.replace('strParam("乙")', 'strParam("乙改")');
    expect(
      compareSchemaWithKotlin(web, extractKotlinSchema(changedDesc, "SampleTool")).join("\n"),
    ).toContain("描述不一致");

    const typeChanged = source.replace('strParam("乙")', 'intParam("乙")');
    expect(
      compareSchemaWithKotlin(web, extractKotlinSchema(typeChanged, "SampleTool")).join("\n"),
    ).toContain("类型不一致");

    const withRequired = source.replace(
      '"beta" to strParam("乙"),',
      '"beta" to strParam("乙"),\n    required = listOf("alpha"),',
    );
    expect(() => extractKotlinSchema(withRequired, "SampleTool")).toThrow(/无法识别/);

    const withNullable = source.replace('"beta" to strParam("乙")', '"beta" to nullableStrParam("乙")');
    expect(() => extractKotlinSchema(withNullable, "SampleTool")).toThrow(/无法识别/);

    const webRequired: WebSchema = { ...web, required: ["alpha"] };
    expect(compareSchemaWithKotlin(webRequired, schema).join("\n")).toContain("required");
  });

  it("description 与参数定义和 Kotlin 源码逐项关联", () => {
    const dspSource = repoFile("app/src/main/java/com/dc/andagent/tools/DspTools.kt");
    const sysSource = repoFile("app/src/main/java/com/dc/andagent/tools/SystemAudioCapture.kt");

    const dspDesc: Record<string, string> = {
      audio_spectrum: "录一段环境音并做 FFT 频谱分析：返回主频与 top 峰值频率列表（Hz）——判断蜂鸣器频率、电机异响、音调等。录前先告知用户。",
      audio_level: "测量环境噪声水平约 1 秒：返回峰值/平均响度（dBFS）。",
    };
    for (const name of ["audio_spectrum", "audio_level"]) {
      const def = findTool(name);
      expect(def.description, `${name} 的 description 未与 Kotlin 对齐`).toBe(dspDesc[name]);
      expect(
        kotlinWhenBranchDescription(dspSource, name),
        `${name} 的 Kotlin when 分支 description 未与 web 定义一致`,
      ).toBe(def.description);
    }

    const sysRecordDesc = kotlinConcatDescription(sysSource, "SystemAudioRecordTool");
    const sysStopDesc = kotlinConcatDescription(sysSource, "SystemAudioRecordStopTool");
    expect(findTool("system_audio_record").description).toBe(sysRecordDesc);
    expect(findTool("system_audio_record_stop").description).toBe(sysStopDesc);
  });

  it("4 个音频工具都不在 TOOL_DESTRUCTIVE 中", () => {
    for (const name of AUDIO_TOOL_NAMES) {
      expect(TOOL_DESTRUCTIVE.has(name), `${name} 不应标记为 destructive`).toBe(false);
    }
  });

  it("TOOL_META 包含 5 个新 key 且 label/labelEn/icon 非空", () => {
    const newKeys = [...AUDIO_TOOL_NAMES, "sensor_info"];
    for (const key of newKeys) {
      const meta = TOOL_META[key];
      expect(meta, `TOOL_META 缺少 ${key}`).toBeTruthy();
      expect(meta.label.trim().length, `${key} 缺少 label`).toBeGreaterThan(0);
      expect(meta.labelEn?.trim().length, `${key} 缺少 labelEn`).toBeGreaterThan(0);
      expect(meta.icon.trim().length, `${key} 缺少 icon`).toBeGreaterThan(0);
    }
  });

  it("MainActivity 注册 sensor_info 为 SensorInfoTool", () => {
    const source = repoFile("app/src/main/java/com/dc/andagent/MainActivity.kt");
    expect(source).toContain('"sensor_info" to SensorInfoTool(');
  });

  it("Kotlin 源码中已不存在 album_scan 或 AlbumScanTool", () => {
    const files = collectFiles(join(repoRoot(), "app/src/main/java"), ".kt");
    const hits: string[] = [];
    for (const file of files) {
      const text = readFileSync(file, "utf8");
      if (text.includes("album_scan") || text.includes("AlbumScanTool")) {
        hits.push(file);
      }
    }
    expect(hits, `仍存在 album_scan / AlbumScanTool：${hits.join(", ")}`).toEqual([]);
  });

  it("bridge 中英两条录音说明都包含 4 个音频工具名", () => {
    const bridge = repoFile("web/src/bridge.ts");
    const lines = bridge.split("\n");
    const zh = lines.find((l) => l.includes("- 录音："));
    const en = lines.find((l) => l.includes("- Audio recording:"));
    expect(zh, "未找到中文录音说明行").toBeTruthy();
    expect(en, "未找到英文录音说明行").toBeTruthy();
    for (const name of AUDIO_TOOL_NAMES) {
      expect(zh, `中文录音说明缺少 ${name}`).toContain(name);
      expect(en, `英文录音说明缺少 ${name}`).toContain(name);
    }
  });
});
