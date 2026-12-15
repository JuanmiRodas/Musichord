import { createHash } from 'node:crypto';
import { sep } from 'node:path';

/**
 * BitChord Audio: paths inside Biblioteca. pCloud Drive keeps names as their
 * bytes (created in NFD), and every mapping file names them relative to
 * Biblioteca in NFC with forward slashes.
 */
export const nfc = (s: string) => s.normalize('NFC');
export const nfd = (s: string) => s.normalize('NFD');

/** Relative NFC path of an absolute one under root, or null when it is outside. */
export function relOf(root: string, abs: string): string | null {
  const r = root.endsWith(sep) ? root : root + sep;
  if (!abs.startsWith(r)) return null;
  return nfc(abs.slice(r.length).split(sep).join('/'));
}

export const parentOf = (rel: string) => (rel.includes('/') ? rel.slice(0, rel.lastIndexOf('/')) : '');
export const nameOf = (rel: string) => rel.slice(rel.lastIndexOf('/') + 1);
export const extOf = (rel: string) => {
  const name = nameOf(rel);
  const dot = name.lastIndexOf('.');
  return dot > 0 ? name.slice(dot + 1).toLowerCase() : '';
};

export const AUDIO_EXTENSIONS = new Set(['m4a', 'mp3', 'flac', 'aac', 'wav', 'aiff', 'aif', 'ogg', 'opus', 'alac', 'wma']);
export const IMAGE_EXTENSIONS = new Set(['jpg', 'jpeg', 'png', 'webp']);

export type EntryKind = 'audio' | 'alias' | 'image' | 'other';
export function kindOf(rel: string): EntryKind {
  const ext = extOf(rel);
  if (AUDIO_EXTENSIONS.has(ext)) return 'audio';
  if (ext === 'alias') return 'alias';
  if (IMAGE_EXTENSIONS.has(ext)) return 'image';
  return 'other';
}

/** Hidden or system names the app never lists nor watches. */
export const isHidden = (name: string) => name.startsWith('.') || name === 'Icon\r' || name.endsWith('.tmp');

/** First hex character of sha1(path): how the catalog shards `paths/` and `moves/`. */
export const shardOf = (rel: string) => createHash('sha1').update(nfc(rel)).digest('hex')[0]!;

/** The phone's id of a Biblioteca file: its WebDAV URL (LIBRARY_LINK.md, song-links `o`). */
export function webdavId(host: string, rel: string): string {
  const encoded = nfc(rel)
    .split('/')
    .map((segment) => encodeURIComponent(segment).replace(/%28/g, '(').replace(/%29/g, ')'))
    .join('/');
  return `webdav:https://${host}/Biblioteca/${encoded}`;
}

/** "bc-<uuid5 of the path>": a song-links id for a file without BITCHORD_ID. */
export function uuid5Id(rel: string): string {
  // RFC 4122 URL namespace.
  const ns = Buffer.from('6ba7b8119dad11d180b400c04fd430c8', 'hex');
  const hash = createHash('sha1').update(Buffer.concat([ns, Buffer.from(nfc(rel), 'utf8')])).digest();
  hash[6] = (hash[6]! & 0x0f) | 0x50;
  hash[8] = (hash[8]! & 0x3f) | 0x80;
  const h = hash.subarray(0, 16).toString('hex');
  return `bc-${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20, 32)}`;
}
