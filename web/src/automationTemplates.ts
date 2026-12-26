import templatesJson from "../../app/src/main/assets/automation/templates.json";
import { currentLanguage } from "./i18n";
import { trimWs } from "./trimWs";

interface LocalizedText {
  zh: string;
  en: string;
}

interface RawStep {
  tool: string;
  args: string;
  note: LocalizedText;
}

interface RawTemplate {
  id: string;
  category: string;
  title: LocalizedText;
  summary: LocalizedText;
  trigger: { type: string; detail: LocalizedText };
  steps: RawStep[];
  tools: string[];
  requires: { permissions: string[]; notes: LocalizedText };
  runtime: string;
  boundary: LocalizedText;
}

export interface AutomationTemplateStep {
  tool: string;
  args: string;
  note: string;
}

export interface AutomationTemplate {
  id: string;
  title: string;
  summary: string;
  trigger: { type: string; detail: string };
  steps: AutomationTemplateStep[];
  tools: string[];
  requires: { permissions: string[]; notes: string };
  runtime: string;
  boundary: string;
}

const rawTemplates: RawTemplate[] = (templatesJson as unknown as { templates?: RawTemplate[] }).templates ?? [];

export const AUTOMATION_TEMPLATE_IDS: string[] = rawTemplates.map((t) => t.id);

function normalizeLang(raw: string | undefined, fallback: string): "zh" | "en" {
  const value = trimWs(raw ?? "").toLowerCase();
  if (value.startsWith("zh")) return "zh";
  if (value.startsWith("en")) return "en";
  return trimWs(fallback).toLowerCase().startsWith("en") ? "en" : "zh";
}

function resolveLang(lang?: string): "zh" | "en" {
  return normalizeLang(lang, currentLanguage());
}

function normalizeId(raw: string | null | undefined): string {
  return trimWs(raw ?? "").toLowerCase();
}

function localize(value: LocalizedText | undefined, lang: "zh" | "en"): string {
  if (!value) return "";
  const primary = lang === "zh" ? value.zh : value.en;
  const fallback = lang === "zh" ? value.en : value.zh;
  if (primary && trimWs(primary)) return primary;
  return fallback ?? "";
}

function toTemplate(raw: RawTemplate, lang: "zh" | "en"): AutomationTemplate {
  return {
    id: raw.id,
    title: localize(raw.title, lang),
    summary: localize(raw.summary, lang),
    trigger: { type: raw.trigger.type, detail: localize(raw.trigger.detail, lang) },
    steps: raw.steps.map((s) => ({
      tool: s.tool,
      args: s.args,
      note: localize(s.note, lang),
    })),
    tools: [...raw.tools],
    requires: {
      permissions: [...raw.requires.permissions],
      notes: localize(raw.requires.notes, lang),
    },
    runtime: raw.runtime,
    boundary: localize(raw.boundary, lang),
  };
}

/** Localized templates resolved at call time so language switches take effect immediately. */
export function automationTemplates(lang?: string): AutomationTemplate[] {
  const l = resolveLang(lang);
  return rawTemplates.map((t) => toTemplate(t, l));
}

export function findAutomationTemplate(id: string, lang?: string): AutomationTemplate | undefined {
  const key = normalizeId(id);
  if (!key) return undefined;
  const raw = rawTemplates.find((t) => t.id.toLowerCase() === key);
  return raw ? toTemplate(raw, resolveLang(lang)) : undefined;
}

export function automationTemplateListJson(lang?: string): string {
  const l = resolveLang(lang);
  const templates = rawTemplates.map((raw) => ({
    id: raw.id,
    title: localize(raw.title, l),
    summary: localize(raw.summary, l),
    trigger: localize(raw.trigger.detail, l),
    tools: raw.tools,
    runtime: raw.runtime,
    requires: raw.requires.permissions.join(", ") || localize(raw.requires.notes, l),
  }));
  const note = l === "zh"
    ? "以上为模板摘要；action=detail 传 id 可获取完整 steps。模板只读、不会自动执行，需按 steps 逐个调用真实工具并提醒用户确认。"
    : "Summary only; call action=detail with an id for full steps. Templates are read-only and never execute automatically; follow the steps with real tools and ask the user to confirm.";
  return JSON.stringify({ count: templates.length, templates, note });
}

export function automationTemplateDetailJson(id: string | null | undefined, lang?: string): string {
  const l = resolveLang(lang);
  const rawId = typeof id === "string" ? id : "";
  const available = AUTOMATION_TEMPLATE_IDS.join(", ");
  if (!trimWs(rawId)) {
    return l === "en"
      ? `ERROR: action=detail requires id (available: ${available})`
      : `ERROR: action=detail 需要 id（可用：${available}）`;
  }
  const found = findAutomationTemplate(rawId, l);
  if (!found) {
    return l === "en"
      ? `ERROR: unknown template id=${rawId}; available: ${available}`
      : `ERROR: 未知模板 id=${rawId}；可用：${available}`;
  }
  return JSON.stringify(found);
}

/** Local interception used by bridge.execTool (works in browser preview without the native bridge). */
export function runAutomationTemplates(args: unknown): { ok: boolean; result: string } {
  const a = (args && typeof args === "object" ? args : {}) as Record<string, unknown>;
  const rawAction = typeof a.action === "string" ? a.action : undefined;
  const action = rawAction ? trimWs(rawAction).toLowerCase() || "list" : "list";
  const lang = typeof a.lang === "string" ? a.lang : undefined;
  const l = resolveLang(lang);
  if (action === "list") {
    return { ok: true, result: automationTemplateListJson(l) };
  }
  if (action === "detail") {
    const rawId = typeof a.id === "string" ? a.id : undefined;
    const result = automationTemplateDetailJson(rawId, l);
    return result.startsWith("ERROR:") ? { ok: false, result } : { ok: true, result };
  }
  return {
    ok: false,
    result: l === "en"
      ? `ERROR: action must be list or detail (got: ${rawAction ?? ""})`
      : `ERROR: action 只能为 list 或 detail（收到：${rawAction ?? ""}）`,
  };
}
