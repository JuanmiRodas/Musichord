import { app, ipcMain, shell, type BrowserWindow, type IpcMainInvokeEvent } from 'electron';
import { existsSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { recentLines } from './changeLog';
import { Likes, type LikeOp, type SongLink } from './likes';
import { nameOf, nfc, parentOf } from './paths';
import { Biblioteca } from './service';
import { bibliotecaSettings, dataDir, updateBibliotecaSettings, type BibliotecaSettings } from './settings';
import { folderChoices, importSong, markReviewed, moveSong, notifyPlaced, placeFor, reviewList, type ImportMeta } from './importer';
import { writeFileSync } from 'node:fs';

/**
 * BitChord Audio: the page's access to Biblioteca (preload.ts exposes it as
 * `bitchordDesktop.biblioteca`): the Music collection's folders, the songs
 * and their tags, song-links, BitChord Likes, the watcher's status and log.
 */
let service: Biblioteca | null = null;
let likes: Likes | null = null;
let linksCache: { mtime: number; links: SongLink[] } | null = null;
let foldersCache: { mtime: number; map: Record<string, { type: string; id: string }> } | null = null;

export const biblioteca = () => (service ??= new Biblioteca());

function songLinks(): SongLink[] {
  const file = join(biblioteca().root, '.bitchord-library', 'song-links.json');
  try {
    const mtime = statSync(file).mtimeMs;
    if (linksCache?.mtime !== mtime) {
      const data = JSON.parse(readFileSync(file, 'utf8')) as { songs: SongLink[] };
      linksCache = { mtime, links: data.songs ?? [] };
    }
  } catch {
    linksCache ??= { mtime: 0, links: [] };
  }
  return linksCache.links;
}

function likesStore(): Likes {
  likes ??= new Likes(biblioteca().root);
  likes.setLinks(songLinks());
  return likes;
}

/** catalog/folders.json: folder → series page (`series:<type>/<id>`). */
function seriesFolders(): Record<string, { type: string; id: string }> {
  const file = join(biblioteca().root, '.bitchord-library', 'catalog', 'folders.json');
  try {
    const mtime = statSync(file).mtimeMs;
    if (foldersCache?.mtime !== mtime) {
      const data = JSON.parse(readFileSync(file, 'utf8')) as { folders: Record<string, { type: string; id: string }> };
      foldersCache = { mtime, map: data.folders ?? {} };
    }
  } catch {
    foldersCache ??= { mtime: 0, map: {} };
  }
  return foldersCache.map;
}

/** A folder of the Music collection: its subfolders (with song counts) and its own files. */
function folder(dir: string) {
  const d = nfc(dir);
  const prefix = d ? `${d}/` : '';
  const sub = new Map<string, { songs: number; folders: Set<string> }>();
  const files = [];
  for (const e of biblioteca().index.entries.values()) {
    if (!e.p.startsWith(prefix)) continue;
    const rest = e.p.slice(prefix.length);
    const slash = rest.indexOf('/');
    if (slash < 0) {
      if (e.kind === 'audio' || e.kind === 'alias') {
        const target = e.kind === 'alias' && e.target ? biblioteca().index.entries.get(e.target) : undefined;
        files.push({ p: e.p, name: nameOf(e.p), kind: e.kind, size: e.size, target: e.target ?? null, tags: target?.tags ?? e.tags ?? null });
      }
      continue;
    }
    const name = rest.slice(0, slash);
    const info = sub.get(name) ?? { songs: 0, folders: new Set<string>() };
    if (e.kind === 'audio' || e.kind === 'alias') info.songs++;
    const next = rest.indexOf('/', slash + 1);
    if (next > 0) info.folders.add(rest.slice(slash + 1, next));
    sub.set(name, info);
  }
  const series = seriesFolders();
  return {
    path: d,
    series: series[d] ?? null,
    folders: [...sub].map(([name, info]) => ({
      name,
      p: prefix + name,
      songs: info.songs,
      folders: info.folders.size,
      series: series[prefix + name] ?? null,
    })),
    files,
  };
}

/** Every song, compact, with its song-links id and YouTube ids (for the Library view and own-file playback). */
function songs() {
  const byF = new Map<string, SongLink>();
  for (const link of songLinks()) {
    byF.set(nfc(link.f), link);
    for (const a of link.also ?? []) byF.set(nfc(a), link);
  }
  const out = [];
  const series = seriesFolders();
  const roots = Object.keys(series).sort((a, b) => a.length - b.length);
  const byName = new Map<string, string>();
  for (const dir of roots) {
    const name = nfc(nameOf(dir)).toLowerCase();
    if (!byName.has(name)) byName.set(name, dir);
  }
  const dirSeries = new Map<string, string | null>();
  /** BitChord Audio: the outermost series folder holding [dir] (catalog/folders.json), or null. */
  const seriesDirOf = (dir: string): string | null => {
    const known = dirSeries.get(dir);
    if (known !== undefined) return known;
    const parts = dir.split('/');
    let found: string | null = null;
    for (let i = 1; i <= parts.length && !found; i++) {
      const d = parts.slice(0, i).join('/');
      if (series[d]) found = d;
    }
    dirSeries.set(dir, found);
    return found;
  };
  for (const e of biblioteca().index.entries.values()) {
    if (e.kind !== 'audio') continue;
    const link = byF.get(e.p);
    const t = e.tags ?? {};
    // BitChord Audio: the series a song belongs to (its folder, else its ANIME_SERIES tag), and its
    // section there (Openings, Endings, Películas…): the Library view nests series songs in one block.
    const dir = seriesDirOf(parentOf(e.p)) ?? (t.series ? (byName.get(nfc(t.series).toLowerCase()) ?? null) : null);
    let sr = null;
    if (dir) {
      const inside = e.p.startsWith(`${dir}/`) ? e.p.slice(dir.length + 1).split('/') : [];
      sr = { type: series[dir]!.type, id: series[dir]!.id, name: nameOf(dir), dir, section: inside.length > 1 ? inside[0]! : 'Other' };
    }
    out.push({
      sr,
      p: e.p,
      id: link?.id ?? t.bitchordId ?? null,
      y: link?.y ?? [],
      t: t.title ?? link?.t ?? null,
      a: t.artist ?? link?.a ?? null,
      aa: t.albumArtist ?? null,
      l: t.album ?? link?.l ?? null,
      yr: t.year ?? null,
      n: t.track ?? null,
      dn: t.disc ?? null,
      g: t.genre ?? null,
      s: t.duration ?? link?.s ?? null,
      k: t.kbps ?? null,
      c: t.hasCover ?? null,
    });
  }
  return out;
}

const str = (v: unknown) => (typeof v === 'string' ? v : '');

export function serveBibliotecaIpc(fromPage: (event: IpcMainInvokeEvent) => boolean, window: () => BrowserWindow | null): void {
  const lib = biblioteca();
  const on = <T>(channel: string, handler: (...args: unknown[]) => T) =>
    ipcMain.handle(channel, (event, ...args: unknown[]) => (fromPage(event) ? handler(...args) : null));

  on('biblioteca:status', () => lib.status());
  on('biblioteca:settings', () => bibliotecaSettings());
  on('biblioteca:set-settings', (change) => {
    const next = updateBibliotecaSettings((change ?? {}) as Partial<BibliotecaSettings>);
    applyLoginItem(next);
    biblioteca().reconfigure(next);
    return next;
  });
  on('biblioteca:folder', async (dir) => {
    void biblioteca().tagFolder(nfc(str(dir))).then(() => window()?.webContents.send('biblioteca:event', { type: 'folder', path: nfc(str(dir)) }));
    return folder(str(dir));
  });
  on('biblioteca:songs', () => songs());
  on('biblioteca:changes', (limit) => recentLines(typeof limit === 'number' ? limit : 500));
  on('biblioteca:rescan', (dir) => (str(dir) ? biblioteca().rescan(nfc(str(dir))) : biblioteca().fullScan('manual')));
  on('biblioteca:reveal', (rel) => {
    const e = biblioteca().index.entries.get(nfc(str(rel)));
    if (e) shell.showItemInFolder(biblioteca().index.abs(e));
    else {
      const abs = join(biblioteca().root, ...nfc(str(rel)).split('/'));
      if (existsSync(abs)) void shell.openPath(abs);
    }
    return true;
  });
  on('biblioteca:likes', () => likesStore().list());
  on('biblioteca:like', (ops) => {
    if (!Array.isArray(ops)) return null;
    likesStore().record(ops as Omit<LikeOp, 'at'>[], 'mac');
    return likesStore().list();
  });
  on('biblioteca:sync-youtube', (liked) => (Array.isArray(liked) ? likesStore().syncYouTube(liked as { y: string }[]) : null));
  // Liked songs brought into Biblioteca (importer.ts) and their review.
  on('biblioteca:import', (bytes, kind, meta) => {
    if (!(bytes instanceof Uint8Array) || (kind !== 'wav' && kind !== 'm4a') || !meta || typeof meta !== 'object') return null;
    return importSong(biblioteca(), likesStore, bytes, kind, meta as ImportMeta);
  });
  on('biblioteca:import-since', () => {
    // Automatic downloads only for likes made after the feature first ran.
    const file = join(dataDir(), 'import-since.json');
    try {
      return (JSON.parse(readFileSync(file, 'utf8')) as { since: number }).since;
    } catch {
      const since = Date.now();
      writeFileSync(file, JSON.stringify({ since }));
      return since;
    }
  });
  on('biblioteca:notify-placed', (count) => {
    notifyPlaced(typeof count === 'number' ? count : 0, () => {
      const w = window();
      if (!w || w.isDestroyed()) return;
      w.show();
      w.focus();
      w.webContents.send('biblioteca:event', { type: 'navigate', path: '/review' });
    });
  });
  on('biblioteca:review', () => reviewList());
  on('biblioteca:review-seen', (paths) => markReviewed(Array.isArray(paths) ? (paths as string[]) : null));
  on('biblioteca:move', (rel, folder) => moveSong(biblioteca(), str(rel), str(folder)));
  on('biblioteca:folder-choices', () => folderChoices(biblioteca()));
  on('biblioteca:place-preview', (meta) => placeFor(biblioteca(), meta as ImportMeta));
  on('biblioteca:parent', (rel) => parentOf(nfc(str(rel))));

  lib.onEvent((event) => {
    const w = window();
    if (w && !w.isDestroyed()) w.webContents.send('biblioteca:event', event.type === 'changes' ? { type: 'changes', count: event.lines.length } : event);
  });
}

/** Start at login, hidden in the menu bar (the watcher keeps working). */
export function applyLoginItem(settings = bibliotecaSettings()): void {
  if (process.platform !== 'darwin' || !app.isPackaged) return;
  app.setLoginItemSettings({ openAtLogin: settings.openAtLogin });
}

/** Launched at login: stay in the menu bar instead of opening the window. */
export const openedHidden = () => process.platform === 'darwin' && app.getLoginItemSettings().wasOpenedAtLogin;
