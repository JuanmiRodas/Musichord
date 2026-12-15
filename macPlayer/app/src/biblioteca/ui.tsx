import { Cloud, Disc3, Folder, Link2 } from 'lucide-react';
import { useState, type ReactNode } from 'react';

/** BitChord Audio: small pieces shared by the Biblioteca pages. */

export function formatDuration(sec: number | null | undefined): string {
  if (!sec || !Number.isFinite(sec)) return '';
  const s = Math.round(sec);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = String(s % 60).padStart(2, '0');
  return h ? `${h}:${String(m).padStart(2, '0')}:${r}` : `${m}:${r}`;
}

/** An image from bitchord-lib:// (or the web), with a glyph while it loads or when there is none. */
export function LibImage({
  src,
  className = '',
  kind = 'album',
  rounded = 'rounded-[6px]',
  crop = false,
}: {
  src: string | null;
  className?: string;
  kind?: 'album' | 'folder';
  rounded?: string;
  /** A YouTube 4:3 thumbnail: zoomed so the square artwork inside it fills the frame (no black bars). */
  crop?: boolean;
}) {
  const [failed, setFailed] = useState(false);
  const [loaded, setLoaded] = useState(false);
  const Glyph = kind === 'folder' ? Folder : Disc3;
  return (
    <div className={`relative aspect-square overflow-hidden bg-quinary ${rounded} ${className}`}>
      {(!src || failed || !loaded) && (
        <div className="absolute inset-0 grid place-items-center text-tertiary">
          <Glyph size={28} strokeWidth={1.4} />
        </div>
      )}
      {src && !failed && (
        <img
          src={src}
          alt=""
          loading="lazy"
          draggable={false}
          onLoad={() => setLoaded(true)}
          onError={() => setFailed(true)}
          className={`absolute inset-0 size-full object-cover transition-opacity duration-200 ${crop ? 'scale-[1.34]' : ''} ${loaded ? 'opacity-100' : 'opacity-0'}`}
        />
      )}
    </div>
  );
}

/** The mark of a song that is in the user's pCloud (an icon, not an emoji). */
export function CloudMark({ title = 'In your pCloud' }: { title?: string }) {
  return (
    <span title={title} aria-label={title} className="inline-grid size-4 shrink-0 place-items-center text-[var(--keyColor)]">
      <Cloud size={15} strokeWidth={2} />
    </span>
  );
}

export function AliasMark() {
  return (
    <span title="Alias: the file lives in another folder" className="inline-grid size-4 shrink-0 place-items-center text-tertiary">
      <Link2 size={14} strokeWidth={2} />
    </span>
  );
}

export function Pill({ children, onClick, active = false }: { children: ReactNode; onClick?: () => void; active?: boolean }) {
  return (
    <button
      type="button"
      onClick={onClick}
      className={`h-8 rounded-full px-3.5 type-body-reduced transition-colors ${active ? 'bg-[var(--keyColor)] text-white' : 'bg-quinary text-primary hover:bg-quaternary'}`}
    >
      {children}
    </button>
  );
}

/** Column grid of the song tables: # · title · cloud · time · artist · album · genre · year. */
export const songGrid =
  'grid grid-cols-[34px_minmax(0,3fr)_22px_52px_minmax(0,2fr)_minmax(0,2fr)_minmax(0,1fr)_48px] items-center gap-x-2';
