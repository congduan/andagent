import { useEffect, useMemo, useRef, useState } from "react";
import { execTool } from "./bridge";
import { automationTemplates, type AutomationTemplate } from "./automationTemplates";
import {
  AUTOMATION_RUNTIME_TOKENS,
  editablePlaceholders,
  runtimePlaceholders,
  trimWs,
  validateParams,
} from "./automationSetup";
import { useI18n } from "./i18n";

type TemplateConfig = { enabled: boolean; params: Record<string, string>; updatedAt: number };
type SaveMessage = { kind: "saved" | "error"; text: string };
type PendingState = { saving?: boolean; toggling?: boolean };

const DANGEROUS_PARAM_KEYS = new Set(["__proto__", "constructor", "prototype"]);

function defaultConfig(): TemplateConfig {
  return { enabled: false, params: {}, updatedAt: 0 };
}

/** R119② 必修③: 读取响应里的 params 拷贝到无原型对象并忽略危险键。 */
function copyParams(raw: unknown): Record<string, string> {
  const out = Object.create(null) as Record<string, string>;
  if (raw && typeof raw === "object" && !Array.isArray(raw)) {
    for (const [k, v] of Object.entries(raw as Record<string, unknown>)) {
      if (DANGEROUS_PARAM_KEYS.has(k)) continue;
      if (typeof v === "string" && v.length > 0) out[k] = v;
    }
  }
  return out;
}

function cleanError(raw: string): string {
  return raw.replace(/^ERROR:\s*/i, "").replace(/\s+/g, " ").trim().slice(0, 300);
}

function isError(result: string): boolean {
  return /^ERROR:/i.test(result.trim());
}

export function AutomationTemplatesPage() {
  const { t, language } = useI18n();
  const templates = useMemo(() => automationTemplates(language), [language]);

  const [configs, setConfigs] = useState<Record<string, TemplateConfig>>({});
  const [drafts, setDrafts] = useState<Record<string, Record<string, string>>>({});
  const [paramErrors, setParamErrors] = useState<Record<string, Record<string, string>>>({});
  const [saveMessages, setSaveMessages] = useState<Record<string, SaveMessage | undefined>>({});
  const [toggleErrors, setToggleErrors] = useState<Record<string, string | undefined>>({});
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loaded, setLoaded] = useState(false);
  const [pending, setPending] = useState<Record<string, PendingState>>({});

  const loadSeq = useRef(0);

  // R119② 必修（二轮）: 只有成功读取配置后才置 loaded=true；读取失败保持禁用并可重试，
  // 避免「读取失败 → 空草稿 → 保存全部空键」误删已有参数。
  async function load(): Promise<void> {
    const seq = ++loadSeq.current;
    setLoadError(null);
    try {
      const res = await execTool("automation_template_config", { action: "list" });
      if (seq !== loadSeq.current) return;
      if (!res.ok || isError(res.result)) {
        setLoadError(cleanError(res.result));
        return;
      }
      const parsed = JSON.parse(res.result) as {
        templates?: Array<{
          id?: string;
          enabled?: boolean;
          params?: Record<string, string>;
          updatedAt?: number;
        }>;
      };
      const nextConfigs: Record<string, TemplateConfig> = {};
      const nextDrafts: Record<string, Record<string, string>> = {};
      const currentTemplates = automationTemplates();
      for (const tpl of currentTemplates) {
        const item = parsed.templates?.find((x) => x.id === tpl.id);
        const params = copyParams(item?.params);
        nextConfigs[tpl.id] = {
          enabled: item?.enabled === true,
          params,
          updatedAt: typeof item?.updatedAt === "number" ? item.updatedAt : 0,
        };
        const draft: Record<string, string> = {};
        for (const key of editablePlaceholders(tpl)) draft[key] = params[key] ?? "";
        nextDrafts[tpl.id] = draft;
      }
      setConfigs(nextConfigs);
      setDrafts(nextDrafts);
      setLoaded(true);
    } catch (e) {
      if (seq !== loadSeq.current) return;
      setLoadError(cleanError(e instanceof Error ? e.message : String(e)));
    }
  }

  useEffect(() => {
    void load();
    return () => {
      loadSeq.current++;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const paramLabel = (key: string): string => {
    const k = `autoParam${key}` as Parameters<typeof t>[0];
    const value = t(k);
    return value || key;
  };
  const paramHint = (key: string): string => {
    const k = `autoParamHint${key}` as Parameters<typeof t>[0];
    return t(k) || "";
  };
  const errorLabel = (code: string): string => {
    switch (code) {
      case "unknown_key":
        return t("automationErrUnknownKey");
      case "runtime_key":
        return t("automationErrRuntimeKey");
      case "too_long":
        return t("automationErrTooLong");
      case "bad_chars":
        return t("automationErrBadChars");
      case "bad_key_format":
      default:
        return t("automationErrBadKey");
    }
  };

  const configOf = (id: string): TemplateConfig => configs[id] ?? defaultConfig();
  const draftOf = (tpl: AutomationTemplate): Record<string, string> => {
    const existing = drafts[tpl.id];
    if (existing) return existing;
    const out: Record<string, string> = {};
    for (const key of editablePlaceholders(tpl)) out[key] = "";
    return out;
  };

  async function toggle(tpl: AutomationTemplate, next: boolean): Promise<void> {
    if (!loaded) return;
    const id = tpl.id;
    setPending((prev) => ({ ...prev, [id]: { ...prev[id], toggling: true } }));
    setToggleErrors((prev) => ({ ...prev, [id]: undefined }));
    try {
      const res = await execTool("automation_template_config", {
        action: next ? "enable" : "disable",
        id,
      });
      if (!res.ok || isError(res.result)) {
        setToggleErrors((prev) => ({
          ...prev,
          [id]: `${t("automationToggleFailed")}: ${cleanError(res.result)}`,
        }));
        return;
      }
      const parsed = JSON.parse(res.result) as {
        enabled?: boolean;
        params?: Record<string, string>;
        updatedAt?: number;
      };
      const params = copyParams(parsed.params);
      setConfigs((prev) => ({
        ...prev,
        [id]: {
          enabled: parsed.enabled === true,
          params,
          updatedAt: typeof parsed.updatedAt === "number" ? parsed.updatedAt : 0,
        },
      }));
    } catch (e) {
      setToggleErrors((prev) => ({
        ...prev,
        [id]: `${t("automationToggleFailed")}: ${cleanError(e instanceof Error ? e.message : String(e))}`,
      }));
    } finally {
      setPending((prev) => ({ ...prev, [id]: { ...prev[id], toggling: false } }));
    }
  }

  async function save(tpl: AutomationTemplate): Promise<void> {
    if (!loaded) return;
    const id = tpl.id;
    const editable = editablePlaceholders(tpl);
    const draft = draftOf(tpl);
    const draftSnapshot: Record<string, string> = {};
    const params: Record<string, string> = {};
    for (const key of editable) {
      const raw = draft[key] ?? "";
      draftSnapshot[key] = raw;
      params[key] = trimWs(raw);
    }
    const validation = validateParams(tpl, params);
    if (!validation.ok) {
      const errors: Record<string, string> = {};
      for (const e of validation.errors) errors[e.key] = e.code;
      setParamErrors((prev) => ({ ...prev, [id]: errors }));
      setSaveMessages((prev) => ({ ...prev, [id]: undefined }));
      return;
    }
    setParamErrors((prev) => ({ ...prev, [id]: {} }));
    setPending((prev) => ({ ...prev, [id]: { ...prev[id], saving: true } }));
    setSaveMessages((prev) => ({ ...prev, [id]: undefined }));
    try {
      const res = await execTool("automation_template_config", {
        action: "set",
        id,
        params_json: JSON.stringify(params),
      });
      if (!res.ok || isError(res.result)) {
        setSaveMessages((prev) => ({
          ...prev,
          [id]: {
            kind: "error",
            text: `${t("automationSaveFailed")}: ${cleanError(res.result)}`,
          },
        }));
        return;
      }
      const parsed = JSON.parse(res.result) as {
        enabled?: boolean;
        params?: Record<string, string>;
        updatedAt?: number;
      };
      const stored = copyParams(parsed.params);
      setConfigs((prev) => ({
        ...prev,
        [id]: {
          enabled: parsed.enabled === true,
          params: stored,
          updatedAt: typeof parsed.updatedAt === "number" ? parsed.updatedAt : 0,
        },
      }));
      const nextDraft: Record<string, string> = {};
      for (const key of editable) nextDraft[key] = stored[key] ?? "";
      setDrafts((prev) => {
        const current = prev[id];
        const unchanged =
          current === undefined ||
          editable.every((key) => (current[key] ?? "") === draftSnapshot[key]);
        if (!unchanged) return prev;
        return { ...prev, [id]: nextDraft };
      });
      setSaveMessages((prev) => ({ ...prev, [id]: { kind: "saved", text: t("automationSaved") } }));
    } catch (e) {
      setSaveMessages((prev) => ({
        ...prev,
        [id]: {
          kind: "error",
          text: `${t("automationSaveFailed")}: ${cleanError(e instanceof Error ? e.message : String(e))}`,
        },
      }));
    } finally {
      setPending((prev) => ({ ...prev, [id]: { ...prev[id], saving: false } }));
    }
  }

  return (
    <div className="shutter-page">
      <div className="settings-card shutter-tip">{t("automationTemplatesNote")}</div>
      {!loaded && loadError === null && (
        <div className="settings-card shutter-tip" role="status">{t("automationLoading")}</div>
      )}
      {loadError !== null && (
        <div className="settings-card shutter-error" role="alert">
          <div className="shutter-error-head">{t("automationLoadFailed")}</div>
          <div className="shutter-error-reason">{loadError || t("automationLoadFailed")}</div>
          <div className="settings-card-actions">
            <button type="button" className="btn-primary" onClick={() => void load()}>
              {t("retryMessage")}
            </button>
          </div>
        </div>
      )}
      {templates.map((tpl) => {
        const cfg = configOf(tpl.id);
        const draft = draftOf(tpl);
        const editable = editablePlaceholders(tpl);
        const runtime = runtimePlaceholders(tpl);
        const missing = editable.filter((key) => !cfg.params[key]);
        const errors = paramErrors[tpl.id] ?? {};
        const saveMessage = saveMessages[tpl.id];
        const toggleError = toggleErrors[tpl.id];
        const busy = Boolean(pending[tpl.id]?.saving || pending[tpl.id]?.toggling);
        const runtimeLabel = tpl.runtime === "semi_auto"
          ? t("automationRuntimeSemiAuto")
          : t("automationRuntimePollOnly");
        const triggerLabel = tpl.trigger.type === "sys_event"
          ? t("automationTriggerSysEvent")
          : t("automationTriggerCronPoll");
        return (
          <section key={tpl.id} className="settings-card" aria-label={tpl.title}>
            <div className="shutter-meta-row">
              <strong className="shutter-meta-value">{tpl.title}</strong>
              <span className="chip">{runtimeLabel}</span>
            </div>
            <div className="shutter-meta-row">
              <span className="shutter-meta-key">{tpl.id}</span>
              <label style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
                <input
                  type="checkbox"
                  role="switch"
                  aria-label={tpl.title}
                  checked={cfg.enabled}
                  disabled={!loaded || busy}
                  onChange={(e) => void toggle(tpl, e.target.checked)}
                />
                <span>{cfg.enabled ? "ON" : "OFF"}</span>
              </label>
            </div>
            {toggleError && (
              <div className="shutter-error-reason" role="alert">{toggleError}</div>
            )}

            <div className="settings-section-title">{t("automationTriggerLabel")}</div>
            <div className="shutter-meta-row">
              <span className="chip">{triggerLabel}</span>
              <span>{tpl.trigger.detail}</span>
            </div>
            <div className="settings-section-title">{t("automationStepsLabel")}</div>
            <div className="shutter-meta-value">{tpl.steps.map((s) => s.tool).join(" → ")}</div>

            <div className="settings-section-title">{t("automationPermissionsLabel")}</div>
            {tpl.requires.permissions.length > 0 && (
              <div className="shutter-meta-row">
                {tpl.requires.permissions.map((p) => (
                  <span key={p} className="chip">{p}</span>
                ))}
              </div>
            )}
            <div className="shutter-tip">{tpl.requires.notes}</div>

            <div className="settings-section-title">{t("automationParamsLabel")}</div>
            {editable.length === 0 ? (
              <div className="shutter-tip">{t("automationNoParams")}</div>
            ) : (
              <>
                {editable.map((key) => (
                  <label key={key} className="field" style={{ display: "block", marginBottom: 8 }}>
                    <span>{paramLabel(key)}</span>
                    <input
                      type="text"
                      aria-label={paramLabel(key)}
                      placeholder={paramHint(key)}
                      value={draft[key] ?? ""}
                      disabled={!loaded || busy}
                      onChange={(e) => {
                        const value = e.target.value;
                        setDrafts((prev) => ({
                          ...prev,
                          [tpl.id]: { ...draftOf(tpl), ...prev[tpl.id], [key]: value },
                        }));
                      }}
                    />
                    {errors[key] && (
                      <span className="shutter-error-reason" role="alert">
                        {paramLabel(key)}: {errorLabel(errors[key])}
                      </span>
                    )}
                  </label>
                ))}
                {missing.length > 0 ? (
                  <div className="shutter-tip">
                    {t("automationMissingParams")}: {missing.join(", ")}
                  </div>
                ) : (
                  <div className="shutter-tip">{t("automationParamsReady")}</div>
                )}
                <div className="settings-card-actions">
                  <button
                    type="button"
                    className="btn-primary"
                    disabled={!loaded || busy}
                    onClick={() => void save(tpl)}
                  >
                    {t("automationSaveParams")}
                  </button>
                  {saveMessage && (
                    <span
                      className={saveMessage.kind === "error" ? "shutter-error-reason" : "shutter-tip"}
                      role={saveMessage.kind === "error" ? "alert" : undefined}
                    >
                      {saveMessage.text}
                    </span>
                  )}
                </div>
              </>
            )}
            {runtime.length > 0 && (
              <>
                <div className="shutter-meta-row">
                  {runtime.map((key) => (
                    <span key={key} className="chip" aria-readonly="true">
                      {`<${key}>`}
                    </span>
                  ))}
                </div>
                <div className="shutter-tip">{t("automationRuntimeAuto")}</div>
                <div className="shutter-tip">{t("automationRuntimeAutoHint")}</div>
              </>
            )}
            {editable.length === 0 && runtime.length === 0 && (
              <div className="shutter-tip">{t("automationParamsReady")}</div>
            )}

            <div className="settings-section-title">{t("automationBoundaryLabel")}</div>
            <div className="shutter-tip">{tpl.boundary}</div>
          </section>
        );
      })}
    </div>
  );
}

// Keep the runtime-token constant referenced for consumers/tests that mirror the Kotlin set.
export const AUTOMATION_RUNTIME_TOKEN_LIST = AUTOMATION_RUNTIME_TOKENS;
