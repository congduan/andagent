import { useI18n } from "./i18n";
import { Icon } from "./icons";
import { MessageCopyButton } from "./MessageCopyButton";

/**
 * 已发送用户消息底部的操作行：复制 / 编辑（重新编辑后重发）/ 重试。
 * 生成中只保留复制（编辑与重试会截断后续回复，进行中不可用）。
 */
export function UserMessageActions({
  text,
  canEdit,
  onEdit,
  onRetry,
}: {
  text: string;
  canEdit: boolean;
  onEdit: () => void;
  onRetry: () => void;
}) {
  const { t } = useI18n();
  return (
    <div className="msg-actions end">
      <MessageCopyButton text={text} />
      {canEdit && (
        <>
          <button
            type="button"
            className="msg-action-btn"
            onClick={onEdit}
            aria-label={t("editMessage")}
            title={t("editMessage")}
          >
            <Icon name="pencil" size={12} />
            <span>{t("editMessage")}</span>
          </button>
          <button
            type="button"
            className="msg-action-btn"
            onClick={onRetry}
            aria-label={t("retryMessage")}
            title={t("retryMessage")}
          >
            <Icon name="refresh" size={12} />
            <span>{t("retryMessage")}</span>
          </button>
        </>
      )}
    </div>
  );
}
