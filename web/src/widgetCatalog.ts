import catalogJson from "../../app/src/main/assets/widget/catalog.json";
import templatesJson from "../../app/src/main/assets/widget/templates.json";
import { currentLanguage } from "./i18n";

interface LocalizedText {
  zh?: string;
  en?: string;
}
type MaybeLocalized = string | LocalizedText;

interface RawTemplate {
  id: string;
  name: MaybeLocalized;
  summary: MaybeLocalized;
  category: string;
  spec: unknown;
}

interface CatalogLimits {
  maxNodes: number;
  maxDepth: number;
  maxSources: number;
  maxSourceFields: number;
  maxTextChars: number;
  maxValueChars: number;
  maxJsonBytes: number;
  maxScriptChars: number;
  maxClickChars: number;
  padding: [number, number];
  nodePadding: [number, number];
  textSize: [number, number];
  maxLines: [number, number];
  spacing: [number, number];
  progress: [number, number];
  nodeHeight: [number, number];
  nameChars: [number, number];
}

interface CatalogDoc {
  limits: CatalogLimits;
  spec: { schema: unknown; note: LocalizedText };
  root: { allowed: string[]; note: LocalizedText };
  nodes: Record<string, { schema: unknown; bindings: string[]; note: LocalizedText }>;
  bindings: Record<string, { requires?: string[]; note: LocalizedText }>;
  sources: Record<string, { schema: unknown; note: LocalizedText }>;
  visibleIf: { schema: unknown; note: LocalizedText };
  deviceFacts: Record<string, string[]>;
  rules: LocalizedText[];
}

export interface WidgetTemplate {
  id: string;
  name: string;
  summary: string;
  category: string;
  spec: unknown;
  specJson: string;
}

const catalog = catalogJson as unknown as CatalogDoc;
const rawTemplates: RawTemplate[] = ((templatesJson as unknown as { templates?: RawTemplate[] }).templates ?? []);

function normalizeLang(lang: string): "zh" | "en" {
  return lang.toLowerCase().startsWith("zh") ? "zh" : "en";
}

function localize(value: MaybeLocalized | undefined, lang: string): string {
  if (typeof value === "string") return value;
  if (!value) return "";
  const l = normalizeLang(lang);
  const primary = l === "zh" ? value.zh : value.en;
  const fallback = l === "zh" ? value.en : value.zh;
  if (primary && primary.trim()) return primary;
  return fallback ?? "";
}

function toTemplate(raw: RawTemplate, lang: string): WidgetTemplate {
  return {
    id: raw.id,
    name: localize(raw.name, lang),
    summary: localize(raw.summary, lang),
    category: raw.category,
    spec: raw.spec,
    specJson: JSON.stringify(raw.spec, null, 2),
  };
}

/** Localized templates resolved at call time so language switches take effect immediately. */
export function widgetTemplates(): WidgetTemplate[] {
  const lang = currentLanguage();
  return rawTemplates.map((t) => toTemplate(t, lang));
}

export function findWidgetTemplate(id: string): WidgetTemplate | undefined {
  const key = id.trim().toLowerCase();
  if (!key) return undefined;
  const raw = rawTemplates.find((t) => t.id.toLowerCase() === key);
  return raw ? toTemplate(raw, currentLanguage()) : undefined;
}

export function widgetCatalogText(lang?: "zh" | "en"): string {
  const l = normalizeLang(lang ?? currentLanguage());
  const c = catalog;
  const lim = c.limits;
  const lines: string[] = [];
  lines.push("WidgetSpec v3 catalog");
  lines.push(
    `limits: nodes<=${lim.maxNodes} depth<=${lim.maxDepth} sources<=${lim.maxSources} ` +
      `json<=${lim.maxJsonBytes}B text<=${lim.maxTextChars} value<=${lim.maxValueChars} ` +
      `script<=${lim.maxScriptChars} fields<=${lim.maxSourceFields} click<=${lim.maxClickChars} ` +
      `padding<=${lim.padding[1]} nodePadding<=${lim.nodePadding[1]} ` +
      `textSize=${lim.textSize[0]}..${lim.textSize[1]} maxLines=${lim.maxLines[0]}..${lim.maxLines[1]} ` +
      `spacing=${lim.spacing[0]}..${lim.spacing[1]} progress=${lim.progress[0]}..${lim.progress[1]} ` +
      `nodeHeight=${lim.nodeHeight[0]}..${lim.nodeHeight[1]} name=${lim.nameChars[0]}..${lim.nameChars[1]}`,
  );
  lines.push(`spec: ${JSON.stringify(c.spec.schema)}`);
  lines.push(`root: ${c.root.allowed.join("|")} — ${localize(c.root.note, l)}`);
  lines.push("nodes:");
  for (const [name, node] of Object.entries(c.nodes)) {
    lines.push(`${name}: ${JSON.stringify(node.schema)} — ${localize(node.note, l)}`);
  }
  const bindingParts = Object.entries(c.bindings).map(([name, binding]) => {
    const suffix = name === "COUNTDOWN"
      ? " needs targetDate=YYYY-MM-DD"
      : name === "DATA"
        ? " needs source+field (+fallback)"
        : "";
    return `${name}${suffix} — ${localize(binding.note, l)}`;
  });
  lines.push(`bindings: ${bindingParts.join("; ")}`);
  const sourceParts = Object.entries(c.sources).map(
    ([name, source]) => `${name}: ${JSON.stringify(source.schema)} — ${localize(source.note, l)}`,
  );
  lines.push(`sources: ${sourceParts.join("; ")}`);
  lines.push(`visibleIf: ${JSON.stringify(c.visibleIf.schema)}`);
  const factParts = Object.entries(c.deviceFacts).map(([name, fields]) => `${name}=${fields.join(",")}`);
  lines.push(`deviceFacts: ${factParts.join("; ")}`);
  lines.push("rules:");
  for (const rule of c.rules) lines.push(`- ${localize(rule, l)}`);
  return lines.join("\n");
}

export function widgetTemplateIndexText(lang?: "zh" | "en"): string {
  const l = normalizeLang(lang ?? currentLanguage());
  const header = l === "zh"
    ? `内置模板共 ${rawTemplates.length} 个（widget_generate({template:"<id>"}) 获取完整 JSON）：`
    : `Built-in templates (${rawTemplates.length}) — call widget_generate({template:"<id>"}) for full JSON:`;
  const lines = [header];
  const sep = l === "zh" ? "：" : ": ";
  for (const t of rawTemplates) {
    lines.push(`- ${t.id} — ${localize(t.name, l)}${sep}${localize(t.summary, l)}`);
  }
  return lines.join("\n");
}
