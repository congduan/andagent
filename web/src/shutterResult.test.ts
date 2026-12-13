import { describe, expect, it } from "vitest";
import { parseShutterResult } from "./shutterResult";

describe("parseShutterResult", () => {
  it("解析 OK 载荷为读数", () => {
    const raw = JSON.stringify({ status: "OK", model: "Canon EOS 1300D", serial: "12345", firmware: "1.0.0", shutterCount: 1240 });
    const outcome = parseShutterResult(raw);
    expect(outcome.kind).toBe("ok");
    if (outcome.kind !== "ok") return;
    expect(outcome.reading.shutterCount).toBe(1240);
    expect(outcome.reading.model).toBe("Canon EOS 1300D");
  });

  it("带阶段的错误拆出 stage 与 reason", () => {
    const outcome = parseShutterResult("ERROR: 属性缺失: D1AC 未出现在 6 轮事件中");
    expect(outcome.kind).toBe("error");
    if (outcome.kind !== "error") return;
    expect(outcome.stage).toBe("属性缺失");
    expect(outcome.reason).toContain("D1AC");
  });

  it("无阶段的错误原样作为 reason", () => {
    const outcome = parseShutterResult("ERROR: 未找到佳能 USB 设备；先调用 usb_list");
    expect(outcome.kind).toBe("error");
    if (outcome.kind !== "error") return;
    expect(outcome.stage).toBe("");
    expect(outcome.reason).toContain("未找到佳能 USB 设备");
  });

  it("空结果与非 JSON 走兜底键", () => {
    const empty = parseShutterResult("   ");
    const garbage = parseShutterResult("<html>500</html>");
    if (empty.kind !== "error" || garbage.kind !== "error") throw new Error("expected error");
    expect(empty.reason).toBe("EMPTY");
    expect(garbage.reason).toBe("UNPARSABLE");
  });

  it("缺快门数时判定不完整，不把 0 当读数", () => {
    const outcome = parseShutterResult(JSON.stringify({ status: "OK", model: "Canon EOS R6" }));
    if (outcome.kind !== "error") throw new Error("expected error");
    expect(outcome.reason).toBe("INCOMPLETE");
  });
});
