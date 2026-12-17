import { Notification } from 'electron';
import { execFile } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, unlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { logLines } from './changeLog';
import type { Likes } from './likes';
import { nfc, nfd, uuid5Id } from './paths';
import type { Biblioteca } from './service';
import { dataDir } from './settings';

const run = promisify(execFile);

/**
 * BitChord Audio: a liked song that isn't in Biblioteca, brought in. The page
 * fetches the audio (YouTube Music's best, or an addon's file); here it
 * becomes an .m4a (AAC 256 kbps with macOS's own encoder, afconvert, as
 * `aac_at`), gets its tags and cover, and is placed:
 *
 *   1. the folder of a credited artist that already has one (Aitana before C. Tangana),
 *   2. the series the catalog knows the song from (`catalog/videos/`), in `Other/`,
 *   3. a new folder for the main artist.
 *
 * The file name follows the artist folders' convention, `Title - Artist - YYYY.m4a`
 * (series: `Other/` convention, the same). song-links gets the song with its
 * YouTube id, BitChord Likes points at the file, the log says where it went,
 * and the song waits in "Review new songs" until the user has seen it.
 */
export interface ImportMeta {
  videoId: string;
  title: string;
  artists: string[];
  album: string | null;
  year: number | null;
  durationSec: number | null;
  cover: string | null;
  likeKey: string | null;
}

export interface ReviewItem {
  at: number;
  path: string;
  title: string;
  artist: string;
  reason: string;
  videoId: string;
  seen: boolean;
}

const unsafe = /[/:*?"<>|\\]/g;
const clean = (s: string) => s.replace(unsafe, '_').replace(/\s+/g, ' ').trim();
/** "Aimer", "Aimer (エメ)", "AIMER" are one artist; "C. Tangana" = "C Tangana". */
const artistKey = (s: string) =>
  nfc(s)
    .replace(/\s*\(.*?\)\s*/g, '')
    .toLowerCase()
    .normalize('NFKD')
    .replace(/[̀-ͯ]/g, '')
    .replace(/[^\p{L}\p{N}]+/gu, '');

const reviewFile = () => join(dataDir(), 'review.json');
export function reviewList(): ReviewItem[] {
  try {
    return JSON.parse(readFileSync(reviewFile(), 'utf8')) as ReviewItem[];
  } catch {
    return [];
  }
}
function saveReview(list: ReviewItem[]) {
  writeFileSync(`${reviewFile()}.tmp`, JSON.stringify(list.slice(-500)));
  renameSync(`${reviewFile()}.tmp`, reviewFile());
}
export function markReviewed(paths: string[] | null): ReviewItem[] {
  const list = reviewList().map((r) => (paths === null || paths.includes(r.path) ? { ...r, seen: true } : r));
  saveReview(list);
  return list;
}

const STRUCTURAL_DIRS = new Set([
  'albumes',
  'albums',
  'singles',
  'lives',
  'directos',
  'remixes',
  'recopilatories',
  'recopilatorios',
  'bandas sonoras',
  'soundtracks',
  'character songs',
  'fandubs',
  'other',
  'openings',
  'endings',
  'peliculas',
  'colaboraciones',
  'demos',
  'instrumentales',
  'karaoke',
  'videos',
  'discografia',
]);

const stripAccentsLower = (s: string) =>
  nfc(s)
    .toLowerCase()
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '');

const isStructuralOrAlbum = (seg: string) => STRUCTURAL_DIRS.has(stripAccentsLower(seg)) || /^(?:19|20)\d\d\s*-/.test(seg);

/** Artist folders: top-level folders, `Otros artistas/<category>/<artist>`, `City pop/<artist>`, and `Yuki Kajiura/` sub-artists. */
export function artistFolders(lib: Biblioteca): Map<string, string> {
  const out = new Map<string, string>();
  const top = new Set<string>();
  const nested = new Set<string>();
  for (const p of lib.index.entries.keys()) {
    const parts = p.split('/');
    if (parts.length > 1) top.add(parts[0]!);
    if (parts[0] === 'Otros artistas' && parts.length > 3) nested.add(`${parts[0]}/${parts[1]}/${parts[2]}`);
    if (parts[0] === 'City pop' && parts.length > 2 && !isStructuralOrAlbum(parts[1]!)) nested.add(`${parts[0]}/${parts[1]}`);
    if (parts[0] === 'Yuki Kajiura' && parts.length > 2 && !isStructuralOrAlbum(parts[1]!)) {
      nested.add(`${parts[0]}/${parts[1]}`);
      if (parts[1] === 'FictionJunction' && parts.length > 3 && !isStructuralOrAlbum(parts[2]!)) {
        nested.add(`${parts[0]}/${parts[1]}/${parts[2]}`);
      }
    }
  }
  for (const name of top) {
    if (!STRUCTURAL_DIRS.has(stripAccentsLower(name)) && name !== 'Otros artistas' && name !== 'City pop' && name !== 'Gemini outputs') {
      out.set(artistKey(name), name);
    }
  }
  // Sub-artists (e.g. FictionJunction YUUKA, Kalafina, See-Saw, Anri) take precedence over top-level leftovers.
  for (const rel of nested) {
    const name = rel.slice(rel.lastIndexOf('/') + 1);
    const key = artistKey(name);
    if (key) out.set(key, rel);
  }
  // Reversed two-word Latin names ("Suga Shikao" <-> "Shikao Suga") resolve when unambiguous.
  for (const [, rel] of [...out.entries()]) {
    const cleanName = nfc(rel.slice(rel.lastIndexOf('/') + 1)).replace(/\s*\(.*?\)\s*/g, ' ').replace(/\s+/g, ' ').trim();
    if (/^[A-Za-zÀ-ÿ'-]+\s+[A-Za-zÀ-ÿ'-]+$/.test(cleanName)) {
      const [w1, w2] = cleanName.split(/\s+/);
      const rev = artistKey(`${w2} ${w1}`);
      if (rev && !out.has(rev)) out.set(rev, rel);
    }
  }
  return out;
}

/** The series folder the catalog knows this YouTube song from, or null. */
function seriesFolderOf(lib: Biblioteca, videoId: string, album?: string | null): string | null {
  const catalog = join(lib.root, '.bitchord-library', 'catalog');
  try {
    const folders = JSON.parse(readFileSync(join(catalog, 'folders.json'), 'utf8')) as { folders: Record<string, { type: string; id: string }> };
    const entries = Object.entries(folders.folders ?? folders);
    try {
      const videos = JSON.parse(readFileSync(join(catalog, 'videos', `${videoId[0]!.toLowerCase()}.json`), 'utf8')) as Record<string, { series?: string }>;
      const series = videos[videoId]?.series;
      if (series) {
        const id = series.includes('/') ? series.slice(series.indexOf('/') + 1) : series;
        const hit = entries.find(([, v]) => v.id === id);
        if (hit) return hit[0];
      }
    } catch {
      // No video shard hit: check album name against distinctive series folders below.
    }
    if (album) {
      const normAlb = ` ${stripAccentsLower(album).replace(/[^\p{L}\p{N}]+/gu, ' ').trim()} `;
      const candidates = entries
        .map(([dir]) => ({ dir, name: stripAccentsLower(dir.slice(dir.lastIndexOf('/') + 1)).replace(/[^\p{L}\p{N}]+/gu, ' ').trim() }))
        .filter((c) => c.name.length >= 6 || c.name.includes(' '))
        .sort((a, b) => b.name.length - a.name.length);
      const hit = candidates.find((c) => normAlb.includes(` ${c.name} `));
      if (hit) return hit.dir;
    }
    return null;
  } catch {
    return null;
  }
}

export function placeFor(lib: Biblioteca, meta: Pick<ImportMeta, 'videoId' | 'title' | 'artists' | 'album' | 'year'>): { folder: string; reason: string } {
  const folders = artistFolders(lib);
  for (const artist of meta.artists) {
    const hit = folders.get(artistKey(artist)) ?? (artist.includes(':') ? folders.get(artistKey(artist.slice(0, artist.indexOf(':')))) : undefined);
    if (hit) return { folder: hit, reason: `${artist} already has a folder` };
  }
  const series = seriesFolderOf(lib, meta.videoId, meta.album);
  if (series) return { folder: `${series}/Other`, reason: 'the catalog knows it from this series' };
  const main = meta.artists[0] ?? 'Unknown artist';
  return { folder: clean(main), reason: `new folder for ${main}` };
}

/** The file's name in its folder: `Title - Artist - YYYY.m4a`, never over an existing one. */
function fileName(lib: Biblioteca, folder: string, meta: ImportMeta): string {
  const base = [clean(meta.title), clean(meta.artists[0] ?? ''), meta.year ? String(meta.year) : ''].filter(Boolean).join(' - ');
  let name = `${base}.m4a`;
  for (let i = 2; lib.index.entries.has(`${folder}/${name}`) || existsSync(join(lib.root, ...nfd(`${folder}/${name}`).split('/'))); i++) {
    name = `${base} (${i}).m4a`;
  }
  return name;
}

async function coverBytes(url: string | null): Promise<Uint8Array | null> {
  if (!url) return null;
  // YouTube Music artwork: ask for 1200 px.
  const big = url.replace(/=w\d+-h\d+[^/]*$/, '=w1200-h1200-l90-rj');
  try {
    const response = await fetch(big);
    if (!response.ok) return null;
    const bytes = new Uint8Array(await response.arrayBuffer());
    return bytes.byteLength > 5000 ? bytes : null;
  } catch {
    return null;
  }
}

export async function importSong(
  lib: Biblioteca,
  likes: () => Likes,
  audio: Uint8Array,
  kind: 'wav' | 'm4a',
  meta: ImportMeta,
): Promise<{ path: string; reason: string }> {
  const work = join(dataDir(), 'import');
  mkdirSync(work, { recursive: true });
  const stamp = `${Date.now()}-${meta.videoId}`;
  const input = join(work, `${stamp}.${kind}`);
  const output = join(work, `${stamp}.out.m4a`);
  writeFileSync(input, audio);
  try {
    if (kind === 'wav') {
      await run('/usr/bin/afconvert', ['-f', 'm4af', '-d', 'aac', '-b', '256000', '-q', '127', '-s', '0', input, output], { timeout: 300_000 });
    } else copyFileSync(input, output);

    const { folder, reason } = placeFor(lib, meta);
    const name = fileName(lib, folder, meta);
    const rel = `${folder}/${name}`;
    const id = uuid5Id(rel);

    const { updateFile, parseFile } = await import('music-metadata/node');
    const cover = await coverBytes(meta.cover);
    await updateFile(output, {
      title: meta.title,
      artist: meta.artists.join(', '),
      albumArtist: meta.artists[0] ?? null,
      album: meta.album ?? meta.title,
      year: meta.year ?? undefined,
      ...(cover && { picture: [{ format: 'image/jpeg', data: cover, type: 'Cover (front)' }] }),
      native: {
        '----:com.apple.iTunes:BITCHORD_ID': id,
        '----:com.apple.iTunes:YTM_VIDEO_ID': meta.videoId,
      },
    } as Parameters<typeof updateFile>[1]);
    const check = await parseFile(output, { duration: true });
    if (!check.format.duration) throw new Error('the converted file has no length');

    // Into Biblioteca: names in NFD, as pCloud Drive keeps them; copied, then the work file goes.
    const target = join(lib.root, ...nfd(rel).split('/'));
    mkdirSync(join(target, '..'), { recursive: true });
    copyFileSync(output, `${target}.tmp`);
    renameSync(`${target}.tmp`, target);

    addToSongLinks(lib, {
      id,
      f: nfc(rel),
      s: Math.round(check.format.duration * 10) / 10,
      k: check.format.bitrate ? Math.round(check.format.bitrate / 1000) : undefined,
      t: meta.title,
      a: meta.artists.join(', '),
      l: meta.album ?? meta.title,
      y: [meta.videoId],
    });
    likes().record([{ op: 'like', key: meta.likeKey ?? undefined, f: nfc(rel), y: meta.videoId, t: meta.title, a: meta.artists.join(', '), l: meta.album ?? undefined }] as never, 'mac');
    const list = reviewList();
    list.push({ at: Date.now(), path: nfc(rel), title: meta.title, artist: meta.artists.join(', '), reason, videoId: meta.videoId, seen: false });
    saveReview(list);
    logLines(lib.root, [{ at: Date.now(), kind: 'note', path: nfc(rel), text: `Downloaded liked song into ${folder} (${reason})`, by: 'manual' }]);
    void lib.rescan(folder.split('/')[0]!);
    return { path: nfc(rel), reason };
  } finally {
    for (const f of [input, output]) if (existsSync(f)) unlinkSync(f);
  }
}

function addToSongLinks(lib: Biblioteca, song: Record<string, unknown>) {
  const file = join(lib.root, '.bitchord-library', 'song-links.json');
  const data = JSON.parse(readFileSync(file, 'utf8')) as { updated: number; songs: { f: string }[] };
  if (data.songs.some((s) => nfc(s.f) === song.f)) return;
  data.songs.push(song as { f: string });
  data.updated = Date.now();
  writeFileSync(`${file}.tmp`, JSON.stringify(data));
  renameSync(`${file}.tmp`, file);
}

/** "3 new songs placed in Biblioteca": a click opens the review list. */
export function notifyPlaced(count: number, open: () => void): void {
  if (!Notification.isSupported() || !count) return;
  const n = new Notification({ title: 'BitChord Audio', body: `${count} new liked ${count === 1 ? 'song' : 'songs'} placed in Biblioteca. Review where ${count === 1 ? 'it' : 'they'} went.` });
  n.on('click', open);
  n.show();
}

/** Moves a reviewed song to the folder the user picked (inside Biblioteca); the watcher maps the move. */
export function moveSong(lib: Biblioteca, rel: string, folder: string): string {
  const from = join(lib.root, ...nfd(nfc(rel)).split('/'));
  const name = rel.slice(rel.lastIndexOf('/') + 1);
  const toRel = `${nfc(folder).replace(/^\/+|\/+$/g, '')}/${name}`;
  const to = join(lib.root, ...nfd(toRel).split('/'));
  if (!existsSync(from)) throw new Error('the file is no longer there');
  if (existsSync(to)) throw new Error('a file with that name is already there');
  mkdirSync(join(to, '..'), { recursive: true });
  renameSync(from, to);
  const list = reviewList().map((r) => (r.path === nfc(rel) ? { ...r, path: toRel, seen: true } : r));
  saveReview(list);
  return toRel;
}

/** Folders offered when moving a song (artist and series folders). */
export function folderChoices(lib: Biblioteca): string[] {
  const set = new Set<string>();
  for (const f of lib.index.folders()) if (f.split('/').length <= 3) set.add(f);
  return [...set].sort((a, b) => a.localeCompare(b));
}

