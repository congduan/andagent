import { useState } from "react";
import { execTool } from "./bridge";
import { useI18n } from "./i18n";
import { parseShutterResult, type ShutterOutcome } from "./shutterResult";

type Phase = "idle" | "authorizing" | "reading";

/**
 * 相机快门检测页：一个主按钮 → 系统 USB 授权 → 读出快门数。
 * 完全本地，不经过模型对话（对话里也能调同一工具，但那不是唯一入口）。
 */
export function CameraShutterPage() {
  const { t } = useI18n();
  const [phase, setPhase] = useState<Phase>("idle");
  const [outcome, setOutcome] = useState<ShutterOutcome | null>(null);
  const [diag, setDiag] = useState<string | null>(null);
  const [diagBusy, setDiagBusy] = useState(false);

  const labelOf = (reason: string) => {
    if (reason === "EMPTY") return t("cameraErrEmpty");
    if (reason === "UNPARSABLE") return t("cameraErrUnparsable");
    if (reason === "INCOMPLETE") return t("cameraErrIncomplete");
    return reason;
  };

  async function read(): Promise<void> {
    if (phase !== "idle") return;
    setOutcome(null);
    setDiag(null);
    setPhase("authorizing");
    try {
      await execTool("otg_request", { permission: "usb" });
    } catch {
      /* 授权链路异常不阻塞读取 */
    }
    setPhase("reading");
    try {
      const res = await execTool("canon_shutter", {});
      setOutcome(parseShutterResult(res.result));
    } catch (e) {
      setOutcome({ kind: "error", stage: "", reason: e instanceof Error ? e.message : String(e), raw: "" });
    } finally {
      setPhase("idle");
    }
  }

  async function diagnose(): Promise<void> {
    if (diagBusy) return;
    setDiagBusy(true);
    try {
      const probe = await execTool("canon_shutter", { action: "probe" });
      const dump = await execTool("canon_shutter", { action: "dump" });
      setDiag(`${probe.result}\n${dump.result}`);
    } catch (e) {
      setDiag(e instanceof Error ? e.message : String(e));
    } finally {
      setDiagBusy(false);
    }
  }

  const meta: Array<[string, string]> = outcome?.kind === "ok"
    ? ([
        [t("cameraModel"), outcome.reading.model],
        [t("cameraSerial"), outcome.reading.serial],
        [t("cameraFirmware"), outcome.reading.firmware],
      ].filter(([, value]) => value !== "") as Array<[string, string]>)
    : [];

  return (
    <div className="shutter-page">
      <div className="settings-section-title">{t("cameraPrepTitle")}</div>
      <div className="settings-card shutter-tips">
        <div className="shutter-tip">{t("cameraPrepMode")}</div>
        <div className="shutter-tip">{t("cameraPrepCable")}</div>
        <div className="shutter-tip shutter-tip-warn">{t("cameraPrepWarn")}</div>
      </div>

      <button type="button" className="btn-primary shutter-action" disabled={phase !== "idle"} onClick={() => void read()}>
        {phase === "idle" ? t("cameraReadShutter") : phase === "authorizing" ? t("cameraAuthorizing") : t("cameraReading")}
      </button>

      {outcome?.kind === "ok" && (
        <div className="settings-card shutter-result">
          <div className="shutter-value">{outcome.reading.shutterCount.toLocaleString()}</div>
          <div className="shutter-value-label">{t("cameraShutterCount")}</div>
          {meta.length > 0 && (
            <div className="shutter-meta">
              {meta.map(([key, value]) => (
                <div className="shutter-meta-row" key={key}>
                  <span className="shutter-meta-key">{key}</span>
                  <span className="shutter-meta-value">{value}</span>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {outcome?.kind === "error" && (
        <div className="settings-card shutter-error">
          <div className="shutter-error-head">
            {t("cameraFail")}
            {outcome.stage ? ` · ${outcome.stage}` : ""}
          </div>
          <div className="shutter-error-reason">{labelOf(outcome.reason)}</div>
          <div className="shutter-error-actions">
            <button type="button" className="shutter-ghost" onClick={() => void read()}>
              {t("cameraRetry")}
            </button>
            <button type="button" className="shutter-ghost" disabled={diagBusy} onClick={() => void diagnose()}>
              {t("cameraDiagnose")}
            </button>
          </div>
        </div>
      )}

      {diag && <pre className="shutter-diag">{diag.slice(0, 4000)}</pre>}
    </div>
  );
}
