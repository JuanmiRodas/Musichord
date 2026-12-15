import { fetchAlbum, fetchTrackLinks } from '@/data/music/api';
import { fetchTrackAudio } from '@/playback/automix/fetchAudio';
import { premiumRouteActive } from '@/playback/youtube/premium';
import { trackLog } from '@/playback/trackLog';
import { queryClient } from '@/lib/queryClient';
import { lib, libKeys, type Like } from './api';

/**
 * BitChord Audio: liked songs that aren't in Biblioteca, downloaded into it.
 * The audio is YouTube Music's best (Premium Opus when signed in to Premium);
 * Opus is decoded here and handed over as WAV, which the main process encodes
 * to AAC 256 kbps with macOS's own encoder and places (biblioteca/importer.ts).
 *
 * Automatic only for songs liked after this was switched on; older likes
 * missing from Biblioteca wait for "Download all" on the Review page.
 */
const PACE_MS = 4000;
let running = false;

export interface ImportApi {
  importSong(audio: Uint8Array, kind: 'wav' | 'm4a', meta: unknown): Promise<{ path: string; reason: string }>;
  importSince(): Promise<number>;
  notifyPlaced(count: number): Promise<void>;
}
const api = () => lib as unknown as ImportApi | null;

function wavOf(buffer: AudioBuffer): Uint8Array {
  const channels = Math.min(2, buffer.numberOfChannels);
  const frames = buffer.length;
  const bytes = new ArrayBuffer(44 + frames * channels * 2);
  const view = new DataView(bytes);
  const text = (at: number, s: string) => [...s].forEach((c, i) => view.setUint8(at + i, c.charCodeAt(0)));
  text(0, 'RIFF');
  view.setUint32(4, 36 + frames * channels * 2, true);
  text(8, 'WAVE');
  text(12, 'fmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, channels, true);
  view.setUint32(24, buffer.sampleRate, true);
  view.setUint32(28, buffer.sampleRate * channels * 2, true);
  view.setUint16(32, channels * 2, true);
  view.setUint16(34, 16, true);
  text(36, 'data');
  view.setUint32(40, frames * channels * 2, true);
  const data = [...Array(channels).keys()].map((c) => buffer.getChannelData(c));
  let at = 44;
  for (let i = 0; i < frames; i++) {
    for (let c = 0; c < channels; c++) {
      const v = Math.max(-1, Math.min(1, data[c]![i]!));
      view.setInt16(at, v < 0 ? v * 0x8000 : v * 0x7fff, true);
      at += 2;
    }
  }
  return new Uint8Array(bytes);
}

export async function importLike(like: Like): Promise<{ path: string; reason: string } | null> {
  const videoId = like.y?.[0];
  const importer = api();
  if (!videoId || !importer) return null;
  const linked = await fetchTrackLinks(videoId).catch(() => null);
  const album = linked?.album?.id ? await fetchAlbum(linked.album.id).catch(() => null) : null;
  const year = Number(/\b(19|20)\d{2}\b/.exec(album?.subtitle ?? '')?.[0]) || null;
  const audio = await fetchTrackAudio(videoId, undefined, { maxBytes: Number.POSITIVE_INFINITY, premium: premiumRouteActive() });
  let bytes: Uint8Array;
  let kind: 'wav' | 'm4a';
  if (/mp4|m4a|aac/.test(audio.mime)) {
    bytes = new Uint8Array(audio.bytes);
    kind = 'm4a';
  } else {
    const context = new OfflineAudioContext(2, 48000, 48000);
    const decoded = await context.decodeAudioData(audio.bytes.slice(0));
    bytes = wavOf(decoded);
    kind = 'wav';
  }
  const artists = (linked?.artists.length ? linked.artists : (like.a ?? '').split(/,\s*/).map((name) => ({ name, id: null })))
    .map((a) => a.name)
    .filter(Boolean);
  return importer.importSong(bytes, kind, {
    videoId,
    title: linked?.title ?? like.t ?? 'Untitled',
    artists,
    album: linked?.album?.name ?? like.l ?? null,
    year,
    durationSec: linked?.durationSec ?? like.s ?? null,
    cover: album?.thumbnail ?? linked?.thumbnail ?? null,
    likeKey: like.key,
  });
}

/** Liked songs with a YouTube id and no file: the new ones (or all, when [all]) are brought in, one at a time. */
export async function importMissing({ all = false }: { all?: boolean } = {}): Promise<number> {
  const importer = api();
  if (!lib || !importer || running) return 0;
  running = true;
  let placed = 0;
  try {
    const since = all ? 0 : await importer.importSince();
    const likes = await lib.likes();
    const missing = likes.filter((l) => !l.f && l.y?.length && l.at >= since);
    for (const like of missing) {
      try {
        const done = await importLike(like);
        if (done) {
          placed++;
          trackLog.i(`BitChord Likes: '${like.t}' placed in ${done.path} (${done.reason})`);
        }
      } catch (error) {
        trackLog.w(`BitChord Likes: couldn't bring '${like.t}' into Biblioteca: ${String(error)}`);
      }
      await new Promise((r) => setTimeout(r, PACE_MS));
    }
    if (placed) {
      await importer.notifyPlaced(placed);
      await queryClient.invalidateQueries({ queryKey: ['biblioteca'] });
      void queryClient.invalidateQueries({ queryKey: libKeys.likes });
    }
  } finally {
    running = false;
  }
  return placed;
}
