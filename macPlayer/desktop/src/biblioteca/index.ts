import { existsSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { open, readdir, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { aliasTarget } from './alias';
import type { Entry, Tags } from './diff';
import { isHidden, kindOf, nfc, parentOf } from './paths';
import { dataDir } from './settings';

/**
 * BitChord Audio: the app's own listing of Biblioteca (every file with its
 * inode, size, date and, for songs, its tags), kept in userData so the
 * Library and Music collection views open at once and the watcher has
 * something to compare a fresh listing with.
 */
export class LibraryIndex {
  readonly entries = new Map<string, Entry>();
  lastFullScan = 0;
  private saveTimer: NodeJS.Timeout | null = null;

  constructor(public root: string) {}

  private get file() {
    return join(dataDir(), 'index.json');
  }

  load(): void {
    try {
      if (!existsSync(this.file)) return;
      const data = JSON.parse(readFileSync(this.file, 'utf8')) as { root: string; lastFullScan: number; entries: Entry[] };
      if (data.root !== this.root) return;
      this.lastFullScan = data.lastFullScan ?? 0;
      for (const e of data.entries) this.entries.set(e.p, e);
    } catch {
      this.entries.clear();
    }
  }

  save(now = false): void {
    if (this.saveTimer) clearTimeout(this.saveTimer);
    const write = () => {
      this.saveTimer = null;
      const tmp = `${this.file}.tmp`;
      writeFileSync(tmp, JSON.stringify({ root: this.root, lastFullScan: this.lastFullScan, entries: [...this.entries.values()] }));
      renameSync(tmp, this.file);
    };
    if (now) write();
    else this.saveTimer = setTimeout(write, 5000);
  }

  /** Entries at or under [dir] ('' = everything). */
  under(dir: string): Entry[] {
    if (!dir) return [...this.entries.values()];
    const prefix = `${dir}/`;
    return [...this.entries.values()].filter((e) => e.p.startsWith(prefix));
  }

  /** Replaces what the index knew under [dir] with [fresh]; tags carry over where the file is the same. */
  replaceUnder(dir: string, fresh: Entry[], moved: Map<string, string> = new Map()): void {
    const old = new Map(this.under(dir).map((e) => [e.p, e]));
    for (const p of old.keys()) this.entries.delete(p);
    const byOld = new Map([...moved].map(([from, to]) => [to, from]));
    for (const e of fresh) {
      const prior = old.get(e.p) ?? (byOld.has(e.p) ? (old.get(byOld.get(e.p)!) ?? this.entries.get(byOld.get(e.p)!)) : undefined);
      if (prior?.tags && prior.size === e.size) {
        e.tags = prior.tags;
        e.tagsOf = `${e.size}:${e.mtime}`;
      }
      this.entries.set(e.p, e);
    }
    for (const from of moved.keys()) if (!fresh.some((e) => e.p === from)) this.entries.delete(from);
    this.save();
  }

  /** Lists [dir] on disk, all the way down. Throws when the folder can't be read (pCloud Drive away). */
  async scan(dir: string, onProgress?: (files: number) => void): Promise<Entry[]> {
    const out: Entry[] = [];
    const queue: string[] = [dir];
    const absOf = (rawRel: string) => (rawRel ? join(this.root, ...rawRel.split('/')) : this.root);
    // Raw (on-disk) relative path of the starting folder: find it by NFC comparison.
    const rawStart = dir ? await this.rawPathOf(dir) : '';
    if (rawStart === null) throw new Error(`folder not found: ${dir}`);
    queue[0] = rawStart;
    let first = true;
    while (queue.length) {
      const batch = queue.splice(0, 8);
      await Promise.all(
        batch.map(async (rawDir) => {
          let items;
          try {
            items = await readdir(absOf(rawDir), { withFileTypes: true });
          } catch (error) {
            if (first) throw error;
            return;
          }
          for (const item of items) {
            if (isHidden(item.name)) continue;
            const raw = rawDir ? `${rawDir}/${item.name}` : item.name;
            if (item.isDirectory()) {
              queue.push(raw);
              continue;
            }
            if (!item.isFile()) continue;
            try {
              const s = await stat(absOf(raw));
              const p = nfc(raw);
              const e: Entry = { p, raw, ino: s.ino, size: s.size, mtime: Math.round(s.mtimeMs), kind: kindOf(p) };
              const known = this.entries.get(p);
              if (known && known.size === e.size && Math.abs(known.mtime - e.mtime) < 1500) {
                if (known.tags) {
                  e.tags = known.tags;
                  e.tagsOf = known.tagsOf;
                }
                if (known.target !== undefined) e.target = known.target;
              }
              if (e.kind === 'alias' && e.target === undefined) e.target = await this.readAlias(absOf(raw));
              out.push(e);
            } catch {
              // Vanished between listing and stat: the next scan sees it.
            }
          }
          first = false;
          onProgress?.(out.length);
        }),
      );
    }
    return out;
  }

  /** The on-disk spelling of a relative NFC folder path, or null. */
  async rawPathOf(dir: string): Promise<string | null> {
    let raw = '';
    for (const part of dir.split('/')) {
      try {
        const names = await readdir(raw ? join(this.root, ...raw.split('/')) : this.root);
        const hit = names.find((n) => nfc(n) === nfc(part));
        if (!hit) return null;
        raw = raw ? `${raw}/${hit}` : hit;
      } catch {
        return null;
      }
    }
    return raw;
  }

  private async readAlias(abs: string): Promise<string | null> {
    try {
      const handle = await open(abs, 'r');
      try {
        const buffer = Buffer.alloc(4096);
        const { bytesRead } = await handle.read(buffer, 0, 4096, 0);
        return aliasTarget(buffer.subarray(0, bytesRead));
      } finally {
        await handle.close();
      }
    } catch {
      return null;
    }
  }

  abs(e: Entry): string {
    return join(this.root, ...e.raw.split('/'));
  }

  /** Songs whose tags are missing or stale, in folder order. */
  needingTags(limit = 200): Entry[] {
    const out: Entry[] = [];
    for (const e of this.entries.values()) {
      if (e.kind !== 'audio') continue;
      if (e.tagsOf === `${e.size}:${e.mtime}` && e.tags) continue;
      out.push(e);
      if (out.length >= limit) break;
    }
    return out;
  }

  setTags(p: string, tags: Tags): void {
    const e = this.entries.get(p);
    if (!e) return;
    e.tags = tags;
    e.tagsOf = `${e.size}:${e.mtime}`;
    this.save();
  }

  /** Folders that exist, from the files the index knows. */
  folders(): Set<string> {
    const out = new Set<string>();
    for (const e of this.entries.values()) {
      let dir = parentOf(e.p);
      while (dir && !out.has(dir)) {
        out.add(dir);
        dir = parentOf(dir);
      }
    }
    return out;
  }
}
