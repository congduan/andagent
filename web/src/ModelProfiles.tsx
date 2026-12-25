import { useEffect, useRef, useState } from "react";
import { useI18n } from "./i18n";
import { hasSettingBridge, kvSettingCall } from "./settingBridge";
import { appConfirm } from "./ConfirmDialog";
import { execTool, loadSettingsStrict, type Settings } from "./bridge";
import { showError, showSuccess } from "./toast";
import {
  activeNickname,
  isExactActive,
  maskBaseUrl,
  MAX_MODEL_PROFILES,
  MODEL_PROFILE_KV_KEY,
  MODEL_PROFILE_KV_NS,
  parseProfiles,
  removeProfile,
  upsertProfile,
  type ModelProfile,
} from "./modelProfiles";

/**
 * R151: 设置 → 模型 → 模型档案。
 *
 * 档案存 `secure/model_profiles`（Keystore AES-256-GCM 落盘加密，复用 R55），
 * 读写只走 R96 的 `kvSettingCall` 主帧凭证通道（iframe/canvas 拿不到 token）。
 * 切换走 `model_switch` 工具（同一份原生逻辑，写回 SettingsStore 三元组并自动
 * 备份当前配置为 `prev-<model>`），因此与对话内切换行为完全一致。
 *
 * `profiles` 状态：undefined = 读取中（禁编辑/保存），null = 桥不可用或配置损坏
 * （禁编辑，防覆盖），数组 = 就绪。空态用 `[]` 表示。
 */
type Props = {
  /** 当前生效设置（原生侧），用于标记「使用中」。 */
  settings: Settings;
  /** 切换成功后回写（Settings 页据此刷新草稿与 App 设置）。 */
  onSwitched: (next: Settings) => void;
};

const EMPTY_DRAFT = { nickname: "", model: "", baseUrl: "", apiKey: "" };

async function loadProfiles(): Promise<ModelProfile[] | null> {
  if (!hasSettingBridge()) return null;
  const res = await kvSettingCall<{ found?: boolean; value?: unknown }>("kv_get", {
    namespace: MODEL_PROFILE_KV_NS,
    key: MODEL_PROFILE_KV_KEY,
  });
  if (!res) return null; // 通道失败 / 被门禁拒绝：未知状态，禁编辑
  if (!res.found) return []; // 键不存在 = 合法空态
  return parseProfiles(res.value);
}

async function saveProfiles(list: ModelProfile[]): Promise<boolean> {
  const res = await kvSettingCall<{ ok?: boolean }>("kv_set", {
    namespace: MODEL_PROFILE_KV_NS,
    key: MODEL_PROFILE_KV_KEY,
    value_json: JSON.stringify(list),
  });
  return res?.ok === true;
}

export function ModelProfiles({ settings, onSwitched }: Props) {
  const { t } = useI18n();
  const bridgeOk = hasSettingBridge();
  const [profiles, setProfiles] = useState<ModelProfile[] | null | undefined>(undefined);
  const [draft, setDraft] = useState({ ...EMPTY_DRAFT });
  const [busy, setBusy] = useState(false);
  const seqRef = useRef(0);
  const mountedRef = useRef(true);
  const busyRef = useRef(false);

  useEffect(() => {
    mountedRef.current = true;
    const seq = ++seqRef.current;
    if (!bridgeOk) {
      setProfiles(null);
      return () => { mountedRef.current = false; };
    }
    setProfiles(undefined);
    void loadProfiles().then((list) => {
      if (mountedRef.current && seq === seqRef.current) setProfiles(list);
    });
    return () => { mountedRef.current = false; };
  }, [bridgeOk]);

  const refresh = async () => {
    const seq = ++seqRef.current;
    const list = await loadProfiles();
    if (mountedRef.current && seq === seqRef.current) setProfiles(list);
  };

  const active = Array.isArray(profiles)
    ? activeNickname(profiles, { model: settings.model, baseUrl: settings.baseUrl, apiKey: settings.apiKey })
    : null;
  // F4: 「使用」按钮的禁用判定必须按三元组完全一致（与原生 alreadyActive 同口径）——
  // activeNickname 在当前未存 key 时也命中，若照它禁用，用户就无法用档案把 key 补回来。
  const current = { model: settings.model, baseUrl: settings.baseUrl, apiKey: settings.apiKey };
  const errorText = (err: "nickname" | "model" | "url" | "key" | "full") =>
    err === "nickname" ? t("modelProfileNicknameRequired")
      : err === "model" ? t("modelProfileModelRequired")
        : err === "url" ? t("modelProfileUrlRequired")
          : err === "full" ? t("modelProfilesFull")
            : t("modelProfileKeyRequired");

  const submitAdd = async () => {
    if (!bridgeOk || !Array.isArray(profiles) || busyRef.current) return;
    const draftSnapshot = { ...draft };
    busyRef.current = true;
    setBusy(true);
    try {
      // F6: 写前重读最新列表——页面挂载期间对话内切换可能已自动新增 prev-<model> 备份，
      // 拿挂载时的旧快照全量 kv_set 会把它抹掉。读-改-写窗口仍非原子 CAS（残留并发窗口
      // 已在 ROADMAP 记为已知边界，原生侧 ModelSwitchTool 走同一把 LOCK 串行）。
      const fresh = await loadProfiles();
      if (fresh === null) {
        showError(t("modelProfilesLoadFailed"));
        await refresh();
        return;
      }
      const res = upsertProfile(fresh, draftSnapshot);
      if (!res.ok) {
        if (fresh !== profiles) setProfiles(fresh);
        showError(errorText(res.error));
        return;
      }
      const ok = await saveProfiles(res.profiles);
      if (!ok) {
        showError(t("modelProfilesLoadFailed"));
        await refresh();
        return;
      }
      setProfiles(res.profiles);
      setDraft({ ...EMPTY_DRAFT });
      showSuccess(t("saved"));
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  const useProfile = async (p: ModelProfile) => {
    if (busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    try {
      const callId = `ui-${Date.now()}`;
      const res = await execTool(
        "model_switch",
        { action: "switch", target: p.nickname },
        callId,
        undefined,
        new AbortController().signal,
      );
      if (!res.ok) {
        showError(res.result || t("modelProfilesLoadFailed"));
        return;
      }
      let parsed: Record<string, unknown> | null = null;
      try {
        parsed = JSON.parse(res.result) as Record<string, unknown>;
      } catch {
        parsed = null;
      }
      if (!parsed || parsed.ok !== true) {
        showError(typeof parsed?.message === "string" ? parsed.message : res.result);
        return;
      }
      // F7: 原生已切换，但运行配置读取失败要如实报错（不把引擎刷成空配置后谎报成功）。
      const fresh = loadSettingsStrict();
      if (!fresh) {
        showError(t("modelProfileSwitchRefreshFailed"));
        await refresh();
        return;
      }
      onSwitched(fresh);
      showSuccess(t("modelProfileSwitchOk", { model: String(parsed.model ?? p.model) }));
      // 切换可能自动备份 prev-<model>，刷新列表拿到新增档案。
      await refresh();
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  const dropProfile = async (p: ModelProfile) => {
    if (!Array.isArray(profiles) || busyRef.current) return;
    if (!(await appConfirm(t("modelProfileDeleteConfirm", { name: p.nickname })))) return;
    // F6: 确认框期间可能有别的写入（对话内切换新增备份 / 并发点击）——重新查忙并重读最新列表，
    // 不能用确认前捕获的快照做删除。
    if (busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    try {
      const fresh = await loadProfiles();
      if (fresh === null) {
        showError(t("modelProfilesLoadFailed"));
        await refresh();
        return;
      }
      const next = removeProfile(fresh, p.nickname);
      const ok = await saveProfiles(next);
      if (!ok) {
        showError(t("modelProfilesLoadFailed"));
        await refresh();
        return;
      }
      setProfiles(next);
      showSuccess(t("saved"));
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  if (!bridgeOk) {
    return <p className="settings-empty">{t("modelProfilesAppOnly")}</p>;
  }
  if (profiles === undefined) {
    return <p className="settings-empty">{t("modelProfilesLoading")}</p>;
  }
  if (profiles === null) {
    return <div className="settings-alert"><span>{t("modelProfilesLoadFailed")}</span></div>;
  }

  const full = profiles.length >= MAX_MODEL_PROFILES;
  // F4: 满额只禁止「新增昵称」——同昵称覆盖（改模型/端点/换 key）仍应允许（与 upsert 口径一致）。
  const draftNick = draft.nickname.trim().toLowerCase();
  const existsNickname = !!draftNick && profiles.some((p) => p.nickname.toLowerCase() === draftNick);

  return (
    <div className="model-profiles">
      <p className="settings-card-note">{t("modelProfilesNote")}</p>
      {profiles.length === 0 && <p className="settings-empty">{t("modelProfilesEmpty")}</p>}
      {profiles.length > 0 && (
        <div className="settings-list">
          {profiles.map((p) => (
            <div key={p.nickname} className="settings-list-item">
              <div className="model-profile-head">
                <strong>{p.nickname}</strong>
                {active === p.nickname && <span className="skill-badge">{t("modelProfileActive")}</span>}
              </div>
              <div className="settings-card-note">{p.model} · {maskBaseUrl(p.baseUrl)}</div>
              <div className="settings-card-actions">
                <button
                  type="button"
                  className="btn-primary btn-sm"
                  disabled={busy || isExactActive(p, current)}
                  onClick={() => { void useProfile(p); }}
                >{t("modelProfileUse")}</button>
                <button
                  type="button"
                  className="btn-ghost btn-sm"
                  disabled={busy}
                  onClick={() => { void dropProfile(p); }}
                >{t("delete")}</button>
              </div>
            </div>
          ))}
        </div>
      )}
      <div className="model-profile-form">
        <label className="field"><span>{t("modelProfileNickname")}</span>
          <input
            value={draft.nickname}
            onChange={(ev) => setDraft({ ...draft, nickname: ev.target.value })}
            placeholder={t("modelProfileNicknamePlaceholder")}
            autoCapitalize="none" autoCorrect="off" spellCheck={false}
          />
        </label>
        <label className="field"><span>{t("modelProfileModel")}</span>
          <input
            value={draft.model}
            onChange={(ev) => setDraft({ ...draft, model: ev.target.value })}
            placeholder="glm-4.7 / deepseek-v4.1-flash"
            autoCapitalize="none" autoCorrect="off" spellCheck={false}
          />
        </label>
        <label className="field"><span>{t("modelProfileBaseUrl")}</span>
          <input
            value={draft.baseUrl}
            onChange={(ev) => setDraft({ ...draft, baseUrl: ev.target.value })}
            placeholder="https://api.example.com/v1"
            autoCapitalize="none" autoCorrect="off" spellCheck={false}
          />
        </label>
        <label className="field"><span>{t("modelProfileApiKey")}</span>
          <input
            type="password"
            value={draft.apiKey}
            onChange={(ev) => setDraft({ ...draft, apiKey: ev.target.value })}
            placeholder={t("modelProfileApiKeyEditHint")}
            autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false}
          />
        </label>
        <p className="settings-card-note">{t("modelProfileApiKeyEditHint")}</p>
        <button
          type="button"
          className="btn-primary btn-sm"
          disabled={busy || (full && !existsNickname)}
          onClick={() => { void submitAdd(); }}
        >{t("modelProfileSave")}</button>
        {full && <p className="settings-card-note">{t("modelProfilesFull")}</p>}
      </div>
    </div>
  );
}
