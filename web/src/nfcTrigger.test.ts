import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { EXTRA_TOOL_DEFS } from "./extraTools";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";

type ToolDef = {
  name: string;
  description?: string;
  parameters?: {
    properties?: Record<string, { type?: string; description?: string }>;
    required?: string[];
  };
};

const defs = EXTRA_TOOL_DEFS as unknown as ToolDef[];
const findTool = (name: string): ToolDef => {
  const def = defs.find((t) => t.name === name);
  expect(def, `missing tool ${name}`).toBeTruthy();
  return def as ToolDef;
};

function repoFile(rel: string): string {
  const candidates = [resolve(process.cwd(), "..", rel), resolve(process.cwd(), rel)];
  const path = candidates.find((p) => existsSync(p)) ?? candidates[0];
  return readFileSync(path, "utf8");
}

function kotlinToolSource(): string {
  return repoFile("app/src/main/java/com/dc/andagent/tools/NfcTriggerTool.kt");
}

function kotlinDescription(): string {
  const source = kotlinToolSource();
  const match = source.match(/override val description\s*=\s*"([^"]+)"/);
  expect(match, "Kotlin NfcTriggerTool description not found").toBeTruthy();
  return match![1];
}

describe("R161 nfc_trigger mirror alignment", () => {
  it("registers nfc_trigger with description identical to Kotlin", () => {
    const def = findTool("nfc_trigger");
    expect(def.description).toBe(kotlinDescription());
  });

  it("declares exactly six parameters with empty required", () => {
    const def = findTool("nfc_trigger");
    expect(Object.keys(def.parameters?.properties ?? {}).sort()).toEqual(
      ["action", "confirm", "name", "prompt", "uid", "write_sticker"].sort(),
    );
    expect(def.parameters?.required).toEqual([]);
  });

  it("has metadata label/labelEn/icon and is not destructive", () => {
    const meta = TOOL_META["nfc_trigger"];
    expect(meta).toBeTruthy();
    expect(meta.label).toBe("NFC 贴纸快捷指令");
    expect(meta.labelEn).toBe("NFC sticker trigger");
    expect(meta.icon).toBe("zap");
    expect(meta.destructive).not.toBe(true);
    expect(TOOL_DESTRUCTIVE.has("nfc_trigger")).toBe(false);
  });

  it("description keeps safety boundary statements", () => {
    const desc = String(findTool("nfc_trigger").description ?? "");
    expect(desc).toContain("未登记");
    expect(desc).toContain("不自动执行");
    expect(desc).toContain("未认证数据");
    expect(desc).toContain("write_sticker=true");
    expect(desc).toContain("confirm=true");
    expect(desc).not.toContain("自动执行未登记");
  });

  it("Kotlin NfcTriggerRules stays pure JVM without android imports", () => {
    const rules = repoFile("app/src/main/java/com/dc/andagent/tools/NfcTriggerRules.kt");
    expect(rules).not.toContain("import android.");
    expect(rules).toContain("object NfcTriggerRules");
    expect(rules).toContain("application/vnd.andagent.trigger+json");
  });
});
