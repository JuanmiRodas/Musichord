import { describe, expect, it } from 'vitest';
import { aliasTarget } from './alias';
import { diffEntries, folderMoves, looksLikeOutage, type Entry } from './diff';
import { webdavId } from './paths';
import { titleKeys as dTitleKeys } from './discography';
import { placeFor } from './importer';
import { sectionFromText, shouldMatchSeriesAlbum } from './ipc';
import { artistOfPath, sameArtist } from './likes';
import { barsBox } from './protocol';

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

describe('barsBox', () => {
  const bitmap = (w: number, h: number, inside: (x: number, y: number) => boolean) => {
    const bmp = new Uint8Array(w * h * 4);
    for (let y = 0; y < h; y++)
      for (let x = 0; x < w; x++) {
        const v = inside(x, y) ? 200 : 0;
        bmp.set([v, v, v, 255], (y * w + x) * 4);
      }
    return bmp;
  };
  it('cuts the black bars around a square artwork in a 4:3 thumbnail', () => {
    const bmp = bitmap(480, 360, (x, y) => y >= 45 && y < 315 && x >= 105 && x < 375);
    expect(barsBox(bmp, 480, 360)).toEqual({ x: 105, y: 45, width: 270, height: 270 });
  });
  it('leaves an image without bars alone', () => {
    expect(barsBox(bitmap(400, 300, () => true), 400, 300)).toBeNull();
  });
});

describe('Likes: covers stay apart from the original', () => {
  it('compares main artists and reads the artist of a file name', () => {
    expect(sameArtist('ZARD', 'SARD UNDERGROUND')).toBe(false);
    expect(sameArtist('Aitana, Fangoria', 'Aitana')).toBe(true);
    expect(sameArtist(undefined, 'ZARD')).toBe(true);
    expect(artistOfPath('Otros artistas/JPOP/SARD UNDERGROUND/マイ フレンド - SARD UNDERGROUND - 2019.m4a')).toBe('SARD UNDERGROUND');
  });
});

describe('Discography matching keys', () => {
  it('joins romaji and Japanese titles and keeps versions apart', () => {
    expect(dTitleKeys('Ame ni Nurete (雨に濡れて)')).toContain('雨に濡れて#');
    expect(dTitleKeys('雨に濡れて')).toEqual(['雨に濡れて#']);
    expect(dTitleKeys('雨に濡れて (Live)')[0]).toBe('雨に濡れて#live');
  });
});

describe('seriesFor album heuristic', () => {
  it('matches anime compilations like Sailor Moon and Slayers while guarding short ambiguous names', () => {
    expect(shouldMatchSeriesAlbum('sailor moon', 'Pretty Guardian Sailor Moon BEST', 'Other', '')).toBe(true);
    expect(shouldMatchSeriesAlbum('slayers', 'SLAYERS MEGUMIXXX', 'Other', '')).toBe(true);
    const peliSection = sectionFromText('Sailor Moon Películas');
    expect(peliSection).toBe('Películas');
    expect(shouldMatchSeriesAlbum('sailor moon', 'Sailor Moon Películas', peliSection, 'Sailor Guardian')).toBe(true);
    expect(shouldMatchSeriesAlbum('犬夜叉', '君がいない未来 ～Do As × 犬夜叉 SPECIAL SINGLE～', 'Other', 'Do As Infinity')).toBe(true);
    expect(shouldMatchSeriesAlbum('k on', 'K-on', 'Other', 'Sakurakou K-ON Bu')).toBe(true);
    expect(shouldMatchSeriesAlbum('fate', 'Fate/Zero Original Soundtrack', 'Soundtracks', 'Yuki Kajiura')).toBe(true);
    expect(shouldMatchSeriesAlbum('noir', 'NOIR blanc dans NOIR', 'Other', 'Kirika Yumura (CV:Houko Kuwashima)')).toBe(true);
    expect(shouldMatchSeriesAlbum('glad', 'glad', 'Other', '森川 美穂')).toBe(false);
    expect(shouldMatchSeriesAlbum('noir', 'Noir', 'Other', 'Some Pop Artist')).toBe(false);
  });
});

describe('importer placeFor', () => {
  it('places FictionJunction YUUKA and Kalafina under Yuki Kajiura instead of creating root folders', () => {
    const fakeLib = {
      root: '/tmp/nonexistent-bib',
      index: {
        entries: new Map([
          ['Yuki Kajiura/FictionJunction/FictionJunction YUUKA/2005 - Destination/01.mp3', {}],
          ['Yuki Kajiura/FictionJunction/2009 - Everlasting Songs/01.mp3', {}],
          ['Yuki Kajiura/Kalafina/2009 - Seventh Heaven/01.mp3', {}],
        ]),
      },
    } as never;
    expect(placeFor(fakeLib, { videoId: 'v1', title: 'nostalgia', artists: ['FictionJunction YUUKA'], album: 'nostalgia', year: 2013 }).folder).toBe(
      'Yuki Kajiura/FictionJunction/FictionJunction YUUKA',
    );
    expect(placeFor(fakeLib, { videoId: 'v2', title: 'oblivious', artists: ['Kalafina'], album: null, year: 2008 }).folder).toBe(
      'Yuki Kajiura/Kalafina',
    );
  });

  it('resolves reversed two-word artist names and colon collab credits into existing folders', () => {
    const fakeLib = {
      root: '/tmp/nonexistent-bib',
      index: {
        entries: new Map([
          ['Suga Shikao/2008 - Funkaholic/01.mp3', {}],
          ['SawanoHiroyuki[nZk]/2017 - 2V-ALK/01.mp3', {}],
          ['Otros artistas/JPOP/FLOW/Okuru Kotoba.m4a', {}],
        ]),
      },
    } as never;
    expect(placeFor(fakeLib, { videoId: 'v3', title: 'Fonoscope', artists: ['Shikao Suga'], album: 'Funkaholic', year: 2008 }).folder).toBe(
      'Suga Shikao',
    );
    expect(placeFor(fakeLib, { videoId: 'v4', title: 'Binary Star', artists: ['SawanoHiroyuki[nZk]:Uru'], album: null, year: 2019 }).folder).toBe(
      'SawanoHiroyuki[nZk]',
    );
    expect(placeFor(fakeLib, { videoId: 'v5', title: 'Sign', artists: ['FLOW'], album: null, year: 2009 }).folder).toBe(
      'Otros artistas/JPOP/FLOW',
    );
  });
});
