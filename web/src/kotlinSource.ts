/**
 * 测试用的 Kotlin 源码轻量扫描工具：剥离注释、括号配对、顶层条目切分。
 * 只被测试文件引用，不进入生产 bundle。
 */

/**
 * 剥离 Kotlin 注释，保留字符串与字符字面量。
 * - 普通字符串 `"..."`（含 `\` 转义）、原始字符串 `"""..."""`（不处理转义）、字符 `'...'`
 * - 行注释 `// ...` 替换为空格并保留换行
 * - 块注释 `/* ... *\/` 支持嵌套，替换为一个空格并保留其中所有换行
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
      let newlines = 0;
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
        if (text[j] === "\n") newlines++;
        j++;
      }
      out += " " + "\n".repeat(newlines);
      i = j;
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

/** 返回 openIdx 处开括号对应的闭括号下标（跳过普通/原始字符串与字符字面量）。 */
export function matchDelimiter(
  text: string,
  openIdx: number,
  open: string,
  close: string,
): number {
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

/** 按顶层逗号切分参数内容，忽略括号与字符串内部的逗号。 */
export function splitTopLevel(content: string): string[] {
  const parts: string[] = [];
  let start = 0;
  let depth = 0;
  let i = 0;
  while (i < content.length) {
    const ch = content[i];
    if (ch === '"' && content.startsWith('"""', i)) {
      const end = content.indexOf('"""', i + 3);
      i = end < 0 ? content.length : end + 3;
      continue;
    }
    if (ch === '"' || ch === "'") {
      const quote = ch;
      i++;
      while (i < content.length) {
        if (content[i] === "\\") {
          i += 2;
          continue;
        }
        if (content[i] === quote) {
          i++;
          break;
        }
        i++;
      }
      continue;
    }
    if (ch === "(" || ch === "{" || ch === "[") {
      depth++;
    } else if (ch === ")" || ch === "}" || ch === "]") {
      if (depth > 0) depth--;
    } else if (ch === "," && depth === 0) {
      parts.push(content.slice(start, i));
      start = i + 1;
    }
    i++;
  }
  parts.push(content.slice(start));
  return parts;
}

const TOP_LEVEL_MAP_ENTRY_RE =
  /^\s*"([a-z][a-z0-9_]{2,})"\s+to\s+[A-Za-z_][A-Za-z0-9_.]*(?:\s*[({]|\s*$)/;

/**
 * 从 mapOf(...) / listOf("k" to Tool(), ...) 的参数内容中提取顶层映射键。
 * 只匹配深度 0 的 `"<name>" to <Identifier>(` / `{` / `,` / `)` 条目，
 * 嵌套构造参数或 lambda 内的映射不计入。
 */
export function extractTopLevelMapKeys(content: string): string[] {
  const keys: string[] = [];
  for (const entry of splitTopLevel(content)) {
    const m = entry.match(TOP_LEVEL_MAP_ENTRY_RE);
    if (m) keys.push(m[1]);
  }
  return keys;
}
