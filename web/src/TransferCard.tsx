import { useEffect, useState } from "react";
import { resolveTransferPending } from "./bridge";
import { formatBytes } from "./SshTransferCard";
import { useI18n } from "./i18n";
import { Icon } from "./icons";

export type TransferCardEvent = {
  type: "transfer.pending" | "transfer.progress" | "transfer.done";
  key: string;
  name: string;
  direction: "send" | "receive";
  percent?: number;
  bytes?: number;
  total?: number;
  ok?: boolean;
  savedPath?: string;
  from?: string;
  reason?: string;
  session?: string;
};

export type TransferCardRow = TransferCardEvent & {
  idKey: string;
  at: number;
  speed: number;
  resolving?: "accept" | "reject";
  resolvingAt?: number;
  failedAction?: boolean;
};

/** 收发同 id 不互相覆盖：行标识包含方向。 */
function idKeyOf(event: TransferCardEvent): string {
  return `${event.direction}\0${event.key}`;
}

export function updateTransferCard(rows: TransferCardRow[], event: TransferCardEvent, at: number): TransferCardRow[] {
  if (!event || !event.key || !event.name) return rows;
  if (event.direction !== "send" && event.direction !== "receive") return rows;
  if (event.type !== "transfer.pending" && event.type !== "transfer.progress" && event.type !== "transfer.done") return rows;
  const idKey = idKeyOf(event);
  const old = rows.find(row => row.idKey === idKey);
  const done = event.type === "transfer.done";
  const bytes = Math.max(0, Number(event.bytes ?? (done ? old?.bytes ?? 0 : 0)) || 0);
  const total = Math.max(0, Number(event.total ?? (done ? old?.total ?? 0 : 0)) || 0);
  const elapsed = old ? (at - old.at) / 1000 : 0;
  const speed = elapsed > 0 && bytes > (old?.bytes ?? 0)
    ? (bytes - (old?.bytes ?? 0)) / elapsed : old?.speed ?? 0;
  const percent = done
    ? (event.ok ? 100 : Math.min(100, Math.max(0, Number(event.percent ?? old?.percent ?? 0) || 0)))
    : Math.min(100, Math.max(0, Number(event.percent) || 0));
  const row: TransferCardRow = {
    ...old, ...event, idKey, bytes, total, percent,
    at, speed,
    resolving: done ? undefined : old?.resolving,
    resolvingAt: done ? undefined : old?.resolvingAt,
    failedAction: done ? undefined : old?.failedAction,
  };
  const kept = [row, ...rows.filter(item => item.idKey !== idKey)];
  const active = kept.filter(item => item.type !== "transfer.done");
  const doneRows = kept.filter(item => item.type === "transfer.done").slice(0, 3);
  return [...active, ...doneRows];
}

export function TransferHost() {
  const { t } = useI18n();
  const [rows, setRows] = useState<TransferCardRow[]>([]);

  useEffect(() => {
    const receive = (raw: Event) => {
      const event = (raw as CustomEvent<TransferCardEvent>).detail;
      if (event && (
        event.type === "transfer.pending" ||
        event.type === "transfer.progress" ||
        event.type === "transfer.done"
      )) {
        setRows(previous => updateTransferCard(previous, event, Date.now()));
      }
    };
    window.addEventListener("andagent:transfer", receive);
    // 终态卡片自动淡出（成功 4s / 失败 8s）；按钮处理超过 6s 未见结果则恢复并提示失败。
    const sweep = window.setInterval(() => {
      setRows(previous => {
        const now = Date.now();
        let changed = false;
        const next = previous.flatMap(row => {
          if (row.type === "transfer.done") {
            const keepMs = row.ok ? 4000 : 8000;
            if (now - row.at >= keepMs) {
              changed = true;
              return [];
            }
            return [row];
          }
          if (row.resolving && row.resolvingAt && now - row.resolvingAt > 6000) {
            changed = true;
            return [{ ...row, resolving: undefined, resolvingAt: undefined, failedAction: true }];
          }
          return [row];
        });
        return changed ? next : previous;
      });
    }, 1000);
    return () => {
      window.removeEventListener("andagent:transfer", receive);
      window.clearInterval(sweep);
    };
  }, []);

  const act = (row: TransferCardRow, accept: boolean) => {
    setRows(previous => previous.map(item => item.idKey === row.idKey
      ? { ...item, resolving: accept ? "accept" : "reject", resolvingAt: Date.now(), failedAction: undefined }
      : item));
    const ok = resolveTransferPending(row.key, accept, row.session ?? "");
    setRows(previous => previous.map(item => {
      if (item.idKey !== row.idKey) return item;
      if (!ok) {
        return { ...item, resolving: undefined, resolvingAt: undefined, failedAction: true };
      }
      if (accept) {
        return {
          ...item, type: "transfer.progress", percent: 0, at: Date.now(),
          resolving: undefined, resolvingAt: undefined, failedAction: undefined,
        };
      }
      return {
        ...item, type: "transfer.done", ok: false, reason: "rejected", at: Date.now(),
        resolving: undefined, resolvingAt: undefined, failedAction: undefined,
      };
    }));
  };

  if (!rows.length) return null;
  return <div className="transfer-host" aria-live="polite">
    {rows.map(row => {
      const pending = row.type === "transfer.pending";
      const done = row.type === "transfer.done";
      const failed = done && !row.ok;
      const rejected = done && row.reason === "rejected";
      return <div className={`transfer-card${pending ? " pending" : ""}${failed ? " failed" : ""}`} key={row.idKey}>
        <div className="transfer-heading">
          <span aria-hidden="true"><Icon name={row.direction === "receive" ? "arrow-down" : "arrow-up"} size={13} /></span>
          <strong title={row.name}>{row.name}</strong>
          <b>{row.percent}%</b>
        </div>
        <div className="transfer-track" role="progressbar" aria-label={row.name} aria-valuenow={row.percent} aria-valuemin={0} aria-valuemax={100}>
          <span style={{ width: pending ? 0 : `${row.percent}%` }} />
        </div>
        <div className="transfer-detail">
          <span>{formatBytes(row.bytes ?? 0)} / {row.total ? formatBytes(row.total) : "—"}</span>
          {pending && row.from && <span>{t("transferPendingFrom", { from: row.from })}</span>}
          {!done && !pending && <span>{(row.speed / 1_048_576).toFixed(1)} MB/s</span>}
          {rejected
            ? <span className="transfer-failed-label">{t("transferRejected")}</span>
            : failed && <span className="transfer-failed-label">{t("transferFailed")}</span>}
          {done && <button type="button" className="transfer-dismiss" aria-label={t("close")} onClick={() => {
            setRows(previous => previous.filter(item => item.idKey !== row.idKey));
          }}><Icon name="x" size={13} /></button>}
        </div>
        {pending && <div className="transfer-actions">
          <button type="button" disabled={!!row.resolving} onClick={() => act(row, true)}>
            {row.resolving === "accept" ? t("transferResolving") : t("transferAccept")}
          </button>
          <button type="button" disabled={!!row.resolving} onClick={() => act(row, false)}>
            {row.resolving === "reject" ? t("transferResolving") : t("transferReject")}
          </button>
        </div>}
        {pending && row.failedAction && <div className="transfer-failed-label">{t("transferPendingFailed")}</div>}
        {done && row.savedPath && <div className="transfer-path">
          <span title={row.savedPath}>{row.savedPath}</span>
          <button type="button" onClick={() => void navigator.clipboard?.writeText(row.savedPath!)}>{t("transferCopyPath")}</button>
        </div>}
      </div>;
    })}
  </div>;
}
