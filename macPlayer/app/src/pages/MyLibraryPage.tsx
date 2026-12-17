import { useQuery } from '@tanstack/react-query';
import { useVirtualizer } from '@tanstack/react-virtual';
import { ChevronDown, ChevronUp, Cloud, Heart } from 'lucide-react';
import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type MouseEvent, type ReactNode } from 'react';
import { useNavigate } from 'react-router';
import { EmptyState } from '@/components/music/States';
import { PlayingIndicator } from '@/components/music/PlayingIndicator';
import { playList } from '@/components/music/play';
import { fetchAlbum, fetchTrackLinks, findArtistPageId, searchSongs } from '@/data/music/api';
import type { Track } from '@/data/music/types';
import {
  catalogImage,
  catalogUrl,
  coverUrl,
  folderCoverUrl,
  lib,
  libKey,
  libKeys,
  libTrack,
  parentOf,
  songTags,
  useLibSettings,
  useLibSongs,
  useLikes,
  type LibSeries,
  type LibSong,
  type Like,
} from '@/biblioteca/api';
import { filterGroups, libraryRows, norm, primaryArtist, sameRecording, sectionLabel, type Group, type Row, type SortBy } from '@/biblioteca/libraryModel';
import { playsOf, usePlaysVersion } from '@/biblioteca/plays';
import { CloudMark, formatDuration, LibImage, Pill } from '@/biblioteca/ui';
import { queryClient } from '@/lib/queryClient';
import { usePlayer } from '@/state/player';
import { collectionHref } from '@/pages/CollectionPage';

/**
 * BitChord Audio: Library, the iTunes "album by artist" view of BitChord Likes.
 *
 * Only liked songs show. Songs of a series (catalog/folders.json) are nested in
 * one block per series, by section (Openings, Endings, Movies…), sorted among
 * the artists by the series' name. An album with fewer songs than the setting
 * shows a small cover; expanding it (the whole album from YouTube Music) shows
 * the big one. One click plays. The top bar (sort, search, columns) stays while
 * scrolling; the columns can be resized like iTunes'; an A–Z index jumps to a
 * letter. Only the blocks on screen are drawn, so thousands of likes stay light.
 */

// ── Data: biblioteca/libraryModel.ts ─────────────────────────────────────────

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
        thumbnail: r.videoId ? `https://i.ytimg.com/vi/${r.videoId}/hqdefault.jpg` : null,
        index: r.track,
        plays: null,
      };

/** The letter a group is filed under in the A–Z index. */
const letterOf = (s: string) => {
  const c = s.normalize('NFD').replace(/[̀-ͯ]/g, '').trim().charAt(0).toUpperCase();
  return c >= 'A' && c <= 'Z' ? c : '#';
};
const LETTERS = ['#', ...'ABCDEFGHIJKLMNOPQRSTUVWXYZ'];

// ── Columns (resizable, kept on this Mac) ────────────────────────────────────

type ColumnId = 'n' | 'title' | 'cloud' | 'time' | 'artist' | 'album' | 'year' | 'genre' | 'plays';
const COLUMNS: { id: ColumnId; label: ReactNode; resizable: boolean; align?: 'end' | 'center' }[] = [
  { id: 'n', label: '', resizable: false, align: 'end' },
  { id: 'title', label: 'Title', resizable: true },
  { id: 'cloud', label: <Cloud size={14} strokeWidth={2} aria-label="In your pCloud" />, resizable: false, align: 'center' },
  { id: 'time', label: 'Time', resizable: true, align: 'end' },
  { id: 'artist', label: 'Artist', resizable: true },
  { id: 'album', label: 'Album', resizable: true },
  { id: 'year', label: 'Year', resizable: true, align: 'end' },
  { id: 'genre', label: 'Genre', resizable: true },
  { id: 'plays', label: 'Plays', resizable: true, align: 'end' },
];
const DEFAULT_WIDTHS: Record<ColumnId, number> = { n: 34, title: 230, cloud: 28, time: 52, artist: 140, album: 170, year: 48, genre: 90, plays: 52 };
const WIDTHS_KEY = 'bitchord.library.columns.v3';
const ALBUM_COLUMN = 210;

function useColumnWidths() {
  const [widths, setWidths] = useState<Record<ColumnId, number>>(() => {
    try {
      return { ...DEFAULT_WIDTHS, ...(JSON.parse(localStorage.getItem(WIDTHS_KEY) ?? '{}') as Partial<Record<ColumnId, number>>) };
    } catch {
      return DEFAULT_WIDTHS;
    }
  });
  const set = useCallback((id: ColumnId, width: number) => {
    setWidths((prev) => {
      const next = { ...prev, [id]: Math.max(40, Math.min(800, Math.round(width))) };
      localStorage.setItem(WIDTHS_KEY, JSON.stringify(next));
      return next;
    });
  }, []);
  // Fixed widths, as iTunes: what's left over stays empty at the end.
  const template = `${COLUMNS.map((c) => `${widths[c.id]}px`).join(' ')} minmax(0,1fr)`;
  return { widths, set, template };
}

// ── Page ─────────────────────────────────────────────────────────────────────

export default function MyLibraryPage() {
  const likes = useLikes();
  const songs = useLibSongs();
  const settings = useLibSettings();
  const [sortBy, setSortBy] = useState<SortBy>('artist');
  const [filter, setFilter] = useState('');
  const [open, setOpen] = useState<Set<string>>(new Set());
  const threshold = settings.data?.coverThreshold ?? 3;
  const columns = useColumnWidths();

  // Liked songs outside the series folders (YouTube Music likes, files elsewhere) that belong to a series.
  const extraSeries = useQuery({
    queryKey: ['biblioteca', 'series-for', likes.dataUpdatedAt, songs.dataUpdatedAt],
    enabled: !!likes.data && !!songs.data,
    staleTime: Infinity,
    queryFn: () => {
      const rows = libraryRows(likes.data!, songs.data!, {}).filter((r) => !r.series);
      return lib!.seriesFor(rows.map((r) => ({ key: r.key, y: r.own?.y.length ? r.own.y : (r.like.y ?? []), album: r.album, artist: r.artist, own: !!r.own })));
    },
  });

  // BitChord Audio: the mapped albums (releases/albums/) of the artists you like, read when this page opens:
  // their whole tracklists fold your likes into as few, as complete releases as possible.
  const mapped = useQuery({
    queryKey: ['biblioteca', 'artist-albums', likes.dataUpdatedAt],
    enabled: !!likes.data && !!lib?.artistAlbums,
    staleTime: 10 * 60_000,
    queryFn: () => lib!.artistAlbums!([...new Set(likes.data!.map((l) => l.a).filter((a): a is string => !!a))]),
  });

  const rows = useMemo(
    () => (likes.data && songs.data ? libraryRows(likes.data, songs.data, extraSeries.data ?? {}, mapped.data ?? []) : []),
    [likes.data, songs.data, extraSeries.data, mapped.data],
  );
  const groups = useMemo(() => {
    return filterGroups(rows, sortBy, filter);
  }, [rows, sortBy, filter]);

  // The page's scroll container shows its scroll bar here (the app hides them elsewhere).
  const [scrollElement, setScrollElement] = useState<HTMLElement | null>(null);
  useEffect(() => {
    const el = document.getElementById('scrollable-page');
    el?.classList.add('bc-scrollbar');
    setScrollElement(el);
    return () => el?.classList.remove('bc-scrollbar');
  }, []);

  const header = useRef<HTMLDivElement>(null);
  const list = useRef<HTMLDivElement>(null);
  const [headerHeight, setHeaderHeight] = useState(150);
  const [listTop, setListTop] = useState(0);
  useLayoutEffect(() => {
    const measure = () => {
      setHeaderHeight(header.current?.offsetHeight ?? 150);
      setListTop(list.current?.offsetTop ?? 0);
    };
    measure();
    const observer = new ResizeObserver(measure);
    if (header.current) observer.observe(header.current);
    return () => observer.disconnect();
  }, [likes.data, songs.data]);

  const virtualizer = useVirtualizer({
    count: groups.length,
    getScrollElement: () => scrollElement,
    estimateSize: (i) => {
      const g = groups[i]!;
      return groupHeight(g, open.has(g.key), g.rows.length < threshold) + (open.has(g.key) && g.kind === 'album' ? 400 : 0);
    },
    overscan: 4,
    scrollMargin: listTop,
    scrollPaddingStart: headerHeight,
    getItemKey: (i) => groups[i]!.key,
  });
  // An album opening or closing above the top of the window must not move what you're looking at.
  virtualizer.shouldAdjustScrollPositionOnItemSizeChange = () => false;
  // The sizes are worked out (groupHeight): when what they depend on changes, they're worked out again.
  useEffect(() => virtualizer.measure(), [virtualizer, groups, open, threshold]);

  const letters = useMemo(() => {
    const first = new Map<string, number>();
    if (sortBy === 'artist' || sortBy === 'album') {
      groups.forEach((g, i) => {
        const letter = letterOf(sortBy === 'album' ? g.title : g.artist);
        if (!first.has(letter)) first.set(letter, i);
      });
    }
    return first;
  }, [groups, sortBy]);

  const toggle = useCallback(
    (key: string) =>
      setOpen((prev) => {
        const next = new Set(prev);
        if (next.has(key)) next.delete(key);
        else next.add(key);
        return next;
      }),
    [],
  );

  if (!lib) return <EmptyState title="Library" detail="Your BitChord Likes are shown in the Mac app." />;
  const total = groups.reduce((n, g) => n + g.rows.length, 0);
  const items = virtualizer.getVirtualItems();

  return (
    <div className="relative">
      <div
        ref={header}
        className="sticky top-0 z-(--z-default) bg-[color-mix(in_srgb,var(--pageBG)_92%,transparent)] px-(--body-gutter) pt-6 backdrop-blur-xl"
      >
        <div className="flex flex-wrap items-center gap-2">
          <h1 className="me-3 type-header-emphasized text-primary">Library</h1>
          {(['artist', 'album', 'year', 'added'] as const).map((s) => (
            <Pill key={s} active={sortBy === s} onClick={() => setSortBy(s)}>
              {{ artist: 'Album by artist', album: 'Album', year: 'Year', added: 'Recently liked' }[s]}
            </Pill>
          ))}
          <input
            type="search"
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
            placeholder="Search your likes"
            className="ms-auto h-8 w-64 rounded-full border-0 bg-quinary px-3.5 type-body-reduced text-primary outline-none focus:ring-2 focus:ring-(--keyColor)"
          />
        </div>
        <p className="mt-1.5 type-callout text-secondary">
          {total.toLocaleString()} liked songs · {groups.length.toLocaleString()} albums and series
        </p>
        <ColumnHeader columns={columns} />
      </div>

      {likes.data && !likes.data.length && (
        <EmptyState
          title="No likes yet"
          detail="Your YouTube Music likes are added here once you sign in, and songs you like in BitChord on the phone or the Mac join them."
        />
      )}

      <div ref={list} className="mx-(--body-gutter) mb-12" style={{ height: virtualizer.getTotalSize(), position: 'relative' }}>
        {items.map((item) => {
          const g = groups[item.index]!;
          return (
            <div
              key={item.key}
              data-index={item.index}
              ref={open.has(g.key) && g.kind === 'album' ? virtualizer.measureElement : undefined}
              style={{ position: 'absolute', top: 0, left: 0, width: '100%', transform: `translateY(${item.start - listTop}px)` }}
            >
              <GroupBlock
                group={g}
                small={g.rows.length < threshold}
                open={open.has(g.key)}
                onToggle={toggle}
                songs={songs.data ?? []}
                template={columns.template}
              />
            </div>
          );
        })}
      </div>

      {letters.size > 0 && scrollElement && (
        <AlphabetIndex
          letters={letters}
          scrollElement={scrollElement}
          top={headerHeight}
          onJump={(i) => virtualizer.scrollToIndex(i, { align: 'start' })}
        />
      )}
    </div>
  );
}

// ── Header with resizable columns ───────────────────────────────────────────

function ColumnHeader({ columns }: { columns: ReturnType<typeof useColumnWidths> }) {
  return (
    <div className="mt-3 grid border-b-[0.5px] border-b-divider" style={{ gridTemplateColumns: `${ALBUM_COLUMN}px minmax(0,1fr)` }}>
      <div className="flex h-8 items-center type-callout-emphasized text-secondary">Album</div>
      <div className="grid h-8 items-center type-callout-emphasized text-secondary" style={{ gridTemplateColumns: columns.template }}>
        {COLUMNS.map((c) => (
          <div
            key={c.id}
            className={`relative flex h-full min-w-0 items-center px-1.5 ${c.align === 'end' ? 'justify-end' : c.align === 'center' ? 'justify-center' : ''}`}
          >
            <span className="truncate">{c.label}</span>
            {c.resizable && <ResizeHandle onResize={(dx, start) => columns.set(c.id, start + dx)} start={columns.widths[c.id]} />}
          </div>
        ))}
        <div />
      </div>
    </div>
  );
}

/** On a column's right edge, as in iTunes: dragging right widens the column. */
function ResizeHandle({ start, onResize }: { start: number; onResize: (dx: number, start: number) => void }) {
  return (
    <span
      role="separator"
      aria-orientation="vertical"
      title="Drag to resize"
      className="absolute inset-y-1 -end-1 z-1 w-2 cursor-col-resize after:absolute after:inset-y-0 after:end-1 after:border-e-[0.5px] after:border-e-divider hover:after:border-e-(--keyColor)"
      onPointerDown={(e) => {
        e.preventDefault();
        e.stopPropagation();
        const x0 = e.clientX;
        const target = e.currentTarget;
        target.setPointerCapture(e.pointerId);
        const move = (ev: PointerEvent) => onResize(ev.clientX - x0, start);
        const up = () => {
          target.removeEventListener('pointermove', move);
          target.removeEventListener('pointerup', up);
        };
        target.addEventListener('pointermove', move);
        target.addEventListener('pointerup', up);
      }}
    />
  );
}

// ── A–Z index ───────────────────────────────────────────────────────────────

function AlphabetIndex({
  letters,
  scrollElement,
  top,
  onJump,
}: {
  letters: Map<string, number>;
  scrollElement: HTMLElement;
  top: number;
  onJump: (index: number) => void;
}) {
  const [shown, setShown] = useState(false);
  const [hover, setHover] = useState(false);
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    const onScroll = () => {
      setShown(true);
      clearTimeout(timer);
      timer = setTimeout(() => setShown(false), 1500);
    };
    scrollElement.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      scrollElement.removeEventListener('scroll', onScroll);
      clearTimeout(timer);
    };
  }, [scrollElement]);
  const jump = (letter: string) => {
    // The letter itself, else the next one that has albums.
    const at = LETTERS.indexOf(letter);
    for (const l of LETTERS.slice(at)) {
      const i = letters.get(l);
      if (i !== undefined) return onJump(i);
    }
  };
  return (
    <nav
      aria-label="Jump to letter"
      onMouseEnter={() => setHover(true)}
      onMouseLeave={() => setHover(false)}
      className={`fixed end-3 z-(--z-default) flex flex-col items-center rounded-full bg-[color-mix(in_srgb,var(--pageBG)_80%,transparent)] px-1 py-1.5 backdrop-blur transition-opacity duration-300 ${shown || hover ? 'opacity-100' : 'opacity-0 hover:opacity-100'}`}
      style={{ top: top + 12, bottom: 'calc(var(--player-pill-height) + var(--player-bottom-offset) + 16px)' }}
    >
      {LETTERS.map((l) => (
        <button
          key={l}
          type="button"
          onClick={() => jump(l)}
          className={`flex-1 px-1 text-[10px] leading-none font-semibold ${letters.has(l) ? 'text-(--keyColor) hover:text-primary' : 'text-tertiary'}`}
        >
          {l}
        </button>
      ))}
    </nav>
  );
}

// ── An album or a series ───────────────────────────────────────────────────

const ROW_HEIGHT = 34;

const SECTION_HEADER = 30;
const LEFT_BIG = 194 + 8 + 44 + 20;
const LEFT_SMALL = 64;

/**
 * A block's height, worked out rather than measured: every part of it has a
 * fixed size, so the list never jumps while scrolling (only an open album,
 * whose length comes from YouTube Music, is measured).
 */
function groupHeight(g: Group, open: boolean, small: boolean): number {
  const right = g.rows.length * ROW_HEIGHT + g.sections.length * SECTION_HEADER;
  const left = open || !small ? LEFT_BIG : LEFT_SMALL;
  return 16 + 1 + Math.max(left, right);
}

/** A series' poster from its catalog page (hero.poster), or null. */
function useSeriesPoster(series: LibSeries | null): string | null {
  const page = useQuery({
    queryKey: ['biblioteca', 'series', series?.type, series?.id],
    enabled: !!lib && !!series,
    staleTime: 30 * 60_000,
    queryFn: async () => {
      const response = await fetch(catalogUrl(`${series!.type}/${series!.id}/page.json`));
      return response.ok ? ((await response.json()) as { hero?: { poster?: string } }) : null;
    },
  });
  return catalogImage(page.data?.hero?.poster) ?? null;
}

const GroupBlock = memo(function GroupBlock({
  group,
  small,
  open,
  onToggle,
  songs,
  template,
}: {
  group: Group;
  small: boolean;
  open: boolean;
  onToggle: (key: string) => void;
  songs: LibSong[];
  template: string;
}) {
  const navigate = useNavigate();
  const ownRow = group.rows.find((r) => r.release ?? r.own);
  const albumFolder = group.rows.find((r) => r.albumFolder)?.albumFolder ?? null;
  const albumCover = group.rows.find((r) => r.albumCover)?.albumCover ?? null;
  const nativeRow = group.rows.find((r) => r.own?.l && norm(r.own.l) === norm(group.title));
  const poster = useSeriesPoster(group.series);
  const cover =
    group.kind === 'series' && group.series
      ? (poster ?? folderCoverUrl(group.series.dir))
      : albumFolder
        ? folderCoverUrl(albumFolder)
        : nativeRow
          ? coverUrl(nativeRow.own!.p)
          : albumCover
            ? albumCover
            : ownRow
              ? coverUrl((ownRow.release ?? ownRow.own)!.p)
              : null;
  const ytId = group.rows.find((r) => r.videoId)?.videoId;
  const src = cover ?? (ytId ? `https://i.ytimg.com/vi/${ytId}/hqdefault.jpg` : null);
  const crop = !cover && !!ytId;
  const big = open || !small;
  const isSeries = group.kind === 'series';
  const openTitle = () => (isSeries && group.series ? navigate(`/series/${group.series.type}/${group.series.id}`) : onToggle(group.key));

  return (
    <section
      className="grid overflow-hidden border-b border-b-divider py-2"
      style={{ gridTemplateColumns: `${ALBUM_COLUMN}px minmax(0,1fr)`, height: open && !isSeries ? undefined : groupHeight(group, false, small) }}
    >
      <div className={`flex min-w-0 pe-4 ${big ? 'flex-col items-start gap-2' : 'items-start gap-2.5'} self-start`}>
        <button
          type="button"
          onClick={openTitle}
          title={isSeries ? 'Open the series page' : open ? 'Show only your likes' : 'Show the whole album'}
          className={`shrink-0 ${big ? 'w-full max-w-[194px]' : 'w-12'}`}
        >
          <LibImage src={src} crop={crop} rounded={big ? 'rounded-[8px]' : 'rounded-[5px]'} className="w-full shadow-sm" />
        </button>
        <div className="flex min-w-0 flex-col">
          <button type="button" onClick={openTitle} className="flex h-[44px] items-start gap-1 overflow-hidden text-start type-body-emphasized text-primary hover:underline">
            <span className="line-clamp-2 min-w-0">{group.title}</span>
            {!isSeries && (open ? <ChevronUp size={15} className="mt-0.5 shrink-0" /> : <ChevronDown size={15} className="mt-0.5 shrink-0 opacity-50" />)}
          </button>
          {isSeries ? (
            <span className="h-[20px] type-callout text-secondary">Series · {group.rows.length} liked</span>
          ) : (
            <span className="line-clamp-1 h-[20px] type-callout text-secondary">
              <ArtistLink name={group.artist} />
              {group.year ? ` · ${group.year}` : ''}
            </span>
          )}
        </div>
      </div>
      <div className="min-w-0">
        {open && !isSeries ? (
          <Extended group={group} songs={songs} template={template} />
        ) : isSeries ? (
          group.sections.map((s) => (
            <div key={s.name}>
              <div className="flex h-[30px] items-end px-1.5 pb-1 type-callout-emphasized text-secondary">{sectionLabel(s.name)}</div>
              <Rows rows={s.rows} all={group.rows} source={group.title} template={template} />
            </div>
          ))
        ) : (
          <Rows rows={group.rows} all={group.rows} source={group.title} template={template} />
        )}
      </div>
    </section>
  );
});

/** An artist's name that opens their page (YouTube Music's, found by exact name), else a search for them. */
function ArtistLink({ name }: { name: string }) {
  const navigate = useNavigate();
  const go = async (e: MouseEvent) => {
    e.stopPropagation();
    const first = name.split(/,| & | feat\.? | x /i)[0]!.replace(/\s*\(.*\)$/, '').trim();
    const id = await queryClient
      .fetchQuery({ queryKey: ['biblioteca', 'artist-id', first], queryFn: () => findArtistPageId(first), staleTime: Infinity })
      .catch(() => null);
    navigate(id ? `/artist/${id}` : `/search?q=${encodeURIComponent(first)}`);
  };
  return (
    <button type="button" onClick={(e) => void go(e)} className="text-inherit hover:text-primary hover:underline">
      {name}
    </button>
  );
}

/** An album's name that opens it: its folder in the Music collection, else its YouTube Music page. */
function AlbumLink({ name, file, videoId }: { name: string; file: string | null; videoId: string | null }) {
  const navigate = useNavigate();
  const go = async (e: MouseEvent) => {
    e.stopPropagation();
    if (file) return navigate(collectionHref(file.slice(0, file.lastIndexOf('/'))));
    if (!videoId) return;
    const id = await queryClient
      .fetchQuery({ queryKey: ['biblioteca', 'album-of', videoId], queryFn: async () => (await fetchTrackLinks(videoId))?.album?.id ?? null, staleTime: Infinity })
      .catch(() => null);
    if (id) navigate(`/album/${id}`);
  };
  return (
    <button type="button" onClick={(e) => void go(e)} className="max-w-full truncate text-start text-inherit hover:text-primary hover:underline">
      {name}
    </button>
  );
}

function unlike(like: Like | undefined) {
  if (!like) return;
  void lib!.like([{ op: 'unlike', key: like.key }]).then((list) => queryClient.setQueryData(libKeys.likes, list));
}

function Rows({ rows, all, source, template }: { rows: Row[]; all: Row[]; source: string; template: string }) {
  usePlaysVersion();
  const playing = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const isPlaying = usePlayer((s) => s.status === 'playing' || s.status === 'buffering');
  const tracks = useMemo(() => all.map((r) => trackOf(r, null)), [all]);
  return (
    <>
      {rows.map((r) => {
        const i = all.indexOf(r);
        const t = tracks[i]!;
        return (
          <SongRow
            key={r.key}
            template={template}
            index={r.track ?? i + 1}
            title={r.title}
            own={!!r.own}
            liked
            onLike={() => unlike(r.like)}
            duration={r.duration}
            artist={r.artist}
            album={r.album}
            albumOf={{ file: r.release?.p ?? null, videoId: r.videoId }}
            year={r.year}
            genre={r.genre}
            plays={playsOf(t.videoId, ...(r.own?.y ?? []), r.videoId !== t.videoId ? r.videoId : null)}
            current={playing === t.videoId || (!!r.videoId && playing === r.videoId)}
            playing={isPlaying}
            onPlay={() => playList(tracks, i, { source: { title: source, type: 'album' } })}
          />
        );
      })}
    </>
  );
}

/**
 * The whole album: the mapped album (releases/albums/: YouTube Music's tracklist with your best file per
 * track) when there is one, else YouTube Music's tracklist found from a song. Every track is matched with
 * your files and your likes by recording (same title and version, length within 4 s; a live take is never
 * the studio one), wherever the file is: a single, a compilation, another folder.
 */
function Extended({ group, songs, template }: { group: Group; songs: LibSong[]; template: string }) {
  usePlaysVersion();
  const playing = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const isPlaying = usePlayer((s) => s.status === 'playing' || s.status === 'buffering');
  const allLikes = useLikes().data ?? [];
  const albumId = group.rows.find((r) => r.albumId)?.albumId ?? null;
  const mappedAlbum = useQuery({
    queryKey: ['biblioteca', 'album-of', albumId],
    enabled: !!albumId && !!lib?.albumOf,
    staleTime: 10 * 60_000,
    queryFn: () => lib!.albumOf!(albumId!),
  });
  const album = useQuery({
    queryKey: ['biblioteca', 'ytm-album', group.key],
    staleTime: 60 * 60_000,
    enabled: !albumId || (mappedAlbum.isFetched && !mappedAlbum.data),
    queryFn: async () => {
      let videoId = group.rows.find((r) => r.videoId)?.videoId ?? null;
      if (!videoId) videoId = (await searchSongs(`${group.rows[0]!.title} ${group.artist}`))[0]?.videoId ?? null;
      if (!videoId) return null;
      const linked = await fetchTrackLinks(videoId);
      const id = linked?.album?.id;
      if (!id) return null;
      const fetched = await fetchAlbum(id);
      if (!fetched) return null;
      // BitChord Audio: never substitute a different album (e.g. a single's song resolving to the full album DAWN instead of Brave Shine).
      const a = norm(fetched.title);
      const b = norm(group.title);
      if (!a || !b || (a !== b && !a.includes(b) && !b.includes(a))) return null;
      return fetched;
    },
  });
  const artist = norm(group.artist);
  // The artist's files anywhere in Biblioteca, and this album's own folder.
  const artistSongs = useMemo(() => songs.filter((s) => norm(primaryArtist(s.aa && !/^varios/i.test(s.aa) ? s.aa : (s.a ?? ''))) === artist), [songs, artist]);
  const owned = useMemo(
    () => artistSongs.filter((s) => (s.l && norm(s.l) === norm(group.title)) || (mappedAlbum.data?.folders ?? []).some((d) => parentOf(s.p) === d)),
    [artistSongs, group.title, mappedAlbum.data],
  );
  const byP = useMemo(() => new Map(songs.map((s) => [s.p, s])), [songs]);

  if (mappedAlbum.isLoading || album.isLoading) return <p className="px-1.5 py-2 type-callout text-secondary">Looking for the whole album…</p>;

  const liveGroup = /\b(live|en directo|en vivo|tour|concert|unplugged)\b/i.test(group.title) ? 'Lives/' : null;
  const source: { videoId: string; title: string; durationSec: number | null; index: number; disc: number; artists: string; f: string | null; thumbnail: string | null }[] = mappedAlbum.data
    ? mappedAlbum.data.tracks.map((t) => ({ videoId: t.y ?? '', title: t.t, durationSec: t.s, index: t.n, disc: t.d || 1, artists: group.artist, f: t.f, thumbnail: mappedAlbum.data!.thumbnail }))
    : (album.data?.tracks ?? []).map((t, i) => ({
        videoId: t.videoId,
        title: t.title,
        durationSec: t.durationSec,
        index: t.index ?? i + 1,
        disc: 1,
        artists: t.artists.map((a) => a.name).join(', ') || group.artist,
        f: null,
        thumbnail: t.thumbnail ?? album.data?.thumbnail ?? null,
      }));
  const ownOf = (videoId: string, title: string, length: number | null, f: string | null): LibSong | null =>
    (f ? byP.get(f) : undefined) ??
    artistSongs.find((s) => videoId && s.y.includes(videoId)) ??
    owned.find((s) => sameRecording(s.t ?? '', s.s, title, length, s.p, liveGroup)) ??
    artistSongs.find((s) => sameRecording(s.t ?? '', s.s, title, length, s.p, liveGroup)) ??
    null;
  const likeOf = (videoId: string | null, title: string, length: number | null, own: LibSong | null): Like | undefined =>
    allLikes.find(
      (l) =>
        (videoId && l.y?.includes(videoId)) ||
        (own && (l.f === own.p || l.y?.some((y) => own.y.includes(y)))) ||
        (!!l.t && norm(primaryArtist(l.a ?? '')) === artist && sameRecording(l.t, l.s ?? null, title, length, l.f, own?.p ?? liveGroup)),
    );
  type Line = { track: Track; own: LibSong | null; liked: boolean; like?: Like; artist: string; index: number; disc: number; y: string | null };
  const lines: Line[] = [];
  const usedOwn = new Set<string>();
  for (const t of source) {
    const own = ownOf(t.videoId, t.title, t.durationSec, t.f);
    if (!own && !t.videoId) continue;
    if (own) usedOwn.add(own.p);
    const like = likeOf(t.videoId || null, t.title, t.durationSec, own);
    lines.push({
      track: own
        ? libTrack(own.p, songTags(own))
        : { videoId: t.videoId, title: t.title, artists: [{ name: t.artists, id: null }], album: { name: group.title, id: albumId }, durationSec: t.durationSec, explicit: false, thumbnail: t.thumbnail, index: t.index, plays: null },
      own,
      liked: !!like,
      like,
      artist: t.artists,
      index: t.index,
      disc: t.disc,
      y: t.videoId || null,
    });
  }
  // Your files of this album that aren't on the release's list.
  for (const s of owned) {
    if (
      usedOwn.has(s.p) ||
      lines.some((l) => sameRecording(l.track.title, l.track.durationSec, s.t ?? '', s.s, l.own?.p ?? liveGroup, s.p)) ||
      lines.some((l) => l.disc === (s.dn ?? 1) && s.n != null && l.index === s.n && (!l.track.durationSec || !s.s || Math.abs(l.track.durationSec - s.s) <= 4))
    ) {
      continue;
    }
    const like = likeOf(s.y[0] ?? null, s.t ?? '', s.s, s);
    lines.push({ track: libTrack(s.p, songTags(s)), own: s, liked: !!like, like, artist: s.a ?? group.artist, index: s.n ?? lines.length + 1, disc: s.dn ?? 1, y: s.y[0] ?? null });
  }
  // Liked songs that matched nothing above stay visible too.
  for (const r of group.rows) {
    if (lines.some((l) => l.liked && l.like?.key === r.like.key)) continue;
    lines.push({ track: trackOf(r, null), own: r.own, liked: true, like: r.like, artist: r.artist, index: r.track ?? lines.length + 1, disc: r.disc ?? 1, y: r.videoId });
  }
  lines.sort((a, b) => a.disc - b.disc || a.index - b.index);
  const tracks = lines.map((l) => l.track);
  return (
    <>
      {!mappedAlbum.data && !album.data && <p className="px-1.5 py-1.5 type-callout text-secondary">This album isn't on YouTube Music; showing your own files.</p>}
      {lines.map((l, i) => (
        <SongRow
          key={`${l.track.videoId}-${i}`}
          template={template}
          index={l.index}
          title={l.track.title}
          own={!!l.own}
          liked={l.liked}
          onLike={
            l.liked
              ? () => unlike(l.like)
              : () =>
                  void lib!
                    .like([{ op: 'like', f: l.own?.p, y: l.own ? (l.own.y[0] ?? undefined) : l.track.videoId, t: l.track.title, a: l.artist, l: group.title }])
                    .then((list) => queryClient.setQueryData(libKeys.likes, list))
          }
          duration={l.track.durationSec}
          artist={l.artist}
          album={group.title}
          albumOf={{ file: l.own?.p ?? null, videoId: l.y }}
          year={l.own?.yr ?? group.year}
          genre={l.own?.g ?? null}
          plays={playsOf(l.track.videoId, l.y)}
          current={playing === l.track.videoId || (!!l.own && playing === libKey(l.own.p)) || (!!l.y && playing === l.y)}
          playing={isPlaying}
          dim={!l.liked}
          onPlay={() => playList(tracks, i, { source: { title: group.title, type: 'album', id: albumId ?? album.data?.id ?? null } })}
        />
      ))}
    </>
  );
}

// ── A song ────────────────────────────────────────────────────────────────

/** The app's track row (hairline, hover fill, playing bars) in the Library's columns. One click plays. */
const rowClass = [
  'group/row relative grid cursor-default items-center rounded-row type-body select-none',
  'hover:bg-tracklist-hover data-current:bg-[color-mix(in_srgb,var(--systemPrimary)_12%,transparent)]',
  'before:pointer-events-none before:absolute before:inset-x-0 before:top-0 before:border-t-[0.5px] before:border-t-divider',
  'first:before:border-t-transparent hover:before:border-t-transparent data-current:before:border-t-transparent [&:hover+&]:before:border-t-transparent [&[data-current]+&]:before:border-t-transparent',
].join(' ');

const SongRow = memo(function SongRow(p: {
  template: string;
  index: number;
  title: string;
  own: boolean;
  liked: boolean;
  onLike: () => void;
  duration: number | null | undefined;
  artist: string;
  album: string;
  albumOf: { file: string | null; videoId: string | null };
  year: number | null;
  genre: string | null;
  plays: number;
  current: boolean;
  playing: boolean;
  dim?: boolean;
  onPlay: () => void;
}) {
  const cell = 'flex h-full min-w-0 items-center px-1.5';
  const togglePlay = usePlayer((s) => s.togglePlay);
  return (
    <div
      role="row"
      tabIndex={0}
      data-current={p.current || undefined}
      onClick={() => (p.current ? togglePlay() : p.onPlay())}
      onKeyDown={(e) => e.key === 'Enter' && p.onPlay()}
      style={{ gridTemplateColumns: p.template, height: ROW_HEIGHT }}
      className={`${rowClass} ${p.dim ? 'text-secondary' : 'text-primary'}`}
    >
      <span className={`${cell} justify-end text-secondary tabular-nums`}>
        {p.current ? <PlayingIndicator playing={p.playing} plate={false} className="text-primary" /> : p.index}
      </span>
      <span className={`${cell} gap-1.5`}>
        <span className={`truncate ${p.current ? 'text-(--keyColor)' : ''}`}>{p.title}</span>
        <button
          type="button"
          title={p.liked ? 'Remove from BitChord Likes' : 'Add to BitChord Likes'}
          onClick={(e) => {
            e.stopPropagation();
            p.onLike();
          }}
          className={`shrink-0 ${p.liked ? 'text-(--keyColor)' : 'text-secondary opacity-0 group-hover/row:opacity-70'}`}
        >
          <Heart size={13} fill={p.liked ? 'currentColor' : 'none'} />
        </button>
      </span>
      <span className={`${cell} justify-center`}>{p.own && <CloudMark />}</span>
      <span className={`${cell} justify-end text-secondary tabular-nums`}>{formatDuration(p.duration)}</span>
      <span className={`${cell} text-secondary`}>
        <span className="truncate">
          <ArtistLink name={p.artist} />
        </span>
      </span>
      <span className={`${cell} text-secondary`}>
        <span className="truncate">
          <AlbumLink name={p.album} {...p.albumOf} />
        </span>
      </span>
      <span className={`${cell} justify-end text-secondary tabular-nums`}>{p.year ?? ''}</span>
      <span className={`${cell} text-secondary`}>
        <span className="truncate">{p.genre ?? ''}</span>
      </span>
      <span className={`${cell} justify-end text-secondary tabular-nums`}>{p.plays || ''}</span>
      <span />
    </div>
  );
});
