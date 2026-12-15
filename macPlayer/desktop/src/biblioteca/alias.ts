import { nfc } from './paths';

/**
 * BitChord Audio: where a Finder alias (`.alias`, a bookmark: "book…mark…")
 * points, as a path relative to Biblioteca. The bookmark keeps the target's
 * path as a run of UTF-8 string records (type 0x0101): Users, juanmi,
 * pCloud Drive, Biblioteca, …, file name. Null when it isn't one, or points
 * outside Biblioteca.
 */
export function aliasTarget(bytes: Buffer): string | null {
  if (bytes.length < 64 || bytes.toString('latin1', 0, 4) !== 'book') return null;
  // Header length: at 0x0C in plain bookmarks, at 0x10 in Finder's alias files ("book\0\0\0\0mark\0\0\0\0").
  let header = bytes.readUInt32LE(0x0c);
  if (header === 0 || header >= bytes.length) header = bytes.readUInt32LE(0x10);
  if (header < 16 || header + 8 > bytes.length) return null;
  const tocOffset = bytes.readUInt32LE(header);
  const end = Math.min(bytes.length, header + tocOffset);
  const parts: string[] = [];
  let o = header + 4;
  let started = false;
  while (o + 8 <= end) {
    const length = bytes.readUInt32LE(o);
    const type = bytes.readUInt32LE(o + 4);
    if (o + 8 + length > bytes.length) break;
    if (type === 0x0101) {
      parts.push(nfc(bytes.toString('utf8', o + 8, o + 8 + length)));
      started = true;
    } else if (started) break;
    o += 8 + ((length + 3) & ~3);
  }
  const at = parts.indexOf('Biblioteca');
  if (at < 0 || at === parts.length - 1) return null;
  return parts.slice(at + 1).join('/');
}
