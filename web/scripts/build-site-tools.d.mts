export const COUNT_TEMPLATES: Record<string, string>;
export const PAGE_COUNT_TEMPLATES: Record<string, Record<string, number>>;
export function applyCountTemplates(html: string, total: number): string;
export function syncToolCounts(page: string, html: string, total: number): string;
export function renderToolsPage(html: string, total: number, grouped: Map<string, string[]>): string;
