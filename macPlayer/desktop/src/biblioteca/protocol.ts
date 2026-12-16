import { mountAlive } from './mount';
import { nativeImage, protocol, type CustomScheme } from 'electron';
import { createHash } from 'node:crypto';
import { createReadStream, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { join, normalize, sep } from 'node:path';
import { Readable } from 'node:stream';
import type { Biblioteca } from './service';
import { dataDir } from './settings';
import { extOf, IMAGE_EXTENSIONS, nfc, parentOf } from './paths';
import { readCover } from './tags';

/**
 * BitChord Audio: `bitchord-lib://` serves Biblioteca to the page:
 *   file/<path>            a song (with Range, for seeking)
 *   cover/<path>?ctx=<dir> its cover as seen from a folder (§ context covers)
 *   folder-cover/<dir>     a folder's own cover
 *   catalog/<path>         a catalog file (.bitchord-library/catalog)
 *   lib/<path>             another .bitchord-library file (covers/img/…)
 *   asset/<path>           an image inside Biblioteca (series posters, folder.jpg)
 */
export const LIB_SCHEME = 'bitchord-lib';
export const libScheme: CustomScheme = {
  scheme: LIB_SCHEME,
  privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true },
};

const MIME: Record<string, string> = {
  m4a: 'audio/mp4', mp4: 'audio/mp4', aac: 'audio/aac', mp3: 'audio/mpeg', flac: 'audio/flac', wav: 'audio/wav',
  ogg: 'audio/ogg', opus: 'audio/ogg', aiff: 'audio/aiff', aif: 'audio/aiff',
  jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', webp: 'image/webp', json: 'application/json',
};

type CoversJson = { releases?: Record<string, { folder?: string; cover?: { file?: string } }> };
let coversByFolder: { at: number; map: Map<string, string> } | null = null;

export function serveBiblioteca(service: () => Biblioteca, pageOrigin: string): void {
  protocol.handle(LIB_SCHEME, async (request) => {
    const origin = request.headers.get('origin');
    if (origin && origin !== pageOrigin) return new Response(null, { status: 403 });
    const cors = {
      'Access-Control-Allow-Origin': origin ?? pageOrigin,
      'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Content-Type, Accept-Ranges',
      Vary: 'Origin',
    };
    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: { ...cors, 'Access-Control-Allow-Methods': 'GET, HEAD', 'Access-Control-Allow-Headers': 'Range' } });
    }
    // BitChord Audio: pCloud Drive not answering: say so rather than hang the main thread.
    if (!mountAlive()) return new Response(null, { status: 503, headers: cors });
    const url = new URL(request.url);
    const rel = nfc(decodeURIComponent(url.pathname.replace(/^\/+/, '')));
    const lib = service();
    try {
      switch (url.host) {
        case 'file': {
          const entry = lib.index.entries.get(rel);
          if (!entry) return new Response(null, { status: 404, headers: cors });
          return fileResponse(lib.tagSource(entry), request.headers.get('range'), cors);
        }
        case 'cover': {
          const image = await coverFor(lib, rel, url.searchParams.get('ctx'));
          return image ? imageResponse(image, cors) : new Response(null, { status: 404, headers: cors });
        }
        case 'folder-cover': {
          const image = folderCover(lib, rel) ?? (await firstSongCover(lib, rel));
          return image ? imageResponse(image, cors) : new Response(null, { status: 404, headers: cors });
        }
        case 'asset': {
          // An image of Biblioteca itself (series posters in Covers/, folder.jpg…).
          const entry = lib.index.entries.get(rel);
          if (!entry || entry.kind !== 'image') return new Response(null, { status: 404, headers: cors });
          return fileResponse(lib.index.abs(entry), null, cors);
        }
        case 'catalog':
        case 'lib': {
          const base = join(lib.root, '.bitchord-library', ...(url.host === 'catalog' ? ['catalog'] : []));
          const abs = normalize(join(base, ...rel.split('/')));
          if (!abs.startsWith(base + sep) || !existsSync(abs)) return new Response(null, { status: 404, headers: cors });
          return fileResponse(abs, request.headers.get('range'), cors);
        }
      }
    } catch {
      return new Response(null, { status: 500, headers: cors });
    }
    return new Response(null, { status: 404, headers: cors });
  });
}

function fileResponse(abs: string, range: string | null, cors: Record<string, string>): Response {
  const size = statSync(abs).size;
  const type = MIME[extOf(abs)] ?? 'application/octet-stream';
  const match = range ? /bytes=(\d*)-(\d*)/.exec(range) : null;
  if (match && (match[1] || match[2])) {
    let start = match[1] ? Number(match[1]) : size - Number(match[2]);
    let end = match[1] && match[2] ? Number(match[2]) : size - 1;
    start = Math.max(0, start);
    end = Math.min(size - 1, end);
    if (start > end) return new Response(null, { status: 416, headers: { ...cors, 'Content-Range': `bytes */${size}` } });
    const stream = Readable.toWeb(createReadStream(abs, { start, end })) as ReadableStream;
    return new Response(stream, {
      status: 206,
      headers: { ...cors, 'Content-Type': type, 'Content-Length': String(end - start + 1), 'Content-Range': `bytes ${start}-${end}/${size}`, 'Accept-Ranges': 'bytes' },
    });
  }
  const stream = Readable.toWeb(createReadStream(abs)) as ReadableStream;
  return new Response(stream, { headers: { ...cors, 'Content-Type': type, 'Content-Length': String(size), 'Accept-Ranges': 'bytes' } });
}

interface Image {
  data: Uint8Array;
  type: string;
}
const imageResponse = (image: Image, cors: Record<string, string>) => {
  const framed = withoutBars(image);
  return new Response(Buffer.from(framed.data), { headers: { ...cors, 'Content-Type': framed.type, 'Cache-Control': 'max-age=3600' } });
};

const trimmed = new Map<string, Image>();

/**
 * BitChord Audio: a cover taken from a video (a YouTube thumbnail embedded as
 * the song's art) carries black bars around the artwork, so it never filled
 * its square. The bars (whole rows or columns of near-black) are cut off.
 * Only a cover that isn't square already is looked at: a square cover with a
 * black background is the artwork itself.
 */
export function withoutBars(image: Image): Image {
  const key = createHash('sha1').update(image.data).digest('hex');
  const known = trimmed.get(key);
  if (known) return known;
  let out = image;
  try {
    const img = nativeImage.createFromBuffer(Buffer.from(image.data));
    const { width: w, height: h } = img.getSize();
    if (w > 0 && h > 0 && Math.abs(w / h - 1) > 0.04) {
      const box = barsBox(img.toBitmap(), w, h);
      if (box) out = { data: img.crop(box).toJPEG(92), type: 'image/jpeg' };
    }
  } catch {
    // Not an image nativeImage reads: served as it is.
  }
  if (trimmed.size > 400) trimmed.delete(trimmed.keys().next().value!);
  trimmed.set(key, out);
  return out;
}

/** The part of a BGRA bitmap inside its near-black bars, or null when it has none. */
export function barsBox(bmp: Uint8Array, w: number, h: number): { x: number; y: number; width: number; height: number } | null {
  const dark = (x: number, y: number) => {
    const i = (y * w + x) * 4;
    return bmp[i]! < 28 && bmp[i + 1]! < 28 && bmp[i + 2]! < 28;
  };
  const stepX = Math.max(1, Math.floor(w / 64));
  const stepY = Math.max(1, Math.floor(h / 64));
  const rowDark = (y: number, x0: number, x1: number) => {
    let light = 0;
    for (let x = x0; x <= x1; x += stepX) if (!dark(x, y) && ++light > 1) return false;
    return true;
  };
  const colDark = (x: number, y0: number, y1: number) => {
    let light = 0;
    for (let y = y0; y <= y1; y += stepY) if (!dark(x, y) && ++light > 1) return false;
    return true;
  };
  let top = 0;
  while (top < h / 3 && rowDark(top, 0, w - 1)) top++;
  let bottom = h - 1;
  while (bottom > (h * 2) / 3 && rowDark(bottom, 0, w - 1)) bottom--;
  let left = 0;
  while (left < w / 3 && colDark(left, top, bottom)) left++;
  let right = w - 1;
  while (right > (w * 2) / 3 && colDark(right, top, bottom)) right--;
  // Bars thinner than 2% are an edge of the artwork, not bars.
  const minY = h * 0.02;
  const minX = w * 0.02;
  if (top < minY) top = 0;
  if (h - 1 - bottom < minY) bottom = h - 1;
  if (left < minX) left = 0;
  if (w - 1 - right < minX) right = w - 1;
  if (top === 0 && left === 0 && bottom === h - 1 && right === w - 1) return null;
  const width = right - left + 1;
  const height = bottom - top + 1;
  if (width < w / 3 || height < h / 3) return null;
  return { x: left, y: top, width, height };
}

/** covers.json releases by folder (refreshed every 10 minutes). */
function coversMap(lib: Biblioteca): Map<string, string> {
  if (coversByFolder && Date.now() - coversByFolder.at < 600_000) return coversByFolder.map;
  const map = new Map<string, string>();
  try {
    const data = JSON.parse(readFileSync(join(lib.root, '.bitchord-library', 'covers', 'covers.json'), 'utf8')) as CoversJson;
    for (const release of Object.values(data.releases ?? {})) {
      if (release.folder && release.cover?.file) map.set(nfc(release.folder), release.cover.file);
    }
  } catch {
    // No covers list.
  }
  coversByFolder = { at: Date.now(), map };
  return map;
}

/** A folder's own cover: covers list, then folder.jpg / cover.jpg / front.jpg. */
function folderCover(lib: Biblioteca, dir: string): Image | null {
  const listed = coversMap(lib).get(dir);
  if (listed) {
    const abs = join(lib.root, '.bitchord-library', 'covers', ...listed.split('/'));
    if (existsSync(abs)) return { data: readFileSync(abs), type: MIME[extOf(abs)] ?? 'image/jpeg' };
  }
  for (const name of ['folder', 'cover', 'front', 'Folder', 'Cover', 'Front']) {
    for (const ext of IMAGE_EXTENSIONS) {
      const entry = lib.index.entries.get(dir ? `${dir}/${name}.${ext}` : `${name}.${ext}`);
      if (entry) return { data: readFileSync(lib.index.abs(entry)), type: MIME[ext] ?? 'image/jpeg' };
    }
  }
  return null;
}

const cacheDir = () => {
  const dir = join(dataDir(), 'covers');
  mkdirSync(dir, { recursive: true });
  return dir;
};

/** A song's embedded cover, cached on disk by path, size and date. */
async function embedded(lib: Biblioteca, rel: string): Promise<Image | null> {
  const entry = lib.index.entries.get(rel);
  if (!entry || entry.kind !== 'audio') return null;
  const key = createHash('sha1').update(`${rel}|${entry.size}|${entry.mtime}`).digest('hex');
  const file = join(cacheDir(), `${key}.img`);
  const none = join(cacheDir(), `${key}.none`);
  if (existsSync(file)) return { data: readFileSync(file), type: 'image/jpeg' };
  if (existsSync(none)) return null;
  const cover = await readCover(lib.tagSource(entry)).catch(() => null);
  if (!cover) {
    writeFileSync(none, '');
    return null;
  }
  writeFileSync(file, cover.data);
  return { data: cover.data, type: cover.format || 'image/jpeg' };
}

async function firstSongCover(lib: Biblioteca, dir: string): Promise<Image | null> {
  const prefix = dir ? `${dir}/` : '';
  const songs = [...lib.index.entries.values()]
    .filter((e) => e.kind === 'audio' && e.p.startsWith(prefix))
    .sort((a, b) => a.p.split('/').length - b.p.split('/').length || a.p.localeCompare(b.p))
    .slice(0, 3);
  for (const song of songs) {
    const image = await embedded(lib, song.p);
    if (image) return image;
  }
  return null;
}

/**
 * The cover of [rel] as seen from folder [ctx]: a song opened from a
 * compilation (often an alias of the single) shows the compilation's cover,
 * the same file opened from its single shows the single's. Order: the
 * folder's own cover (covers list, folder.jpg), then the cover embedded in the
 * folder's own songs that share the album, then the file's own.
 */
async function coverFor(lib: Biblioteca, rel: string, ctx: string | null): Promise<Image | null> {
  const context = ctx === null ? null : nfc(ctx);
  if (context !== null && context !== parentOf(rel)) {
    const own = folderCover(lib, context);
    if (own) return own;
    // A real song of that folder (not an alias), whose cover is the folder's album's.
    const prefix = context ? `${context}/` : '';
    const sibling = [...lib.index.entries.values()].find((e) => e.kind === 'audio' && e.p.startsWith(prefix) && !e.p.slice(prefix.length).includes('/'));
    if (sibling) {
      const image = await embedded(lib, sibling.p);
      if (image) return image;
    }
  }
  return (await embedded(lib, rel)) ?? folderCover(lib, parentOf(rel));
}
