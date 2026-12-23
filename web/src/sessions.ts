import { translate } from "./i18n";
/**
 * Multi-session storage for the drawer: sessions are named PiMessage[]
 * transcripts. v1 legacy key ("andagent.messages.v1") is migrated into the
 * index as the first session on first read.
 *
 * R53: when the native KV bridge is available (Android shell), sessions live
 * in the app-private KV store (`namespace=sessions`, keys `index` / `s_<id>`)
 * so clearing WebView DOM storage no longer loses conversations. Browsers
 * (preview / vitest) keep the original localStorage behavior. The one-time
 * migration copies from localStorage and deliberately leaves the source keys
 * in place (backup, cleaned up in a later pass).
 */

import { hasKvBridge, kvCall } from "./bridge";
import { sumMessageUsage } from "./usage";

export interface SessionMeta {
  id: string;
  title: string;
  updatedAt: number;
  /** R40: 会话 token 累计（input/output），保存时从助手消息 usage 求和。 */
  usage?: { input: number; output: number };
  /**
   * 可选跨后端一致性标记（向后兼容：旧记录无此字段按现有 KV 优先行为处理）：
   * - `bodySource === "local"`：该会话体最近一次写 KV 失败并镜像到 localStorage，
   *   即使旧 KV 记录未能删除，读取也优先取 localStorage；KV 写入恢复后清除。
   * - `rev`：索引单调修订号，用于 KV 与 localStorage 索引并存时判定新旧。
   */
  bodySource?: "local";
  rev?: number;
}

const INDEX_KEY = "andagent.sessions.index.v1";
const SESSION_KEY = (id: string) => `andagent.session.${id}`;
const LEGACY_KEY = "andagent.messages.v1";

/** R53: 原生 KV 命名空间与键名。 */
const KV_NS = "sessions";
const KV_INDEX_KEY = "index";
const kvSessionKey = (id: string) => (id.startsWith("s_") ? id : `s_${id}`);

// Weakly typed on purpose: values cross the localStorage serialization boundary.
type PiMessage = any; // eslint-disable-line @typescript-eslint/no-explicit-any

interface KvGetResult {
  found?: boolean;
  value?: unknown;
}

function safeParse<T>(raw: string | null): T | null {
  if (!raw) return null;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return null;
  }
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function sortIndex(list: SessionMeta[]): SessionMeta[] {
  return list.sort((a, b) => b.updatedAt - a.updatedAt);
}

/**
 * 持久化 JSON 的防御性 shape 校验与归一化（不改变磁盘格式与 key）。
 *
 * 旧版本兼容范围：
 * - v1 单会话（`andagent.messages.v1`）：消息对象数组，首次读取一次性迁移；顶层非数组或无有效对象时按空会话处理。
 * - R40 前多会话索引：`{ id, title, updatedAt }`（无 `usage`/`bodySource`/`rev`）。
 * - R40+ 多会话索引：附带可选 `usage: { input, output }`。
 * - 当前索引：附带可选跨后端标记 `bodySource?: "local"`、`rev?: number`。
 *
 * 坏数据处理策略：
 * - 顶层非数组或非法 JSON：会话体按空会话 `[]` 处理；索引按空元数据 `[]` 处理（KV 索引损坏时优先回退有效本地索引）。
 * - 索引数组内的坏条目（非对象、缺少或空白/非字符串 `id`）：丢弃；同 `id` 重复条目保留 `updatedAt` 更大者。
 * - 有效 `id` 条目的错类型字段：非字符串 `title` 回退默认标题；非有限数 `updatedAt` 归零；非法 `usage`/`bodySource`/`rev` 丢弃。
 * - 会话体数组内的非对象坏元素（`null`/原始值/嵌套数组）：过滤丢弃。
 */
function normalizeSessionMeta(item: unknown): SessionMeta | null {
  if (!isPlainObject(item)) return null;
  if (typeof item.id !== "string" || item.id.trim().length === 0) return null;
  const title = typeof item.title === "string" ? item.title : translate("newChat");
  const updatedAt =
    typeof item.updatedAt === "number" && Number.isFinite(item.updatedAt) ? item.updatedAt : 0;
  const meta: SessionMeta = { id: item.id, title, updatedAt };
  if (isPlainObject(item.usage)) {
    const { input, output } = item.usage;
    if (
      typeof input === "number" &&
      Number.isFinite(input) &&
      typeof output === "number" &&
      Number.isFinite(output)
    ) {
      meta.usage = { input, output };
    }
  }
  if (item.bodySource === "local") {
    meta.bodySource = "local";
  }
  if (typeof item.rev === "number" && Number.isFinite(item.rev) && item.rev > 0) {
    meta.rev = item.rev;
  }
  return meta;
}

/** 解析并归一化索引 JSON；非法 JSON 或顶层非数组返回 `null`（区别于合法空数组 `[]`）。 */
function parseIndexPayload(raw: string | null): SessionMeta[] | null {
  const parsed = safeParse<unknown>(raw);
  if (!Array.isArray(parsed)) return null;
  const byId = new Map<string, SessionMeta>();
  for (const item of parsed) {
    const meta = normalizeSessionMeta(item);
    if (!meta) continue;
    const prev = byId.get(meta.id);
    if (!prev || meta.updatedAt > prev.updatedAt) {
      byId.set(meta.id, meta);
    }
  }
  return sortIndex([...byId.values()]);
}

/** 解析并归一化会话消息体 JSON；非法 JSON 或顶层非数组返回 `null`。 */
function parseMessagesPayload(raw: string | null): PiMessage[] | null {
  const parsed = safeParse<unknown>(raw);
  if (!Array.isArray(parsed)) return null;
  return parsed.filter(isPlainObject);
}

/* ------------------------------- KV layer ------------------------------- */

/**
 * 当索引被删空（`[]`）且 KV 写与删同时失败时，无法在空数组条目上附着 `rev`；
 * 记录本次未能清除的旧 KV 原始串，仅在 KV 与 localStorage 仍精确匹配该快照时
 * 让 `"[]"` 生效，避免跨会话或测试清理后残留误判。
 */
let staleKvIndexAfterEmptyDelete: string | null = null;

/** `undefined` = 通道不可用/读失败，`null` = 确认不存在。 */
function kvRead(key: string): string | null | undefined {
  const res = kvCall<KvGetResult>("kv_get", { namespace: KV_NS, key });
  if (res === undefined) return undefined;
  if (!res.found) return null;
  return typeof res.value === "string" ? res.value : null;
}

function kvWrite(key: string, payload: string): boolean {
  const res = kvCall<{ ok?: boolean }>("kv_set", {
    namespace: KV_NS,
    key,
    value_json: JSON.stringify(payload),
  });
  return res?.ok === true;
}

function kvDelete(key: string): boolean {
  const res = kvCall<{ deleted?: boolean }>("kv_delete", { namespace: KV_NS, key });
  return res?.deleted === true;
}

function writeLocalItem(localKey: string, value: string): boolean {
  try {
    localStorage.setItem(localKey, value);
    return true;
  } catch (e) {
    console.warn("session persist failed", e);
    return false;
  }
}

function removeLocalItem(localKey: string): void {
  try {
    localStorage.removeItem(localKey);
  } catch {
    /* ignore */
  }
}

function maxRev(list: SessionMeta[] | null | undefined): number {
  if (!Array.isArray(list)) return 0;
  let max = 0;
  for (const item of list) {
    const rev = item?.rev;
    if (typeof rev === "number" && Number.isFinite(rev) && rev > max) max = rev;
  }
  return max;
}

function withRev(list: SessionMeta[], rev: number): SessionMeta[] {
  return list.map((meta) => ({ ...meta, rev }));
}

function readRawLocalIndex(): SessionMeta[] | null {
  return parseIndexPayload(localStorage.getItem(INDEX_KEY));
}

/**
 * 写入单个会话体。KV 可用时优先写 KV；写失败（例如超 64KB 上限）时镜像进
 * localStorage，并仅在本地镜像成功后尽力清理旧 KV 副本，同时返回 `bodySource: "local"`
 * 标记以防旧 KV 删不掉时读回过期数据。KV 写恢复后清理此前产生的镜像副本。
 */
function persistBody(id: string, payload: string, wasLocal: boolean): { bodySource?: "local" } {
  const localKey = SESSION_KEY(id);
  if (!hasKvBridge()) {
    writeLocalItem(localKey, payload);
    return {};
  }
  const kvKey = kvSessionKey(id);
  if (kvWrite(kvKey, payload)) {
    if (wasLocal) removeLocalItem(localKey);
    return {};
  }
  console.warn("session KV persist failed, mirroring to localStorage");
  if (!writeLocalItem(localKey, payload)) {
    return wasLocal ? { bodySource: "local" } : {};
  }
  if (typeof kvRead(kvKey) === "string") kvDelete(kvKey);
  return { bodySource: "local" };
}

/**
 * 写入会话索引。KV 写失败时镜像到 localStorage 并递增可选 `rev` 字段，保证
 * `loadIndex()` 在旧 KV 索引仍存在时优先读回新镜像；KV 写入恢复时以更高 `rev`
 * 写回并清理此前产生的故障镜像（不动无 `rev` 的首次迁移备份）。
 */
function persistIndex(list: SessionMeta[]): SessionMeta[] {
  const sorted = sortIndex([...list]);
  if (!hasKvBridge()) {
    writeLocalItem(INDEX_KEY, JSON.stringify(sorted));
    return sorted;
  }
  const kvRaw = kvRead(KV_INDEX_KEY);
  const kvList = typeof kvRaw === "string" ? parseIndexPayload(kvRaw) : null;
  const localList = readRawLocalIndex();
  const kvRev = maxRev(kvList);
  const localRev = maxRev(localList);
  const candidate =
    sorted.length > 0 && (localRev > 0 || kvRev > 0)
      ? withRev(sorted, Math.max(kvRev, localRev, maxRev(sorted)) + 1)
      : sorted;
  if (kvWrite(KV_INDEX_KEY, JSON.stringify(candidate))) {
    staleKvIndexAfterEmptyDelete = null;
    if (localRev > 0) removeLocalItem(INDEX_KEY);
    return candidate;
  }
  console.warn("session KV persist failed, mirroring to localStorage");
  if (sorted.length === 0) {
    if (writeLocalItem(INDEX_KEY, "[]")) {
      if (typeof kvRaw === "string") {
        const deleted = kvDelete(KV_INDEX_KEY);
        staleKvIndexAfterEmptyDelete = deleted ? null : kvRaw;
      } else {
        staleKvIndexAfterEmptyDelete = null;
      }
    }
    return [];
  }
  const mirrored = withRev(sorted, Math.max(kvRev, localRev, maxRev(sorted)) + 1);
  if (writeLocalItem(INDEX_KEY, JSON.stringify(mirrored))) {
    staleKvIndexAfterEmptyDelete = null;
  }
  return mirrored;
}

function forget(key: string, localKey: string): void {
  if (hasKvBridge()) kvCall("kv_delete", { namespace: KV_NS, key });
  removeLocalItem(localKey);
}

/* ----------------------------- index loading ---------------------------- */

function loadLocalIndex(): SessionMeta[] {
  const list = parseIndexPayload(localStorage.getItem(INDEX_KEY));
  if (list !== null) {
    // 明确落盘的合法数组（含空数组 "[]"）直接返回，不再回退迁移旧版 LEGACY_KEY。
    return list;
  }
  // One-time migration: adopt the v1 single-conversation history.
  const legacy = parseMessagesPayload(localStorage.getItem(LEGACY_KEY));
  if (legacy && legacy.length > 0) {
    // R144 review 必修项①：迁移写入也是落盘入口——旧版单会话历史可能带明文凭据，
    // 写入 SESSION_KEY / 索引标题前统一过 scrub 链（与 migrateToKv 同口径）。
    const counter: ScrubCounter = { replaced: 0 };
    const scrubbedLegacy = scrubValue(legacy, counter) as PiMessage[];
    const firstUser = scrubbedLegacy.find((m) => isPlainObject(m) && m.role === "user");
    const title = scrubSecretsInText(firstText(firstUser).slice(0, 24) || translate("pastChat")).text;
    const meta: SessionMeta = { id: newId(), title, updatedAt: Date.now() };
    localStorage.setItem(SESSION_KEY(meta.id), JSON.stringify(scrubbedLegacy));
    localStorage.setItem(INDEX_KEY, JSON.stringify([meta]));
    return [meta];
  }
  return [];
}

/**
 * 首次在 KV 模式下读取：把 localStorage 的会话复制到 KV（复制，不移动）。
 * 单个会话超限时跳过（标记 `bodySource: "local"`，读取回退 localStorage），
 * 索引仍写入以便列表完整；若 KV 中已存在该会话体则不以较旧本地副本覆盖。
 */
function migrateToKv(): SessionMeta[] {
  const local = loadLocalIndex();
  if (local.length === 0) return [];
  let copied = 0;
  // R144 review 六轮必修项③ + R144 修3：迁移是明文落盘入口——localStorage 旧数据
  // 可能还带着明文凭据，复制进 KV 前必须过同一条脱敏链；解析失败的非 JSON 旧记录
  // 绝不把原文写进 KV（明文副本），跳过迁移、console.warn 记 id 并从迁移索引剔除。
  const migratable: SessionMeta[] = [];
  for (const meta of local) {
    const kvKey = kvSessionKey(meta.id);
    if (typeof kvRead(kvKey) === "string") {
      const { bodySource: _drop, ...cleanMeta } = meta;
      copied++;
      migratable.push(cleanMeta);
      continue;
    }
    const raw = localStorage.getItem(SESSION_KEY(meta.id));
    if (!raw) {
      // 无本地会话体：保留索引条目（读取会回退 localStorage），不写 KV。
      migratable.push(meta);
      continue;
    }
    const parsed = parseMessagesPayload(raw);
    if (!parsed) {
      console.warn(`session KV migrate skipped (unparseable): ${meta.id}`);
      continue;
    }
    // 成功解析的记录照旧 scrub 后写入 KV。
    const counter: ScrubCounter = { replaced: 0 };
    const payload = JSON.stringify(scrubValue(parsed, counter));
    if (kvWrite(kvKey, payload)) {
      copied++;
      const { bodySource: _drop, ...cleanMeta } = meta;
      migratable.push(cleanMeta);
    } else {
      console.warn(`session KV migrate skipped: ${meta.id}`);
      // 写入失败（如 >64KB）仍保留索引条目并标记本地来源，读取回退 localStorage。
      migratable.push({ ...meta, bodySource: "local" });
    }
  }
  // R144 修3：索引标题脱敏无条件——写入 KV_INDEX_KEY 前对全部 meta.title 过
  // scrubSecretsInText，不再只在成功复制会话体后才做（copied===0 也返回脱敏索引）。
  const scrubbedIndex = sortIndex(
    migratable.map((meta) => ({ ...meta, title: scrubSecretsInText(meta.title).text })),
  );
  if (copied > 0) kvWrite(KV_INDEX_KEY, JSON.stringify(scrubbedIndex));
  return scrubbedIndex;
}

function loadIndex(): SessionMeta[] {
  if (hasKvBridge()) {
    const kvRaw = kvRead(KV_INDEX_KEY);
    if (typeof kvRaw === "string") {
      const localRaw = localStorage.getItem(INDEX_KEY);
      if (
        staleKvIndexAfterEmptyDelete !== null &&
        kvRaw === staleKvIndexAfterEmptyDelete &&
        localRaw === "[]"
      ) {
        return [];
      }
      const kvList = parseIndexPayload(kvRaw);
      const localList = parseIndexPayload(localRaw);
      if (kvList !== null) {
        // 向后兼容：旧记录无 rev 时两侧 maxRev 均为 0，保持 KV 优先；
        // 仅当本地镜像携带严格更高的 rev 时优先生效。
        if (localList !== null && maxRev(localList) > maxRev(kvList)) {
          return localList;
        }
        return kvList;
      }
      if (localList !== null) return localList;
      return [];
    }
    if (kvRaw === null) return migrateToKv();
  }
  return loadLocalIndex();
}

/* ------------------------------ session body ---------------------------- */

function loadSession(id: string): PiMessage[] {
  const localRaw = localStorage.getItem(SESSION_KEY(id));
  if (hasKvBridge()) {
    const kvRaw = kvRead(kvSessionKey(id));
    if (typeof kvRaw === "string") {
      // 旧记录无 bodySource 字段时保持 KV 优先；仅当本地存在副本且索引明确标记
      // bodySource === "local" 时优先读取 localStorage（覆盖旧 KV 未删干净的场景）。
      if (localRaw !== null && loadIndex().find((m) => m.id === id)?.bodySource === "local") {
        return parseMessagesPayload(localRaw) ?? [];
      }
      return parseMessagesPayload(kvRaw) ?? [];
    }
  }
  return parseMessagesPayload(localRaw) ?? [];
}

function firstText(message: PiMessage | undefined): string {
  if (!message) return "";
  const content = (message as { content?: unknown }).content;
  if (typeof content === "string") return content;
  if (Array.isArray(content)) {
    return content
      .map((p) => (p && typeof p === "object" && (p as { text?: string }).text) || "")
      .filter(Boolean)
      .join(" ");
  }
  return "";
}

function newId(): string {
  return `s_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 8)}`;
}

/* ------------------------- R91.5: secret scrub ------------------------- */

/**
 * 旧版本可能把 `password=…` / `"password":"…"` 写进对话文本。这里在本地
 * 持久化层做一次性除密：命中密码/口令键值就替换成 [REDACTED]，其余内容不动。
 *
 * 注意：已经发送给云端模型的历史无法撤回；设置页会同时提示用户换密码。
 */
type ScrubRule = { re: RegExp; build: (prefix: string) => string };

/**
 * 写成「前缀 + [REDACTED]」而不是 `$1` 模板：前缀只保留键名与分隔符，
 * 值（含引号包裹）整段丢弃。每类值前都有 `(?!\[REDACTED\])` 负向断言，
 * 保证重复执行是幂等的。
 */
const SECRET_PATTERNS: ScrubRule[] = [
  {
    // R144 review 建议项：左侧 \b 词边界——不以 password/passwd/pwd/passphrase 结尾的
    // 普通字段（如 showPasswordHint=true、masterpwd: 1）不被误遮盖。
    re: /(\b(?:["']?(?:password|passwd|pwd|passphrase|key_passphrase)\b["']?)\s*[:=]\s*)(?:"(?!\[REDACTED\])[^"\n]*"|'(?!\[REDACTED\])[^'\n]*'|(?!\[REDACTED\])[^\s"'`,;，。、）)]+)/gi,
    build: (prefix) => `${prefix}[REDACTED]`,
  },
  // R144 review 三轮/四轮必修项①②：URL userinfo 凭据（如 mqtt/ssh 的
  // broker/URL 参数写成 tcp://user:pass@host / https://user:pass@host）。
  // 保留 scheme://，userinfo 整段 → <masked>@（与 Kotlin MqttCodec.sanitizeBroker
  // 按「最后一个 @」遮盖同一约定）；负向断言 (?!<masked>@) 保证幂等。
  // R144 review 六轮必修项②：userinfo 段不允许越过 RFC 3986 的 authority 边界——
  // 各段字符类排除 `?` 与 `#`，query/fragment 里的 `@`（如
  // https://host?email=alice@example.org、page#@section）不再被当成 userinfo
  // 整段吞掉（此前仅排除 `/` 时，无 path 的 query 直连域名形式会被误伤）。
  // 保留 scheme://，userinfo 整段 → <masked>@（与 Kotlin MqttCodec.sanitizeBroker
  // 按「最后一个 @」遮盖同一约定）；负向断言 (?!<masked>@) 保证幂等。
  // userinfo 各段不含 /、空白与引号——普通 URL 路径里的 @（https://host/docs/@alice）
  // 不误伤；无冒号（tcp://alice@host）与多 @（tcp://a:p@ss@host）整段遮盖到最后一个 @。
  {
    re: /(\b\w+:\/\/)(?!<masked>@)[^\s"'@/?#]+(?::[^\s"'@/?#]*)?(?:@[^\s"'@/?#]*)*@/g,
    build: (prefix) => `${prefix}<masked>@`,
  },
  {
    // R81a 必修①: 文本/JSON 字符串里的互传 64 位 hex 令牌（self_token / peer token）。
    // 允许键名两侧出现 JSON 转义引号（如 \"self_token\":\"<hex>\"）并兼容 \u00XX。
    re: /(\b(?:\\?["']?(?:self_token|token)\b\\?["']?)\s*[:=]\s*)(?:\\?(["'])(?!\[REDACTED\])[0-9a-fA-F]{64}\\?\2|(?!\[REDACTED\])[0-9a-fA-F]{64}\b)/gi,
    build: (prefix) => `${prefix}[REDACTED]`,
  },
];

/**
 * 结构化键名（工具参数对象）：命中即整值替换，不解析值内容。
 * R144 六轮必修项①：username 与 password 是成对凭据，值一并替换。
 * R81a 必修①：互传 self_token / peer token 归入同一脱敏链，不随会话落盘。
 */
const SECRET_KEYS = /^(?:password|passwd|pwd|passphrase|key_passphrase|secret|username|token|self_token)$/i;

interface ScrubCounter { replaced: number }
interface ScrubBudget { attempts: number }

/** R81a 收口轮必修③: 有界嵌入 JSON 解析与配对码手动扫描的常量上限。 */
const MAX_EMBEDDED_JSON_CHARS = 4096;
const MAX_EMBEDDED_JSON_ATTEMPTS = 32;
const MAX_SCRUB_DEPTH = 32;

function isAsciiWordChar(ch: string | undefined): boolean {
  if (!ch) return false;
  return (
    (ch >= "0" && ch <= "9") ||
    (ch >= "a" && ch <= "z") ||
    (ch >= "A" && ch <= "Z") ||
    ch === "_"
  );
}

function startsWithIgnoreCase(text: string, index: number, word: string): boolean {
  if (index + word.length > text.length) return false;
  for (let k = 0; k < word.length; k++) {
    const a = text.charCodeAt(index + k);
    const b = word.charCodeAt(k);
    const al = a >= 65 && a <= 90 ? a + 32 : a;
    const bl = b >= 65 && b <= 90 ? b + 32 : b;
    if (al !== bl) return false;
  }
  return true;
}

function hasWordBoundaryBefore(text: string, index: number): boolean {
  return index <= 0 || !isAsciiWordChar(text[index - 1]);
}

function hasWordBoundaryAfter(text: string, index: number): boolean {
  return index >= text.length || !isAsciiWordChar(text[index]);
}

function skipPlainWhitespace(text: string, start: number, limit: number): number {
  let i = start;
  while (i < limit && /\s/.test(text[i])) i++;
  return i;
}

/** 线性跳过实际空白与 JSON 转义空白（\n / \t / \r / \u0009 等）。 */
function skipSpacesAndJsonEscapes(text: string, start: number, limit: number): number {
  let i = start;
  while (i < limit) {
    const ch = text[i];
    if (/\s/.test(ch)) {
      i++;
      continue;
    }
    if (ch === "\\") {
      let j = i;
      while (j < limit && text[j] === "\\") j++;
      if (j < limit) {
        const e = text[j];
        if (e === "n" || e === "r" || e === "t") {
          i = j + 1;
          continue;
        }
        if (j + 4 < limit && text.startsWith("u00", j)) {
          const hex = text.slice(j + 3, j + 5).toLowerCase();
          if (hex === "09" || hex === "0a" || hex === "0d" || hex === "20") {
            i = j + 5;
            continue;
          }
        }
      }
      break;
    }
    break;
  }
  return i;
}

function consumeQuoteToken(
  text: string,
  start: number,
  limit: number,
): { end: number; quote: string | null } {
  let j = start;
  while (j < limit && text[j] === "\\") j++;
  if (j < limit && (text[j] === '"' || text[j] === "'")) {
    return { end: j + 1, quote: text[j] };
  }
  return { end: start, quote: null };
}

function readPairingDigitToken(text: string, index: number, limit: number): number | null {
  if (index >= limit) return null;
  const ch = text[index];
  if (ch >= "0" && ch <= "9") return index + 1;
  if (ch === "\\") {
    let j = index;
    while (j < limit && text[j] === "\\") j++;
    if (j + 4 < limit && text.startsWith("u003", j)) {
      const d = text[j + 4];
      if (d >= "0" && d <= "9") return j + 5;
    }
  }
  return null;
}

function parsePairingCodeValue(text: string, start: number, limit: number): number | null {
  if (text.startsWith("[REDACTED]", start)) return null;
  const quoteInfo = consumeQuoteToken(text, start, limit);
  const quote = quoteInfo.quote;
  let p = skipSpacesAndJsonEscapes(text, quoteInfo.end, limit);
  let count = 0;
  while (count < 6) {
    if (count > 0) {
      p = skipSpacesAndJsonEscapes(text, p, limit);
    }
    const next = readPairingDigitToken(text, p, limit);
    if (next === null) return null;
    p = next;
    count++;
  }
  if (quote) {
    const tail = skipSpacesAndJsonEscapes(text, p, limit);
    const close = consumeQuoteToken(text, tail, limit);
    return close.quote === quote ? close.end : null;
  }
  if (readPairingDigitToken(text, p, limit) !== null) return null;
  return p;
}

function parseHexTokenValue(text: string, start: number, limit: number): number | null {
  if (text.startsWith("[REDACTED]", start)) return null;
  const quoteInfo = consumeQuoteToken(text, start, limit);
  const quote = quoteInfo.quote;
  let p = skipSpacesAndJsonEscapes(text, quoteInfo.end, limit);
  let count = 0;
  while (count < 64 && p < limit && /[0-9a-fA-F]/.test(text[p])) {
    p++;
    count++;
  }
  if (count !== 64) return null;
  if (p < limit && isAsciiWordChar(text[p])) return null;
  if (quote) {
    const tail = skipSpacesAndJsonEscapes(text, p, limit);
    const close = consumeQuoteToken(text, tail, limit);
    return close.quote === quote ? close.end : null;
  }
  return p;
}

function matchKeyKeywordAt(text: string, index: number): number | null {
  if (!hasWordBoundaryBefore(text, index)) return null;
  if (startsWithIgnoreCase(text, index, "codemasked")) {
    const end = index + 10;
    if (hasWordBoundaryAfter(text, end)) return end;
  }
  if (startsWithIgnoreCase(text, index, "code")) {
    const end = index + 4;
    if (hasWordBoundaryAfter(text, end)) return end;
  }
  return null;
}

function matchNaturalKeywordAt(text: string, index: number): number | null {
  if (!hasWordBoundaryBefore(text, index)) return null;
  for (const word of ["self_token", "token"]) {
    if (startsWithIgnoreCase(text, index, word)) {
      const end = index + word.length;
      if (hasWordBoundaryAfter(text, end)) return end;
    }
  }
  if (startsWithIgnoreCase(text, index, "pairing")) {
    let j = index + 7;
    while (j < text.length && (text[j] === " " || text[j] === "\t")) j++;
    if (j > index + 7 && startsWithIgnoreCase(text, j, "code")) {
      const end = j + 4;
      if (hasWordBoundaryAfter(text, end)) return end;
    }
  }
  for (const word of ["配对码", "验证码", "令牌"]) {
    if (text.startsWith(word, index)) return index + word.length;
  }
  return null;
}

function parseKeyValueAt(
  text: string,
  afterKeyword: number,
): { valueStart: number; valueEnd: number } | null {
  const limit = text.length;
  let i = consumeQuoteToken(text, afterKeyword, limit).end;
  i = skipPlainWhitespace(text, i, limit);
  if (i >= limit || (text[i] !== ":" && text[i] !== "=")) return null;
  i++;
  i = skipPlainWhitespace(text, i, limit);
  const valueStart = i;
  const valueEnd = parsePairingCodeValue(text, valueStart, limit);
  return valueEnd === null ? null : { valueStart, valueEnd };
}

function parseNaturalValueAt(
  text: string,
  afterKeyword: number,
): { valueStart: number; valueEnd: number } | null {
  const limit = text.length;
  let i = consumeQuoteToken(text, afterKeyword, limit).end;
  i = skipPlainWhitespace(text, i, limit);
  if (i < limit) {
    const ch = text[i];
    if (ch === ":" || ch === "：" || ch === "=" || ch === "是" || ch === "为") {
      i++;
      i = skipPlainWhitespace(text, i, limit);
    }
  }
  const valueStart = i;
  const tokenEnd = parseHexTokenValue(text, valueStart, limit);
  if (tokenEnd !== null) return { valueStart, valueEnd: tokenEnd };
  const codeEnd = parsePairingCodeValue(text, valueStart, limit);
  return codeEnd === null ? null : { valueStart, valueEnd: codeEnd };
}

/** 有界手动扫描配对码/令牌文本，替代易回溯的正则，避免 ReDoS。 */
function scrubPairingCredentialsText(input: string): { text: string; replaced: number } {
  let out = "";
  let lastCopied = 0;
  let replaced = 0;
  let i = 0;
  while (i < input.length) {
    let value: { valueStart: number; valueEnd: number } | null = null;
    const keyEnd = matchKeyKeywordAt(input, i);
    if (keyEnd !== null) value = parseKeyValueAt(input, keyEnd);
    if (value === null) {
      const naturalEnd = matchNaturalKeywordAt(input, i);
      if (naturalEnd !== null) value = parseNaturalValueAt(input, naturalEnd);
    }
    if (value !== null) {
      out += input.slice(lastCopied, value.valueStart) + "[REDACTED]";
      lastCopied = value.valueEnd;
      replaced += 1;
      i = value.valueEnd;
      continue;
    }
    i++;
  }
  if (replaced === 0) return { text: input, replaced: 0 };
  out += input.slice(lastCopied);
  return { text: out, replaced };
}

function findJsonFragmentEnd(text: string, start: number, maxLen: number): number {
  let depth = 0;
  let inString = false;
  let escaped = false;
  const limit = Math.min(text.length, start + maxLen);
  for (let i = start; i < limit; i++) {
    const ch = text[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (ch === "\\") escaped = true;
      else if (ch === '"') inString = false;
      continue;
    }
    if (ch === '"') {
      inString = true;
      continue;
    }
    if (ch === "{" || ch === "[") depth++;
    else if (ch === "}" || ch === "]") {
      depth--;
      if (depth === 0) return i + 1;
      if (depth < 0) return -1;
    }
  }
  return -1;
}

/** 对嵌入文本的 {...} / [...] 片段做有界 JSON 解析 → scrubValue → JSON.stringify。 */
function scrubEmbeddedJsonFragments(
  input: string,
  counter: ScrubCounter,
  budget: ScrubBudget,
  depth: number,
): string {
  let out = "";
  let lastCopied = 0;
  let changed = false;
  let i = 0;
  while (i < input.length && budget.attempts > 0) {
    const ch = input[i];
    if (ch !== "{" && ch !== "[") {
      i++;
      continue;
    }
    budget.attempts -= 1;
    const end = findJsonFragmentEnd(input, i, MAX_EMBEDDED_JSON_CHARS);
    if (end < 0) {
      i++;
      continue;
    }
    const fragment = input.slice(i, end);
    const before = counter.replaced;
    let replacement: string | null = null;
    try {
      const parsed: unknown = JSON.parse(fragment);
      const cleaned = scrubValue(parsed, counter, budget, depth + 1);
      if (counter.replaced > before) replacement = JSON.stringify(cleaned);
    } catch {
      replacement = null;
    }
    if (replacement !== null) {
      out += input.slice(lastCopied, i) + replacement;
      lastCopied = end;
      changed = true;
      i = end;
    } else {
      i++;
    }
  }
  if (!changed) return input;
  out += input.slice(lastCopied);
  return out;
}

function scrubText(input: string, counter: ScrubCounter, budget: ScrubBudget, depth: number): string {
  let text = input;
  if (depth < MAX_SCRUB_DEPTH && budget.attempts > 0) {
    text = scrubEmbeddedJsonFragments(text, counter, budget, depth);
  }
  for (const { re, build } of SECRET_PATTERNS) {
    text = text.replace(re, (_match: string, prefix: string) => {
      counter.replaced += 1;
      return build(prefix);
    });
  }
  const pairing = scrubPairingCredentialsText(text);
  if (pairing.replaced > 0) {
    counter.replaced += pairing.replaced;
    text = pairing.text;
  }
  return text;
}

/** 纯函数：返回脱敏后的文本与替换处数。 */
export function scrubSecretsInText(input: string): { text: string; replaced: number } {
  const counter: ScrubCounter = { replaced: 0 };
  const budget: ScrubBudget = { attempts: MAX_EMBEDDED_JSON_ATTEMPTS };
  const text = scrubText(input, counter, budget, 0);
  return { text, replaced: counter.replaced };
}

/** 配对码规范化口径与 Kotlin TransferCodec.normalizePairingCode 一致：去掉任意空白后 6 位数字。 */
function normalizePairingCodeValue(raw: string): string {
  return raw
    .replace(/\\+u003([0-9])/gi, "$1")
    .replace(/\\+u00(?:09|0a|0d|20)/gi, "")
    .replace(/\\+[tnr]/gi, "")
    .replace(/\s+/g, "");
}

/** 递归脱敏：字符串走文本规则，对象里 secret 键名直接整值替换。 */
function scrubValue(
  value: unknown,
  counter: ScrubCounter,
  budget?: ScrubBudget,
  depth = 0,
): unknown {
  if (depth > MAX_SCRUB_DEPTH) return value;
  if (typeof value === "string") {
    const activeBudget = budget ?? { attempts: MAX_EMBEDDED_JSON_ATTEMPTS };
    // R81a 三轮必修项②: 字符串值本身可能是被转义/序列化的 JSON（如工具结果里
    // 二次编码的 "{\"self_token\":\"...\"}"、\u0031 转义的配对码）。尝试解析后递归
    // 脱敏再重新序列化；解析失败或没有替换时回落文本规则 / 保持原文不变。
    const trimmed = value.trim();
    if (
      (trimmed.startsWith("{") || trimmed.startsWith("[")) &&
      activeBudget.attempts > 0 &&
      depth < MAX_SCRUB_DEPTH
    ) {
      activeBudget.attempts -= 1;
      const before = counter.replaced;
      try {
        const parsed: unknown = JSON.parse(trimmed);
        const cleaned = scrubValue(parsed, counter, activeBudget, depth + 1);
        if (counter.replaced > before) return JSON.stringify(cleaned);
      } catch {
        // 非合法 JSON：回落下面的文本规则，绝不抛异常。
      }
    }
    return scrubText(value, counter, activeBudget, depth);
  }
  if (Array.isArray(value)) return value.map((item) => scrubValue(item, counter, budget, depth + 1));
  if (value && typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const [key, nested] of Object.entries(value as Record<string, unknown>)) {
      // R81a 必修① + 二轮必修④ + 收口轮必修③: 结构化互传参数里的 code/codeMasked 仅当
      // 规范化（去实际空白与 JSON 转义空白）后恰为 6 位数字时整值替换，
      // 不误伤其它 code 字段（如错误码、HTTP 状态码）。
      const isPairingCodeKey = (key === "code" || key === "codeMasked") &&
        typeof nested === "string" && /^\d{6}$/.test(normalizePairingCodeValue(nested));
      if ((SECRET_KEYS.test(key) || isPairingCodeKey) && typeof nested === "string" && nested !== "[REDACTED]") {
        out[key] = "[REDACTED]";
        counter.replaced += 1;
      } else {
        out[key] = scrubValue(nested, counter, budget, depth + 1);
      }
    }
    return out;
  }
  return value;
}

/**
 * 扫描全部会话并就地除密。解析后按消息树脱敏再写回，避免正则跨越 JSON
 * 转义序列导致漏网；解析失败则跳过该会话（宁可不改也不写坏历史）。
 */
function scrubAll(): { sessions: number; replaced: number } {
  let sessions = 0;
  let replaced = 0;
  // R144 review 二轮必修项：索引标题也要扫——旧版本可能在标题里留过明文。
  let indexDirty = false;
  let index = loadIndex().map((meta) => {
    const scrubbedTitle = scrubSecretsInText(meta.title);
    if (scrubbedTitle.replaced > 0) {
      indexDirty = true;
      replaced += scrubbedTitle.replaced;
      return { ...meta, title: scrubbedTitle.text };
    }
    return meta;
  });
  if (indexDirty) {
    index = persistIndex(index);
  }
  let bodySourceDirty = false;
  const nextIndex = index.map((meta) => {
    const messages = loadSession(meta.id);
    if (!messages.length) return meta;
    const counter: ScrubCounter = { replaced: 0 };
    const cleaned = scrubValue(messages, counter);
    if (counter.replaced === 0) return meta;
    const wasLocal = meta.bodySource === "local";
    const { bodySource } = persistBody(meta.id, JSON.stringify(cleaned), wasLocal);
    sessions += 1;
    replaced += counter.replaced;
    if ((bodySource === "local") !== wasLocal) {
      bodySourceDirty = true;
      if (bodySource) return { ...meta, bodySource };
      const { bodySource: _drop, ...rest } = meta;
      return rest;
    }
    return meta;
  });
  if (bodySourceDirty) {
    persistIndex(nextIndex);
  }
  return { sessions, replaced };
}

export const SessionStore = {
  list(): SessionMeta[] {
    return loadIndex();
  },

  load(id: string): PiMessage[] {
    return loadSession(id);
  },

  save(id: string, messages: PiMessage[]): SessionMeta[] {
    const index = loadIndex();
    // 空会话不落盘：newSession() 后未发过任何消息时，save 只 flush 已有内容，
    // 不把「新对话」占位写进索引——否则每点一次新会话抽屉就多一条空记录。
    if (messages.length === 0 && !index.some((s) => s.id === id)) {
      return sortIndex(index);
    }
    // R144 review 二轮必修项：标题先脱敏再截断——首条用户消息可能含明文凭据
    // （如「连一下 password=abc123」），明文不得落进 andagent.sessions.index.v1。
    const firstUser = messages.find((m) => isPlainObject(m) && m.role === "user");
    const scrubbedList = scrubValue([firstUser], { replaced: 0 }) as PiMessage[];
    const autoTitle = firstText(scrubbedList[0]).slice(0, 24) || translate("newChat");
    const existing = index.find((s) => s.id === id);
    // R144 review 三轮必修项①：沿用旧标题前也除密——旧版本落盘的标题可能
    // 带明文凭据，不能因「标题已存在」绕过 save 的落盘脱敏路径。
    const existingTitle =
      existing?.title && existing.title !== "新对话"
        ? scrubSecretsInText(existing.title).text
        : existing?.title;
    const total = sumMessageUsage(messages);
    // R144 review 必修项①：持久化前统一除密——工具调用参数（如 mqtt_pub/mqtt_sub 的
    // password、ssh_exec 的 key_passphrase）里命中密码/口令键名的值一律替换为
    // [REDACTED] 后再落盘（KvStore 与 localStorage 回退共用此路径）。聊天模型已在
    // 生成参数时被指引「凭据随调用传入」，落盘的是工具调用记录，不再保留明文。
    const scrubbed = scrubValue(messages, { replaced: 0 }) as PiMessage[];
    const { bodySource } = persistBody(id, JSON.stringify(scrubbed), existing?.bodySource === "local");
    const meta: SessionMeta = {
      id,
      title: existingTitle || autoTitle,
      updatedAt: Date.now(),
      usage: { input: total.input, output: total.output },
      ...(bodySource ? { bodySource } : {}),
    };
    const next = [meta, ...index.filter((s) => s.id !== id)];
    const saved = persistIndex(next);
    // KV 模式保留 localStorage 原始键（迁移备份），浏览器模式维持旧行为。
    if (!hasKvBridge()) localStorage.removeItem(LEGACY_KEY);
    return saved;
  },

  rename(id: string, title: string): SessionMeta[] {
    const index = loadIndex();
    // R144 review 三轮必修项③：rename 是标题直接落盘入口，与 save 沿用旧标题
    // 同等对待——落盘前除密，防含 userinfo/密码的标题绕过 scrub 链。
    const safeTitle = scrubSecretsInText(title.trim()).text;
    const next = index.map((s) => (s.id === id ? { ...s, title: safeTitle || s.title } : s));
    return persistIndex(next);
  },

  remove(id: string): SessionMeta[] {
    return this.removeMany([id]);
  },

  removeMany(ids: string[]): SessionMeta[] {
    const removing = new Set(ids);
    if (removing.size === 0) return loadIndex();
    const index = loadIndex().filter((s) => !removing.has(s.id));
    for (const id of removing) forget(kvSessionKey(id), SESSION_KEY(id));
    return persistIndex(index);
  },

  /** R91.5: 对全部会话做一次明文密码除密（设置页按钮）。 */
  scrubSecrets(): { sessions: number; replaced: number } {
    return scrubAll();
  },
};
