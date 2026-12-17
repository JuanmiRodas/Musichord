import { describe, expect, it } from 'vitest';
import { artistAlbums, type AlbumFile } from './albums';

const file = (p: string, t: string, a: string, s: number, k = 320, l: string | null = null, n: number | null = null): AlbumFile => ({
  p, id: null, y: [], t, a, aa: null, l, yr: null, n, dn: null, s, k,
});
const track = (videoId: string, title: string, durationSec: number) => ({ videoId, title, durationSec, artists: ['See-Saw'] });

describe('artistAlbums', () => {
  const B = 'Otros artistas/JPOP/See-Saw';
  const files = [
    file(`${B}/2003 - early best/03 - Usubeni - See-Saw - early best - 2003.mp3`, 'Usubeni', 'See-Saw', 302, 192, 'early best', 3),
    file(`${B}/2003 - early best/14 - Mata Aerukara - See-Saw - early best - 2003.mp3`, 'Mata Aerukara', 'See-Saw', 271, 192, 'early best', 14),
    file(`${B}/2003 - early best/14 - Mata Aerukara - Chiaki Ishikawa - early best - 2003.mp3`, 'Mata Aerukara', 'Chiaki Ishikawa', 272, 320, 'early best', 14),
    file(`${B}/2003 - early best/06 - Chao Tokyo - See-Saw - early best - 2003.mp3`, 'Chao Tokyo', 'See-Saw', 267, 192, 'early best', 6),
    file(`${B}/2003 - early best/2-13 - SUHADA (NO MAKE) - See-Saw - early best - 2003.mp3`, 'SUHADA (NO MAKE)', 'See-Saw', 279, 192, 'early best', 13),
    file(`${B}/2020 - Complete Best Scene/2-09 - Mata Aerukara.m4a`, 'Mata Aerukara', 'See-Saw', 270, 320, 'Complete Best Scene', 9),
    file(`${B}/2020 - Complete Best Scene/2-13 - SUHADA (NO MAKE).m4a`, 'SUHADA (NO MAKE)', 'See-Saw', 279, 320, 'Complete Best Scene', 13),
    file(`${B}/2020 - Complete Best Scene/1-01 - Usubeni.m4a`, 'Usubeni', 'See-Saw', 301, 320, 'Complete Best Scene', 1),
    file(`${B}/See-Saw Complete Best -See-Saw-Scene/2-09 - Mata Aerukara.m4a`, 'Mata Aerukara', 'See-Saw', 270, 256, 'See-Saw Complete Best -See-Saw-Scene-', 9),
    file(`${B}/See-Saw Complete Best -See-Saw-Scene/2-13 - SUHADA (NO MAKE).m4a`, 'SUHADA (NO MAKE)', 'See-Saw', 279, 256, 'See-Saw Complete Best -See-Saw-Scene-', 13),
    file(`${B}/See-Saw Complete Best -See-Saw-Scene/1-01 - Usubeni.m4a`, 'Usubeni', 'See-Saw', 301, 256, 'See-Saw Complete Best -See-Saw-Scene-', 1),
    file(`Anime/.hack/Openings/01 - Obsession - See-Saw.m4a`, 'Obsession', 'See-Saw', 250),
  ];
  const disco = {
    artist: 'See-Saw',
    artistId: null,
    releases: [
      { id: 'MPREb_early', title: 'early best', subtitle: 'Album • 2003', thumbnail: 'early.jpg', tracks: [track('u1', 'Usubeni', 302), track('c1', 'Chao Tokyo', 267), track('m1', 'Mata Aerukara', 271), track('o1', 'Obsession', 250)] },
      { id: 'MPREb_scene', title: 'See-Saw Complete Best -See-Saw-Scene-', subtitle: 'Album • 2020', thumbnail: 'scene.jpg', tracks: [track('u2', 'Usubeni', 301), track('m2', 'Mata Aerukara', 270), track('s2', 'SUHADA (NO MAKE)', 279)] },
    ],
  };
  const { albums, issues } = artistAlbums('See-Saw', files, disco);

  it('links each folder to its release, with its own tracklist and cover', () => {
    const early = albums.find((a) => a.id === 'MPREb_early')!;
    expect(early.thumbnail).toBe('early.jpg');
    expect(early.folders).toEqual([`${B}/2003 - early best`]);
    expect(early.tracks.map((t) => t.t)).toEqual(['Usubeni', 'Chao Tokyo', 'Mata Aerukara', 'Obsession']);
    // The better copy, tagged as the artist; a track from a series folder is still yours.
    expect(early.tracks[2]!.f).toContain('Mata Aerukara - See-Saw - early best');
    expect(early.tracks[3]!.f).toBe('Anime/.hack/Openings/01 - Obsession - See-Saw.m4a');
  });
  it('flags the duplicate copy, the stray and the doubled folder', () => {
    expect(issues.find((i) => i.kind === 'duplicate-song')).toMatchObject({ files: [expect.stringContaining('Chiaki Ishikawa')] });
    expect(issues.find((i) => i.kind === 'stray')).toMatchObject({ files: [expect.stringContaining('2-13 - SUHADA')], belongsTo: expect.stringContaining('Complete Best') });
    expect(issues.find((i) => i.kind === 'duplicate-folder')?.files).toHaveLength(2);
    expect(albums.filter((a) => a.id.startsWith('dir:'))).toEqual([]);
  });

  it('resolves macOS aliases to their real audio files, keeps disc/track from filename, and separates versions and live tracks', () => {
    const A = 'Aimer';
    const aimerFiles = [
      file(`${A}/Singles/2019 - Torches/01 - Torches - Aimer - Torches - 2019.m4a`, 'Torches', 'Aimer', 295, 320, 'Torches', 1),
      file(`${A}/Singles/2019 - Torches/04 - Black Bird (Aimer 'soleil et pluie' Asia Tour in Shanghai) - Aimer - Torches - 2019.m4a`, "Black Bird (Aimer 'soleil et pluie' Asia Tour in Shanghai)", 'Aimer', 250, 320, 'Torches', 4),
      file(`${A}/Singles/2020 - Haru wa Yuku marie/01 - haruhayuku (春はゆく) - Aimer.m4a`, 'haruhayuku (春はゆく)', 'Aimer', 303, 320, 'Haru wa Yuku marie', 1),
      file(`${A}/Singles/2020 - Haru wa Yuku marie/02 - marie - Aimer.m4a`, 'marie', 'Aimer', 306, 320, 'Haru wa Yuku marie', 2),
      file(`${A}/Singles/2020 - Hana no Uta/05 - 春はゆく the late spring ver - Aimer.m4a`, 'Haru wa Yuku the late spring ver (春はゆく the late spring ver)', 'Aimer', 334, 320, 'Hana no Uta', 5),
      file(`${A}/2021 - Walpurgis/02 - STAND-ALONE - Aimer.m4a`, 'STAND-ALONE', 'Aimer', 286, 320, 'Walpurgis', 2),
      file(`${A}/2022 - Hoshi no Kieta Yoru ni/2-02 - Trill -starless night ver.- (トリル -starless night ver.-) - Aimer.m4a`, 'Trill -starless night ver.- (トリル -starless night ver.-)', 'Aimer', 331, 320, 'Hoshi no Kieta Yoru ni', 2),
      file(`${A}/2022 - Hoshi no Kieta Yoru ni/2-03 - grace note - Aimer.m4a`, 'grace note', 'Aimer', 301, 320, 'Hoshi no Kieta Yoru ni', 1),
      file(`${A}/Lives/Black Bird.m4a`, 'Black Bird', 'Aimer', 250, 320, 'Live', 1),
    ];
    const aliases = [
      { p: `${A}/2021 - Walpurgis/08 - Torches.alias`, target: `${A}/Singles/2019 - Torches/01 - Torches - Aimer - Torches - 2019.m4a` },
      { p: `${A}/2021 - Walpurgis/09 - marie.alias`, target: `${A}/Singles/2020 - Haru wa Yuku marie/02 - marie - Aimer.m4a` },
      { p: `${A}/2021 - Walpurgis/13 - Haru wa Yuku.alias`, target: `${A}/Singles/2020 - Haru wa Yuku marie/01 - haruhayuku (春はゆく) - Aimer.m4a` },
      { p: `${A}/2022 - Hoshi no Kieta Yoru ni/1-09 - Blind to you.alias`, target: `${A}/Singles/2019 - Torches/01 - Torches - Aimer - Torches - 2019.m4a` },
    ];
    const aimerDisco = {
      artist: 'Aimer',
      artistId: null,
      releases: [
        {
          id: 'MPREb_walp',
          title: 'Walpurgis',
          subtitle: 'Album • 2021',
          thumbnail: 'walp.jpg',
          tracks: [
            track('w2', 'STAND-ALONE', 286),
            track('w8', 'Torches', 295),
            track('w9', 'marie', 307),
            track('w13', '春はゆく - haruhayuku', 305),
            track('w14', 'Black Bird', 250),
          ],
        },
        {
          id: 'MPREb_hana',
          title: 'Hana no Uta',
          subtitle: 'Single • 2020',
          thumbnail: null,
          tracks: [track('h5', 'Haru wa Yuku -the late spring ver.-', 334)],
        },
      ],
    };
    const res = artistAlbums('Aimer', aimerFiles, aimerDisco, aliases);
    const walp = res.albums.find((a) => a.id === 'MPREb_walp')!;
    expect(walp.folders).toEqual([`${A}/2021 - Walpurgis`]);
    expect(walp.tracks.find((t) => t.y === 'w8')?.f).toBe(`${A}/Singles/2019 - Torches/01 - Torches - Aimer - Torches - 2019.m4a`);
    expect(walp.tracks.find((t) => t.y === 'w9')?.f).toBe(`${A}/Singles/2020 - Haru wa Yuku marie/02 - marie - Aimer.m4a`);
    expect(walp.tracks.find((t) => t.y === 'w13')?.f).toBe(`${A}/Singles/2020 - Haru wa Yuku marie/01 - haruhayuku (春はゆく) - Aimer.m4a`);
    // Live recordings (Asia Tour / Lives folder) never match the studio Black Bird track.
    expect(walp.tracks.find((t) => t.y === 'w14')?.f).toBeNull();
    // "the late spring ver" without dot matches "-the late spring ver.-" on YouTube Music.
    const hana = res.albums.find((a) => a.id === 'MPREb_hana')!;
    expect(hana.tracks[0]?.f).toBe(`${A}/Singles/2020 - Hana no Uta/05 - 春はゆく the late spring ver - Aimer.m4a`);
    // Folder-only album keeps disc & track from filename ("2-03") and resolves alias paths.
    const hoshi = res.albums.find((a) => a.id === `dir:${A}/2022 - Hoshi no Kieta Yoru ni`)!;
    expect(hoshi.tracks.find((t) => t.t === 'grace note')).toMatchObject({ d: 2, n: 3 });
    expect(hoshi.tracks.find((t) => t.d === 1 && t.n === 9)?.f).toBe(`${A}/Singles/2019 - Torches/01 - Torches - Aimer - Torches - 2019.m4a`);
    // Newest album first.
    expect(res.albums[0]!.year).toBe(2022);
  });

  it('skips artist container root folders when subfolders exist and keeps THE FIRST TAKE apart from studio', () => {
    const A = 'Aimer';
    const files = [
      file(`${A}/Open α Door - Open a Door - Aimer - 2023.m4a`, 'Open α Door - Open a Door', 'Aimer', 77, 256, 'Open a Door', null),
      file(`${A}/太陽が昇らない世界 - A World Where the Sun Never Rises.m4a`, 'Taiyou ga Noboranai Sekai - A World Where the Sun Never Rises (太陽が昇らない世界 - A World Where the Sun Never Rises)', 'Aimer', 170, 313, 'A World Where the Sun Never Rises', null),
      file(`${A}/2023 - Open α Door/01 - Open α Door.m4a`, 'Open α Door - Open a Door', 'Aimer', 77, 320, 'Open α Door', 1),
      { ...file(`${A}/Singles/2022 - Zankyosanka/01 - Zankyosanka.m4a`, 'Zankyosanka (残響散歌)', 'Aimer', 185, 320, 'Zankyosanka', 1), y: ['3JnZ9YJJsh4'] },
    ];
    const disco = {
      artist: 'Aimer',
      artistId: null,
      releases: [
        { id: 'MPREb_open', title: 'Open a Door', subtitle: 'Album • 2023', thumbnail: null, tracks: [track('o1', 'Open α Door - Open a Door', 77), track('o2', '残響散歌 - Zankyosanka', 185)] },
        { id: 'MPREb_world', title: 'A World Where the Sun Never Rises', subtitle: 'Single • 2025', thumbnail: null, tracks: [track('w1', '太陽が昇らない世界 - A World Where the Sun Never Rises', 171)] },
        { id: 'MPREb_ft', title: 'Zankyosanka (From "THE FIRST TAKE")', subtitle: 'Single • 2022', thumbnail: null, tracks: [track('3JnZ9YJJsh4', '残響散歌 (From "THE FIRST TAKE") - Zankyosanka (From "THE FIRST TAKE")', 185)] },
      ],
    };
    const res = artistAlbums('Aimer', files, disco);
    expect(res.albums.some((a) => a.id === `dir:${A}`)).toBe(false);
    expect(res.albums.find((a) => a.id === 'MPREb_world')?.tracks[0]?.f).toBe(`${A}/太陽が昇らない世界 - A World Where the Sun Never Rises.m4a`);
    const ft = res.albums.find((a) => a.id === 'MPREb_ft')!;
    expect(ft.folders).toEqual([]);
    expect(ft.tracks[0]?.f).toBeNull();
  });

  it('links "with <Artist>" tracks in daydream cleanly to feat. tracks on YouTube Music', () => {
    const A = 'Aimer';
    const files = [
      file(`${A}/2016 - daydream/02 - ninelie with chelly (EGOIST) - Aimer - daydream - 2016.m4a`, 'ninelie with chelly (EGOIST)', 'Aimer', 262, 320, 'daydream', 2),
      file(`${A}/Singles/2014 - Dareka, Umi wo. EP/03 - for Lonely with Abe Mao.m4a`, 'for Lonely with Abe Mao', 'Aimer', 292, 320, 'Dareka, Umi wo. EP', 3),
    ];
    const aliases = [
      { p: `${A}/2016 - daydream/05 - for Lonely with Abe Mao - Aimer - Dareka, Umi wo. EP - 2014.alias`, target: `${A}/Singles/2014 - Dareka, Umi wo. EP/03 - for Lonely with Abe Mao.m4a` },
    ];
    const disco = {
      artist: 'Aimer',
      artistId: null,
      releases: [
        {
          id: 'MPREb_daydream',
          title: 'daydream',
          subtitle: 'Album • 2016',
          thumbnail: 'daydream.jpg',
          tracks: [
            track('n1', 'Ninelie (feat. chelly)', 262),
            track('f1', 'for ロンリー - For Lonely (feat. Mao Abe)', 292),
          ],
        },
      ],
    };
    const res = artistAlbums('Aimer', files, disco, aliases);
    const dd = res.albums.find((a) => a.id === 'MPREb_daydream')!;
    expect(dd.tracks[0]?.f).toBe(`${A}/2016 - daydream/02 - ninelie with chelly (EGOIST) - Aimer - daydream - 2016.m4a`);
    expect(dd.tracks[1]?.f).toBe(`${A}/Singles/2014 - Dareka, Umi wo. EP/03 - for Lonely with Abe Mao.m4a`);
    expect(res.issues.filter((i) => i.kind === 'stray')).toEqual([]);
  });

  it('never turns a flat artist root without subfolders into a dir: mega-album', () => {
    const B = 'Otros artistas/Español/FlatArtist';
    const files = [
      file(`${B}/Aralar - FlatArtist - Aralar.m4a`, 'Aralar', 'FlatArtist', 132, 320, 'Aralar', null),
      file(`${B}/Dilo Sin Hablar - FlatArtist - Cuando No Se.m4a`, 'Dilo Sin Hablar', 'FlatArtist', 180, 320, 'Cuando No Se', null),
      file(`${B}/Quiero Que Vengas - FlatArtist - Pero No Pasa Nada.m4a`, 'Quiero Que Vengas', 'FlatArtist', 198, 320, 'Pero No Pasa Nada', null),
    ];
    const disco = {
      artist: 'FlatArtist',
      artistId: null,
      releases: [
        { id: 'MPREb_c', title: 'Cuando No Se', subtitle: 'Album • 2022', thumbnail: null, tracks: [track('c1', 'Dilo Sin Hablar', 180)] },
      ],
    };
    const res = artistAlbums('FlatArtist', files, disco);
    expect(res.albums.some((a) => a.id.startsWith('dir:'))).toBe(false);
    expect(res.albums.find((a) => a.id === 'MPREb_c')?.tracks[0]?.f).toBe(`${B}/Dilo Sin Hablar - FlatArtist - Cuando No Se.m4a`);
  });
});
