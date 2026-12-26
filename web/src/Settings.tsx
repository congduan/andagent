import { useEffect, useRef, useState } from "react";
import {
  cronDelete, cronExactAllowed, cronList, cronOpenExactSettings, cronPauseAll,
  cronToggle, getAppVersion, getDevToolsStatus, getProjectionStatus,
  getTermuxStatus, grantTermuxPermission, hasBridge,
  hasKvBridge, kvCall,
  memoryCall, persistSettings, requestHealthPermission, requestProjectionConsent,
  setDevToolsEnabled, skillManage, mcpManage, stopProjection,
  sshCredentialDelete, sshCredentialEdit, sshCredentialsList, sshCredentialsOpen,
  externalStateStatus, externalStateSync, externalStateRestore,
  externalStateSetEnabled, externalStateWriteConfig, requestPermissions,
  defaultSystemPrompt, hasSavedSystemPrompt, isDefaultSystemPrompt,
  type ExternalStateStatus, type Settings, type SshCredentialMeta,
} from "./bridge";
import { hasSettingBridge, kvSettingCall } from "./settingBridge";
import { SessionStore } from "./sessions";
import noticesText from "../../THIRD-PARTY-NOTICES.md?raw";
import { loadThemeMode, setTheme, type ThemeMode } from "./theme";
import { setLanguageMode, useI18n, type LanguageMode } from "./i18n";
import { Icon, type IconName } from "./icons";
import { appConfirm } from "./ConfirmDialog";
import { loadConfirmMode, setConfirmMode, type ConfirmMode } from "./confirmMode";
import { ModelFields } from "./ModelFields";
import { ModelProfiles } from "./ModelProfiles";
import { SettingsHead } from "./SettingsHead";
import { CameraShutterPage } from "./CameraShutterPage";
import { LumeFlashPage } from "./LumeFlashPage";
import { LocalModelPage } from "./LocalModelPage";
import { AutomationTemplatesPage } from "./AutomationTemplatesPage";
import { showError, showResult, showSuccess } from "./toast";

type Props = {
  settings: Settings;
  /**
   * 当前子页由 App 持有：子页层级要计入 history 层数，否则"返回"会退到设置
   * 之外——popstate 被 App 的 backLayers 当成关闭设置层处理。
   */
  page: SettingsPage;
  onNavigate: (page: SettingsPage) => void;
  onBack: () => void;
  onClose: () => void;
  onSave: (next: Settings) => void;
  onModelSetup: () => void;
  /** 父级正在播放退场动画（保持挂载但不再响应交互）。 */
  closing?: boolean;
};

export type SettingsPage =
  | "home" | "model" | "prompt" | "appearance" | "memory" | "automation"
  | "ssh" | "skills" | "mcp" | "extensions" | "search" | "storage" | "data" | "about" | "notices"
  | "camera" | "lumeFlash" | "localModel" | "automationTemplates";

type ProjectionStatus = ReturnType<typeof getProjectionStatus>;
type DevToolsStatus = ReturnType<typeof getDevToolsStatus> | null;
type CronTask = ReturnType<typeof cronList>[number];
type MemoryEntry = { id: string; content: string; category: string; core: boolean };
type SkillEntry = {
  name: string; description: string; enabled: boolean; toolCount: number; source: string;
  version?: string; author?: string; userRating?: number; rating?: number; ratingCount?: number;
  latestVersion?: string; updateAvailable?: boolean;
};
/** 搜索结果项：source 可直接交给 skillManage("install") 安装。 */
type SkillResult = {
  name?: string; description?: string; repo?: string; source: string; installed?: boolean;
  version?: string | null; rating?: number; ratingCount?: number; author?: string | null;
};
type McpServerEntry = {
  name: string; url: string; enabled: boolean; trust: boolean; toolCount: number; lastError?: string | null;
};
type McpServerStatus = {
  running: boolean; port: number; url: string; token: string; all: boolean; toolCount: number; hint?: string;
};

const THEME_OPTIONS: ThemeMode[] = ["system", "light", "dark"];
const CONFIRM_OPTIONS: ConfirmMode[] = ["off", "destructive", "all"];
const CONFIRM_LABELS = { off: "confirmModeOff", destructive: "confirmModeDestructive", all: "confirmModeAll" } as const;

/* --------------------- R96: 自定义搜索引擎配置 --------------------- */
interface SearchEngine {
  name: string;
  urlTemplate: string;
  enabled: boolean;
  isDefault: boolean;
  provider?: string;
  apiKey?: string;
}
const SEARCH_KV_NS = "secure";
const SEARCH_KV_KEY = "engines";
const SEARCH_PROVIDER_KEYS = ["template", "searxng", "tavily", "brave", "serper", "exa"] as const;
const SEARCH_KEY_PROVIDERS = new Set(["tavily", "brave", "serper", "exa"]);
/** 预设一键填入：API 服务只需补 API Key，模板类只放占位符不带真实密钥。 */
const SEARCH_PRESETS: Array<{ key: string; label: string; name: string; urlTemplate: string; provider: string }> = [
  { key: "tavily", label: "Tavily API", name: "Tavily", urlTemplate: "https://api.tavily.com/search", provider: "tavily" },
  { key: "braveapi", label: "Brave Search API", name: "Brave", urlTemplate: "https://api.search.brave.com/res/v1/web/search", provider: "brave" },
  { key: "serper", label: "Serper (Google)", name: "Serper", urlTemplate: "https://google.serper.dev/search", provider: "serper" },
  { key: "exa", label: "Exa API", name: "Exa", urlTemplate: "https://api.exa.ai/search", provider: "exa" },
  { key: "searxng", label: "SearXNG", name: "SearXNG", urlTemplate: "https://<your-instance>/search?q={query}&format=json", provider: "searxng" },
  { key: "bing", label: "Bing", name: "Bing", urlTemplate: "https://www.bing.com/search?q={query}", provider: "template" },
  { key: "ddg", label: "DuckDuckGo", name: "DuckDuckGo", urlTemplate: "https://html.duckduckgo.com/html/?q={query}", provider: "template" },
  { key: "brave", label: "Brave（网页）", name: "Brave", urlTemplate: "https://search.brave.com/search?q={query}", provider: "template" },
  { key: "googlecse", label: "Google CSE", name: "Google CSE", urlTemplate: "https://www.googleapis.com/customsearch/v1?key=USER_KEY&cx=CX&q={query}", provider: "template" },
];
type SearchTemplateError = "searchNeedQuery" | "searchNeedHttps" | "searchNeedKey";
function validateSearchTemplate(tpl: string): SearchTemplateError | null {
  if (!tpl.includes("{query}")) return "searchNeedQuery";
  if (!tpl.startsWith("https://")) return "searchNeedHttps";
  return null;
}
function validateSearchEngine(e: { urlTemplate: string; provider?: string; apiKey?: string }): SearchTemplateError | null {
  const p = (e.provider || "template").toLowerCase();
  if (SEARCH_KEY_PROVIDERS.has(p)) {
    if (e.urlTemplate.trim() && !e.urlTemplate.trim().startsWith("https://")) return "searchNeedHttps";
    if (!e.apiKey?.trim()) return "searchNeedKey";
    return null;
  }
  return validateSearchTemplate(e.urlTemplate.trim());
}
/** R96 review 建议项1：数组含任何无效条目不再静默过滤，返回 null（读取失败禁保存）。
 * 只有全部条目满足 {name:string,urlTemplate:string} 才返回规整列表。 */
function coerceEngines(value: unknown): SearchEngine[] | null {
  if (!Array.isArray(value)) return null;
  const out: SearchEngine[] = [];
  for (const entry of value) {
    if (!entry || typeof entry !== "object") return null;
    const o = entry as Record<string, unknown>;
    if (typeof o.name !== "string" || typeof o.urlTemplate !== "string") return null;
    out.push({
      name: String(o.name),
      urlTemplate: String(o.urlTemplate),
      enabled: o.enabled !== false,
      isDefault: o.isDefault === true,
      provider: typeof o.provider === "string" ? o.provider : "template",
      apiKey: typeof o.apiKey === "string" ? o.apiKey : "",
    });
  }
  return out;
}
/** kv_get 的 value 是存入的 JSON 数组本体（非字符串包裹）。
 * R96 review 必修项3：区分「尚无配置」与「读取失败」——found=false 是合法空态（首次配置），
 * 无桥 / 桥调用失败 / 返回 ERROR / 含无效条目才是 null（禁止保存防覆盖）。
 * R96 review 必修项：kvSettingCall 已 async 化（等待主帧凭证），此处 await。 */
async function loadSearchEngines(): Promise<SearchEngine[] | null> {
  if (!hasSettingBridge()) return null;
  const res = await kvSettingCall<{ found?: boolean; value?: unknown }>("kv_get", { namespace: SEARCH_KV_NS, key: SEARCH_KV_KEY });
  if (!res) return null; // 桥调用失败 / 被门禁拒绝：配置状态未知，禁止保存
  if (!res.found) return []; // 键不存在：合法空态，首次配置可保存
  return coerceEngines(res.value); // 值损坏 / 含无效条目：coerceEngines 返回 null，防保存清掉异常数据
}
async function saveSearchEngines(list: SearchEngine[]): Promise<boolean> {
  const res = await kvSettingCall<{ ok?: boolean }>("kv_set", {
    namespace: SEARCH_KV_NS, key: SEARCH_KV_KEY, value_json: JSON.stringify(list),
  });
  return res?.ok === true;
}

export function SettingsPanel({ settings, page, onNavigate, onBack, onClose, onSave, onModelSetup, closing }: Props) {
  const { t, mode, language } = useI18n();
  const [draft, setDraft] = useState<Settings>(settings);
  useEffect(() => { setDraft(prev => !hasSavedSystemPrompt() && isDefaultSystemPrompt(prev.systemPrompt) ? { ...prev, systemPrompt: defaultSystemPrompt() } : prev); }, [language]);
  // R151 F2: 对话内切换模型会把新三元组经 App 的 settings prop 传下来；设置页还开着时
  // 若用户没动过这三个字段（draft 三元组仍等于上一次的 settings），同步到草稿，避免点
  // 保存把旧三元组写回原生；用户正在编辑（draft 已被改过）时绝不用 incoming 覆盖。
  const settingsTripleRef = useRef({ model: settings.model, baseUrl: settings.baseUrl, apiKey: settings.apiKey });
  useEffect(() => {
    const prev = settingsTripleRef.current;
    const next = { model: settings.model, baseUrl: settings.baseUrl, apiKey: settings.apiKey };
    if (prev.model === next.model && prev.baseUrl === next.baseUrl && prev.apiKey === next.apiKey) return;
    settingsTripleRef.current = next;
    setDraft((d) => {
      const dirty = d.model !== prev.model || d.baseUrl !== prev.baseUrl || d.apiKey !== prev.apiKey;
      return dirty ? d : { ...d, ...next };
    });
  }, [settings.model, settings.baseUrl, settings.apiKey]);
  const [themeMode, setThemeMode] = useState<ThemeMode>(() => loadThemeMode());
  const [confirmMode, updateConfirmMode] = useState<ConfirmMode>(() => loadConfirmMode());
  const [termuxStatus, setTermuxStatus] = useState(() => getTermuxStatus());
  const [cronTasks, setCronTasks] = useState<CronTask[]>([]);
  const [cronLoaded, setCronLoaded] = useState(false);
  const [cronDetail, setCronDetail] = useState("");
  const [exactAllowed, setExactAllowed] = useState(() => cronExactAllowed());
  const [projection, setProjection] = useState<ProjectionStatus>(() => getProjectionStatus());
  const [devtools, setDevtools] = useState<DevToolsStatus>(null);
  const [skills, setSkills] = useState<SkillEntry[]>([]);
  const [skillsLoaded, setSkillsLoaded] = useState(false);
  const [skillSource, setSkillSource] = useState("");
  const [skillQuery, setSkillQuery] = useState("");
  const [skillResults, setSkillResults] = useState<SkillResult[] | null>(null);
  const [skillSearching, setSkillSearching] = useState(false);
  const [skillInstalling, setSkillInstalling] = useState("");
  const [skillIndex, setSkillIndex] = useState("");
  const [mcpServers, setMcpServers] = useState<McpServerEntry[]>([]);
  const [mcpLoaded, setMcpLoaded] = useState(false);
  const [mcpDraft, setMcpDraft] = useState({ name: "", url: "", headers: "", trust: false });
  const [mcpBusy, setMcpBusy] = useState("");
  const [mcpStatus, setMcpStatus] = useState<McpServerStatus | null>(null);
  const [memories, setMemories] = useState<MemoryEntry[]>([]);
  const [memoriesLoaded, setMemoriesLoaded] = useState(false);
  const [memoryEdits, setMemoryEdits] = useState<Record<string, string>>({});

  const [creds, setCreds] = useState<SshCredentialMeta[]>([]);
  const [credsLoaded, setCredsLoaded] = useState(false);
  const [external, setExternal] = useState<ExternalStateStatus>(() => externalStateStatus());
  const bodyRef = useRef<HTMLDivElement | null>(null);

  // R96: 自定义搜索引擎（KV namespace=search_engines，单键存 JSON 数组）。
  // R96 review 必修项2：三态——undefined = 加载中（禁编辑禁保存，防把已有配置
  // 覆盖成空数组）；null = KV 读取失败/含无效条目（禁保存防覆盖）；数组 = 就绪。
  const [engines, setEngines] = useState<SearchEngine[] | null | undefined>(undefined);
  const [searchDraft, setSearchDraft] = useState({ name: "", urlTemplate: "", provider: "template", apiKey: "" });
  const [searchPreset, setSearchPreset] = useState("");
  // R96 review 必修项2：加载/保存互斥旗标（ref 防 await 间隙双击重复提交）。
  const savingRef = useRef(false);
  // R96 review 建议项3：刷新动作句柄（effect 内注册，离开页面置 null）。
  const searchRefreshRef = useRef<(() => Promise<void>) | null>(null);
  // R96 review 二轮建议项1：读取请求序号——只有最新请求的结果才写回。
  const searchSeqRef = useRef(0);
  const bridgeOk = hasKvBridge();

  // R63: 子页按需惰性加载（进入页面才拉数据，替代旧版全量 useState 平铺）。
  useEffect(() => {
    // R96 review 必修项：loadSearchEngines 已 async 化，页面快速切换时旧 promise
    // 结果不要覆盖新页（局部 cancelled 标志）。
    let cancelled = false;
    if (page === "automation") { setCronTasks(cronList()); setExactAllowed(cronExactAllowed()); setCronLoaded(true); }
    if (page === "skills") { try { setSkills(JSON.parse(skillManage("list"))); } catch { setSkills([]); } setSkillsLoaded(true); }
    if (page === "mcp") {
      try { setMcpServers(JSON.parse(mcpManage("list"))); } catch { setMcpServers([]); }
      try { setMcpStatus(JSON.parse(mcpManage("serverStatus"))); } catch { setMcpStatus(null); }
      setMcpLoaded(true);
    }
    if (page === "ssh") { setCreds(sshCredentialsList()); setCredsLoaded(true); }
    if (page === "memory") {
      // 浏览器预览没有记忆桥：直接显示空列表，不弹「桥不可用」。
      if (hasBridge()) {
        try { setMemories(memoryCall<MemoryEntry[]>("memory_get_all")); }
        catch (e) { showError(String(e)); }
      }
      setMemoriesLoaded(true);
    }
    if (page === "data" && hasBridge()) { setTermuxStatus(getTermuxStatus()); setProjection(getProjectionStatus()); setDevtools(hasBridge() ? getDevToolsStatus() : null); }
    if (page === "storage") setExternal(externalStateStatus());
    if (page === "search") {
      // R96 review 二轮建议项1：进入页面先重置加载态（清掉上一次会话残留的
      // 数组/null），读取与刷新统一走队列（串行 + 最新请求覆盖旧请求），
      // 快速进出页面/连点刷新时旧 promise 不会乱序写回。
      setEngines(undefined);
      searchSeqRef.current += 1;
      const seq = searchSeqRef.current;
      const runLoad = async () => {
        const list = await loadSearchEngines();
        if (!cancelled && seq === searchSeqRef.current) setEngines(list);
      };
      void runLoad();
      // R96 review 建议项3：刷新按钮 async 化——刷新与首次加载共享同一个
      // cancelled 标志（cleanup 统一置 true），页面切走后旧 promise 不再写入。
      searchRefreshRef.current = async () => {
        searchSeqRef.current += 1;
        const mySeq = searchSeqRef.current;
        // 刷新开始即回加载态：列表隐藏、编辑/保存挂起，避免刷新期间保存旧列表。
        setEngines(undefined);
        const list = await loadSearchEngines();
        if (!cancelled && mySeq === searchSeqRef.current) setEngines(list);
      };
    }
    if (bodyRef.current) bodyRef.current.scrollTop = 0;
    return () => { cancelled = true; searchRefreshRef.current = null; };
  }, [page]);

  // 原生录入 / 编辑界面返回后自动刷新元数据列表（两侧不共享状态）。
  useEffect(() => {
    if (page !== "ssh") return;
    const onVisible = () => {
      if (document.visibilityState === "visible") setCreds(sshCredentialsList());
    };
    document.addEventListener("visibilitychange", onVisible);
    return () => document.removeEventListener("visibilitychange", onVisible);
  }, [page]);

  const refreshCron = () => { setCronTasks(cronList()); setExactAllowed(cronExactAllowed()); };
  const refreshSkills = () => { try { setSkills(JSON.parse(skillManage("list"))); } catch { setSkills([]); } };

  // R96: 引擎列表就地编辑、默认标记、新增与整体保存。
  const updateEngine = (index: number, patch: Partial<SearchEngine>) =>
    // R96 review 二轮必修项2：非就绪态（undefined/null）不产生编辑——防 null 态
    // 下 update 把 null 规整为数组、保存按钮随之点亮覆盖未知配置。
    setEngines(prev => (Array.isArray(prev) ? prev.map((e, i) => i === index ? { ...e, ...patch } : e) : prev));
  const setEngineDefault = (index: number) =>
    // R96 review 三轮必修项3：与 updateEngine 同口径——仅在数组就绪态修改，
    // undefined/null 态经 `?? []` 规整会把未知配置重新开放保存。
    setEngines(prev => (Array.isArray(prev) ? prev.map((e, i) => ({ ...e, isDefault: i === index })) : prev));
  const removeEngine = (index: number) =>
    setEngines(prev => (Array.isArray(prev) ? prev.filter((_, i) => i !== index) : prev));
  const applySearchPreset = (key: string) => {
    setSearchPreset(key);
    const p = SEARCH_PRESETS.find(x => x.key === key);
    if (p) setSearchDraft({ name: p.name, urlTemplate: p.urlTemplate, provider: p.provider, apiKey: "" });
  };
  const addSearchEngine = () => {
    // R96 review 二轮必修项2：null（读取失败，配置状态未知）下禁止新增——否则
    // prev ?? [] 规整出新数组，保存会把未知配置覆盖成 [新引擎]。与 undefined
    // 同口径，只有「键不存在→[]」或「读到有效数组」才开放编辑。
    if (!bridgeOk || !Array.isArray(engines)) return;
    const name = searchDraft.name.trim();
    const urlTemplate = searchDraft.urlTemplate.trim();
    const provider = searchDraft.provider || "template";
    const apiKey = searchDraft.apiKey.trim();
    if (!name) { showError(t("searchNeedName")); return; }
    const err = validateSearchEngine({ ...searchDraft, urlTemplate, provider, apiKey });
    if (err) { showError(t(err)); return; }
    setEngines(prev => [...(prev ?? []), { name, urlTemplate, provider, apiKey, enabled: true, isDefault: (prev ?? []).length === 0 }]);
    setSearchDraft({ name: "", urlTemplate: "", provider: "template", apiKey: "" });
    setSearchPreset("");
  };
  const persistSearchEngines = async () => {
    // R96 review 必修项2：undefined（加载中）与 null（读取失败/含无效条目）都拒绝
    // 保存——此时写入会把未知状态覆盖掉。保存期间也挂起重复提交（savingRef）。
    if (!bridgeOk || engines == null) return;
    if (savingRef.current) return;
    savingRef.current = true;
    try {
      for (const e of engines) {
        if (!e.name.trim()) { showError(t("searchNeedName")); return; }
        const err = validateSearchEngine(e);
        if (err) { showError(`${e.name}: ${t(err)}`); return; }
      }
      // R96 review 建议项2：名称重复（忽略大小写）拒绝保存——native 端按忽略
      // 大小写取首个命中，重名会让 engine 参数指向不确定的引擎。
      const seen = new Set<string>();
      for (const e of engines) {
        const key = e.name.trim().toLowerCase();
        if (seen.has(key)) { showError(t("searchDupName", { name: e.name.trim() })); return; }
        seen.add(key);
      }
      let seenDefault = false;
      const normalized: SearchEngine[] = engines.map(e => {
        const isDefault = e.enabled && e.isDefault && !seenDefault;
        if (isDefault) seenDefault = true;
        return { ...e, name: e.name.trim(), urlTemplate: e.urlTemplate.trim(), provider: e.provider || "template", apiKey: (e.apiKey || "").trim(), isDefault };
      });
      if (await saveSearchEngines(normalized)) { setEngines(normalized); showSuccess(t("saved")); }
      else showError(t("modelSaveFailed"));
    } finally {
      savingRef.current = false;
    }
  };

  // 桥调用是同步阻塞的：先把「搜索中 / 安装中」画出来再发起请求，否则按钮毫无反馈。
  const searchSkills = () => {
    const query = skillQuery.trim();
    if (!query) { setSkillResults([]); return; }
    setSkillSearching(true);
    window.setTimeout(() => {
      const raw = skillManage("search", "", query);
      let next: SkillResult[] = [];
      try { next = (JSON.parse(raw) as SkillResult[]).filter((item) => !!item?.source); }
      catch { showResult(raw.startsWith("ERROR:") ? raw : "ERROR: 搜索结果解析失败"); }
      setSkillResults(next);
      setSkillSearching(false);
    }, 0);
  };
  const installSkill = (source: string, onSuccess?: () => void) => {
    const value = source.trim();
    if (!value) return;
    setSkillInstalling(value);
    window.setTimeout(() => {
      const raw = skillManage("install", "", value);
      setSkillInstalling("");
      showResult(raw);
      if (raw.startsWith("ERROR:")) return;
      refreshSkills();
      setSkillResults((prev) => prev?.map((item) => (item.source === value ? { ...item, installed: true } : item)) ?? prev);
      onSuccess?.();
    }, 0);
  };
  const rateSkill = (name: string, stars: number) => {
    const raw = skillManage("rate", name, String(stars));
    if (raw.startsWith("ERROR:")) showError(raw); else refreshSkills();
  };
  const shareSkill = (name: string) => {
    const raw = skillManage("share", name);
    if (raw.startsWith("ERROR:")) showError(raw); else showSuccess(t("skillShared"));
  };
  const updateSkill = (name: string) => {
    setSkillInstalling(`update:${name}`);
    window.setTimeout(() => {
      const raw = skillManage("update", name);
      setSkillInstalling("");
      showResult(raw);
      if (!raw.startsWith("ERROR:")) refreshSkills();
    }, 0);
  };

  // ===== MCP 客户端 / 反向 server =====
  const refreshMcp = () => {
    try { setMcpServers(JSON.parse(mcpManage("list"))); } catch { setMcpServers([]); }
    try { setMcpStatus(JSON.parse(mcpManage("serverStatus"))); } catch { setMcpStatus(null); }
  };
  const addMcp = () => {
    const name = mcpDraft.name.trim();
    const url = mcpDraft.url.trim();
    if (!name || !url) { showError(t("mcpNeedNameUrl")); return; }
    let headers: Record<string, string> | undefined;
    if (mcpDraft.headers.trim()) {
      try {
        const parsed = JSON.parse(mcpDraft.headers);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error("object");
        headers = parsed as Record<string, string>;
      } catch { showError(t("mcpBadHeaders")); return; }
    }
    setMcpBusy("add");
    window.setTimeout(() => {
      const raw = mcpManage("add", name, JSON.stringify({ url, headers, trust: mcpDraft.trust }));
      setMcpBusy("");
      if (raw.startsWith("ERROR:")) showError(raw);
      else { setMcpDraft({ name: "", url: "", headers: "", trust: false }); refreshMcp(); showSuccess(t("mcpAdded")); }
    }, 0);
  };
  const toggleMcp = (name: string, enabled: boolean) => {
    const raw = mcpManage("enable", name, String(enabled));
    if (raw.startsWith("ERROR:")) showError(raw); else refreshMcp();
  };
  const removeMcp = async (name: string) => {
    if (!(await appConfirm(t("mcpRemoveConfirm", { name })))) return;
    const raw = mcpManage("remove", name, "true");
    if (raw.startsWith("ERROR:")) showError(raw); else refreshMcp();
  };
  const reloadMcp = () => {
    setMcpBusy("reload");
    window.setTimeout(() => {
      const raw = mcpManage("reload");
      setMcpBusy("");
      try {
        const summary = JSON.parse(raw) as { toolCount?: number; failed?: string[] };
        if (summary.failed?.length) showError(summary.failed.join("；"));
        else showSuccess(t("mcpReloaded", { count: String(summary.toolCount ?? 0) }));
      } catch { showError(raw); }
      refreshMcp();
    }, 0);
  };
  const startMcpServer = () => {
    const port = mcpStatus?.port ?? 8765;
    const raw = mcpManage("serverStart", "", JSON.stringify({ port, all: false }));
    try { setMcpStatus(JSON.parse(raw) as McpServerStatus); showSuccess(t("mcpServerStarted")); }
    catch { showError(raw); }
  };
  const stopMcpServer = () => {
    const raw = mcpManage("serverStop");
    try { setMcpStatus(JSON.parse(raw) as McpServerStatus); showSuccess(t("mcpServerStopped")); }
    catch { showError(raw); }
  };
  const refreshMemories = () => {
    try { setMemories(memoryCall<MemoryEntry[]>("memory_get_all")); }
    catch (e) { showError(String(e)); }
  };
  const saveMemory = (id: string) => {
    try { memoryCall("memory_update", { id, content: memoryEdits[id] ?? memories.find(m => m.id === id)?.content ?? "" }); showSuccess(t("saved")); refreshMemories(); }
    catch (e) { showError(String(e)); }
  };
  const deleteMemory = (id: string) => {
    try { memoryCall("memory_delete", { id }); refreshMemories(); }
    catch (e) { showError(String(e)); }
  };

  useEffect(() => {
    if (!hasBridge() || (page !== "data" && page !== "home")) return;
    const refresh = () => { setTermuxStatus(getTermuxStatus()); setProjection(getProjectionStatus()); };
    refresh();
    const timer = window.setInterval(refresh, 4000);
    return () => window.clearInterval(timer);
  }, [page]);

  // 状态查询带回来的错误（DevTools / 投屏）同样走顶部 toast，不再各写一套红字。
  // 浏览器预览下这些原生能力整体不可用（页面已有「浏览器预览模式」说明），不弹错误。
  useEffect(() => {
    if (!hasBridge()) return;
    if (devtools?.error) showError(devtools.error);
    if (projection.error) showError(projection.error);
  }, [devtools?.error, projection.error, t]);

  const askHealth = () => {
    const ack = requestHealthPermission();
    showResult(ack.message ?? "");
  };

  const askProjection = () => {
    const ack = requestProjectionConsent();
    showResult(ack.message ?? "");
    window.setTimeout(() => setProjection(getProjectionStatus()), 1500);
  };

  const save = () => {
    const next: Props["settings"] = {
      ...draft,
      baseUrl: draft.baseUrl.trim().replace(/\/+$/, ""),
      model: draft.model.trim(),
      systemPrompt: draft.systemPrompt.trim(),
    };
    try {
      persistSettings(next);
      onSave(next);
      onClose();
    } catch { showError(t("modelSaveFailed")); }
  };

  // ===== 设置首页（宫格导航）=====
  const homeItems: Array<{ key: SettingsPage; group: "assistant" | "extend" | "device" | "other"; icon: IconName; tint: string; title: string; sub: string; badge?: string; badgeTone?: "ok" | "warn" | "count" }> = [
    { key: "model", group: "assistant", icon: "zap", tint: "#3b82f6", title: t("modelSettings"), sub: draft.model || t("modelNotConfigured"), badge: draft.apiKey || settings.apiKey ? t("connected") : t("modelNotConfigured"), badgeTone: (draft.apiKey || settings.apiKey) ? "ok" : "warn" },
    { key: "prompt", group: "assistant", icon: "pencil", tint: "#e11d48", title: t("promptGroup"), sub: t("promptSub") },
    { key: "appearance", group: "assistant", icon: "palette", tint: "#8b5cf6", title: t("appearanceLang"), sub: `${t(themeMode)} · ${language === "zh" ? t("chinese") : t("english")}` },
    { key: "memory", group: "assistant", icon: "brain", tint: "#a855f7", title: t("memory"), sub: t("memoryNote"), badge: memoriesLoaded ? `${memories.length}` : undefined, badgeTone: "count" },
    { key: "skills", group: "extend", icon: "puzzle", tint: "#10b981", title: t("skills"), sub: `${t("install")} · ${t("enabled")} · ${t("search")}`, badge: skillsLoaded ? `${skills.length}` : undefined, badgeTone: "count" },
    { key: "mcp", group: "extend", icon: "plug", tint: "#0ea5e9", title: t("mcpTitle"), sub: t("mcpHomeSub"), badge: mcpLoaded ? `${mcpServers.length}` : undefined, badgeTone: "count" },
    { key: "automation", group: "extend", icon: "timer", tint: "#f59e0b", title: t("cron"), sub: t("cronNote"), badge: cronLoaded ? `${cronTasks.length}` : undefined, badgeTone: "count" },
    { key: "automationTemplates", group: "extend", icon: "sparkles", tint: "#d97706", title: t("automationTemplates"), sub: t("automationTemplatesSub") },
    { key: "search", group: "extend", icon: "search", tint: "#f97316", title: t("searchEngines"), sub: t("searchEnginesSub") },
    { key: "ssh", group: "extend", icon: "key", tint: "#f43f5e", title: t("sshCredentials"), sub: t("sshCredentialsGroupSub"), badge: credsLoaded ? `${creds.length}` : undefined, badgeTone: "count" },
    { key: "storage", group: "device", icon: "hard-drive", tint: "#14b8a6", title: t("storageGroup"), sub: external.degraded ? t("storageModeDegraded") : t("storageModePublic"), badge: external.hasSnapshot ? "ok" : undefined, badgeTone: external.hasSnapshot ? "ok" : "warn" },
    { key: "extensions", group: "device", icon: "toolbox", tint: "#0ea5e9", title: t("extensionsGroup"), sub: "Termux · DevTools" },
    { key: "camera", group: "device", icon: "camera", tint: "#22c55e", title: t("cameraShutter"), sub: t("cameraShutterSub") },
    { key: "lumeFlash", group: "device", icon: "download", tint: "#0ea5e9", title: t("lumeFlash"), sub: t("lumeFlashSub") },
    { key: "localModel", group: "device", icon: "brain", tint: "#a855f7", title: t("localModel"), sub: t("localModelSub") },
    { key: "data", group: "device", icon: "bar-chart", tint: "#06b6d4", title: t("dataGroup"), sub: `${t("health")} · ${t("projection")}` },
    { key: "about", group: "other", icon: "info", tint: "#64748b", title: t("about"), sub: `${t("version")} ${getAppVersion()}` },
  ];
  const homeGroups: Array<{ id: "assistant" | "extend" | "device" | "other"; label: string }> = [
    { id: "assistant", label: t("settingsGroupAssistant") },
    { id: "extend", label: t("settingsGroupExtend") },
    { id: "device", label: t("settingsGroupDevice") },
    { id: "other", label: t("settingsGroupOther") },
  ];

  // ===== 子页公共骨架（顶栏与首页、模型向导共用 SettingsHead）=====
  // footer 用于「保存」这类需要常驻可见的操作：它挂在滚动区外，长表单滚到底也能直接点到。
  const sub = (title: string, children: React.ReactNode, footer?: React.ReactNode) => (
    <div className="settings-subpage">
      <SettingsHead title={title} backLabel={t("back")} onBack={onBack} />
      <div className="settings-body" ref={bodyRef}>{children}</div>
      {footer && <div className="settings-foot settings-foot-actions">{footer}</div>}
    </div>
  );
  const section = (title: string, children: React.ReactNode) => (
    <section className="settings-section">
      <h3 className="settings-section-title">{title}</h3>
      <div className="settings-card">{children}</div>
    </section>
  );

  // ===== 各子页内容 =====
  // 与首次启动向导共用同一份 ModelFields（服务商卡片 + Base URL / Key / 模型 + 拉取列表）。
  const modelPage = sub(t("modelSettings"),
    <>
      <div className="settings-card settings-card-form">
        <ModelFields settings={draft} onChange={(patch) => setDraft((prev) => ({ ...prev, ...patch }))} />
      </div>
      {/* R151: 模型档案（secure/model_profiles）——新增/删除/使用，切换走 model_switch 工具。 */}
      {section(t("modelProfiles"), (
        <ModelProfiles
          settings={settings}
          onSwitched={(next) => { setDraft(next); onSave(next); }}
        />
      ))}
    </>,
    <>
      <button type="button" className="btn-ghost" onClick={onModelSetup}>{t("modelTestSave")}</button>
      <button type="button" className="btn-primary" onClick={save}>{t("save")}</button>
    </>,
  );

  const promptPage = sub(t("promptGroup"), <>
    <p className="settings-page-note">{t("promptNote")}</p>
    {section(t("systemPrompt"), (
      <label className="field">
        <textarea rows={14} value={draft.systemPrompt} onChange={(e) => setDraft({ ...draft, systemPrompt: e.target.value })} placeholder={t("systemPromptPlaceholder")} />
      </label>
    ))}
  </>, <>
    <button type="button" className="btn-ghost" onClick={async () => {
      if (!(await appConfirm(t("promptResetConfirm")))) return;
      setDraft((prev) => ({ ...prev, systemPrompt: defaultSystemPrompt() }));
    }}>{t("promptReset")}</button>
    <button type="button" className="btn-primary" onClick={save}>{t("save")}</button>
  </>);

  const appearancePage = sub(t("appearanceLang"), <>
    {section(t("appearance"), <>
      <div className="theme-segmented" role="radiogroup" aria-label={t("appearance")}>
        {THEME_OPTIONS.map((option) => (
          <button key={option} type="button" role="radio" aria-checked={themeMode === option} className={themeMode === option ? "active" : ""}
            onClick={() => { setTheme(option); setThemeMode(option); }}>{t(option)}</button>
        ))}
      </div>
      <p className="settings-card-note">{t("themeNote")}</p>
    </>)}
    {section(t("language"), <>
      <div className="theme-segmented" role="radiogroup" aria-label={t("language")}>
        {(["system", "zh", "en"] as LanguageMode[]).map(value => (
          <button key={value} type="button" role="radio" aria-checked={mode === value} className={mode === value ? "active" : ""}
            onClick={() => setLanguageMode(value)}>{value === "system" ? t("system") : value === "zh" ? t("chinese") : t("english")}</button>
        ))}
      </div>
    </>)}
    {section(t("operationConfirm"), <>
      <div className="theme-segmented" role="radiogroup" aria-label={t("operationConfirm")}>
        {CONFIRM_OPTIONS.map(value => (
          <button key={value} type="button" role="radio" aria-checked={confirmMode === value} className={confirmMode === value ? "active" : ""}
            onClick={() => { setConfirmMode(value); updateConfirmMode(value); }}>{t(CONFIRM_LABELS[value])}</button>
        ))}
      </div>
      <p className="settings-card-note">{t("confirmModeNote")}</p>
    </>)}
  </>);

  const memoryPage = sub(t("memory"), <>
    <p className="settings-page-note">{t("memoryNote")}</p>
    {section(`${t("coreMemory")} (${memories.filter(m => m.core).length}/10)`, <>
      {memories.length === 0 && <p className="settings-empty">{t("memoryEmpty")}</p>}
      {memories.filter(m => m.core).map(m => (
        <div className="memory-item" key={m.id}>
          {m.category && <span className="memory-cat">{m.category}</span>}
          <textarea rows={2} maxLength={500} value={memoryEdits[m.id] ?? m.content} onChange={e => setMemoryEdits({ ...memoryEdits, [m.id]: e.target.value })} />
          <div className="memory-item-foot">
            <button type="button" className="btn-ghost btn-sm" onClick={() => deleteMemory(m.id)}>{t("delete")}</button>
            <button type="button" className="btn-primary btn-sm" onClick={() => saveMemory(m.id)}>{t("save")}</button>
          </div>
        </div>
      ))}
    </>)}
    {section(`${t("archivedMemory")} (${memories.filter(m => !m.core).length}/200)`, <>
      {memories.length > 0 && memories.filter(m => !m.core).length === 0 && <p className="settings-empty">{t("none")}</p>}
      {memories.filter(m => !m.core).map(m => (
        <div className="memory-item" key={m.id}>
          <p className="memory-text">{m.content}</p>
          <div className="memory-item-foot">
            <button type="button" className="btn-ghost btn-sm" onClick={() => deleteMemory(m.id)}>{t("delete")}</button>
          </div>
        </div>
      ))}
    </>)}
    <div className="settings-card-actions">
      <button type="button" className="btn-ghost" onClick={async () => {
        if (!(await appConfirm(t("clearConfirm")))) return;
        try { memoryCall("memory_delete_all", { confirm: true }); refreshMemories(); showSuccess(t("cleared")); }
        catch (e) { showError(String(e)); }
      }}>{t("clearMemory")}</button>
    </div>
  </>);

  const automationPage = sub(t("cron"), <>
    <p className="settings-page-note">{t("cronNote")}</p>
    {!exactAllowed && hasBridge() && <div className="settings-alert">
      <span>{t("exactAlarmMissing")}</span>
      <button type="button" className="btn-ghost btn-sm" onClick={() => { showResult(cronOpenExactSettings()); window.setTimeout(refreshCron, 1000); }}>{t("exactAlarmSettings")}</button>
    </div>}
    {cronTasks.length === 0
      ? <p className="settings-empty">{t("cronEmpty")}</p>
      : <div className="settings-list">
          {cronTasks.map((task) => (
            <div key={task.id} className={`settings-list-item${task.enabled ? "" : " is-off"}`}>
              <div className="settings-list-head">
                <button type="button" className="settings-list-toggle" aria-expanded={cronDetail === task.id}
                  onClick={() => setCronDetail(cronDetail === task.id ? "" : task.id)}>
                  <span className="settings-list-title">{task.name}</span>
                  <span className="settings-list-sub">{task.schedule} · {task.kind}</span>
                </button>
                <label className="settings-switch">
                  <input type="checkbox" checked={task.enabled} onChange={(e) => { showResult(cronToggle(task.id, e.target.checked)); refreshCron(); }} />
                  <span>{t("enabled")}</span>
                </label>
                <button type="button" className="icon-btn settings-list-remove" aria-label={t("delete")}
                  onClick={async () => { if (await appConfirm(t("deleteCronConfirm", { name: task.name }))) { showResult(cronDelete(task.id)); refreshCron(); } }}><Icon name="x" size={13} /></button>
              </div>
              {cronDetail === task.id && (
                <dl className="settings-rows">
                  <div className="settings-row"><dt>{t("lastRun")}</dt><dd>{task.lastRun ? new Date(task.lastRun).toLocaleString() : t("neverRun")}</dd></div>
                  <div className="settings-row"><dt>{t("nextRun")}</dt><dd>{task.nextRun ? new Date(task.nextRun).toLocaleString() : t("paused")}</dd></div>
                  <div className="settings-row"><dt>{t("lastResult")}</dt><dd>{task.lastResult || t("none")}</dd></div>
                </dl>
              )}
            </div>
          ))}
        </div>}
    <div className="settings-card-actions">
      <button type="button" className="btn-ghost" onClick={() => { showResult(cronPauseAll()); refreshCron(); }}>{t("pauseAll")}</button>
      <button type="button" className="btn-ghost" onClick={refreshCron}>{t("refresh")}</button>
    </div>
  </>);

  const extensionsPage = sub(t("extensionsGroup"), <>
    {section(t("scriptBackend"), <>
      <p className="settings-card-note">{t("termuxNote")}</p>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" onClick={() => { showResult(grantTermuxPermission()); setTermuxStatus(getTermuxStatus()); }}>{t("termuxGrant")}</button>
      </div>
    </>)}
    {section(t("devtools"), <>
      <p className="settings-card-note">{t("devtoolsNote")}</p>
      {devtools && devtools.pages.length > 0 && (
        <p className="settings-card-note">{t("debugPages")} {devtools.pages.length}：{devtools.pages.slice(0, 4).map((p) => p.title || p.url).join(" · ")}{devtools.pages.length > 4 ? " …" : ""}</p>
      )}
      <div className="settings-card-actions">
        <button type="button" className={devtools?.enabled ? "btn-ghost" : "btn-primary"} onClick={() => {
          const ack = setDevToolsEnabled(!devtools?.enabled);
          showResult(ack.message ?? "");
          window.setTimeout(() => setDevtools(getDevToolsStatus()), 600);
        }}>{devtools?.enabled ? t("disableDebug") : t("enableDebug")}</button>
        <button type="button" className="btn-ghost" onClick={() => setDevtools(getDevToolsStatus())}>{t("refreshStatus")}</button>
      </div>
    </>)}
  </>);

  // ===== 技能（独立分类）=====
  const skillsPage = sub(t("skills"), <>
    {section(`${t("skillsInstalled")} · ${skills.length}`, <>
      <div className="settings-card-actions">
        <button type="button" className="btn-ghost" onClick={refreshSkills}>{t("refreshStatus")}</button>
        <button type="button" className="btn-ghost" onClick={() => { showResult(skillManage("reload")); refreshSkills(); }}>{t("skillRefresh")}</button>
      </div>
      {skills.length === 0
        ? <p className="settings-empty">{t("skillsEmpty")}</p>
        : <div className="skill-list">{skills.map((skill) => (
            <div key={skill.name} className={`skill-row${skill.enabled ? "" : " skill-row-off"}`}>
              <div className="skill-row-main">
                <span className="skill-name">{skill.name}</span>
                {skill.version && <span className="skill-version">v{skill.version}</span>}
                {skill.updateAvailable && (
                  <button type="button" className="skill-update" disabled={skillInstalling === `update:${skill.name}`}
                    title={skill.latestVersion} onClick={() => updateSkill(skill.name)}>{t("skillUpdate")}</button>
                )}
                <label className="settings-switch">
                  <input type="checkbox" checked={skill.enabled}
                    onChange={(e) => { showResult(skillManage("enable", skill.name, String(e.target.checked))); refreshSkills(); }} />
                  <span>{t("enabled")}</span>
                </label>
              </div>
              {skill.description && <p className="skill-desc">{skill.description}</p>}
              <div className="skill-row-foot">
                <span className="skill-stars" title={t("skillRateHint")}>
                  {[1, 2, 3, 4, 5].map((n) => (
                    <button key={n} type="button" className={`skill-star${(skill.userRating ?? 0) >= n ? " on" : ""}`}
                      onClick={() => rateSkill(skill.name, n)} aria-label={t("skillRateN", { n: String(n) })}>★</button>
                  ))}
                </span>
                {(skill.ratingCount ?? 0) > 0 && (
                  <span className="skill-badge">{(skill.rating ?? 0).toFixed(1)} · {skill.ratingCount}</span>
                )}
                <span className="skill-badge">{skill.toolCount} {t("toolsCount")}</span>
                <span className="skill-source" title={skill.source}>{skill.source}</span>
                <button type="button" className="skill-share" onClick={() => shareSkill(skill.name)}>{t("share")}</button>
                <button type="button" className="skill-remove" onClick={async () => {
                  if (!(await appConfirm(t("deleteSkillConfirm", { name: skill.name })))) return;
                  showResult(skillManage("delete", skill.name, "true"));
                  refreshSkills();
                }}>{t("delete")}</button>
              </div>
            </div>
          ))}</div>}
    </>)}
    {section(t("skillInstallTitle"), <>
      <label className="field"><span>{t("skillSource")}</span>
        <input value={skillSource} onChange={(e) => setSkillSource(e.target.value)} placeholder="https://github.com/user/skill-repo"
          autoCapitalize="none" autoCorrect="off" spellCheck={false} />
      </label>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" disabled={!!skillInstalling}
          onClick={() => installSkill(skillSource, () => setSkillSource(""))}>{t("install")}</button>
      </div>
      <p className="settings-card-note">{t("skillInstallNote")}</p>
    </>)}
    {section(t("skillDiscoverTitle"), <>
      <div className="skill-search">
        <input value={skillQuery} onChange={(e) => setSkillQuery(e.target.value)} placeholder={t("skillSearch")}
          onKeyDown={(e) => { if (e.key === "Enter") searchSkills(); }} />
        <button type="button" className="btn-ghost" disabled={skillSearching} onClick={searchSkills}>
          {skillSearching ? t("skillSearching") : t("search")}
        </button>
      </div>
      {skillResults !== null && (skillResults.length === 0
        ? <p className="settings-empty">{skillSearching ? t("skillSearching") : t("skillSearchEmpty")}</p>
        : <div className="skill-list skill-results">{skillResults.map((item) => {
            const busy = !!skillInstalling && skillInstalling === item.source;
            return (
              <div key={item.source} className="skill-row">
                <div className="skill-row-main">
                  <span className="skill-name">{item.name || item.repo || item.source}</span>
                  {item.version && <span className="skill-version">v{item.version}</span>}
                  <button type="button" className="btn-primary skill-install" disabled={item.installed || busy}
                    onClick={() => installSkill(item.source)}>
                    {item.installed ? t("skillInstalled") : busy ? t("installing") : t("install")}
                  </button>
                </div>
                {item.description && <p className="skill-desc">{item.description}</p>}
                <div className="skill-row-foot">
                  {(item.ratingCount ?? 0) > 0 && (
                    <span className="skill-badge">{(item.rating ?? 0).toFixed(1)} · {item.ratingCount}</span>
                  )}
                  <span className="skill-source" title={item.source}>{item.repo || item.source}</span>
                </div>
              </div>
            );
          })}</div>)}
      <details className="settings-details">
        <summary>{t("skillIndexTitle")}</summary>
        <div className="skill-search">
          <input value={skillIndex} onChange={(e) => setSkillIndex(e.target.value)} placeholder={t("skillIndex")} />
          <button type="button" className="btn-ghost" onClick={() => showResult(skillManage("index", "", skillIndex))}>{t("saveIndex")}</button>
        </div>
      </details>
    </>)}
  </>);

  // ===== MCP：外部工具生态客户端 + 反向 server =====
  const mcpPage = sub(t("mcpTitle"), <>
    <p className="settings-page-note">{t("mcpNote")}</p>
    {section(`${t("mcpServers")} · ${mcpServers.length}`, <>
      <div className="settings-card-actions">
        <button type="button" className="btn-ghost" onClick={refreshMcp}>{t("refreshStatus")}</button>
        <button type="button" className="btn-primary" disabled={mcpBusy === "reload"} onClick={reloadMcp}>
          {mcpBusy === "reload" ? t("mcpReloading") : t("mcpReload")}
        </button>
      </div>
      {!mcpLoaded
        ? null
        : mcpServers.length === 0
          ? <p className="settings-empty">{t("mcpEmpty")}</p>
          : <div className="skill-list">{mcpServers.map((server) => (
              <div key={server.name} className={`skill-row${server.enabled ? "" : " skill-row-off"}`}>
                <div className="skill-row-main">
                  <span className="skill-name">{server.name}</span>
                  <span className="skill-badge">{server.toolCount} {t("toolsCount")}</span>
                  <label className="settings-switch">
                    <input type="checkbox" checked={server.enabled}
                      onChange={(e) => toggleMcp(server.name, e.target.checked)} />
                    <span>{t("enabled")}</span>
                  </label>
                </div>
                <div className="skill-row-foot">
                  <span className="skill-source" title={server.url}>{server.url}</span>
                  <button type="button" className="skill-remove" onClick={() => void removeMcp(server.name)}>{t("delete")}</button>
                </div>
                {server.lastError && <p className="skill-desc mcp-error">{server.lastError}</p>}
              </div>
            ))}</div>}
    </>)}
    {section(t("mcpAddTitle"), <>
      <label className="field"><span>{t("mcpName")}</span>
        <input value={mcpDraft.name} onChange={(e) => setMcpDraft({ ...mcpDraft, name: e.target.value })}
          autoCapitalize="none" autoCorrect="off" spellCheck={false} />
      </label>
      <label className="field"><span>{t("mcpUrl")}</span>
        <input value={mcpDraft.url} onChange={(e) => setMcpDraft({ ...mcpDraft, url: e.target.value })}
          placeholder="https://example.com/mcp" autoCapitalize="none" autoCorrect="off" spellCheck={false} />
      </label>
      <label className="field"><span>{t("mcpHeaders")}</span>
        <textarea rows={3} value={mcpDraft.headers} onChange={(e) => setMcpDraft({ ...mcpDraft, headers: e.target.value })}
          placeholder={t("mcpHeadersPlaceholder")} spellCheck={false} />
      </label>
      <label className="settings-switch">
        <input type="checkbox" checked={mcpDraft.trust} onChange={(e) => setMcpDraft({ ...mcpDraft, trust: e.target.checked })} />
        <span>{t("mcpTrust")}</span>
      </label>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" disabled={mcpBusy === "add"} onClick={addMcp}>
          {mcpBusy === "add" ? t("mcpAdding") : t("mcpAdd")}
        </button>
      </div>
      <p className="settings-card-note">{t("mcpTrustNote")}</p>
    </>)}
    {section(t("mcpServerTitle"), <>
      <p className="settings-card-note">{t("mcpServerNote")}</p>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" disabled={!!mcpStatus?.running} onClick={startMcpServer}>{t("mcpServerStart")}</button>
        <button type="button" className="btn-ghost" disabled={!mcpStatus?.running} onClick={stopMcpServer}>{t("mcpServerStop")}</button>
        <button type="button" className="btn-ghost" onClick={refreshMcp}>{t("refreshStatus")}</button>
      </div>
      {mcpStatus && <>
        <p className="settings-card-note">
          <b>{mcpStatus.running ? t("mcpRunning") : t("mcpStopped")}</b> · {mcpStatus.toolCount} {t("toolsCount")}
        </p>
        <label className="field"><span>{t("mcpEndpoint")}</span><input readOnly value={mcpStatus.url} /></label>
        <label className="field"><span>{t("mcpToken")}</span><input readOnly value={mcpStatus.token} /></label>
        <p className="settings-card-note">{mcpStatus.hint || t("mcpServerHint")}</p>
      </>}
    </>)}
  </>);

  // ===== SSH 凭据（独立分类）=====
  const sshPage = sub(t("sshCredentials"), <>
    {section(`${t("sshCredentialList")} (${creds.length})`, <>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" onClick={() => showResult(sshCredentialsOpen())}>{t("sshCredentialAdd")}</button>
        <button type="button" className="btn-ghost" onClick={() => setCreds(sshCredentialsList())}>{t("refreshStatus")}</button>
      </div>
      {creds.length === 0
        ? <p className="settings-empty">{t("sshCredentialEmpty")}</p>
        : <div className="cred-list">{creds.map((cred) => (
          <div key={cred.nickname} className="cred-row">
            <span className="cred-avatar" aria-hidden="true"><Icon name="key" size={17} /></span>
            <span className="cred-row-info">
              <b>{cred.nickname}</b>
              <small>{cred.user}@{cred.host}:{cred.port}</small>
            </span>
            <span className="skill-badge">{cred.authType}</span>
            <div className="cred-row-actions">
              <button type="button" className="btn-ghost btn-sm" onClick={() => showResult(sshCredentialEdit(cred.nickname))}>{t("sshCredentialEdit")}</button>
              <button type="button" className="btn-ghost btn-sm cred-delete" onClick={async () => {
                if (!(await appConfirm(t("sshCredentialDeleteConfirm", { name: cred.nickname })))) return;
                showResult(sshCredentialDelete(cred.nickname));
                setCreds(sshCredentialsList());
              }}>{t("delete")}</button>
            </div>
          </div>
        ))}</div>}
      <p className="settings-card-note">{t("sshCredentialEditNote")}</p>
    </>)}
    <p className="settings-page-note">{t("sshCredentialsNote")}</p>
    {section(t("sshGuideTitle"), <>
      <details className="settings-guide">
        <summary>{t("adbPairGuideTitle")}</summary>
        <ol>
          <li>{t("adbPairGuideStep1")}</li>
          <li>{t("adbPairGuideStep2")}</li>
          <li>{t("adbPairGuideStep3")}</li>
        </ol>
      </details>
      {/* R124 a: 纯静态双语说明卡，不新增桥；状态探测需要 PowerManager，设置页不引桥。 */}
      <details className="settings-guide">
        <summary>{t("backgroundSurvivalTitle")}</summary>
        <p className="settings-card-note">{t("backgroundSurvivalNote")}</p>
        <p className="settings-card-note">{t("backgroundSurvivalGuide")}</p>
      </details>
    </>)}
  </>);

  // ===== 外部备份（R102：换签名重装后恢复数据）=====
  const formatWhen = (ts: number) => (ts > 0 ? new Date(ts).toLocaleString() : t("storageNever"));
  const formatSize = (bytes: number) => bytes >= 1024 * 1024
    ? `${(bytes / 1024 / 1024).toFixed(1)} MB`
    : bytes >= 1024 ? `${(bytes / 1024).toFixed(1)} KB` : `${bytes} B`;
  const refreshExternal = () => setExternal(externalStateStatus());

  const storagePage = sub(t("storageGroup"), <>
    <p className="settings-page-note">{t("storageNote")}</p>
    {external.pendingRestore && hasBridge() && (
      <div className="settings-alert">
        <span>{t("storageFoundSnapshot")}</span>
        <button type="button" className="btn-ghost btn-sm" onClick={async () => {
          if (!(await appConfirm(t("storageRestoreConfirm")))) return;
          showResult(externalStateRestore());
          refreshExternal();
        }}>{t("storageRestore")}</button>
      </div>
    )}
    {(!external.permission || !external.writable) && hasBridge() && (
      <div className="settings-alert">
        <span>{t("storagePermissionNote")}</span>
        <button type="button" className="btn-ghost btn-sm" onClick={async () => {
          const granted = await requestPermissions(["android.permission.WRITE_EXTERNAL_STORAGE"]);
          showResult(Object.values(granted).some(Boolean) ? externalStateSync() : "ERROR: 未授予存储权限");
          refreshExternal();
        }}>{t("storageGrantStorage")}</button>
      </div>
    )}
    {section(t("storagePath"), <>
      <dl className="settings-rows">
        <div className="settings-row"><dt>{t("storagePath")}</dt><dd><code>{external.path || t("none")}</code></dd></div>
        <div className="settings-row"><dt>{t("storageMode")}</dt>
          <dd className={external.degraded ? "is-warn" : "is-ok"}>
            {external.degraded ? t("storageModeDegraded") : t("storageModePublic")}
          </dd>
        </div>
        <div className="settings-row"><dt>{t("storageLastSync")}</dt><dd>{formatWhen(external.lastSyncAt)}</dd></div>
        <div className="settings-row"><dt>{t("storageSnapshot")}</dt><dd>{formatWhen(external.snapshotAt)}</dd></div>
        <div className="settings-row"><dt>{t("storageFiles")}</dt><dd>{external.files}</dd></div>
        <div className="settings-row"><dt>{t("storageSize")}</dt><dd>{formatSize(external.bytes)}</dd></div>
      </dl>
      {!!external.note && <p className="settings-card-note">{external.note}</p>}
      {!external.hasSnapshot && <p className="settings-empty">{t("storageNoSnapshot")}</p>}
    </>)}
    {section(t("storageAuto"), <>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" disabled={!hasBridge()}
          onClick={() => { showResult(externalStateSync()); refreshExternal(); }}>{t("storageSyncNow")}</button>
        <button type="button" className="btn-ghost" disabled={!hasBridge() || !external.hasSnapshot}
          onClick={async () => {
            if (!(await appConfirm(t("storageRestoreConfirm")))) return;
            showResult(externalStateRestore());
            refreshExternal();
          }}>{t("storageRestore")}</button>
        <button type="button" className="btn-ghost" onClick={refreshExternal}>{t("refreshStatus")}</button>
      </div>
      <label className="settings-switch">
        <input type="checkbox" checked={external.enabled} disabled={!hasBridge()}
          onChange={(e) => { showResult(externalStateSetEnabled(e.target.checked)); refreshExternal(); }} />
        <span>{t("storageAuto")}</span>
      </label>
      {!!external.excluded?.length && (
        <details className="settings-details">
          <summary>{t("storageExcluded")}</summary>
          <ul>{external.excluded.map((item) => <li key={item}>{item}</li>)}</ul>
        </details>
      )}
    </>)}
    {section(t("storageConfigTitle"), <>
      <p className="settings-card-note">{t("storageConfigNote")}</p>
      <div className="settings-card-actions">
        <button type="button" className="btn-ghost" disabled={!hasBridge()}
          onClick={async () => {
            if (!(await appConfirm(t("storageWriteConfigConfirm")))) return;
            showResult(externalStateWriteConfig());
            refreshExternal();
          }}>{t("storageWriteConfig")}</button>
      </div>
    </>)}
  </>);

  const dataPage = sub(t("dataGroup"), <>
    {section(t("projection"), <>
      <p className="settings-card-note">{t("projectionNote")}</p>
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" onClick={askProjection}>{t("grantProjection")}</button>
        <button type="button" className="btn-ghost" onClick={() => { showResult(stopProjection()); window.setTimeout(() => setProjection(getProjectionStatus()), 600); }}>{t("stopAction")}</button>
        <button type="button" className="btn-ghost" onClick={() => setProjection(getProjectionStatus())}>{t("refreshStatus")}</button>
      </div>
    </>)}
    {section(t("health"), <>
      <p className="settings-card-note">{t("healthNote")}</p>
      <div className="settings-card-actions">
        <button type="button" className="btn-ghost" onClick={askHealth}>{t("grantSteps")}</button>
      </div>
    </>)}
    {section(t("sshScrub"), <>
      <p className="settings-card-note">{t("sshScrubNote")}</p>
      <div className="settings-card-actions">
        <button type="button" className="btn-ghost" onClick={async () => {
          if (!(await appConfirm(t("sshScrubConfirm")))) return;
          try {
            const result = SessionStore.scrubSecrets();
            showSuccess(result.replaced > 0 ? t("sshScrubDone", { count: result.replaced }) : t("sshScrubNone"));
          } catch (e) { showError(String(e)); }
        }}>{t("sshScrub")}</button>
      </div>
    </>)}
  </>);

  // 构建时间是编译期写入的 ISO 串：转成本地可读格式，解析失败时退回「未知」。
  const aboutBuildTime = () => {
    const date = new Date(__BUILD_TIME__);
    return Number.isNaN(date.getTime()) ? t("buildUnknown") : date.toLocaleString();
  };

  const aboutPage = sub(t("about"), <>
    <div className="about-hero">
      {/* 与启动图标同一份画稿（design/andagent-icon.svg）：渐变底 + 六边形 + 四角星。 */}
      <div className="about-hero-mark" aria-hidden="true">
        <svg viewBox="0 0 108 108" width="46" height="46" focusable="false">
          <defs>
            <linearGradient id="aboutLogoBg" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="108" y2="108">
              <stop offset="0" stopColor="#3B5BFF" />
              <stop offset="1" stopColor="#A855F7" />
            </linearGradient>
          </defs>
          <rect x="0" y="0" width="108" height="108" fill="url(#aboutLogoBg)" />
          <path
            d="M60.05,30.53 L71.95,37.47 Q78,41 78,48 L78,60 Q78,67 71.95,70.53 L60.05,77.47 Q54,81 47.95,77.47 L36.05,70.53 Q30,67 30,60 L30,48 Q30,41 36.05,37.47 L47.95,30.53 Q54,27 60.05,30.53 Z"
            fill="none" stroke="#FFFFFF" strokeWidth="6" strokeLinejoin="round" strokeLinecap="round"
          />
          <path
            d="M54,39 C55.4,47.6 60.4,52.6 69,54 C60.4,55.4 55.4,60.4 54,69 C52.6,60.4 47.6,55.4 39,54 C47.6,52.6 52.6,47.6 54,39 Z"
            fill="#FFFFFF"
          />
        </svg>
      </div>
      <div className="about-hero-main">
        <div className="about-hero-title">
          <h3>AndAgent</h3>
          <span className="about-pill">v{getAppVersion()}</span>
        </div>
        <p className="about-hero-sub">{t("aboutTagline")}</p>
      </div>
    </div>

    {section(t("aboutAppInfo"), (
      <dl className="settings-rows">
        <div className="settings-row"><dt>{t("version")}</dt><dd>{getAppVersion()}</dd></div>
        <div className="settings-row"><dt>{t("built")}</dt><dd>{aboutBuildTime()}</dd></div>
        <div className="settings-row"><dt>{t("gitCommit")}</dt><dd><code>{__GIT_COMMIT__}</code></dd></div>
        <div className="settings-row"><dt>{t("license")}</dt><dd>Apache-2.0</dd></div>
      </dl>
    ))}

    {section(t("aboutLinks"), <>
      <div className="about-links">
        <a className="about-link" href="https://github.com/congduan/andagent" target="_blank" rel="noreferrer">
          <span className="about-link-label">{t("repository")}</span>
          <span className="about-link-chevron" aria-hidden="true"><Icon name="arrow-up-right" size={13} /></span>
        </a>
        <a className="about-link" href="https://github.com/congduan/andagent/stargazers" target="_blank" rel="noreferrer">
          <span className="about-link-label">{t("star")}</span>
          <span className="about-link-chevron" aria-hidden="true"><Icon name="arrow-up-right" size={13} /></span>
        </a>
        {/* 组件声明独立成一页：正文很长，内联展开会把关于页其它信息挤到屏幕外。 */}
        <button type="button" className="about-link about-link-action" onClick={() => onNavigate("notices")}>
          <span className="about-link-label">{t("notices")}</span>
          <span className="about-link-chevron" aria-hidden="true"><Icon name="chevron-right" size={13} /></span>
        </button>
      </div>
    </>)}
  </>);

  const noticesPage = sub(t("notices"),
    <div className="settings-notices settings-notices-page">
      <pre>{noticesText || t("noticesUnavailable")}</pre>
    </div>,
  );

  // ===== 搜索引擎（R96：自定义 web_search 引擎，存 KV secure/engines——模板可能含密钥，走加密命名空间）=====
  // R96 review 必修项2：undefined = KV 读取中（禁编辑/新增/保存，防把已有配置覆盖成空数组）。
  const searchLoading = engines === undefined;
  const searchPage = sub(t("searchEngines"), <>
    {!bridgeOk && <div className="settings-alert"><span>{t("searchAppOnly")}</span></div>}
    {bridgeOk && engines === null && <div className="settings-alert"><span>{t("searchLoadFailed")}</span></div>}
    <p className="settings-page-note">{t("searchPrivacyNote")}</p>
    <p className="settings-page-note">{t("searchFallbackNote")}</p>
    {searchLoading
      ? <p className="settings-empty">{t("searchLoading")}</p>
      : section(`${t("searchEngineList")} (${(engines ?? []).length})`, <>
      {(engines ?? []).length === 0
        ? <p className="settings-empty">{t("searchEmpty")}</p>
        : <div className="settings-list">
            {(engines ?? []).map((e, i) => (
              <div key={i} className={`settings-list-item${e.enabled ? "" : " is-off"}`}>
                <label className="field"><span>{t("searchProvider")}</span>
                  <select value={e.provider || "template"} onChange={ev => updateEngine(i, { provider: ev.target.value })}>
                    {SEARCH_PROVIDER_KEYS.map(p => <option key={p} value={p}>{p}</option>)}
                  </select>
                </label>
                <label className="field"><span>{t("searchName")}</span>
                  <input value={e.name} onChange={ev => updateEngine(i, { name: ev.target.value })}
                    autoCapitalize="none" autoCorrect="off" spellCheck={false} />
                </label>
                <label className="field"><span>{t("searchUrlTemplate")}</span>
                  <input value={e.urlTemplate} onChange={ev => updateEngine(i, { urlTemplate: ev.target.value })}
                    autoCapitalize="none" autoCorrect="off" spellCheck={false} />
                </label>
                {SEARCH_KEY_PROVIDERS.has((e.provider || "template").toLowerCase()) && (
                  <label className="field"><span>{t("searchApiKey")}</span>
                    <input type="password" value={e.apiKey || ""} onChange={ev => updateEngine(i, { apiKey: ev.target.value })}
                      placeholder={t("searchApiKeyPlaceholder")} autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} />
                  </label>
                )}
                <div className="settings-card-actions">
                  <label className="settings-switch">
                    <input type="checkbox" checked={e.enabled} onChange={ev => updateEngine(i, { enabled: ev.target.checked })} />
                    <span>{t("enabled")}</span>
                  </label>
                  {e.isDefault
                    ? <span className="skill-badge">{t("searchDefault")}</span>
                    : <button type="button" className="btn-ghost btn-sm" disabled={!e.enabled} onClick={() => setEngineDefault(i)}>{t("searchSetDefault")}</button>}
                  <button type="button" className="btn-ghost btn-sm" onClick={async () => {
                    if (await appConfirm(t("searchDeleteConfirm", { name: e.name }))) removeEngine(i);
                  }}>{t("delete")}</button>
                </div>
              </div>
            ))}
          </div>}
    </>)}
    {/* R96 review 二轮必修项2：null（读取失败）与 undefined（加载中）同口径——
        新增表单不渲染，防把未知配置规整成 [新引擎] 后保存覆盖。 */}
    {Array.isArray(engines) && section(t("searchAddTitle"), <>
      <label className="field"><span>{t("searchPresetLabel")}</span>
        <select value={searchPreset} onChange={ev => applySearchPreset(ev.target.value)}>
          <option value="">{t("searchPresetChoose")}</option>
          {SEARCH_PRESETS.map(p => <option key={p.key} value={p.key}>{p.label}</option>)}
        </select>
      </label>
      <label className="field"><span>{t("searchProvider")}</span>
        <select value={searchDraft.provider} onChange={ev => setSearchDraft({ ...searchDraft, provider: ev.target.value })}>
          {SEARCH_PROVIDER_KEYS.map(p => <option key={p} value={p}>{p}</option>)}
        </select>
      </label>
      <label className="field"><span>{t("searchName")}</span>
        <input value={searchDraft.name} onChange={ev => setSearchDraft({ ...searchDraft, name: ev.target.value })}
          placeholder={t("searchNamePlaceholder")} autoCapitalize="none" autoCorrect="off" spellCheck={false} />
      </label>
      <label className="field"><span>{t("searchUrlTemplate")}</span>
        <input value={searchDraft.urlTemplate} onChange={ev => setSearchDraft({ ...searchDraft, urlTemplate: ev.target.value })}
          placeholder={t("searchUrlPlaceholder")} autoCapitalize="none" autoCorrect="off" spellCheck={false} />
      </label>
      {SEARCH_KEY_PROVIDERS.has(searchDraft.provider) && (
        <label className="field"><span>{t("searchApiKey")}</span>
          <input type="password" value={searchDraft.apiKey} onChange={ev => setSearchDraft({ ...searchDraft, apiKey: ev.target.value })}
            placeholder={t("searchApiKeyPlaceholder")} autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} />
        </label>
      )}
      <p className="settings-card-note">{t("searchTemplateHint")}</p>
      {searchPreset === "googlecse" && <p className="settings-card-note">{t("searchGoogleCseNote")}</p>}
      <div className="settings-card-actions">
        <button type="button" className="btn-primary" onClick={addSearchEngine}>{t("searchAdd")}</button>
        <button type="button" className="btn-ghost" onClick={() => void searchRefreshRef.current?.()}>{t("refresh")}</button>
      </div>
    </>)}
  </>, <button type="button" className="btn-primary" disabled={!bridgeOk || engines == null} onClick={persistSearchEngines}>{t("save")}</button>);

  // 相机快门检测：纯本地工具页，不经过模型对话，一个按钮直读。
  const cameraPage = sub(t("cameraShutter"), <CameraShutterPage />);
  const lumeFlashPage = sub(t("lumeFlash"), <LumeFlashPage />);
  const localModelPage = sub(t("localModel"), <LocalModelPage />);
  const automationTemplatesPage = sub(t("automationTemplates"), <AutomationTemplatesPage />);

  const subPages: Record<SettingsPage, React.ReactNode> = {
    home: null, model: modelPage, prompt: promptPage, appearance: appearancePage, memory: memoryPage,
    automation: automationPage, skills: skillsPage, mcp: mcpPage, ssh: sshPage, extensions: extensionsPage,
    camera: cameraPage, lumeFlash: lumeFlashPage, localModel: localModelPage,
    automationTemplates: automationTemplatesPage,
    search: searchPage, storage: storagePage, data: dataPage, about: aboutPage, notices: noticesPage,
  };

  return (
    <div className={`settings-overlay${closing ? " closing" : ""}`} role="dialog" aria-modal="true">
      <div className="settings-panel">
        {page === "home" ? (
          <>
            {/* 这一层返回即关闭设置；顶栏与子页、模型向导完全一致。 */}
            <SettingsHead title={t("settings")} backLabel={t("back")} onBack={onClose} />
            <div className="settings-body settings-body-home">
              {homeGroups.map((group) => {
                const items = homeItems.filter((item) => item.group === group.id);
                if (items.length === 0) return null;
                return (
                  <section key={group.id} className="settings-home-group">
                    <h3 className="settings-group-label">{group.label}</h3>
                    <div className="settings-home-card">
                      {items.map((item) => (
                        <button key={item.key} type="button" className="settings-home-item" onClick={() => onNavigate(item.key)}>
                          <span className="settings-home-icon" style={{ background: item.tint + "22", color: item.tint }}>
                            <Icon name={item.icon} size={18} />
                          </span>
                          <span className="settings-home-text">
                            <span className="settings-home-title">{item.title}</span>
                            <span className="settings-home-sub">{item.sub}</span>
                          </span>
                          {item.badge && (
                            <span className={`settings-home-badge badge-${item.badgeTone ?? "count"}`}>
                              {item.badge === "ok" ? <Icon name="check" size={11} strokeWidth={2.6} /> : item.badge}
                            </span>
                          )}
                          <span className="settings-home-chevron"><Icon name="chevron-right" size={15} /></span>
                        </button>
                      ))}
                    </div>
                  </section>
                );
              })}
            </div>
          </>
        ) : subPages[page]}
      </div>
    </div>
  );
}
