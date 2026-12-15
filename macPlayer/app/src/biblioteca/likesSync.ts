import { useEffect } from 'react';
import { fetchPlaylist, setTrackLiked } from '@/data/music/api';
import type { Track } from '@/data/music/types';
import { useSignedIn } from '@/data/music/queries';
import { queryClient } from '@/lib/queryClient';
import { trackLog } from '@/playback/trackLog';
import { lib, libKeys } from './api';
import { importMissing } from './importer';

/**
 * BitChord Audio: BitChord Likes ⇄ YouTube Music. Every 30 minutes while
 * signed in: YouTube Music's liked songs are read; new ones join BitChord
 * Likes, and BitChord Likes tells YouTube Music what to like or unlike there
 * (songs that exist on YouTube Music), one every 4 s. BitChord Likes stays the
 * master list: songs YouTube Music doesn't have stay only there.
 */
const EVERY_MS = 30 * 60_000;
const PACE_MS = 4000;
/** At most this many changes pushed to YouTube Music per pass. */
const PUSH_LIMIT = 150;

let running = false;

async function likedOnYouTube(): Promise<Track[]> {
  const out: Track[] = [];
  const { page, more } = await fetchPlaylist('VLLM');
  out.push(...page.tracks);
  let next = more;
  while (next && out.length < 20000) {
    const pageOf = await next();
    out.push(...pageOf.data);
    next = pageOf.next;
  }
  return out;
}

export async function syncLikesWithYouTube(): Promise<void> {
  if (!lib || running) return;
  running = true;
  try {
    const liked = await likedOnYouTube();
    const rows = liked
      .filter((t) => t.videoId && !t.unavailable)
      .map((t) => ({ y: t.videoId, t: t.title, a: t.artists.map((a) => a.name).join(', '), l: t.album?.name, s: t.durationSec ?? undefined }));
    const { likeThere, unlikeThere } = await lib.syncYouTube(rows);
    await queryClient.invalidateQueries({ queryKey: libKeys.likes });
    trackLog.i(`BitChord Likes: ${rows.length} liked on YouTube Music; ${likeThere.length} to like there, ${unlikeThere.length} to unlike`);
    const todo = [...likeThere.map((y) => [y, true] as const), ...unlikeThere.map((y) => [y, false] as const)].slice(0, PUSH_LIMIT);
    for (const [videoId, like] of todo) {
      await setTrackLiked(videoId, like).catch((error: unknown) => trackLog.w(`BitChord Likes: couldn't ${like ? 'like' : 'unlike'} ${videoId}: ${String(error)}`));
      await new Promise((r) => setTimeout(r, PACE_MS));
    }
    // New likes that aren't in Biblioteca yet: downloaded and placed.
    await importMissing();
  } catch (error) {
    trackLog.w(`BitChord Likes: YouTube Music sync failed: ${String(error)}`);
  } finally {
    running = false;
  }
}

/** Mounted once (AppShell). */
export function useLikesSync(): void {
  const signedIn = useSignedIn();
  useEffect(() => {
    if (!lib || !signedIn) return;
    const first = setTimeout(() => void syncLikesWithYouTube(), 20_000);
    const every = setInterval(() => void syncLikesWithYouTube(), EVERY_MS);
    return () => {
      clearTimeout(first);
      clearInterval(every);
    };
  }, [signedIn]);
}
