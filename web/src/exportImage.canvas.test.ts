import { afterEach, describe, expect, it, vi } from "vitest";
import { layoutLongImage, renderConversationImage, type LongImageSection } from "./exportImage";

function canvasHarness() {
  const contexts = Array.from({ length: 2 }, () => {
    const ctx = {
      font: "",
      measureText: vi.fn((text: string) => ({ width: text.length * 8 })),
      scale: vi.fn(), fillRect: vi.fn(), fillText: vi.fn(), beginPath: vi.fn(),
      moveTo: vi.fn(), lineTo: vi.fn(), arcTo: vi.fn(), closePath: vi.fn(),
      fill: vi.fn(), stroke: vi.fn(), setLineDash: vi.fn(),
      createLinearGradient: () => ({ addColorStop: vi.fn() }),
    };
    return ctx;
  });
  const canvases: HTMLCanvasElement[] = [];
  vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockImplementation(function (this: HTMLCanvasElement) {
    canvases.push(this);
    return contexts[canvases.length - 1] as unknown as CanvasRenderingContext2D;
  });
  const encode = vi.spyOn(HTMLCanvasElement.prototype, "toBlob").mockImplementation(callback => {
    callback(new Blob(["png"], { type: "image/png" }));
  });
  return { contexts, canvases, encode };
}

const sections: LongImageSection[] = Array.from({ length: 40 }, () => ({
  role: "assistant", at: 0, blocks: [{ kind: "text", text: "Repeated text for measurement" }],
}));
afterEach(() => vi.restoreAllMocks());

describe("long image canvas resources", () => {
  it("reuses measurements without changing text layout and releases both canvases", async () => {
    vi.spyOn(Date, "now").mockReturnValue(0);
    let baselineCalls = 0;
    const baseline = layoutLongImage(sections, {
      title: "Test", generatedAt: 0,
      measure: text => { baselineCalls++; return text.length * 8; },
    });
    const { contexts, canvases } = canvasHarness();
    expect(await renderConversationImage(sections, "Test")).toMatch(/^data:image\/png;base64,/);
    expect(contexts[1].fillText.mock.calls).toEqual(
      baseline.ops.flatMap(op => op.op === "text" ? [[op.text, op.x, op.y]] : []),
    );
    expect(contexts[0].measureText.mock.calls.length).toBeLessThan(baselineCalls / 4);
    expect(canvases.map(c => [c.width, c.height])).toEqual([[0, 0], [0, 0]]);
  });

  it("releases bitmap storage when PNG encoding returns null", async () => {
    const { canvases, encode } = canvasHarness();
    encode.mockImplementation(callback => callback(null));
    expect(await renderConversationImage(sections, "Test")).toMatch(/^ERROR:/);
    expect(canvases.map(c => [c.width, c.height])).toEqual([[0, 0], [0, 0]]);
  });

  it("releases bitmap storage when painting throws", async () => {
    const { contexts, canvases } = canvasHarness();
    contexts[1].fillText.mockImplementation(() => { throw new Error("paint failed"); });
    await expect(renderConversationImage(sections, "Test")).rejects.toThrow("paint failed");
    expect(canvases.map(c => [c.width, c.height])).toEqual([[0, 0], [0, 0]]);
  });

  it("releases the probe without allocating a large canvas for oversized content", async () => {
    const { canvases, encode } = canvasHarness();
    expect(await renderConversationImage(Array(20).fill(sections).flat(), "Test")).toMatch(/^ERROR:/);
    expect(canvases.map(c => [c.width, c.height])).toEqual([[0, 0]]);
    expect(encode).not.toHaveBeenCalled();
  });
});
