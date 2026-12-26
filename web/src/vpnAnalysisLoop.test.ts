import { describe, expect, it } from "vitest";
import { DEFAULT_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT_EN } from "./bridge";
import { EXTRA_TOOL_DEFS } from "./extraTools";

type ToolDef = {
  name: string;
  description?: string;
  parameters?: { properties?: Record<string, { description?: string }> };
};

const defs = EXTRA_TOOL_DEFS as unknown as ToolDef[];
const findTool = (name: string): ToolDef => {
  const def = defs.find((t) => t.name === name);
  expect(def, `missing tool ${name}`).toBeTruthy();
  return def as ToolDef;
};

describe("R145③ VPN/pcap analysis loop alignment", () => {
  it("zh/en system prompts include the closed-loop workflow and limits", () => {
    for (const kw of ["vpn_diag(action=pcap)", "pcap_dns", "payload_capture"]) {
      expect(DEFAULT_SYSTEM_PROMPT).toContain(kw);
      expect(DEFAULT_SYSTEM_PROMPT_EN).toContain(kw);
    }
    expect(DEFAULT_SYSTEM_PROMPT).toContain("局限");
    expect(DEFAULT_SYSTEM_PROMPT).toContain("无法归因");
    expect(DEFAULT_SYSTEM_PROMPT_EN.toLowerCase()).toContain("limit");
    expect(DEFAULT_SYSTEM_PROMPT_EN.toLowerCase()).toContain("cannot be attributed");
    // DNS 日志始终含域名（不受 payload_capture 影响），pcap 才需要 payload_capture；停止后先分析现有证据
    expect(DEFAULT_SYSTEM_PROMPT).toContain("DNS 日志始终记录域名");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("DNS logs always record domains");
    expect(DEFAULT_SYSTEM_PROMPT).not.toContain("需要域名时 vpn_start(payload_capture=true)");
    expect(DEFAULT_SYSTEM_PROMPT).toContain("先分析现有日志/pcap");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("analyze existing logs/pcap first");
  });

  it("vpn_start separates always-on DNS logs from pcap metadata mode", () => {
    const start = findTool("vpn_start");
    const desc = String(start.description ?? "");
    expect(desc).toContain("DNS 日志始终记录域名");
    expect(desc).toContain("pcap 抓包默认只留五元组/长度元数据");
    const pc = String(start.parameters?.properties?.payload_capture?.description ?? "");
    expect(pc).toContain("DNS 日志不受此开关影响");
  });

  it("pcap tools describe encrypted vault paths while keeping /sdcard", () => {
    for (const name of ["pcap_summary", "pcap_dns", "pcap_http"]) {
      const def = findTool(name);
      const desc = String(def.description ?? "");
      expect(desc.includes("vpn-*.pcap.enc") || desc.includes("自动解密")).toBe(true);
      expect(desc).toContain("/sdcard");
      const pathDesc = String(def.parameters?.properties?.path?.description ?? "");
      expect(pathDesc).toContain("加密");
    }
  });

  it("vpn_diag exposes nextSteps/auto-decrypt hints and keeps tool counts", () => {
    const diag = findTool("vpn_diag");
    expect(String(diag.description ?? "")).toContain("nextSteps");
    expect(String(diag.description ?? "")).toContain("自动解密");
    expect(defs.filter((t) => t.name.startsWith("vpn_")).length).toBe(7);
    expect(defs.filter((t) => t.name.startsWith("pcap_")).length).toBe(3);
  });
});
