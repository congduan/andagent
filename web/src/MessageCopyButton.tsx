import { useEffect, useRef, useState } from "react";
import { copyText } from "./CopyMenu";
import { Icon } from "./icons";
import { useI18n } from "./i18n";

/**
 * 消息底部的常驻复制按钮。
 * 点一次把整条消息文本写入剪贴板，1.4s 内显示「已复制」/「复制失败」。
 * align=end 用于右对齐的用户消息气泡，start 用于助手消息。
 */
export function MessageCopyButton({ text, align = "start" }: { text: string; align?: "start" | "end" }) {
  const { t } = useI18n();
  const [state, setState] = useState<"idle" | "done" | "failed">("idle");
  const timer = useRef<number | null>(null);

  useEffect(
    () => () => {
      if (timer.current !== null) window.clearTimeout(timer.current);
    },
    [],
  );

  if (!text.trim()) return null;

  const onCopy = async () => {
    const ok = await copyText(text);
    setState(ok ? "done" : "failed");
    if (timer.current !== null) window.clearTimeout(timer.current);
    timer.current = window.setTimeout(() => {
      timer.current = null;
      setState("idle");
    }, 1400);
  };

  const label = state === "done" ? t("copied") : state === "failed" ? t("copyFailed") : t("copy");
  return (
    <div className={`msg-copy-row${align === "end" ? " end" : ""}`}>
      <button
        type="button"
        className={`msg-copy-btn${state === "done" ? " done" : state === "failed" ? " failed" : ""}`}
        onClick={() => void onCopy()}
        aria-label={label}
      >
        <Icon name={state === "done" ? "check" : "copy"} size={12} />
        <span>{label}</span>
      </button>
    </div>
  );
}
