import { ChevronRight, FolderOpen, RefreshCw, Tv } from 'lucide-react';
import { useMemo } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { PageHeader } from '@/components/PageHeader';
import { EmptyState } from '@/components/music/States';
import { playList } from '@/components/music/play';
import {
  coverUrl,
  folderCoverUrl,
  lib,
  libKey,
  libTrack,
  titleOf,
  useLibFolder,
  useLibStatus,
  type LibFolder,
} from '@/biblioteca/api';
import { AliasMark, CloudMark, formatDuration, LibImage, Pill, songGrid } from '@/biblioteca/ui';
import { usePlayer } from '@/state/player';

/**
 * BitChord Audio: Music collection, a mirror of the Biblioteca folders, browsed
 * like the artist and series pages. Aliases play the real file, and each song
 * shows the cover of the folder it is opened from (a compilation shows the
 * compilation's cover, the same file in its single shows the single's).
 */
export const collectionHref = (dir: string) => (dir ? `/collection/${dir.split('/').map(encodeURIComponent).join('/')}` : '/collection');

export default function CollectionPage() {
  const splat = useParams()['*'] ?? '';
  const dir = useMemo(() => splat.split('/').filter(Boolean).map(decodeURIComponent).join('/'), [splat]);
  const folder = useLibFolder(dir);
  const status = useLibStatus();

  if (!lib) return <EmptyState title="Music collection" detail="Your Biblioteca is available in the Mac app." />;
  const name = dir ? dir.slice(dir.lastIndexOf('/') + 1) : 'Music collection';
  return (
    <>
      <PageHeader title={name} back={!!dir} fallback="/collection" />
      <Breadcrumbs dir={dir} />
      <div className="mx-(--body-gutter) mt-3 flex flex-wrap items-center gap-2">
        {folder.data?.series && (
          <Link to={`/series/${folder.data.series.type}/${folder.data.series.id}`}>
            <Pill>
              <span className="inline-flex items-center gap-1.5">
                <Tv size={14} /> Series page
              </span>
            </Pill>
          </Link>
        )}
        <Pill onClick={() => void lib!.reveal(dir)}>
          <span className="inline-flex items-center gap-1.5">
            <FolderOpen size={14} /> Show in Finder
          </span>
        </Pill>
        <Pill onClick={() => void lib!.rescan(dir)}>
          <span className="inline-flex items-center gap-1.5">
            <RefreshCw size={14} /> Rescan
          </span>
        </Pill>
        {!dir && status.data && (
          <span className="ms-2 type-body-reduced text-secondary">
            {status.data.songs.toLocaleString()} songs ·{' '}
            {status.data.available ? (status.data.scanning ? `scanning ${status.data.scanning}…` : 'pCloud Drive connected') : 'pCloud Drive not available'}
          </span>
        )}
      </div>
      {folder.data && <FolderView folder={folder.data} />}
      {folder.data && !folder.data.folders.length && !folder.data.files.length && (
        <EmptyState title="Nothing here yet" detail={status.data?.scanning ? 'Biblioteca is being listed for the first time.' : undefined} />
      )}
    </>
  );
}

function Breadcrumbs({ dir }: { dir: string }) {
  if (!dir) return null;
  const parts = dir.split('/');
  return (
    <nav className="mx-(--body-gutter) mt-1 flex flex-wrap items-center gap-1 type-body-reduced text-secondary">
      <Link to="/collection" className="hover:underline">
        Biblioteca
      </Link>
      {parts.map((part, i) => (
        <span key={i} className="inline-flex items-center gap-1">
          <ChevronRight size={13} />
          {i === parts.length - 1 ? (
            <span className="text-primary">{part}</span>
          ) : (
            <Link to={collectionHref(parts.slice(0, i + 1).join('/'))} className="hover:underline">
              {part}
            </Link>
          )}
        </span>
      ))}
    </nav>
  );
}

const sortName = (a: string, b: string) => a.localeCompare(b, undefined, { numeric: true, sensitivity: 'base' });

function FolderView({ folder }: { folder: LibFolder }) {
  const navigate = useNavigate();
  const playingKey = usePlayer((s) => s.nowPlaying?.videoId ?? null);
  const folders = [...folder.folders].sort((a, b) => sortName(a.name, b.name));
  const files = [...folder.files].sort((a, b) => sortName(a.name, b.name));
  const tracks = files.map((f) => libTrack(f.target ?? f.p, f.tags, folder.path));
  const playFrom = (i: number) => playList(tracks, i, { source: { title: folder.path || 'Biblioteca', type: 'album', id: `collection:${folder.path}` } });

  return (
    <>
      {folders.length > 0 && (
        <ul className="mx-(--body-gutter) mt-6 mb-8 grid grid-cols-[repeat(auto-fill,minmax(160px,1fr))] gap-x-5 gap-y-6">
          {folders.map((f) => (
            <li key={f.p}>
              <button type="button" className="group block w-full text-start" onClick={() => navigate(collectionHref(f.p))}>
                <LibImage src={folderCoverUrl(f.p)} kind="folder" className="w-full shadow-sm transition-transform group-hover:scale-[1.02]" />
                <div className="mt-2 line-clamp-2 type-body-emphasized text-primary">{f.name}</div>
                <div className="type-body-reduced text-secondary">
                  {f.series ? 'Series · ' : ''}
                  {f.songs.toLocaleString()} {f.songs === 1 ? 'song' : 'songs'}
                </div>
              </button>
            </li>
          ))}
        </ul>
      )}
      {files.length > 0 && (
        <div className="mx-(--body-gutter) mt-4 mb-10">
          <div className={`${songGrid} border-b border-[var(--labelDivider,rgba(127,127,127,.2))] px-2 pb-1.5 type-caption-1 text-secondary`}>
            <span />
            <span>Title</span>
            <span />
            <span className="text-end">Time</span>
            <span>Artist</span>
            <span>Album</span>
            <span>Genre</span>
            <span>Year</span>
          </div>
          {files.map((f, i) => {
            const rel = f.target ?? f.p;
            const current = playingKey === libKey(rel);
            return (
              <button
                type="button"
                key={f.p}
                onDoubleClick={() => playFrom(i)}
                onClick={(e) => e.detail === 1 && e.metaKey && void lib!.reveal(rel)}
                onKeyDown={(e) => e.key === 'Enter' && playFrom(i)}
                className={`${songGrid} h-11 w-full rounded-[6px] px-2 text-start type-body hover:bg-quinary ${current ? 'text-[var(--keyColor)]' : 'text-primary'} odd:bg-[color-mix(in_srgb,var(--systemPrimary)_3%,transparent)]`}
              >
                <span className="flex items-center justify-center">
                  <LibImage src={coverUrl(rel, folder.path)} className="size-8" rounded="rounded-[4px]" />
                </span>
                <span className="flex min-w-0 items-center gap-1.5">
                  <span className="truncate">{titleOf(f.name, f.tags)}</span>
                  {f.kind === 'alias' && <AliasMark />}
                </span>
                <CloudMark />
                <span className="text-end text-secondary tabular-nums">{formatDuration(f.tags?.duration)}</span>
                <span className="truncate text-secondary">{f.tags?.artist ?? ''}</span>
                <span className="truncate text-secondary">{f.tags?.album ?? ''}</span>
                <span className="truncate text-secondary">{f.tags?.genre ?? ''}</span>
                <span className="text-secondary tabular-nums">{f.tags?.year ?? ''}</span>
              </button>
            );
          })}
          <p className="mt-3 px-2 type-caption-1 text-tertiary">Double-click to play · ⌘-click to show in Finder</p>
        </div>
      )}
    </>
  );
}
