import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Check, FolderOpen } from 'lucide-react';
import { useState } from 'react';
import { Link } from 'react-router';
import { PageHeader } from '@/components/PageHeader';
import { EmptyState } from '@/components/music/States';
import { lib, libKeys, parentOf, useLikes, useReview, type ReviewItem } from '@/biblioteca/api';
import { importMissing } from '@/biblioteca/importer';
import { Pill } from '@/biblioteca/ui';
import { collectionHref } from './CollectionPage';

/**
 * BitChord Audio: where new liked songs were placed in Biblioteca, to check
 * and move. Moving goes through the watcher like any manual move, so the
 * mapping follows.
 */
export default function ReviewPage() {
  const review = useReview();
  const likes = useLikes();
  const client = useQueryClient();
  const folders = useQuery({ queryKey: ['biblioteca', 'folder-choices'], queryFn: () => lib!.folderChoices(), enabled: !!lib, staleTime: 60_000 });
  const [busy, setBusy] = useState(false);
  if (!lib) return <EmptyState title="Review new songs" detail="Available in the Mac app." />;
  const items = [...(review.data ?? [])].reverse();
  const missing = (likes.data ?? []).filter((l) => !l.f && l.y?.length).length;
  const refresh = () => void client.invalidateQueries({ queryKey: libKeys.review });
  return (
    <>
      <PageHeader title="Review new songs" />
      <p className="mx-(--body-gutter) mt-2 type-body text-secondary">
        Liked songs that weren't in Biblioteca are downloaded (AAC 256 kbps), tagged and placed: in the folder of a credited artist that already has
        one, else the series the catalog knows them from, else a new artist folder. Check them here and move any that landed in the wrong place.
      </p>
      <div className="mx-(--body-gutter) mt-4 flex flex-wrap gap-2">
        <Pill onClick={() => void lib!.reviewSeen(null).then(refresh)}>Mark all as reviewed</Pill>
        {missing > 0 && (
          <Pill
            onClick={() => {
              if (busy || !window.confirm(`Download ${missing} liked songs that aren't in Biblioteca yet? They are placed automatically, one every few seconds.`)) return;
              setBusy(true);
              void importMissing({ all: true }).finally(() => {
                setBusy(false);
                refresh();
              });
            }}
          >
            {busy ? 'Downloading…' : `Download all ${missing} liked songs missing from Biblioteca`}
          </Pill>
        )}
      </div>
      <datalist id="biblioteca-folders">
        {folders.data?.map((f) => <option key={f} value={f} />)}
      </datalist>
      <ul className="mx-(--body-gutter) mt-5 mb-12">
        {items.map((item) => (
          <ReviewRow key={`${item.at}-${item.path}`} item={item} onDone={refresh} />
        ))}
      </ul>
      {!items.length && <EmptyState title="Nothing to review" detail="New liked songs placed in Biblioteca show up here." />}
    </>
  );
}

function ReviewRow({ item, onDone }: { item: ReviewItem; onDone: () => void }) {
  const [target, setTarget] = useState(parentOf(item.path));
  const [error, setError] = useState<string | null>(null);
  return (
    <li className={`grid grid-cols-[minmax(0,2fr)_minmax(0,3fr)_auto] items-center gap-3 border-b border-[rgba(127,127,127,.15)] py-3 ${item.seen ? 'opacity-60' : ''}`}>
      <div className="min-w-0">
        <div className="truncate type-body-emphasized text-primary">{item.title}</div>
        <div className="truncate type-body-reduced text-secondary">
          {item.artist} · {new Date(item.at).toLocaleString()}
        </div>
        <div className="truncate type-caption-1 text-secondary">
          <Link to={collectionHref(parentOf(item.path))} className="hover:underline">
            {parentOf(item.path)}
          </Link>{' '}
          · {item.reason}
        </div>
      </div>
      <div className="flex min-w-0 items-center gap-2">
        <input list="biblioteca-folders" value={target} onChange={(e) => setTarget(e.target.value)} className="h-8 min-w-0 flex-1 rounded-[8px] bg-quinary px-2 type-body-reduced" />
        <Pill
          onClick={() => {
            if (target === parentOf(item.path)) return;
            setError(null);
            lib!.move(item.path, target).then(onDone, (e: unknown) => setError(String(e)));
          }}
        >
          Move
        </Pill>
        {error && <span className="type-caption-1 text-[var(--systemRed,red)]">{error}</span>}
      </div>
      <div className="flex gap-2">
        <button type="button" title="Show in Finder" onClick={() => void lib!.reveal(item.path)} className="text-secondary hover:text-primary">
          <FolderOpen size={16} />
        </button>
        {!item.seen && (
          <button type="button" title="Looks right" onClick={() => void lib!.reviewSeen([item.path]).then(onDone)} className="text-secondary hover:text-primary">
            <Check size={16} />
          </button>
        )}
      </div>
    </li>
  );
}
