import { mountAlive, onMountChange, watchMount } from './mount';
import { existsSync, mkdirSync, renameSync, statSync, watch, writeFileSync, type FSWatcher } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { linesFor, logLines, type LogLine } from './changeLog';
import { diffEntries, folderMoves, looksLikeOutage, type Change, type Entry } from './diff';
import { LibraryIndex } from './index';
import { Mapping } from './mapping';
import { isHidden, nfc, parentOf, relOf, uuid5Id } from './paths';
import { bibliotecaSettings, type BibliotecaSettings } from './settings';
import { fillTags } from './tags';

/**
 * BitChord Audio: the Biblioteca service of the Mac app. It keeps the index,
 * watches the folder (FSEvents on pCloud Drive, plus the pCloud Sync copy in
 * ~/Biblioteca when there is one, plus a full rescan every few minutes for
 * changes made from the web or the phone), logs every change and keeps the
 * mapping in step.
 */
export interface Status {
  root: string;
  available: boolean;
  files: number;
  songs: number;
  watching: boolean;
  syncWatching: boolean;
  scanning: string | null;
  lastFullScan: number;
  lastChange: number;
  pending: number;
  tagsMissing: number;
  held: string | null;
}

type Listener = (event: { type: 'status' } | { type: 'changes'; lines: LogLine[] }) => void;

const SETTLE_MS = 8000;
const SETTLE_MAX_MS = 60_000;

export class Biblioteca {
  index: LibraryIndex;
  private settings: BibliotecaSettings;
  private watcher: FSWatcher | null = null;
  private syncWatcher: FSWatcher | null = null;
  private dirty = new Map<string, LogLine['by']>();
  private settleTimer: NodeJS.Timeout | null = null;
  private firstDirtyAt = 0;
  private rescanTimer: NodeJS.Timeout | null = null;
  private busy: Promise<void> = Promise.resolve();
  private scanning: string | null = null;
  private lastChange = 0;
  private held: { signature: string; text: string } | null = null;
  private listeners = new Set<Listener>();
  private tagging = false;
  private stopped = false;

  constructor() {
    this.settings = bibliotecaSettings();
    this.index = new LibraryIndex(this.settings.root);
    this.index.load();
  }

  onEvent(listener: Listener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private emit(event: Parameters<Listener>[0]) {
    for (const l of this.listeners) l(event);
  }

  get root() {
    return this.settings.root;
  }

  /** BitChord Audio: from the off-thread check (mount.ts): a stat here would hang on a stuck pCloud. */
  available(): boolean {
    return mountAlive();
  }

  status(): Status {
    let songs = 0;
    for (const e of this.index.entries.values()) if (e.kind === 'audio') songs++;
    return {
      root: this.root,
      available: this.available(),
      files: this.index.entries.size,
      songs,
      watching: !!this.watcher,
      syncWatching: !!this.syncWatcher,
      scanning: this.scanning,
      lastFullScan: this.index.lastFullScan,
      lastChange: this.lastChange,
      pending: this.dirty.size,
      tagsMissing: this.index.needingTags(100000).length,
      held: this.held?.text ?? null,
    };
  }

  /** Settings changed: a new root starts over. */
  reconfigure(next: BibliotecaSettings): void {
    const rootChanged = next.root !== this.settings.root || next.syncRoot !== this.settings.syncRoot;
    this.settings = next;
    if (rootChanged) {
      this.stop();
      this.index = new LibraryIndex(next.root);
      this.index.load();
      this.start();
    } else this.scheduleRescans();
  }

  start(): void {
    this.stopped = false;
    // BitChord Audio: nothing touches pCloud Drive until it answers; it starts when it does.
    watchMount(this.root);
    this.unmountListener?.();
    this.unmountListener = onMountChange((up) => {
      if (up && !this.stopped && !this.started) this.startNow();
      else if (up && !this.stopped && !this.watcher) this.watchRoot();
      this.emit({ type: 'status' });
    });
    if (mountAlive()) this.startNow();
  }

  private started = false;
  private unmountListener: (() => void) | null = null;

  private startNow(): void {
    this.started = true;
    this.watchRoot();
    this.scheduleRescans();
    // First run, or a stale index: one full listing.
    const age = Date.now() - this.index.lastFullScan;
    if (!this.index.entries.size || age > this.settings.rescanMinutes * 60_000) void this.fullScan('rescan');
    setTimeout(() => void this.tagLoop(), 30_000);
  }

  stop(): void {
    this.stopped = true;
    this.started = false;
    this.unmountListener?.();
    this.unmountListener = null;
    this.watcher?.close();
    this.syncWatcher?.close();
    this.watcher = this.syncWatcher = null;
    if (this.rescanTimer) clearInterval(this.rescanTimer);
    if (this.settleTimer) clearTimeout(this.settleTimer);
    this.index.save(true);
  }

  private watchRoot() {
    this.watcher?.close();
    this.syncWatcher?.close();
    this.watcher = this.syncWatcher = null;
    const watchOne = (root: string, by: LogLine['by']) => {
      if (!existsSync(root)) return null;
      try {
        const w = watch(root, { recursive: true }, (_type, filename) => {
          if (!filename) return;
          const rel = nfc(String(filename).split('\\').join('/'));
          if (rel.split('/').some(isHidden)) return;
          this.markDirty(parentOf(rel), by);
        });
        w.on('error', () => {
          w.close();
          if (by === 'watch') this.watcher = null;
          else this.syncWatcher = null;
          // pCloud Drive unmounted: try again in a minute.
          setTimeout(() => !this.stopped && mountAlive() && this.watchRoot(), 60_000);
        });
        return w;
      } catch {
        return null;
      }
    };
    this.watcher = watchOne(this.root, 'watch');
    if (this.settings.syncRoot && this.settings.syncRoot !== this.root) this.syncWatcher = watchOne(this.settings.syncRoot, 'sync');
    if (!this.watcher) setTimeout(() => !this.stopped && !this.watcher && mountAlive() && this.watchRoot(), 60_000);
    this.emit({ type: 'status' });
  }

  private scheduleRescans() {
    if (this.rescanTimer) clearInterval(this.rescanTimer);
    this.rescanTimer = setInterval(() => void this.fullScan('rescan'), this.settings.rescanMinutes * 60_000);
  }

  private markDirty(dir: string, by: LogLine['by']) {
    // The deepest folder that exists in the index, so a new subfolder is listed from its parent.
    if (!this.dirty.size) this.firstDirtyAt = Date.now();
    if (!this.dirty.has(dir)) this.dirty.set(dir, by);
    if (this.settleTimer) clearTimeout(this.settleTimer);
    const wait = Math.max(0, Math.min(SETTLE_MS, this.firstDirtyAt + SETTLE_MAX_MS - Date.now()));
    this.settleTimer = setTimeout(() => void this.settle(), wait);
    this.emit({ type: 'status' });
  }

  /** Lists again the folders something happened in (their outermost common folders), then compares. */
  private settle(): Promise<void> {
    // BitChord Audio: pCloud not answering: keep the changes for when it does.
    if (!mountAlive()) {
      this.settleTimer = setTimeout(() => void this.settle(), 30_000);
      return Promise.resolve();
    }
    const dirs = [...this.dirty.entries()];
    this.dirty.clear();
    this.settleTimer = null;
    // A folder renamed is two events in two places: list their common parents once.
    const tops: [string, LogLine['by']][] = [];
    for (const [dir, by] of dirs.sort(([a], [b]) => a.length - b.length)) {
      if (tops.some(([t]) => t === '' || dir === t || dir.startsWith(`${t}/`))) continue;
      tops.push([dir, by]);
    }
    // Two or more places changed at once (a move across folders): list them together so it reads as a move.
    if (tops.length > 1) {
      const common = tops.map(([d]) => d.split('/')).reduce((acc, parts) => {
        let i = 0;
        while (i < acc.length && i < parts.length && acc[i] === parts[i]) i++;
        return acc.slice(0, i);
      });
      // Moves across top-level folders: list each place and compare all together.
      return this.queue(() => this.compare(tops.map(([d]) => d), tops[0]![1], common.join('/')));
    }
    return this.queue(() => this.compare(tops.map(([d]) => d), tops[0]?.[1] ?? 'watch'));
  }

  private queue(job: () => Promise<void>): Promise<void> {
    this.busy = this.busy.then(job, job).catch(() => {});
    return this.busy;
  }

  fullScan(by: LogLine['by'] = 'manual'): Promise<void> {
    if (!mountAlive()) return Promise.resolve();
    return this.queue(() => this.compare([''], by));
  }

  /** Rescans one folder now (Music collection page "Refresh"). */
  rescan(dir: string): Promise<void> {
    return this.queue(() => this.compare([dir], 'manual'));
  }

  private async compare(dirs: string[], by: LogLine['by'], _common?: string): Promise<void> {
    if (!this.available()) {
      this.scanning = null;
      this.emit({ type: 'status' });
      return;
    }
    const full = dirs.includes('');
    const scope = full ? [''] : dirs;
    // A folder that's gone is listed from its nearest parent that still exists.
    const listed: string[] = [];
    for (let dir of scope) {
      while (dir && !existsSync(join(this.root, ...dir.split('/'))) && (await this.index.rawPathOf(dir)) === null) dir = parentOf(dir);
      if (!listed.some((l) => l === '' || dir === l || dir.startsWith(`${l}/`))) listed.push(dir);
    }
    const fresh: Entry[] = [];
    const before: Entry[] = [];
    try {
      for (const dir of listed) {
        this.scanning = dir || 'Biblioteca';
        this.emit({ type: 'status' });
        fresh.push(...(await this.index.scan(dir)));
        before.push(...(dir ? this.index.under(dir) : this.index.under('')));
      }
    } catch {
      this.scanning = null;
      this.emit({ type: 'status' });
      return;
    }
    this.scanning = null;
    const firstRun = full && !this.index.entries.size;
    const changes = firstRun ? [] : diffEntries(before, fresh);
    if (!firstRun && looksLikeOutage(changes, before.length)) {
      const signature = `${listed.join('|')}:${changes.length}`;
      if (this.held?.signature !== signature) {
        this.held = { signature, text: `${changes.filter((c) => c.kind === 'remove').length} files seem gone from ${listed.join(', ') || 'Biblioteca'}; waiting for the next scan to confirm` };
        logLines(this.root, [{ at: Date.now(), kind: 'held', text: this.held.text, by }]);
        this.emit({ type: 'status' });
        return;
      }
    }
    this.held = null;
    const moved = new Map<string, string>();
    for (const c of changes) if (c.kind === 'move') moved.set(c.from, c.to);
    for (const dir of listed) {
      this.index.replaceUnder(
        dir,
        fresh.filter((e) => !dir || e.p.startsWith(`${dir}/`)),
        moved,
      );
    }
    if (full) this.index.lastFullScan = Date.now();
    this.index.save();
    if (changes.length) await this.record(changes, by);
    this.emit({ type: 'status' });
  }

  private async record(changes: Change[], by: LogLine['by']) {
    this.lastChange = Date.now();
    // New songs: their tags now, so song-links gets a title and length.
    const added = changes
      .filter((c): c is Extract<Change, { kind: 'add' }> => c.kind === 'add')
      .map((c) => this.index.entries.get(c.path))
      .filter((e): e is Entry => !!e && e.kind === 'audio');
    if (added.length && added.length <= 300) {
      await fillTags(added, (e) => this.tagSource(e), (e, tags) => this.index.setTags(e.p, tags), () => this.stopped);
    }
    const lines = linesFor(changes, folderMoves(changes), by);
    const meaningful = changes.some((c) => c.kind !== 'modify');
    if (this.settings.autoMap && meaningful) {
      try {
        const result = new Mapping({
          root: this.root,
          webdavHost: this.settings.webdavHost,
          entryOf: (rel) => this.index.entries.get(rel),
          folderExists: (rel) => this.index.under(rel).length > 0,
        }).apply(changes);
        if (result.touched.length || result.notes.length) {
          lines.push({ at: Date.now(), kind: 'mapped', touched: result.touched, text: result.notes.join('; ') || undefined, by });
        }
      } catch (error) {
        lines.push({ at: Date.now(), kind: 'note', text: `mapping not updated: ${String(error)}`, by });
      }
    }
    if (this.settings.writeIds) {
      const job = this.idJob(added);
      if (job) lines.push({ at: Date.now(), kind: 'note', text: job, by });
    }
    logLines(this.root, lines);
    this.emit({ type: 'changes', lines });
  }

  /**
   * New songs without a BITCHORD_ID get the id song-links gave them, written
   * by BitChord Library (its "tags" order: jaudiotagger, ID3 v2.3, the file
   * checked after writing). The order waits in its inbox until that app runs.
   */
  private idJob(added: Entry[]): string | null {
    const items = added
      .filter((e) => !e.tags?.bitchordId && (e.p.endsWith('.m4a') || e.p.endsWith('.mp3') || e.p.endsWith('.flac')))
      .map((e) => ({ path: e.p, custom: { BITCHORD_ID: uuid5Id(e.p) } }));
    if (!items.length) return null;
    const inbox = join(homedir(), 'Music', '.bitchord-live', 'inbox');
    try {
      mkdirSync(inbox, { recursive: true });
      const id = `watcher-ids-${Date.now()}`;
      const file = join(inbox, `${id}.json`);
      writeFileSync(`${file}.tmp`, JSON.stringify({ cmd: 'job', id, dryRun: false, steps: [{ op: 'tags', workers: 2, items }] }));
      renameSync(`${file}.tmp`, file);
      return `BITCHORD_ID for ${items.length} new song(s) sent to BitChord Library (${id})`;
    } catch (error) {
      return `BITCHORD_ID not requested: ${String(error)}`;
    }
  }

  /**
   * Where to read a song's tags: the pCloud Sync copy when it is there and
   * the same size (a local disk), else pCloud Drive itself.
   */
  tagSource(e: Entry): string {
    const sync = this.settings.syncRoot;
    if (sync && sync !== this.root) {
      const local = join(sync, ...e.raw.split('/'));
      try {
        if (statSync(local).size === e.size) return local;
      } catch {
        // Not synced.
      }
    }
    return this.index.abs(e);
  }

  /**
   * Fills missing tags in the background: from the local sync copy at any
   * time, from pCloud Drive (which downloads each file) only from 01:00 to 07:00.
   */
  private async tagLoop(): Promise<void> {
    if (!mountAlive()) {
      setTimeout(() => void this.tagLoop(), 60_000);
      return;
    }
    if (this.stopped || this.tagging) return;
    this.tagging = true;
    try {
      const hour = new Date().getHours();
      const night = hour >= 1 && hour < 7;
      const batch = this.index
        .needingTags(night ? 200 : 2000)
        .filter((e) => night || this.tagSource(e) !== this.index.abs(e))
        .slice(0, 200);
      if (batch.length && this.available()) {
        await fillTags(batch, (e) => this.tagSource(e), (e, tags) => this.index.setTags(e.p, tags), () => this.stopped);
        this.emit({ type: 'status' });
      }
      setTimeout(() => void this.tagLoop(), batch.length ? 2000 : 10 * 60_000);
    } finally {
      this.tagging = false;
    }
  }

  /** Tags of the songs of one folder now (the Music collection page opened it). */
  async tagFolder(dir: string): Promise<void> {
    const prefix = dir ? `${dir}/` : '';
    const missing = this.index
      .needingTags(100000)
      .filter((e) => e.p.startsWith(prefix) && !e.p.slice(prefix.length).includes('/'));
    if (missing.length) await fillTags(missing, (e) => this.tagSource(e), (e, tags) => this.index.setTags(e.p, tags), () => this.stopped);
  }

  relOf(abs: string) {
    return relOf(this.root, abs);
  }
}
