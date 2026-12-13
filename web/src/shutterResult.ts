/** 快门读取结果（工具 canon_shutter 的 OK 载荷）。 */
export type ShutterReading = {
  shutterCount: number;
  model: string;
  serial: string;
  firmware: string;
};

export type ShutterOutcome =
  | { kind: "ok"; reading: ShutterReading }
  | { kind: "error"; stage: string; reason: string; raw: string };

/**
 * 把 canon_shutter 的返回文本归一成结构化结果（纯函数，便于单测）。
 * 工具契约：成功返回 JSON；失败返回 `ERROR: [阶段:] 原因`。
 */
export function parseShutterResult(raw: string): ShutterOutcome {
  const text = (raw ?? "").trim();
  if (!text) return { kind: "error", stage: "", reason: "EMPTY", raw: "" };
  if (text.startsWith("ERROR")) {
    const body = text.replace(/^ERROR:?\s*/, "");
    const idx = body.indexOf(":");
    const stage = idx > 0 ? body.slice(0, idx).trim() : "";
    const reason = idx > 0 ? body.slice(idx + 1).trim() : body.trim();
    return { kind: "error", stage, reason: reason || body, raw: text };
  }
  try {
    const obj = JSON.parse(text) as Record<string, unknown>;
    if (obj.status !== "OK" || typeof obj.shutterCount !== "number") {
      const fallback = typeof obj.error === "string" ? obj.error : "INCOMPLETE";
      return { kind: "error", stage: "", reason: fallback, raw: text };
    }
    return {
      kind: "ok",
      reading: {
        shutterCount: obj.shutterCount,
        model: typeof obj.model === "string" ? obj.model : "",
        serial: typeof obj.serial === "string" ? obj.serial : "",
        firmware: typeof obj.firmware === "string" ? obj.firmware : "",
      },
    };
  } catch {
    return { kind: "error", stage: "", reason: "UNPARSABLE", raw: text };
  }
}
