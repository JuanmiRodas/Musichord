import { createHash } from 'node:crypto';
import { appendFileSync, mkdirSync, readFileSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { atomic, firstCredit, isLivePath, norm, releaseType, titleKeys, versionOf, yearOf, type ArtistDiscography, type YtRelease } from './discography';
import { mainArtist } from './likes';

/**
 * BitChord Audio: the albums of each artist you like (5 or more liked songs), as one list
 * joining your folders in Biblioteca and the artist's releases on YouTube Music.
 *
 * A folder is linked to the release it is (most of its songs on that release's tracklist,
 * and the name or the track count agreeing), so an album page can show the release's
 * tracklist, order and cover, play your files where you have them and YouTube Music where
 * you don't, and an album that is both on pCloud and on YouTube Music is one album, not two.
 * The audit also lists what is off in the folders, without touching them:
 *  - the same song twice in a folder (other rip, or tagged with a member's name);
 *  - a song in a folder whose release doesn't have it (a stray from another album);
 *  - two folders that are the same album.
 * Nothing here is read at start: albums/ and folders/ are read when an album is opened.
 */

/** A Biblioteca file as songs() gives it. */
export interface AlbumFile {
  p: string;
  id: string | null;
  y: string[];
  t: string | null;
  a: string | null;
  aa: string | null;
  l: string | null;
  yr: number | null;
  n: number | null;
  dn: number | null;
  s: number | null;
  k: number | null;
}

export interface AlbumTrack {
  /** Disc and track number on the release (or as tagged, for a folder-only album). */
  d: number;
  n: number;
  t: string;
  /** Its video id on YouTube Music, when the release is there. */
  y: string | null;
  s: number | null;
  /** Your file of it, the best copy, when you have one. */
  f: string | null;
}

export interface AlbumEntry {
  /** YouTube Music album id (MPREb_…), or "dir:<folder>" for an album only on pCloud. */
  id: string;
  artist: string;
  title: string;
  type: string;
  year: number | null;
  thumbnail: string | null;
  /** The Biblioteca folders that are this album (more than one is a duplicate). */
  folders: string[];
  tracks: AlbumTrack[];
}

export interface AuditIssue {
  kind: 'duplicate-song' | 'stray' | 'duplicate-folder';
  artist: string;
  folder: string;
  /** The file kept as the song's copy, and the others. */
  keep?: string;
  files: string[];
  /** For a stray: the folder of the album it belongs to, when known. */
  belongsTo?: string | null;
  note: string;
}

export interface AlbumAlias {
  p: string;
  target: string;
}

const parentOf = (p: string) => p.slice(0, Math.max(0, p.lastIndexOf('/')));
const nameOf = (p: string) => p.slice(p.lastIndexOf('/') + 1);
const fileTitle = (f: AlbumFile) => f.t ?? nameOf(f.p).replace(/\.[^.]+$/, '').replace(/^(\d+-)?\d+\s*[-.]\s*/, '').split(' - ')[0]!;
const keyMemo = new Map<string, Set<string>>();
const keysOf = (title: string, path?: string | null) => {
  const memoKey = path ? `${title}\0${isLivePath(path) ? '1' : '0'}` : title;
  let keys = keyMemo.get(memoKey);
  if (!keys) {
    if (keyMemo.size > 50_000) keyMemo.clear();
    keys = new Set(titleKeys(title, path));
    keyMemo.set(memoKey, keys);
  }
  return keys;
};
const meets = (a: Set<string>, b: Set<string>) => [...a].some((k) => b.has(k));
const near = (a: number | null, b: number | null, slack: number) => !a || !b || Math.abs(a - b) <= slack;

function filenameTrack(name: string): { dn: number | null; n: number | null } {
  const disc = /^(\d)-(\d{1,3})\b/.exec(name);
  if (disc) return { dn: Number(disc[1]), n: Number(disc[2]) };
  const tr = /^(\d{1,3})\s*[-.]\s*/.exec(name);
  return { dn: null, n: tr ? Number(tr[1]) : null };
}

/** The disc a file is on: its tag, else a "2-13 - …" file name. */
const discOf = (f: AlbumFile) => f.dn ?? filenameTrack(nameOf(f.p)).dn ?? 1;

/** Which of two copies of a song to keep: tagged as the folder's artist, real file over alias, then the better rip. */
function better(a: AlbumFile, b: AlbumFile, artistKey: string, realPath?: Map<string, string>): AlbumFile {
  const score = (f: AlbumFile) =>
    (mainArtist(firstCredit(f.a ?? '')) === artistKey ? 10_000 : 0) +
    (realPath && !realPath.has(f.p) ? 50 : 0) +
    (f.k ?? 0) * 2 +
    (f.p.endsWith('.m4a') ? 1 : 0) +
    (f.y.length ? 5 : 0);
  return score(b) > score(a) ? b : a;
}

/** Groups a folder's files into songs: same title (romaji or Japanese, same version) and length within 6 s. */
function songsOf(files: AlbumFile[]): AlbumFile[][] {
  const groups: { keys: Set<string>; s: number | null; files: AlbumFile[] }[] = [];
  for (const f of files) {
    const keys = keysOf(fileTitle(f), f.p);
    const g = groups.find((x) => meets(x.keys, keys) && near(x.s, f.s, 6));
    if (g) {
      g.files.push(f);
      for (const k of keys) g.keys.add(k);
    } else groups.push({ keys, s: f.s, files: [f] });
  }
  return groups.map((g) => g.files);
}

/** How well a folder's songs fit a release: the share of the folder's songs on its tracklist. */
function fit(songs: AlbumFile[][], release: YtRelease): { share: number; on: Map<AlbumFile[], number> } {
  const on = new Map<AlbumFile[], number>();
  const liveRelease = /\b(live|en directo|en vivo|tour|concert|unplugged)\b/i.test(release.title);
  release.tracks.forEach((track, i) => {
    const releasePath = liveRelease ? 'Lives/' : null;
    const keys = keysOf(track.title, releasePath);
    const trackVer = versionOf(track.title, releasePath);
    for (const song of songs) {
      if (on.has(song)) continue;
      const f = song[0]!;
      const sameVer = versionOf(fileTitle(f), f.p) === trackVer;
      if ((sameVer && song.some((x) => x.y.includes(track.videoId))) || (meets(keysOf(fileTitle(f), f.p), keys) && near(f.s, track.durationSec, 4))) {
        on.set(song, i);
        break;
      }
    }
  });
  return { share: songs.length ? on.size / songs.length : 0, on };
}

const sameName = (a: string, b: string) => {
  const x = norm(a.replace(/^(19|20)\d\d\s*-\s*/, ''));
  const y = norm(b);
  return !!x && !!y && (x === y || x.includes(y) || y.includes(x));
};

/**
 * The albums and the audit for one artist. [files] are every Biblioteca file; the artist's
 * are those in a folder named as the artist (so a song tagged with a member's name is still
 * theirs) or tagged with the artist.
 */
export function artistAlbums(
  artist: string,
  files: AlbumFile[],
  disco: ArtistDiscography | null,
  aliases: AlbumAlias[] = [],
): { albums: AlbumEntry[]; issues: AuditIssue[] } {
  const key = mainArtist(firstCredit(artist));
  const artistDirs = new Set<string>();
  const scanDir = (p: string) => {
    const parts = parentOf(p).split('/');
    parts.forEach((seg, i) => {
      if (mainArtist(seg) === key) artistDirs.add(parts.slice(0, i + 1).join('/'));
    });
  };
  for (const f of files) scanDir(f.p);
  for (const a of aliases) scanDir(a.p);
  const inArtistDir = (p: string) => [...artistDirs].some((d) => p.startsWith(`${d}/`));
  const mine = files.filter((f) => inArtistDir(f.p));
  const byFolder = new Map<string, AlbumFile[]>();
  for (const f of mine) byFolder.set(parentOf(f.p), [...(byFolder.get(parentOf(f.p)) ?? []), f]);

  // BitChord Audio: macOS .alias files in album folders (e.g. Walpurgis, Hoshi no Kieta Yoru ni, DAWN)
  // belong to the folder's tracklist; resolve them to their real audio file so albums stay complete
  // and always play from the real copy in Biblioteca.
  const byPath = new Map(files.map((f) => [f.p, f]));
  const realPath = new Map<string, string>();
  for (const a of aliases) {
    if (!inArtistDir(a.p)) continue;
    const src = byPath.get(a.target);
    if (!src) continue;
    const dir = parentOf(a.p);
    const list = byFolder.get(dir) ?? [];
    if (list.some((x) => x.p === a.target || realPath.get(x.p) === a.target)) continue;
    const fn = filenameTrack(nameOf(a.p));
    realPath.set(a.p, a.target);
    list.push({ ...src, p: a.p, l: null, yr: null, dn: fn.dn, n: fn.n ?? src.n });
    byFolder.set(dir, list);
  }
  const actual = (f: AlbumFile) => realPath.get(f.p) ?? f.p;

  const issues: AuditIssue[] = [];
  const folderSongs = new Map<string, AlbumFile[][]>();
  for (const [dir, list] of byFolder) {
    const songs = songsOf(list);
    folderSongs.set(dir, songs);
    for (const song of songs) {
      if (song.length < 2) continue;
      const keep = song.reduce((a, b) => better(a, b, key, realPath));
      issues.push({
        kind: 'duplicate-song',
        artist,
        folder: dir,
        keep: actual(keep),
        files: song.filter((f) => f !== keep).map(actual),
        note: `${song.length} copies of ${fileTitle(keep)}: kept ${nameOf(actual(keep))} (${keep.k ?? '?'} kbps, ${keep.a ?? '?'})`,
      });
    }
  }
  const best = (song: AlbumFile[]) => song.reduce((a, b) => better(a, b, key, realPath));
  // Every file of the artist, wherever it is (a series folder too), one group per song.
  const allSongs = songsOf([...mine, ...files.filter((f) => !inArtistDir(f.p) && mainArtist(firstCredit(f.a ?? f.aa ?? '')) === key)]);

  // BitChord Audio: an artist root folder (e.g. Aimer/) that holds subfolders (Singles/, 2023 - Open α Door/)
  // is a container, not an album folder; stray files sitting directly inside it still join allSongs above.
  const isContainerRoot = (dir: string) =>
    artistDirs.has(dir) && [...byFolder.keys()].some((other) => other.startsWith(`${dir}/`));

  // Each folder → the release it is.
  const releases = disco?.releases ?? [];
  const linked = new Map<string, { release: YtRelease; on: Map<AlbumFile[], number> }>();
  for (const [dir, songs] of folderSongs) {
    if (isContainerRoot(dir)) continue;
    const albumName = mostCommon(byFolder.get(dir)!.map((f) => f.l).filter(Boolean) as string[]) ?? nameOf(dir);
    let pick: { release: YtRelease; on: Map<AlbumFile[], number>; score: number } | null = null;
    for (const release of releases) {
      const { share, on } = fit(songs, release);
      const named = sameName(albumName, release.title) || sameName(nameOf(dir), release.title);
      const sizeAgrees = Math.abs(release.tracks.length - songs.length) <= Math.max(1, songs.length * 0.2);
      // Named alike and most songs on it, or nearly all songs on it and the same size.
      const ok = (named && share >= 0.5) || (share >= 0.8 && sizeAgrees && on.size >= 3);
      if (!ok) continue;
      const score = share + (named ? 1 : 0) + (sizeAgrees ? 0.5 : 0);
      if (!pick || score > pick.score) pick = { release, on, score };
    }
    if (pick) linked.set(dir, pick);
  }

  // Strays: a song of a linked folder that its release doesn't have.
  for (const [dir, { release, on }] of linked) {
    for (const song of folderSongs.get(dir)!) {
      if (on.has(song)) continue;
      const f = best(song);
      const home = [...linked.entries()].find(([d, l]) => d !== dir && fit([song], l.release).share === 1)?.[0] ?? null;
      issues.push({
        kind: 'stray',
        artist,
        folder: dir,
        files: song.map((x) => x.p),
        belongsTo: home,
        note: `${nameOf(f.p)} isn't on ${release.title}${home ? `; it is on ${nameOf(home)}` : ''}`,
      });
    }
  }

  // Albums: one per release (its folders joined), then the folders with no release.
  const albums: AlbumEntry[] = [];
  const foldersOf = new Map<string, string[]>();
  for (const [dir, { release }] of linked) foldersOf.set(release.id, [...(foldersOf.get(release.id) ?? []), dir]);
  for (const [id, dirs] of foldersOf) {
    if (dirs.length > 1) {
      issues.push({
        kind: 'duplicate-folder',
        artist,
        folder: dirs[0]!,
        files: dirs,
        note: `${dirs.length} folders are the same album (${releases.find((r) => r.id === id)!.title}): ${dirs.map(nameOf).join(' · ')}`,
      });
    }
  }
  for (const release of releases) {
    const dirs = foldersOf.get(release.id) ?? [];
    const owned = new Map<number, string>();
    for (const dir of dirs) for (const [song, i] of linked.get(dir)!.on) if (!owned.has(i)) owned.set(i, actual(best(song)));
    // The tracks none of its folders has are still yours when any file of the artist is that song.
    if (owned.size < release.tracks.length) {
      for (const [song, i] of fit(allSongs, release).on) if (!owned.has(i)) owned.set(i, actual(best(song)));
    }
    albums.push({
      id: release.id,
      artist,
      title: release.title,
      type: releaseType(release),
      year: yearOf(release.subtitle),
      thumbnail: release.thumbnail,
      folders: dirs,
      tracks: release.tracks.map((t, i) => ({ d: 1, n: i + 1, t: t.title, y: t.videoId || null, s: t.durationSec, f: owned.get(i) ?? null })),
    });
  }
  // Folders with no release: their own album, one copy per song, in disc and track order.
  const loose = new Map<string, string[]>();
  for (const dir of folderSongs.keys()) {
    if (linked.has(dir) || isContainerRoot(dir)) continue;
    const name = norm(mostCommon(byFolder.get(dir)!.map((f) => f.l).filter(Boolean) as string[]) ?? nameOf(dir).replace(/^(19|20)\d\d\s*-\s*/, ''));
    loose.set(name, [...(loose.get(name) ?? []), dir]);
  }
  for (const dirs of loose.values()) {
    const dir = dirs[0]!;
    const songs = dirs.flatMap((d) => folderSongs.get(d)!);
    if (dirs.length > 1) {
      issues.push({ kind: 'duplicate-folder', artist, folder: dir, files: dirs, note: `${dirs.length} folders have the same album name: ${dirs.map(nameOf).join(' · ')}` });
    }
    const list = byFolder.get(dir)!;
    const title = mostCommon(list.map((f) => f.l).filter(Boolean) as string[]) ?? nameOf(dir).replace(/^(19|20)\d\d\s*-\s*/, '');
    const tracks = songs
      .map((song) => best(song))
      .map((f) => {
        const fn = filenameTrack(nameOf(f.p));
        const d = f.dn ?? fn.dn ?? 1;
        const n = fn.dn !== null ? fn.n! : (f.n ?? fn.n ?? 0);
        return { d, n, t: fileTitle(f), y: f.y[0] ?? null, s: f.s, f: actual(f) };
      })
      .sort((a, b) => a.d - b.d || a.n - b.n || a.t.localeCompare(b.t));
    albums.push({
      id: `dir:${dir}`,
      artist,
      title,
      type: tracks.length >= 7 ? 'album' : tracks.length >= 4 ? 'ep' : 'single',
      year: mostCommon(list.map((f) => (f.yr ? String(f.yr) : '')).filter(Boolean)) ? Number(mostCommon(list.map((f) => (f.yr ? String(f.yr) : '')).filter(Boolean))) : Number(/^((?:19|20)\d\d)/.exec(nameOf(dir))?.[1]) || null,
      thumbnail: null,
      folders: dirs,
      tracks,
    });
  }
  albums.sort((a, b) => (b.year ?? 0) - (a.year ?? 0) || a.title.localeCompare(b.title));
  return { albums, issues };
}

function mostCommon(values: string[]): string | null {
  const counts = new Map<string, number>();
  for (const v of values) counts.set(v, (counts.get(v) ?? 0) + 1);
  return [...counts.entries()].sort((a, b) => b[1] - a[1])[0]?.[0] ?? null;
}

const shard = (s: string, n = 2) => createHash('sha1').update(s).digest('hex').slice(0, n);

/**
 * Writes, under .bitchord-library/releases/:
 *   albums/<2 hex of sha1(album id)>.json     { "<album id>": AlbumEntry }
 *   folders/<2 hex of sha1(folder)>.json      { "<folder>": "<album id>" }
 *   artists/<1 hex of sha1(artist key)>.json  { "<artist key>": { name, albums: [album ids, by year] } }
 *   audit.json                                { updated, issues: AuditIssue[] } (this run's artists replaced)
 */
export function writeAlbums(root: string, runs: { artist: string; albums: AlbumEntry[]; issues: AuditIssue[] }[]): { albums: number; issues: number } {
  const base = join(root, '.bitchord-library', 'releases');
  for (const d of ['albums', 'folders', 'artists']) mkdirSync(join(base, d), { recursive: true });
  const read = <T>(abs: string, empty: T): T => {
    try {
      return JSON.parse(readFileSync(abs, 'utf8')) as T;
    } catch {
      return empty;
    }
  };
  const shards = new Map<string, Record<string, unknown>>();
  const get = (dir: string, name: string) => {
    const abs = join(base, dir, `${name}.json`);
    if (!shards.has(abs)) shards.set(abs, read(abs, {}));
    return shards.get(abs)!;
  };
  let albums = 0;
  for (const run of runs) {
    for (const album of run.albums) {
      get('albums', shard(album.id))[album.id] = album;
      for (const dir of album.folders) get('folders', shard(dir))[dir] = album.id;
      albums++;
    }
    const key = mainArtist(firstCredit(run.artist));
    get('artists', shard(key, 1))[key] = { name: run.artist, albums: run.albums.map((a) => a.id) };
  }
  for (const [abs, obj] of shards) atomic(abs, JSON.stringify(obj));
  const auditFile = join(base, 'audit.json');
  const audit = read<{ updated: number; issues: AuditIssue[] }>(auditFile, { updated: 0, issues: [] });
  const done = new Set(runs.map((r) => r.artist));
  const issues = [...audit.issues.filter((i) => !done.has(i.artist)), ...runs.flatMap((r) => r.issues)];
  atomic(auditFile, JSON.stringify({ updated: Date.now(), issues }, null, 1));
  // BitChord Audio: a readable record, one line per artist mapped, so whoever continues
  // (Juanmi, another assistant) sees exactly how far the mapping got.
  const lines = runs.map((r) => {
    const own = r.albums.filter((a) => a.folders.length).length;
    const yt = r.albums.filter((a) => a.id.startsWith('MPREb_')).length;
    const kinds = ['duplicate-song', 'stray', 'duplicate-folder'].map((k) => r.issues.filter((i) => i.kind === k).length);
    return `- ${new Date().toISOString().slice(0, 16).replace('T', ' ')} · **${r.artist}**: ${r.albums.length} albums (${yt} on YouTube Music, ${own} with your folders); ${kinds[0]} duplicate songs, ${kinds[1]} strays, ${kinds[2]} doubled folders\n`;
  });
  if (lines.length) appendFileSync(join(base, 'progress.md'), lines.join(''));
  return { albums, issues: runs.reduce((n, r) => n + r.issues.length, 0) };
}

/** BitChord Audio: an album as the player asks for it when opened: by album id or by folder. */
export async function albumOf(root: string, idOrFolder: string): Promise<AlbumEntry | null> {
  const base = join(root, '.bitchord-library', 'releases');
  // BitChord Audio: off the main thread: a stuck pCloud mount must not freeze the app.
  const read = async (abs: string) => {
    try {
      return JSON.parse(await readFile(abs, 'utf8')) as Record<string, unknown>;
    } catch {
      return {};
    }
  };
  let id = idOrFolder;
  if (!id.startsWith('MPREb_') && !id.startsWith('dir:')) id = ((await read(join(base, 'folders', `${shard(id)}.json`)))[id] as string | undefined) ?? '';
  if (!id) return null;
  return ((await read(join(base, 'albums', `${shard(id)}.json`)))[id] as AlbumEntry | undefined) ?? null;
}

/** BitChord Audio: every mapped album of [names] (artists/ then albums/ shards), read when the Library view opens. */
export async function albumsOfArtists(root: string, names: string[]): Promise<AlbumEntry[]> {
  const base = join(root, '.bitchord-library', 'releases');
  const cache = new Map<string, Promise<Record<string, unknown>>>();
  const read = (abs: string) => {
    if (!cache.has(abs)) {
      cache.set(
        abs,
        readFile(abs, 'utf8').then(
          (t) => JSON.parse(t) as Record<string, unknown>,
          () => ({}),
        ),
      );
    }
    return cache.get(abs)!;
  };
  const out: AlbumEntry[] = [];
  for (const name of new Set(names.map((n) => mainArtist(firstCredit(n))).filter(Boolean))) {
    const entry = (await read(join(base, 'artists', `${shard(name, 1)}.json`)))[name] as { albums?: string[] } | undefined;
    for (const id of entry?.albums ?? []) {
      const album = (await read(join(base, 'albums', `${shard(id)}.json`)))[id] as AlbumEntry | undefined;
      if (album) out.push(album);
    }
  }
  return out;
}
