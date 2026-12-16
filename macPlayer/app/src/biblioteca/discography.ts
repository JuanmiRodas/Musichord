import { useEffect } from 'react';
import { fetchAlbum, fetchArtist, fetchBrowse, findArtistPageId } from '@/data/music/api';
import type { MusicItem } from '@/data/music/types';
import { trackLog } from '@/playback/trackLog';
import { lib } from './api';

/**
 * BitChord Audio: reads each Biblioteca artist's albums and singles from
 * YouTube Music, so song-links learns every release a recording is on (best-ofs
 * and compilations included) and a song played from any of them is your file
 * (desktop biblioteca/discography.ts). Heavy work, so it runs at night
 * (01:00–07:00), one YouTube Music request every 4 s, most-liked artists
 * first; an artist is read again after 30 days. "Read now" on the Watcher
 * page runs it at once, at the same pace.
 */
const PACE_MS = 4000;
const AGAIN_AFTER_MS = 30 * 24 * 3600_000;
const CHECK_EVERY_MS = 10 * 60_000;

export interface DiscographyApi {
  albumAudit(): Promise<{ artists: number; albums: number; issues: number }>;
  discographyArtists(): Promise<{ name: string; records: number; liked: number; doneAt: number }[]>;
  discography(disco: unknown): Promise<{ added: number; unsure: number; releases: number; mapped?: number }>;
}
const api = lib as unknown as (DiscographyApi & typeof lib) | null;

let running = false;
let stopRequested = false;
const pause = () => new Promise((r) => setTimeout(r, PACE_MS));
const night = () => {
  const h = new Date().getHours();
  return h >= 1 && h < 7;
};

const RELEASE_SHELF = /album|single|ep\b|álbum|sencillo|アルバム|シングル/i;

async function releasesOf(name: string) {
  const artistId = await findArtistPageId(name);
  await pause();
  if (!artistId) return null;
  const page = await fetchArtist(artistId);
  await pause();
  const items = new Map<string, MusicItem>();
  for (const shelf of page.shelves) {
    if (!RELEASE_SHELF.test(shelf.title)) continue;
    for (const item of shelf.items) if (item.kind === 'album') items.set(item.id, item);
    if (shelf.seeAll) {
      try {
        const all = await fetchBrowse(shelf.seeAll);
        for (const item of [...all.grid, ...all.shelves.flatMap((s) => s.items)]) if (item.kind === 'album') items.set(item.id, item);
      } catch (error) {
        trackLog.w(`Discography: ${name}: "${shelf.title}" see all failed: ${String(error)}`);
      }
      await pause();
    }
  }
  const releases = [];
  for (const item of items.values()) {
    if (stopRequested) break;
    try {
      const album = await fetchAlbum(item.id);
      releases.push({
        id: item.id,
        title: album.title,
        subtitle: album.subtitle,
        thumbnail: album.thumbnail,
        tracks: album.tracks
          .filter((t) => t.videoId)
          .map((t) => ({ videoId: t.videoId, title: t.title, durationSec: t.durationSec, artists: (t.artists.length ? t.artists : album.artists).map((a) => a.name) })),
      });
    } catch (error) {
      trackLog.w(`Discography: ${name}: album ${item.id} failed: ${String(error)}`);
    }
    await pause();
  }
  return { artist: name, artistId, releases };
}

const normArtist = (s: string) =>
  s
    .normalize('NFKC')
    .toLowerCase()
    .replace(/\(.*?\)|\[.*?\]/g, '')
    .replace(/[^\p{L}\p{N}]+/gu, '');

/** One pass over the artists due (or a single named artist); [manual] runs outside the night hours too. Returns the ids added. */
export async function readDiscographies(manual = false, limit = Infinity, onlyArtist?: string): Promise<number> {
  if (!api || running) return 0;
  running = true;
  stopRequested = false;
  let total = 0;
  try {
    const target = onlyArtist?.trim() ? normArtist(onlyArtist) : '';
    // BitChord Audio: the artists with 5 or more liked songs (their whole discography is mapped),
    // or a single named artist requested for testing/refresh.
    const all = await api.discographyArtists();
    const artists = target
      ? all.filter((a) => normArtist(a.name) === target)
      : all.filter((a) => a.liked >= 5 && Date.now() - a.doneAt > AGAIN_AFTER_MS);
    let done = 0;
    for (const artist of artists) {
      if (stopRequested || done >= limit || (!manual && !night())) break;
      const disco = await releasesOf(artist.name).catch((error: unknown) => {
        trackLog.w(`Discography: ${artist.name}: ${String(error)}`);
        return null;
      });
      const result = await api.discography(disco ?? { artist: artist.name, artistId: null, releases: [] });
      total += result.added;
      done++;
      if (result.added || result.unsure || result.mapped) trackLog.i(`Discography: ${artist.name}: ${result.releases} releases, ${result.mapped ?? 0} recordings mapped, ${result.added} ids added, ${result.unsure} unsure`);
    }
    if (done && !target) await auditAlbums().catch(() => null);
  } finally {
    running = false;
  }
  return total;
}

/** BitChord Audio: albums (folders ↔ YouTube Music releases) and the audit, for every artist with 5+ liked songs. */
export async function auditAlbums(): Promise<{ artists: number; albums: number; issues: number } | null> {
  if (!api?.albumAudit) return null;
  const result = await api.albumAudit();
  trackLog.i(`Album audit: ${result.artists} artists, ${result.albums} albums, ${result.issues} things to check`);
  return result;
}

export const stopDiscographies = () => {
  stopRequested = true;
};
export const discographyRunning = () => running;

/** Mounted once (AppShell): checks every 10 minutes whether it's night and there's work. */
export function useDiscographyNights(): void {
  useEffect(() => {
    if (!api) return;
    const every = setInterval(() => {
      if (night()) void readDiscographies(false);
    }, CHECK_EVERY_MS);
    return () => clearInterval(every);
  }, []);
}
