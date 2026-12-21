// node --test server/cloudflare/test/   (el Durable Object, sobre el SQLite de Node)
import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import worker, { LikesHub } from "../src/index.js";

function setup() {
  const db = new DatabaseSync(":memory:");
  const sql = {
    exec(q, ...args) {
      const st = db.prepare(q);
      const rows = st.columns().length ? st.all(...args) : (st.run(...args), []);
      return { toArray: () => rows, one: () => rows[0], [Symbol.iterator]: () => rows[Symbol.iterator]() };
    },
  };
  const storage = {
    sql,
    transactionSync(f) { db.exec("BEGIN"); try { f(); db.exec("COMMIT"); } catch (e) { db.exec("ROLLBACK"); throw e; } },
  };
  const hub = new LikesHub({ storage }, {});
  const env = { BITCHORD_TOKEN: "t", HUB: { idFromName: (n) => n, get: () => hub } };
  return async (method, path, body, token = "t", device = "phone") => {
    const r = await worker.fetch(new Request("https://x" + path, {
      method, body: body === undefined ? undefined : JSON.stringify(body),
      headers: { authorization: "Bearer " + token, "x-bitchord-device": device },
    }), env);
    return { status: r.status, ...(await r.json()) };
  };
}

test("needs the key", async () => {
  const call = setup();
  assert.equal((await call("GET", "/v1/docs/covers", undefined, "no")).status, 401);
});

test("the latest wins, removals travel, a resend changes nothing", async () => {
  const call = setup();
  assert.deepEqual(await call("POST", "/v1/docs/covers", { entries: [{ key: "a", at: 10, value: "1" }, { key: "b", at: 10, value: "2" }] }),
    { status: 200, accepted: 2, rejected: 0, seq: 2 });
  assert.equal((await call("POST", "/v1/docs/covers", { entries: [{ key: "a", at: 10, value: "1" }] })).accepted, 0);
  assert.equal((await call("POST", "/v1/docs/covers", { entries: [{ key: "a", at: 5, value: "old" }] })).accepted, 0);
  assert.equal((await call("POST", "/v1/docs/covers", { entries: [{ key: "a", at: 20, value: null }] })).seq, 3);
  const page = await call("GET", "/v1/docs/covers?since=0");
  assert.deepEqual(page.entries.map((e) => [e.key, e.value]), [["b", "2"], ["a", null]]);
  assert.equal(page.seq, 3);
  assert.deepEqual((await call("GET", "/v1/docs/covers?since=3")).entries, []);
  assert.equal((await call("GET", "/v1/docs/covers?key=b")).entry.value, "2");
  assert.equal((await call("GET", "/v1/docs/covers?key=zz")).entry, null);
});

test("documents are apart, and bad entries don't stop the good ones", async () => {
  const call = setup();
  const r = await call("POST", "/v1/docs/lyrics", { entries: [{ key: "", at: 1, value: "x" }, { key: "k", at: 1, value: 3 }, { key: "ok", at: 1, value: "x" }, { key: "big", at: 1, value: "x".repeat(1_900_000) }] });
  assert.equal(r.accepted, 1);
  assert.equal(r.rejected, 3);
  assert.deepEqual((await call("GET", "/v1/docs/covers?since=0")).entries, []);
  assert.equal((await call("GET", "/v1/docs/Bad_Name")).status, 404);
});

test("pages, by count and by size, reach everything", async () => {
  const call = setup();
  for (let p = 0; p < 3; p++) {
    await call("POST", "/v1/docs/lyrics", { entries: Array.from({ length: 400 }, (_, i) => ({ key: `k${p}-${i}`, at: 1, value: "v" })) });
  }
  await call("POST", "/v1/docs/lyrics", { entries: [1, 2, 3].map((i) => ({ key: "big" + i, at: 1, value: "x".repeat(1_500_000) })) });
  const seen = new Set();
  let since = 0;
  for (let i = 0; i < 20; i++) {
    const r = await call("GET", "/v1/docs/lyrics?since=" + since);
    r.entries.forEach((e) => seen.add(e.key));
    since = r.seq;
    if (!r.more) break;
  }
  assert.equal(seen.size, 1203);
});

test("a clock in the future doesn't win for ever", async () => {
  const call = setup();
  await call("POST", "/v1/docs/covers", { entries: [{ key: "a", at: Date.now() + 1e12, value: "future" }] });
  assert.ok((await call("GET", "/v1/docs/covers?key=a")).entry.at <= Date.now() + 5 * 60_000);
});

test("likes go on as before", async () => {
  const call = setup();
  assert.equal((await call("POST", "/v1/likes", { ops: [{ op: "like", key: "y:1", at: 5 }] })).accepted, 1);
  assert.equal((await call("GET", "/v1/likes?since=0")).ops.length, 1);
});
