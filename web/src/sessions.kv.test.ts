import { beforeEach, describe, expect, it, vi } from "vitest";
import { SessionStore } from "./sessions";

type Bridge = NonNullable<Window["AndroidBridge"]>;

const INDEX_KEY = "andagent.sessions.index.v1";
const LEGACY_KEY = "andagent.messages.v1";
const sessionKey = (id: string) => `andagent.session.${id}`;
const kvKey = (id: string) => `sessions/${id.startsWith("s_") ? id : `s_${id}`}`;

/** 最小 KV 桥：模拟 kv_get/kv_set/kv_delete，可注入写/删失败（64KB 上限或只读故障）。 */
function installKvBridge(
  store = new Map<string, string>(),
  shouldFail: (key: string) => boolean = () => false,
  shouldFailDelete: (key: string) => boolean = () => false,
): Map<string, string> {
  const kvCall = (name: string, raw: string): string => {
    const args = JSON.parse(raw) as { namespace?: string; key?: string; value_json?: string };
    const ns = args.namespace ?? "default";
    const skey = `${ns}/${args.key}`;
    switch (name) {
      case "kv_get": {
        const hit = store.get(skey);
        if (hit === undefined) return JSON.stringify({ found: false, namespace: ns, key: args.key });
        return JSON.stringify({ found: true, namespace: ns, key: args.key, value: JSON.parse(hit) });
      }
      case "kv_set": {
        if (args.key && shouldFail(args.key)) return "ERROR: 值超过 64KB 上限（sessions）";
        if (args.value_json === undefined) return "ERROR: 缺少 value_json";
        store.set(skey, args.value_json);
        return JSON.stringify({ ok: true, namespace: ns, key: args.key });
      }
      case "kv_delete": {
        if (args.key && shouldFailDelete(args.key)) return "ERROR: KV 删除失败";
        const existed = store.delete(skey);
        if (!existed) return `ERROR: 键不存在：${ns}:${args.key}`;
        return JSON.stringify({ deleted: true, namespace: ns, key: args.key });
      }
      default:
        return `ERROR: 未知 KV 工具 ${name}`;
    }
  };
  window.AndroidBridge = { kvCall } as unknown as Bridge;
  return store;
}

const msgs = (text: string) => [{ role: "user", content: text }, { role: "assistant", content: "ok" }];

beforeEach(() => {
  localStorage.clear();
  delete window.AndroidBridge;
});

describe("SessionStore KV 适配", () => {
  it("KV 可用时，保存走 KV 且不写 localStorage", () => {
    const kv = installKvBridge();
    const list = SessionStore.save("s_test1", msgs("你好 KV"));

    expect(kv.has("sessions/index")).toBe(true);
    expect(kv.has(kvKey("s_test1"))).toBe(true);
    // 存的是 value_json（JSON 字符串），对端 kv_get 会解析成原字符串
    expect(JSON.parse(JSON.parse(kv.get(kvKey("s_test1"))!))).toEqual(msgs("你好 KV"));
    expect(localStorage.getItem(INDEX_KEY)).toBeNull();
    expect(list[0].id).toBe("s_test1");
    expect(SessionStore.load("s_test1")).toEqual(msgs("你好 KV"));
  });

  it("桥不可用时回退 localStorage（浏览器预览 / npm test）", () => {
    SessionStore.save("s_web", msgs("浏览器"));
    expect(JSON.parse(localStorage.getItem(INDEX_KEY)!)[0].id).toBe("s_web");
    expect(JSON.parse(localStorage.getItem(sessionKey("s_web"))!)).toEqual(msgs("浏览器"));
    expect(SessionStore.load("s_web")).toEqual(msgs("浏览器"));
  });

  it("KV 写失败（超 64KB）时镜像 localStorage，消息不丢", () => {
    installKvBridge(new Map(), (key) => key.startsWith("s_"));
    SessionStore.save("s_big", msgs("很长很长"));
    expect(SessionStore.load("s_big")).toEqual(msgs("很长很长"));
    expect(JSON.parse(localStorage.getItem(sessionKey("s_big"))!)).toEqual(msgs("很长很长"));
    // 索引仍进 KV，列表不会漏掉这条会话
    expect(SessionStore.list().some((s) => s.id === "s_big")).toBe(true);
  });

  it("首次读取把 localStorage 会话复制进 KV，且不删除源键", () => {
    const meta = [{ id: "s_old", title: "旧会话", updatedAt: 1 }];
    localStorage.setItem(INDEX_KEY, JSON.stringify(meta));
    localStorage.setItem(sessionKey("s_old"), JSON.stringify(msgs("旧消息")));

    const kv = installKvBridge();
    const list = SessionStore.list();

    expect(list[0].id).toBe("s_old");
    expect(kv.has(kvKey("s_old"))).toBe(true);
    expect(kv.has("sessions/index")).toBe(true);
    // 保守迁移：原始 localStorage 键保留
    expect(localStorage.getItem(INDEX_KEY)).not.toBeNull();
    expect(localStorage.getItem(sessionKey("s_old"))).not.toBeNull();
    expect(SessionStore.load("s_old")).toEqual(msgs("旧消息"));
  });

  it("KV 模式下删除会话会同时清 KV 与 localStorage", () => {
    const kv = installKvBridge();
    SessionStore.save("s_del", msgs("待删"));
    localStorage.setItem(sessionKey("s_del"), JSON.stringify(msgs("待删")));

    const left = SessionStore.remove("s_del");

    expect(left).toEqual([]);
    expect(kv.has(kvKey("s_del"))).toBe(false);
    expect(localStorage.getItem(sessionKey("s_del"))).toBeNull();
  });

  it("removeMany 双清会话体，并只持久化一次剩余索引", () => {
    const kv = installKvBridge();
    SessionStore.save("s_a", msgs("A"));
    SessionStore.save("s_b", msgs("B"));
    SessionStore.save("s_c", msgs("C"));
    localStorage.setItem(sessionKey("s_a"), JSON.stringify(msgs("A")));
    localStorage.setItem(sessionKey("s_b"), JSON.stringify(msgs("B")));
    let indexWrites = 0;
    const originalCall = window.AndroidBridge!.kvCall!;
    window.AndroidBridge!.kvCall = (name, raw) => {
      if (name === "kv_set" && JSON.parse(raw).key === "index") indexWrites++;
      return originalCall(name, raw);
    };

    const left = SessionStore.removeMany(["s_a", "s_b", "s_a"]);

    expect(left.map((s) => s.id)).toEqual(["s_c"]);
    expect(SessionStore.list().map((s) => s.id)).toEqual(["s_c"]);
    expect(JSON.parse(JSON.parse(kv.get("sessions/index")!)).map((s: { id: string }) => s.id)).toEqual(["s_c"]);
    expect(indexWrites).toBe(1);
    for (const id of ["s_a", "s_b"]) {
      expect(kv.has(kvKey(id))).toBe(false);
      expect(localStorage.getItem(sessionKey(id))).toBeNull();
    }
    expect(kv.has(kvKey("s_c"))).toBe(true);
  });
});

describe("SessionStore 跨后端一致性", () => {
  it("已有 KV 会话后续写入失败镜像到 localStorage，读取返回新内容且清理旧 KV", () => {
    let failBody = false;
    const kv = installKvBridge(new Map(), (key) => failBody && key === "s_grow");
    SessionStore.save("s_grow", msgs("v1"));
    expect(SessionStore.load("s_grow")).toEqual(msgs("v1"));

    failBody = true;
    const v2 = [...msgs("v1"), { role: "user", content: "v2-large" }];
    SessionStore.save("s_grow", v2);

    expect(SessionStore.load("s_grow")).toEqual(v2);
    expect(kv.has(kvKey("s_grow"))).toBe(false);
    expect(JSON.parse(localStorage.getItem(sessionKey("s_grow"))!)).toEqual(v2);
  });

  it("会话体 KV 写入和删除同时失败时，仍优先读取 localStorage 新内容", () => {
    let broken = false;
    const kv = installKvBridge(
      new Map(),
      (key) => broken && key === "s_ro",
      (key) => broken && key === "s_ro",
    );
    SessionStore.save("s_ro", msgs("v1"));

    broken = true;
    const v2 = [...msgs("v1"), { role: "user", content: "v2-ro" }];
    SessionStore.save("s_ro", v2);

    // 旧 KV 记录因删除失败仍存在，但读取必须返回 localStorage 中的新内容
    expect(kv.has(kvKey("s_ro"))).toBe(true);
    expect(SessionStore.load("s_ro")).toEqual(v2);
  });

  it("KV 写入恢复后，重新以 KV 为准并清理回退标记与镜像", () => {
    let failBody = false;
    const kv = installKvBridge(
      new Map(),
      (key) => failBody && key === "s_rec",
      (key) => failBody && key === "s_rec",
    );
    SessionStore.save("s_rec", msgs("v1"));

    failBody = true;
    SessionStore.save("s_rec", msgs("v2-local"));
    expect(SessionStore.load("s_rec")).toEqual(msgs("v2-local"));

    failBody = false;
    SessionStore.save("s_rec", msgs("v3-kv"));

    expect(SessionStore.load("s_rec")).toEqual(msgs("v3-kv"));
    expect(JSON.parse(JSON.parse(kv.get(kvKey("s_rec"))!))).toEqual(msgs("v3-kv"));
    expect(localStorage.getItem(sessionKey("s_rec"))).toBeNull();
    expect(SessionStore.list().find((s) => s.id === "s_rec")?.bodySource).toBeUndefined();
  });

  it("索引 KV 写入失败时 rename/remove 读取不回退旧 KV，恢复后切回 KV", () => {
    let failIndex = false;
    const kv = installKvBridge(
      new Map(),
      (key) => failIndex && key === "index",
      (key) => failIndex && key === "index",
    );
    SessionStore.save("s_1", msgs("第一条"));
    SessionStore.save("s_2", msgs("第二条"));

    failIndex = true;
    SessionStore.rename("s_1", "改名后");
    expect(SessionStore.list().find((s) => s.id === "s_1")?.title).toBe("改名后");

    SessionStore.remove("s_2");
    expect(SessionStore.list().map((s) => s.id)).toEqual(["s_1"]);
    // 旧 KV 索引仍包含 s_2，但读取不会复活已删会话
    expect(kv.get("sessions/index")).toContain("s_2");

    failIndex = false;
    SessionStore.rename("s_1", "恢复后");
    expect(SessionStore.list().find((s) => s.id === "s_1")?.title).toBe("恢复后");
    expect(kv.get("sessions/index")).toContain("恢复后");
    expect(kv.get("sessions/index")).not.toContain("s_2");
  });

  it("删空全部会话且索引写 KV 失败时，不会复活旧 KV 或 legacy 会话", () => {
    let failIndex = false;
    let failDelete = false;
    installKvBridge(
      new Map(),
      (key) => failIndex && key === "index",
      (key) => failDelete && key === "index",
    );
    SessionStore.save("s_only", msgs("唯一会话"));
    // 模拟迁移后遗留在 localStorage 的旧版单会话 key
    localStorage.setItem(LEGACY_KEY, JSON.stringify(msgs("遗留单会话")));

    // 情况 1：kv_set 失败但 kv_delete 可用
    failIndex = true;
    SessionStore.remove("s_only");
    expect(SessionStore.list()).toEqual([]);

    // 情况 2：kv_set 与 kv_delete 同时失败
    failIndex = false;
    SessionStore.save("s_only2", msgs("第二个唯一会话"));
    failIndex = true;
    failDelete = true;
    SessionStore.remove("s_only2");
    expect(SessionStore.list()).toEqual([]);
  });

  it("migrateToKv 不覆盖 KV 中已存在的较新会话体，且保留写失败会话为 local 读取", () => {
    localStorage.setItem(
      INDEX_KEY,
      JSON.stringify([
        { id: "s_exist", title: "旧标题", updatedAt: 10 },
        { id: "s_huge", title: "大对话", updatedAt: 20 },
      ]),
    );
    localStorage.setItem(sessionKey("s_exist"), JSON.stringify(msgs("旧本地内容")));
    localStorage.setItem(sessionKey("s_huge"), JSON.stringify(msgs("超大本地内容")));

    const kv = new Map<string, string>();
    // 模拟 KV 已有较新会话体，但 index 尚未写入
    kv.set(kvKey("s_exist"), JSON.stringify(JSON.stringify(msgs("较新KV内容"))));
    installKvBridge(kv, (key) => key === "s_huge");

    const list = SessionStore.list();
    expect(list.map((s) => s.id)).toEqual(["s_huge", "s_exist"]);
    expect(SessionStore.load("s_exist")).toEqual(msgs("较新KV内容"));
    expect(SessionStore.load("s_huge")).toEqual(msgs("超大本地内容"));
  });

  it("向后兼容：无标记字段的旧 KV 与旧 localStorage 记录仍按 KV 优先读取", () => {
    localStorage.setItem(INDEX_KEY, JSON.stringify([{ id: "s_old", title: "本地旧标题", updatedAt: 100 }]));
    localStorage.setItem(sessionKey("s_old"), JSON.stringify(msgs("本地旧消息")));

    const kv = new Map<string, string>();
    kv.set("sessions/index", JSON.stringify(JSON.stringify([{ id: "s_old", title: "KV标题", updatedAt: 100 }])));
    kv.set(kvKey("s_old"), JSON.stringify(JSON.stringify(msgs("KV消息"))));
    installKvBridge(kv);

    expect(SessionStore.list()[0].title).toBe("KV标题");
    expect(SessionStore.load("s_old")).toEqual(msgs("KV消息"));
  });

  it("scrubSecrets 写 KV 失败镜像 localStorage 时，读回脱敏后的内容而非旧 KV 明文", () => {
    const kv = new Map<string, string>();
    kv.set("sessions/index", JSON.stringify(JSON.stringify([{ id: "s_sec", title: "sec", updatedAt: 1 }])));
    kv.set(
      kvKey("s_sec"),
      JSON.stringify(JSON.stringify([{ role: "user", content: "password=leaked123" }])),
    );
    installKvBridge(kv, (key) => key === "s_sec", (key) => key === "s_sec");

    const res = SessionStore.scrubSecrets();
    expect(res.replaced).toBeGreaterThan(0);
    const loaded = JSON.stringify(SessionStore.load("s_sec"));
    expect(loaded).not.toContain("leaked123");
    expect(loaded).toContain("[REDACTED]");
  });

  it("KV 写失败且 localStorage 也写入失败时，不删除已有 KV 副本", () => {
    let failBody = false;
    const kv = installKvBridge(new Map(), (key) => failBody && key === "s_safe");
    SessionStore.save("s_safe", msgs("保留旧版"));

    failBody = true;
    const setItemSpy = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("QuotaExceededError", "QuotaExceededError");
    });
    const warnSpy = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      SessionStore.save("s_safe", msgs("新内容无法落盘"));
    } finally {
      setItemSpy.mockRestore();
      warnSpy.mockRestore();
    }

    expect(kv.has(kvKey("s_safe"))).toBe(true);
    expect(SessionStore.load("s_safe")).toEqual(msgs("保留旧版"));
  });
});
