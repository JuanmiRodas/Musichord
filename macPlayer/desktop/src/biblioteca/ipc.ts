import { app, ipcMain, shell, type BrowserWindow, type IpcMainInvokeEvent } from 'electron';
import { existsSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { recentLines } from './changeLog';
import { mountAlive } from './mount';
import { albumOf, albumsOfArtists, artistAlbums, writeAlbums } from './albums';
import { applyDiscography, cachedDiscography, discographyArtists, releasesOf, type ArtistDiscography } from './discography';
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
/** BitChord Audio: artists with this many liked songs get their whole discography mapped. */
const LIKED_FOR_ALBUMS = 5;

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
  // BitChord Audio: the Finder aliases pointing at each file. A single's song is an opening or
  // an ending when the series' Openings/ or Endings/ holds an alias of it (§4 of the organizer).
  const aliasesOf = new Map<string, string[]>();
  for (const e of biblioteca().index.entries.values()) {
    if (e.kind === 'alias' && e.target) aliasesOf.set(e.target, [...(aliasesOf.get(e.target) ?? []), e.p]);
  }
  const ROLE_SECTIONS = ['Openings', 'Endings', 'Películas'];
  /** "01 - …", "SP01 - …", "2004 - 03 - …" (movies): the number a song has in its section. */
  const slotOf = (name: string): number | null => {
    const m = /^(?:(?:19|20)\d\d - )?(?:SP)?(\d{1,3}) - /.exec(name);
    return m ? Number(m[1]) + (name.startsWith('SP') ? 1000 : 0) : null;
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
      let section = inside.length > 1 ? inside[0]! : 'Other';
      let slot = ROLE_SECTIONS.includes(section) ? slotOf(nameOf(e.p)) : null;
      if (!ROLE_SECTIONS.includes(section)) {
        // The alias in Openings/Endings/Películas says what the song is in the series.
        for (const sec of ROLE_SECTIONS) {
          const alias = (aliasesOf.get(e.p) ?? []).find((a) => a.startsWith(`${dir}/${sec}/`));
          if (alias) {
            section = sec;
            slot = slotOf(nameOf(alias));
            break;
          }
        }
      }
      sr = { type: series[dir]!.type, id: series[dir]!.id, name: nameOf(dir), dir, section, slot };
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

/** BitChord Audio: names of the catalog's series (anime-index / games-index), normalised, for matching. */
let namesCache: { key: string; list: { name: string; type: string; id: string }[] } | null = null;
const spaced = (s: string) =>
  s
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .normalize('NFKC')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .trim();

function seriesNames(): { name: string; type: string; id: string }[] {
  const catalog = join(biblioteca().root, '.bitchord-library', 'catalog');
  const files = [
    ['anime', join(catalog, 'anime-index.json')],
    ['games', join(catalog, 'games-index.json')],
  ] as const;
  const stamp = files.map(([, f]) => (existsSync(f) ? statSync(f).mtimeMs : 0)).join('|') + `|${Object.keys(seriesFolders()).length}`;
  if (namesCache?.key === stamp) return namesCache.list;
  const list: { name: string; type: string; id: string }[] = [];
  const add = (name: unknown, type: string, id: string) => {
    if (typeof name !== 'string') return;
    const n = spaced(name);
    // Very short names ("Air", "K") would match too much.
    if (n.length >= 4 || (/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}]/u.test(n) && n.length >= 2)) list.push({ name: n, type, id });
  };
  for (const [type, file] of files) {
    try {
      const data = JSON.parse(readFileSync(file, 'utf8')) as unknown;
      const entries: unknown[] = Array.isArray(data)
        ? data
        : Object.values(data as Record<string, unknown>).flatMap((v) => (Array.isArray(v) ? v : []));
      for (const e of entries) {
        const o = e as { id?: string; type?: string; names?: Record<string, unknown> | string[]; name?: string; title?: string };
        if (!o?.id) continue;
        const t = o.type ?? type;
        add(o.name, t, o.id);
        add(o.title, t, o.id);
        const names = o.names;
        if (Array.isArray(names)) names.forEach((n) => add(n, t, o.id!));
        else if (names) for (const v of Object.values(names)) (Array.isArray(v) ? v : [v]).forEach((n) => add(n, t, o.id!));
      }
    } catch {
      // No index: only folder names below.
    }
  }
  // The series folders' own names too (Biblioteca/Naruto, Anime/Slayers…).
  for (const [dir, ref] of Object.entries(seriesFolders())) add(nameOf(dir), ref.type, ref.id);
  list.sort((a, b) => b.name.length - a.name.length);
  namesCache = { key: stamp, list };
  return list;
}

const SECTION_OF_VIDEO: Record<string, string> = { openings: 'Openings', endings: 'Endings', movies: 'Películas', singles: 'Singles' };
export function sectionFromText(text: string): string {
  const t = text.toLowerCase();
  if (/\bopening|オープニング/.test(t)) return 'Openings';
  if (/\bending|エンディング/.test(t)) return 'Endings';
  if (/\bmovie|劇場版|\bfilm|the movie|\bpel[ií]culas?\b/.test(t)) return 'Películas';
  if (/character song|キャラクターソング|キャラソン/.test(t)) return 'Character songs';
  if (/soundtrack|\bost\b|サウンドトラック/.test(t)) return 'Soundtracks';
  return 'Other';
}

const ANIME_CONTEXT = /\b(?:best|collection|complete|vocal|theme|megumix|songs?|original\s+sound|inspi['’]|cv\s*[:.])|サウンドトラック|テーマソング|ベスト/i;

/**
 * BitChord Audio: whether a YTM-only liked album whose normalized title contains [hitName]
 * really belongs to that series. Distinctive/multi-word series names (Sailor Moon, Slayers,
 * Cardcaptor Sakura, K-on…) match compilation albums directly; short single-word ASCII names
 * (Noir, Fate, Nana, Glad…) require a section keyword or anime compilation/CV context.
 */
export function shouldMatchSeriesAlbum(hitName: string, album: string, section: string, artist?: string): boolean {
  if (section !== 'Other') return true;
  const hasCjk = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}]/u.test(hitName);
  const isShortSingleWord = !hasCjk && !hitName.includes(' ') && hitName.length <= 5;
  if (!isShortSingleWord) return true;
  return ANIME_CONTEXT.test(`${album} ${artist ?? ''}`);
}

/**
 * BitChord Audio: the series of liked songs that aren't in a series folder (YouTube
 * Music likes, files elsewhere): the catalog's videos/ list by YouTube id, else a
 * series name (any of its names) inside the album's name.
 */
function seriesFor(items: { key: string; y?: string[]; album?: string; artist?: string; own?: boolean }[]) {
  const folders = seriesFolders();
  const dirOf = new Map<string, string>();
  for (const [dir, ref] of Object.entries(folders).sort(([a], [b]) => a.length - b.length)) {
    const k = `${ref.type}/${ref.id}`;
    if (!dirOf.has(k)) dirOf.set(k, dir);
    if (!dirOf.has(ref.id)) dirOf.set(ref.id, dir);
  }
  const catalog = join(biblioteca().root, '.bitchord-library', 'catalog');
  const shards = new Map<string, Record<string, { series?: string; section?: string }>>();
  const video = (id: string) => {
    const shard = id[0]!.toLowerCase();
    if (!shards.has(shard)) {
      try {
        shards.set(shard, JSON.parse(readFileSync(join(catalog, 'videos', `${shard}.json`), 'utf8')) as Record<string, { series?: string; section?: string }>);
      } catch {
        shards.set(shard, {});
      }
    }
    return shards.get(shard)![id];
  };
  const names = seriesNames();
  const out: Record<string, { type: string; id: string; name: string; dir: string; section: string }> = {};
  for (const item of items) {
    for (const y of item.y ?? []) {
      const v = video(y);
      if (!v?.series) continue;
      const dir = dirOf.get(v.series) ?? dirOf.get(v.series.slice(v.series.indexOf('/') + 1));
      if (!dir) continue;
      const ref = folders[dir]!;
      out[item.key] = { type: ref.type, id: ref.id, name: nameOf(dir), dir, section: SECTION_OF_VIDEO[v.section ?? ''] ?? sectionFromText(item.album ?? '') };
      break;
    }
    if (out[item.key] || !item.album || item.own) continue;
    const normAlbum = spaced(item.album);
    const album = ` ${normAlbum} `;
    const hit = names.find((n) => album.includes(` ${n.name} `));
    const dir = hit && (dirOf.get(`${hit.type}/${hit.id}`) ?? dirOf.get(hit.id));
    if (!hit || !dir) continue;
    const section = sectionFromText(item.album);
    if (!shouldMatchSeriesAlbum(hit.name, item.album, section, item.artist)) continue;
    const ref = folders[dir]!;
    out[item.key] = { type: ref.type, id: ref.id, name: nameOf(dir), dir, section };
  }
  return out;
}

const str = (v: unknown) => (typeof v === 'string' ? v : '');

export function serveBibliotecaIpc(fromPage: (event: IpcMainInvokeEvent) => boolean, window: () => BrowserWindow | null): void {
  const lib = biblioteca();
  // BitChord Audio: while pCloud Drive doesn't answer, the page gets nothing from Biblioteca
  // instead of the main thread hanging on a read of it (mount.ts).
  const OFFLINE_OK = new Set(['biblioteca:status', 'biblioteca:settings', 'biblioteca:set-settings']);
  const on = <T>(channel: string, handler: (...args: unknown[]) => T) =>
    ipcMain.handle(channel, (event, ...args: unknown[]) => (fromPage(event) && (mountAlive() || OFFLINE_OK.has(channel)) ? handler(...args) : null));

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
  // YouTube Music releases of each artist (the page reads them; song-links learns their ids).
  on('biblioteca:discography-artists', () => discographyArtists(songLinks(), likesStore().list()));
  // BitChord Audio: asked when a song plays, never at start.
  on('biblioteca:releases-of', (videoId) => releasesOf(biblioteca().root, typeof videoId === 'string' ? videoId : ''));
  const folderAliases = () => {
    const out: { p: string; target: string }[] = [];
    for (const e of biblioteca().index.entries.values()) {
      if (e.kind === 'alias' && e.target) out.push({ p: e.p, target: e.target });
    }
    return out;
  };
  on('biblioteca:discography', (disco) => {
    const result = applyDiscography(biblioteca().root, disco as ArtistDiscography, likesStore().list());
    linksCache = null;
    // BitChord Audio: its albums (folders ↔ releases) and audit, now that its releases are known.
    const d = disco as ArtistDiscography;
    const { albums, issues } = artistAlbums(d.artist, songs(), d, folderAliases());
    writeAlbums(biblioteca().root, [{ artist: d.artist, albums, issues }]);
    return { ...result, albums: albums.length, issues: issues.length };
  });
  // BitChord Audio: every artist with 5 or more liked songs: albums and audit from the releases
  // read so far (an artist not read yet gets its folders as albums).
  on('biblioteca:album-audit', () => {
    const files = songs();
    const aliases = folderAliases();
    const runs = discographyArtists(songLinks(), likesStore().list())
      .filter((a) => a.liked >= LIKED_FOR_ALBUMS || a.doneAt > 0)
      .map((a) => ({ artist: a.name, ...artistAlbums(a.name, files, cachedDiscography(a.name), aliases) }));
    const result = writeAlbums(biblioteca().root, runs);
    return { artists: runs.length, ...result };
  });
  // BitChord Audio: asked when an album is opened, never at start.
  on('biblioteca:artist-albums', (names) => albumsOfArtists(biblioteca().root, Array.isArray(names) ? names.map(String) : []));
  on('biblioteca:album-of', (id) => albumOf(biblioteca().root, nfc(str(id))));
  on('biblioteca:series-for', (items) => seriesFor(Array.isArray(items) ? (items as { key: string; y?: string[]; album?: string; artist?: string; own?: boolean }[]) : []));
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
