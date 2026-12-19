import { mkdtempSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it, vi } from 'vitest';

const tmp = mkdtempSync(join(tmpdir(), 'disco-'));
vi.mock('./settings', () => ({ dataDir: () => tmp }));
vi.mock('./changeLog', () => ({ logLines: () => {} }));

const { applyDiscography, artistAliases, titleKeys } = await import('./discography');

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

  it('extracts nested parenthetical Japanese titles cleanly and ignores shared non-title tags', () => {
    const bibKeys = new Set(titleKeys('Natsu wo Matsu Sail no You ni (夏を待つセイル(帆)のように)'));
    const ytmKeys = titleKeys('夏を待つセイル(帆)のように');
    expect(bibKeys.has('夏を待つセイルのように#')).toBe(true);
    expect(ytmKeys.some((k) => bibKeys.has(k))).toBe(true);

    expect(titleKeys('Rosita (Edit 2012)').some((k) => titleKeys('No sé qué hacer con mi vida (Edit 2012)').includes(k))).toBe(false);
    expect(titleKeys('Antártida (Acústica)').some((k) => titleKeys('Esperando Un Resplandor (acústica)').includes(k))).toBe(false);
    expect(
      titleKeys("Nothing New (Taylor's Version) (From The Vault) (feat. Phoebe Bridgers)").some((k) =>
        titleKeys("Forever Winter (Taylor's Version) (From The Vault)").includes(k),
      ),
    ).toBe(false);
    expect(titleKeys('SAKURA ドロップス (2024 Mix)').some((k) => titleKeys('Can You Keep A Secret (2024 Mix)').includes(k))).toBe(false);
    expect(titleKeys('Kagayaku sora no shijima (Spanish)').some((k) => titleKeys('Lacrimosa (Spanish)').includes(k))).toBe(false);
    expect(titleKeys('Estou Aqui (Estoy Aqui)').some((k) => titleKeys('Estoy Aqui').includes(k))).toBe(true);
  });

  it('separates anniversary editions and re-recordings while keeping remasters and compilations matched', () => {
    expect(
      titleKeys('Tenía Tanto Que Darte (Edición 20 aniversario)').some((k) => titleKeys('Tenía tanto que darte').includes(k)),
    ).toBe(false);
    expect(
      titleKeys('Idiota (Edición 20 aniversario)').some((k) => titleKeys('Idiota').includes(k)),
    ).toBe(false);
    expect(
      titleKeys('Tenía Tanto Que Darte (Edición 20 aniversario)').some((k) =>
        titleKeys('Idiota (Edición 20 aniversario)').includes(k),
      ),
    ).toBe(false);
    expect(titleKeys('Song (Re-recorded)').some((k) => titleKeys('Song').includes(k))).toBe(false);
    expect(titleKeys("Love Story (Taylor's Version)").some((k) => titleKeys('Love Story').includes(k))).toBe(false);
    expect(titleKeys('SAKURA ドロップス (2024 Mix)').some((k) => titleKeys('SAKURA ドロップス').includes(k))).toBe(false);
    // Genuine remasters and original mixes still match the studio recording.
    expect(titleKeys('Song (2020 Remaster)').some((k) => titleKeys('Song').includes(k))).toBe(true);
    expect(titleKeys('Song (20th Anniversary Remaster)').some((k) => titleKeys('Song').includes(k))).toBe(true);
    expect(titleKeys('Song (Original Version)').some((k) => titleKeys('Song').includes(k))).toBe(true);
  });

  it('separates dubbed versions and dub folders while ignoring subtitles', () => {
    expect(titleKeys('Fish (Castellano)').some((k) => titleKeys('Fish').includes(k))).toBe(false);
    expect(titleKeys('Fish (Castellano)').some((k) => titleKeys('Fish (Latino)').includes(k))).toBe(false);
    expect(
      titleKeys('Fish', 'One Piece/Canciones en español/Fish.m4a').some((k) =>
        titleKeys('Fish', 'One Piece/Singles/Fish.m4a').includes(k),
      ),
    ).toBe(false);
    expect(titleKeys('Kagayaku sora no shijima (Spanish)').some((k) => titleKeys('Kagayaku sora no shijima').includes(k))).toBe(false);
    expect(titleKeys('Houki Boshi (sub español)').some((k) => titleKeys('Houki Boshi').includes(k))).toBe(true);
  });
});

describe('artistAliases', () => {
  it('matches bilingual, Japanese, and reversed-order artist names', () => {
    const utada = artistAliases('Utada Hikaru (宇多田ヒカル)');
    expect(utada.has('utadahikaru')).toBe(true);
    expect(utada.has('hikaruutada')).toBe(true);
    expect(utada.has('宇多田ヒカル')).toBe(true);

    const ayumi = artistAliases('Ayumi Hamasaki (浜崎あゆみ)');
    expect(ayumi.has('ayumihamasaki')).toBe(true);
    expect(ayumi.has('浜崎あゆみ')).toBe(true);

    const suga = artistAliases('Suga Shikao');
    expect(suga.has('shikaosuga')).toBe(true);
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
            title: 'ZARD Best Request ~35th Anniversary~',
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

  it('does not link anniversary/re-recorded EP tracks and prunes stale mis-linked ids from song-links and releases', async () => {
    const { releasesOf } = await import('./discography');
    const root = mkdtempSync(join(tmpdir(), 'bib-nena-'));
    mkdirSync(join(root, '.bitchord-library'));
    const links = {
      version: 1,
      updated: 0,
      songs: [
        { id: 'nd1', f: 'Nena Daconte/He perdido los zapatos/01 - En qué estrella estará.m4a', t: 'En qué estrella estará', a: 'Nena Daconte', s: 210, y: ['yt_est_2006', 'yt_est_2026'] },
        { id: 'nd2', f: 'Nena Daconte/Retales de carnaval/01 - Tenía tanto que darte.m4a', t: 'Tenía tanto que darte', a: 'Nena Daconte', s: 208, y: ['yt_ten_2008', 'yt_ten_2026'] },
        { id: 'nd3', f: 'Nena Daconte/He perdido los zapatos/02 - Idiota.m4a', t: 'Idiota', a: 'Nena Daconte', s: 198, y: ['yt_idi_2006'] },
      ],
    };
    writeFileSync(join(root, '.bitchord-library', 'song-links.json'), JSON.stringify(links));
    const result = applyDiscography(root, {
      artist: 'Nena Daconte',
      artistId: null,
      releases: [
        {
          id: 'MPREb_2006',
          title: 'He perdido los zapatos',
          subtitle: 'Album • 2006',
          thumbnail: null,
          tracks: [
            { videoId: 'yt_est_2006', title: 'En qué estrella estará', durationSec: 210, artists: ['Nena Daconte'] },
            { videoId: 'yt_idi_2006', title: 'Idiota', durationSec: 198, artists: ['Nena Daconte'] },
          ],
        },
        {
          id: 'MPREb_2026',
          title: '20 años buscando los zapatos',
          subtitle: 'EP • 2026',
          thumbnail: null,
          tracks: [
            { videoId: 'yt_est_2026', title: 'En qué estrella estará', durationSec: 138, artists: ['Nena Daconte'] },
            { videoId: 'yt_ten_2026', title: 'Tenía Tanto Que Darte (Edición 20 aniversario)', durationSec: 206, artists: ['Nena Daconte'] },
            { videoId: 'yt_idi_2026', title: 'Idiota (Edición 20 aniversario)', durationSec: 198, artists: ['Nena Daconte'] },
          ],
        },
      ],
    });
    expect(result.pruned).toBe(2);
    expect(result.added).toBe(0);
    const saved = JSON.parse(readFileSync(join(root, '.bitchord-library', 'song-links.json'), 'utf8'));
    expect(saved.songs[0].y).toEqual(['yt_est_2006']);
    expect(saved.songs[1].y).toEqual(['yt_ten_2008']);
    expect(saved.songs[2].y).toEqual(['yt_idi_2006']);
    await expect(releasesOf(root, 'yt_est_2026')).resolves.toBeNull();
    await expect(releasesOf(root, 'yt_ten_2026')).resolves.toBeNull();
    await expect(releasesOf(root, 'yt_idi_2026')).resolves.toBeNull();
    await expect(releasesOf(root, 'yt_est_2006')).resolves.toMatchObject({ key: 'nd1', y: ['yt_est_2006'] });
  });

  it('prunes stale mis-linked dubbed videoIds from original-language recordings', async () => {
    const { releasesOf } = await import('./discography');
    const root = mkdtempSync(join(tmpdir(), 'bib-dub-'));
    mkdirSync(join(root, '.bitchord-library'));
    const links = {
      version: 1,
      updated: 0,
      songs: [
        { id: 'jp1', f: 'TestArtist/Singles/Song.m4a', t: 'Song', a: 'TestArtist', s: 70, y: ['yt_jp', 'yt_es_dub'] },
      ],
    };
    writeFileSync(join(root, '.bitchord-library', 'song-links.json'), JSON.stringify(links));
    const result = applyDiscography(root, {
      artist: 'TestArtist',
      artistId: null,
      releases: [
        {
          id: 'MPREb_jp',
          title: 'Original Single',
          subtitle: 'Single • 2002',
          thumbnail: null,
          tracks: [{ videoId: 'yt_jp', title: 'Song', durationSec: 70, artists: ['TestArtist'] }],
        },
        {
          id: 'MPREb_es',
          title: 'Canciones en español',
          subtitle: 'Album • 2003',
          thumbnail: null,
          tracks: [{ videoId: 'yt_es_dub', title: 'Song (Castellano)', durationSec: 70, artists: ['TestArtist'] }],
        },
      ],
    });
    expect(result.pruned).toBe(1);
    expect(result.added).toBe(0);
    const saved = JSON.parse(readFileSync(join(root, '.bitchord-library', 'song-links.json'), 'utf8'));
    expect(saved.songs[0].y).toEqual(['yt_jp']);
    await expect(releasesOf(root, 'yt_es_dub')).resolves.toBeNull();
    await expect(releasesOf(root, 'yt_jp')).resolves.toMatchObject({ key: 'jp1', y: ['yt_jp'] });
  });

  it('links YTM tracks credited under reversed or Japanese artist aliases and writes series pointer', () => {
    const root = mkdtempSync(join(tmpdir(), 'bib-jp-'));
    mkdirSync(join(root, '.bitchord-library', 'catalog'), { recursive: true });
    writeFileSync(
      join(root, '.bitchord-library', 'catalog', 'folders.json'),
      JSON.stringify({ folders: { 'Sailor Moon': { type: 'anime', id: 'sailor-moon' } } }),
    );
    const links = {
      version: 1,
      updated: 0,
      songs: [
        { id: 'u1', f: 'Utada Hikaru (宇多田ヒカル)/1999 - First Love/01 - Automatic.m4a', t: 'Automatic', a: 'Utada Hikaru (宇多田ヒカル)', s: 311, y: [] },
        { id: 'a1', f: 'Ayumi Hamasaki (浜崎あゆみ)/2000 - Duty/01 - SEASONS.m4a', t: 'SEASONS', a: 'Ayumi Hamasaki (浜崎あゆみ)', s: 255, y: [] },
        { id: 'sm1', f: 'Sailor Moon/Singles/2021 - Tsukiiro/03 - Rashiku Ikimasho.m4a', t: 'Rashiku Ikimasho', a: 'ANZA', s: 220, y: [] },
      ],
    };
    writeFileSync(join(root, '.bitchord-library', 'song-links.json'), JSON.stringify(links));
    const rUtada = applyDiscography(root, {
      artist: 'Utada Hikaru (宇多田ヒカル)',
      artistId: 'UC_u',
      ytmName: 'Hikaru Utada',
      releases: [{ id: 'MPREb_u', title: 'First Love', subtitle: 'Album • 1999', thumbnail: null, tracks: [{ videoId: 'yt_auto', title: 'Automatic', durationSec: 311, artists: ['Hikaru Utada'] }] }],
    });
    const rAyumi = applyDiscography(root, {
      artist: 'Ayumi Hamasaki (浜崎あゆみ)',
      artistId: 'UC_a',
      ytmName: '浜崎あゆみ',
      releases: [{ id: 'MPREb_a', title: 'Duty', subtitle: 'Album • 2000', thumbnail: null, tracks: [{ videoId: 'yt_seasons', title: 'SEASONS', durationSec: 255, artists: ['浜崎あゆみ'] }] }],
    });
    const rAnza = applyDiscography(root, {
      artist: 'ANZA',
      artistId: null,
      releases: [{ id: 'MPREb_sm', title: 'Rashiku Ikimasho', subtitle: 'Single • 2021', thumbnail: null, tracks: [{ videoId: 'yt_rashiku', title: 'Rashiku Ikimasho', durationSec: 220, artists: ['ANZA'] }] }],
    });
    expect(rUtada.added).toBe(1);
    expect(rAyumi.added).toBe(1);
    expect(rAnza.added).toBe(1);
    const recordings = Object.assign({}, ...readdirSync(join(root, '.bitchord-library', 'releases', 'recordings')).map((f) => JSON.parse(readFileSync(join(root, '.bitchord-library', 'releases', 'recordings', f), 'utf8'))));
    expect(recordings.sm1.series).toBe('anime/sailor-moon');
    expect(recordings.u1.series).toBeUndefined();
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

  it('writes and preserves seriesRoles across writeReleases calls', async () => {
    const { writeReleases, releasesOf } = await import('./discography');
    const root = mkdtempSync(join(tmpdir(), 'bib-roles-'));
    mkdirSync(join(root, '.bitchord-library'));
    writeReleases(root, [
      {
        recording: {
          key: 'sm-op1',
          t: 'Moonlight Densetsu',
          a: 'DALI',
          f: 'Sailor Moon/Openings/01 - Moonlight Densetsu.m4a',
          y: new Set(['yt_md1']),
          seriesRoles: [{ series: 'anime/sailor-moon', section: 'openings', slot: 'OP1' }],
        },
        refs: [],
      },
    ]);
    // Subsequent release write without seriesRoles must preserve existing seriesRoles
    writeReleases(root, [
      {
        recording: {
          key: 'sm-op1',
          t: 'Moonlight Densetsu',
          a: 'DALI',
          f: 'Sailor Moon/Openings/01 - Moonlight Densetsu.m4a',
          y: new Set(['yt_md1']),
        },
        refs: [{ id: 'MPREb_sm1', title: 'Sailor Moon Best', type: 'compilation', year: 1996, thumbnail: null, y: 'yt_md1', n: 1 }],
      },
    ]);
    await expect(releasesOf(root, 'yt_md1')).resolves.toMatchObject({
      key: 'sm-op1',
      seriesRoles: [{ series: 'anime/sailor-moon', section: 'openings', slot: 'OP1' }],
      releases: [{ id: 'MPREb_sm1' }],
    });
  });
});
