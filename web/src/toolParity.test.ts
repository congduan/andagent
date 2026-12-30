import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join, resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { BUILTIN_TOOL_NAMES } from "./agent";

type KtFile = { path: string; text: string };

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

function collectKotlinFiles(dir: string): string[] {
  const out: string[] = [];
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) {
      out.push(...collectKotlinFiles(full));
    } else if (entry.endsWith(".kt")) {
      out.push(full);
    }
  }
  return out;
}

/**
 * 剥离 Kotlin 注释，保留字符串与字符字面量，避免 URL、注释里的字面量误命中。
 * - 普通字符串 `"..."`（含 `\\` 转义）、原始字符串 `"""..."""`（不处理转义）、字符 `'...'`
 * - 行注释 `// ...` 替换为空格并保留换行
 * - 块注释 `/* ... *\/` 支持嵌套，删除内容但保留换行
 */
export function stripKotlinComments(text: string): string {
  let out = "";
  let i = 0;
  while (i < text.length) {
    const ch = text[i];
    if (ch === '"' && text.startsWith('"""', i)) {
      const end = text.indexOf('"""', i + 3);
      if (end < 0) {
        out += text.slice(i);
        break;
      }
      out += text.slice(i, end + 3);
      i = end + 3;
      continue;
    }
    if (ch === '"' || ch === "'") {
      const quote = ch;
      let j = i + 1;
      while (j < text.length) {
        if (text[j] === "\\") {
          j += 2;
          continue;
        }
        if (text[j] === quote) {
          j++;
          break;
        }
        j++;
      }
      out += text.slice(i, Math.min(j, text.length));
      i = j;
      continue;
    }
    if (ch === "/" && text[i + 1] === "/") {
      let j = i + 2;
      while (j < text.length && text[j] !== "\n") j++;
      out += " ";
      i = j;
      continue;
    }
    if (ch === "/" && text[i + 1] === "*") {
      let depth = 1;
      let j = i + 2;
      let newlines = "";
      while (j < text.length && depth > 0) {
        if (text[j] === "/" && text[j + 1] === "*") {
          depth++;
          j += 2;
          continue;
        }
        if (text[j] === "*" && text[j + 1] === "/") {
          depth--;
          j += 2;
          continue;
        }
        if (text[j] === "\n") newlines += "\n";
        j++;
      }
      out += newlines;
      i = j;
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

/** 返回 openIdx 处开括号对应的闭括号下标（跳过字符串/字符字面量）。 */
function matchDelimiter(text: string, openIdx: number, open: string, close: string): number {
  let depth = 0;
  let i = openIdx;
  let inString = false;
  let inChar = false;
  while (i < text.length) {
    const ch = text[i];
    if (inString) {
      if (ch === "\\") {
        i += 2;
        continue;
      }
      if (ch === '"') inString = false;
    } else if (inChar) {
      if (ch === "\\") {
        i += 2;
        continue;
      }
      if (ch === "'") inChar = false;
    } else if (ch === '"') {
      inString = true;
    } else if (ch === "'") {
      inChar = true;
    } else if (ch === open) {
      depth++;
    } else if (ch === close) {
      depth--;
      if (depth === 0) return i;
    }
    i++;
  }
  return -1;
}

const CONST_VAL_RE = /(?:const\s+)?val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*String\s*)?=\s*"([a-z][a-z0-9_]*)"/g;
const NAMED_BLOCK_RE = /(object|class)\s+([A-Za-z_][A-Za-z0-9_]*)[^{]*\{/g;
const VAL_LIST_RE = /(?:val|const\s+val)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*List<String>\s*)?=\s*listOf\(/g;

function addToSetMap(map: Map<string, Set<string>>, key: string, value: string): void {
  if (!map.has(key)) map.set(key, new Set());
  map.get(key)!.add(value);
}

function onlyValue(set: Set<string> | undefined): string | undefined {
  return set && set.size === 1 ? [...set][0] : undefined;
}

/**
 * 从 Kotlin 真实注册点解析出已注册工具名：
 * - MainActivity 的 `tools.putAll(mapOf(...))` 字面量映射键、`tools.put("k"`、`tools["k"] =`、`tools[CONST] =`
 * - MainActivity 中 `tools.putAll(<list>.associateWith ...)` / `tools.putAll(listOf(...).associateWith ...)` 注册点引用的列表
 * - `tools.putAll(listOf("k" to Tool(), ...))` 的字面量映射键
 * - 列表项里的字符串字面量与被引用常量（`Object.NAME` / 同文件 `val NAME = "..."`）
 * 声明了但没挂到注册点的列表不会计入；无法解析的引用直接忽略而不是猜。
 */
function extractRegisteredNames(ktFiles: KtFile[]): { registered: Set<string>; mainPath: string } {
  const mainPath =
    ktFiles.find((f) => /\/MainActivity\.kt$/.test(f.path))?.path ?? "MainActivity.kt";
  const mainSource = ktFiles.find((f) => f.path === mainPath)?.text ?? "";

  const qualifiedConsts = new Map<string, Set<string>>();
  const fileConsts = new Map<string, Map<string, Set<string>>>();
  const globalConsts = new Map<string, Set<string>>();

  for (const { path, text } of ktFiles) {
    const local = new Map<string, Set<string>>();
    for (const m of text.matchAll(CONST_VAL_RE)) {
      addToSetMap(local, m[1], m[2]);
      addToSetMap(globalConsts, m[1], m[2]);
    }
    for (const block of text.matchAll(NAMED_BLOCK_RE)) {
      const open = (block.index ?? 0) + block[0].length - 1;
      const close = matchDelimiter(text, open, "{", "}");
      if (close < 0) continue;
      const body = text.slice(open + 1, close);
      for (const c of body.matchAll(CONST_VAL_RE)) {
        addToSetMap(qualifiedConsts, `${block[2]}.${c[1]}`, c[2]);
        addToSetMap(globalConsts, c[1], c[2]);
      }
    }
    fileConsts.set(path, local);
  }

  const resolveConst = (token: string, filePath: string): string | undefined => {
    if (token.includes(".")) return onlyValue(qualifiedConsts.get(token));
    const local = fileConsts.get(filePath)?.get(token);
    if (local) return onlyValue(local);
    return onlyValue(globalConsts.get(token));
  };

  type ListEntry = { names: Set<string>; refs: string[] };
  const fileLists = new Map<string, Map<string, ListEntry>>();
  const objectLists = new Map<string, ListEntry>();

  const parseItems = (block: string, filePath: string): ListEntry => {
    const names = new Set<string>();
    const refs: string[] = [];
    for (const m of block.matchAll(/"([a-z][a-z0-9_]+)"/g)) names.add(m[1]);
    const withoutStrings = block.replace(/"(?:\\.|[^"\\])*"/g, " ");
    for (const id of withoutStrings.matchAll(/[A-Za-z_][A-Za-z0-9_.]*/g)) {
      if (id[0] === "listOf") continue;
      const value = resolveConst(id[0], filePath);
      if (value) names.add(value);
      else refs.push(id[0]);
    }
    return { names, refs };
  };

  const collectListAt = (text: string, openIdx: number, path: string): ListEntry | undefined => {
    const close = matchDelimiter(text, openIdx, "(", ")");
    if (close < 0) return undefined;
    const entry = parseItems(text.slice(openIdx + 1, close), path);
    const after = text.slice(close + 1, close + 60);
    const concat = after.match(/^\s*\+\s*([A-Za-z_][A-Za-z0-9_.]*)/);
    if (concat) entry.refs.push(concat[1]);
    return entry.names.size || entry.refs.length ? entry : undefined;
  };

  for (const { path, text } of ktFiles) {
    for (const m of text.matchAll(VAL_LIST_RE)) {
      const open = (m.index ?? 0) + m[0].length - 1;
      const entry = collectListAt(text, open, path);
      if (!entry) continue;
      if (!fileLists.has(path)) fileLists.set(path, new Map());
      fileLists.get(path)!.set(m[1], entry);
    }
    for (const block of text.matchAll(NAMED_BLOCK_RE)) {
      if (block[1] !== "object") continue;
      const open = (block.index ?? 0) + block[0].length - 1;
      const close = matchDelimiter(text, open, "{", "}");
      if (close < 0) continue;
      const body = text.slice(open + 1, close);
      for (const m of body.matchAll(
        /val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*List<String>\s*)?=\s*listOf\(/g,
      )) {
        const innerOpen = open + 1 + (m.index ?? 0) + m[0].length - 1;
        const entry = collectListAt(text, innerOpen, path);
        if (entry) objectLists.set(`${block[2]}.${m[1]}`, entry);
      }
    }
  }

  const resolveList = (name: string, filePath: string, depth = 0): Set<string> => {
    if (depth > 5) return new Set();
    let entry: ListEntry | undefined;
    if (name.includes(".")) {
      entry = objectLists.get(name) ?? fileLists.get(filePath)?.get(name.split(".").pop()!);
      if (!entry) {
        const last = name.split(".").pop()!;
        const hits: ListEntry[] = [];
        for (const map of fileLists.values()) {
          const hit = map.get(last);
          if (hit) hits.push(hit);
        }
        if (hits.length === 1) entry = hits[0];
        if (!entry) entry = objectLists.get(last);
      }
    } else {
      entry = fileLists.get(filePath)?.get(name);
      if (!entry) {
        const hits: ListEntry[] = [];
        for (const map of fileLists.values()) {
          const hit = map.get(name);
          if (hit) hits.push(hit);
        }
        if (hits.length === 1) entry = hits[0];
      }
    }
    if (!entry) return new Set();
    const out = new Set(entry.names);
    for (const ref of entry.refs) {
      for (const n of resolveList(ref, filePath, depth + 1)) out.add(n);
    }
    return out;
  };

  const registered = new Set<string>();
  const addMapKeys = (scope: string): void => {
    for (const m of scope.matchAll(
      /"([a-z][a-z0-9_]{2,})"\s+to\s+[A-Za-z_][A-Za-z0-9_.]*(?:\s*\(|\s*\{|\s*,|\s*\))/g,
    )) {
      registered.add(m[1]);
    }
  };
  // a. MainActivity 中 `tools.putAll(mapOf(...))` 的字面量映射键
  //    （含 "db_gui" to DbGuiTool { ... } 形式），以及 `tools.putAll(listOf("k" to Tool(), ...))`
  // b. `tools.put("k", ...)`
  // c. `tools["k"] = ...`
  // d. `tools[CONST] = ...`（常量表解析）
  // e. `tools.putAll(listOf(...).associateWith ...)` 与 `tools.putAll(<list>.associateWith ...)`
  for (const m of mainSource.matchAll(/(?<![A-Za-z0-9_.])tools\.putAll\s*\(/g)) {
    const callOpen = (m.index ?? 0) + m[0].length - 1;
    const callClose = matchDelimiter(mainSource, callOpen, "(", ")");
    if (callClose < 0) continue;
    const arg = mainSource.slice(callOpen + 1, callClose);
    const trimmed = arg.trimStart();
    const argOffset = callOpen + 1 + (arg.length - trimmed.length);

    const mapOfMatch = trimmed.match(/^mapOf\s*\(/);
    if (mapOfMatch) {
      const open = argOffset + mapOfMatch[0].length - 1;
      const close = matchDelimiter(mainSource, open, "(", ")");
      if (close >= 0) addMapKeys(mainSource.slice(open + 1, close));
      continue;
    }

    const listOfMatch = trimmed.match(/^listOf\s*\(/);
    if (listOfMatch) {
      const open = argOffset + listOfMatch[0].length - 1;
      const close = matchDelimiter(mainSource, open, "(", ")");
      if (close < 0) continue;
      const after = mainSource.slice(close + 1, callClose);
      if (/^\s*\.associateWith\b/.test(after)) {
        const entry = parseItems(mainSource.slice(open + 1, close), mainPath);
        for (const n of entry.names) registered.add(n);
        for (const ref of entry.refs) for (const n of resolveList(ref, mainPath)) registered.add(n);
      } else {
        addMapKeys(mainSource.slice(open + 1, close));
      }
      continue;
    }

    const listRefMatch = trimmed.match(/^([A-Za-z_][A-Za-z0-9_.]*)\s*\.associateWith\b/);
    if (listRefMatch) {
      for (const n of resolveList(listRefMatch[1], mainPath)) registered.add(n);
    }
  }
  for (const m of mainSource.matchAll(/tools\.put\(\s*"([a-z][a-z0-9_]+)"/g)) {
    registered.add(m[1]);
  }
  for (const m of mainSource.matchAll(/tools\["([a-z][a-z0-9_]+)"\]\s*=/g)) {
    registered.add(m[1]);
  }
  for (const m of mainSource.matchAll(/tools\[\s*([A-Za-z_][A-Za-z0-9_.]*)\s*\]\s*=/g)) {
    const resolved = resolveConst(m[1], mainPath);
    if (resolved) registered.add(resolved);
  }

  return { registered, mainPath };
}

function loadKotlinFiles(): KtFile[] {
  return collectKotlinFiles(join(repoRoot(), "app/src/main/java")).map((path) => ({
    path,
    text: stripKotlinComments(readFileSync(path, "utf8")),
  }));
}

function apiToolNames(): string[] {
  const parsed = JSON.parse(repoFile("app/src/main/assets/api_tools.json")) as Array<{
    name?: unknown;
  }>;
  return parsed.map((t) => t.name).filter((n): n is string => typeof n === "string");
}

const WEB_TOOLS = [...new Set(BUILTIN_TOOL_NAMES)];
const WEB_SET = new Set(WEB_TOOLS);
const API_NAMES = new Set(apiToolNames());
const KOTLIN_FILES = loadKotlinFiles();
const { registered: REGISTERED } = extractRegisteredNames(KOTLIN_FILES);

describe("web ↔ Kotlin tool registration parity", () => {
  it("BUILTIN_TOOL_NAMES 中每个工具名都在 Kotlin 注册点或 api_tools.json 中", () => {
    const missing = WEB_TOOLS.filter((name) => !REGISTERED.has(name) && !API_NAMES.has(name));
    expect(missing, `web 侧工具在 Kotlin 注册点中缺失：${missing.join(", ")}`).toEqual([]);
  });

  it("Kotlin 注册点解析出的每个工具名都在 BUILTIN_TOOL_NAMES 中", () => {
    const extra = [...REGISTERED].filter((name) => !WEB_SET.has(name));
    expect(extra, `Kotlin 已注册但 web 无 schema 的工具：${extra.join(", ")}`).toEqual([]);
  });

  it("Kotlin 中 override val name 声明的工具名都在 BUILTIN_TOOL_NAMES 或显式豁免中", () => {
    // DeviceTools 遗留占位，未被注册，不属于工具清单。
    const EXEMPT_NAMES = new Set(["shell"]);
    const declared = new Set<string>();
    for (const { text } of KOTLIN_FILES) {
      for (const m of text.matchAll(
        /override\s+val\s+name(?:\s*:\s*String)?\s*=\s*"([a-z][a-z0-9_]+)"/g,
      )) {
        declared.add(m[1]);
      }
    }
    const missing = [...declared].filter((name) => !WEB_SET.has(name) && !EXEMPT_NAMES.has(name));
    expect(missing, `Kotlin 工具声明在 web BUILTIN_TOOL_NAMES 与豁免表之外：${missing.join(", ")}`).toEqual(
      [],
    );
  });

  it("注册点解析器：只认注册点引用的列表，删掉映射键或列表引用都会漏出", () => {
    const source = [
      "class FakeMain {",
      "  fun register() {",
      '    tools.putAll(mapOf("a_one" to ATool(), "b_two" to BTool()))',
      "    tools.putAll(TRIPLE.associateWith { TTool(it) })",
      '    tools.putAll(listOf("inline_one", "inline_two").associateWith { ITool(it) })',
      '    tools["quoted_three"] = QTool()',
      "    tools[ConstantHolder.KEY] = KTool()",
      "  }",
      "}",
    ].join("\n");
    const helpers = [
      'val TRIPLE = listOf("t_one", "t_two")',
      'val UNUSED_LIST = listOf("u_one")',
      'object ConstantHolder { const val KEY = "const_key" }',
    ].join("\n");

    const full = extractRegisteredNames([
      { path: "/repo/MainActivity.kt", text: source },
      { path: "/repo/Helpers.kt", text: helpers },
    ]).registered;
    expect([...full].sort()).toEqual(
      ["a_one", "b_two", "const_key", "inline_one", "inline_two", "quoted_three", "t_one", "t_two"].sort(),
    );

    const withoutMapKey = source.replace('"b_two" to BTool()', "");
    const afterRemoval = extractRegisteredNames([
      { path: "/repo/MainActivity.kt", text: withoutMapKey },
      { path: "/repo/Helpers.kt", text: helpers },
    ]).registered;
    expect(afterRemoval.has("b_two"), "删掉映射键后应漏出 b_two").toBe(false);

    const withoutListRef = source.replace("    tools.putAll(TRIPLE.associateWith { TTool(it) })\n", "");
    const afterListRemoval = extractRegisteredNames([
      { path: "/repo/MainActivity.kt", text: withoutListRef },
      { path: "/repo/Helpers.kt", text: helpers },
    ]).registered;
    expect(afterListRemoval.has("t_one"), "删掉列表注册点后应漏出 t_one").toBe(false);
    expect(afterListRemoval.has("t_two")).toBe(false);
  });

  it("注释剥离保留字符串：URL 与注释里的字面量不影响注册点解析", () => {
    const source = [
      "class FakeMain {",
      "  fun register() {",
      '    val url = "https://example.test"; tools[Holder.KEY] = KTool()',
      '    tools.putAll(mapOf("url_tool" to UrlTool("http://example.test")))',
      "  }",
      "}",
      'object Holder { const val KEY = "new_tool" }',
    ].join("\n");
    const stripped = stripKotlinComments(source);
    expect(stripped).toContain('"https://example.test"');
    expect(stripped).toContain('"http://example.test"');
    const names = extractRegisteredNames([
      { path: "/repo/MainActivity.kt", text: stripped },
    ]).registered;
    expect([...names].sort()).toEqual(["new_tool", "url_tool"]);
  });

  it("注释里的字符串不会当作注册或声明", () => {
    const source = [
      "class FakeMain {",
      "  fun register() {",
      '    // "commented_tool" to CommentedTool()',
      '    /* "blocked_tool" to BlockedTool()',
      '       /* nested */ tools.putAll(mapOf("nested_tool" to NestedTool())) */',
      '    val label = "keep_me" // "line_comment_tool" to X()',
      '    tools.putAll(mapOf("real_tool" to RealTool()))',
      "  }",
      "}",
    ].join("\n");
    const stripped = stripKotlinComments(source);
    expect(stripped).not.toContain("commented_tool");
    expect(stripped).not.toContain("blocked_tool");
    expect(stripped).not.toContain("nested_tool");
    expect(stripped).not.toContain("line_comment_tool");
    expect(stripped).toContain('"keep_me"');
    const names = extractRegisteredNames([
      { path: "/repo/MainActivity.kt", text: stripped },
    ]).registered;
    expect([...names]).toEqual(["real_tool"]);
  });

  it("stripKotlinComments 保留原始字符串与字符字面量并支持嵌套块注释", () => {
    const source = [
      'val raw = """a // b /* c */"""',
      "val slash = '/'",
      "/* outer /* inner */ tail */",
      "val x = 1 // gone",
      "",
    ].join("\n");
    const stripped = stripKotlinComments(source);
    expect(stripped).toContain('"""a // b /* c */"""');
    expect(stripped).toContain("val slash = '/'");
    expect(stripped).not.toContain("inner");
    expect(stripped).not.toContain("tail");
    expect(stripped).not.toContain("gone");
    expect(stripped.split("\n").length).toBe(source.split("\n").length);
  });

  it("注册点解析器：只认 tools.putAll 作用域内的映射键与主文件里的 putAll", () => {
    const source = [
      "class FakeMain {",
      "  fun register() {",
      '    val metadata = mapOf("not_a_tool" to FooTool())',
      '    tools.putAll(mapOf("real_one" to RealTool()))',
      '    tools.putAll(listOf("pair_one" to PairTool()))',
      "  }",
      "}",
    ].join("\n");
    const other = [
      "fun unrelated() {",
      '  putAll(listOf("plain_list").associateWith { ITool(it) })',
      '  putAll(listOf("other_pair" to OtherTool()))',
      "}",
    ].join("\n");
    const names = extractRegisteredNames([
      { path: "/repo/MainActivity.kt", text: source },
      { path: "/repo/Other.kt", text: other },
    ]).registered;
    expect([...names].sort()).toEqual(["pair_one", "real_one"]);
  });
});
