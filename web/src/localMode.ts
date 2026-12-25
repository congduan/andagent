/**
 * R80④ 本地模式：给 0.5B 级端侧模型用的精简注入配置。
 * 自包含（不 import ./bridge），原生 KV 通道通过 window.AndroidBridge.kvCall 直接访问，
 * 失败时回退 localStorage 镜像，任何情况都不抛异常。
 */

export const LOCAL_MODE_TOOL_LIMIT = 20;

/** 本地模式 top-20 常用工具白名单（顺序即优先级，全部为内置工具名）。 */
export const LOCAL_MODE_TOOL_NAMES: readonly string[] = [
  "get_time",
  "device_info",
  "battery_detail",
  "clipboard_read",
  "clipboard_write",
  "notify_send",
  "calendar_list",
  "calendar_add",
  "alarm_set",
  "timer_set",
  "file_read",
  "file_write",
  "file_list",
  "file_search",
  "web_search",
  "web_read",
  "shell_exec",
  "open_settings",
  "app_list",
  "wait",
];

const KV_NS = "llm_local";
const KV_KEY = "local_mode";
const LS_KEY = "andagent.local-mode";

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

/**
 * 按白名单顺序筛选工具：只保留白名单内的 name，按白名单优先级排序，
 * 同名只保留第一个，跳过输入中缺失的白名单项，不修改入参。
 */
export function selectLocalModeTools<T extends { name: string }>(tools: T[]): T[] {
  const rank = new Map<string, number>();
  LOCAL_MODE_TOOL_NAMES.forEach((name, index) => rank.set(name, index));
  const picked = new Map<string, T>();
  for (const tool of tools) {
    if (!rank.has(tool.name) || picked.has(tool.name)) continue;
    picked.set(tool.name, tool);
  }
  return [...picked.values()]
    .sort((a, b) => (rank.get(a.name) ?? 0) - (rank.get(b.name) ?? 0))
    .slice(0, LOCAL_MODE_TOOL_LIMIT);
}

type KvGetResult = { found?: unknown; value?: unknown };

/**
 * 最近一次已知的权威值：原生 KV 读写成功时更新。
 * 用途：KV 写成功但 localStorage 镜像写失败（配额）后，若后续 kv_get 又失败，
 * 镜像仍是旧值——此时优先返回 lastKnown，避免「界面勾上了、agent 却按关闭走」。
 */
let lastKnown: boolean | undefined;

/** 仅测试用：清空模块级缓存，避免用例之间互相影响。 */
export function resetLocalModeCacheForTests(): void {
  lastKnown = undefined;
}

/** 写 localStorage 镜像；成功返回 true，任何异常（隐私模式/配额）返回 false 不抛。 */
function mirrorWrite(on: boolean): boolean {
  try {
    localStorage.setItem(LS_KEY, on ? "1" : "0");
    return true;
  } catch {
    return false;
  }
}

/** 读 localStorage 镜像；读不到或值非法（非 "1"/"0"）返回 undefined。 */
function mirrorRead(): boolean | undefined {
  try {
    const raw = localStorage.getItem(LS_KEY);
    if (raw === "1") return true;
    if (raw === "0") return false;
    return undefined;
  } catch {
    return undefined;
  }
}

/**
 * 读取本地模式开关。优先原生 KV（llm_local/local_mode），KV 值必须是布尔；
 * 桥不可用 / 调用失败 / 非法 JSON / 值非法时，依次回退 lastKnown（最近权威值）→ localStorage 镜像 → false。
 * `found:false`（KV 明确无此键）按降级口径读镜像（兼容旧 localStorage 数据）。
 * 原生读成功时尽力修复过期或写失败的镜像。
 */
export function loadLocalMode(): boolean {
  const fn = kvFn();
  if (fn) {
    const res = callKv<KvGetResult>(fn, "kv_get", {
      namespace: KV_NS,
      key: KV_KEY,
    });
    if (res && typeof res === "object" && res.found === true && typeof res.value === "boolean") {
      lastKnown = res.value;
      if (mirrorRead() !== res.value) mirrorWrite(res.value);
      return res.value;
    }
    if (res && typeof res === "object" && res.found === false) {
      return mirrorRead() ?? false;
    }
    // 桥在但这次 kv_get 失败/返回非法：最近权威值优先，其次镜像
    if (lastKnown !== undefined) return lastKnown;
    return mirrorRead() ?? false;
  }
  // 无原生桥（浏览器预览）：镜像即权威
  return mirrorRead() ?? false;
}

/**
 * 保存本地模式开关：有效数据的权威来源是原生 KV（存在时），localStorage 只是镜像。
 * - 有原生 KV：kv_set 成功才算保存成功，记入 lastKnown 并尽力同步镜像 localStorage；
 *   kv_set 失败直接返回 false，且不写镜像——否则下一回合 loadLocalMode() 仍读 KV 旧值，
 *   会出现「勾上了但没生效」。
 * - 无原生 KV（浏览器预览）：只看 localStorage 写入是否成功。
 * 任何情况都不抛异常。
 */
export function setLocalMode(on: boolean): boolean {
  const fn = kvFn();
  if (fn) {
    const res = callKv<{ ok?: unknown }>(fn, "kv_set", {
      namespace: KV_NS,
      key: KV_KEY,
      value_json: JSON.stringify(on),
    });
    if (!res || typeof res !== "object" || res.ok !== true) return false;
    lastKnown = on;
    mirrorWrite(on);
    return true;
  }
  return mirrorWrite(on);
}
