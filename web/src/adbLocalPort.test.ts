import { describe, expect, it } from "vitest";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";
import { DEFAULT_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT_EN } from "./bridge";
import { BUILTIN_TOOL_NAMES } from "./agent";

type ToolDef = {
  name: string;
  description: string;
  parameters: { type: string; properties: Record<string, unknown>; required?: string[] };
};

describe("R102 adb_local_port", () => {
  it("extraTools 中存在 adb_local_port 且无参数/无必填", () => {
    const tool = EXTRA_TOOL_DEFS.find((t) => t.name === "adb_local_port") as ToolDef | undefined;
    expect(tool).toBeDefined();
    expect(tool!.parameters.type).toBe("object");
    expect(tool!.parameters.properties).toEqual({});
    expect(tool!.parameters.required ?? []).toEqual([]);
    expect(tool!.description).toContain("loopback");
  });

  it("TOOL_META.adb_local_port 有 label/labelEn/icon 且非破坏性", () => {
    const meta = TOOL_META.adb_local_port;
    expect(meta).toBeDefined();
    expect(meta.label).toBeTruthy();
    expect(meta.labelEn).toBeTruthy();
    expect(meta.icon).toBeTruthy();
    expect(TOOL_DESTRUCTIVE.has("adb_local_port")).toBe(false);
  });

  it("中英文系统提示词都包含 adb_local_port", () => {
    expect(DEFAULT_SYSTEM_PROMPT).toContain("adb_local_port");
    expect(DEFAULT_SYSTEM_PROMPT_EN).toContain("adb_local_port");
  });

  it("BUILTIN_TOOL_NAMES 包含 adb_local_port 且无重复", () => {
    expect(BUILTIN_TOOL_NAMES).toContain("adb_local_port");
    const dups = BUILTIN_TOOL_NAMES.filter((n, i) => BUILTIN_TOOL_NAMES.indexOf(n) !== i);
    expect(dups).toEqual([]);
  });
});
