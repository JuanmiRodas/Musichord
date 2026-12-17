import { auditAlbums, discographyRunning, discographyStatus, readDiscographies, stopDiscographies, subscribeDiscography } from '@/biblioteca/discography';
import { useQueryClient } from '@tanstack/react-query';
import { ArrowRight, FilePlus2, FileX2, FolderInput, Map as MapIcon, PauseCircle, Pencil, Info } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { Link } from 'react-router';
import { PageHeader } from '@/components/PageHeader';
import { EmptyState } from '@/components/music/States';
import { lib, libKeys, parentOf, useChanges, useLibSettings, useLibStatus, type LibSettings, type LogLine } from '@/biblioteca/api';
import { Pill } from '@/biblioteca/ui';
import { collectionHref } from './CollectionPage';

/**
 * BitChord Audio: the watcher. What it sees in Biblioteca (files added,
 * removed, moved or renamed by hand, folders renamed), what it updated in the
 * mapping, and its settings.
 */
const ICONS: Record<LogLine['kind'], typeof Info> = {
  add: FilePlus2,
  remove: FileX2,
  move: ArrowRight,
  modify: Pencil,
  'folder-move': FolderInput,
  mapped: MapIcon,
  note: Info,
  held: PauseCircle,
};

const when = (at: number) => new Date(at).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });

function FolderLink({ path }: { path: string }) {
  return (
    <Link to={collectionHref(parentOf(path) === path ? path : parentOf(path))} className="hover:underline">
      {path}
    </Link>
  );
}

function describe(l: LogLine) {
  switch (l.kind) {
    case 'add':
      return <>Added <FolderLink path={l.path!} /></>;
    case 'remove':
      return <>Removed {l.path}</>;
    case 'modify':
      return <>Changed (tags or audio) <FolderLink path={l.path!} /></>;
    case 'move':
      return (
        <>
          {l.from} <ArrowRight size={12} className="inline" /> <FolderLink path={l.to!} />
        </>
      );
    case 'folder-move':
      return (
        <>
          Folder {l.from} <ArrowRight size={12} className="inline" />{' '}
          <Link to={collectionHref(l.to!)} className="hover:underline">
            {l.to}
          </Link>{' '}
          ({l.files} files)
        </>
      );
    case 'mapped':
      return <>Mapping updated: {l.touched?.length ?? 0} files{l.text ? ` (${l.text})` : ''}</>;
    default:
      return <>{l.text}</>;
  }
}

export default function WatcherPage() {
  const status = useLibStatus();
  const changes = useChanges();
  const settings = useLibSettings();
  const [kinds, setKinds] = useState<'all' | 'moves' | 'adds' | 'removes'>('all');
  const lines = useMemo(
    () =>
      (changes.data ?? []).filter((l) =>
        kinds === 'all' ? true : kinds === 'moves' ? l.kind === 'move' || l.kind === 'folder-move' : kinds === 'adds' ? l.kind === 'add' : l.kind === 'remove',
      ),
    [changes.data, kinds],
  );
  if (!lib) return <EmptyState title="Watcher" detail="The watcher runs in the Mac app." />;
  const s = status.data;
  return (
    <>
      <PageHeader title="Watcher" />
      {s && (
        <div className="mx-(--body-gutter) mt-3 grid gap-1 type-body text-secondary">
          <span>
            {s.available ? 'Watching' : 'Waiting for'} <span className="text-primary">{s.root}</span>
            {s.syncWatching ? ' and the pCloud Sync copy' : ''} · {s.files.toLocaleString()} files, {s.songs.toLocaleString()} songs
          </span>
          <span>
            {s.scanning ? `Listing ${s.scanning}…` : s.lastFullScan ? `Last full scan ${when(s.lastFullScan)}` : 'Not scanned yet'}
            {s.pending ? ` · ${s.pending} folders waiting` : ''}
            {s.tagsMissing ? ` · ${s.tagsMissing.toLocaleString()} songs still to read (tags from pCloud Drive are read 01:00–07:00)` : ''}
          </span>
          {s.held && <span className="text-[var(--systemOrange,orange)]">{s.held}</span>}
        </div>
      )}
      <div className="mx-(--body-gutter) mt-4 flex flex-wrap gap-2">
        <Pill onClick={() => void lib!.rescan()}>Rescan everything now</Pill>
        <DiscographyButton />
        <AlbumAuditButton />
        {(['all', 'moves', 'adds', 'removes'] as const).map((k) => (
          <Pill key={k} active={kinds === k} onClick={() => setKinds(k)}>
            {{ all: 'All', moves: 'Moves', adds: 'Added', removes: 'Removed' }[k]}
          </Pill>
        ))}
      </div>
      {settings.data && <Settings settings={settings.data} />}
      <ul className="mx-(--body-gutter) mt-5 mb-12">
        {lines.map((l, i) => {
          const Icon = ICONS[l.kind] ?? Info;
          return (
            <li key={`${l.at}-${i}`} className="grid grid-cols-[22px_150px_minmax(0,1fr)] items-start gap-x-3 border-b border-[rgba(127,127,127,.15)] py-2 type-body-reduced">
              <Icon size={15} className="mt-0.5 text-secondary" />
              <span className="text-secondary tabular-nums">{when(l.at)}</span>
              <span className="min-w-0 break-words text-primary">{describe(l)}</span>
            </li>
          );
        })}
        {!lines.length && <EmptyState title="No changes yet" detail="Rename, move, add or remove songs in Biblioteca and they show up here." />}
      </ul>
    </>
  );
}

function Settings({ settings }: { settings: LibSettings }) {
  const client = useQueryClient();
  const set = (change: Partial<LibSettings>) => void lib!.setSettings(change).then((next) => client.setQueryData(libKeys.settings, next));
  const row = 'flex items-center gap-3 type-body text-primary';
  return (
    <details className="mx-(--body-gutter) mt-5 rounded-[10px] bg-quinary px-4 py-3">
      <summary className="cursor-pointer type-body-emphasized">Settings</summary>
      <div className="mt-3 grid gap-3">
        <label className={row}>
          Biblioteca
          <input className="h-8 flex-1 rounded-[8px] bg-quaternary px-2" defaultValue={settings.root} onBlur={(e) => e.target.value !== settings.root && set({ root: e.target.value })} />
        </label>
        <label className={row}>
          Synced copy (pCloud Sync)
          <input className="h-8 flex-1 rounded-[8px] bg-quaternary px-2" defaultValue={settings.syncRoot} onBlur={(e) => e.target.value !== settings.syncRoot && set({ syncRoot: e.target.value })} />
        </label>
        <label className={row}>
          Full rescan every
          <input type="number" min={2} max={240} className="h-8 w-20 rounded-[8px] bg-quaternary px-2" defaultValue={settings.rescanMinutes} onBlur={(e) => set({ rescanMinutes: Number(e.target.value) })} />
          minutes
        </label>
        <label className={row}>
          Library view: show an album's cover from
          <input type="number" min={1} max={50} className="h-8 w-20 rounded-[8px] bg-quaternary px-2" defaultValue={settings.coverThreshold} onBlur={(e) => set({ coverThreshold: Number(e.target.value) })} />
          songs
        </label>
        <label className={row}>
          <input type="checkbox" checked={settings.autoMap} onChange={(e) => set({ autoMap: e.target.checked })} />
          Update the mapping automatically (song-links, catalog, folder playlists)
        </label>
        <label className={row}>
          <input type="checkbox" checked={settings.writeIds} onChange={(e) => set({ writeIds: e.target.checked })} />
          Write BITCHORD_ID into new songs (through BitChord Library)
        </label>
        <label className={row}>
          <input type="checkbox" checked={settings.openAtLogin} onChange={(e) => set({ openAtLogin: e.target.checked })} />
          Start at login, in the menu bar
        </label>
      </div>
    </details>
  );
}

/** BitChord Audio: reads the artists' YouTube Music releases now (otherwise at night). */
function AlbumAuditButton() {
  const [state, setState] = useState<string | null>(null);
  return (
    <Pill
      active={false}
      onClick={() => {
        setState('Checking albums…');
        void auditAlbums()
          .then((r) => setState(r ? `Albums: ${r.albums} for ${r.artists} artists, ${r.issues} things to check` : 'Not available'))
          .catch(() => setState('Album check failed'));
      }}
    >
      {state ?? 'Check albums now'}
    </Pill>
  );
}

function DiscographyButton() {
  const [state, setState] = useState<string | null>(null);
  const [liveStatus, setLiveStatus] = useState<string | null>(() => discographyStatus());
  const [isRunning, setIsRunning] = useState<boolean>(() => discographyRunning());
  const [artist, setArtist] = useState('');
  useEffect(
    () =>
      subscribeDiscography(() => {
        setLiveStatus(discographyStatus());
        setIsRunning(discographyRunning());
      }),
    [],
  );
  return (
    <span className="inline-flex items-center gap-1.5">
      <input
        type="text"
        value={artist}
        onChange={(e) => setArtist(e.target.value)}
        placeholder="Artist (or blank = all)"
        className="h-7 w-44 rounded-full bg-quaternary px-3 type-body-reduced text-primary placeholder:text-tertiary"
      />
      <Pill
        active={isRunning}
        onClick={() => {
          if (discographyRunning()) {
            stopDiscographies();
            setState('Stopping…');
            return;
          }
          const target = artist.trim();
          setState(target ? `Reading ${target}…` : 'Reading YouTube Music releases…');
          void readDiscographies(true, Infinity, target || undefined).then((added) =>
            setState(target ? `Done (${target}): ${added} ids linked` : `Done: ${added} more YouTube ids linked to your files`),
          );
        }}
      >
        {(isRunning ? liveStatus : state) ?? 'Read YouTube Music releases now'}
      </Pill>
    </span>
  );
}
