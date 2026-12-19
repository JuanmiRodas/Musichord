import { describe, expect, it } from 'vitest';
import type { LibSong, Like } from './api';
import { libraryGroups, libraryRows, groupsOf, primaryArtist, sameRecording, titleKeys } from './libraryModel';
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
    expect(titleKeys('Fish (Castellano)').some((k) => titleKeys('Fish').includes(k))).toBe(false);
    expect(titleKeys('Fish (Castellano)').some((k) => titleKeys('Fish (Latino)').includes(k))).toBe(false);
    expect(
      titleKeys('Fish', 'One Piece/Canciones en español/Fish.m4a').some((k) =>
        titleKeys('Fish', 'One Piece/Singles/Fish.m4a').includes(k),
      ),
    ).toBe(false);
    expect(titleKeys('Houki Boshi (sub español)').some((k) => titleKeys('Houki Boshi').includes(k))).toBe(true);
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

  it('prioritizes main studio albums over compilations and singles, and orders newest first', () => {
    const songs = [
      song('Aimer/Singles/Torches.m4a', 'Torches', 'Aimer', 'Torches', { n: 1, s: 295, yr: 2019 }),
      song('Aimer/Singles/BraveShine.m4a', 'Brave Shine', 'Aimer', 'Brave Shine', { n: 1, s: 232, yr: 2015 }),
      song('Aimer/Singles/Dareka.m4a', 'Dare ka, Umi wo', 'Aimer', 'Dareka, Umi wo. EP', { n: 1, s: 294, yr: 2014 }),
      song('Aimer/Singles/Kimiwo.m4a', 'Kimi wo Matsu', 'Aimer', 'DAWN', { n: 3, s: 268, yr: 2015 }),
      song('Aimer/Singles/Rei.m4a', 'RE:I AM', 'Aimer', 'RE:I AM', { n: 1, s: 344, yr: 2013 }),
    ];
    const t = (n: number, title: string, s: number, f: string | null = null) => ({ d: 1, n, t: title, y: `v${n}`, s, f });
    const dawn: MappedAlbum = {
      id: 'MPREb_dawn',
      artist: 'Aimer',
      title: 'DAWN',
      type: 'album',
      year: 2015,
      thumbnail: null,
      folders: ['Aimer/2015 - DAWN'],
      tracks: [t(1, 'MOON RIVER -prologue', 120), t(3, 'Kimi wo Matsu', 268, 'Aimer/Singles/Kimiwo.m4a'), t(8, 'Dare ka, Umi wo', 294), t(10, 'Brave Shine', 232, 'Aimer/Singles/BraveShine.m4a'), t(12, 'DAWN', 310), t(13, 'MOON RIVER', 119), t(2, 'Believe Be:leave', 323)],
    };
    const best: MappedAlbum = {
      id: 'MPREb_noir',
      artist: 'Aimer',
      title: 'BEST SELECTION "noir"',
      type: 'compilation',
      year: 2017,
      thumbnail: null,
      folders: ['Aimer/2017 - BEST SELECTION noir'],
      tracks: [t(1, 'Brave Shine', 232), t(2, 'Dare ka, Umi wo', 294), t(3, 'RE:I AM', 344), t(4, 'Torches', 295)],
    };
    const walpurgis: MappedAlbum = {
      id: 'dir:Aimer/2021 - Walpurgis',
      artist: 'Aimer',
      title: 'Walpurgis',
      type: 'album',
      year: 2021,
      thumbnail: null,
      folders: ['Aimer/2021 - Walpurgis'],
      tracks: Array.from({ length: 14 }, (_, i) => (i === 7 ? t(8, 'Torches', 295, 'Aimer/Singles/Torches.m4a') : t(i + 1, `Track ${i + 1}`, 240))),
    };
    const likes = songs.map((s) => like(s.p));
    const groups = groupsOf(libraryRows(likes, songs, {}, [dawn, best, walpurgis]), 'artist');
    // Main albums (Walpurgis 2021, DAWN 2015) win over compilation (BEST SELECTION "noir"), newest first.
    expect(groups.map((g) => `${g.title} (${g.year})`)).toEqual([
      'Walpurgis (2021)',
      'DAWN (2015)',
      'RE:I AM (2013)',
    ]);
    // dir: mapped albums retain albumId so Extended loads the full mapped tracklist.
    expect(groups[0]!.rows[0]!.albumId).toBe('dir:Aimer/2021 - Walpurgis');
  });

  it('never lets a dir: release overwrite Open a Door, and resolves 1-track singles with year and pCloud file', () => {
    const songs = [
      song('Aimer/2023 - Open α Door/01 - Open α Door.m4a', 'Open α Door - Open a Door', 'Aimer', 'Open α Door', { n: 1, s: 77, yr: 2023 }),
      song('Aimer/Singles/2022 - Zankyosanka/01 - Zankyosanka.m4a', 'Zankyosanka (残響散歌)', 'Aimer', 'Zankyosanka', { n: 1, s: 185, yr: 2022 }),
      song('Aimer/Singles/2022 - Deep down/01 - Deep down.m4a', 'Deep down', 'Aimer', 'Deep down', { n: 1, s: 227, yr: 2022 }),
      song('Aimer/Singles/2022 - Oaiko/01 - Oaiko.m4a', 'Oaiko (オアイコ)', 'Aimer', 'Oaiko', { n: 1, s: 237, yr: 2022 }),
      song('Aimer/太陽が昇らない世界 - A World Where the Sun Never Rises.m4a', 'Taiyou ga Noboranai Sekai - A World Where the Sun Never Rises (太陽が昇らない世界 - A World Where the Sun Never Rises)', 'Aimer', 'A World Where the Sun Never Rises', { s: 170 }),
    ];
    const t = (n: number, title: string, s: number, f: string | null = null, y = `v${n}`) => ({ d: 1, n, t: title, y, s, f });
    const openADoor: MappedAlbum = {
      id: 'MPREb_open',
      artist: 'Aimer',
      title: 'Open a Door',
      type: 'album',
      year: 2023,
      thumbnail: null,
      folders: ['Aimer/2023 - Open α Door'],
      tracks: [
        t(1, 'Open α Door - Open a Door', 77, 'Aimer/2023 - Open α Door/01 - Open α Door.m4a'),
        t(2, '残響散歌 - Zankyosanka', 185, 'Aimer/Singles/2022 - Zankyosanka/01 - Zankyosanka.m4a'),
        t(3, 'Resonantia', 230),
        t(4, 'Deep down', 227, 'Aimer/Singles/2022 - Deep down/01 - Deep down.m4a'),
        t(5, '朝が来る - Asa ga kuru', 294),
        t(6, 'オアイコ - Oaiko', 237, 'Aimer/Singles/2022 - Oaiko/01 - Oaiko.m4a'),
        t(7, 'SKYLIGHT', 214),
      ],
    };
    const bogusDir: MappedAlbum = {
      id: 'dir:Aimer',
      artist: 'Aimer',
      title: 'Open a Door',
      type: 'single',
      year: 2023,
      thumbnail: null,
      folders: ['Aimer'],
      tracks: [t(0, 'Open α Door - Open a Door', 77), t(0, 'Taiyou', 170)],
    };
    const worldSingle: MappedAlbum = {
      id: 'MPREb_world',
      artist: 'Aimer',
      title: 'A World Where the Sun Never Rises',
      type: 'single',
      year: 2025,
      thumbnail: 'world.jpg',
      folders: [],
      tracks: [t(1, '太陽が昇らない世界 - A World Where the Sun Never Rises', 171, 'Aimer/太陽が昇らない世界 - A World Where the Sun Never Rises.m4a', 'rspzC40lGVk')],
    };
    const likes: Like[] = [
      like('Aimer/2023 - Open α Door/01 - Open α Door.m4a'),
      like('Aimer/Singles/2022 - Zankyosanka/01 - Zankyosanka.m4a'),
      like('Aimer/Singles/2022 - Deep down/01 - Deep down.m4a'),
      like('Aimer/Singles/2022 - Oaiko/01 - Oaiko.m4a'),
      { key: 'y:rspzC40lGVk', at: 2, y: ['rspzC40lGVk'], t: '太陽が昇らない世界 - A World Where the Sun Never Rises', a: 'Aimer', l: 'A World Where the Sun Never Rises', s: 171 },
    ];
    const groups = groupsOf(libraryRows(likes, songs, {}, [openADoor, bogusDir, worldSingle]), 'artist');
    expect(groups.map((g) => `${g.title} (${g.year})`)).toEqual([
      'A World Where the Sun Never Rises (2025)',
      'Open a Door (2023)',
    ]);
    expect(groups[0]!.rows[0]!.own?.p).toBe('Aimer/太陽が昇らない世界 - A World Where the Sun Never Rises.m4a');
    expect(groups[1]!.rows).toHaveLength(4);
    expect(groups[1]!.rows[0]!.albumFolder).toBe('Aimer/2023 - Open α Door');
  });

  it('matches feat. and with <artist> in sameRecording and skips shared non-title parens', () => {
    expect(sameRecording('Ninelie (feat. chelly)', 262, 'ninelie with chelly (EGOIST)', 261.8)).toBe(true);
    expect(sameRecording('for ロンリー - For Lonely (feat. Mao Abe)', 292, 'for Lonely with Abe Mao', 292)).toBe(true);
    expect(sameRecording('Come With Me', 200, 'Come', 200)).toBe(false);
    expect(sameRecording('Natsu wo Matsu Sail no You ni (夏を待つセイル(帆)のように)', 273, '夏を待つセイル(帆)のように', 273)).toBe(true);
    expect(sameRecording('Antártida (Acústica)', 240, 'Esperando Un Resplandor (acústica)', 240)).toBe(false);
    expect(sameRecording("Nothing New (Taylor's Version) (From The Vault)", 250, "Forever Winter (Taylor's Version) (From The Vault)", 250)).toBe(false);
    expect(sameRecording('Tenía Tanto Que Darte (Edición 20 aniversario)', 206, 'Tenía tanto que darte', 208)).toBe(false);
    expect(sameRecording('Idiota (Edición 20 aniversario)', 198, 'Idiota', 198)).toBe(false);
    expect(sameRecording('En qué estrella estará', 138, 'En qué estrella estará', 210)).toBe(false);
    expect(sameRecording('Song (2020 Remaster)', 210, 'Song', 210)).toBe(true);
  });
});
