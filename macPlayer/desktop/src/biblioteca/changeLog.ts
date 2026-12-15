import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import type { Change, FolderMove } from './diff';
import { dataDir } from './settings';

/**
 * BitChord Audio: the watcher's log. One JSON line per change, in two places:
 * the app's own folder (for the Changes page) and
 * `Biblioteca/.bitchord-library/changes/YYYY-MM.jsonl`, where the phone and
 * Claude can read it.
 */
export interface LogLine {
  at: number;
  /** add, remove, move, modify; folder-move (summary of a run of moves); mapped; note; held. */
  kind: Change['kind'] | 'folder-move' | 'mapped' | 'note' | 'held';
  path?: string;
  from?: string;
  to?: string;
  size?: number;
  files?: number;
  touched?: string[];
  text?: string;
  /** Where it was noticed: the live watcher, the periodic rescan or a manual rescan. */
  by?: 'watch' | 'rescan' | 'manual' | 'sync';
}

const MEMORY = 5000;
let recent: LogLine[] | null = null;
const localFile = () => join(dataDir(), 'changes.jsonl');

export function recentLines(limit = 500): LogLine[] {
  if (!recent) {
    recent = [];
    try {
      if (existsSync(localFile())) {
        const lines = readFileSync(localFile(), 'utf8').trim().split('\n').slice(-MEMORY);
        for (const line of lines) if (line) recent.push(JSON.parse(line) as LogLine);
      }
    } catch {
      recent = [];
    }
  }
  return recent.slice(-limit).reverse();
}

export function logLines(root: string, lines: LogLine[]): void {
  if (!lines.length) return;
  recentLines(0);
  recent!.push(...lines);
  if (recent!.length > MEMORY * 1.2) {
    recent = recent!.slice(-MEMORY);
    writeFileSync(localFile(), recent.map((l) => JSON.stringify(l)).join('\n') + '\n');
  } else {
    appendFileSync(localFile(), lines.map((l) => JSON.stringify(l)).join('\n') + '\n');
  }
  try {
    const month = new Date().toISOString().slice(0, 7);
    const dir = join(root, '.bitchord-library', 'changes');
    mkdirSync(dir, { recursive: true });
    appendFileSync(join(dir, `${month}.jsonl`), lines.map((l) => JSON.stringify(l)).join('\n') + '\n');
  } catch {
    // pCloud Drive away: the local log still has it.
  }
}

export function linesFor(changes: Change[], folders: FolderMove[], by: LogLine['by']): LogLine[] {
  const at = Date.now();
  const out: LogLine[] = folders.map((f) => ({ at, kind: 'folder-move', from: f.from, to: f.to, files: f.files, by }));
  for (const c of changes) {
    if (c.kind === 'move') out.push({ at, kind: 'move', from: c.from, to: c.to, size: c.size, by });
    else out.push({ at, kind: c.kind, path: c.path, size: c.size, by });
  }
  return out;
}
