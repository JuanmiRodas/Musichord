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

/** The main artist, for comparing: "Aitana, Fangoria" → "aitana". */
export const mainArtist = (a: string) =>
  nfc(a.split(/\s*(?:,|、|&|＆|\bfeat\.?|\bft\.?|×|\sx\s|\swith\s)\s*/)[0] ?? a)
    .toLowerCase()
    .replace(/\(.*?\)|\[.*?\]/g, '')
    .replace(/[^\p{L}\p{N}]+/gu, '');

/** Whether two credits name the same main artist (unknown on either side: yes). */
export function sameArtist(a?: string | null, b?: string | null): boolean {
  if (!a || !b) return true;
  const x = mainArtist(a);
  const y = mainArtist(b);
  return !x || !y || x === y || x.includes(y) || y.includes(x);
}

/** The artist in a Biblioteca file name "Title - Artist - 2019.m4a" (or "NN - Title - Artist - …"), or null. */
export function artistOfPath(path: string): string | null {
  const base = path.slice(path.lastIndexOf('/') + 1).replace(/\.[^.]+$/, '');
  const parts = base.split(' - ');
  if (/^\d{1,3}$/.test(parts[0] ?? '')) parts.shift();
  return parts.length >= 2 ? (parts[1] ?? null) : null;
}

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

  linkOf(op: { key?: string; f?: string; y?: string; a?: string }): SongLink | undefined {
    // BitChord Audio: a recording is only joined to a song-links record by the same artist.
    // A cover merged into the original's record (SARD UNDERGROUND's My Friend in ZARD's) made
    // un-liking the cover un-like the original, and the original's ids like the cover again.
    const same = (link: SongLink | undefined) => (link && sameArtist(op.a, link.a) ? link : undefined);
    const byAlso = (f: string) => {
      const link = this.byF.get(nfc(f));
      return link && (nfc(link.f) === nfc(f) || sameArtist(artistOfPath(f), link.a)) ? same(link) : undefined;
    };
    return (
      (op.key ? same(this.byId.get(op.key)) : undefined) ??
      (op.f ? byAlso(op.f) : undefined) ??
      (op.y ? same(this.byY.get(op.y)) : undefined) ??
      (op.key?.startsWith('y:') ? same(this.byY.get(op.key.slice(2))) : undefined)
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

  /** Backfills missing artist metadata on historical ops sharing the same YouTube videoId. */
  private withKnownArtists(ops: LikeOp[], extra?: { y: string; a?: string }[]): LikeOp[] {
    const artistByY = new Map<string, string>();
    for (const r of extra ?? []) if (r.y && r.a) artistByY.set(r.y, r.a);
    for (const op of ops) if (op.y && op.a) artistByY.set(op.y, op.a);
    return ops.map((op) => (op.a || !op.y || !artistByY.has(op.y) ? op : { ...op, a: artistByY.get(op.y) }));
  }

  /** The merged list: latest operation per song, likes only, newest first. */
  list(extra?: { y: string; a?: string }[]): Like[] {
    const latest = new Map<string, LikeOp & { ys: Set<string> }>();
    for (const op of this.withKnownArtists(this.readAll(), extra).sort((a, b) => a.at - b.at)) {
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
  stateOf(op: { key?: string; f?: string; y?: string; a?: string }): 'like' | 'unlike' | null {
    const ops = this.withKnownArtists(this.readAll());
    const key = this.canonical(op);
    let state: 'like' | 'unlike' | null = null;
    let at = 0;
    for (const o of ops) if (this.canonical(o) === key && o.at >= at) {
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
    const ops = this.withKnownArtists(this.readAll(), liked).sort((a, b) => a.at - b.at);
    const latest = new Map<string, LikeOp>();
    for (const op of ops) latest.set(this.canonical(op), op);
    const now = Date.now();
    const there = new Set(liked.map((r) => r.y));
    const add: Omit<LikeOp, 'at'>[] = [];
    const unlikeThere: string[] = [];
    for (const row of liked) {
      const key = this.canonical({ y: row.y, t: row.t, a: row.a });
      const mine = latest.get(key);
      if (!mine) {
        add.push({ op: 'like', key, y: row.y, t: row.t, a: row.a, l: row.l, s: row.s, via: 'ytm' });
        seen[row.y] = now;
      } else if (mine.op === 'unlike' && mine.at > (seen[row.y] ?? 0) && !firstSync) {
        // Keep seen[row.y] unchanged so a failed or rate-limited unlike is retried next pass.
        unlikeThere.push(row.y);
      } else {
        seen[row.y] = now;
      }
    }
    // The YouTube ids each song's own like lines named (excluding any id later unliked):
    // song-links' other ids of the recording are never liked in YouTube Music on their own.
    const named = new Map<string, Set<string>>();
    for (const op of ops) {
      if (!op.y) continue;
      const k = this.canonical(op);
      const set = named.get(k) ?? new Set<string>();
      if (op.op === 'like') set.add(op.y);
      else set.delete(op.y);
      named.set(k, set);
    }
    const likeThere: string[] = [];
    for (const like of this.list(liked)) {
      const ys = like.y ?? [];
      const own = [...(named.get(like.key) ?? [])];
      if (!ys.length || ys.some((y) => there.has(y))) continue;
      if (ys.some((y) => seen[y])) {
        // It was liked there and isn't any more: unliked in YouTube Music.
        if (like.at < Math.max(...ys.map((y) => seen[y] ?? 0))) add.push({ op: 'unlike', key: like.key, y: ys[0], a: like.a, via: 'ytm' });
        for (const y of ys) delete seen[y];
      } else if (own[0]) likeThere.push(own[0]);
    }
    for (const y of Object.keys(seen)) if (!there.has(y)) delete seen[y];
    this.record(add, 'ytm');
    writeFileSync(seenFile, JSON.stringify(seen));
    return { likeThere, unlikeThere };
  }

  get songLinks() {
    return this.links;
  }
}
