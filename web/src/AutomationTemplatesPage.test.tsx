import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { setLanguageMode } from "./i18n";

const mocks = vi.hoisted(() => ({ execTool: vi.fn() }));
vi.mock("./bridge", () => ({ execTool: mocks.execTool }));

import { AutomationTemplatesPage } from "./AutomationTemplatesPage";

const TEMPLATES = [
  { id: "wifi_home_backup", editable: 5, missing: ["HOME_WIFI_SSID", "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "NAS_REMOTE_DIR", "SSH_SESSION_NICKNAME", "SSH_CREDENTIAL_NICKNAME"] },
  { id: "charger_night_backup", editable: 4, missing: ["LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH", "NAS_REMOTE_DIR", "SSH_SESSION_NICKNAME", "SSH_CREDENTIAL_NICKNAME"] },
  { id: "new_photo_archive", editable: 0, missing: [] },
  { id: "meeting_dnd", editable: 2, missing: ["WINDOW_START_YYYY_MM_DD_HH_MM", "WINDOW_END_YYYY_MM_DD_HH_MM"] },
];

function listResult(enabledById: Record<string, boolean> = {}, paramsById: Record<string, Record<string, string>> = {}) {
  return {
    ok: true,
    result: JSON.stringify({
      count: TEMPLATES.length,
      templates: TEMPLATES.map((t) => ({
        id: t.id,
        title: t.id,
        enabled: enabledById[t.id] === true,
        filled: Object.keys(paramsById[t.id] ?? {}).length,
        editable: t.editable,
        missing: t.missing,
        params: paramsById[t.id] ?? {},
        updatedAt: 0,
      })),
      note: "配置只保存开关与占位符参数，不会自动执行模板",
    }),
  };
}

function setupExecTool(options?: {
  list?: () => { ok: boolean; result: string };
  toggleFail?: boolean;
}) {
  mocks.execTool.mockImplementation(async (name: string, args: unknown) => {
    if (name !== "automation_template_config") return { ok: false, result: "ERROR: 未知工具" };
    const a = (args ?? {}) as Record<string, unknown>;
    const action = typeof a.action === "string" ? a.action : "list";
    if (action === "list") {
      return options?.list ? options.list() : listResult();
    }
    const id = String(a.id ?? "");
    if (action === "enable" || action === "disable") {
      if (options?.toggleFail) return { ok: false, result: "ERROR: toggle denied" };
      return {
        ok: true,
        result: JSON.stringify({
          id,
          enabled: action === "enable",
          params: {},
          updatedAt: 1,
          status: action === "enable" ? "enabled" : "disabled",
        }),
      };
    }
    if (action === "set") {
      const params = JSON.parse(String(a.params_json ?? "{}")) as Record<string, string>;
      return {
        ok: true,
        result: JSON.stringify({
          id,
          enabled: false,
          params,
          updatedAt: 2,
          status: "saved",
        }),
      };
    }
    return { ok: false, result: "ERROR: bad action" };
  });
}

beforeEach(() => {
  localStorage.clear();
  setLanguageMode("zh");
  mocks.execTool.mockReset();
});

afterEach(() => {
  cleanup();
  mocks.execTool.mockReset();
  localStorage.clear();
});

async function renderPage() {
  render(<AutomationTemplatesPage />);
  await waitFor(() =>
    expect(mocks.execTool).toHaveBeenCalledWith("automation_template_config", { action: "list" }),
  );
  await waitFor(() => expect(screen.getByText("连家 WiFi 自动备份到 NAS")).toBeTruthy());
  await waitFor(() => {
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const sw = within(card).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement;
    expect(sw.disabled).toBe(false);
  });
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

describe("AutomationTemplatesPage", () => {
  it("渲染 4 个模板标题、触发类型、步骤链与边界说明", async () => {
    setupExecTool();
    await renderPage();
    expect(screen.getByText("插上充电器夜间备份")).toBeTruthy();
    expect(screen.getByText("新照片自动压缩归档")).toBeTruthy();
    expect(screen.getByText("会议日历自动勿扰")).toBeTruthy();
    expect(screen.getAllByText("系统事件").length).toBeGreaterThanOrEqual(2);
    expect(screen.getAllByText("定时轮询").length).toBeGreaterThanOrEqual(2);
    expect(
      screen.getByText("sys_triggers_on → script_save → ssh_connect → cron_create → sys_triggers_read → cron_list"),
    ).toBeTruthy();
    expect(screen.getAllByText("诚实边界").length).toBe(4);
    expect(screen.getByText(/开关与参数只保存在本机 KV/)).toBeTruthy();
  });

  it("开关切换调用 enable/disable 并反映状态", async () => {
    setupExecTool();
    await renderPage();
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const sw = within(card).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement;
    expect(sw.checked).toBe(false);

    fireEvent.click(sw);
    await waitFor(() =>
      expect(mocks.execTool).toHaveBeenCalledWith("automation_template_config", {
        action: "enable",
        id: "wifi_home_backup",
      }),
    );
    await waitFor(() => expect(sw.checked).toBe(true));

    fireEvent.click(sw);
    await waitFor(() =>
      expect(mocks.execTool).toHaveBeenCalledWith("automation_template_config", {
        action: "disable",
        id: "wifi_home_backup",
      }),
    );
    await waitFor(() => expect(sw.checked).toBe(false));
  });

  it("开关切换失败回滚并显示 inline 错误", async () => {
    setupExecTool({ toggleFail: true });
    await renderPage();
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const sw = within(card).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement;
    fireEvent.click(sw);
    await waitFor(() => expect(within(card).getByText(/切换开关失败/)).toBeTruthy());
    expect(within(card).getByText(/toggle denied/)).toBeTruthy();
    expect(sw.checked).toBe(false);
  });

  it("参数校验失败不发请求并显示逐键错误", async () => {
    setupExecTool();
    await renderPage();
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const input = within(card).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    fireEvent.change(input, { target: { value: "Home'Wifi" } });
    fireEvent.click(within(card).getByRole("button", { name: "保存参数" }));
    await waitFor(() => expect(within(card).getByText(/包含禁用字符/)).toBeTruthy());
    const setCalls = mocks.execTool.mock.calls.filter(
      (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
    );
    expect(setCalls).toHaveLength(0);

    fireEvent.change(input, { target: { value: 'a"b' } });
    fireEvent.click(within(card).getByRole("button", { name: "保存参数" }));
    await waitFor(() => expect(within(card).getByText(/包含禁用字符/)).toBeTruthy());
    expect(
      mocks.execTool.mock.calls.filter(
        (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
      ),
    ).toHaveLength(0);
  });

  it("保存合法参数以 action=set 发出，params_json 包含全部可编辑键（空值用空字符串）并显示已保存", async () => {
    setupExecTool();
    await renderPage();
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    fireEvent.change(within(card).getByLabelText("家庭 WiFi 名称（SSID）"), {
      target: { value: " HomeWifi " },
    });
    fireEvent.change(within(card).getByLabelText("NAS 远端目录"), {
      target: { value: "/volume1/backup" },
    });
    fireEvent.click(within(card).getByRole("button", { name: "保存参数" }));
    await waitFor(() => {
      const call = mocks.execTool.mock.calls.find(
        (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
      );
      expect(call).toBeTruthy();
      const args = call![1] as { id: string; params_json: string };
      expect(args.id).toBe("wifi_home_backup");
      expect(JSON.parse(args.params_json)).toEqual({
        HOME_WIFI_SSID: "HomeWifi",
        LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH: "",
        NAS_REMOTE_DIR: "/volume1/backup",
        SSH_SESSION_NICKNAME: "",
        SSH_CREDENTIAL_NICKNAME: "",
      });
    });
    await waitFor(() => expect(within(card).getByText("已保存")).toBeTruthy());
  });

  it("已有值清空输入后保存发送空字符串，后端删除且重新读取后表单为空", async () => {
    const stored: Record<string, Record<string, string>> = {
      wifi_home_backup: { HOME_WIFI_SSID: "OldWifi" },
    };
    mocks.execTool.mockImplementation(async (name: string, args: unknown) => {
      if (name !== "automation_template_config") return { ok: false, result: "ERROR: 未知工具" };
      const a = (args ?? {}) as Record<string, unknown>;
      const action = typeof a.action === "string" ? a.action : "list";
      if (action === "list") return listResult({}, stored);
      const id = String(a.id ?? "");
      if (action === "set") {
        const params = JSON.parse(String(a.params_json ?? "{}")) as Record<string, string>;
        const next: Record<string, string> = {};
        for (const [k, v] of Object.entries(params)) {
          if (v === "") delete stored[id]?.[k];
          else next[k] = v;
        }
        const merged = { ...(stored[id] ?? {}), ...next };
        for (const [k, v] of Object.entries(params)) {
          if (v === "") delete merged[k];
        }
        stored[id] = merged;
        return {
          ok: true,
          result: JSON.stringify({ id, enabled: false, params: merged, updatedAt: 2, status: "saved" }),
        };
      }
      return { ok: false, result: "ERROR: bad action" };
    });

    const first = render(<AutomationTemplatesPage />);
    await waitFor(() => {
      const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
      const sw = within(card).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement;
      expect(sw.disabled).toBe(false);
    });
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const input = within(card).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    expect(input.value).toBe("OldWifi");
    fireEvent.change(input, { target: { value: "" } });
    fireEvent.click(within(card).getByRole("button", { name: "保存参数" }));
    await waitFor(() => expect(within(card).getByText("已保存")).toBeTruthy());
    expect(stored.wifi_home_backup).not.toHaveProperty("HOME_WIFI_SSID");

    const setCall = mocks.execTool.mock.calls.find(
      (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
    );
    expect(setCall).toBeTruthy();
    const sent = JSON.parse((setCall![1] as { params_json: string }).params_json) as Record<string, string>;
    expect(sent.HOME_WIFI_SSID).toBe("");
    expect(Object.keys(sent).sort()).toEqual(
      [
        "HOME_WIFI_SSID",
        "LOCAL_FILE_IN_DOWNLOAD_ANDAGENTSSH",
        "NAS_REMOTE_DIR",
        "SSH_SESSION_NICKNAME",
        "SSH_CREDENTIAL_NICKNAME",
      ].sort(),
    );

    first.unmount();
    render(<AutomationTemplatesPage />);
    await waitFor(() => {
      const card2 = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
      const sw2 = within(card2).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement;
      expect(sw2.disabled).toBe(false);
    });
    const card2 = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const input2 = within(card2).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    expect(input2.value).toBe("");
  });

  it("保存进行中仅禁用该模板，另一模板开关仍可用且不会被提前解除禁用", async () => {
    const setDeferred = deferred<{ ok: boolean; result: string }>();
    const toggleDeferred = deferred<{ ok: boolean; result: string }>();
    mocks.execTool.mockImplementation(async (name: string, args: unknown) => {
      if (name !== "automation_template_config") return { ok: false, result: "ERROR: 未知工具" };
      const a = (args ?? {}) as Record<string, unknown>;
      const action = typeof a.action === "string" ? a.action : "list";
      if (action === "list") return listResult();
      if (action === "set") return setDeferred.promise;
      if (action === "enable" || action === "disable") return toggleDeferred.promise;
      return { ok: false, result: "ERROR: bad action" };
    });
    await renderPage();
    const wifi = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const meeting = screen.getByRole("region", { name: "会议日历自动勿扰" });
    const wifiInput = within(wifi).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    const wifiSave = within(wifi).getByRole("button", { name: "保存参数" }) as HTMLButtonElement;
    const meetingSwitch = within(meeting).getByRole("switch", { name: "会议日历自动勿扰" }) as HTMLInputElement;

    fireEvent.change(wifiInput, { target: { value: "HomeWifi" } });
    fireEvent.click(wifiSave);
    await waitFor(() =>
      expect(
        mocks.execTool.mock.calls.some(
          (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
        ),
      ).toBe(true),
    );
    expect(wifiInput.disabled).toBe(true);
    expect(wifiSave.disabled).toBe(true);
    expect(meetingSwitch.disabled).toBe(false);

    fireEvent.click(meetingSwitch);
    await waitFor(() =>
      expect(
        mocks.execTool.mock.calls.some(
          (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "enable",
        ),
      ).toBe(true),
    );
    expect(meetingSwitch.disabled).toBe(true);

    setDeferred.resolve({
      ok: true,
      result: JSON.stringify({
        id: "wifi_home_backup",
        enabled: false,
        params: { HOME_WIFI_SSID: "HomeWifi" },
        updatedAt: 2,
        status: "saved",
      }),
    });
    await waitFor(() => expect(wifiSave.disabled).toBe(false));
    expect(wifiInput.disabled).toBe(false);
    expect(meetingSwitch.disabled).toBe(true);

    toggleDeferred.resolve({
      ok: true,
      result: JSON.stringify({
        id: "meeting_dnd",
        enabled: true,
        params: {},
        updatedAt: 3,
        status: "enabled",
      }),
    });
    await waitFor(() => expect(meetingSwitch.disabled).toBe(false));
  });

  it("保存进行中该模板输入框与保存按钮被禁用，其他模板不受影响", async () => {
    const setDeferred = deferred<{ ok: boolean; result: string }>();
    mocks.execTool.mockImplementation(async (name: string, args: unknown) => {
      if (name !== "automation_template_config") return { ok: false, result: "ERROR: 未知工具" };
      const a = (args ?? {}) as Record<string, unknown>;
      const action = typeof a.action === "string" ? a.action : "list";
      if (action === "list") return listResult();
      if (action === "set") return setDeferred.promise;
      return { ok: false, result: "ERROR: bad action" };
    });
    await renderPage();
    const wifi = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const meeting = screen.getByRole("region", { name: "会议日历自动勿扰" });
    const wifiInput = within(wifi).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    const wifiSave = within(wifi).getByRole("button", { name: "保存参数" }) as HTMLButtonElement;
    const meetingInput = within(meeting).getByLabelText("验证用日历窗口开始时间") as HTMLInputElement;
    const meetingSave = within(meeting).getByRole("button", { name: "保存参数" }) as HTMLButtonElement;

    fireEvent.change(wifiInput, { target: { value: "HomeWifi" } });
    fireEvent.click(wifiSave);
    await waitFor(() =>
      expect(
        mocks.execTool.mock.calls.some(
          (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
        ),
      ).toBe(true),
    );
    expect(wifiInput.disabled).toBe(true);
    expect(wifiSave.disabled).toBe(true);
    expect(meetingInput.disabled).toBe(false);
    expect(meetingSave.disabled).toBe(false);

    setDeferred.resolve({
      ok: true,
      result: JSON.stringify({
        id: "wifi_home_backup",
        enabled: false,
        params: { HOME_WIFI_SSID: "HomeWifi" },
        updatedAt: 2,
        status: "saved",
      }),
    });
    await waitFor(() => expect(wifiSave.disabled).toBe(false));
  });

  it("保存草稿使用 trimWs：全角空格被裁剪，BOM 保留", async () => {
    setupExecTool();
    await renderPage();
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const input = within(card).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    const saveBtn = within(card).getByRole("button", { name: "保存参数" }) as HTMLButtonElement;

    fireEvent.change(input, { target: { value: "\u3000HomeWifi\u3000" } });
    fireEvent.click(saveBtn);
    await waitFor(() => {
      const calls = mocks.execTool.mock.calls.filter(
        (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
      );
      expect(calls).toHaveLength(1);
      expect(JSON.parse((calls[0][1] as { params_json: string }).params_json).HOME_WIFI_SSID).toBe("HomeWifi");
    });
    await waitFor(() => expect(saveBtn.disabled).toBe(false));

    fireEvent.change(input, { target: { value: "\uFEFFHome" } });
    fireEvent.click(saveBtn);
    await waitFor(() => {
      const calls = mocks.execTool.mock.calls.filter(
        (c) => c[0] === "automation_template_config" && (c[1] as { action?: string })?.action === "set",
      );
      expect(calls).toHaveLength(2);
      expect(JSON.parse((calls[1][1] as { params_json: string }).params_json).HOME_WIFI_SSID).toBe("\uFEFFHome");
    });
  });

  it("缺失参数提示与无参数模板提示，填齐后显示参数已填齐", async () => {
    setupExecTool();
    await renderPage();
    const wifi = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    expect(within(wifi).getByText(/待填参数: HOME_WIFI_SSID/)).toBeTruthy();
    const photo = screen.getByRole("region", { name: "新照片自动压缩归档" });
    expect(within(photo).getByText("该模板没有可配置参数")).toBeTruthy();

    const meeting = screen.getByRole("region", { name: "会议日历自动勿扰" });
    fireEvent.change(within(meeting).getByLabelText("验证用日历窗口开始时间"), {
      target: { value: "2026-11-01 08:00" },
    });
    fireEvent.change(within(meeting).getByLabelText("验证用日历窗口结束时间"), {
      target: { value: "2026-11-01 10:00" },
    });
    fireEvent.click(within(meeting).getByRole("button", { name: "保存参数" }));
    await waitFor(() => expect(within(meeting).getByText("参数已填齐")).toBeTruthy());
  });

  it("list 失败显示错误不静默", async () => {
    setupExecTool({ list: () => ({ ok: false, result: "ERROR: kv unavailable" }) });
    render(<AutomationTemplatesPage />);
    await waitFor(() => expect(screen.getByText("读取配置失败")).toBeTruthy());
    expect(screen.getByText(/kv unavailable/)).toBeTruthy();
    expect(screen.getByRole("alert")).toBeTruthy();
  });

  it("读取失败时禁用编辑与保存且不误删参数，重试成功后恢复旧值", async () => {
    let listCalls = 0;
    setupExecTool({
      list: () => {
        listCalls += 1;
        if (listCalls === 1) return { ok: false, result: "ERROR: kv busy" };
        return listResult(
          { wifi_home_backup: true },
          { wifi_home_backup: { HOME_WIFI_SSID: "HomeWiFi", NAS_REMOTE_DIR: "/volume1/backup" } },
        );
      },
    });
    render(<AutomationTemplatesPage />);
    await waitFor(() => expect(screen.getByText("读取配置失败")).toBeTruthy());
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    const sw = within(card).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement;
    const input = within(card).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement;
    const saveBtn = within(card).getByRole("button", { name: "保存参数" }) as HTMLButtonElement;
    expect(sw.disabled).toBe(true);
    expect(input.disabled).toBe(true);
    expect(saveBtn.disabled).toBe(true);
    fireEvent.click(saveBtn);
    // 只有初始 list，未发出任何 set。
    expect(mocks.execTool.mock.calls.filter((c) => (c[1] as { action?: string }).action === "set")).toHaveLength(0);

    fireEvent.click(screen.getByRole("button", { name: "重试" }));
    await waitFor(() =>
      expect((within(card).getByLabelText("家庭 WiFi 名称（SSID）") as HTMLInputElement).value).toBe("HomeWiFi"),
    );
    const retriedSave = within(card).getByRole("button", { name: "保存参数" }) as HTMLButtonElement;
    expect(retriedSave.disabled).toBe(false);
    expect((within(card).getByRole("switch", { name: "连家 WiFi 自动备份到 NAS" }) as HTMLInputElement).disabled).toBe(false);
    expect((within(card).getByLabelText("NAS 远端目录") as HTMLInputElement).value).toBe("/volume1/backup");
    expect(listCalls).toBe(2);
  });

  it("重试再次失败仍保持禁用", async () => {
    setupExecTool({ list: () => ({ ok: false, result: "ERROR: still down" }) });
    render(<AutomationTemplatesPage />);
    await waitFor(() => expect(screen.getByText("读取配置失败")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "重试" }));
    await waitFor(() => expect(screen.getByText(/still down/)).toBeTruthy());
    const card = screen.getByRole("region", { name: "连家 WiFi 自动备份到 NAS" });
    expect((within(card).getByRole("button", { name: "保存参数" }) as HTMLButtonElement).disabled).toBe(true);
  });

  it("中英切换后页面文案变化", async () => {
    setupExecTool();
    await renderPage();
    act(() => setLanguageMode("en"));
    await waitFor(() => expect(screen.getByText("Home Wi-Fi auto backup to NAS")).toBeTruthy());
    expect(screen.getAllByText("System event").length).toBeGreaterThanOrEqual(2);
    expect(screen.getAllByText("Save parameters").length).toBeGreaterThan(0);
    expect(screen.getByText(/Toggles and parameters are stored only in local KV/)).toBeTruthy();
  });
});
