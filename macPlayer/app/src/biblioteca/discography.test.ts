import { describe, expect, it } from 'vitest';
import { artistSearchCandidates } from './discography';

describe('artistSearchCandidates', () => {
  it('returns bilingual, Japanese, and reversed-order candidates', () => {
    expect(artistSearchCandidates('Utada Hikaru (宇多田ヒカル)')).toEqual([
      'Utada Hikaru',
      '宇多田ヒカル',
      'Hikaru Utada',
    ]);
    expect(artistSearchCandidates('Ayumi Hamasaki (浜崎あゆみ)')).toEqual([
      'Ayumi Hamasaki',
      '浜崎あゆみ',
      'Hamasaki Ayumi',
    ]);
    expect(artistSearchCandidates('Suga Shikao')).toEqual(['Suga Shikao', 'Shikao Suga']);
    expect(artistSearchCandidates('Kalafina')).toEqual(['Kalafina']);
  });
});
