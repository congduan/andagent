import { useState } from "react";
import { execTool } from "./bridge";
import { useI18n } from "./i18n";

type Phase = "idle" | "inspecting" | "ready" | "authorizing" | "flashing" | "done" | "error";
type InspectImage = { name: string; offset: number; offsetHex: string; bytes: number };
type InspectData = {
  status: string;
  source: string;
  appOnly: boolean;
  totalBytes: number;
  images: InspectImage[];
  warnings: string[];
};
type FlashData = {
  status: string;
  elapsedMs: number;
  images: Array<{ name: string; verified: boolean }>;
  warnings: string[];
};
type ErrorInfo = { stage: string; reason: string };

function parseJson(text: string): unknown | null {
  try { return JSON.parse(text); } catch { return null; }
}

function splitError(result: string): ErrorInfo {
  // 工具外层已带通用阶段前缀（烧录/固件解析/执行），剥掉后剩下的才是具体阶段与原因。
  const body = result.replace(/^ERROR:\s*/i, "")
    .replace(/^(?:烧录|固件解析|执行)\s*[:：]\s*/, "")
    .trim();
  const i = body.indexOf(": ");
  const j = body.indexOf("：");
  const pos = i >= 0 && (j < 0 || i < j) ? i : j;
  if (pos > 0) {
    return {
      stage: body.slice(0, pos).trim(),
      reason: body.slice(pos + (body[pos] === "：" ? 1 : 2)).trim(),
    };
  }
  return { stage: "", reason: body };
}

/** 错误文案只上屏阶段+原因，剥掉 VID/PID 与设备序号，避免原始日志直出。 */
function cleanReason(raw: string): string {
  return raw
    .replace(/VID=[0-9a-fA-F]{4}\s*PID=[0-9a-fA-F]{4}/gi, "")
    .replace(/#[0-9]+\s*/g, "")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 240);
}

function messageOf(e: unknown): string {
  return cleanReason(e instanceof Error ? e.message : String(e));
}

function formatKb(bytes: number): string {
  return (bytes / 1024).toFixed(bytes < 1024 * 100 ? 1 : 0);
}

/**
 * Lume 固件烧录设置页：选本地固件 → 检测清单 → USB 授权 → 一次烧完整包。
 * 完全本地，不经过模型对话；复用 shutter-* 现有样式类。
 */
export function LumeFlashPage() {
  const { t } = useI18n();
  const [phase, setPhase] = useState<Phase>("idle");
  const [uris, setUris] = useState<string[]>([]);
  const [inspection, setInspection] = useState<InspectData | null>(null);
  const [inspectFail, setInspectFail] = useState<string | null>(null);
  const [flashError, setFlashError] = useState<ErrorInfo | null>(null);
  const [done, setDone] = useState<{ count: number; seconds: string } | null>(null);

  const busy = phase === "inspecting" || phase === "authorizing" || phase === "flashing";
  const sourceLabel = inspection?.source === "flash_args" ? t("lumeFlashSourceArgs")
    : inspection?.source === "single_bin" ? t("lumeFlashSourceSingle")
    : inspection?.source === "merged_bin" ? t("lumeFlashSourceMerged")
    : t("lumeFlashSourceInferred");

  async function inspectPicked(pickedUris: string[]): Promise<void> {
    setPhase("inspecting");
    setInspection(null);
    setInspectFail(null);
    setFlashError(null);
    setDone(null);
    try {
      const res = await execTool("lume_firmware_inspect", { uris: pickedUris });
      const data = res.ok ? parseJson(res.result) as InspectData | null : null;
      if (!data || data.status !== "OK" || !Array.isArray(data.images)) {
        setInspectFail(cleanReason(splitError(res.result).reason || t("lumeFlashInspectFail")));
        setPhase("error");
        return;
      }
      setUris(pickedUris);
      setInspection(data);
      setPhase("ready");
    } catch (e) {
      setInspectFail(messageOf(e));
      setPhase("error");
    }
  }

  async function pick(): Promise<void> {
    if (busy) return;
    setPhase("inspecting");
    setInspectFail(null);
    setFlashError(null);
    setDone(null);
    setInspection(null);
    try {
      const res = await execTool("file_pick", { mime: "*/*", multiple: true });
      if (res.result.startsWith("CANCELLED")) {
        setPhase("idle");
        return;
      }
      if (!res.ok) {
        setInspectFail(cleanReason(splitError(res.result).reason || t("lumeFlashInspectFail")));
        setPhase("error");
        return;
      }
      const picked = parseJson(res.result) as { uris?: unknown } | null;
      const pickedUris = Array.isArray(picked?.uris)
        ? picked.uris.filter((u): u is string => typeof u === "string" && u.length > 0)
        : [];
      if (pickedUris.length === 0) {
        setPhase("idle");
        return;
      }
      await inspectPicked(pickedUris);
    } catch (e) {
      setInspectFail(messageOf(e));
      setPhase("error");
    }
  }

  async function flash(): Promise<void> {
    if (busy || (phase !== "ready" && !(phase === "error" && !inspectFail)) || uris.length === 0) return;
    setFlashError(null);
    setDone(null);
    setPhase("authorizing");
    try {
      await execTool("otg_request", { permission: "usb" });
    } catch {
      /* 授权链路异常不阻塞烧录，工具内会再次明确提示 */
    }
    setPhase("flashing");
    try {
      const res = await execTool("lume_flash", { uris });
      const data = res.ok ? parseJson(res.result) as FlashData | null : null;
      if (!data || data.status !== "OK" || !Array.isArray(data.images)) {
        const err = splitError(res.result);
        setFlashError({ stage: err.stage, reason: cleanReason(err.reason || t("lumeFlashFailTitle")) });
        setPhase("error");
        return;
      }
      setDone({ count: data.images.length, seconds: (data.elapsedMs / 1000).toFixed(1) });
      setPhase("done");
    } catch (e) {
      setFlashError({ stage: "", reason: messageOf(e) });
      setPhase("error");
    }
  }

  const pickLabel = phase === "inspecting" ? t("lumeFlashInspecting")
    : phase === "idle" ? t("lumeFlashPick") : t("lumeFlashReselect");
  const flashLabel = phase === "authorizing" ? t("lumeFlashAuthorizing")
    : phase === "flashing" ? t("lumeFlashFlashing") : t("lumeFlashFlash");

  return (
    <div className="shutter-page">
      <div className="settings-section-title">{t("lumeFlashPrepTitle")}</div>
      <div className="settings-card shutter-tips">
        <div className="shutter-tip">{t("lumeFlashPrepCable")}</div>
        <div className="shutter-tip">{t("lumeFlashPrepPerm")}</div>
        <div className="shutter-tip shutter-tip-warn">{t("lumeFlashPrepWarn")}</div>
      </div>

      <button type="button" className="btn-primary shutter-action" disabled={busy} onClick={() => void pick()}>
        {pickLabel}
      </button>
      <button type="button" className="btn-primary shutter-action" disabled={phase !== "ready"} onClick={() => void flash()}>
        {flashLabel}
      </button>

      {phase === "idle" && <div className="settings-card shutter-tip">{t("lumeFlashEmpty")}</div>}

      {inspection && (phase === "ready" || phase === "authorizing" || phase === "flashing") && (
        <div className="settings-card shutter-result">
          <div className="shutter-value-label">{t("lumeFlashInspectTitle")}</div>
          <div className="shutter-meta">
            {inspection.images.map((img) => (
              <div className="shutter-meta-row" key={`${img.offsetHex}-${img.name}`}>
                <span className="shutter-meta-key">{img.name}</span>
                <span className="shutter-meta-value">
                  {t("lumeFlashOffset")} {img.offsetHex} · {formatKb(img.bytes)} KB
                </span>
              </div>
            ))}
            <div className="shutter-meta-row">
              <span className="shutter-meta-key">{t("lumeFlashTotal")}</span>
              <span className="shutter-meta-value">{formatKb(inspection.totalBytes)} KB</span>
            </div>
            <div className="shutter-meta-row">
              <span className="shutter-meta-key">{t("lumeFlashSource")}</span>
              <span className="shutter-meta-value">{sourceLabel}</span>
            </div>
          </div>
          {inspection.appOnly && (
            <div className="shutter-tip shutter-tip-warn" style={{ marginTop: 10 }}>
              {t("lumeFlashAppOnlyWarn")}
            </div>
          )}
        </div>
      )}

      {phase === "done" && done && (
        <div className="settings-card shutter-result">
          <div className="shutter-value">{done.count}</div>
          <div className="shutter-value-label">{t("lumeFlashDoneTitle")}</div>
          <div className="shutter-tip" style={{ marginTop: 10 }}>
            {t("lumeFlashDoneSummary", { count: done.count, seconds: done.seconds })}
          </div>
        </div>
      )}

      {phase === "error" && (inspectFail || flashError) && (
        <div className="settings-card shutter-error">
          <div className="shutter-error-head">
            {inspectFail ? t("lumeFlashInspectFail") : t("lumeFlashFailTitle")}
            {flashError?.stage ? ` · ${flashError.stage}` : ""}
          </div>
          <div className="shutter-error-reason">{inspectFail || flashError?.reason}</div>
          <div className="shutter-error-actions">
            {!inspectFail && (
              <button type="button" className="shutter-ghost" disabled={busy} onClick={() => void flash()}>
                {t("lumeFlashRetry")}
              </button>
            )}
            <button type="button" className="shutter-ghost" disabled={busy} onClick={() => void pick()}>
              {t("lumeFlashReselect")}
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
