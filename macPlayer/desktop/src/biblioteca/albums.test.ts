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
});
