import { describe, expect, it } from 'vitest';
import type { LibSong, Like } from './api';
import { libraryGroups, libraryRows, groupsOf, primaryArtist, titleKeys } from './libraryModel';
import type { MappedAlbum } from './api';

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

  it('folds likes into the mapped album that has them, even when your file is in a single', () => {
    const songs = [
      song('Aimer/Torches/1.m4a', 'Torches', 'Aimer', 'Torches', { n: 1, s: 294, yr: 2019 }),
      song('Aimer/Torches/2.m4a', 'Blind to you', 'Aimer', 'Torches', { n: 2, s: 282, yr: 2019 }),
      song('Aimer/Haru/1.m4a', 'Haru wa Yuku (春はゆく)', 'Aimer', 'Haru wa Yuku / marie', { n: 1, s: 305, yr: 2020 }),
      song('Aimer/Haru/2.m4a', 'marie', 'Aimer', 'Haru wa Yuku / marie', { n: 2, s: 306, yr: 2020 }),
      song('Aimer/Hana/5.m4a', 'Haru wa Yuku the late spring ver.', 'Aimer', 'Hana no Uta / I beg you / Haru wa Yuku', { n: 5, s: 334, yr: 2020 }),
      song('Aimer/Walpurgis/2.m4a', 'STAND-ALONE', 'Aimer', 'Walpurgis', { n: 2, s: 286, yr: 2021 }),
    ];
    const t = (n: number, title: string, s: number, f: string | null = null) => ({ d: 1, n, t: title, y: `v${n}`, s, f });
    const walpurgis: MappedAlbum = {
      id: 'MPREb_walp', artist: 'Aimer', title: 'Walpurgis', type: 'album', year: 2021, thumbnail: 'w.jpg', folders: ['Aimer/Walpurgis'],
      tracks: [t(1, 'Walpurgis -prologue', 144), t(2, 'STAND-ALONE', 286, 'Aimer/Walpurgis/2.m4a'), t(3, 'cold rain', 230), t(4, 'Trill', 321), t(5, 'Chikyuugi', 233), t(6, 'SPARK-AGAIN', 243), t(7, 'wonderland', 304),
        t(8, 'Torches', 295, 'Aimer/Torches/1.m4a'), t(9, 'marie', 307, 'Aimer/Haru/2.m4a'), t(13, '春はゆく - haruhayuku', 306, 'Aimer/Haru/1.m4a')],
    };
    const likes = songs.map((s) => like(s.p));
    const groups = groupsOf(libraryRows(likes, songs, {}, [walpurgis]), 'artist');
    const byTitle = Object.fromEntries(groups.map((g) => [g.title, g.rows.map((r) => r.title)]));
    expect(byTitle['Walpurgis']).toEqual(['STAND-ALONE', 'Torches', 'marie', 'Haru wa Yuku (春はゆく)']);
    expect(byTitle['Torches']).toEqual(['Blind to you']);
    expect(byTitle['Haru wa Yuku / marie']).toBeUndefined();
    // Another version is another recording.
    expect(byTitle['Hana no Uta / I beg you / Haru wa Yuku']).toEqual(['Haru wa Yuku the late spring ver.']);
  });
});
