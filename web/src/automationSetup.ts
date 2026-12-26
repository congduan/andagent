import {
  AUTOMATION_TEMPLATE_IDS,
  automationTemplates,
  findAutomationTemplate,
  type AutomationTemplate,
} from "./automationTemplates";
import { currentLanguage } from "./i18n";
import { trimWs } from "./trimWs";

export { trimWs };

export const AUTOMATION_SETUP_NAMESPACE = "automation_templates";
export const AUTOMATION_RUNTIME_TOKENS: readonly string[] = ["CRON_TASK_ID"];

const MAX_VALUE_LENGTH = 400;
const PLACEHOLDER_RE = /<([A-Z][A-Z0-9_]*)>/g;
const KEY_RE = /^[A-Z][A-Z0-9_]*$/;
const DANGEROUS_PARAM_KEYS = new Set(["__proto__", "constructor", "prototype"]);

/** 参数键→值字典统一使用无原型对象，避免 __proto__ 等键静默丢失/污染。 */
function emptyParamMap(): Record<string, string> {
  return Object.create(null) as Record<string, string>;
}

export const AUTOMATION_SETUP_NOTE_ZH =
  "配置只保存开关与占位符参数（KV 命名空间 automation_templates），不会自动执行模板，也不会自动创建 cron/脚本；" +
  "仍需按 automation_templates detail 给出的 steps 逐项调用工具并确认。未填参数与运行时占位符（如 <CRON_TASK_ID>）会原样保留在 steps 中。" +
  "参数里不要放密码、密钥、令牌等敏感值，只放昵称、SSID、路径。";
export const AUTOMATION_SETUP_NOTE_EN =
  "Config only saves toggles and placeholder parameters (KV namespace automation_templates) and never executes templates automatically " +
  "or creates cron jobs/scripts; you still need to call tools one by one following the steps from automation_templates detail and ask the user to confirm. " +
  "Unfilled parameters and runtime placeholders (such as <CRON_TASK_ID>) are kept as-is in steps. " +
  "Do not put passwords, keys, tokens or other secrets in parameters — only nicknames, SSIDs and paths.";

export function automationSetupNote(lang?: string): string {
  return resolveSetupLang(lang) === "en" ? AUTOMATION_SETUP_NOTE_EN : AUTOMATION_SETUP_NOTE_ZH;
}

function resolveSetupLang(lang?: string): "zh" | "en" {
  const value = trimWs(lang ?? "").toLowerCase();
  if (value.startsWith("zh")) return "zh";
  if (value.startsWith("en")) return "en";
  return currentLanguage();
}

/** 从文本中按出现顺序提取 <PLACEHOLDER> 并去重。 */
export function placeholdersIn(text: string): string[] {
  const seen: string[] = [];
  PLACEHOLDER_RE.lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = PLACEHOLDER_RE.exec(text)) !== null) {
    if (!seen.includes(match[1])) seen.push(match[1]);
  }
  return seen;
}

/** 模板全部占位符（所有 step.args 按出现顺序去重）。 */
export function templatePlaceholders(tpl: AutomationTemplate): string[] {
  const seen: string[] = [];
  for (const step of tpl.steps) {
    for (const p of placeholdersIn(step.args)) {
      if (!seen.includes(p)) seen.push(p);
    }
  }
  return seen;
}

export function editablePlaceholders(tpl: AutomationTemplate): string[] {
  return templatePlaceholders(tpl).filter((p) => !AUTOMATION_RUNTIME_TOKENS.includes(p));
}

export function runtimePlaceholders(tpl: AutomationTemplate): string[] {
  return templatePlaceholders(tpl).filter((p) => AUTOMATION_RUNTIME_TOKENS.includes(p));
}

/** 键归一化：trim → 两端 < > 剥掉 → 大写。 */
export function normalizeParamKey(raw: string): string {
  let s = trimWs(raw);
  if (s.length >= 2 && s.startsWith("<") && s.endsWith(">")) s = s.slice(1, -1);
  return s.toUpperCase();
}

/** 值校验（内部先 trim）；合法返回 null，否则返回错误码。 */
export function validateParamValue(raw: string): string | null {
  const value = trimWs(raw);
  if (value.length === 0) return null;
  if (value.length > MAX_VALUE_LENGTH) return "too_long";
  for (const ch of value) {
    const code = ch.codePointAt(0) ?? 0;
    if (code < 0x20 || code === 0x7f) return "bad_chars";
    if (ch === "<" || ch === ">" || ch === "'" || ch === '"' || ch === "\\" || ch === "`" || ch === "$") {
      return "bad_chars";
    }
  }
  return null;
}

export interface ParamError {
  key: string;
  code: string;
}

export interface ValidateParamsResult {
  ok: boolean;
  normalized: Record<string, string>;
  errors: ParamError[];
}

/**
 * 整批校验。normalized 包含全部合法键的 trim 后值（空字符串表示删除该键）。
 * 任何键非法则 ok=false，调用方不得做部分写入。
 */
export function validateParams(
  tpl: AutomationTemplate,
  params: Record<string, string>,
): ValidateParamsResult {
  const editable = editablePlaceholders(tpl);
  const normalized = emptyParamMap();
  const errors: ParamError[] = [];
  for (const [rawKey, rawValue] of Object.entries(params)) {
    const key = normalizeParamKey(rawKey);
    if (!KEY_RE.test(key)) {
      errors.push({ key, code: "bad_key_format" });
      continue;
    }
    if (AUTOMATION_RUNTIME_TOKENS.includes(key)) {
      errors.push({ key, code: "runtime_key" });
      continue;
    }
    if (!editable.includes(key)) {
      errors.push({ key, code: "unknown_key" });
      continue;
    }
    const value = typeof rawValue === "string" ? trimWs(rawValue) : "";
    const code = validateParamValue(value);
    if (code) {
      errors.push({ key, code });
      continue;
    }
    normalized[key] = value;
  }
  return { ok: errors.length === 0, normalized, errors };
}

export interface AutomationConfig {
  enabled: boolean;
  params: Record<string, string>;
  updatedAt: number;
}

export function defaultAutomationConfig(): AutomationConfig {
  return { enabled: false, params: {}, updatedAt: 0 };
}

/** 宽容解析：损坏/非法 JSON 一律回落默认配置。 */
export function parseAutomationConfig(raw: string | null | undefined): AutomationConfig {
  if (!raw || trimWs(raw).length === 0) return defaultAutomationConfig();
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return defaultAutomationConfig();
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return defaultAutomationConfig();
  }
  const obj = parsed as Record<string, unknown>;
  const enabled = typeof obj.enabled === "boolean" ? obj.enabled : false;
  const params = emptyParamMap();
  if (obj.params && typeof obj.params === "object" && !Array.isArray(obj.params)) {
    for (const [k, v] of Object.entries(obj.params as Record<string, unknown>)) {
      if (DANGEROUS_PARAM_KEYS.has(k)) continue;
      if (typeof v === "string" && v.length > 0) params[k] = v;
    }
  }
  const updatedAt =
    typeof obj.updatedAt === "number" && Number.isFinite(obj.updatedAt) && obj.updatedAt >= 0
      ? obj.updatedAt
      : 0;
  return { enabled, params, updatedAt };
}

export function encodeAutomationConfig(cfg: AutomationConfig): string {
  return JSON.stringify({
    enabled: cfg.enabled === true,
    params: cfg.params ?? {},
    updatedAt: cfg.updatedAt ?? 0,
  });
}

export interface AppliedStep {
  tool: string;
  args: string;
  pending: string[];
}

export interface ApplyResult {
  steps: AppliedStep[];
  missing: string[];
  runtime: string[];
  error?: string;
}

export interface SanitizedParams {
  filled: Record<string, string>;
  invalid: ParamError[];
}

/**
 * R119② 必修④: 只保留可编辑占位符键且值经 validateParamValue 校验后仍合法的参数。
 * 非法旧值（例如经通用 kv_set 绕过写入）不进入 filled，列入 invalid。
 */
export function sanitizeFilledParams(
  tpl: AutomationTemplate,
  params: Record<string, string>,
): SanitizedParams {
  const filled = emptyParamMap();
  const invalid: ParamError[] = [];
  for (const key of editablePlaceholders(tpl)) {
    const raw = params[key];
    if (typeof raw !== "string") continue;
    const value = trimWs(raw);
    if (value.length === 0) continue;
    const code = validateParamValue(value);
    if (code) {
      invalid.push({ key, code });
      continue;
    }
    filled[key] = value;
  }
  return { filled, invalid };
}

function invalidStoredParamsMessage(invalid: ParamError[], lang: "zh" | "en"): string {
  return invalid
    .map((e) =>
      lang === "en"
        ? `stored value for <${e.key}> is invalid (${e.code}); please re-save it`
        : `参数 <${e.key}> 的已保存值非法（${e.code}），请重新保存该参数`,
    )
    .join("; ");
}

/** 仅替换 step.args 字符串里的已填可编辑占位符；未填与运行时占位符保持原样并列入 pending。 */
export function applyAutomationParams(
  tpl: AutomationTemplate,
  params: Record<string, string>,
): ApplyResult {
  return applyAutomationParamsWithLang(tpl, params, currentLanguage());
}

function applyAutomationParamsWithLang(
  tpl: AutomationTemplate,
  params: Record<string, string>,
  lang: "zh" | "en",
): ApplyResult {
  const editable = editablePlaceholders(tpl);
  const sanitized = sanitizeFilledParams(tpl, params);
  const filled = sanitized.filled;
  const runtime = runtimePlaceholders(tpl);
  const missing = editable.filter((key) => !filled[key]);
  if (sanitized.invalid.length > 0) {
    return {
      steps: [],
      missing,
      runtime,
      error: invalidStoredParamsMessage(sanitized.invalid, lang),
    };
  }
  const steps: AppliedStep[] = [];
  for (let idx = 0; idx < tpl.steps.length; idx++) {
    const step = tpl.steps[idx];
    const phs = placeholdersIn(step.args);
    let out = step.args;
    for (const p of phs) {
      if (AUTOMATION_RUNTIME_TOKENS.includes(p)) continue;
      const value = filled[p];
      if (typeof value === "string" && value.length > 0) {
        out = out.split(`<${p}>`).join(value);
      }
    }
    const pending = phs.filter((p) => AUTOMATION_RUNTIME_TOKENS.includes(p) || !filled[p]);
    let parsed: unknown;
    try {
      parsed = JSON.parse(out);
    } catch {
      parsed = undefined;
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      const error = lang === "en"
        ? `step ${idx + 1} (${step.tool}) is not a valid JSON object after placeholder substitution`
        : `第 ${idx + 1} 步（${step.tool}）替换占位符后不是合法 JSON 对象`;
      return { steps, missing, runtime, error };
    }
    steps.push({ tool: step.tool, args: out, pending });
  }
  return { steps, missing, runtime };
}

function storageKey(id: string): string {
  return `andagent.${AUTOMATION_SETUP_NAMESPACE}.${id}`;
}

function readStoredConfig(id: string): AutomationConfig {
  try {
    if (typeof localStorage === "undefined") return defaultAutomationConfig();
    return parseAutomationConfig(localStorage.getItem(storageKey(id)));
  } catch {
    return defaultAutomationConfig();
  }
}

function writeStoredConfig(id: string, cfg: AutomationConfig): boolean {
  try {
    if (typeof localStorage === "undefined") return false;
    localStorage.setItem(storageKey(id), encodeAutomationConfig(cfg));
    return true;
  } catch {
    return false;
  }
}

function storageUnavailableMessage(lang: "zh" | "en"): string {
  return lang === "en" ? "local storage unavailable, config was not saved" : "本地存储不可用，配置未保存";
}

function validationErrorMessage(
  tpl: AutomationTemplate,
  errors: ParamError[],
  lang: "zh" | "en",
): string {
  const editable = editablePlaceholders(tpl);
  const available = editable.length > 0 ? editable.join(", ") : lang === "en" ? "none" : "无";
  const parts = errors.map((e) => {
    switch (e.code) {
      case "bad_key_format":
        return lang === "en"
          ? `invalid parameter key format: ${e.key} (use uppercase letters, digits and underscore, starting with a letter)`
          : `参数键格式非法：${e.key}（只允许大写字母、数字和下划线，且以字母开头）`;
      case "runtime_key":
        return lang === "en"
          ? `parameter key ${e.key} is a runtime placeholder filled automatically and cannot be configured`
          : `参数键 ${e.key} 是运行时占位符，由工具自动填入，不可配置`;
      case "unknown_key":
        return lang === "en"
          ? `unknown parameter key ${e.key} for template ${tpl.id} (available: ${available})`
          : `参数键 ${e.key} 不属于模板 ${tpl.id}（可用：${available}）`;
      case "too_long":
        return lang === "en"
          ? `parameter value too long: ${e.key} (max ${MAX_VALUE_LENGTH} characters)`
          : `参数值过长：${e.key}（最多 ${MAX_VALUE_LENGTH} 字符）`;
      case "bad_chars":
        return lang === "en"
          ? `parameter value contains forbidden characters: ${e.key} (no < > ' " \\ \` $ or control characters)`
          : `参数值含禁用字符：${e.key}（禁止 < > ' " \\ \` $ 和控制字符）`;
      default:
        return e.code;
    }
  });
  return "ERROR: " + parts.join("; ");
}

function detailPayload(tpl: AutomationTemplate, cfg: AutomationConfig, lang: "zh" | "en") {
  const all = templatePlaceholders(tpl);
  const editable = editablePlaceholders(tpl);
  const sanitized = sanitizeFilledParams(tpl, cfg.params);
  const filled = sanitized.filled;
  const missing = editable.filter((key) => !filled[key]);
  const pending = all.filter(
    (key) => AUTOMATION_RUNTIME_TOKENS.includes(key) || !filled[key],
  );
  const fields = all.map((key) => {
    const runtime = AUTOMATION_RUNTIME_TOKENS.includes(key);
    const isFilled = !runtime && Boolean(filled[key]);
    return { key, runtime, filled: isFilled, value: isFilled ? filled[key] : "" };
  });
  return {
    id: tpl.id,
    title: tpl.title,
    enabled: cfg.enabled,
    params: filled,
    updatedAt: cfg.updatedAt,
    fields,
    missing,
    pending,
    invalidParams: sanitized.invalid,
    note: automationSetupNote(lang),
  };
}

function readEnabledArg(value: unknown): boolean | undefined {
  if (typeof value === "boolean") return value;
  if (typeof value === "string") {
    const s = trimWs(value);
    if (s === "") return undefined;
    return s.toLowerCase() === "true" || s === "1";
  }
  return undefined;
}

export interface RunAutomationConfigOptions {
  now?: () => number;
  lang?: string;
}

/** 浏览器预览/测试用的本地镜像：与原生 AutomationSetupTool 行为、输出字段、错误文案一致。 */
export function runAutomationTemplateConfigLocal(
  args: unknown,
  opts?: RunAutomationConfigOptions,
): { ok: boolean; result: string } {
  const a = (args && typeof args === "object" ? args : {}) as Record<string, unknown>;
  const rawAction = typeof a.action === "string" ? a.action : undefined;
  const action = rawAction ? trimWs(rawAction).toLowerCase() || "list" : "list";
  const langArg = typeof a.lang === "string" && trimWs(a.lang) ? a.lang : opts?.lang;
  const lang = resolveSetupLang(langArg);
  const now = opts?.now ?? (() => Date.now());
  const fail = (message: string) => ({ ok: false, result: "ERROR: " + message });
  const available = AUTOMATION_TEMPLATE_IDS.join(", ");

  if (action === "list") {
    const templates = automationTemplates(lang).map((tpl) => {
      const cfg = readStoredConfig(tpl.id);
      const editable = editablePlaceholders(tpl);
      const sanitized = sanitizeFilledParams(tpl, cfg.params);
      const filled = sanitized.filled;
      const missing = editable.filter((key) => !filled[key]);
      return {
        id: tpl.id,
        title: tpl.title,
        enabled: cfg.enabled,
        filled: Object.keys(filled).length,
        editable: editable.length,
        missing,
        params: filled,
        updatedAt: cfg.updatedAt,
        invalidParams: sanitized.invalid,
      };
    });
    return {
      ok: true,
      result: JSON.stringify({
        count: templates.length,
        templates,
        note: automationSetupNote(lang),
      }),
    };
  }

  if (action !== "get" && action !== "set" && action !== "enable" && action !== "disable" && action !== "preview") {
    return fail(
      lang === "en"
        ? `action must be list/get/set/enable/disable/preview (got: ${rawAction ?? ""})`
        : `action 只能为 list/get/set/enable/disable/preview（收到：${rawAction ?? ""}）`,
    );
  }

  const rawId = typeof a.id === "string" ? a.id : undefined;
  if (!rawId || !trimWs(rawId)) {
    return fail(
      lang === "en"
        ? `action=${action} requires id (available: ${available})`
        : `action=${action} 需要 id（可用：${available}）`,
    );
  }
  const tpl = findAutomationTemplate(rawId, lang);
  if (!tpl) {
    return fail(
      lang === "en"
        ? `unknown template id=${rawId}; available: ${available}`
        : `未知模板 id=${rawId}；可用：${available}`,
    );
  }

  if (action === "get") {
    return {
      ok: true,
      result: JSON.stringify(detailPayload(tpl, readStoredConfig(tpl.id), lang)),
    };
  }

  if (action === "enable" || action === "disable") {
    const existing = readStoredConfig(tpl.id);
    const cfg: AutomationConfig = {
      enabled: action === "enable",
      params: existing.params,
      updatedAt: now(),
    };
    if (!writeStoredConfig(tpl.id, cfg)) return fail(storageUnavailableMessage(lang));
    return {
      ok: true,
      result: JSON.stringify({
        ...detailPayload(tpl, cfg, lang),
        status: action === "enable" ? "enabled" : "disabled",
      }),
    };
  }

  if (action === "preview") {
    const cfg = readStoredConfig(tpl.id);
    const sanitized = sanitizeFilledParams(tpl, cfg.params);
    if (sanitized.invalid.length > 0) {
      return fail(invalidStoredParamsMessage(sanitized.invalid, lang));
    }
    const applied = applyAutomationParamsWithLang(tpl, sanitized.filled, lang);
    if (applied.error) return fail(applied.error);
    return {
      ok: true,
      result: JSON.stringify({
        id: tpl.id,
        title: tpl.title,
        enabled: cfg.enabled,
        missing: applied.missing,
        runtime: applied.runtime,
        steps: applied.steps,
        invalidParams: sanitized.invalid,
        note: automationSetupNote(lang),
      }),
    };
  }

  // action === "set"
  const rawParamsJson = a.params_json;
  const inputParams = emptyParamMap();
  if (
    rawParamsJson !== undefined &&
    rawParamsJson !== null &&
    !(typeof rawParamsJson === "string" && trimWs(rawParamsJson) === "")
  ) {
    if (typeof rawParamsJson !== "string") {
      return fail(
        lang === "en"
          ? 'params_json must be a JSON object string ({"KEY":"value"})'
          : 'params_json 必须是 JSON 对象字符串（{"KEY":"value"}）',
      );
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(rawParamsJson);
    } catch {
      return fail(
        lang === "en"
          ? 'params_json must be a JSON object string ({"KEY":"value"})'
          : 'params_json 必须是 JSON 对象字符串（{"KEY":"value"}）',
      );
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return fail(
        lang === "en"
          ? 'params_json must be a JSON object string ({"KEY":"value"})'
          : 'params_json 必须是 JSON 对象字符串（{"KEY":"value"}）',
      );
    }
    for (const [k, v] of Object.entries(parsed as Record<string, unknown>)) {
      if (typeof v !== "string") {
        return fail(
          lang === "en"
            ? `all params_json values must be strings (key: ${k})`
            : `params_json 的所有值必须是字符串（键：${k}）`,
        );
      }
      inputParams[k] = v;
    }
  }
  const validation = validateParams(tpl, inputParams);
  if (!validation.ok) return fail(validationErrorMessage(tpl, validation.errors, lang).replace(/^ERROR:\s*/, ""));
  const existing = readStoredConfig(tpl.id);
  const sanitizedExisting = sanitizeFilledParams(tpl, existing.params);
  const merged = emptyParamMap();
  for (const [key, value] of Object.entries(sanitizedExisting.filled)) {
    merged[key] = value;
  }
  for (const [key, value] of Object.entries(validation.normalized)) {
    if (value === "") delete merged[key];
    else merged[key] = value;
  }
  const enabledArg = readEnabledArg(a.enabled);
  const cfg: AutomationConfig = {
    enabled: enabledArg ?? existing.enabled,
    params: merged,
    updatedAt: now(),
  };
  if (!writeStoredConfig(tpl.id, cfg)) return fail(storageUnavailableMessage(lang));
  return {
    ok: true,
    result: JSON.stringify({
      ...detailPayload(tpl, cfg, lang),
      status: "saved",
    }),
  };
}
