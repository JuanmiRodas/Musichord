import { extOf, nameOf, parentOf, type EntryKind } from './paths';

/** BitChord Audio: one file of Biblioteca as the index knows it. */
export interface Entry {
  /** Path relative to Biblioteca, NFC, '/'-separated: the key everywhere. */
  p: string;
  /** The same path with the bytes it has on disk (pCloud Drive: NFD). */
  raw: string;
  ino: number;
  size: number;
  mtime: number;
  kind: EntryKind;
  /** For a Finder alias: the file it points at (relative to Biblioteca), or null. */
  target?: string | null;
  tags?: Tags;
  /** size:mtime the tags were read at; stale when the file changed. */
  tagsOf?: string;
}

export interface Tags {
  title?: string;
  artist?: string;
  albumArtist?: string;
  album?: string;
  year?: number;
  track?: number;
  disc?: number;
  genre?: string;
  grouping?: string;
  comment?: string;
  duration?: number;
  kbps?: number;
  hasCover?: boolean;
  bitchordId?: string;
  series?: string;
}

export type Change =
  | { kind: 'add'; path: string; size: number }
  | { kind: 'remove'; path: string; size: number }
  | { kind: 'move'; from: string; to: string; size: number }
  | { kind: 'modify'; path: string; size: number; before: number };

/** A run of moves sharing the same old and new folder: a folder rename or a folder moved, for the log. */
export interface FolderMove {
  from: string;
  to: string;
  files: number;
}

const signature = (e: Entry) => `${e.size}|${extOf(e.p)}`;

/**
 * What changed between two listings of the same folders. A file that left
 * one path and appeared at another is a move when it is the same inode, or
 * else the only file of exactly that size and type on both sides (pCloud
 * Drive does not always keep inodes across a rename).
 */
export function diffEntries(before: Iterable<Entry>, after: Iterable<Entry>): Change[] {
  const old = new Map<string, Entry>();
  for (const e of before) old.set(e.p, e);
  const now = new Map<string, Entry>();
  for (const e of after) now.set(e.p, e);

  const changes: Change[] = [];
  const gone: Entry[] = [];
  const fresh: Entry[] = [];
  for (const [p, e] of old) {
    const n = now.get(p);
    if (!n) gone.push(e);
    else if (n.size !== e.size || Math.abs(n.mtime - e.mtime) > 1500) {
      if (e.kind !== 'other') changes.push({ kind: 'modify', path: p, size: n.size, before: e.size });
    }
  }
  for (const [p, e] of now) if (!old.has(p)) fresh.push(e);

  const matched = new Set<Entry>();
  const pairs: [Entry, Entry][] = [];
  // 1. Same inode.
  const byIno = new Map<number, Entry>();
  for (const e of fresh) if (e.ino) byIno.set(e.ino, e);
  for (const g of gone) {
    const n = g.ino ? byIno.get(g.ino) : undefined;
    if (n && !matched.has(n) && n.size === g.size) {
      matched.add(n);
      matched.add(g);
      pairs.push([g, n]);
    }
  }
  // 2. Same size and type, and the only such pair; same file name wins a tie.
  const bySig = new Map<string, Entry[]>();
  for (const e of fresh) if (!matched.has(e)) bySig.set(signature(e), [...(bySig.get(signature(e)) ?? []), e]);
  const goneBySig = new Map<string, Entry[]>();
  for (const g of gone) if (!matched.has(g)) goneBySig.set(signature(g), [...(goneBySig.get(signature(g)) ?? []), g]);
  for (const [sig, olds] of goneBySig) {
    const news = bySig.get(sig);
    if (!news?.length || olds[0]!.size < 1024) continue;
    if (olds.length === 1 && news.length === 1) {
      pairs.push([olds[0]!, news[0]!]);
      matched.add(olds[0]!);
      matched.add(news[0]!);
      continue;
    }
    for (const g of olds) {
      const same = news.filter((n) => !matched.has(n) && nameOf(n.p) === nameOf(g.p));
      if (same.length === 1) {
        pairs.push([g, same[0]!]);
        matched.add(g);
        matched.add(same[0]!);
      }
    }
  }
  for (const [g, n] of pairs) changes.push({ kind: 'move', from: g.p, to: n.p, size: n.size });
  for (const g of gone) if (!matched.has(g)) changes.push({ kind: 'remove', path: g.p, size: g.size });
  for (const n of fresh) if (!matched.has(n)) changes.push({ kind: 'add', path: n.p, size: n.size });
  return changes;
}

/** Moves grouped by folder: "Bleach/Singles/A" → "Bleach/Singles/B" (12 files). Only runs of 2 or more. */
export function folderMoves(changes: Change[]): FolderMove[] {
  const runs = new Map<string, FolderMove>();
  for (const c of changes) {
    if (c.kind !== 'move' || nameOf(c.from) !== nameOf(c.to)) continue;
    let from = parentOf(c.from);
    let to = parentOf(c.to);
    if (from === to) continue;
    // The innermost folders that differ: "A/x/y" → "B/x/y" is "A" → "B".
    while (from && to && nameOf(from) === nameOf(to)) {
      from = parentOf(from);
      to = parentOf(to);
    }
    const key = `${from}\n${to}`;
    const run = runs.get(key) ?? { from, to, files: 0 };
    run.files++;
    runs.set(key, run);
  }
  return [...runs.values()].filter((r) => r.files >= 2);
}

/**
 * A listing that lost most of what it had and gained almost nothing is a
 * pCloud Drive that went away (unmounted, signed out, offline), not the user
 * deleting their collection: such a result is held until a second scan agrees.
 */
export function looksLikeOutage(changes: Change[], scopeSize: number): boolean {
  const removed = changes.filter((c) => c.kind === 'remove').length;
  const added = changes.filter((c) => c.kind === 'add').length;
  return removed >= 50 && removed > scopeSize * 0.3 && added < removed / 10;
}
