import { appendFileSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { hostname } from 'node:os';
import { join } from 'node:path';
import { nfc } from './paths';
import { dataDir } from './settings';

/**
 * BitChord Audio: BitChord Likes, the master list of liked songs, broader than
 * YouTube Music's and working without it. It lives in pCloud
 * (`Biblioteca/.bitchord-library/likes/`), one append-only file per device so
 * the phone and the Mac never overwrite each other:
 *
 *   likes/<device>.jsonl   {"at":…, "op":"like"|"unlike", "key":…, "f"?, "y"?, "t"?, "a"?, "l"?, "s"?, "via"?}
 *   likes/likes.json       the merged list, rewritten by the Mac after each merge (for readers that want one file)
 *
 * The latest operation per song wins. A song's key is its song-links id when
 * it is a Biblioteca file, else `y:<YouTube video id>`, else `k:<title|artist>`;
 * keys of one recording are joined through song-links (`y`, `f`, `also`).
 */
export interface LikeOp {
  at: number;
  op: 'like' | 'unlike';
  key: string;
  f?: string;
  y?: string;
  t?: string;
  a?: string;
  l?: string;
  s?: number;
  /** Where it came from: mac, phone, ytm (seen liked in YouTube Music), import. */
  via?: string;
}

export interface Like {
  key: string;
  at: number;
  f?: string;
  y?: string[];
  t?: string;
  a?: string;
  l?: string;
  s?: number;
  via?: string;
}

export interface SongLink {
  id: string;
  f: string;
  y?: string[];
  also?: string[];
  t?: string;
  a?: string;
  l?: string;
  s?: number;
  gone?: boolean;
}

const deviceName = () => `mac-${hostname().replace(/\.local$/, '').replace(/[^\w-]+/g, '_').toLowerCase()}`;

export const loose = (t?: string, a?: string) =>
  `k:${nfc(`${t ?? ''}|${a ?? ''}`)
    .toLowerCase()
    .replace(/\(.*?\)|\[.*?\]/g, '')
    .replace(/[^\p{L}\p{N}|]+/gu, '')}`;

export class Likes {
  private links: SongLink[] = [];
  private byY = new Map<string, SongLink>();
  private byF = new Map<string, SongLink>();
  private byId = new Map<string, SongLink>();

  constructor(private root: string) {}

  private dir() {
    return join(this.root, '.bitchord-library', 'likes');
  }

  /** song-links.json, to join keys of one recording. */
  setLinks(links: SongLink[]): void {
    this.links = links;
    this.byY.clear();
    this.byF.clear();
    this.byId.clear();
    for (const link of links) {
      this.byId.set(link.id, link);
      this.byF.set(nfc(link.f), link);
      for (const a of link.also ?? []) this.byF.set(nfc(a), link);
      for (const y of link.y ?? []) this.byY.set(y, link);
    }
  }

  linkOf(op: { key?: string; f?: string; y?: string }): SongLink | undefined {
    return (
      (op.key ? this.byId.get(op.key) : undefined) ??
      (op.f ? this.byF.get(nfc(op.f)) : undefined) ??
      (op.y ? this.byY.get(op.y) : undefined) ??
      (op.key?.startsWith('y:') ? this.byY.get(op.key.slice(2)) : undefined)
    );
  }

  /** The key every device agrees on for this song. */
  canonical(op: { key?: string; f?: string; y?: string; t?: string; a?: string }): string {
    const link = this.linkOf(op);
    if (link) return link.id;
    if (op.y) return `y:${op.y}`;
    if (op.key) return op.key;
    return loose(op.t, op.a);
  }

  private readAll(): LikeOp[] {
    const ops: LikeOp[] = [];
    if (!existsSync(this.dir())) return ops;
    for (const name of readdirSync(this.dir())) {
      if (!name.endsWith('.jsonl')) continue;
      for (const line of readFileSync(join(this.dir(), name), 'utf8').split('\n')) {
        if (!line.trim()) continue;
        try {
          ops.push(JSON.parse(line) as LikeOp);
        } catch {
          // A half-written line from a device that was cut off.
        }
      }
    }
    return ops;
  }

  /** The merged list: latest operation per song, likes only, newest first. */
  list(): Like[] {
    const latest = new Map<string, LikeOp & { ys: Set<string> }>();
    for (const op of this.readAll().sort((a, b) => a.at - b.at)) {
      const key = this.canonical(op);
      const prev = latest.get(key);
      const ys = prev?.ys ?? new Set<string>();
      if (op.y) ys.add(op.y);
      latest.set(key, { ...prev, ...op, key, ys, f: op.f ?? prev?.f, t: op.t ?? prev?.t, a: op.a ?? prev?.a, l: op.l ?? prev?.l });
    }
    const out: Like[] = [];
    for (const v of latest.values()) {
      if (v.op !== 'like') continue;
      const link = this.linkOf(v);
      const ys = new Set([...v.ys, ...(link?.y ?? [])]);
      out.push({
        key: v.key,
        at: v.at,
        f: link && !link.gone ? link.f : v.f,
        y: ys.size ? [...ys] : undefined,
        t: v.t ?? link?.t,
        a: v.a ?? link?.a,
        l: v.l ?? link?.l,
        s: v.s ?? link?.s,
        via: v.via,
      });
    }
    return out.sort((a, b) => b.at - a.at);
  }

  /** Whether the list's latest word on this song is "like", "unlike" or nothing. */
  stateOf(op: { key?: string; f?: string; y?: string }): 'like' | 'unlike' | null {
    const key = this.canonical(op);
    let state: 'like' | 'unlike' | null = null;
    let at = 0;
    for (const o of this.readAll()) if (this.canonical(o) === key && o.at >= at) {
      at = o.at;
      state = o.op;
    }
    return state;
  }

  record(ops: Omit<LikeOp, 'at'>[], via = 'mac'): void {
    if (!ops.length) return;
    mkdirSync(this.dir(), { recursive: true });
    const at = Date.now();
    const lines = ops.map((op, i) => JSON.stringify({ via, ...op, at: at + i, key: this.canonical(op) }));
    appendFileSync(join(this.dir(), `${deviceName()}.jsonl`), lines.join('\n') + '\n');
    this.writeMerged();
  }

  private writeMerged() {
    const file = join(this.dir(), 'likes.json');
    const tmp = `${file}.tmp`;
    writeFileSync(tmp, JSON.stringify({ version: 1, updated: Date.now(), about: 'BitChord Likes (merged). Write to likes/<device>.jsonl, not here.', likes: this.list() }));
    renameSync(tmp, file);
  }

  /**
   * One pass against YouTube Music's liked songs ([liked] = their video ids
   * and rows). Returns what YouTube Music should be told: likes to add there
   * (songs liked here that exist on YouTube Music) and to remove.
   *
   * - Liked there, nothing here → like here (via ytm).
   * - Liked there, unliked here after it was last seen there → unlike there.
   * - Seen liked there before, now gone there → unlike here.
   * - Liked here with a YouTube id, never seen there → like there.
   */
  syncYouTube(liked: { y: string; t?: string; a?: string; l?: string; s?: number }[]): { likeThere: string[]; unlikeThere: string[] } {
    const seenFile = join(dataDir(), 'ytm-seen.json');
    let seen: Record<string, number> = {};
    try {
      seen = JSON.parse(readFileSync(seenFile, 'utf8')) as Record<string, number>;
    } catch {
      seen = {};
    }
    const firstSync = !Object.keys(seen).length;
    const ops = this.readAll();
    const latest = new Map<string, LikeOp>();
    for (const op of ops.sort((a, b) => a.at - b.at)) latest.set(this.canonical(op), op);
    const now = Date.now();
    const there = new Set(liked.map((r) => r.y));
    const add: Omit<LikeOp, 'at'>[] = [];
    const unlikeThere: string[] = [];
    for (const row of liked) {
      const key = this.canonical({ y: row.y });
      const mine = latest.get(key);
      if (!mine) add.push({ op: 'like', key, y: row.y, t: row.t, a: row.a, l: row.l, s: row.s, via: 'ytm' });
      else if (mine.op === 'unlike' && mine.at > (seen[row.y] ?? 0) && !firstSync) unlikeThere.push(row.y);
      seen[row.y] = now;
    }
    const likeThere: string[] = [];
    for (const like of this.list()) {
      const ys = like.y ?? [];
      if (!ys.length || ys.some((y) => there.has(y))) continue;
      if (ys.some((y) => seen[y])) {
        // It was liked there and isn't any more: unliked in YouTube Music.
        if (like.at < Math.max(...ys.map((y) => seen[y] ?? 0))) add.push({ op: 'unlike', key: like.key, y: ys[0], via: 'ytm' });
        for (const y of ys) delete seen[y];
      } else likeThere.push(ys[0]!);
    }
    this.record(add, 'ytm');
    writeFileSync(seenFile, JSON.stringify(seen));
    return { likeThere, unlikeThere };
  }

  get songLinks() {
    return this.links;
  }
}
