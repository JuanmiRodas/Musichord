import { useQuery } from '@tanstack/react-query';
import { useEffect, useMemo } from 'react';
import { useNavigate } from 'react-router';
import type { Track } from '@/data/music/types';
import { queryClient } from '@/lib/queryClient';

/**
 * BitChord Audio: Biblioteca, the user's music collection in pCloud Drive, as
 * the Mac app's main process serves it (web/desktop/src/biblioteca). Songs
 * play from `bitchord-lib://file/…`; covers come from `bitchord-lib://cover/…`,
 * as seen from the folder they're opened in.
 */
/** BitChord Audio: the series a song belongs to (catalog/folders.json), and its section there (Openings…). */
export interface LibSeries {
  type: string;
  id: string;
  name: string;
  dir: string;
  section: string;
  /** Its number in the section (opening 3, ending 12), from the file or alias name. */
  slot?: number | null;
}

export interface LibSong {
  p: string;
  sr: LibSeries | null;
  id: string | null;
  y: string[];
  t: string | null;
  a: string | null;
  aa: string | null;
  l: string | null;
  yr: number | null;
  n: number | null;
  dn: number | null;
  g: string | null;
  s: number | null;
  k: number | null;
  c: boolean | null;
}

export interface LibTags {
  title?: string;
  artist?: string;
  albumArtist?: string;
  album?: string;
  year?: number;
  track?: number;
  disc?: number;
  genre?: string;
  duration?: number;
  hasCover?: boolean;
}

export interface SeriesRef {
  type: string;
  id: string;
}

export interface LibFolder {
  path: string;
  series: SeriesRef | null;
  folders: { name: string; p: string; songs: number; folders: number; series: SeriesRef | null }[];
  files: { p: string; name: string; kind: 'audio' | 'alias'; size: number; target: string | null; tags: LibTags | null }[];
}

export interface LibStatus {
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

export interface LibSettings {
  root: string;
  syncRoot: string;
  rescanMinutes: number;
  coverThreshold: number;
  writeIds: boolean;
  autoMap: boolean;
  openAtLogin: boolean;
  webdavHost: string;
}

export interface LogLine {
  at: number;
  kind: 'add' | 'remove' | 'move' | 'modify' | 'folder-move' | 'mapped' | 'note' | 'held';
  path?: string;
  from?: string;
  to?: string;
  size?: number;
  files?: number;
  touched?: string[];
  text?: string;
  by?: string;
}

export interface Like {
  key: string;
  at: number;
  f?: string;
  y?: string[];
  t?: string;
  a?: string;
  l?: string;
  s?: number;
  via?: string;
}

/** BitChord Audio: one YouTube Music release a recording is on (`releases/`, LIBRARY_LINK.md). */
export interface ReleaseRef {
  id: string;
  title: string;
  type: string;
  year: number | null;
  thumbnail: string | null;
  y: string;
  n: number;
}
export interface RecordingReleases {
  key: string;
  t: string;
  a?: string;
  f?: string;
  y: string[];
  releases: ReleaseRef[];
}

/** BitChord Audio: an album of the mapping (`releases/albums/`, LIBRARY_LINK.md): YouTube Music's tracklist with your best file per track. */
export interface MappedAlbum {
  id: string;
  artist: string;
  title: string;
  type: string;
  year: number | null;
  thumbnail: string | null;
  folders: string[];
  tracks: { d: number; n: number; t: string; y: string | null; s: number | null; f: string | null }[];
}

interface BibliotecaApi {
  status(): Promise<LibStatus>;
  settings(): Promise<LibSettings>;
  setSettings(change: Partial<LibSettings>): Promise<LibSettings>;
  folder(dir: string): Promise<LibFolder>;
  songs(): Promise<LibSong[]>;
  seriesFor(items: { key: string; y?: string[]; album?: string; artist?: string; own?: boolean }[]): Promise<Record<string, LibSeries>>;
  releasesOf(videoId: string): Promise<RecordingReleases | null>;
  albumOf?(idOrFolder: string): Promise<MappedAlbum | null>;
  artistAlbums?(names: string[]): Promise<MappedAlbum[]>;
  changes(limit?: number): Promise<LogLine[]>;
  rescan(dir?: string): Promise<void>;
  reveal(rel: string): Promise<boolean>;
  likes(): Promise<Like[]>;
  like(ops: { op: 'like' | 'unlike'; key?: string; f?: string; y?: string; t?: string; a?: string; l?: string; s?: number }[]): Promise<Like[]>;
  syncYouTube(liked: { y: string; t?: string; a?: string; l?: string; s?: number }[]): Promise<{ likeThere: string[]; unlikeThere: string[] }>;
  review(): Promise<ReviewItem[]>;
  reviewSeen(paths: string[] | null): Promise<ReviewItem[]>;
  move(rel: string, folder: string): Promise<string>;
  folderChoices(): Promise<string[]>;
  onEvent(callback: (event: { type: string; path?: string }) => void): () => void;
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

export const lib: BibliotecaApi | null =
  typeof window !== 'undefined'
    ? ((window as { bitchordDesktop?: { biblioteca?: BibliotecaApi } }).bitchordDesktop?.biblioteca ?? null)
    : null;

// ── URLs ───────────────────────────────────────────────────────────────────

const enc = (rel: string) => rel.split('/').map(encodeURIComponent).join('/');
export const LIB_SCHEME = 'bitchord-lib';
export const fileUrl = (rel: string) => `${LIB_SCHEME}://file/${enc(rel)}`;
export const coverUrl = (rel: string, ctx?: string | null) =>
  `${LIB_SCHEME}://cover/${enc(rel)}${ctx != null ? `?ctx=${encodeURIComponent(ctx)}` : ''}`;
export const folderCoverUrl = (dir: string) => `${LIB_SCHEME}://folder-cover/${enc(dir)}`;
export const catalogUrl = (path: string) => `${LIB_SCHEME}://catalog/${enc(path)}`;
export const libFileUrl = (path: string) => `${LIB_SCHEME}://lib/${enc(path)}`;
export const assetUrl = (path: string) => `${LIB_SCHEME}://asset/${enc(path)}`;

/** An image named by the catalog: `covers/img/…` (.bitchord-library), `assets/…` (catalog) or a Biblioteca path. */
export function catalogImage(path: string | null | undefined): string | null {
  if (!path) return null;
  if (/^https?:/.test(path)) return path;
  if (path.startsWith('covers/')) return libFileUrl(path);
  if (path.startsWith('assets/')) return catalogUrl(path);
  return assetUrl(path);
}

// ── Track keys: a Biblioteca file in the queue ───────────────────────────────

/** A Biblioteca song as it travels through the queue, in the addons' key format (src:<source>::<id>). */
export const LIB_SOURCE = 'biblioteca';
export const libKey = (rel: string) => `src:${LIB_SOURCE}::${rel}`;
export const relOfKey = (key: string) => (key.startsWith(`src:${LIB_SOURCE}::`) ? key.slice(`src:${LIB_SOURCE}::`.length) : null);

export const nameOf = (rel: string) => rel.slice(rel.lastIndexOf('/') + 1);
export const parentOf = (rel: string) => (rel.includes('/') ? rel.slice(0, rel.lastIndexOf('/')) : '');

/** Title from tags, else from the file name ("Title - Artist - 1997.m4a"). */
export function titleOf(rel: string, tags?: { title?: string | null } | null): string {
  if (tags?.title) return tags.title;
  const base = nameOf(rel).replace(/\.[^.]+$/, '');
  const parts = base.split(' - ');
  return (/^\d{1,3}$/.test(parts[0] ?? '') ? parts[1] : parts[0]) ?? base;
}

/** A song of the collection as a queue track; its cover as seen from [ctx] (the folder it's opened in). */
export function libTrack(
  rel: string,
  tags: { title?: string | null; artist?: string | null; album?: string | null; duration?: number | null; track?: number | null } | null,
  ctx?: string | null,
): Track {
  return {
    videoId: libKey(rel),
    title: titleOf(rel, tags),
    artists: tags?.artist ? [{ name: tags.artist, id: null }] : [],
    album: tags?.album ? { name: tags.album, id: null } : null,
    durationSec: tags?.duration ? Math.round(tags.duration) : null,
    explicit: false,
    thumbnail: coverUrl(rel, ctx ?? null),
    index: tags?.track ?? null,
    plays: null,
  };
}

export const songTags = (s: LibSong) => ({ title: s.t, artist: s.a, album: s.l, duration: s.s, track: s.n });

// ── Queries ────────────────────────────────────────────────────────────────

export const libKeys = {
  status: ['biblioteca', 'status'] as const,
  settings: ['biblioteca', 'settings'] as const,
  songs: ['biblioteca', 'songs'] as const,
  likes: ['biblioteca', 'likes'] as const,
  changes: ['biblioteca', 'changes'] as const,
  review: ['biblioteca', 'review'] as const,
  folder: (dir: string) => ['biblioteca', 'folder', dir] as const,
};

export const useLibStatus = () => useQuery({ queryKey: libKeys.status, queryFn: () => lib!.status(), enabled: !!lib, refetchInterval: 15_000 });
export const useLibSettings = () => useQuery({ queryKey: libKeys.settings, queryFn: () => lib!.settings(), enabled: !!lib, staleTime: Infinity });
export const useLibSongs = () => useQuery({ queryKey: libKeys.songs, queryFn: () => lib!.songs(), enabled: !!lib, staleTime: 60_000 });
export const useLikes = () => useQuery({ queryKey: libKeys.likes, queryFn: () => lib!.likes(), enabled: !!lib, staleTime: 60_000 });
export const useReview = () => useQuery({ queryKey: libKeys.review, queryFn: () => lib!.review(), enabled: !!lib });
export const useChanges = () => useQuery({ queryKey: libKeys.changes, queryFn: () => lib!.changes(1000), enabled: !!lib });
export const useLibFolder = (dir: string) =>
  useQuery({ queryKey: libKeys.folder(dir), queryFn: () => lib!.folder(dir), enabled: !!lib, staleTime: 30_000 });

/** Keeps the queries fresh as the watcher reports changes. Mounted once (AppShell). */
export function useBibliotecaEvents(): void {
  const navigate = useNavigate();
  useEffect(() => {
    if (!lib) return;
    return lib.onEvent((event) => {
      if (event.type === 'navigate' && event.path) navigate(event.path);
      if (event.type === 'status') void queryClient.invalidateQueries({ queryKey: libKeys.status });
      if (event.type === 'changes') {
        void queryClient.invalidateQueries({ queryKey: ['biblioteca'] });
      }
      if (event.type === 'folder' && event.path !== undefined) void queryClient.invalidateQueries({ queryKey: libKeys.folder(event.path) });
    });
  }, [navigate]);
}

// ── Own files first ─────────────────────────────────────────────────────────

let byVideoId: Map<string, LibSong> | null = null;
let builtFrom: LibSong[] | null = null;

/** The Biblioteca file that is this YouTube Music song (song-links `y`), or null. */
export async function ownFileFor(videoId: string): Promise<LibSong | null> {
  if (!lib) return null;
  const songs = await queryClient.fetchQuery({ queryKey: libKeys.songs, queryFn: () => lib!.songs(), staleTime: 60_000 }).catch(() => null);
  if (!songs) return null;
  if (builtFrom !== songs) {
    byVideoId = new Map();
    for (const s of songs) for (const y of s.y) if (!byVideoId.has(y)) byVideoId.set(y, s);
    builtFrom = songs;
  }
  const direct = byVideoId!.get(videoId);
  if (direct) return direct;
  // BitChord Audio: the recording mapping knows the other releases (best-ofs, compilations) too.
  const rec = await releasesOfSong(videoId);
  return rec?.f ? (songs.find((s) => s.p === rec.f) ?? null) : null;
}

/** The recording [videoId] is and every album, single and compilation it is on; asked when a song plays. */
export function releasesOfSong(videoId: string): Promise<RecordingReleases | null> {
  if (!lib?.releasesOf || !videoId) return Promise.resolve(null);
  return queryClient
    .fetchQuery({ queryKey: ['biblioteca', 'releases', videoId], queryFn: () => lib!.releasesOf(videoId), staleTime: 10 * 60_000 })
    .catch(() => null);
}

export function useSongReleases(videoId: string | null) {
  return useQuery({
    queryKey: ['biblioteca', 'releases', videoId],
    queryFn: () => lib!.releasesOf(videoId!),
    enabled: !!lib?.releasesOf && !!videoId,
    staleTime: 10 * 60_000,
  });
}

// ── The player's star and BitChord Likes ─────────────────────────────────────

/**
 * BitChord Audio: whether [videoId] (a YouTube id or a Biblioteca file key) is in
 * BitChord Likes, the YouTube id to keep in step with it, and a setter. The
 * star shows a like from either list, so a song liked in the Library view (or
 * on the phone) has its star filled; changing it changes both.
 */
export function useBitChordLike(videoId: string | null): {
  available: boolean;
  liked: boolean;
  youTubeId: string | null;
  set: (liked: boolean) => Promise<void>;
} {
  const likes = useLikes();
  const songs = useLibSongs();
  const rel = videoId ? relOfKey(videoId) : null;
  const own = useMemo(() => (rel ? (songs.data?.find((s) => s.p === rel) ?? null) : null), [rel, songs.data]);
  const youTubeId = rel ? (own?.y[0] ?? null) : videoId;
  const like =
    videoId && likes.data
      ? likes.data.find((l) => (rel && l.f === rel) || (youTubeId && l.y?.includes(youTubeId)) || (own && l.y?.some((y) => own.y.includes(y))))
      : undefined;
  return {
    available: !!lib && !!videoId,
    liked: !!like,
    youTubeId,
    set: async (liked) => {
      if (!lib || !videoId) return;
      const list = liked
        ? await lib.like([{ op: 'like', f: rel ?? undefined, y: youTubeId ?? undefined, t: own?.t ?? undefined, a: own?.a ?? undefined, l: own?.l ?? undefined }])
        : like
          ? await lib.like([{ op: 'unlike', key: like.key }])
          : null;
      if (list) queryClient.setQueryData(libKeys.likes, list);
    },
  };
}
