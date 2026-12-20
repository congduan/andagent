import { beforeEach, describe, expect, it, vi } from "vitest";
import { SessionStore } from "./sessions";

type Bridge = NonNullable<Window["AndroidBridge"]>;

const INDEX_KEY = "andagent.sessions.index.v1";
const LEGACY_KEY = "andagent.messages.v1";
const sessionKey = (id: string) => `andagent.session.${id}`;
const kvKey = (id: string) => `sessions/${id.startsWith("s_") ? id : `s_${id}`}`;

function installKvBridge(store = new Map<string, string>()): Map<string, string> {
  const kvCall = (name: string, raw: string): string => {
    const args = JSON.parse(raw) as { namespace?: string; key?: string; value_json?: string };
    const ns = args.namespace ?? "default";
    const skey = `${ns}/${args.key}`;
    if (name === "kv_get") {
      const hit = store.get(skey);
      if (hit === undefined) return JSON.stringify({ found: false, namespace: ns, key: args.key });
      return JSON.stringify({ found: true, namespace: ns, key: args.key, value: JSON.parse(hit) });
    }
    if (name === "kv_set") {
      store.set(skey, args.value_json ?? "");
      return JSON.stringify({ ok: true, namespace: ns, key: args.key });
    }
    if (name === "kv_delete") {
      return store.delete(skey)
        ? JSON.stringify({ deleted: true, namespace: ns, key: args.key })
        : `ERROR: 键不存在：${ns}:${args.key}`;
    }
    return `ERROR: 未知工具 ${name}`;
  };
  window.AndroidBridge = { kvCall } as unknown as Bridge;
  return store;
}

beforeEach(() => {
  localStorage.clear();
  delete window.AndroidBridge;
});

describe("SessionStore 持久化 JSON shape 校验与归一化", () => {
  it("会话体为合法 JSON 但非数组时（localStorage 与 KV），load 一律返回空数组", () => {
    const badPayloads = ['{"role":"user"}', "42", '"hello"', "true", "null"];
    for (const raw of badPayloads) {
      localStorage.setItem(sessionKey("s_bad"), raw);
      expect(SessionStore.load("s_bad")).toEqual([]);
    }

    const kv = new Map<string, string>();
    installKvBridge(kv);
    for (const raw of badPayloads) {
      kv.set(kvKey("s_kv_bad"), JSON.stringify(raw));
      expect(SessionStore.load("s_kv_bad")).toEqual([]);
    }
  });

  it("会话体数组包含非对象坏元素时过滤坏元素、保留有效消息对象", () => {
    const mixed = [null, 123, "bad", ["nested"], { role: "user", content: "hello" }];
    localStorage.setItem(sessionKey("s_mix"), JSON.stringify(mixed));
    expect(SessionStore.load("s_mix")).toEqual([{ role: "user", content: "hello" }]);
  });

  it("索引为合法 JSON 但非数组时，list 返回空数组；KV 索引损坏时回退有效本地索引", () => {
    for (const raw of ['{"id":"s_1"}', "123", '"bad"', "true", "null"]) {
      localStorage.setItem(INDEX_KEY, raw);
      expect(SessionStore.list()).toEqual([]);
    }

    const kv = new Map<string, string>();
    kv.set("sessions/index", JSON.stringify('{"corrupted":true}'));
    localStorage.setItem(INDEX_KEY, JSON.stringify([{ id: "s_local", title: "本地有效", updatedAt: 50 }]));
    installKvBridge(kv);

    expect(SessionStore.list()).toEqual([{ id: "s_local", title: "本地有效", updatedAt: 50 }]);
  });

  it("索引数组含损坏条目、错类型字段或重复 id 时防御性归一化且不抛错", () => {
    const corruptedIndex = [
      null,
      123,
      "bad",
      {},
      { id: "" },
      { id: "   ", title: "blank", updatedAt: 1 },
      { id: 99, title: "num-id", updatedAt: 1 },
      {
        id: "s_norm",
        title: 404,
        updatedAt: "not-a-number",
        usage: { input: "x", output: 10 },
        bodySource: "invalid",
        rev: -3,
      },
      { id: "s_dup", title: "older", updatedAt: 10 },
      { id: "s_dup", title: "newer", updatedAt: 20, usage: { input: 3, output: 7 } },
    ];
    localStorage.setItem(INDEX_KEY, JSON.stringify(corruptedIndex));

    const list = SessionStore.list();
    expect(list.map((s) => s.id)).toEqual(["s_dup", "s_norm"]);

    const dup = list.find((s) => s.id === "s_dup")!;
    expect(dup).toEqual({ id: "s_dup", title: "newer", updatedAt: 20, usage: { input: 3, output: 7 } });

    const norm = list.find((s) => s.id === "s_norm")!;
    expect(typeof norm.title).toBe("string");
    expect(norm.title.length).toBeGreaterThan(0);
    expect(norm.updatedAt).toBe(0);
    expect(norm.usage).toBeUndefined();
    expect(norm.bodySource).toBeUndefined();
    expect(norm.rev).toBeUndefined();

    // 归一化后的索引参与后续 scrubSecrets / rename 不会抛异常
    expect(() => SessionStore.scrubSecrets()).not.toThrow();
    expect(() => SessionStore.rename("s_norm", "修复标题")).not.toThrow();
    expect(SessionStore.list().find((s) => s.id === "s_norm")?.title).toBe("修复标题");
  });

  it("兼容旧版本格式：v1 legacy 与无 usage 的早期 SessionMeta，以及损坏 legacy 不崩溃", () => {
    // 早期无 usage / bodySource / rev 的元数据
    localStorage.setItem(
      INDEX_KEY,
      JSON.stringify([{ id: "s_v0", title: "早期会话", updatedAt: 1000 }]),
    );
    expect(SessionStore.list()).toEqual([{ id: "s_v0", title: "早期会话", updatedAt: 1000 }]);

    // 损坏的 v1 legacy（非数组或含 null）按空会话处理，不崩溃
    localStorage.clear();
    localStorage.setItem(LEGACY_KEY, '{"not":"array"}');
    expect(SessionStore.list()).toEqual([]);

    localStorage.setItem(LEGACY_KEY, JSON.stringify([null, 42, "x"]));
    expect(SessionStore.list()).toEqual([]);

    // 含坏元素与合法消息混合的 v1 legacy 可正常迁移
    localStorage.setItem(LEGACY_KEY, JSON.stringify([null, { role: "user", content: "旧版消息" }]));
    const migrated = SessionStore.list();
    expect(migrated).toHaveLength(1);
    expect(migrated[0].title).toBe("旧版消息");
    expect(SessionStore.load(migrated[0].id)).toEqual([{ role: "user", content: "旧版消息" }]);
  });

  it("migrateToKv 跳过语法合法但非数组的会话体，不把损坏对象写进 KV", () => {
    localStorage.setItem(
      INDEX_KEY,
      JSON.stringify([
        { id: "s_obj_bad", title: "坏对象", updatedAt: 2 },
        { id: "s_good", title: "好会话", updatedAt: 1 },
      ]),
    );
    localStorage.setItem(sessionKey("s_obj_bad"), '{"password":"secret"}');
    localStorage.setItem(sessionKey("s_good"), JSON.stringify([{ role: "user", content: "hi" }]));

    const kv = installKvBridge();
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      const list = SessionStore.list();
      expect(list.map((s) => s.id)).toEqual(["s_good"]);
      expect(kv.has(kvKey("s_obj_bad"))).toBe(false);
    } finally {
      warn.mockRestore();
    }
  });
});
