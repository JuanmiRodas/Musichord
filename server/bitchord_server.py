#!/usr/bin/env python3
"""
BitChord Audio: el servidor de sincronización (Oracle Cloud, Always Free).

Fase 1 — Me gusta. Una sola base de datos de Me gusta para el móvil y el Mac:

- Cada dispositivo envía lo que hizo (POST /v1/likes): un Me gusta o un Me gusta quitado,
  con la hora a la que se hizo (`at`, ms), la clave de la grabación (`key`), todos sus ids
  (`ids`), su canción de YouTube Music (`y`) o su archivo de Biblioteca (`f`) y de dónde
  vino (`via`). Una base de datos admite escrituras a la vez sin perder ninguna, que es lo que
  un archivo compartido en pCloud no podía.
- Cada dispositivo pide lo nuevo desde la última vez (GET /v1/likes?since=N). Con `wait`, la
  petición espera hasta 50 s a que llegue algo: el aviso es inmediato sin preguntar cada poco.
- De cada grabación vale la última operación (GET /v1/state): quien vuelve tras mucho tiempo
  sin conectarse (más de [RETAIN_DAYS] días) lee el estado en vez de los cambios.

Solo la biblioteca estándar de Python: nada que instalar en una máquina pequeña.
"""
from __future__ import annotations

import hmac
import json
import os
import sqlite3
import ssl
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

VERSION = "1"
DATA_DIR = os.environ.get("BITCHORD_DATA", "/var/lib/bitchord")
CONF_DIR = os.environ.get("BITCHORD_CONF", "/etc/bitchord")
PORT = int(os.environ.get("BITCHORD_PORT", "8443"))
RETAIN_DAYS = 90
MAX_BODY = 4 * 1024 * 1024
MAX_WAIT_S = 50
PAGE = 1000
OPS = {"like", "unlike"}

started = time.time()
changed = threading.Condition()


def log(msg: str) -> None:
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)


def db() -> sqlite3.Connection:
    c = sqlite3.connect(os.path.join(DATA_DIR, "bitchord.db"), timeout=30, isolation_level=None)
    c.execute("PRAGMA journal_mode=WAL")
    c.execute("PRAGMA synchronous=NORMAL")
    c.row_factory = sqlite3.Row
    return c


def init_db() -> None:
    os.makedirs(DATA_DIR, exist_ok=True)
    c = db()
    c.executescript(
        """
        CREATE TABLE IF NOT EXISTS events(
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            device TEXT NOT NULL,
            at INTEGER NOT NULL,
            op TEXT NOT NULL,
            key TEXT NOT NULL,
            body TEXT NOT NULL,
            received INTEGER NOT NULL,
            UNIQUE(device, at, key, op)
        );
        CREATE INDEX IF NOT EXISTS events_received ON events(received);
        -- The latest operation of each recording, by its key.
        CREATE TABLE IF NOT EXISTS state(
            key TEXT PRIMARY KEY,
            at INTEGER NOT NULL,
            op TEXT NOT NULL,
            seq INTEGER NOT NULL,
            body TEXT NOT NULL
        );
        """
    )
    c.close()


def token() -> str:
    with open(os.path.join(CONF_DIR, "token"), encoding="utf-8") as f:
        return f.read().strip()


def clean(op: dict, device: str) -> dict | None:
    """One operation as sent, checked; None when it can't be used."""
    if not isinstance(op, dict):
        return None
    kind = op.get("op")
    key = op.get("key")
    at = op.get("at")
    if kind not in OPS or not isinstance(key, str) or not key or not isinstance(at, int) or at <= 0:
        return None
    out = {"op": kind, "key": key[:512], "at": at, "device": device}
    for k in ("y", "f", "t", "a", "l", "via"):
        v = op.get(k)
        if isinstance(v, str) and v:
            out[k] = v[:1024]
    ids = op.get("ids")
    if isinstance(ids, list):
        out["ids"] = [i[:1024] for i in ids if isinstance(i, str) and i][:64]
    return out


def add(device: str, ops: list) -> tuple[int, int]:
    """Stored (a resend of the same operation is ignored); returns (accepted, last seq)."""
    now = int(time.time() * 1000)
    accepted = 0
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        for raw in ops:
            op = clean(raw, device)
            if op is None:
                continue
            body = json.dumps(op, ensure_ascii=False, separators=(",", ":"))
            cur = c.execute(
                "INSERT OR IGNORE INTO events(device, at, op, key, body, received) VALUES(?,?,?,?,?,?)",
                (device, op["at"], op["op"], op["key"], body, now),
            )
            if cur.rowcount == 0:
                continue
            accepted += 1
            seq = cur.lastrowid
            # The latest wins; a tie keeps what was there.
            c.execute(
                """INSERT INTO state(key, at, op, seq, body) VALUES(?,?,?,?,?)
                   ON CONFLICT(key) DO UPDATE SET at=excluded.at, op=excluded.op, seq=excluded.seq, body=excluded.body
                   WHERE excluded.at > state.at""",
                (op["key"], op["at"], op["op"], seq, body),
            )
        last = c.execute("SELECT COALESCE(MAX(seq), 0) FROM events").fetchone()[0]
        c.execute("COMMIT")
    except Exception:
        c.execute("ROLLBACK")
        raise
    finally:
        c.close()
    if accepted:
        with changed:
            changed.notify_all()
    return accepted, last


def since(seq: int) -> dict:
    c = db()
    try:
        oldest = c.execute("SELECT MIN(seq) FROM events").fetchone()[0]
        last = c.execute("SELECT COALESCE(MAX(seq), 0) FROM events").fetchone()[0]
        # Older than what is kept: the client reads /v1/state instead.
        if seq > 0 and oldest is not None and seq < oldest - 1:
            return {"reset": True, "seq": last}
        rows = c.execute("SELECT seq, body FROM events WHERE seq > ? ORDER BY seq LIMIT ?", (seq, PAGE)).fetchall()
        ops = [dict(json.loads(r["body"]), seq=r["seq"]) for r in rows]
        return {"seq": rows[-1]["seq"] if rows else last, "more": len(rows) == PAGE, "ops": ops}
    finally:
        c.close()


def last_seq() -> int:
    c = db()
    try:
        return c.execute("SELECT COALESCE(MAX(seq), 0) FROM events").fetchone()[0]
    finally:
        c.close()


def state() -> dict:
    c = db()
    try:
        rows = c.execute("SELECT seq, body FROM state ORDER BY seq").fetchall()
        last = c.execute("SELECT COALESCE(MAX(seq), 0) FROM events").fetchone()[0]
        return {"seq": last, "state": [dict(json.loads(r["body"]), seq=r["seq"]) for r in rows]}
    finally:
        c.close()


def prune_loop() -> None:
    """Changes older than RETAIN_DAYS go; the state of every recording stays."""
    while True:
        try:
            cutoff = int((time.time() - RETAIN_DAYS * 86400) * 1000)
            c = db()
            n = c.execute("DELETE FROM events WHERE received < ? AND seq NOT IN (SELECT seq FROM state)", (cutoff,)).rowcount
            c.close()
            if n:
                log(f"prune: {n} changes older than {RETAIN_DAYS} days removed")
        except Exception as e:  # noqa: BLE001
            log(f"prune: {e}")
        time.sleep(86400)


class Handler(BaseHTTPRequestHandler):
    server_version = "BitChord/" + VERSION
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # quieter than the default
        pass

    def send(self, code: int, obj: dict) -> None:
        data = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def authorized(self) -> bool:
        got = self.headers.get("Authorization", "")
        want = "Bearer " + token()
        if hmac.compare_digest(got.encode(), want.encode()):
            return True
        self.send(401, {"error": "unauthorized"})
        return False

    def device(self) -> str:
        d = (self.headers.get("X-BitChord-Device") or "unknown").strip()
        return "".join(ch for ch in d if ch.isalnum() or ch in "-_.")[:64] or "unknown"

    def do_GET(self):  # noqa: N802
        url = urlparse(self.path)
        if url.path == "/health":
            return self.send(200, {"ok": True, "version": VERSION, "uptime": int(time.time() - started)})
        if not self.authorized():
            return None
        q = parse_qs(url.query)
        if url.path == "/v1/likes":
            seq = int((q.get("since") or ["0"])[0] or 0)
            wait = min(int((q.get("wait") or ["0"])[0] or 0), MAX_WAIT_S)
            if wait > 0 and last_seq() <= seq:
                deadline = time.time() + wait
                with changed:
                    while last_seq() <= seq and time.time() < deadline:
                        changed.wait(timeout=max(0.0, deadline - time.time()))
            return self.send(200, since(seq))
        if url.path == "/v1/state":
            return self.send(200, state())
        return self.send(404, {"error": "not found"})

    def do_POST(self):  # noqa: N802
        if not self.authorized():
            return None
        url = urlparse(self.path)
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0 or length > MAX_BODY:
            return self.send(413, {"error": "body size"})
        try:
            body = json.loads(self.rfile.read(length))
        except ValueError:
            return self.send(400, {"error": "not json"})
        if url.path == "/v1/likes":
            ops = body.get("ops") if isinstance(body, dict) else None
            if not isinstance(ops, list):
                return self.send(400, {"error": "ops missing"})
            device = self.device()
            accepted, last = add(device, ops)
            if accepted:
                log(f"likes: {accepted} of {len(ops)} changes from {device}")
            return self.send(200, {"accepted": accepted, "seq": last})
        return self.send(404, {"error": "not found"})


def main() -> None:
    init_db()
    token()  # fails early without one
    threading.Thread(target=prune_loop, daemon=True).start()
    httpd = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    httpd.daemon_threads = True
    cert = os.path.join(CONF_DIR, "cert.pem")
    key = os.path.join(CONF_DIR, "key.pem")
    if os.path.exists(cert) and "--no-tls" not in sys.argv:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(cert, key)
        # The handshake happens in each request's thread, not in the one accepting.
        httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True, do_handshake_on_connect=False)
    log(f"BitChord server {VERSION} on :{PORT}")
    httpd.serve_forever()


if __name__ == "__main__":
    main()
