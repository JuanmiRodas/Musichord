import { describe, expect, it } from 'vitest';
import { aliasTarget } from './alias';
import { diffEntries, folderMoves, looksLikeOutage, type Entry } from './diff';
import { webdavId } from './paths';

const e = (p: string, size: number, ino = 0): Entry => ({ p, raw: p, ino, size, mtime: 1000, kind: 'audio' });

describe('diffEntries', () => {
  it('reads a rename by inode as a move', () => {
    const changes = diffEntries([e('A/x.m4a', 5000, 7)], [e('A/y.m4a', 5000, 7)]);
    expect(changes).toEqual([{ kind: 'move', from: 'A/x.m4a', to: 'A/y.m4a', size: 5000 }]);
  });
  it('reads a unique size as a move when inodes changed', () => {
    const changes = diffEntries([e('A/x.m4a', 5000, 1)], [e('B/x.m4a', 5000, 2)]);
    expect(changes[0]).toMatchObject({ kind: 'move', from: 'A/x.m4a', to: 'B/x.m4a' });
  });
  it('keeps unrelated files as add and remove', () => {
    const changes = diffEntries([e('A/x.m4a', 5000)], [e('A/z.m4a', 6000)]);
    expect(changes.map((c) => c.kind).sort()).toEqual(['add', 'remove']);
  });
  it('groups a folder rename', () => {
    const changes = diffEntries(
      [e('Bleach/Singles/A/01.m4a', 5000, 1), e('Bleach/Singles/A/02.m4a', 6000, 2)],
      [e('Bleach/Singles/B/01.m4a', 5000, 1), e('Bleach/Singles/B/02.m4a', 6000, 2)],
    );
    expect(folderMoves(changes)).toEqual([{ from: 'Bleach/Singles/A', to: 'Bleach/Singles/B', files: 2 }]);
  });
  it('holds a listing that lost everything', () => {
    const before = Array.from({ length: 200 }, (_, i) => e(`A/${i}.m4a`, 5000 + i));
    expect(looksLikeOutage(diffEntries(before, []), before.length)).toBe(true);
  });
});

describe('aliasTarget', () => {
  it('finds the path after Biblioteca', () => {
    const parts = ['Users', 'juanmi', 'pCloud Drive', 'Biblioteca', 'Zatch Bell', 'Singles', 'x.mp3'];
    const records = parts.map((p) => {
      const data = Buffer.from(p, 'utf8');
      const padded = Buffer.alloc((data.length + 3) & ~3);
      data.copy(padded);
      const head = Buffer.alloc(8);
      head.writeUInt32LE(data.length, 0);
      head.writeUInt32LE(0x0101, 4);
      return Buffer.concat([head, padded]);
    });
    const body = Buffer.concat(records);
    const header = Buffer.alloc(0x38);
    header.write('book', 0, 'latin1');
    header.write('mark', 8, 'latin1');
    header.writeUInt32LE(0x38, 0x10);
    const toc = Buffer.alloc(4);
    toc.writeUInt32LE(body.length + 4, 0);
    expect(aliasTarget(Buffer.concat([header, toc, body]))).toBe('Zatch Bell/Singles/x.mp3');
  });
});

describe('webdavId', () => {
  it('names a file as the phone does', () => {
    expect(webdavId('ewebdav.pcloud.com', 'Pokémon/Singles/a (b).m4a')).toBe(
      'webdav:https://ewebdav.pcloud.com/Biblioteca/Pok%C3%A9mon/Singles/a%20(b).m4a',
    );
  });
});
