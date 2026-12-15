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
  coverUrl,
  folderCoverUrl,
  lib,
  libKey,
  libKeys,
  libTrack,
  songTags,
  useLibSettings,
  useLibSongs,
  useLikes,
  type LibSeries,
  type LibSong,
  type Like,
} from '@/biblioteca/api';
import { playsOf, usePlaysVersion } from '@/biblioteca/plays';
import { CloudMark, formatDuration, LibImage, Pill } from '@/biblioteca/ui';
import { queryClient } from '@/lib/queryClient';
import { usePlayer } from '@/state/player';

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

// ── Data ────────────────────────────────────────────────────────────────────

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
  series: LibSeries | null;
  like: Like;
}

interface Group {
  key: string;
  kind: 'album' | 'series';
  title: string;
  /** The album's artist; for a series, its name. What the list is sorted by. */
  artist: string;
  year: number | null;
  rows: Row[];
  /** A series' songs by section, in the order of SECTION_ORDER. */
  sections: { name: string; rows: Row[] }[];
  series: LibSeries | null;
}

type SortBy = 'artist' | 'album' | 'year' | 'added';

const norm = (s: string) => s.normalize('NFKC').toLowerCase().replace(/\(.*?\)|\[.*?\]/g, '').replace(/[^\p{L}\p{N}]+/gu, '');
const cmp = (a: string, b: string) => a.localeCompare(b, undefined, { sensitivity: 'base', numeric: true });

/** Biblioteca's section folders, in the order a series page shows them, with their names here. */
const SECTION_ORDER: [string, string][] = [
  ['Openings', 'Openings'],
  ['Endings', 'Endings'],
  ['Películas', 'Movies'],
  ['Singles', 'Singles'],
  ['Character songs', 'Character songs'],
  ['Soundtracks', 'Soundtracks'],
  ['Canciones en español', 'Spanish songs'],
  ['Canciones en inglés', 'English songs'],
  ['Videojuegos', 'Video games'],
  ['Recopilatories', 'Compilations'],
  ['Other', 'Other'],
];
const sectionRank = (name: string) => {
  const i = SECTION_ORDER.findIndex(([folder]) => folder.toLowerCase() === name.toLowerCase());
  return i < 0 ? SECTION_ORDER.length - 1.5 : i;
};
const sectionLabel = (name: string) => SECTION_ORDER.find(([folder]) => folder.toLowerCase() === name.toLowerCase())?.[1] ?? name;

function rowsOf(likes: Like[], songs: LibSong[], extra: Record<string, LibSeries> = {}): Row[] {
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
      series: own?.sr ?? extra[like.key] ?? null,
      like,
    };
  });
}

const byTrack = (a: Row, b: Row) =>
  (a.year ?? 9999) - (b.year ?? 9999) || (a.disc ?? 1) - (b.disc ?? 1) || (a.track ?? 999) - (b.track ?? 999) || cmp(a.title, b.title);

function groupsOf(rows: Row[], sortBy: SortBy): Group[] {
  const map = new Map<string, Group>();
  for (const r of rows) {
    const key = r.series ? `series:${r.series.type}/${r.series.id}` : `${norm(r.albumArtist)}|${norm(r.album)}`;
    let g = map.get(key);
    if (!g) {
      g = r.series
        ? { key, kind: 'series', title: r.series.name, artist: r.series.name, year: null, rows: [], sections: [], series: r.series }
        : { key, kind: 'album', title: r.album, artist: r.albumArtist, year: r.year, rows: [], sections: [], series: null };
      map.set(key, g);
    }
    g.rows.push(r);
    if (g.kind === 'album') g.year ??= r.year;
  }
  const groups = [...map.values()];
  for (const g of groups) {
    if (g.kind === 'series') {
      const sections = new Map<string, Row[]>();
      for (const r of g.rows) {
        const name = r.series?.section ?? 'Other';
        sections.set(name, [...(sections.get(name) ?? []), r]);
      }
      g.sections = [...sections]
        .sort(([a], [b]) => sectionRank(a) - sectionRank(b) || cmp(a, b))
        .map(([name, list]) => ({ name, rows: list.sort(byTrack) }));
      g.rows = g.sections.flatMap((s) => s.rows);
    } else {
      g.rows.sort((a, b) => (a.disc ?? 1) - (b.disc ?? 1) || (a.track ?? 999) - (b.track ?? 999) || cmp(a.title, b.title));
    }
  }
  const newest = (g: Group) => Math.max(...g.rows.map((r) => r.like.at));
  groups.sort((a, b) => {
    if (sortBy === 'album') return cmp(a.title, b.title);
    if (sortBy === 'year') return (b.year ?? 0) - (a.year ?? 0) || cmp(a.artist, b.artist);
    if (sortBy === 'added') return newest(b) - newest(a);
    return cmp(a.artist, b.artist) || (a.year ?? 9999) - (b.year ?? 9999) || cmp(a.title, b.title);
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

type ColumnId = 'n' | 'title' | 'cloud' | 'time' | 'artist' | 'album' | 'genre' | 'plays';
const COLUMNS: { id: ColumnId; label: ReactNode; resizable: boolean; align?: 'end' | 'center' }[] = [
  { id: 'n', label: '', resizable: false, align: 'end' },
  { id: 'title', label: 'Title', resizable: true },
  { id: 'cloud', label: <Cloud size={14} strokeWidth={2} aria-label="In your pCloud" />, resizable: false, align: 'center' },
  { id: 'time', label: 'Time', resizable: true, align: 'end' },
  { id: 'artist', label: 'Artist', resizable: true },
  { id: 'album', label: 'Album', resizable: true },
  { id: 'genre', label: 'Genre', resizable: true },
  { id: 'plays', label: 'Plays', resizable: true, align: 'end' },
];
const DEFAULT_WIDTHS: Record<ColumnId, number> = { n: 34, title: 300, cloud: 28, time: 56, artist: 160, album: 190, genre: 100, plays: 60 };
const WIDTHS_KEY = 'bitchord.library.columns.v2';
const ALBUM_COLUMN = 230;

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
      const rows = rowsOf(likes.data!, songs.data!).filter((r) => !r.series);
      return lib!.seriesFor(rows.map((r) => ({ key: r.key, y: r.own?.y.length ? r.own.y : (r.like.y ?? []), album: r.album })));
    },
  });

  const groups = useMemo(() => {
    if (!likes.data || !songs.data) return [];
    const q = norm(filter);
    const rows = rowsOf(likes.data, songs.data, extraSeries.data).filter(
      (r) => !q || norm(`${r.title} ${r.artist} ${r.album} ${r.series?.name ?? ''}`).includes(q),
    );
    return groupsOf(rows, sortBy);
  }, [likes.data, songs.data, extraSeries.data, sortBy, filter]);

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
      const rows = g.rows.length + g.sections.length;
      const cover = open.has(g.key) || g.rows.length >= threshold ? ALBUM_COLUMN + 60 : 70;
      return Math.max(cover, rows * ROW_HEIGHT) + 17;
    },
    overscan: 4,
    scrollMargin: listTop,
    scrollPaddingStart: headerHeight,
    getItemKey: (i) => groups[i]!.key,
  });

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
              ref={virtualizer.measureElement}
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
  const ownRow = group.rows.find((r) => r.own);
  const cover =
    group.kind === 'series' && group.series
      ? folderCoverUrl(group.series.dir)
      : ownRow?.own
        ? coverUrl(ownRow.own.p)
        : null;
  const ytId = group.rows.find((r) => r.videoId)?.videoId;
  const src = cover ?? (ytId ? `https://i.ytimg.com/vi/${ytId}/hqdefault.jpg` : null);
  const crop = !cover && !!ytId;
  const big = open || !small;
  const isSeries = group.kind === 'series';
  const openTitle = () => (isSeries && group.series ? navigate(`/series/${group.series.type}/${group.series.id}`) : onToggle(group.key));

  return (
    <section className="grid border-b-[0.5px] border-b-divider py-2" style={{ gridTemplateColumns: `${ALBUM_COLUMN}px minmax(0,1fr)` }}>
      <div className={`flex min-w-0 pe-4 ${big ? 'flex-col items-start gap-2' : 'items-center gap-2.5'} self-start pt-0.5`}>
        <button
          type="button"
          onClick={openTitle}
          title={isSeries ? 'Open the series page' : open ? 'Show only your likes' : 'Show the whole album'}
          className={`shrink-0 ${big ? 'w-full max-w-[200px]' : 'w-12'}`}
        >
          <LibImage src={src} crop={crop} rounded={big ? 'rounded-[8px]' : 'rounded-[5px]'} className="w-full shadow-sm" />
        </button>
        <div className="flex min-w-0 flex-col">
          <button type="button" onClick={openTitle} className="flex items-start gap-1 text-start type-body-emphasized text-primary hover:underline">
            <span className="line-clamp-2 min-w-0">{group.title}</span>
            {!isSeries && (open ? <ChevronUp size={15} className="mt-0.5 shrink-0" /> : <ChevronDown size={15} className="mt-0.5 shrink-0 opacity-50" />)}
          </button>
          {isSeries ? (
            <span className="type-callout text-secondary">Series · {group.rows.length} liked</span>
          ) : (
            <span className="line-clamp-1 type-callout text-secondary">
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

/** The whole album: YouTube Music's tracklist, joined with your files and likes; your files not on YouTube Music are added. */
function Extended({ group, songs, template }: { group: Group; songs: LibSong[]; template: string }) {
  usePlaysVersion();
  const playing = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const isPlaying = usePlayer((s) => s.status === 'playing' || s.status === 'buffering');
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
    () => songs.filter((s) => s.l && norm(s.l) === norm(group.title) && norm(s.aa ?? s.a ?? '') === norm(group.artist)),
    [songs, group],
  );

  if (album.isLoading) return <p className="px-1.5 py-2 type-callout text-secondary">Looking for the whole album on YouTube Music…</p>;

  const likedY = new Set(group.rows.flatMap((r) => r.like.y ?? []));
  const likedTitles = new Set(group.rows.map((r) => norm(r.title)));
  const ownByY = new Map<string, LibSong>();
  for (const s of owned) for (const y of s.y) ownByY.set(y, s);
  const ownByTitle = new Map(owned.map((s) => [norm(s.t ?? ''), s]));
  type Line = { track: Track; own: LibSong | null; liked: boolean; like?: Like; artist: string; index: number; y: string | null };
  const lines: Line[] = [];
  const usedOwn = new Set<string>();
  for (const [i, t] of (album.data?.tracks ?? []).entries()) {
    const own = ownByY.get(t.videoId) ?? ownByTitle.get(norm(t.title)) ?? null;
    if (own) usedOwn.add(own.p);
    lines.push({
      track: own ? libTrack(own.p, songTags(own)) : { ...t, thumbnail: t.thumbnail ?? album.data?.thumbnail ?? null },
      own,
      liked: likedY.has(t.videoId) || likedTitles.has(norm(t.title)),
      like: group.rows.find((r) => (r.like.y ?? []).includes(t.videoId) || norm(r.title) === norm(t.title))?.like,
      artist: t.artists.map((a) => a.name).join(', ') || group.artist,
      index: t.index ?? i + 1,
      y: t.videoId,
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
      y: s.y[0] ?? null,
    });
  }
  // Liked songs that matched nothing above stay visible too.
  for (const r of group.rows) {
    if (lines.some((l) => l.liked && norm(l.track.title) === norm(r.title))) continue;
    lines.push({ track: trackOf(r, null), own: r.own, liked: true, like: r.like, artist: r.artist, index: r.track ?? lines.length + 1, y: r.videoId });
  }
  const tracks = lines.map((l) => l.track);
  return (
    <>
      {!album.data && <p className="px-1.5 py-1.5 type-callout text-secondary">This album isn't on YouTube Music; showing your own files.</p>}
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
          genre={l.own?.g ?? null}
          plays={playsOf(l.track.videoId, l.y)}
          current={playing === l.track.videoId || (!!l.own && playing === libKey(l.own.p)) || (!!l.y && playing === l.y)}
          playing={isPlaying}
          dim={!l.liked}
          onPlay={() => playList(tracks, i, { source: { title: group.title, type: 'album', id: album.data?.id ?? null } })}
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
        <span className="truncate">{p.album}</span>
      </span>
      <span className={`${cell} text-secondary`}>
        <span className="truncate">{p.genre ?? ''}</span>
      </span>
      <span className={`${cell} justify-end text-secondary tabular-nums`}>{p.plays || ''}</span>
      <span />
    </div>
  );
});
