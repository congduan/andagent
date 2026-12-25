import { useCallback, useEffect, useRef, useState } from "react";
import { execTool } from "./bridge";
import { useI18n } from "./i18n";
import { loadLocalMode, setLocalMode } from "./localMode";
import { loadLocalRouteMode, setLocalRouteMode, type LocalRouteMode } from "./localRoute";

type ModelInfo = { name: string; bytes: number };
type StatusData = {
  loaded: string;
  busy: boolean;
  totalMemoryBytes: number;
  availableMemoryBytes: number;
  recommendedName: string;
  recommendedUrl: string;
  downloadName: string;
  downloadBytes: number;
  downloadTotalBytes: number;
  models: ModelInfo[];
};
type GenData = { text: string; tokens: number; tokensPerSecond: number };

function parseJson(text: string): unknown | null {
  try { return JSON.parse(text); } catch { return null; }
}

/** 工具错误统一成一句可读文案：剥掉 ERROR: 前缀、压空白、截断 300 字符。 */
function cleanError(raw: string): string {
  return raw.replace(/^ERROR:\s*/i, "").replace(/\s+/g, " ").trim().slice(0, 300);
}

function isError(result: string): boolean {
  return /^ERROR:/i.test(result.trim());
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return "—";
  if (bytes >= 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024 * 1024)).toFixed(1)} GB`;
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${bytes} B`;
}

function parseStatus(text: string): StatusData | null {
  const raw = parseJson(text);
  if (!raw || typeof raw !== "object") return null;
  const obj = raw as Record<string, unknown>;
  const models: ModelInfo[] = [];
  if (Array.isArray(obj.models)) {
    for (const item of obj.models) {
      if (!item || typeof item !== "object") continue;
      const m = item as Record<string, unknown>;
      if (typeof m.name !== "string" || m.name.length === 0) continue;
      models.push({ name: m.name, bytes: typeof m.bytes === "number" ? m.bytes : 0 });
    }
  }
  const num = (v: unknown) => (typeof v === "number" && Number.isFinite(v) ? v : 0);
  return {
    loaded: typeof obj.loaded === "string" ? obj.loaded : "",
    busy: obj.busy === true,
    totalMemoryBytes: num(obj.totalMemoryBytes),
    availableMemoryBytes: num(obj.availableMemoryBytes),
    recommendedName: typeof obj.recommendedName === "string" ? obj.recommendedName : "",
    recommendedUrl: typeof obj.recommendedUrl === "string" ? obj.recommendedUrl : "",
    downloadName: typeof obj.downloadName === "string" ? obj.downloadName : "",
    downloadBytes: num(obj.downloadBytes),
    downloadTotalBytes: typeof obj.downloadTotalBytes === "number" ? obj.downloadTotalBytes : -1,
    models,
  };
}

function parseGenerate(text: string): GenData | null {
  const raw = parseJson(text);
  if (!raw || typeof raw !== "object") return null;
  const obj = raw as Record<string, unknown>;
  if (typeof obj.text !== "string") return null;
  return {
    text: obj.text,
    tokens: typeof obj.tokens === "number" ? obj.tokens : 0,
    tokensPerSecond: typeof obj.tokensPerSecond === "number" ? obj.tokensPerSecond : 0,
  };
}

/**
 * 设置页「本地模型」卡片：管理端侧 GGUF 模型（llama.cpp），完全走工具通道。
 * 做状态/下载/加载/卸载/删除/生成测试、本地模式开关与三档路由（云端/本地/断网自动回落）；
 * OpenAI 兼容本地端点由 llama_server_start 工具启动（不在本页 UI 内），页面如实标注。
 */
export function LocalModelPage({ pollMs = 1000 }: { pollMs?: number }) {
  const { t } = useI18n();
  const [status, setStatus] = useState<StatusData | null>(null);
  const [statusError, setStatusError] = useState<string | null>(null);
  const [busyAction, setBusyAction] = useState<string | null>(null);
  const [busyTarget, setBusyTarget] = useState<string | null>(null);
  const [downloading, setDownloading] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionOk, setActionOk] = useState<string | null>(null);
  const [confirmDelete, setConfirmDelete] = useState<string | null>(null);
  const [prompt, setPrompt] = useState("");
  const [generating, setGenerating] = useState(false);
  const [genResult, setGenResult] = useState<GenData | null>(null);
  const [genError, setGenError] = useState<string | null>(null);
  const [localMode, setLocalModeState] = useState<boolean>(() => loadLocalMode());
  const [localModeError, setLocalModeError] = useState<string | null>(null);
  const [routeMode, setRouteModeState] = useState<LocalRouteMode>(() => loadLocalRouteMode());
  const [routeError, setRouteError] = useState<string | null>(null);
  const mountedRef = useRef(true);
  const pollStopRef = useRef<(() => void) | null>(null);
  // useI18n 每次 render 都返回新的 t；直接把它放进 loadStatus 依赖会让 effect 每次渲染都重跑，
  // 形成「读状态→setState→重渲染→再读状态」的热循环。用 ref 固定文案函数即可。
  const tRef = useRef(t);
  tRef.current = t;

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      pollStopRef.current?.();
      pollStopRef.current = null;
    };
  }, []);

  /** 拉状态；静默模式只更新面板，不覆盖当前可见错误（轮询时用）。 */
  const loadStatus = useCallback(async (quiet = false): Promise<void> => {
    try {
      const res = await execTool("llama_status", {});
      if (!mountedRef.current) return;
      const data = res.ok && !isError(res.result) ? parseStatus(res.result) : null;
      if (data) {
        setStatus(data);
        setStatusError(null);
        return;
      }
      if (!quiet) setStatusError(cleanError(res.result) || tRef.current("localModelStatusFail"));
    } catch (e) {
      if (!quiet) setStatusError(cleanError(e instanceof Error ? e.message : String(e)));
    }
  }, []);

  useEffect(() => {
    void loadStatus();
  }, [loadStatus]);

  const busy = busyAction !== null || generating || status?.busy === true || downloading;

  /** R80④ 本地模式开关：写入失败时如实不翻转状态并展示错误。 */
  function toggleLocalMode(next: boolean): void {
    const ok = setLocalMode(next);
    if (ok) {
      setLocalModeState(next);
      setLocalModeError(null);
    } else {
      setLocalModeError(t("localModeSaveFail"));
    }
  }

  /** R80⑤ 三档路由：保存失败保持原选中并展示错误。 */
  function changeRouteMode(next: LocalRouteMode): void {
    const ok = setLocalRouteMode(next);
    if (ok) {
      setRouteModeState(next);
      setRouteError(null);
    } else {
      setRouteError(t("localRouteSaveFail"));
    }
  }

  /** 普通工具（加载/卸载/删除）：成功后回读状态，不本地猜。 */
  async function runAction(tool: string, args: Record<string, unknown>): Promise<void> {
    if (busy) return;
    setConfirmDelete(null);
    setActionError(null);
    setActionOk(null);
    setBusyAction(tool);
    setBusyTarget(typeof args.name === "string" ? args.name : null);
    try {
      const res = await execTool(tool, args);
      if (!mountedRef.current) return;
      if (!res.ok || isError(res.result)) {
        setActionError(cleanError(res.result) || t("localModelActionFail"));
      } else {
        setActionOk(res.result.replace(/^OK:\s*/i, "").trim());
      }
    } catch (e) {
      if (mountedRef.current) setActionError(cleanError(e instanceof Error ? e.message : String(e)));
    } finally {
      if (mountedRef.current) {
        setBusyAction(null);
        setBusyTarget(null);
        await loadStatus(true);
      }
    }
  }

  /** 下载推荐模型：飞行中按 pollMs 轮询 llama_status 取真实进度，结束即停。 */
  async function downloadRecommended(): Promise<void> {
    if (busy) return;
    setConfirmDelete(null);
    setActionError(null);
    setActionOk(null);
    setBusyAction("llama_model_download");
    setDownloading(true);
    let stopped = false;
    let timer: number | undefined;
    const stop = () => {
      stopped = true;
      if (timer !== undefined) window.clearTimeout(timer);
    };
    pollStopRef.current = stop;
    const tick = async (): Promise<void> => {
      if (stopped) return;
      await loadStatus(true);
      if (stopped) return;
      timer = window.setTimeout(() => { void tick(); }, pollMs);
    };
    timer = window.setTimeout(() => { void tick(); }, pollMs);
    try {
      const res = await execTool("llama_model_download", {});
      if (!mountedRef.current) return;
      if (!res.ok || isError(res.result)) {
        setActionError(cleanError(res.result) || t("localModelDownloadFail"));
      } else {
        setActionOk(res.result.replace(/^OK:\s*/i, "").trim());
      }
    } catch (e) {
      if (mountedRef.current) setActionError(cleanError(e instanceof Error ? e.message : String(e)));
    } finally {
      stop();
      if (pollStopRef.current === stop) pollStopRef.current = null;
      if (mountedRef.current) {
        setDownloading(false);
        setBusyAction(null);
        await loadStatus(true);
      }
    }
  }

  async function generate(): Promise<void> {
    const text = prompt.trim();
    if (!text || busy || !status?.loaded) return;
    setConfirmDelete(null);
    setGenError(null);
    setGenResult(null);
    setGenerating(true);
    try {
      const res = await execTool("llama_generate", { prompt: text, max_tokens: 128 });
      if (!mountedRef.current) return;
      if (!res.ok || isError(res.result)) {
        setGenError(cleanError(res.result) || t("localModelGenFail"));
      } else {
        const data = parseGenerate(res.result);
        if (data) setGenResult(data);
        else setGenError(t("localModelGenUnreadable"));
      }
    } catch (e) {
      if (mountedRef.current) setGenError(cleanError(e instanceof Error ? e.message : String(e)));
    } finally {
      if (mountedRef.current) setGenerating(false);
    }
  }

  const loadedName = status?.loaded ?? "";
  const models = status?.models ?? [];
  const showProgress = downloading || (status != null && status.downloadName.length > 0);
  const progressDone = status?.downloadBytes ?? 0;
  const progressTotal = status?.downloadTotalBytes ?? -1;
  const progressText = progressTotal >= 0
    ? t("localModelDownloadProgress", { done: formatBytes(progressDone), total: formatBytes(progressTotal) })
    : t("localModelDownloadProgressUnknown", { done: formatBytes(progressDone) });

  return (
    <div className="shutter-page">
      <div className="settings-section-title">{t("localModelStatusTitle")}</div>
      <div className="settings-card shutter-result">
        <div className="shutter-meta">
          <div className="shutter-meta-row">
            <span className="shutter-meta-key">{t("localModelLoadedLabel")}</span>
            <span className="shutter-meta-value">{loadedName || t("localModelNone")}</span>
          </div>
          <div className="shutter-meta-row">
            <span className="shutter-meta-key">{t("localModelMemoryLabel")}</span>
            <span className="shutter-meta-value">
              {status ? `${formatBytes(status.availableMemoryBytes)} / ${formatBytes(status.totalMemoryBytes)}` : "—"}
            </span>
          </div>
        </div>
        {status?.busy && (
          <div className="shutter-tip shutter-tip-warn" style={{ marginTop: 10 }}>{t("localModelBusy")}</div>
        )}
      </div>
      <button type="button" className="btn-ghost shutter-action" onClick={() => void loadStatus()}>
        {t("localModelRefresh")}
      </button>
      {statusError && (
        <div className="settings-card shutter-error">
          <div className="shutter-error-head">{t("localModelStatusFail")}</div>
          <div className="shutter-error-reason">{statusError}</div>
        </div>
      )}

      <div className="settings-section-title">{t("localRouteTitle")}</div>
      <div className="settings-card">
        {(
          [
            ["cloud", "localRouteCloud", "localRouteCloudDesc"],
            ["local", "localRouteLocal", "localRouteLocalDesc"],
            ["auto", "localRouteAuto", "localRouteAutoDesc"],
          ] as const
        ).map(([value, labelKey, descKey]) => (
          <div key={value} style={{ marginBottom: 10 }}>
            <label className="field" style={{ display: "flex", alignItems: "center", gap: 8 }}>
              <input
                type="radio"
                name="local-route"
                value={value}
                checked={routeMode === value}
                onChange={() => changeRouteMode(value)}
              />
              <span>{t(labelKey)}</span>
            </label>
            <div className="shutter-tip" style={{ marginTop: 4 }}>{t(descKey)}</div>
          </div>
        ))}
        {routeError && (
          <div className="shutter-error-reason" style={{ marginTop: 8 }}>{routeError}</div>
        )}
      </div>

      <div className="settings-section-title">{t("localModeTitle")}</div>
      <div className="settings-card">
        <label className="field" style={{ display: "flex", alignItems: "center", gap: 8 }}>
          <input
            type="checkbox"
            checked={localMode}
            onChange={(ev) => toggleLocalMode(ev.target.checked)}
          />
          <span>{t("localModeToggle")}</span>
        </label>
        <div className="shutter-tip" style={{ marginTop: 8 }}>{t("localModeDesc")}</div>
        {localModeError && (
          <div className="shutter-error-reason" style={{ marginTop: 8 }}>{localModeError}</div>
        )}
      </div>

      <div className="settings-section-title">{t("localModelModelsTitle")}</div>
      <div className="settings-card">
        <div className="shutter-meta">
          <div className="shutter-meta-row">
            <span className="shutter-meta-key">{t("localModelRecommended")}</span>
            <span className="shutter-meta-value">{status?.recommendedName || "—"}</span>
          </div>
        </div>
        <div style={{ marginTop: 10 }}>
          <button
            type="button"
            className="btn-primary shutter-action"
            disabled={busy || !status}
            onClick={() => void downloadRecommended()}
          >
            {downloading ? t("localModelDownloading") : t("localModelDownload")}
          </button>
        </div>
        {showProgress && (
          <div className="shutter-tip" style={{ marginTop: 10 }}>
            {t("localModelDownloadName", { name: status?.downloadName || "—" })} · {progressText}
          </div>
        )}
      </div>

      <div className="settings-card">
        {models.length === 0 ? (
          <div className="shutter-tip">{t("localModelEmpty")}</div>
        ) : (
          <div className="shutter-meta">
            {models.map((m) => (
              <div className="shutter-meta-row" key={m.name}>
                <span className="shutter-meta-key">
                  {m.name}
                  {m.name === loadedName ? ` · ${t("localModelLoadedTag")}` : ""}
                </span>
                <span className="shutter-meta-value">
                  {formatBytes(m.bytes)}
                  <span style={{ display: "inline-flex", gap: 6, marginLeft: 8 }}>
                    {m.name === loadedName ? (
                      <button
                        type="button"
                        className="shutter-ghost"
                        disabled={busy}
                        onClick={() => void runAction("llama_unload", {})}
                      >
                        {busyAction === "llama_unload" ? t("localModelUnloading") : t("localModelUnload")}
                      </button>
                    ) : (
                      <button
                        type="button"
                        className="shutter-ghost"
                        disabled={busy}
                        onClick={() => void runAction("llama_load", { name: m.name })}
                      >
                        {busyAction === "llama_load" && busyTarget === m.name
                          ? t("localModelLoading")
                          : t("localModelLoad")}
                      </button>
                    )}
                    {confirmDelete === m.name ? (
                      <>
                        <button
                          type="button"
                          className="shutter-ghost"
                          disabled={busy}
                          onClick={() => void runAction("llama_model_delete", { name: m.name })}
                        >
                          {busyAction === "llama_model_delete" && busyTarget === m.name
                            ? t("localModelDeleting")
                            : t("localModelDeleteConfirm")}
                        </button>
                        <button
                          type="button"
                          className="shutter-ghost"
                          disabled={busy}
                          onClick={() => setConfirmDelete(null)}
                        >
                          {t("cancel")}
                        </button>
                      </>
                    ) : (
                      <button
                        type="button"
                        className="shutter-ghost"
                        disabled={busy}
                        onClick={() => setConfirmDelete(m.name)}
                      >
                        {t("localModelDelete")}
                      </button>
                    )}
                  </span>
                </span>
              </div>
            ))}
          </div>
        )}
      </div>

      {actionOk && <div className="settings-card shutter-tip">{actionOk}</div>}
      {actionError && (
        <div className="settings-card shutter-error">
          <div className="shutter-error-head">{t("localModelActionFail")}</div>
          <div className="shutter-error-reason">{actionError}</div>
        </div>
      )}

      <div className="settings-section-title">{t("localModelGenTitle")}</div>
      <div className="settings-card">
        <label className="field">
          <span>{t("localModelGenPrompt")}</span>
          <input
            value={prompt}
            onChange={(ev) => setPrompt(ev.target.value)}
            placeholder={t("localModelGenPlaceholder")}
            disabled={busy}
          />
        </label>
        <div style={{ marginTop: 10 }}>
          <button
            type="button"
            className="btn-primary shutter-action"
            disabled={busy || !loadedName || prompt.trim().length === 0}
            onClick={() => void generate()}
          >
            {generating ? t("localModelGenRunning") : t("localModelGenRun")}
          </button>
        </div>
      </div>

      {genResult && (
        <div className="settings-card shutter-result">
          <div className="shutter-value-label">{t("localModelGenResultTitle")}</div>
          <div className="shutter-meta" style={{ width: "100%" }}>
            <div className="shutter-meta-row" style={{ display: "block", whiteSpace: "pre-wrap" }}>
              {genResult.text}
            </div>
            <div className="shutter-meta-row">
              <span className="shutter-meta-key">{t("localModelGenStatsLabel")}</span>
              <span className="shutter-meta-value">
                {t("localModelGenStats", { tokens: genResult.tokens, tps: genResult.tokensPerSecond.toFixed(1) })}
              </span>
            </div>
          </div>
        </div>
      )}
      {genError && (
        <div className="settings-card shutter-error">
          <div className="shutter-error-head">{t("localModelGenFail")}</div>
          <div className="shutter-error-reason">{genError}</div>
        </div>
      )}

      <div className="settings-section-title">{t("localModelNoteTitle")}</div>
      <div className="settings-card shutter-tips">
        <div className="shutter-tip">{t("localModelNoteRoute")}</div>
        <div className="shutter-tip">{t("localModelNoteCapability")}</div>
        <div className="shutter-tip shutter-tip-warn">{t("localModelNoteMemory")}</div>
      </div>
    </div>
  );
}
