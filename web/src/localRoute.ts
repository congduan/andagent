/**
 * R80⑤ 三档路由（云端大模型 / 本地小模型 / 断网自动回落）。
 * 纯逻辑 + 一个 IO 函数（readLocalServerStatus 走 ./bridge 的 execTool）。
 * 存储与 localMode.ts 同口径：原生 KV 为权威（llm_local/route_mode，JSON 字符串），
 * localStorage 镜像（andagent.local-route）只是备份；任何情况都不抛异常。
 */
import { execTool } from "./bridge";

export type LocalRouteMode = "cloud" | "local" | "auto";
export const DEFAULT_LOCAL_ROUTE_MODE: LocalRouteMode = "cloud";
export type LocalServerInfo = { baseUrl: string; apiKey: string; model: string };

const KV_NS = "llm_local";
const KV_KEY = "route_mode";
const LS_KEY = "andagent.local-route";

interface KvBridge {
  kvCall?: (name: string, argsJson: string) => string;
}

function kvFn(): ((name: string, argsJson: string) => string) | undefined {
  try {
    if (typeof window === "undefined") return undefined;
    const fn = (window as unknown as { AndroidBridge?: KvBridge }).AndroidBridge?.kvCall;
    return typeof fn === "function" ? fn : undefined;
  } catch {
    return undefined;
  }
}

/** 调用原生 KV；桥缺失 / 抛错 / ERROR: 前缀 / 非法 JSON 一律返回 undefined。 */
function callKv<T>(
  fn: (name: string, argsJson: string) => string,
  name: string,
  args: Record<string, unknown>,
): T | undefined {
  let raw: string;
  try {
    raw = fn(name, JSON.stringify(args));
  } catch {
    return undefined;
  }
  if (typeof raw !== "string" || raw.length === 0) return undefined;
  if (raw.startsWith("ERROR:")) return undefined;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return undefined;
  }
}

/** 只接受字符串（trim + 小写后）cloud / local / auto，其它一律 undefined。 */
export function parseLocalRouteMode(value: unknown): LocalRouteMode | undefined {
  if (typeof value !== "string") return undefined;
  const normalized = value.trim().toLowerCase();
  if (normalized === "cloud" || normalized === "local" || normalized === "auto") return normalized;
  return undefined;
}

type KvGetResult = { found?: unknown; value?: unknown };

/** 最近一次已知的权威值：原生 KV 读写成功时更新（口径同 localMode.ts）。 */
let lastKnown: LocalRouteMode | undefined;

/** 仅测试用：清空模块级缓存，避免用例之间互相影响。 */
export function resetLocalRouteCacheForTests(): void {
  lastKnown = undefined;
}

/** 写 localStorage 镜像；成功返回 true，任何异常（隐私模式/配额）返回 false 不抛。 */
function mirrorWrite(mode: LocalRouteMode): boolean {
  try {
    localStorage.setItem(LS_KEY, mode);
    return true;
  } catch {
    return false;
  }
}

/** 读 localStorage 镜像；读不到或值非法（非 cloud/local/auto）返回 undefined。 */
function mirrorRead(): LocalRouteMode | undefined {
  try {
    const raw = localStorage.getItem(LS_KEY);
    if (raw === "cloud" || raw === "local" || raw === "auto") return raw;
    return undefined;
  } catch {
    return undefined;
  }
}

/**
 * 读取路由模式。优先原生 KV（llm_local/route_mode），KV 值必须是 cloud/local/auto；
 * 桥不可用 / 调用失败 / 非法 JSON / 值非法时，依次回退 lastKnown → localStorage 镜像 → cloud。
 * `found:false` 按降级口径读镜像（兼容旧 localStorage 数据）。
 * 原生读成功时尽力修复过期或写失败的镜像。
 */
export function loadLocalRouteMode(): LocalRouteMode {
  const fn = kvFn();
  if (fn) {
    const res = callKv<KvGetResult>(fn, "kv_get", {
      namespace: KV_NS,
      key: KV_KEY,
    });
    if (res && typeof res === "object" && res.found === true) {
      const parsed = parseLocalRouteMode(res.value);
      if (parsed) {
        lastKnown = parsed;
        if (mirrorRead() !== parsed) mirrorWrite(parsed);
        return parsed;
      }
    }
    if (res && typeof res === "object" && res.found === false) {
      return mirrorRead() ?? DEFAULT_LOCAL_ROUTE_MODE;
    }
    // 桥在但这次 kv_get 失败/返回非法：最近权威值优先，其次镜像
    if (lastKnown !== undefined) return lastKnown;
    return mirrorRead() ?? DEFAULT_LOCAL_ROUTE_MODE;
  }
  // 无原生桥（浏览器预览）：镜像即权威
  return mirrorRead() ?? DEFAULT_LOCAL_ROUTE_MODE;
}

/**
 * 保存路由模式：有效数据的权威来源是原生 KV（存在时），localStorage 只是镜像。
 * - 非法 mode 直接返回 false 且不写任何东西；
 * - 有原生 KV：kv_set 成功才算保存成功，记入 lastKnown 并尽力同步镜像；
 *   kv_set 失败返回 false 且不写镜像（防「界面切了没生效」）；
 * - 无原生 KV（浏览器预览）：只看 localStorage 写入是否成功。
 * 任何情况都不抛异常。
 */
export function setLocalRouteMode(mode: LocalRouteMode): boolean {
  const parsed = parseLocalRouteMode(mode);
  if (!parsed) return false;
  const fn = kvFn();
  if (fn) {
    const res = callKv<{ ok?: unknown }>(fn, "kv_set", {
      namespace: KV_NS,
      key: KV_KEY,
      value_json: JSON.stringify(parsed),
    });
    if (!res || typeof res !== "object" || res.ok !== true) return false;
    lastKnown = parsed;
    mirrorWrite(parsed);
    return true;
  }
  return mirrorWrite(parsed);
}

/** 离线判定：onLine === false 或 connection.type === "none"；未传参时取全局 navigator。 */
export function isOffline(nav?: { onLine?: boolean; connection?: { type?: string } }): boolean {
  if (nav) {
    if (nav.onLine === false) return true;
    return nav.connection?.type === "none";
  }
  try {
    if (typeof navigator === "undefined") return false;
    if (navigator.onLine === false) return true;
    const conn = (navigator as unknown as { connection?: { type?: string } }).connection;
    return conn?.type === "none";
  } catch {
    return false;
  }
}

const LOCAL_BASE_URL_RE = /^http:\/\/127\.0\.0\.1:(\d{2,5})\/v1$/;
const API_KEY_RE = /^[\x21-\x7e]{1,256}$/;
const CONTROL_CHARS_RE = /[\u0000-\u001f\u007f]/;

/**
 * 严格校验 llama_server_status 的 JSON 结果：只接受回环 HTTP 端点与无空白/控制字符的
 * apiKey，防把云端 apiKey 发去不可信地址或造成头注入。任一不满足返回 null。
 */
export function parseLocalServerStatus(raw: string): LocalServerInfo | null {
  if (typeof raw !== "string") return null;
  let data: unknown;
  try {
    data = JSON.parse(raw);
  } catch {
    return null;
  }
  if (!data || typeof data !== "object" || Array.isArray(data)) return null;
  const obj = data as Record<string, unknown>;
  if (obj.running !== true) return null;
  if (typeof obj.baseUrl !== "string") return null;
  const match = LOCAL_BASE_URL_RE.exec(obj.baseUrl);
  if (!match) return null;
  const port = Number(match[1]);
  if (!Number.isInteger(port) || port < 1024 || port > 65535) return null;
  if (typeof obj.apiKey !== "string" || !API_KEY_RE.test(obj.apiKey)) return null;
  if (typeof obj.model !== "string" || CONTROL_CHARS_RE.test(obj.model)) return null;
  const model = obj.model.trim();
  if (!model || model.length > 200) return null;
  return { baseUrl: obj.baseUrl, apiKey: obj.apiKey, model };
}

/**
 * 读取本机端点状态（只读工具 llama_server_status）。失败/ERROR/不可解析/抛错一律返回 null；
 * 永不抛异常、不打印 apiKey。
 */
export async function readLocalServerStatus(): Promise<LocalServerInfo | null> {
  try {
    const res = await execTool("llama_server_status", {});
    if (!res || !res.ok) return null;
    const text = typeof res.result === "string" ? res.result : "";
    if (/^ERROR:/i.test(text.trim())) return null;
    return parseLocalServerStatus(text);
  } catch {
    return null;
  }
}

export type LocalRouteDecision =
  | { kind: "cloud"; reason: "cloud-mode" | "auto-online" }
  | { kind: "local"; reason: "local-mode" | "offline-fallback"; server: LocalServerInfo }
  | { kind: "unavailable"; reason: "local-mode-no-server" | "auto-offline-no-server" };

/**
 * 按路由模式与本机端点状态求值本轮路由。
 * - cloud：直接云端，不读端点状态；
 * - auto + 在线：直接云端，不读端点状态；
 * - local：只走本机；未就绪返回 unavailable（隐私模式，绝不回落云端）；
 * - auto + 离线：本机就绪走本地，否则 unavailable。
 * 未知/非法 mode 按 cloud 容错。
 */
export async function resolveLocalRoute(
  mode: LocalRouteMode,
  opts: { offline: boolean; readServer?: () => Promise<LocalServerInfo | null> },
): Promise<LocalRouteDecision> {
  const normalized = parseLocalRouteMode(mode) ?? "cloud";
  if (normalized === "cloud") return { kind: "cloud", reason: "cloud-mode" };
  if (normalized === "auto" && !opts.offline) return { kind: "cloud", reason: "auto-online" };
  const readServer = opts.readServer ?? readLocalServerStatus;
  let server: LocalServerInfo | null = null;
  try {
    server = await readServer();
  } catch {
    server = null;
  }
  if (!server) {
    return normalized === "local"
      ? { kind: "unavailable", reason: "local-mode-no-server" }
      : { kind: "unavailable", reason: "auto-offline-no-server" };
  }
  return normalized === "local"
    ? { kind: "local", reason: "local-mode", server }
    : { kind: "local", reason: "offline-fallback", server };
}
