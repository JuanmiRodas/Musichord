// BitChord Audio: el servidor de sincronización en Cloudflare (Workers + Durable Objects).
//
// La misma API que server/bitchord_server.py, para que la app hable con cualquiera de los dos:
//   GET  /health
//   POST /v1/likes            {"ops":[...]}  -> {"accepted":n,"seq":last}
//   GET  /v1/likes?since=N[&wait=50]        -> {"seq":last,"more":bool,"ops":[...]} o {"reset":true}
//   GET  /v1/state                          -> {"seq":last,"state":[...]}
// Y, solo aquí, los datos pequeños de la app (portadas elegidas, correcciones, letras…): cada
// documento es una lista de claves con su valor (texto; null = quitada), y gana la más reciente:
//   POST /v1/docs/<doc>       {"entries":[{"key","at","value"}]} -> {"accepted":n,"rejected":n,"seq":last}
//   GET  /v1/docs/<doc>?since=N   -> {"seq":n,"more":bool,"entries":[{"key","at","value","device"}]}
//   GET  /v1/docs/<doc>?key=K     -> {"entry":{...}|null}
// Todo vive en un único Durable Object con SQLite: una base de datos, escrituras una a una, sin
// perder ninguna. Con `wait`, la petición espera hasta 50 s a que llegue un cambio.

const VERSION = "cf-2";
const RETAIN_MS = 90 * 24 * 3600 * 1000;
const PAGE = 1000;
const MAX_WAIT_S = 50;
const OPS = new Set(["like", "unlike"]);
const DOC_PATH = /^\/v1\/docs\/([a-z0-9-]{1,40})$/;
const DOC_ENTRIES = 1000;
const DOC_VALUE_BYTES = 1_800_000; // SQLite en un Durable Object: 2 MB por fila.
const DOC_PAGE = 500;
const DOC_PAGE_CHARS = 2_000_000;

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}

function sameSecret(a, b) {
  const x = new TextEncoder().encode(a);
  const y = new TextEncoder().encode(b);
  if (x.length !== y.length) return false;
  let d = 0;
  for (let i = 0; i < x.length; i++) d |= x[i] ^ y[i];
  return d === 0;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health") return json({ ok: true, version: VERSION });
    const token = env.BITCHORD_TOKEN || "";
    const got = request.headers.get("authorization") || "";
    if (!token || !sameSecret(got, "Bearer " + token)) return json({ error: "unauthorized" }, 401);
    const hub = env.HUB.get(env.HUB.idFromName("main"));
    return hub.fetch(request);
  },
};

export class LikesHub {
  constructor(state, env) {
    this.state = state;
    this.sql = state.storage.sql;
    this.waiters = new Set();
    this.sql.exec(`CREATE TABLE IF NOT EXISTS events(
      seq INTEGER PRIMARY KEY AUTOINCREMENT,
      device TEXT NOT NULL, at INTEGER NOT NULL, op TEXT NOT NULL, key TEXT NOT NULL,
      body TEXT NOT NULL, received INTEGER NOT NULL,
      UNIQUE(device, at, key, op))`);
    this.sql.exec(`CREATE TABLE IF NOT EXISTS state(
      key TEXT PRIMARY KEY, at INTEGER NOT NULL, op TEXT NOT NULL, seq INTEGER NOT NULL, body TEXT NOT NULL)`);
    this.sql.exec(`CREATE TABLE IF NOT EXISTS docs(
      doc TEXT NOT NULL, key TEXT NOT NULL, at INTEGER NOT NULL, seq INTEGER NOT NULL,
      device TEXT NOT NULL, value TEXT, PRIMARY KEY(doc, key)) WITHOUT ROWID`);
    this.sql.exec("CREATE INDEX IF NOT EXISTS docs_seq ON docs(doc, seq)");
  }

  last() {
    return this.sql.exec("SELECT COALESCE(MAX(seq), 0) AS s FROM events").one().s;
  }

  clean(op, device) {
    if (!op || typeof op !== "object") return null;
    if (!OPS.has(op.op) || typeof op.key !== "string" || !op.key) return null;
    if (!Number.isInteger(op.at) || op.at <= 0) return null;
    const out = { op: op.op, key: op.key.slice(0, 512), at: op.at, device };
    for (const k of ["y", "f", "t", "a", "l", "via"]) {
      if (typeof op[k] === "string" && op[k]) out[k] = op[k].slice(0, 1024);
    }
    if (Array.isArray(op.ids)) out.ids = op.ids.filter((i) => typeof i === "string" && i).map((i) => i.slice(0, 1024)).slice(0, 64);
    return out;
  }

  add(device, ops) {
    const now = Date.now();
    let accepted = 0;
    this.state.storage.transactionSync(() => {
      for (const raw of ops) {
        const op = this.clean(raw, device);
        if (!op) continue;
        const body = JSON.stringify(op);
        this.sql.exec(
          "INSERT OR IGNORE INTO events(device, at, op, key, body, received) VALUES(?,?,?,?,?,?)",
          device, op.at, op.op, op.key, body, now,
        );
        // A resend of the same operation is ignored.
        if (this.sql.exec("SELECT changes() AS n").one().n === 0) continue;
        accepted++;
        const seq = this.sql.exec("SELECT last_insert_rowid() AS s").one().s;
        // The latest wins; a tie keeps what was there.
        this.sql.exec(
          `INSERT INTO state(key, at, op, seq, body) VALUES(?,?,?,?,?)
           ON CONFLICT(key) DO UPDATE SET at=excluded.at, op=excluded.op, seq=excluded.seq, body=excluded.body
           WHERE excluded.at > state.at`,
          op.key, op.at, op.op, seq, body,
        );
      }
    });
    if (accepted) {
      for (const wake of this.waiters) wake();
      this.waiters.clear();
      this.prune(now);
    }
    return { accepted, seq: this.last() };
  }

  /** Changes older than 90 days go (now and then); every recording's state stays. */
  prune(now) {
    if (Math.random() > 0.02) return;
    this.sql.exec("DELETE FROM events WHERE received < ? AND seq NOT IN (SELECT seq FROM state)", now - RETAIN_MS);
  }

  since(seq) {
    const oldest = this.sql.exec("SELECT MIN(seq) AS s FROM events").one().s;
    const last = this.last();
    if (seq > 0 && oldest !== null && seq < oldest - 1) return { reset: true, seq: last };
    const rows = this.sql.exec("SELECT seq, body FROM events WHERE seq > ? ORDER BY seq LIMIT ?", seq, PAGE).toArray();
    const ops = rows.map((r) => ({ ...JSON.parse(r.body), seq: r.seq }));
    return { seq: rows.length ? rows[rows.length - 1].seq : last, more: rows.length === PAGE, ops };
  }

  docLast(doc) {
    return this.sql.exec("SELECT COALESCE(MAX(seq), 0) AS s FROM docs WHERE doc = ?", doc).one().s;
  }

  docPut(doc, device, entries) {
    // A clock running ahead must not win for ever.
    const latest = Date.now() + 5 * 60_000;
    let accepted = 0;
    let rejected = 0;
    let seq = this.docLast(doc);
    this.state.storage.transactionSync(() => {
      for (const e of entries) {
        const ok = e && typeof e.key === "string" && e.key && e.key.length <= 1024 &&
          Number.isInteger(e.at) && e.at > 0 &&
          (e.value === null || (typeof e.value === "string" && new TextEncoder().encode(e.value).length <= DOC_VALUE_BYTES));
        if (!ok) { rejected++; continue; }
        const at = Math.min(e.at, latest);
        const had = this.sql.exec("SELECT at FROM docs WHERE doc = ? AND key = ?", doc, e.key).toArray()[0];
        if (had && had.at >= at) continue;
        seq++;
        this.sql.exec(
          `INSERT INTO docs(doc, key, at, seq, device, value) VALUES(?,?,?,?,?,?)
           ON CONFLICT(doc, key) DO UPDATE SET at=excluded.at, seq=excluded.seq, device=excluded.device, value=excluded.value`,
          doc, e.key, at, seq, device, e.value,
        );
        accepted++;
      }
    });
    return { accepted, rejected, seq };
  }

  docSince(doc, since) {
    const entries = [];
    let seq = since;
    let chars = 0;
    let more = false;
    for (const r of this.sql.exec("SELECT key, at, seq, device, value FROM docs WHERE doc = ? AND seq > ? ORDER BY seq LIMIT ?", doc, since, DOC_PAGE + 1)) {
      const size = r.value === null ? 0 : r.value.length;
      if (entries.length === DOC_PAGE || (entries.length && chars + size > DOC_PAGE_CHARS)) { more = true; break; }
      chars += size;
      seq = r.seq;
      entries.push({ key: r.key, at: r.at, device: r.device, value: r.value });
    }
    return { seq, more, entries };
  }

  async docs(request, url, doc, device) {
    if (request.method === "POST") {
      let body;
      try { body = await request.json(); } catch { return json({ error: "not json" }, 400); }
      if (!body || !Array.isArray(body.entries)) return json({ error: "entries missing" }, 400);
      if (body.entries.length > DOC_ENTRIES) return json({ error: "too many" }, 413);
      return json(this.docPut(doc, device, body.entries));
    }
    if (request.method === "GET") {
      const key = url.searchParams.get("key");
      if (key !== null) {
        const row = this.sql.exec("SELECT key, at, device, value FROM docs WHERE doc = ? AND key = ?", doc, key).toArray()[0];
        return json({ entry: row || null });
      }
      return json(this.docSince(doc, Math.max(0, parseInt(url.searchParams.get("since") || "0", 10) || 0)));
    }
    return json({ error: "not found" }, 404);
  }

  async fetch(request) {
    const url = new URL(request.url);
    const device = ((request.headers.get("x-bitchord-device") || "unknown").replace(/[^A-Za-z0-9._-]/g, "").slice(0, 64)) || "unknown";
    const doc = DOC_PATH.exec(url.pathname);
    if (doc) return this.docs(request, url, doc[1], device);
    if (url.pathname === "/v1/likes" && request.method === "POST") {
      let body;
      try { body = await request.json(); } catch { return json({ error: "not json" }, 400); }
      if (!body || !Array.isArray(body.ops)) return json({ error: "ops missing" }, 400);
      if (body.ops.length > 5000) return json({ error: "too many" }, 413);
      return json(this.add(device, body.ops));
    }
    if (url.pathname === "/v1/likes" && request.method === "GET") {
      const seq = parseInt(url.searchParams.get("since") || "0", 10) || 0;
      const wait = Math.min(parseInt(url.searchParams.get("wait") || "0", 10) || 0, MAX_WAIT_S);
      if (wait > 0 && this.last() <= seq) {
        await new Promise((resolve) => {
          const done = () => { clearTimeout(timer); this.waiters.delete(done); resolve(); };
          const timer = setTimeout(done, wait * 1000);
          this.waiters.add(done);
        });
      }
      return json(this.since(seq));
    }
    if (url.pathname === "/v1/state" && request.method === "GET") {
      const rows = this.sql.exec("SELECT seq, body FROM state ORDER BY seq").toArray();
      return json({ seq: this.last(), state: rows.map((r) => ({ ...JSON.parse(r.body), seq: r.seq })) });
    }
    return json({ error: "not found" }, 404);
  }
}
