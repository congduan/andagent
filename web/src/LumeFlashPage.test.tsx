import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { setLanguageMode } from "./i18n";

const mocks = vi.hoisted(() => ({ execTool: vi.fn() }));
vi.mock("./bridge", () => ({ execTool: mocks.execTool }));

import { LumeFlashPage } from "./LumeFlashPage";

const INSPECT_OK = JSON.stringify({
  status: "OK", source: "flash_args", appOnly: false, totalBytes: 4096,
  images: [
    { name: "bootloader.bin", offset: 0, offsetHex: "0x0", bytes: 1024 },
    { name: "lume.bin", offset: 65536, offsetHex: "0x10000", bytes: 3072 },
  ],
  warnings: [],
});
const PICK_OK = JSON.stringify({ count: 2, uris: ["content://fw/bootloader.bin", "content://fw/lume.bin"] });
const FLASH_OK = JSON.stringify({
  status: "OK", chip: "ESP32-S3", totalBytes: 4096, elapsedMs: 1200,
  images: [{ name: "bootloader.bin", verified: true }, { name: "lume.bin", verified: true }],
  warnings: [],
});

function route(flashResult: { ok: boolean; result: string } = { ok: true, result: FLASH_OK }) {
  mocks.execTool.mockImplementation(async (name: string) => {
    if (name === "file_pick") return { ok: true, result: PICK_OK };
    if (name === "lume_firmware_inspect") return { ok: true, result: INSPECT_OK };
    if (name === "otg_request") return { ok: true, result: "OK" };
    if (name === "lume_flash") return flashResult;
    return { ok: false, result: "ERROR: 未知工具" };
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

describe("LumeFlashPage", () => {
  it("选择固件后展示镜像清单与偏移", async () => {
    route();
    render(<LumeFlashPage />);
    fireEvent.click(screen.getByRole("button", { name: "选择固件文件" }));
    await waitFor(() => expect(screen.getByText("bootloader.bin")).toBeTruthy());
    expect(screen.getByText("lume.bin")).toBeTruthy();
    expect(screen.getByText("偏移 0x0 · 1.0 KB")).toBeTruthy();
    expect(screen.getByText("偏移 0x10000 · 3.0 KB")).toBeTruthy();
    expect(screen.getByText("4.0 KB")).toBeTruthy();
    expect(mocks.execTool).toHaveBeenCalledWith("file_pick", { mime: "*/*", multiple: true });
    expect(mocks.execTool).toHaveBeenCalledWith("lume_firmware_inspect", { uris: JSON.parse(PICK_OK).uris });
  });

  it("烧录成功后进入成功态", async () => {
    route();
    render(<LumeFlashPage />);
    fireEvent.click(screen.getByRole("button", { name: "选择固件文件" }));
    await waitFor(() => expect(screen.getByText("bootloader.bin")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "开始烧录" }));
    await waitFor(() => expect(screen.getByText("烧录完成")).toBeTruthy());
    expect(screen.getByText("已写入 2 个镜像 · 1.2 s")).toBeTruthy();
    expect(mocks.execTool).toHaveBeenCalledWith("otg_request", { permission: "usb" });
    expect(mocks.execTool).toHaveBeenCalledWith("lume_flash", { uris: JSON.parse(PICK_OK).uris });
  });

  it("烧录失败进入失败态且可重试", async () => {
    route({ ok: false, result: "ERROR: 烧录: USB 设备: 未找到 USB 串口设备" });
    render(<LumeFlashPage />);
    fireEvent.click(screen.getByRole("button", { name: "选择固件文件" }));
    await waitFor(() => expect(screen.getByText("bootloader.bin")).toBeTruthy());
    fireEvent.click(screen.getByRole("button", { name: "开始烧录" }));
    await waitFor(() => expect(screen.getByText("烧录失败 · USB 设备")).toBeTruthy());
    expect(screen.getByText("未找到 USB 串口设备")).toBeTruthy();

    route();
    fireEvent.click(screen.getByRole("button", { name: "重试" }));
    await waitFor(() => expect(screen.getByText("烧录完成")).toBeTruthy());
  });

  it("未选文件时烧录按钮禁用", () => {
    route();
    render(<LumeFlashPage />);
    const btn = screen.getByRole("button", { name: "开始烧录" }) as HTMLButtonElement;
    expect(btn.disabled).toBe(true);
    expect(screen.getByText("尚未选择固件文件")).toBeTruthy();
  });
});
