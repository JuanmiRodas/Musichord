import { useQuery } from '@tanstack/react-query';
import { FolderOpen } from 'lucide-react';
import { useMemo, useState } from 'react';
import { Link, useParams } from 'react-router';
import { PageHeader } from '@/components/PageHeader';
import { EmptyState } from '@/components/music/States';
import { playList } from '@/components/music/play';
import type { Track } from '@/data/music/types';
import { catalogImage, catalogUrl, coverUrl, lib, libKey, libTrack } from '@/biblioteca/api';
import { CloudMark, formatDuration, LibImage, Pill } from '@/biblioteca/ui';
import { usePlayer } from '@/state/player';
import { collectionHref } from './CollectionPage';

/**
 * BitChord Audio: a series page (anime or game), read from the catalog in
 * Biblioteca/.bitchord-library/catalog (SERIES_PAGES_SPEC.md, v3), as the
 * phone shows it: sections as tabs, the library copy first (§4.2), YouTube
 * Music for what isn't in the collection, releases linking to their folder.
 */
type Json = Record<string, unknown>;

interface Song {
  rec?: string;
  names?: { canonical?: string; jp?: string; en?: string };
  artists?: { name?: string }[];
  seconds?: number;
  year?: number;
  release?: { title?: string; cover?: string | null };
  library?: { path?: string } | null;
  ytm?: { videoId?: string } | null;
}

interface Found {
  song: Song;
  label: string | null;
}

interface Release {
  id: string;
  title: string;
  cover: string | null;
  folder: string | null;
  date: string | null;
  type: string | null;
}

const fetchJson = async (path: string): Promise<Json> => {
  const response = await fetch(catalogUrl(path));
  if (!response.ok) throw new Error(`${path}: ${response.status}`);
  return (await response.json()) as Json;
};

/** Every song object in a section file, with the nearest label above it (slot, theme, group). */
function collect(node: unknown, label: string | null, songs: Found[], releases: Release[]) {
  if (Array.isArray(node)) {
    for (const item of node) collect(item, label, songs, releases);
    return;
  }
  if (!node || typeof node !== 'object') return;
  const o = node as Json;
  if (typeof o.rec === 'string' && o.names) {
    songs.push({ song: o as Song, label });
    return;
  }
  if (typeof o.id === 'string' && o.id.startsWith('rel:') && typeof o.title === 'string') {
    releases.push({
      id: o.id,
      title: o.title,
      cover: (o.cover as string) ?? null,
      folder: (o.folder as string) ?? null,
      date: (o.date as string) ?? null,
      type: (o.type as string) ?? null,
    });
  }
  const here = [o.slot, o.theme, o.title && !o.rec ? o.title : null].filter((v) => typeof v === 'string').join(' · ') || label;
  for (const [k, v] of Object.entries(o)) if (k !== 'names' && v && typeof v === 'object') collect(v, here, songs, releases);
}

const titleOf = (s: Song) => s.names?.canonical ?? s.names?.en ?? 'Untitled';
const artistOf = (s: Song) => (s.artists ?? []).map((a) => a.name).filter(Boolean).join(', ');

function trackOf(s: Song): Track | null {
  const path = s.library?.path;
  if (path) return libTrack(path, { title: titleOf(s), artist: artistOf(s), album: s.release?.title ?? null, duration: s.seconds ?? null });
  const id = s.ytm?.videoId;
  if (!id) return null;
  return {
    videoId: id,
    title: titleOf(s),
    artists: (s.artists ?? []).map((a) => ({ name: a.name ?? '', id: null })),
    album: s.release?.title ? { name: s.release.title, id: null } : null,
    durationSec: s.seconds ? Math.round(s.seconds) : null,
    explicit: false,
    thumbnail: catalogImage(s.release?.cover) ?? null,
    index: null,
    plays: null,
  };
}

type SeriesReleaseCategory =
  | 'singles'
  | 'albums'
  | 'recopilatories'
  | 'soundtracks'
  | 'movie_soundtracks'
  | 'characters'
  | 'movies'
  | 'openings'
  | 'endings'
  | 'dubs';

const MOVIE_OST_RE = /(?:\b(?:movie|pel[ií]cula|gekijouban|eiga|the\s+movie|film)\b|劇場版)/i;
const DUB_DIR_RE = /(?:^|\/)(?:canciones en [^/]+|fandubs?|doblajes?)(\/|$)/i;

/** BitChord Audio: classify a series release into its proper folder category instead of a catch-all "Discografía". */
export function classifySeriesRelease(r: Pick<Release, 'folder' | 'type'> & { title?: string }): SeriesReleaseCategory {
  const folder = (r.folder ?? '').normalize('NFC').toLowerCase();
  const title = (r.title ?? '').normalize('NFC');
  if (DUB_DIR_RE.test(folder)) return 'dubs';
  const movieOst = /\/pel[ií]culas(\/|$)|\/movies(\/|$)/.test(folder) || MOVIE_OST_RE.test(folder) || MOVIE_OST_RE.test(title);
  if (/\/openings(\/|$)/.test(folder)) return 'openings';
  if (/\/endings(\/|$)/.test(folder)) return 'endings';
  if (/\/character songs?(\/|$)/.test(folder)) return 'characters';
  if (/\/(?:soundtracks?|bandas sonoras)(\/|$)/.test(folder) || (r.type ?? '').toLowerCase() === 'soundtrack') {
    return movieOst ? 'movie_soundtracks' : 'soundtracks';
  }
  if (/\/(?:pel[ií]culas|movies)(\/|$)/.test(folder)) {
    return /soundtrack|ost|score|music collection|音楽集|bgm/i.test(title) ? 'movie_soundtracks' : 'movies';
  }
  if (/\/(?:recopilatories|recopilatorios|compilations?)(\/|$)/.test(folder)) return 'recopilatories';
  if (/\/singles(?:\s*\(caras b\))?(\/|$)/.test(folder)) return 'singles';
  if (/\/(?:[aá]lbumes|albums?)(\/|$)/.test(folder)) return 'albums';
  const t = (r.type ?? '').toLowerCase();
  if (t === 'single') return 'singles';
  if (t === 'compilation') return 'recopilatories';
  return 'albums';
}

const RELEASE_BUCKETS: { id: SeriesReleaseCategory; label: string; after?: string }[] = [
  { id: 'singles', label: 'Singles' },
  { id: 'recopilatories', label: 'Recopilatories' },
  { id: 'albums', label: 'Albums' },
  { id: 'soundtracks', label: 'Soundtracks' },
  { id: 'movie_soundtracks', label: 'Movie soundtracks' },
];

export default function SeriesPage() {
  const { type = 'anime', id = '' } = useParams();
  const base = `${type}/${id}`;
  const page = useQuery({ queryKey: ['biblioteca', 'series', type, id], queryFn: () => fetchJson(`${base}/page.json`), enabled: !!lib });
  const rawSections = (page.data?.sections as { id: string; title?: { en?: string }; count?: number; file?: string; parts?: string[] }[]) ?? [];
  const discoSec = rawSections.find((s) => s.id === 'discography');
  const discoFiles = discoSec ? (discoSec.parts ?? (discoSec.file ? [discoSec.file] : [])) : [];
  const discoData = useQuery({
    queryKey: ['biblioteca', 'series-discography', base],
    enabled: !!lib && discoFiles.length > 0,
    queryFn: () => Promise.all(discoFiles.map((f) => fetchJson(`${base}/${f}`).catch(() => null))),
  });

  const classified = useMemo(() => {
    const map = new Map<SeriesReleaseCategory, Release[]>();
    const allReleases: Release[] = [];
    for (const d of discoData.data ?? []) if (d) collect(d, null, [], allReleases);
    for (const r of allReleases) {
      const cat = classifySeriesRelease(r);
      map.set(cat, [...(map.get(cat) ?? []), r]);
    }
    for (const [k, list] of map) {
      list.sort((a, b) => (b.date ?? '').localeCompare(a.date ?? '') || a.title.localeCompare(b.title));
      map.set(k, list);
    }
    return map;
  }, [discoData.data]);

  const sections = useMemo(() => {
    const baseSections = rawSections
      .filter((s) => s.id !== 'discography')
      .map((s) => {
        const extra = classified.get(s.id as SeriesReleaseCategory) ?? [];
        return { ...s, extraReleases: extra };
      });
    const extraTabs = RELEASE_BUCKETS.filter((b) => (classified.get(b.id)?.length ?? 0) > 0).map((b) => ({
      id: b.id,
      title: { en: b.label },
      count: classified.get(b.id)!.length,
      extraReleases: classified.get(b.id)!,
    }));
    if (!extraTabs.length) return baseSections;
    const anchorIdx = Math.max(
      baseSections.findIndex((s) => s.id === 'movies'),
      baseSections.findIndex((s) => s.id === 'endings'),
      baseSections.findIndex((s) => s.id === 'openings'),
    );
    const insertAt = anchorIdx >= 0 ? anchorIdx + 1 : baseSections.length;
    return [...baseSections.slice(0, insertAt), ...extraTabs, ...baseSections.slice(insertAt)];
  }, [rawSections, classified]);

  const [tab, setTab] = useState<string | null>(null);
  const current = sections.find((s) => s.id === tab) ?? sections[0];

  if (!lib) return <EmptyState title="Series" detail="Series pages are available in the Mac app." />;
  if (page.isError) return <EmptyState title="Series page not found" detail={`${type}/${id}`} />;
  if (!page.data) return null;
  const names = page.data.names as { canonical?: string; jp?: string; en?: string } | undefined;
  const hero = page.data.hero as { poster?: string } | undefined;
  const years = page.data.years as number[] | undefined;
  return (
    <>
      <div className="mx-(--body-gutter) flex items-end gap-6 pt-8">
        <LibImage src={catalogImage(hero?.poster)} className="w-40 shrink-0 shadow-md" rounded="rounded-[10px]" />
        <div className="min-w-0">
          <PageHeader title={names?.canonical ?? id} />
          <p className="mx-(--body-gutter) type-body text-secondary">
            {[names?.jp, names?.en, years?.length ? years.join('–') : null].filter(Boolean).join(' · ')}
          </p>
        </div>
      </div>
      <div className="mx-(--body-gutter) mt-5 flex flex-wrap gap-2">
        {sections.map((s) => (
          <Pill key={s.id} active={current?.id === s.id} onClick={() => setTab(s.id)}>
            {s.title?.en ?? s.id}
            {s.count ? ` · ${s.count}` : ''}
          </Pill>
        ))}
      </div>
      {current && <Section base={base} section={current} extraReleases={current.extraReleases} title={names?.canonical ?? id} />}
    </>
  );
}

function Section({
  base,
  section,
  extraReleases = [],
  title,
}: {
  base: string;
  section: { id: string; file?: string; parts?: string[] };
  extraReleases?: Release[];
  title: string;
}) {
  const files = section.parts ?? (section.file ? [section.file] : []);
  const data = useQuery({
    queryKey: ['biblioteca', 'series-section', base, section.id],
    enabled: files.length > 0,
    queryFn: () => Promise.all(files.map((f) => fetchJson(`${base}/${f}`).catch(() => null))),
  });
  const playingKey = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const { songs, releases } = useMemo(() => {
    const songs: Found[] = [];
    const releases: Release[] = [];
    for (const d of data.data ?? []) if (d) collect(d, null, songs, releases);
    const seen = new Set(releases.map((r) => `${r.id}|${r.folder ?? ''}`));
    for (const r of extraReleases) {
      const k = `${r.id}|${r.folder ?? ''}`;
      if (!seen.has(k)) {
        seen.add(k);
        releases.push(r);
      }
    }
    return { songs, releases };
  }, [data.data, extraReleases]);

  if (files.length > 0 && data.isLoading) return <p className="mx-(--body-gutter) mt-6 type-body text-secondary">Loading…</p>;
  const playable = songs.map((f) => trackOf(f.song));
  const queue = playable.filter((t): t is Track => !!t);
  const play = (t: Track) => playList(queue, Math.max(0, queue.indexOf(t)), { source: { title: `${title} · ${section.id}`, type: 'playlist' } });
  return (
    <div className="mx-(--body-gutter) mt-5 mb-12">
      {releases.length > 0 && (
        <ul className="mb-8 grid grid-cols-[repeat(auto-fill,minmax(150px,1fr))] gap-x-5 gap-y-6">
          {releases.map((r) => {
            const body = (
              <>
                <LibImage src={catalogImage(r.cover)} className="w-full shadow-sm" />
                <div className="mt-2 line-clamp-2 type-body-emphasized text-primary">{r.title}</div>
                <div className="type-body-reduced text-secondary">{[r.type, r.date].filter(Boolean).join(' · ')}</div>
              </>
            );
            return <li key={r.id}>{r.folder ? <Link to={collectionHref(r.folder)}>{body}</Link> : body}</li>;
          })}
        </ul>
      )}
      {songs.map(({ song, label }, i) => {
        const track = playable[i];
        const path = song.library?.path;
        const current = !!track && (playingKey === track.videoId || (!!path && playingKey === libKey(path)));
        return (
          <div
            key={`${song.rec}-${i}`}
            role="button"
            tabIndex={0}
            onDoubleClick={() => track && play(track)}
            onKeyDown={(e) => e.key === 'Enter' && track && play(track)}
            className={`grid h-13 grid-cols-[44px_minmax(0,3fr)_22px_minmax(0,2fr)_minmax(0,2fr)_52px_28px] items-center gap-x-3 rounded-[6px] px-2 hover:bg-quinary ${track ? '' : 'opacity-45'} ${current ? 'text-[var(--keyColor)]' : 'text-primary'}`}
          >
            <LibImage src={path ? coverUrl(path) : catalogImage(song.release?.cover)} className="size-10" rounded="rounded-[4px]" />
            <span className="min-w-0">
              <span className="block truncate type-body">{titleOf(song)}</span>
              {label && <span className="block truncate type-caption-1 text-secondary">{label}</span>}
            </span>
            <span>{path && <CloudMark />}</span>
            <span className="truncate type-body-reduced text-secondary">{artistOf(song)}</span>
            <span className="truncate type-body-reduced text-secondary">{song.release?.title ?? ''}</span>
            <span className="text-end type-body-reduced text-secondary tabular-nums">{formatDuration(song.seconds)}</span>
            <span>
              {path && (
                <button type="button" title="Show in Finder" onClick={() => void lib!.reveal(path)} className="text-tertiary hover:text-primary">
                  <FolderOpen size={14} />
                </button>
              )}
            </span>
          </div>
        );
      })}
      {!songs.length && !releases.length && <EmptyState title="Nothing in this section yet" />}
    </div>
  );
}
