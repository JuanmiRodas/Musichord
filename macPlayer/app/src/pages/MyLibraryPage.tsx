import { useQuery } from '@tanstack/react-query';
import { ChevronDown, ChevronUp, Heart } from 'lucide-react';
import { useMemo, useState } from 'react';
import { PageHeader } from '@/components/PageHeader';
import { EmptyState } from '@/components/music/States';
import { playList } from '@/components/music/play';
import { fetchAlbum, fetchTrackLinks, searchSongs } from '@/data/music/api';
import type { Track } from '@/data/music/types';
import {
  coverUrl,
  lib,
  libKey,
  libKeys,
  libTrack,
  songTags,
  useLibSettings,
  useLibSongs,
  useLikes,
  type LibSong,
  type Like,
} from '@/biblioteca/api';
import { CloudMark, formatDuration, LibImage, Pill, songGrid } from '@/biblioteca/ui';
import { queryClient } from '@/lib/queryClient';
import { usePlayer } from '@/state/player';

/**
 * BitChord Audio: Library, the iTunes "album by artist" view of BitChord Likes.
 * Only liked songs show, grouped by album; an album shows its cover only from
 * a number of songs up (settings), so short groups stay one clean line.
 * Clicking an album opens its extended view: the whole album from YouTube
 * Music, with what you own (cloud icon) and what you like.
 */
interface Row {
  key: string;
  own: LibSong | null;
  videoId: string | null;
  title: string;
  artist: string;
  albumArtist: string;
  album: string;
  year: number | null;
  track: number | null;
  disc: number | null;
  genre: string | null;
  duration: number | null;
  like: Like;
}

interface Group {
  key: string;
  album: string;
  artist: string;
  year: number | null;
  rows: Row[];
}

type SortBy = 'artist' | 'album' | 'year' | 'added';

const norm = (s: string) => s.normalize('NFKC').toLowerCase().replace(/\(.*?\)|\[.*?\]/g, '').replace(/[^\p{L}\p{N}]+/gu, '');

function rowsOf(likes: Like[], songs: LibSong[]): Row[] {
  const byP = new Map(songs.map((s) => [s.p, s]));
  const byY = new Map<string, LibSong>();
  for (const s of songs) for (const y of s.y) byY.set(y, s);
  return likes.map((like) => {
    const own = (like.f ? byP.get(like.f) : undefined) ?? like.y?.map((y) => byY.get(y)).find(Boolean) ?? null;
    const artist = own?.a ?? like.a ?? 'Unknown artist';
    const title = own?.t ?? like.t ?? (own ? own.p.slice(own.p.lastIndexOf('/') + 1) : 'Unknown');
    return {
      key: like.key,
      own,
      videoId: like.y?.[0] ?? own?.y[0] ?? null,
      title,
      artist,
      albumArtist: own?.aa ?? artist,
      album: own?.l ?? like.l ?? title,
      year: own?.yr ?? null,
      track: own?.n ?? null,
      disc: own?.dn ?? null,
      genre: own?.g ?? null,
      duration: own?.s ?? like.s ?? null,
      like,
    };
  });
}

function groupsOf(rows: Row[], sortBy: SortBy): Group[] {
  const map = new Map<string, Group>();
  for (const r of rows) {
    const key = `${norm(r.albumArtist)}|${norm(r.album)}`;
    const g = map.get(key) ?? { key, album: r.album, artist: r.albumArtist, year: r.year, rows: [] };
    g.rows.push(r);
    g.year ??= r.year;
    map.set(key, g);
  }
  const groups = [...map.values()];
  for (const g of groups) g.rows.sort((a, b) => (a.disc ?? 1) - (b.disc ?? 1) || (a.track ?? 999) - (b.track ?? 999) || a.title.localeCompare(b.title));
  const cmp = (a: string, b: string) => a.localeCompare(b, undefined, { sensitivity: 'base', numeric: true });
  const newest = (g: Group) => Math.max(...g.rows.map((r) => r.like.at));
  groups.sort((a, b) => {
    if (sortBy === 'album') return cmp(a.album, b.album);
    if (sortBy === 'year') return (b.year ?? 0) - (a.year ?? 0) || cmp(a.artist, b.artist);
    if (sortBy === 'added') return newest(b) - newest(a);
    return cmp(a.artist, b.artist) || (a.year ?? 9999) - (b.year ?? 9999) || cmp(a.album, b.album);
  });
  return groups;
}

const trackOf = (r: Row, ctx: string | null): Track =>
  r.own
    ? libTrack(r.own.p, songTags(r.own), ctx)
    : {
        videoId: r.videoId!,
        title: r.title,
        artists: [{ name: r.artist, id: null }],
        album: { name: r.album, id: null },
        durationSec: r.duration,
        explicit: false,
        thumbnail: null,
        index: r.track,
        plays: null,
      };

export default function MyLibraryPage() {
  const likes = useLikes();
  const songs = useLibSongs();
  const settings = useLibSettings();
  const [sortBy, setSortBy] = useState<SortBy>('artist');
  const [filter, setFilter] = useState('');
  const [open, setOpen] = useState<Set<string>>(new Set());
  const threshold = settings.data?.coverThreshold ?? 3;

  const groups = useMemo(() => {
    if (!likes.data || !songs.data) return [];
    const q = norm(filter);
    const rows = rowsOf(likes.data, songs.data).filter((r) => !q || norm(`${r.title} ${r.artist} ${r.album}`).includes(q));
    return groupsOf(rows, sortBy);
  }, [likes.data, songs.data, sortBy, filter]);

  if (!lib) return <EmptyState title="Library" detail="Your BitChord Likes are shown in the Mac app." />;
  const total = groups.reduce((n, g) => n + g.rows.length, 0);
  return (
    <>
      <PageHeader title="Library" />
      <div className="mx-(--body-gutter) mt-3 flex flex-wrap items-center gap-2">
        {(['artist', 'album', 'year', 'added'] as const).map((s) => (
          <Pill key={s} active={sortBy === s} onClick={() => setSortBy(s)}>
            {{ artist: 'Album by artist', album: 'Album', year: 'Year', added: 'Recently liked' }[s]}
          </Pill>
        ))}
        <input
          type="search"
          value={filter}
          onChange={(e) => setFilter(e.target.value)}
          placeholder="Filter"
          className="ms-auto h-8 w-56 rounded-full bg-quinary px-3.5 type-body-reduced text-primary outline-none"
        />
      </div>
      <p className="mx-(--body-gutter) mt-2 type-body-reduced text-secondary">
        {total.toLocaleString()} liked songs · {groups.length.toLocaleString()} albums · click an album to see all of it
      </p>
      {likes.data && !likes.data.length && (
        <EmptyState
          title="No likes yet"
          detail="Your YouTube Music likes are added here once you sign in, and songs you like in BitChord on the phone or the Mac join them."
        />
      )}
      <div className="mx-(--body-gutter) mt-4 mb-12 border-t border-[rgba(127,127,127,.18)]">
        {groups.map((g) => (
          <AlbumBlock
            key={g.key}
            group={g}
            showCover={g.rows.length >= threshold}
            open={open.has(g.key)}
            onToggle={() =>
              setOpen((prev) => {
                const next = new Set(prev);
                if (next.has(g.key)) next.delete(g.key);
                else next.add(g.key);
                return next;
              })
            }
            songs={songs.data ?? []}
          />
        ))}
      </div>
    </>
  );
}

function AlbumBlock({ group, showCover, open, onToggle, songs }: { group: Group; showCover: boolean; open: boolean; onToggle: () => void; songs: LibSong[] }) {
  const ctx = group.rows.find((r) => r.own)?.own?.p;
  const cover = ctx ? coverUrl(ctx) : null;
  return (
    <section className="grid grid-cols-[minmax(150px,230px)_minmax(0,1fr)] gap-x-4 border-b border-[rgba(127,127,127,.18)] py-2">
      <button type="button" onClick={onToggle} className="flex flex-col items-start gap-1.5 self-start pt-1 text-start" title="Show the whole album">
        {showCover && <LibImage src={cover ?? ytCover(group)} className="w-full max-w-[200px] shadow-sm" />}
        <span className="flex w-full items-start gap-1 type-body-emphasized text-primary">
          <span className="line-clamp-2 min-w-0 flex-1">{group.album}</span>
          {open ? <ChevronUp size={16} className="mt-0.5 shrink-0" /> : <ChevronDown size={16} className="mt-0.5 shrink-0 opacity-60" />}
        </span>
        <span className="line-clamp-1 type-body-reduced text-secondary">
          {group.artist}
          {group.year ? ` · ${group.year}` : ''}
        </span>
      </button>
      <div className="min-w-0">{open ? <Extended group={group} songs={songs} /> : <Rows group={group} />}</div>
    </section>
  );
}

/** A thumbnail for a group with no own file: the first row's YouTube Music art, when the row has a video id. */
const ytCover = (g: Group) => {
  const id = g.rows.find((r) => r.videoId)?.videoId;
  return id ? `https://i.ytimg.com/vi/${id}/hqdefault.jpg` : null;
};

function unlike(row: { like?: Like; key?: string }) {
  if (!row.like) return;
  void lib!.like([{ op: 'unlike', key: row.like.key }]).then((list) => queryClient.setQueryData(libKeys.likes, list));
}

function Rows({ group }: { group: Group }) {
  const playingKey = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const tracks = group.rows.map((r) => trackOf(r, null));
  const play = (i: number) => playList(tracks, i, { source: { title: group.album, type: 'album' } });
  return (
    <>
      {group.rows.map((r, i) => (
        <SongLine
          key={r.key}
          index={r.track ?? i + 1}
          title={r.title}
          own={!!r.own}
          liked
          onLike={() => unlike(r)}
          duration={r.duration}
          artist={r.artist}
          album={r.album}
          genre={r.genre}
          year={r.year}
          current={playingKey === tracks[i]!.videoId}
          onPlay={() => play(i)}
        />
      ))}
    </>
  );
}

/** The whole album: YouTube Music's tracklist, joined with your files and likes; your files not on YouTube Music are added. */
function Extended({ group, songs }: { group: Group; songs: LibSong[] }) {
  const playingKey = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const album = useQuery({
    queryKey: ['biblioteca', 'ytm-album', group.key],
    staleTime: 60 * 60_000,
    queryFn: async () => {
      let videoId = group.rows.find((r) => r.videoId)?.videoId ?? null;
      if (!videoId) videoId = (await searchSongs(`${group.rows[0]!.title} ${group.artist}`))[0]?.videoId ?? null;
      if (!videoId) return null;
      const linked = await fetchTrackLinks(videoId);
      const id = linked?.album?.id;
      return id ? fetchAlbum(id) : null;
    },
  });
  // Your files of this album, liked or not.
  const owned = useMemo(
    () => songs.filter((s) => s.l && norm(s.l) === norm(group.album) && norm(s.aa ?? s.a ?? '') === norm(group.artist)),
    [songs, group],
  );

  if (album.isLoading) return <p className="py-3 type-body-reduced text-secondary">Looking for the whole album on YouTube Music…</p>;

  const likedY = new Set(group.rows.flatMap((r) => r.like.y ?? []));
  const likedTitles = new Set(group.rows.map((r) => norm(r.title)));
  const ownByY = new Map<string, LibSong>();
  for (const s of owned) for (const y of s.y) ownByY.set(y, s);
  const ownByTitle = new Map(owned.map((s) => [norm(s.t ?? ''), s]));
  type Line = { track: Track; own: LibSong | null; liked: boolean; like?: Like; artist: string; index: number };
  const lines: Line[] = [];
  const usedOwn = new Set<string>();
  for (const [i, t] of (album.data?.tracks ?? []).entries()) {
    const own = ownByY.get(t.videoId) ?? ownByTitle.get(norm(t.title)) ?? null;
    if (own) usedOwn.add(own.p);
    const liked = likedY.has(t.videoId) || likedTitles.has(norm(t.title));
    lines.push({
      track: own ? libTrack(own.p, songTags(own)) : { ...t, thumbnail: t.thumbnail ?? album.data?.thumbnail ?? null },
      own,
      liked,
      like: group.rows.find((r) => (r.like.y ?? []).includes(t.videoId) || norm(r.title) === norm(t.title))?.like,
      artist: t.artists.map((a) => a.name).join(', ') || group.artist,
      index: t.index ?? i + 1,
    });
  }
  for (const s of owned) {
    if (usedOwn.has(s.p)) continue;
    lines.push({
      track: libTrack(s.p, songTags(s)),
      own: s,
      liked: likedTitles.has(norm(s.t ?? '')),
      artist: s.a ?? group.artist,
      index: s.n ?? lines.length + 1,
    });
  }
  // Liked songs that matched nothing above stay visible too.
  for (const r of group.rows) {
    if (lines.some((l) => l.liked && norm(l.track.title) === norm(r.title))) continue;
    lines.push({ track: trackOf(r, null), own: r.own, liked: true, like: r.like, artist: r.artist, index: r.track ?? lines.length + 1 });
  }
  const tracks = lines.map((l) => l.track);
  const play = (i: number) => playList(tracks, i, { source: { title: group.album, type: 'album', id: album.data?.id ?? null } });
  return (
    <>
      {!album.data && <p className="py-2 type-body-reduced text-secondary">This album isn't on YouTube Music; showing your own files.</p>}
      {lines.map((l, i) => (
        <SongLine
          key={`${l.track.videoId}-${i}`}
          index={l.index}
          title={l.track.title}
          own={!!l.own}
          liked={l.liked}
          onLike={
            l.liked
              ? () => unlike({ like: l.like })
              : () =>
                  void lib!
                    .like([{ op: 'like', f: l.own?.p, y: l.own ? (l.own.y[0] ?? undefined) : l.track.videoId, t: l.track.title, a: l.artist, l: group.album }])
                    .then((list) => queryClient.setQueryData(libKeys.likes, list))
          }
          duration={l.track.durationSec}
          artist={l.artist}
          album={group.album}
          genre={l.own?.g ?? null}
          year={l.own?.yr ?? group.year}
          current={playingKey === l.track.videoId || (!!l.own && playingKey === libKey(l.own.p))}
          dim={!l.liked}
          onPlay={() => play(i)}
        />
      ))}
    </>
  );
}

function SongLine(p: {
  index: number;
  title: string;
  own: boolean;
  liked: boolean;
  onLike: () => void;
  duration: number | null | undefined;
  artist: string;
  album: string;
  genre: string | null;
  year: number | null;
  current: boolean;
  dim?: boolean;
  onPlay: () => void;
}) {
  return (
    <div
      role="button"
      tabIndex={0}
      onDoubleClick={p.onPlay}
      onKeyDown={(e) => e.key === 'Enter' && p.onPlay()}
      className={`${songGrid} group h-9 rounded-[6px] px-2 type-body hover:bg-quinary odd:bg-[color-mix(in_srgb,var(--systemPrimary)_3%,transparent)] ${p.current ? 'text-[var(--keyColor)]' : p.dim ? 'text-secondary' : 'text-primary'}`}
    >
      <span className="text-end text-secondary tabular-nums">{p.index}</span>
      <span className="flex min-w-0 items-center gap-1.5">
        <span className="truncate">{p.title}</span>
        <button
          type="button"
          title={p.liked ? 'Remove from BitChord Likes' : 'Add to BitChord Likes'}
          onClick={(e) => {
            e.stopPropagation();
            p.onLike();
          }}
          className={`shrink-0 ${p.liked ? 'text-[var(--keyColor)] opacity-80' : 'opacity-0 group-hover:opacity-60'}`}
        >
          <Heart size={13} fill={p.liked ? 'currentColor' : 'none'} />
        </button>
      </span>
      <span>{p.own && <CloudMark />}</span>
      <span className="text-end text-secondary tabular-nums">{formatDuration(p.duration)}</span>
      <span className="truncate text-secondary">{p.artist}</span>
      <span className="truncate text-secondary">{p.album}</span>
      <span className="truncate text-secondary">{p.genre ?? ''}</span>
      <span className="text-secondary tabular-nums">{p.year ?? ''}</span>
    </div>
  );
}
