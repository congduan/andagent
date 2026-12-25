/**
 * R151: 模型档案（`secure/model_profiles`）纯前端逻辑，与 Kotlin 侧
 * `ModelProfilesCodec` 保持同一套校验/掩码/选择口径。
 *
 * 安全铁律：掩码只出 `scheme://host[:port]/**`，任何 UI 文案都不展示 apiKey；
 * 档案里存的 key 只在设置页输入框（type=password）里出现，保存后立刻清空 state。
 */

export type ModelProfile = {
  nickname: string;
  model: string;
  baseUrl: string;
  apiKey: string;
};

export const MODEL_PROFILE_KV_NS = "secure";
export const MODEL_PROFILE_KV_KEY = "model_profiles";
export const MAX_MODEL_PROFILES = 20;
export const MAX_NICKNAME = 32;
export const MAX_MODEL = 120;
export const MAX_BASE_URL = 400;
export const MAX_API_KEY = 512;

function hasControl(s: string): boolean {
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x20 || c === 0x7f) return true;
  }
  return false;
}

/** 昵称：去首尾空白，1..32 字符，不含控制字符与 `/`。非法返回 null。 */
export function normalizeNickname(raw: unknown): string | null {
  if (typeof raw !== "string") return null;
  const s = raw.trim();
  if (!s || s.length > MAX_NICKNAME) return null;
  if (hasControl(s) || s.includes("/")) return null;
  return s;
}

/** 模型 id：去首尾空白，1..120 字符，不含控制字符。非法返回 null。 */
export function normalizeModel(raw: unknown): string | null {
  if (typeof raw !== "string") return null;
  const s = raw.trim();
  if (!s || s.length > MAX_MODEL) return null;
  if (hasControl(s)) return null;
  return s;
}

/** host 校验：DNS/点分/单标签只允许字母数字与 . -；IPv6 只接受方括号形式。 */
const HOST_RE = /^[A-Za-z0-9.-]+$/;
const IPV6_HOST_RE = /^\[[0-9A-Fa-f:.]+\]$/;

/**
 * 端点：http/https、有 host、拒绝 userinfo（`user:pass@host`）、去尾部 `/`。非法返回 null。
 *
 * F5: 以 Kotlin `ModelProfilesCodec.normalizeBaseUrl` 为准，把接受域收紧到同一口径——
 * WHATWG `URL` 会「修复」`https:///host`、`https:host`、`https://host\path`，而 Java `URI`
 * 对它们判 host 为空直接丢弃；若这里放行就会出现「保存成功但原生判不合法/切换 not_found」。
 */
export function normalizeBaseUrl(raw: unknown): string | null {
  if (typeof raw !== "string") return null;
  const s = raw.trim();
  if (!s || s.length > MAX_BASE_URL) return null;
  if (hasControl(s) || s.includes(" ") || s.includes("\t")) return null;
  // 反斜杠：WHATWG URL 会改写成 `/`，Java URI 直接判非法语法 → 一律拒绝。
  if (s.includes("\\")) return null;
  // 必须显式 `scheme://authority`（拒绝 `https:///host`、`https:host`、`//host`）。
  if (!/^https?:\/\/[^/?#\s]+/i.test(s)) return null;
  const schemeEnd = s.indexOf("://");
  const authority = s.slice(schemeEnd + 3).split(/[/?#]/, 1)[0];
  // 空 authority 与任何含 `@` 的 authority（含空 userinfo `https://@host`）都拒绝。
  if (!authority || authority.includes("@")) return null;
  let url: URL;
  try {
    url = new URL(s);
  } catch {
    return null;
  }
  const scheme = url.protocol.replace(/:$/, "").toLowerCase();
  if (scheme !== "http" && scheme !== "https") return null;
  if (url.username || url.password) return null;
  if (!url.hostname) return null;
  // Java `URI.getHost()` 对下划线等字符返 null（原生侧会丢弃该条目）→ 与原生同口径拒绝。
  if (!HOST_RE.test(url.hostname) && !IPV6_HOST_RE.test(url.hostname)) return null;
  // 端口范围 1..65535：WHATWG URL 对 >65535/非数字直接抛错，`:0` 两端一起拒绝。
  if (url.port && Number(url.port) === 0) return null;
  return s.replace(/\/+$/, "");
}

/** api key：非空白、无控制字符/空格、长度上限。 */
export function isValidApiKey(raw: unknown): boolean {
  if (typeof raw !== "string") return false;
  const s = raw.trim();
  if (!s || s.length > MAX_API_KEY) return false;
  if (hasControl(s) || s.includes(" ")) return false;
  return true;
}

/** 端点掩码：`scheme://host[:port]/**`；永久不含 userinfo/path/query。解析失败返回 `"**"` 或空串。 */
export function maskBaseUrl(raw: unknown): string {
  if (typeof raw !== "string") return "";
  const s = raw.trim();
  if (!s) return "";
  let url: URL;
  try {
    url = new URL(s);
  } catch {
    return "**";
  }
  const scheme = url.protocol.replace(/:$/, "").toLowerCase();
  if (scheme !== "http" && scheme !== "https") return "**";
  if (!url.hostname) return "**";
  return `${scheme}://${url.hostname}${url.port ? `:${url.port}` : ""}/**`;
}

/**
 * 解析 KV 原始值。返回 null 表示「结构损坏/含无效条目」——UI 据此禁用编辑，
 * 避免把未知配置覆盖成空数组（与 R96 `coerceEngines` 同口径）。
 * 键不存在（undefined/null）由调用方当作合法空态处理，不经过本函数。
 */
export function parseProfiles(value: unknown): ModelProfile[] | null {
  let raw: unknown = value;
  if (typeof raw === "string") {
    try {
      raw = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  // KvStore 存的是 JSON 数组本体；容错 `{profiles: [...]}` 包裹。
  if (raw && !Array.isArray(raw) && typeof raw === "object") {
    raw = (raw as Record<string, unknown>).profiles;
  }
  if (!Array.isArray(raw)) return null;
  const out: ModelProfile[] = [];
  const seen = new Set<string>();
  for (const entry of raw) {
    if (!entry || typeof entry !== "object") return null;
    const o = entry as Record<string, unknown>;
    const nickname = normalizeNickname(o.nickname);
    const model = normalizeModel(o.model);
    const baseUrl = normalizeBaseUrl(o.baseUrl);
    const apiKey = typeof o.apiKey === "string" ? o.apiKey.trim() : "";
    if (!nickname || !model || !baseUrl || !isValidApiKey(apiKey)) return null;
    const dedupe = nickname.toLowerCase();
    if (seen.has(dedupe)) return null;
    seen.add(dedupe);
    out.push({ nickname, model, baseUrl, apiKey });
    if (out.length > MAX_MODEL_PROFILES) return null;
  }
  return out;
}

export type UpsertResult =
  | { ok: true; profiles: ModelProfile[] }
  | { ok: false; error: "nickname" | "model" | "url" | "key" | "full" };

/**
 * 同键（昵称大小写不敏感）覆盖或追加。规则与 Kotlin `upsert` 对齐：
 *  - 编辑已有档案时 apiKey 留空 → 沿用旧 key；
 *  - 新档案 apiKey 必填；
 *  - 超过上限 20 条 → error "full"。
 */
export function upsertProfile(profiles: ModelProfile[], input: Partial<ModelProfile>): UpsertResult {
  const nickname = normalizeNickname(input.nickname);
  if (!nickname) return { ok: false, error: "nickname" };
  const model = normalizeModel(input.model);
  if (!model) return { ok: false, error: "model" };
  const baseUrl = normalizeBaseUrl(input.baseUrl);
  if (!baseUrl) return { ok: false, error: "url" };
  const key = nickname.toLowerCase();
  const existing = profiles.find((p) => p.nickname.toLowerCase() === key);
  const rawKey = typeof input.apiKey === "string" ? input.apiKey.trim() : "";
  let apiKey: string;
  if (rawKey) {
    if (!isValidApiKey(rawKey)) return { ok: false, error: "key" };
    apiKey = rawKey;
  } else if (existing) {
    apiKey = existing.apiKey;
  } else {
    return { ok: false, error: "key" };
  }
  const clean: ModelProfile = { nickname, model, baseUrl, apiKey };
  if (existing) {
    return { ok: true, profiles: profiles.map((p) => (p.nickname.toLowerCase() === key ? clean : p)) };
  }
  if (profiles.length >= MAX_MODEL_PROFILES) return { ok: false, error: "full" };
  return { ok: true, profiles: [...profiles, clean] };
}

export function removeProfile(profiles: ModelProfile[], nickname: string): ModelProfile[] {
  const key = nickname.trim().toLowerCase();
  return profiles.filter((p) => p.nickname.toLowerCase() !== key);
}

/**
 * 当前设置命中的档案昵称（model+baseUrl 相同，且 key 相同或当前未存 key）；无命中返回 null。
 *
 * 注意与 [isExactActive] 的口径差是有意的：这里用于 UI「使用中」标记（当前未存 key 时
 * 也算命中，提示用户这条档案对应他的 model/端点）；切换是否 alreadyActive 必须用
 * [isExactActive] 的三元组完全一致判定，否则「没有 key 的用户切到同名档案」永远拿不到 key。
 */
export function activeNickname(
  profiles: ModelProfile[],
  current: { model: string; baseUrl: string; apiKey?: string },
): string | null {
  const model = (current.model || "").trim();
  const baseUrl = normalizeBaseUrl(current.baseUrl);
  if (!model || !baseUrl) return null;
  const key = (current.apiKey || "").trim();
  const hit = profiles.find(
    (p) => p.model === model && p.baseUrl === baseUrl && (!key || p.apiKey === key),
  );
  return hit ? hit.nickname : null;
}

/**
 * 三元组完全一致（与 Kotlin `ModelProfilesCodec.isExactActive` 同口径）：model +
 * 归一 baseUrl + apiKey 三项都相同。「使用」按钮的禁用判定必须用它——若照
 * [activeNickname] 判，当前只配了 model/baseUrl、没有 key 的用户会被永久禁用「使用」，
 * 原生已支持的「用档案补回 key」路径因此不可达。
 */
export function isExactActive(
  profile: ModelProfile,
  current: { model: string; baseUrl: string; apiKey?: string },
): boolean {
  return (
    profile.model === (current.model || "").trim() &&
    profile.baseUrl === normalizeBaseUrl(current.baseUrl) &&
    profile.apiKey === (current.apiKey || "").trim()
  );
}
