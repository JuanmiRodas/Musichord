import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

let mockUserData = '';

vi.mock('electron', () => ({
  app: {
    getPath: () => mockUserData,
  },
}));

import { Likes } from './likes';

describe('Likes cover separation and syncYouTube', () => {
  let root: string;

  beforeEach(() => {
    root = mkdtempSync(join(tmpdir(), 'bitchord-likes-'));
    mockUserData = mkdtempSync(join(tmpdir(), 'bitchord-userdata-'));
  });

  afterEach(() => {
    rmSync(root, { recursive: true, force: true });
    rmSync(mockUserData, { recursive: true, force: true });
  });

  const makeLikes = () => {
    const likes = new Likes(root);
    // Simulate a cover ("Silver Storm") accidentally listed in Ellegarden's song-links record.
    likes.setLinks([
      {
        id: 'bc-ellegarden-carmine',
        f: 'Ellegarden/2025 - Carmine/01 - Carmine.m4a',
        t: 'Carmine',
        a: 'Ellegarden',
        y: ['origVideoId1', 'coverVideo01'],
      },
    ]);
    return likes;
  };

  it('keeps a cover separate from the original even when historical ops wrote the original key', () => {
    const likes = makeLikes();
    const dir = join(root, '.bitchord-library', 'likes');
    mkdirSync(dir, { recursive: true });
    writeFileSync(
      join(dir, 'phone-test.jsonl'),
      [
        JSON.stringify({ at: 1000, op: 'like', key: 'bc-ellegarden-carmine', y: 'origVideoId1', t: 'カーマイン - Carmine', a: 'Ellegarden', via: 'ytm' }),
        JSON.stringify({ at: 2000, op: 'like', key: 'bc-ellegarden-carmine', y: 'coverVideo01', t: 'Carmine (From "One Piece")', a: 'Silver Storm', via: 'ytm' }),
        // Historical phone unlike with missing artist metadata and polluted key.
        JSON.stringify({ at: 3000, op: 'unlike', key: 'bc-ellegarden-carmine', y: 'coverVideo01', via: 'phone' }),
      ].join('\n') + '\n',
    );

    const list = likes.list();
    expect(list.map((l) => l.key)).toEqual(['bc-ellegarden-carmine']);
    expect(likes.stateOf({ y: 'origVideoId1', a: 'Ellegarden' })).toBe('like');
    expect(likes.stateOf({ y: 'coverVideo01', a: 'Silver Storm' })).toBe('unlike');
  });

  it('passes artist during syncYouTube, retries failed unlikes, and never re-likes an unliked cover', () => {
    const likes = makeLikes();
    const origRow = { y: 'origVideoId1', t: 'カーマイン - Carmine', a: 'Ellegarden' };
    const coverRow = { y: 'coverVideo01', t: 'Carmine (From "One Piece")', a: 'Silver Storm' };

    // 1. First sync sees both liked on YouTube Music under separate keys.
    const first = likes.syncYouTube([coverRow, origRow]);
    expect(first).toEqual({ likeThere: [], unlikeThere: [] });
    expect(likes.list().map((l) => l.key).sort()).toEqual(['bc-ellegarden-carmine', 'y:coverVideo01']);

    // 2. User unlikes the cover on phone (timestamp after first sync).
    const dir = join(root, '.bitchord-library', 'likes');
    writeFileSync(
      join(dir, 'phone-test.jsonl'),
      JSON.stringify({ at: Date.now() + 5_000, op: 'unlike', key: 'y:coverVideo01', y: 'coverVideo01', t: coverRow.t, a: coverRow.a, via: 'phone' }) + '\n',
    );

    // 3. Second sync requests unlikeThere for the cover without touching Ellegarden.
    const second = likes.syncYouTube([coverRow, origRow]);
    expect(second.unlikeThere).toEqual(['coverVideo01']);
    expect(second.likeThere).toEqual([]);

    // 4. If YouTube Music still lists the cover (e.g. previous unlike failed), sync retries unlikeThere.
    const retry = likes.syncYouTube([coverRow, origRow]);
    expect(retry.unlikeThere).toEqual(['coverVideo01']);
    expect(retry.likeThere).toEqual([]);

    // 5. Once gone from YouTube Music, it is never pushed back in likeThere.
    const afterGone = likes.syncYouTube([origRow]);
    expect(afterGone).toEqual({ likeThere: [], unlikeThere: [] });
  });
});
