import { mkdtempSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it, vi } from 'vitest';

const tmp = mkdtempSync(join(tmpdir(), 'disco-'));
vi.mock('./settings', () => ({ dataDir: () => tmp }));
vi.mock('./changeLog', () => ({ logLines: () => {} }));

const { applyDiscography, titleKeys } = await import('./discography');

describe('titleKeys', () => {
  it('separates named versions, without vocal, TV edits, and Lives/ files from studio tracks', () => {
    const studio = new Set(titleKeys('Haru wa Yuku (春はゆく)'));
    const lateSpring = titleKeys('Haru wa Yuku the late spring ver (春はゆく the late spring ver)');
    const lateSpringYtm = titleKeys('Haru wa Yuku -the late spring ver.-');
    expect(lateSpring.some((k) => studio.has(k))).toBe(false);
    expect(lateSpring.some((k) => lateSpringYtm.includes(k))).toBe(true);

    expect(titleKeys('Trill -starless night ver.-').some((k) => titleKeys('Trill').includes(k))).toBe(false);
    expect(titleKeys('Kimi wa Boku ni Niteiru [without vocal]').some((k) => titleKeys('Kimi wa Boku ni Niteiru').includes(k))).toBe(false);
    expect(titleKeys('Edge (TV edit)').some((k) => titleKeys('Tasogare no Umi (TV-EDIT)').includes(k))).toBe(false);
    expect(titleKeys('Black Bird', 'Aimer/Lives/Black Bird.m4a').some((k) => titleKeys('Black Bird').includes(k))).toBe(false);
  });

  it('matches featured-artist credits (feat., with) without stripping common English phrases', () => {
    expect(titleKeys('ninelie with chelly (EGOIST)').some((k) => titleKeys('Ninelie (feat. chelly)').includes(k))).toBe(true);
    expect(titleKeys('for Lonely with Abe Mao').some((k) => titleKeys('for ロンリー - For Lonely (feat. Mao Abe)').includes(k))).toBe(true);
    expect(titleKeys('Come With Me')).toEqual(['comewithme#']);
  });
});

describe('applyDiscography', () => {
  it('maps a file and a liked-only song to every release they are on', () => {
    const root = mkdtempSync(join(tmpdir(), 'bib-'));
    mkdirSync(join(root, '.bitchord-library'));
    const links = {
      version: 1,
      updated: 0,
      songs: [
        { id: 'r1', f: 'ZARD/Makenaide.m4a', t: 'Makenaide (負けないで)', a: 'ZARD', s: 210, y: ['single1'] },
        { id: 'r2', f: 'ZARD/Yureru.m4a', t: 'Yureru Omoi', a: 'ZARD', s: 240, y: [] },
      ],
    };
    writeFileSync(join(root, '.bitchord-library', 'song-links.json'), JSON.stringify(links));
    const result = applyDiscography(
      root,
      {
        artist: 'ZARD',
        artistId: null,
        releases: [
          { id: 'MPREb_single', title: 'Makenaide', subtitle: 'Single • 1993', thumbnail: null, tracks: [{ videoId: 'single1', title: '負けないで', durationSec: 211, artists: ['ZARD'] }] },
          {
            id: 'MPREb_best',
            title: 'ZARD Best Request',
            subtitle: 'Album • 2026',
            thumbnail: 't.jpg',
            tracks: [
              { videoId: 'best1', title: '負けないで', durationSec: 209, artists: ['ZARD'] },
              { videoId: 'best2', title: 'Kitto Wasurenai', durationSec: 250, artists: ['ZARD'] },
              { videoId: 'best3', title: '揺れる想い (Live)', durationSec: 240, artists: ['ZARD'] },
            ],
          },
        ],
      },
      [{ key: 'like-kw', t: 'Kitto Wasurenai', a: 'ZARD', s: 251, y: ['kw0'] }],
    );
    expect(result).toMatchObject({ added: 1, mapped: 2 });
    const saved = JSON.parse(readFileSync(join(root, '.bitchord-library', 'song-links.json'), 'utf8'));
    expect(saved.songs[0].y).toEqual(['single1', 'best1']);
    expect(saved.songs[1].y).toEqual([]); // The live version isn't the studio recording.
    const base = join(root, '.bitchord-library', 'releases');
    const videos = Object.assign({}, ...readdirSync(join(base, 'videos')).map((f) => JSON.parse(readFileSync(join(base, 'videos', f), 'utf8'))));
    expect(videos).toMatchObject({ single1: 'r1', best1: 'r1', best2: 'like-kw', kw0: 'like-kw' });
    const recordings = Object.assign({}, ...readdirSync(join(base, 'recordings')).map((f) => JSON.parse(readFileSync(join(base, 'recordings', f), 'utf8'))));
    expect(recordings.r1.f).toBe('ZARD/Makenaide.m4a');
    expect(recordings.r1.releases.map((r: { id: string; type: string }) => `${r.id}:${r.type}`)).toEqual(['MPREb_single:single', 'MPREb_best:compilation']);
    expect(recordings['like-kw'].releases[0]).toMatchObject({ id: 'MPREb_best', y: 'best2', n: 2 });
  });
});

describe('releasesOf', () => {
  it('finds the recording and its releases from any of its video ids', async () => {
    const { releasesOf } = await import('./discography');
    const root = mkdtempSync(join(tmpdir(), 'bib2-'));
    mkdirSync(join(root, '.bitchord-library'));
    writeFileSync(join(root, '.bitchord-library', 'song-links.json'), JSON.stringify({ version: 1, updated: 0, songs: [{ id: 'r9', f: 'A/x.m4a', t: 'Song', a: 'A', s: 200, y: ['v1'] }] }));
    applyDiscography(root, { artist: 'A', artistId: null, releases: [{ id: 'MPREb_x', title: 'Hits', subtitle: 'Album • 2001', thumbnail: null, tracks: [{ videoId: 'v2', title: 'Song', durationSec: 201, artists: ['A'] }] }] });
    await expect(releasesOf(root, 'v2')).resolves.toMatchObject({ key: 'r9', f: 'A/x.m4a', releases: [{ id: 'MPREb_x', type: 'compilation', year: 2001 }] });
    await expect(releasesOf(root, 'nope')).resolves.toBeNull();
  });
});
