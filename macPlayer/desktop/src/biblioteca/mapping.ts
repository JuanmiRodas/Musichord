import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import type { Change, Entry } from './diff';
import { nameOf, nfc, parentOf, shardOf, uuid5Id, webdavId } from './paths';

/**
 * BitChord Audio: keeps the mapping in step with what the user did by hand in
 * Biblioteca, so the phone still finds every song (likes, lyrics, history):
 *
 *  - `.bitchord-library/song-links.json`: `f` and `also` follow the file, the
 *    old WebDAV address joins `o`; new songs get an entry; aliases are kept.
 *  - `catalog/moves/<x>.json`: old → new (chains shortened), `catalog/paths/<x>.json`
 *    and `catalog/recs/<x>.json` follow the file, and every catalog page that
 *    names the old path (or folder) is rewritten; `manifest.json` gets their new sha1.
 *  - `00 - Lista completa.m3u` / `00 - Dónde está cada canción.txt` of the folders involved.
 *
 * Nothing is deleted. Each file is backed up before it is written
 * (`.bitchord-library/claude-changes/watcher/<date>/`) and written whole
 * (`.tmp` + rename).
 */
export interface MappingResult {
  touched: string[];
  notes: string[];
}

export interface MappingContext {
  root: string;
  webdavHost: string;
  entryOf: (rel: string) => Entry | undefined;
  /** Whether a folder still holds files (a folder moved as a whole leaves nothing behind). */
  folderExists: (rel: string) => boolean;
}

const LIB = '.bitchord-library';

function jsonEscape(s: string): string {
  return JSON.stringify(s).slice(1, -1);
}

export class Mapping {
  private backups = new Set<string>();
  private touched = new Set<string>();
  private notes: string[] = [];
  private readonly stamp = new Date().toISOString().slice(0, 10);

  constructor(private ctx: MappingContext) {}

  private lib(...parts: string[]) {
    return join(this.ctx.root, LIB, ...parts);
  }

  private backup(abs: string) {
    if (this.backups.has(abs) || !existsSync(abs)) return;
    const rel = abs.slice(this.ctx.root.length + 1).replace(/[\\/]/g, '__');
    const dir = this.lib('claude-changes', 'watcher', this.stamp);
    mkdirSync(dir, { recursive: true });
    const target = join(dir, `${Date.now()}-${rel}`);
    copyFileSync(abs, target);
    this.backups.add(abs);
  }

  private write(abs: string, text: string) {
    this.backup(abs);
    const tmp = `${abs}.tmp`;
    writeFileSync(tmp, text);
    renameSync(tmp, abs);
    this.touched.add(abs);
  }

  private readJson<T>(abs: string): T | null {
    try {
      return JSON.parse(readFileSync(abs, 'utf8')) as T;
    } catch {
      return null;
    }
  }

  apply(changes: Change[]): MappingResult {
    const moves = changes.filter((c): c is Extract<Change, { kind: 'move' }> => c.kind === 'move');
    const adds = changes.filter((c): c is Extract<Change, { kind: 'add' }> => c.kind === 'add');
    const removes = changes.filter((c): c is Extract<Change, { kind: 'remove' }> => c.kind === 'remove');
    if (moves.length || adds.length || removes.length) this.songLinks(moves, adds, removes);
    if (moves.length) {
      this.catalog(moves);
      this.playlists(moves);
    }
    this.manifest();
    return { touched: [...this.touched].map((a) => a.slice(this.ctx.root.length + 1)), notes: this.notes };
  }

  // ── song-links.json ─────────────────────────────────────────────────────────

  private songLinks(
    moves: { from: string; to: string }[],
    adds: { path: string }[],
    removes: { path: string }[],
  ) {
    const file = this.lib('song-links.json');
    type Song = { id: string; f: string; s?: number; k?: number; t?: string; a?: string; l?: string; also?: string[]; y?: string[]; o?: string[]; gone?: boolean };
    const data = this.readJson<{ version: number; updated: number; songs: Song[] }>(file);
    if (!data?.songs) {
      this.notes.push('song-links.json not found: skipped');
      return;
    }
    const moved = new Map(moves.map((m) => [m.from, m.to]));
    const known = new Set<string>();
    let changed = 0;
    for (const song of data.songs) {
      const to = moved.get(nfc(song.f));
      if (to) {
        song.o = [...new Set([...(song.o ?? []), webdavId(this.ctx.webdavHost, song.f)])];
        song.f = to;
        delete song.gone;
        changed++;
      }
      if (song.also?.length) {
        const next = song.also.map((a) => moved.get(nfc(a)) ?? a);
        if (next.some((a, i) => a !== song.also![i])) {
          song.also = next;
          changed++;
        }
      }
      known.add(nfc(song.f));
      for (const a of song.also ?? []) known.add(nfc(a));
    }
    const removed = new Set(removes.map((r) => r.path));
    for (const song of data.songs) {
      if (removed.has(nfc(song.f)) && !song.gone) {
        // Kept, so the phone's likes still resolve; marked so the Mac views hide it.
        song.gone = true;
        changed++;
      }
    }
    for (const add of adds) {
      const e = this.ctx.entryOf(add.path);
      if (!e || known.has(add.path)) continue;
      if (e.kind === 'alias') {
        const owner = e.target ? data.songs.find((s) => nfc(s.f) === e.target) : undefined;
        if (owner) {
          owner.also = [...new Set([...(owner.also ?? []), add.path])];
          changed++;
        }
        continue;
      }
      if (e.kind !== 'audio') continue;
      const t = e.tags ?? {};
      data.songs.push({
        id: t.bitchordId ?? uuid5Id(add.path),
        f: add.path,
        ...(t.duration && { s: t.duration }),
        ...(t.kbps && { k: t.kbps }),
        ...(t.title && { t: t.title }),
        ...(t.artist && { a: t.artist }),
        ...(t.album && { l: t.album }),
      });
      changed++;
    }
    if (!changed) return;
    data.updated = Date.now();
    this.write(file, JSON.stringify(data));
  }

  // ── catalog ────────────────────────────────────────────────────────────────

  private catalog(moves: { from: string; to: string }[]) {
    const dir = this.lib('catalog');
    if (!existsSync(dir)) return;

    // moves/<x>.json: old → new, and earlier entries that pointed at an old path now point at the new one.
    const shards = new Map<string, Record<string, string>>();
    const shard = (x: string) => {
      if (!shards.has(x)) {
        const data = this.readJson<{ schemaVersion: number; moves: Record<string, string> }>(join(dir, 'moves', `${x}.json`));
        shards.set(x, data?.moves ?? {});
      }
      return shards.get(x)!;
    };
    const moved = new Map(moves.map((m) => [m.from, m.to]));
    const dirtyMoves = new Set<string>();
    for (const x of '0123456789abcdef') {
      const map = shard(x);
      for (const [k, v] of Object.entries(map)) {
        if (!moved.has(v)) continue;
        map[k] = moved.get(v)!;
        dirtyMoves.add(x);
      }
    }
    for (const m of moves) {
      shard(shardOf(m.from))[m.from] = m.to;
      dirtyMoves.add(shardOf(m.from));
    }
    mkdirSync(join(dir, 'moves'), { recursive: true });
    for (const x of dirtyMoves) {
      this.write(join(dir, 'moves', `${x}.json`), JSON.stringify({ schemaVersion: 3, moves: shards.get(x) }));
    }

    // paths/<x>.json: the id goes with the file.
    const paths = new Map<string, Record<string, string>>();
    const pathShard = (x: string) => {
      if (!paths.has(x)) paths.set(x, this.readJson<Record<string, string>>(join(dir, 'paths', `${x}.json`)) ?? {});
      return paths.get(x)!;
    };
    const dirtyPaths = new Set<string>();
    for (const m of moves) {
      const from = pathShard(shardOf(m.from));
      const id = from[m.from];
      if (!id) continue;
      delete from[m.from];
      pathShard(shardOf(m.to))[m.to] = id;
      dirtyPaths.add(shardOf(m.from));
      dirtyPaths.add(shardOf(m.to));
    }
    for (const x of dirtyPaths) this.write(join(dir, 'paths', `${x}.json`), JSON.stringify(paths.get(x)));

    // Every other catalog file that names an old path: recs/, pages and their sections.
    // Folder renames rewrite the folder prefix; single moves the full path.
    const replacements: [string, string][] = moves.map((m) => [jsonEscape(m.from), jsonEscape(m.to)]);
    const folders = new Map<string, string>();
    for (const m of moves) {
      if (nameOf(m.from) !== nameOf(m.to)) continue;
      let a = parentOf(m.from);
      let b = parentOf(m.to);
      while (a && b && nameOf(a) === nameOf(b)) {
        a = parentOf(a);
        b = parentOf(b);
      }
      // Only a folder that moved as a whole: one song moved out of a folder leaves the folder where it was.
      if (a && b && a !== b && !this.ctx.folderExists(a)) folders.set(a, b);
    }
    for (const [a, b] of folders) replacements.push([`"${jsonEscape(a)}"`, `"${jsonEscape(b)}"`], [`"${jsonEscape(a)}/`, `"${jsonEscape(b)}/`]);
    const skip = new Set(['moves', 'paths', 'assets', 'names']);
    const walk = (abs: string, top: boolean) => {
      for (const item of readdirSync(abs, { withFileTypes: true })) {
        if (item.name.startsWith('.')) continue;
        const child = join(abs, item.name);
        if (item.isDirectory()) {
          if (!(top && skip.has(item.name))) walk(child, false);
          continue;
        }
        if (!item.name.endsWith('.json') || item.name === 'manifest.json') continue;
        const text = readFileSync(child, 'utf8');
        let next = text;
        for (const [a, b] of replacements) if (next.includes(a)) next = next.split(a).join(b);
        if (next !== text) this.write(child, next);
      }
    };
    walk(dir, true);
    // folders.json keys: "Anime/Air Gear" → series. A renamed series folder keeps its series.
    if (folders.size) {
      const file = join(dir, 'folders.json');
      const data = this.readJson<{ schemaVersion: number; folders: Record<string, unknown> }>(file);
      if (data?.folders) {
        let changed = false;
        for (const [a, b] of folders) {
          if (a in data.folders && !(b in data.folders)) {
            data.folders[b] = data.folders[a];
            delete data.folders[a];
            changed = true;
          }
        }
        if (changed) this.write(file, JSON.stringify(data));
      }
    }
  }

  /** manifest.json: sha1 and size of every catalog file written in this pass. */
  private manifest() {
    const catalog = this.lib('catalog');
    const file = join(catalog, 'manifest.json');
    const mine = [...this.touched].filter((a) => a.startsWith(catalog + '/') && a !== file);
    if (!mine.length) return;
    const data = this.readJson<{ generatedAt: string; files: Record<string, { sha1: string; bytes: number }> }>(file);
    if (!data?.files) return;
    for (const abs of mine) {
      const rel = abs.slice(catalog.length + 1);
      const bytes = readFileSync(abs);
      data.files[rel] = { sha1: createHash('sha1').update(bytes).digest('hex'), bytes: statSync(abs).size };
    }
    data.generatedAt = new Date().toISOString().replace(/\.\d+Z$/, 'Z');
    this.write(file, JSON.stringify(data));
  }

  // ── Folder playlists ────────────────────────────────────────────────────────

  /** `00 - Lista completa.m3u` and `00 - Dónde está cada canción.txt` in the folders a move touched. */
  private playlists(moves: { from: string; to: string }[]) {
    const dirs = new Set<string>();
    for (const m of moves) {
      dirs.add(parentOf(m.from));
      dirs.add(parentOf(m.to));
    }
    const moved = new Map(moves.map((m) => [m.from, m.to]));
    for (const dir of dirs) {
      for (const name of ['00 - Lista completa.m3u', '00 - Dónde está cada canción.txt']) {
        const entry = this.ctx.entryOf(dir ? `${dir}/${name}` : name);
        if (!entry) continue;
        const abs = join(this.ctx.root, ...entry.raw.split('/'));
        const text = readFileSync(abs, 'utf8');
        const lines = text.split('\n').map((line) => {
          let next = line;
          // A whole line that is a path (m3u), or a path inside a line (the txt), relative to the folder.
          for (const [from, to] of moved) {
            const a = relative(dir, from);
            if (!nfc(next).includes(a)) continue;
            const b = relative(dir, to);
            // Playlists keep the bytes pCloud Drive has on disk (NFD).
            const raw = next !== nfc(next);
            next = nfc(next).split(a).join(b);
            if (raw) next = next.normalize('NFD');
          }
          return next;
        });
        const out = lines.join('\n');
        if (out !== text) this.write(abs, out);
      }
    }
  }
}

/** [path] as seen from [dir], with "../" where it is elsewhere. */
function relative(dir: string, path: string): string {
  const a = dir ? dir.split('/') : [];
  const b = path.split('/');
  let i = 0;
  while (i < a.length && i < b.length - 1 && a[i] === b[i]) i++;
  return [...a.slice(i).map(() => '..'), ...b.slice(i)].join('/');
}
