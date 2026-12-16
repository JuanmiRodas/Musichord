import { describe, expect, it } from 'vitest';
import type { LibSong, Like } from './api';
import { libraryGroups, primaryArtist, titleKeys } from './libraryModel';

const song = (p: string, t: string, a: string, l: string, extra: Partial<LibSong> = {}): LibSong => ({
  p, sr: null, id: null, y: [], t, a, aa: extra.aa ?? null, l, yr: extra.yr ?? 2010, n: extra.n ?? 1, dn: null, g: null, s: 200, k: null, c: null, ...extra,
});
const like = (f: string, at = 1): Like => ({ key: f, at, f });

describe('Library model', () => {
  it('files a featured artist under the album artist', () => {
    expect(primaryArtist('Aitana, Fangoria')).toBe('Aitana');
    expect(primaryArtist('Allie X feat. Empress Of')).toBe('Allie X');
    const songs = [
      song('Aitana/a.m4a', 'SEGUNDO INTENTO', 'Aitana', 'CUARTO AZUL', { n: 3 }),
      song('Aitana/b.m4a', 'LA CHICA PERFECTA', 'Aitana, Fangoria', 'CUARTO AZUL', { n: 19 }),
    ];
    const groups = libraryGroups([like('Aitana/a.m4a'), like('Aitana/b.m4a')], songs, {}, 'artist', '');
    expect(groups).toHaveLength(1);
    expect(groups[0]!.rows.map((r) => r.track)).toEqual([3, 19]);
  });

  it('folds singles into the album that has them, then into a compilation', () => {
    const album = Array.from({ length: 10 }, (_, i) => song(`Aimer/Album/${i}.m4a`, `Song ${i}`, 'Aimer', 'Walpurgis', { n: i + 1, yr: 2021 }));
    const best = [10, 11, 12].map((i) => song(`Aimer/Best/${i}.m4a`, `Hit ${i}`, 'Aimer', 'BEST SELECTION', { n: i, yr: 2022 }));
    const singles = [
      song('Aimer/S1/x.m4a', 'Song 1', 'Aimer', 'Single One', { yr: 2020 }),
      song('Aimer/S2/x.m4a', 'Song 2', 'Aimer', 'Single Two', { yr: 2020 }),
      song('Aimer/S3/x.m4a', 'Hit 10', 'Aimer', 'Single Three', { yr: 2019 }),
      song('Aimer/S4/x.m4a', 'Hit 11', 'Aimer', 'Single Four', { yr: 2019 }),
      song('Aimer/S5/x.m4a', 'Lonely', 'Aimer', 'Single Five', { yr: 2018 }),
    ];
    const likes = singles.map((s) => like(s.p));
    const groups = libraryGroups(likes, [...album, ...best, ...singles], {}, 'artist', '');
    expect(groups.map((g) => [g.title, g.rows.length]).sort()).toEqual([
      ['BEST SELECTION', 2],
      ['Single Five', 1],
      ['Walpurgis', 2],
    ]);
  });

  it('keeps live and cover versions apart', () => {
    expect(titleKeys('Fukaimori (深い森)')).toContain('深い森#');
    expect(titleKeys('Fukai Mori (深い森) (Cover)').every((k) => k.endsWith('#cover'))).toBe(true);
  });
});
