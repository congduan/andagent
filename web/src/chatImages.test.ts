import { beforeEach, describe, expect, it } from "vitest";
import { attachToolImages, chatImageUrl, hydrateChatImages, imagesOfMessage } from "./chatImages";
import { visionCapable } from "./modelConfig";

// R88: 图片附件在消息里只留相对路径；base64 只在发给模型前按路径补水。

const installBridge = (base64: (path: string) => string) => {
  (window as unknown as { AndroidBridge?: unknown }).AndroidBridge = {
    chatImageBase64: base64,
  };
};

beforeEach(() => {
  delete (window as unknown as { AndroidBridge?: unknown }).AndroidBridge;
});

describe("chatImageUrl", () => {
  it("把相对路径映射到 /local/ 只读路由", () => {
    expect(chatImageUrl("chat-images/a.jpg")).toBe("/local/chat-images/a.jpg");
  });

  it("已经是 data:/http(s)/绝对路径的直接透传", () => {
    expect(chatImageUrl("data:image/jpeg;base64,AAA")).toBe("data:image/jpeg;base64,AAA");
    expect(chatImageUrl("https://x/y.png")).toBe("https://x/y.png");
    expect(chatImageUrl("/local/chat-images/a.jpg")).toBe("/local/chat-images/a.jpg");
  });
});

describe("hydrateChatImages", () => {
  it("按路径补 base64 与 mimeType，消息本体不被修改", () => {
    installBridge((path) => (path === "chat-images/a.jpg" ? "QUJD" : ""));
    const message = {
      role: "user",
      content: [
        { type: "text", text: "这是什么" },
        { type: "image", path: "chat-images/a.jpg", mimeType: "image/jpeg" },
      ],
    };
    const [hydrated] = hydrateChatImages([message]);
    expect(hydrated.content).toEqual([
      { type: "text", text: "这是什么" },
      { type: "image", data: "QUJD", mimeType: "image/jpeg" },
    ]);
    // 原始消息仍是路径形态（持久化只存路径）。
    expect((message.content[1] as { data?: string }).data).toBeUndefined();
  });

  it("读不到图时降级成一句说明，不把空图发给模型", () => {
    installBridge(() => "");
    const [hydrated] = hydrateChatImages([
      { role: "user", content: [{ type: "image", path: "chat-images/gone.jpg" }] },
    ]);
    const parts = hydrated.content as Array<{ type: string; text?: string }>;
    expect(parts).toHaveLength(1);
    expect(parts[0].type).toBe("text");
    expect(parts[0].text).toBeTruthy();
  });

  it("字符串 content（无图消息）原样返回", () => {
    const messages = [{ role: "user", content: "纯文本" }];
    expect(hydrateChatImages(messages)[0].content).toBe("纯文本");
  });
});

describe("imagesOfMessage", () => {
  it("取出消息里的图片附件（重试/编辑时沿用原图）", () => {
    const images = imagesOfMessage({
      content: [
        { type: "text", text: "看图" },
        { type: "image", path: "chat-images/a.jpg", mimeType: "image/jpeg" },
      ],
    });
    expect(images).toEqual([
      {
        path: "chat-images/a.jpg",
        url: "/local/chat-images/a.jpg",
        width: 0,
        height: 0,
        bytes: 0,
        mimeType: "image/jpeg",
      },
    ]);
    expect(imagesOfMessage({ content: "纯文本" })).toEqual([]);
  });
});

describe("visionCapable", () => {
  it("常见视觉模型命中，纯文本模型不命中", () => {
    expect(visionCapable("glm-4v-flash")).toBe(true);
    expect(visionCapable("qwen-vl-max")).toBe(true);
    expect(visionCapable("gpt-4o")).toBe(true);
    expect(visionCapable("deepseek-chat")).toBe(false);
    expect(visionCapable("glm-4-plus")).toBe(false);
  });

  it("DeepSeek 多模态型号可自动识别，显式开关可覆盖", () => {
    expect(visionCapable("deepseek-vl2")).toBe(true);
    expect(visionCapable("deepseek-ai/DeepSeek-VL2")).toBe(true);
    expect(visionCapable("deepseek-ocr")).toBe(true);
    expect(visionCapable("deepseek-flash")).toBe(true);
    expect(visionCapable("deepseek-v4.1-flash")).toBe(true);
    expect(visionCapable("deepseek-chat", "on")).toBe(true);
    expect(visionCapable("gpt-4o", "off")).toBe(false);
  });
});

describe("attachToolImages", () => {
  const orig = [
    { role: "user", content: "看屏幕" },
    {
      role: "toolResult",
      content: [
        {
          type: "text",
          text: JSON.stringify({ ok: true, path: "/sdcard/a.jpg", thumbnailBase64: "QUJD", thumbnailMime: "image/jpeg" }),
        },
      ],
    },
  ];
  const proj = [
    { role: "user", content: "看屏幕" },
    { role: "toolResult", content: [{ type: "text", text: "{\"ok\":true}" }] },
  ];

  it("把最近工具结果的缩略图补成 image part，不动原消息", () => {
    const out = attachToolImages(orig, proj);
    const content = out[1].content as Array<{ type: string; data?: string; mimeType?: string }>;
    expect(content).toHaveLength(2);
    expect(content[1]).toEqual({ type: "image", data: "QUJD", mimeType: "image/jpeg" });
    expect((orig[1].content as Array<{ type: string }>).map((p) => p.type)).toEqual(["text"]);
  });

  it("非 JSON 或没有缩略图的结果不补图", () => {
    const plain = [{ role: "toolResult", content: [{ type: "text", text: "ERROR: nope" }] }];
    expect(attachToolImages(plain, plain)[0].content).toEqual([{ type: "text", text: "ERROR: nope" }]);
  });
});
