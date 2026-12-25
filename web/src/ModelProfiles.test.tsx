import { beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { ModelProfiles } from "./ModelProfiles";
import { DEFAULT_SETTINGS, type Settings } from "./bridge";

// R151: 设置 → 模型 → 模型档案 卡片：读 secure/model_profiles（走主帧凭证通道），
// 列表展示昵称/模型/掩码端点（永不展示 apiKey），新增/删除写前重读最新列表回写。

type Call = { name: string; args: Record<string, unknown> };

const mock = vi.hoisted(() => ({
  execTool: vi.fn(),
  loadSettingsStrict: vi.fn(),
  confirm: vi.fn(),
}));

vi.mock("./bridge", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./bridge")>();
  return { ...actual, execTool: mock.execTool, loadSettingsStrict: mock.loadSettingsStrict };
});

vi.mock("./ConfirmDialog", async (importOriginal) => {
  const actual = await importOriginal<typeof import("./ConfirmDialog")>();
  return { ...actual, appConfirm: mock.confirm };
});

/** 模拟原生 secure/model_profiles 存储（可被「外部写入」直接改值）。 */
let backing: { value: unknown } = { value: null };

function installBridge(initial: unknown, calls: Call[]) {
  backing = { value: initial };
  (window as unknown as { __kvSettingToken?: string }).__kvSettingToken = "tok-r151";
  (window as unknown as { AndroidBridge?: unknown }).AndroidBridge = {
    kvSettingCall: (name: string, argsJson: string) => {
      const args = JSON.parse(argsJson) as Record<string, unknown>;
      calls.push({ name, args });
      if (name === "kv_get") {
        return JSON.stringify({ found: true, value: backing.value });
      }
      if (name === "kv_set") {
        const next = JSON.parse(String(args.value_json)) as unknown[];
        backing.value = next;
        return JSON.stringify({ ok: true });
      }
      return "ERROR: unsupported";
    },
  };
}

const settings: Settings = {
  ...DEFAULT_SETTINGS,
  model: "glm-4.7",
  baseUrl: "https://api.z.ai/api/paas/v4",
  apiKey: "sk-current-existing",
};

const seed = [
  { nickname: "glm", model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "sk-secret-glm" },
  { nickname: "ds", model: "deepseek-v4.1-flash", baseUrl: "https://api.deepseek.com/v1", apiKey: "sk-secret-ds" },
];

beforeEach(() => {
  localStorage.clear();
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
  delete (window as unknown as { __kvSettingToken?: unknown }).__kvSettingToken;
  document.body.innerHTML = "";
  mock.execTool.mockReset();
  mock.loadSettingsStrict.mockReset();
  mock.confirm.mockReset();
  mock.confirm.mockResolvedValue(true);
});

describe("R151 ModelProfiles 卡片", () => {
  it("无设置通道（浏览器预览）显示仅 App 内可用", () => {
    render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    expect(screen.getByText(/in the app|App 内/)).toBeTruthy();
  });

  it("读取 secure/model_profiles 并展示档案；masked 端点、绝不展示 apiKey", async () => {
    const calls: Call[] = [];
    installBridge(seed, calls);
    const { container } = render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    await waitFor(() => expect(container.textContent).toContain("glm-4.7"));
    const text = container.textContent ?? "";
    expect(text).toContain("glm");
    expect(text).toContain("https://api.z.ai/**");
    expect(text).not.toContain("/paas");
    expect(text).not.toContain("sk-secret-glm");
    expect(text).not.toContain("sk-secret-ds");
    expect(calls[0].name).toBe("kv_get");
    expect(calls[0].args.namespace).toBe("secure");
    expect(calls[0].args.key).toBe("model_profiles");
  });

  it("新增档案：校验后 kv_set 全量数组，apiKey 清空但已写入存储", async () => {
    const calls: Call[] = [];
    installBridge(seed, calls);
    const { container } = render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    await waitFor(() => expect(container.textContent).toContain("glm-4.7"));
    const inputs = container.querySelectorAll("input");
    expect(inputs.length).toBe(4);
    fireEvent.change(inputs[0], { target: { value: "kimi" } });
    fireEvent.change(inputs[1], { target: { value: "kimi-k2" } });
    fireEvent.change(inputs[2], { target: { value: "https://api.moonshot.cn/v1/" } });
    fireEvent.change(inputs[3], { target: { value: "sk-kimi-test" } });
    fireEvent.click(screen.getByText(/保存为档案|Save profile/));
    await waitFor(() => expect(calls.some((c) => c.name === "kv_set")).toBe(true));
    const set = calls.find((c) => c.name === "kv_set")!;
    expect(set.args.namespace).toBe("secure");
    expect(set.args.key).toBe("model_profiles");
    const saved = JSON.parse(String(set.args.value_json)) as Array<Record<string, string>>;
    expect(saved).toHaveLength(3);
    expect(saved[2]).toEqual({
      nickname: "kimi",
      model: "kimi-k2",
      baseUrl: "https://api.moonshot.cn/v1",
      apiKey: "sk-kimi-test",
    });
    await waitFor(() => expect(container.textContent).toContain("kimi-k2"));
    expect((inputs[3] as HTMLInputElement).value).toBe("");
  });

  it("新档案缺 apiKey → 不写 KV", async () => {
    const calls: Call[] = [];
    installBridge(seed, calls);
    const { container } = render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    await waitFor(() => expect(container.textContent).toContain("glm-4.7"));
    const inputs = container.querySelectorAll("input");
    fireEvent.change(inputs[0], { target: { value: "kimi" } });
    fireEvent.change(inputs[1], { target: { value: "kimi-k2" } });
    fireEvent.change(inputs[2], { target: { value: "https://api.moonshot.cn/v1" } });
    fireEvent.click(screen.getByText(/保存为档案|Save profile/));
    await new Promise((r) => setTimeout(r, 30));
    expect(calls.some((c) => c.name === "kv_set")).toBe(false);
  });

  it("读取到损坏结构 → 显示读取失败、不给保存入口", async () => {
    const calls: Call[] = [];
    installBridge([{ nickname: "bad/name" }], calls);
    const { container } = render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    await waitFor(() => expect(container.textContent).toMatch(/失败|Failed/));
    expect(container.querySelectorAll("input").length).toBe(0);
  });
});

describe("R151 ModelProfiles · review 必修回归（F4/F6/F7）", () => {
  const seedWithKey = (extra = 0) => [
    { nickname: "glm", model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "sk-secret-glm" },
    { nickname: "ds", model: "deepseek-v4.1-flash", baseUrl: "https://api.deepseek.com/v1", apiKey: "sk-secret-ds" },
    ...Array.from({ length: extra }, (_, i) => ({
      nickname: `p${i}`, model: `m${i}`, baseUrl: `https://h${i}.example.com`, apiKey: "sk-secret-x",
    })),
  ];

  it("当前没有 key 时，同一 model/baseUrl 的「使用」按钮仍可点，点击走 model_switch 补回 key", async () => {
    const calls: Call[] = [];
    installBridge(seedWithKey(), calls);
    mock.execTool.mockResolvedValue({
      ok: true,
      result: JSON.stringify({ ok: true, switched: true, nickname: "glm", model: "glm-4.7" }),
    });
    const onSwitched = vi.fn();
    mock.loadSettingsStrict.mockReturnValue({ ...settings, apiKey: "sk-secret-glm" });
    const noKey: Settings = { ...settings, apiKey: "" };
    render(<ModelProfiles settings={noKey} onSwitched={onSwitched} />);
    // 「使用中」徽标仍按 model+baseUrl 命中（提示对应档案），但按钮不得禁用
    await waitFor(() => expect(screen.getByText(/glm-4\.7/)).toBeTruthy());
    const useButtons = screen.getAllByText(/^(使用|Use)$/) as HTMLButtonElement[];
    expect(useButtons).toHaveLength(2);
    expect(useButtons[0].disabled).toBe(false);
    fireEvent.click(useButtons[0]);
    await waitFor(() => expect(mock.execTool).toHaveBeenCalled());
    expect(mock.execTool.mock.calls[0][0]).toBe("model_switch");
    expect(mock.execTool.mock.calls[0][1]).toEqual({ action: "switch", target: "glm" });
    await waitFor(() => expect(onSwitched).toHaveBeenCalled());
    expect(onSwitched.mock.calls[0][0].apiKey).toBe("sk-secret-glm");
  });

  it("三元组完全一致时「使用」按钮禁用（alreadyActive）", async () => {
    const calls: Call[] = [];
    installBridge(seedWithKey(), calls);
    // 三元组（含 key）与档案 glm 完全一致 → 按钮禁用
    render(<ModelProfiles settings={{ ...settings, apiKey: seedWithKey()[0].apiKey }} onSwitched={() => {}} />);
    await waitFor(() => expect(screen.getByText(/glm-4\.7/)).toBeTruthy());
    const useButtons = screen.getAllByText(/^(使用|Use)$/) as HTMLButtonElement[];
    expect(useButtons[0].disabled).toBe(true); // settings 与 seed[0] 完全一致
    expect(useButtons[1].disabled).toBe(false);
  });

  it("满 20 条：已有昵称覆盖仍可保存（kv_set），新昵称被禁用", async () => {
    const calls: Call[] = [];
    installBridge(seedWithKey(18), calls); // 2 + 18 = 20
    const { container } = render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    await waitFor(() => expect(container.textContent).toContain("m0"));
    const inputs = container.querySelectorAll("input");
    const saveBtn = screen.getByText(/保存为档案|Save profile/) as HTMLButtonElement;
    // 已有昵称（p0）→ 允许覆盖
    fireEvent.change(inputs[0], { target: { value: "p0" } });
    fireEvent.change(inputs[1], { target: { value: "m0-new" } });
    fireEvent.change(inputs[2], { target: { value: "https://h0.example.com/v2" } });
    expect(saveBtn.disabled).toBe(false);
    fireEvent.click(saveBtn);
    await waitFor(() => expect(calls.some((c) => c.name === "kv_set")).toBe(true));
    const set = calls.filter((c) => c.name === "kv_set").pop()!;
    const saved = JSON.parse(String(set.args.value_json)) as Array<Record<string, string>>;
    expect(saved).toHaveLength(20);
    expect(saved.find((p) => p.nickname === "p0")?.model).toBe("m0-new");
    // 新昵称 → 满额禁用
    await waitFor(() => expect((container.querySelectorAll("input")[0] as HTMLInputElement).value).toBe(""));
    fireEvent.change(container.querySelectorAll("input")[0], { target: { value: "brand-new" } });
    expect(saveBtn.disabled).toBe(true);
  });

  it("删除前重读最新列表：确认期间被外部新增的 prev-* 备份不会被旧快照抹掉；确认文案用模型档案专用 key", async () => {
    const calls: Call[] = [];
    installBridge(seedWithKey(), calls);
    const { container } = render(<ModelProfiles settings={settings} onSwitched={() => {}} />);
    await waitFor(() => expect(container.textContent).toContain("glm-4.7"));
    // 页面挂载后，模拟对话内切换自动新增备份档案（外部写入）
    backing.value = [
      ...seedWithKey(),
      { nickname: "prev-old-model", model: "old-model", baseUrl: "https://old.example.com", apiKey: "sk-secret-old" },
    ];
    const deleteButtons = screen.getAllByText(/^(删除|Delete)$/);
    fireEvent.click(deleteButtons[1]); // 删 ds
    await waitFor(() => expect(calls.some((c) => c.name === "kv_set")).toBe(true));
    expect(mock.confirm).toHaveBeenCalled();
    expect(String(mock.confirm.mock.calls[0][0])).toMatch(/模型档案|model profile/i);
    const set = calls.filter((c) => c.name === "kv_set").pop()!;
    const saved = JSON.parse(String(set.args.value_json)) as Array<{ nickname: string }>;
    expect(saved.map((p) => p.nickname)).toEqual(["glm", "prev-old-model"]);
  });

  it("原生已切换但运行配置读取失败（loadSettingsStrict=null）→ 报错且不回调 onSwitched", async () => {
    const calls: Call[] = [];
    installBridge(seedWithKey(), calls);
    mock.execTool.mockResolvedValue({
      ok: true,
      result: JSON.stringify({ ok: true, switched: true, nickname: "ds", model: "deepseek-v4.1-flash" }),
    });
    mock.loadSettingsStrict.mockReturnValue(null);
    const onSwitched = vi.fn();
    render(<ModelProfiles settings={settings} onSwitched={onSwitched} />);
    await waitFor(() => expect(screen.getByText(/glm-4\.7/)).toBeTruthy());
    const useButtons = screen.getAllByText(/^(使用|Use)$/) as HTMLButtonElement[];
    fireEvent.click(useButtons[1]);
    await waitFor(() => expect(mock.execTool).toHaveBeenCalled());
    await waitFor(() => expect(mock.loadSettingsStrict).toHaveBeenCalled());
    expect(onSwitched).not.toHaveBeenCalled();
  });
});
