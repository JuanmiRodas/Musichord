import type { Entry, Tags } from './diff';

/**
 * BitChord Audio: a song's tags, read with music-metadata (MP4 atoms and
 * freeform `----:com.apple.iTunes:*`, ID3 v2.3 TXXX, FLAC comments).
 */
type MM = typeof import('music-metadata');
let mm: Promise<MM> | null = null;
const lib = () => (mm ??= import('music-metadata'));

const first = (v: unknown): string | undefined => {
  if (Array.isArray(v)) return first(v[0]);
  if (typeof v === 'string') return v.trim() || undefined;
  if (v && typeof v === 'object' && 'text' in v) return first((v as { text: unknown }).text);
  return undefined;
};

export async function readTags(abs: string): Promise<Tags> {
  const { parseFile } = await lib();
  const meta = await parseFile(abs, { duration: false, skipCovers: false, skipPostHeaders: true });
  const c = meta.common;
  const custom = new Map<string, string>();
  for (const list of Object.values(meta.native)) {
    for (const tag of list) {
      const id = String(tag.id);
      // MP4 "----:com.apple.iTunes:NAME", ID3 "TXXX:NAME".
      const name = id.includes(':') ? id.slice(id.lastIndexOf(':') + 1).toUpperCase() : '';
      const value = first(tag.value);
      if (name && value && !custom.has(name)) custom.set(name, value);
    }
  }
  return {
    title: c.title ?? undefined,
    artist: c.artist ?? undefined,
    albumArtist: c.albumArtist ?? undefined,
    album: c.album ?? undefined,
    year: c.year ?? undefined,
    track: c.trackNumber ?? undefined,
    disc: c.discNumber ?? undefined,
    genre: c.genres?.[0] ?? undefined,
    grouping: c.grouping ?? undefined,
    comment: c.comments?.[0]?.text,
    duration: meta.format.duration ? Math.round(meta.format.duration * 10) / 10 : undefined,
    kbps: meta.format.bitrate ? Math.round(meta.format.bitrate / 1000) : undefined,
    hasCover: !!c.picture?.length,
    bitchordId: custom.get('BITCHORD_ID'),
    series: custom.get('ANIME_SERIES'),
  };
}

/** The embedded cover of a song, or null. */
export async function readCover(abs: string): Promise<{ data: Uint8Array; format: string } | null> {
  const { parseFile, selectCover } = await lib();
  const meta = await parseFile(abs, { duration: false, skipCovers: false, skipPostHeaders: true });
  const picture = selectCover(meta.common.picture);
  return picture ? { data: picture.data, format: picture.format } : null;
}

/** Reads tags for [entries], two at a time (pCloud Drive downloads each file it opens). */
export async function fillTags(
  entries: Entry[],
  absOf: (e: Entry) => string,
  done: (e: Entry, tags: Tags) => void,
  stop: () => boolean,
): Promise<number> {
  let n = 0;
  const queue = [...entries];
  const worker = async () => {
    while (queue.length && !stop()) {
      const e = queue.shift()!;
      try {
        done(e, await readTags(absOf(e)));
      } catch {
        done(e, {});
      }
      n++;
    }
  };
  await Promise.all([worker(), worker()]);
  return n;
}
