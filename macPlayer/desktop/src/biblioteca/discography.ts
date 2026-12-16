import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { logLines } from './changeLog';
import { mainArtist, sameArtist, type SongLink } from './likes';
import { nfc } from './paths';
import { dataDir } from './settings';

/**
 * BitChord Audio: every YouTube Music release a recording of Biblioteca is on.
 *
 * A song is on YouTube Music many times: its single, its album, each best-of
 * and compilation. song-links.json only knew one or two of those ids, so a
 * song played from a compilation (ZARD Best Request ~35th Anniversary~) wasn't
 * recognised as your file, and played from YouTube with YouTube's cover. The
 * page reads each artist's albums and singles from YouTube Music (one request
 * every 4 s, at night) and hands them here; every track that is clearly one of
 * the artist's recordings (same main artist, same title, same version — live,
 * remix, cover… —, length within 4 s) adds its video id to that recording's
 * `y`. A track that could be two recordings is left out. The releases are kept
 * in userData/discography/ for the Library view.
 */

export interface YtTrack {
  videoId: string;
  title: string;
  durationSec: number | null;
  artists: string[];
}
export interface YtRelease {
  id: string;
  title: string;
  subtitle: string;
  thumbnail: string | null;
  tracks: YtTrack[];
}
export interface ArtistDiscography {
  artist: string;
  artistId: string | null;
  releases: YtRelease[];
}

const VERSION =
  /\b(cover|live|en directo|en vivo|remix|acoustic|ac[uú]stic[oa]|instrumental|karaoke|symphonic|orchestra|off vocal|tv size|tv ver|demo|inst|music box|orgel)\b|ver\.|version|ヴァージョン|バージョン|オルゴール/gi;
const versionOf = (title: string) =>
  (title.match(VERSION) ?? [])
    .map((v) => v.toLowerCase().replace(/\s+/g, ''))
    .sort()
    .join('+');
const norm = (s: string) =>
  nfc(s)
    .normalize('NFKC')
    .toLowerCase()
    .replace(/\(.*?\)|\[.*?\]|（.*?）|【.*?】|～.*?～|〜.*?〜/g, '')
    .replace(/[^\p{L}\p{N}]+/gu, '');

/** Keys a title is known by: the whole title and, for "Romaji (日本語)", each name alone; with its version. */
export function titleKeys(title: string): string[] {
  const version = versionOf(title);
  const keys = new Set<string>();
  const whole = norm(title);
  if (whole) keys.add(whole);
  for (const m of title.matchAll(/[(（]([^)）]+)[)）]/g)) {
    const inner = m[1]!;
    VERSION.lastIndex = 0;
    if (!VERSION.test(inner) && norm(inner)) keys.add(norm(inner));
  }
  VERSION.lastIndex = 0;
  return [...keys].map((k) => `${k}#${version}`);
}

const cacheDir = () => {
  const dir = join(dataDir(), 'discography');
  mkdirSync(dir, { recursive: true });
  return dir;
};
const artistFile = (artist: string) => join(cacheDir(), `${createHash('sha1').update(mainArtist(artist)).digest('hex').slice(0, 16)}.json`);
const indexFile = () => join(cacheDir(), 'index.json');

function readIndex(): Record<string, { at: number; releases: number; added: number }> {
  try {
    return JSON.parse(readFileSync(indexFile(), 'utf8')) as Record<string, { at: number; releases: number; added: number }>;
  } catch {
    return {};
  }
}

/** The artists of song-links, most liked and biggest first, with when each was last read. */
export function discographyArtists(links: SongLink[], likedIds: Set<string>) {
  const byArtist = new Map<string, { name: string; records: number; liked: number }>();
  for (const link of links) {
    if (link.gone || !link.a) continue;
    const name = link.a.split(/\s*(?:,|、|&|＆|\bfeat\.?|\bft\.?|×|\sx\s|\swith\s)\s*/)[0]!.trim();
    const key = mainArtist(name);
    if (!key || /^(varios artistas|various artists)/i.test(name)) continue;
    const entry = byArtist.get(key) ?? { name, records: 0, liked: 0 };
    entry.records++;
    if (likedIds.has(link.id)) entry.liked++;
    byArtist.set(key, entry);
  }
  const index = readIndex();
  return [...byArtist.entries()]
    .map(([key, v]) => ({ ...v, doneAt: index[key]?.at ?? 0 }))
    .sort((a, b) => b.liked - a.liked || b.records - a.records);
}

/** The cached releases of [artist], or null. */
export function cachedDiscography(artist: string): ArtistDiscography | null {
  try {
    return JSON.parse(readFileSync(artistFile(artist), 'utf8')) as ArtistDiscography;
  } catch {
    return null;
  }
}

/**
 * Adds the video ids of [disco]'s tracks to the song-links records they are.
 * Returns how many ids were added and how many tracks were left out as unsure.
 */
export function applyDiscography(root: string, disco: ArtistDiscography): { added: number; unsure: number; releases: number } {
  writeFileSync(artistFile(disco.artist), JSON.stringify(disco));
  const file = join(root, '.bitchord-library', 'song-links.json');
  let data: { version: number; updated: number; songs: (SongLink & { y?: string[] })[] };
  try {
    data = JSON.parse(readFileSync(file, 'utf8')) as typeof data;
  } catch {
    return { added: 0, unsure: 0, releases: disco.releases.length };
  }
  const owner = new Map<string, string>();
  for (const s of data.songs) for (const y of s.y ?? []) owner.set(y, s.id);
  // This artist's recordings by title key.
  const records = new Map<string, (SongLink & { y?: string[] })[]>();
  for (const s of data.songs) {
    if (s.gone || !s.t || !sameArtist(disco.artist, s.a)) continue;
    if (mainArtist(s.a ?? '') !== mainArtist(disco.artist)) continue;
    for (const k of titleKeys(s.t)) records.set(k, [...(records.get(k) ?? []), s]);
  }
  let added = 0;
  let unsure = 0;
  const lines = [];
  for (const release of disco.releases) {
    for (const track of release.tracks) {
      if (!track.videoId || owner.has(track.videoId)) continue;
      // Only the artist's own tracks (a compilation of several artists lists others too).
      if (track.artists.length && !track.artists.some((a) => mainArtist(a.split(/\s*(?:,|&|feat\.?)\s*/)[0] ?? a) === mainArtist(disco.artist))) continue;
      const found = new Map<string, SongLink & { y?: string[] }>();
      for (const k of titleKeys(track.title)) for (const s of records.get(k) ?? []) found.set(s.id, s);
      const fits = [...found.values()].filter((s) => !s.s || !track.durationSec || Math.abs(s.s - track.durationSec) <= 4);
      if (fits.length !== 1) {
        if (fits.length > 1) unsure++;
        continue;
      }
      const song = fits[0]!;
      // No length on either side: only when the whole title is the same.
      if ((!song.s || !track.durationSec) && norm(song.t ?? '') !== norm(track.title)) {
        unsure++;
        continue;
      }
      song.y = [...(song.y ?? []), track.videoId];
      owner.set(track.videoId, song.id);
      added++;
      lines.push(`${track.title} (${release.title}) → ${song.f}`);
    }
  }
  if (added) {
    const stamp = new Date().toISOString().slice(0, 10);
    const backupDir = join(root, '.bitchord-library', 'claude-changes', 'discography', stamp);
    const backup = join(backupDir, 'song-links.json');
    if (!existsSync(backup)) {
      mkdirSync(backupDir, { recursive: true });
      copyFileSync(file, backup);
    }
    data.updated = Date.now();
    const tmp = `${file}.tmp`;
    writeFileSync(tmp, JSON.stringify(data));
    renameSync(tmp, file);
    logLines(root, [
      {
        at: Date.now(),
        kind: 'note',
        text: `YouTube Music releases of ${disco.artist}: ${added} more ids in song-links (${disco.releases.length} releases read, ${unsure} tracks left out as unsure). ${lines.slice(0, 20).join('; ')}`,
      },
    ]);
  }
  const index = readIndex();
  index[mainArtist(disco.artist)] = { at: Date.now(), releases: disco.releases.length, added };
  writeFileSync(indexFile(), JSON.stringify(index));
  return { added, unsure, releases: disco.releases.length };
}
