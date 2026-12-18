// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest';
import { classifySeriesRelease } from './SeriesPage';

describe('classifySeriesRelease', () => {
  it('classifies series releases by their folder rather than dumping them into Discografía', () => {
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Singles/1992 - ED 1', type: 'single' })).toBe('singles');
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Recopilatories/2022 - Memorial', type: 'album' })).toBe('recopilatories');
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Character songs/1992 - In Another Dream', type: 'album' })).toBe('characters');
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Soundtracks/1993 - Music Collection', type: 'album' })).toBe('soundtracks');
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Soundtracks/1993 - Movie 1 - Sailor Moon R The Movie', type: 'album' })).toBe('movie_soundtracks');
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Películas/1993 - R Movie', type: 'album' })).toBe('movies');
    expect(classifySeriesRelease({ folder: 'Naruto/Albums/Best Hit Naruto', type: 'album' })).toBe('albums');
    expect(classifySeriesRelease({ folder: 'Sailor Moon/Canciones en inglés/1996 - Unnatural Phenomena', type: 'album' })).toBe('dubs');
    expect(classifySeriesRelease({ folder: 'Pokémon/Canciones en español/Álbumes/2001 - Totally Pokémon', type: 'album' })).toBe('dubs');
    expect(classifySeriesRelease({ folder: 'Videojuegos/Ragnarok Online/Fandubs', type: 'album' })).toBe('dubs');
    expect(classifySeriesRelease({ folder: null, type: 'single' })).toBe('singles');
    expect(classifySeriesRelease({ folder: null, type: 'compilation' })).toBe('recopilatories');
  });
});
