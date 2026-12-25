import { describe, expect, it } from "vitest";
import {
  activeNickname,
  isExactActive,
  isValidApiKey,
  maskBaseUrl,
  MAX_MODEL_PROFILES,
  normalizeBaseUrl,
  normalizeModel,
  normalizeNickname,
  parseProfiles,
  removeProfile,
  upsertProfile,
  type ModelProfile,
} from "./modelProfiles";

// R151: 模型档案前端纯逻辑（与 Kotlin ModelProfilesCodec 同口径）。

const p = (over: Partial<ModelProfile> = {}): ModelProfile => ({
  nickname: "glm",
  model: "glm-4.7",
  baseUrl: "https://api.z.ai/api/paas/v4",
  apiKey: "sk-test-1234567890",
  ...over,
});

describe("R151 modelProfiles · 校验", () => {
  it("昵称：trim、1..32、禁 / 与控制字符", () => {
    expect(normalizeNickname("  glm  ")).toBe("glm");
    expect(normalizeNickname("")).toBeNull();
    expect(normalizeNickname("a/b")).toBeNull();
    expect(normalizeNickname("a\nb")).toBeNull();
    expect(normalizeNickname("x".repeat(33))).toBeNull();
    expect(normalizeNickname("x".repeat(32))).toBe("x".repeat(32));
    expect(normalizeNickname(42)).toBeNull();
  });

  it("模型 id：非空、<=120、无控制字符", () => {
    expect(normalizeModel("  deepseek-v4.1-flash ")).toBe("deepseek-v4.1-flash");
    expect(normalizeModel("")).toBeNull();
    expect(normalizeModel("a\u0000b")).toBeNull();
    expect(normalizeModel("m".repeat(121))).toBeNull();
  });

  it("端点：仅 http/https、有 host、拒绝 userinfo、去尾斜杠", () => {
    expect(normalizeBaseUrl("https://api.deepseek.com/v1/")).toBe("https://api.deepseek.com/v1");
    expect(normalizeBaseUrl("http://127.0.0.1:8080/v1")).toBe("http://127.0.0.1:8080/v1");
    expect(normalizeBaseUrl("ftp://example.com")).toBeNull();
    expect(normalizeBaseUrl("https://user:pass@api.example.com/v1")).toBeNull();
    expect(normalizeBaseUrl("https://api.example.com/a b")).toBeNull();
    expect(normalizeBaseUrl("not a url")).toBeNull();
    expect(normalizeBaseUrl("")).toBeNull();
  });

  it("api key：非空、无空格/控制字符、长度上限", () => {
    expect(isValidApiKey("sk-abc123")).toBe(true);
    expect(isValidApiKey("  sk-abc123  ")).toBe(true);
    expect(isValidApiKey("sk abc")).toBe(false);
    expect(isValidApiKey("")).toBe(false);
    expect(isValidApiKey("k".repeat(513))).toBe(false);
  });
});

describe("R151 modelProfiles · 掩码", () => {
  it("只出 scheme://host[:port]/**，不含 userinfo/path/query/key", () => {
    expect(maskBaseUrl("https://api.z.ai/api/paas/v4?key=sk-secret#frag")).toBe("https://api.z.ai/**");
    expect(maskBaseUrl("https://user:pass@api.z.ai/v1")).toBe("https://api.z.ai/**");
    expect(maskBaseUrl("http://127.0.0.1:8080/v1")).toBe("http://127.0.0.1:8080/**");
    expect(maskBaseUrl("not a url")).toBe("**");
    expect(maskBaseUrl("ftp://x/y")).toBe("**");
    expect(maskBaseUrl("")).toBe("");
    expect(maskBaseUrl(null)).toBe("");
    const masked = maskBaseUrl("https://api.z.ai/api/paas/v4?key=sk-secret");
    expect(masked).not.toContain("sk-secret");
    expect(masked).not.toContain("/api/paas");
  });
});

describe("R151 modelProfiles · parse/upsert/remove/active", () => {
  it("解析数组与 {profiles:[...]} 包裹；非法结构返回 null（禁编辑防覆盖）", () => {
    expect(parseProfiles([p()])).toEqual([p()]);
    expect(parseProfiles(JSON.stringify([p()]))).toEqual([p()]);
    expect(parseProfiles({ profiles: [p()] })).toEqual([p()]);
    expect(parseProfiles("not json")).toBeNull();
    expect(parseProfiles({ nope: 1 })).toBeNull();
    expect(parseProfiles([p({ baseUrl: "ftp://x" })])).toBeNull();
    expect(parseProfiles([p(), p()])).toBeNull(); // 昵称重复视为损坏
    expect(parseProfiles([p({ nickname: "a" }), p({ nickname: "b" })])).toHaveLength(2);
  });

  it("upsert：新增必带 key；编辑留空沿用旧 key；大小写不敏感同键覆盖；满 20 拒绝", () => {
    const base = [p()];
    expect(upsertProfile(base, { nickname: "new", model: "m", baseUrl: "https://a.example.com", apiKey: "" }))
      .toEqual({ ok: false, error: "key" });
    const added = upsertProfile(base, { nickname: "new", model: "m", baseUrl: "https://a.example.com/", apiKey: "sk-new-000" });
    expect(added.ok).toBe(true);
    if (!added.ok) return;
    expect(added.profiles).toHaveLength(2);
    expect(added.profiles[1].baseUrl).toBe("https://a.example.com");

    const edited = upsertProfile(base, { nickname: "GLM", model: "glm-4.7-air", baseUrl: "https://api.z.ai/v2", apiKey: "" });
    expect(edited.ok).toBe(true);
    if (!edited.ok) return;
    expect(edited.profiles).toHaveLength(1);
    expect(edited.profiles[0].apiKey).toBe("sk-test-1234567890");
    expect(edited.profiles[0].model).toBe("glm-4.7-air");

    const full = Array.from({ length: MAX_MODEL_PROFILES }, (_, i) => p({ nickname: `p${i}` }));
    expect(upsertProfile(full, { nickname: "extra", model: "m", baseUrl: "https://a.example.com", apiKey: "sk-x" }))
      .toEqual({ ok: false, error: "full" });
    // 已满时覆盖已有条目仍允许
    expect(upsertProfile(full, { nickname: "p0", model: "m", baseUrl: "https://a.example.com", apiKey: "sk-x" }).ok).toBe(true);
  });

  it("upsert 校验错误映射", () => {
    expect(upsertProfile([], { nickname: "", model: "m", baseUrl: "https://a.example.com", apiKey: "sk-x" }))
      .toEqual({ ok: false, error: "nickname" });
    expect(upsertProfile([], { nickname: "n", model: "", baseUrl: "https://a.example.com", apiKey: "sk-x" }))
      .toEqual({ ok: false, error: "model" });
    expect(upsertProfile([], { nickname: "n", model: "m", baseUrl: "ftp://a", apiKey: "sk-x" }))
      .toEqual({ ok: false, error: "url" });
  });

  it("remove 大小写不敏感", () => {
    expect(removeProfile([p(), p({ nickname: "ds" })], "GLM").map((x) => x.nickname)).toEqual(["ds"]);
  });

  it("activeNickname 按 model+baseUrl(+key) 命中", () => {
    const list = [p()];
    expect(activeNickname(list, { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4/", apiKey: "sk-test-1234567890" })).toBe("glm");
    expect(activeNickname(list, { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "sk-other" })).toBeNull();
    // 当前未存 key 时只要 model+baseUrl 相同即命中（与 Kotlin 一致）
    expect(activeNickname(list, { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "" })).toBe("glm");
    expect(activeNickname(list, { model: "", baseUrl: "https://api.z.ai", apiKey: "" })).toBeNull();
  });
});

describe("R151 review 必修回归 · F4/F5", () => {
  it("F5 端点接受域与原生对齐：拒绝 WHATWG URL 会『修复』但 Java URI 判非法的输入", () => {
    // Java URI.getHost() 为 null（原生会丢弃）→ TS 必须同样拒绝
    expect(normalizeBaseUrl("https:///host")).toBeNull();
    expect(normalizeBaseUrl("https:host")).toBeNull();
    expect(normalizeBaseUrl("https://host\\path")).toBeNull();
    expect(normalizeBaseUrl("https://@host")).toBeNull();
    expect(normalizeBaseUrl("https://user@host/v1")).toBeNull();
    expect(normalizeBaseUrl("https://host:0/v1")).toBeNull();
    expect(normalizeBaseUrl("https://host:99999/v1")).toBeNull();
    expect(normalizeBaseUrl("https://my_host/v1")).toBeNull();
    expect(normalizeBaseUrl("//host/v1")).toBeNull();
  });

  it("F5 常见合法端点仍通过（含 IPv6 / localhost / 端口 / 尾斜杠）", () => {
    expect(normalizeBaseUrl("https://api.deepseek.com/v1")).toBe("https://api.deepseek.com/v1");
    expect(normalizeBaseUrl("https://api.z.ai:8443/api/paas/v4/")).toBe("https://api.z.ai:8443/api/paas/v4");
    expect(normalizeBaseUrl("http://localhost:11434/v1")).toBe("http://localhost:11434/v1");
    expect(normalizeBaseUrl("http://127.0.0.1:8000/v1")).toBe("http://127.0.0.1:8000/v1");
    expect(normalizeBaseUrl("http://[::1]:8080/v1")).toBe("http://[::1]:8080/v1");
    expect(normalizeBaseUrl("https://api.z.ai/v1")).toBe("https://api.z.ai/v1");
  });

  it("F4 isExactActive：三元组完全一致才 true（当前无 key 时不算命中）", () => {
    const list = [p()];
    expect(isExactActive(list[0], { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "sk-test-1234567890" })).toBe(true);
    expect(isExactActive(list[0], { model: " glm-4.7 ", baseUrl: "https://api.z.ai/api/paas/v4/", apiKey: "sk-test-1234567890" })).toBe(true);
    expect(isExactActive(list[0], { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "" })).toBe(false);
    expect(isExactActive(list[0], { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "sk-other" })).toBe(false);
    expect(isExactActive(list[0], { model: "glm-4.7", baseUrl: "https://other.example.com", apiKey: "sk-test-1234567890" })).toBe(false);
    // 与 activeNickname 的口径差是有意的：无 key 当前配置 → activeNickname 命中（展示用），isExactActive 不命中（切换用）
    const noKey = { model: "glm-4.7", baseUrl: "https://api.z.ai/api/paas/v4", apiKey: "" };
    expect(activeNickname(list, noKey)).toBe("glm");
    expect(isExactActive(list[0], noKey)).toBe(false);
  });
});
