import type { LibSeries, LibSong, Like, MappedAlbum } from './api';

/**
 * BitChord Audio: the Library view's data. Liked songs become rows; rows are
 * grouped into albums (by the album's main artist, so a featured artist never
 * splits an album) or into one block per series. Loose singles are folded into
 * the releases of your collection that hold the same recording: complete
 * albums first (7+ songs; an LP has 5–6, a single fewer), then compilations
 * for what's left, so as few songs as possible stand on their own. A series'
 * song shows the album or single it first came out on, not "<Series> Openings".
 */

export interface Row {
  key: string;
  own: LibSong | null;
  videoId: string | null;
  title: string;
  artist: string;
  /** The main artist the row is filed under (first credit of the album artist). */
  albumArtist: string;
  album: string;
  year: number | null;
  track: number | null;
  disc: number | null;
  genre: string | null;
  duration: number | null;
  series: LibSeries | null;
  /** The file of the release the row is shown in (its cover, its folder for the Album link). */
  release: LibSong | null;
  like: Like;
  /** BitChord Audio: the mapped album (releases/albums/) the row is shown in, when it is one. */
  albumId?: string | null;
  /** Its cover when the row's own file isn't in that album's folder. */
  albumCover?: string | null;
  /** The mapped album's folder in Biblioteca, when it has one (for its folder cover). */
  albumFolder?: string | null;
}

export interface Group {
  key: string;
  kind: 'album' | 'series';
  title: string;
  /** The album's main artist; for a series, its name. What the list is sorted by. */
  artist: string;
  year: number | null;
  rows: Row[];
  /** A series' songs by section, in the order of SECTION_ORDER. */
  sections: { name: string; rows: Row[] }[];
  series: LibSeries | null;
}

export type SortBy = 'artist' | 'album' | 'year' | 'added';

const OPEN_PAREN = /[(\[（【]/;
const CLOSE_PAREN = /[)\]）】]/;

function extractParenGroups(s: string): string[] {
  const out: string[] = [];
  let depth = 0;
  let start = 0;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]!;
    if (OPEN_PAREN.test(ch)) {
      if (depth === 0) start = i + 1;
      depth++;
    } else if (CLOSE_PAREN.test(ch) && depth > 0) {
      depth--;
      if (depth === 0) out.push(s.slice(start, i));
    }
  }
  return out;
}

function stripParenGroups(s: string): string {
  let out = '';
  let depth = 0;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]!;
    if (OPEN_PAREN.test(ch)) {
      depth++;
    } else if (CLOSE_PAREN.test(ch) && depth > 0) {
      depth--;
      if (depth === 0) out += ' ';
    } else if (depth === 0) {
      out += ch;
    }
  }
  if (depth !== 0) return s.replace(/\(.*?\)|\[.*?\]|（.*?）|【.*?】/g, ' ');
  return out;
}

export const norm = (s: string) =>
  stripParenGroups(s.normalize('NFKC').toLowerCase()).replace(/[^\p{L}\p{N}]+/gu, '');
export const cmp = (a: string, b: string) => a.localeCompare(b, undefined, { sensitivity: 'base', numeric: true });

/** The first credited artist: "Aitana, Fangoria" → "Aitana"; "Allie X feat. Empress Of" → "Allie X". */
export function primaryArtist(name: string): string {
  const first = name.split(/\s*(?:,|、|，|&|＆|\bfeat\.?|\bft\.?|×|\sx\s|\swith\s|\s\/\s)\s*/)[0]?.trim();
  return first || name;
}
const artistKey = (name: string) => norm(primaryArtist(name)) || norm(name);

const BASE_VERSION =
  /\b(cover|live|en directo|en vivo|tour|concert|unplugged|first\s*take|remix|re-?echoed|acoustic|ac[uú]stic[oa]|symphonic|orchestra|instrumental|karaoke|off\s*vocal|without\s*vocal|no\s*vocal|less\s*vocal|tv[\s-]*size|tv[\s-]*edit|tv[\s-]*ver\.?|demo|maqueta|inst\.?|music\s*box|orgel|re-?record(?:ed|ing)?|regrab(?:ad[oa]|aci[oó]n)|reimagined|reworked|redux|revisited|nueva\s+versi[oó]n|new\s+version|taylor['’]?s\s+version)\b|オルゴール/gi;
const NAMED_VER =
  /(?:[(（【\[]|[-–]\s*|(?<=[^\x00-\x7F])\s+)([a-z0-9áéíóúñ.'’\-\s]{1,40}?)\s+(?:ver\.?|versi[oó]n|version|ヴァージョン|バージョン)(?=[)）】\]\-–.\s]|$)/gi;
const ANY_VER = /\b(?:ver\.?|versi[oó]n|version)\b|ヴァージョン|バージョン/i;
const REMASTER_NOTE = /\bremaster(?:ed|s)?\b|リマスター/i;
const ORIGINAL_OR_ALBUM_VER = /^(?:original|album|explicit|clean|radio|standard)$/i;
const NOTE_ANNIVERSARY = /\b(?:aniversario|anniversary)\b/i;
const NOTE_EDITION_OR_MIX =
  /\b(?:edici[oó]n\s+(?:especial|\d+)|special\s+edition|\d{4}\s+(?:ver\.?|versi[oó]n|version|mix|edit)|(?:ver\.?|versi[oó]n|version|mix|edit)\s+\d{4})\b/i;
const STRIP_TRAILING_VER =
  /(?:\s*[-–]\s*[^-–]*?(?:\b(?:live|en directo|en vivo|tour|concert|unplugged|first\s*take|acoustic|ac[uú]stic[oa]|instrumental|karaoke|without\s+vocal|off\s*vocal|no\s*vocal|less\s*vocal|tv[\s-]*(?:size|edit|ver\.?)|ver\.?|versi[oó]n|version|edici[oó]n|aniversario|anniversary|re-?record(?:ed|ing)?|regrab(?:ad[oa]|aci[oó]n))\b|ヴァージョン|バージョン)[-.\s]*$|\s+(?:live|acoustic|ac[uú]stic[oa]|instrumental|karaoke|without\s+vocal|off\s*vocal|no\s*vocal|less\s*vocal|tv[\s-]*(?:size|edit|ver\.?)|ver\.?|versi[oó]n|version)[-.\s]*$|(?<=[^\x00-\x7F])\s+[a-z0-9.'’\-\s]{1,40}?(?:\b(?:ver\.?|versi[oó]n|version)\b|ヴァージョン|バージョン)[-.\s]*$)/i;

export const isLivePath = (path?: string | null) => !!path && /(?:^|\/)(?:lives?|directos?)\//i.test(path);

const SUBTITLE_NOISE_RE =
  /\b(?:sub(?:s|titulad[oa]s?)?|con\s+subt[ií]tulos|traducid[oa]s?|letra)\s*(?:al\s+|en\s+)?(?:espa[ñn]ol|espanol|castellano|latino|spanish|ingl[eé]s|ingles|english|franc[eé]s|frances|fran[cç]ais|french|italiano|italian|alem[aá]n|aleman|german|deutsch|portugu[eê]s|portuguese|romaji|es|sp|en)\b|\b(?:espa[ñn]ol|espanol|castellano|latino|spanish|ingl[eé]s|ingles|english|franc[eé]s|french|italiano|alem[aá]n|german|portugu[eê]s)\s+sub(?:s|titulad[oa]s?)?\b/gi;
const DUB_FANDUB_RE = /\bfandubs?\b/i;
const DUB_GENERIC_RE = /\bdoblajes?\b|\bdoblad[oa]\b|\bdub(?:bed)?\b/i;
const DUB_PATH_LANG_RE = /(?:^|\/)canciones\s+en\s+([^/]+)(?:\/|$)/i;
const DUB_PATH_DIR_RE = /(?:^|\/)(?:fandubs?|doblajes?)(?:\/|$)/i;

const DUB_PHRASES: [string, RegExp][] = [
  ['dub:es-es', /\bversi[oó]n\s+(?:en\s+)?(?:castellan[ao]|espa[ñn]ol(?:a)?\s+(?:de\s+)?espa[ñn]a)\b|\bcastellano\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:es-la', /\bversi[oó]n\s+(?:en\s+)?(?:espa[ñn]ol\s+)?latin[ao]\b|\b(?:espa[ñn]ol\s+)?latino\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:es', /\bversi[oó]n\s+(?:en\s+)?(?:espa[ñn]ol[a]?|spanish)\b|\b(?:espa[ñn]ol|espanol|spanish)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:en', /\bversi[oó]n\s+(?:en\s+)?(?:ingl[eé]s|inglesa|english)\b|\b(?:english|ingl[eé]s|ingles)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:fr', /\bversi[oó]n\s+(?:en\s+)?(?:franc[eé]s|francesa|fran[cç]ais|french)\b|\b(?:french|franc[eé]s|frances|fran[cç]ais)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:de', /\bversi[oó]n\s+(?:en\s+)?(?:alem[aá]n|alemana|german|deutsch)\b|\b(?:german|deutsch|alem[aá]n|aleman)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:it', /\bversi[oó]n\s+(?:en\s+)?(?:italiano|italiana|italian)\b|\b(?:italian|italiano)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:pt', /\bversi[oó]n\s+(?:en\s+)?(?:portugu[eê]s|portuguesa|portuguese)\b|\b(?:portuguese|portugu[eê]s|portugues)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:ca', /\bversi[oó]n\s+(?:en\s+)?(?:catal[aà]n?|catalan)\b|\b(?:catal[aà]n?|catalan)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:gl', /\bversi[oó]n\s+(?:en\s+)?(?:galego|gallego)\b|\b(?:galego|gallego)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
  ['dub:eu', /\bversi[oó]n\s+(?:en\s+)?euskera\b|\beuskera\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b/i],
];

const DUB_NOTE_QUALIFIERS: [string, RegExp][] = [
  ['dub:es-es', /\b(?:castellano|espa[ñn]ol\s+(?:de\s+)?espa[ñn]a|spanish\s+spain|es-es|esp)\b/i],
  ['dub:es-la', /\b(?:espa[ñn]ol\s+latino|latino|latam|es-la|es-419|lat)\b/i],
  ['dub:es', /\b(?:espa[ñn]ol|espanol|spanish)\b/i],
  ['dub:en', /\b(?:english|ingl[eé]s|ingles)\b/i],
  ['dub:fr', /\b(?:french|franc[eé]s|frances|fran[cç]ais)\b/i],
  ['dub:de', /\b(?:german|deutsch|alem[aá]n|aleman)\b/i],
  ['dub:it', /\b(?:italian|italiano)\b/i],
  ['dub:pt', /\b(?:portuguese|portugu[eê]s|portugues)\b/i],
  ['dub:ca', /\b(?:catal[aà]n?|catalan)\b/i],
  ['dub:gl', /\b(?:galego|gallego)\b/i],
  ['dub:eu', /\beuskera\b/i],
];

const DUB_SHORT_EXACT_RE = /^\s*(es-es|es-la|es-419|es|sp|en)\s*$/i;
const DUB_SHORT_PAIRED_RE = /\b(es|sp|en)\b.*\b(?:op|ed|opening|ending|dub|ver\.?|versi[oó]n|version)\b|\b(?:op|ed|opening|ending|dub|ver\.?|versi[oó]n|version)\b.*\b(es|sp|en)\b/i;

function dubTagForLang(raw: string): string {
  const l = raw.toLowerCase().trim();
  if (l.includes('castellan') || l.includes('es-es')) return 'dub:es-es';
  if (l.includes('latino') || l.includes('latam') || l.includes('es-la') || l.includes('es-419')) return 'dub:es-la';
  if (l.includes('español') || l.includes('espanol') || l.includes('spanish')) return 'dub:es';
  if (l.includes('inglés') || l.includes('ingles') || l.includes('english')) return 'dub:en';
  if (l.includes('francés') || l.includes('frances') || l.includes('français') || l.includes('french')) return 'dub:fr';
  if (l.includes('alemán') || l.includes('aleman') || l.includes('german') || l.includes('deutsch')) return 'dub:de';
  if (l.includes('italiano') || l.includes('italian')) return 'dub:it';
  if (l.includes('portugu')) return 'dub:pt';
  if (l.includes('catal')) return 'dub:ca';
  if (l.includes('galeg') || l.includes('galleg')) return 'dub:gl';
  if (l.includes('euskera')) return 'dub:eu';
  return 'dub';
}

export const dubVersionOfPath = (path?: string | null): string | null => {
  if (!path) return null;
  const p = path.normalize('NFC');
  const langMatch = DUB_PATH_LANG_RE.exec(p);
  if (langMatch) return dubTagForLang(langMatch[1]!);
  if (/(?:^|\/)fandubs?(?:\/|$)/i.test(p)) return 'dub:fandub';
  if (DUB_PATH_DIR_RE.test(p)) return 'dub';
  return null;
};

function extractDubTokens(title: string, path?: string | null): string[] {
  const out = new Set<string>();
  const cleanTitle = title.replace(SUBTITLE_NOISE_RE, ' ');
  const cleanPath = path ? path.normalize('NFC').replace(SUBTITLE_NOISE_RE, ' ') : '';
  const pathDub = dubVersionOfPath(cleanPath);
  if (pathDub) out.add(pathDub);
  if (DUB_FANDUB_RE.test(cleanTitle) || DUB_FANDUB_RE.test(cleanPath)) out.add('dub:fandub');
  if (DUB_GENERIC_RE.test(cleanTitle) || DUB_GENERIC_RE.test(cleanPath)) out.add('dub');
  for (const [tok, re] of DUB_PHRASES) {
    if (re.test(cleanTitle)) out.add(tok);
  }
  const notes = [
    ...extractParenGroups(cleanTitle),
    ...stripParenGroups(cleanTitle).split(/\s+[-–/／|｜]\s+/).slice(1),
  ];
  for (const rawNote of notes) {
    const note = rawNote.trim();
    if (!note) continue;
    for (const [tok, re] of DUB_NOTE_QUALIFIERS) {
      if (re.test(note)) out.add(tok);
    }
    const exact = DUB_SHORT_EXACT_RE.exec(note);
    if (exact) {
      const code = exact[1]!.toLowerCase();
      out.add(code === 'es-es' ? 'dub:es-es' : code === 'es-la' || code === 'es-419' ? 'dub:es-la' : code === 'en' ? 'dub:en' : 'dub:es');
    }
    const paired = DUB_SHORT_PAIRED_RE.exec(note);
    if (paired) {
      const code = (paired[1] || paired[2] || '').toLowerCase();
      out.add(code === 'en' ? 'dub:en' : 'dub:es');
    }
  }
  if (out.has('dub:es-es') || out.has('dub:es-la')) out.delete('dub:es');
  return [...out];
}

function canonicalBaseToken(raw: string): string {
  const t = raw.toLowerCase().replace(/[^a-z0-9áéíóúñ]+/g, '');
  if (t === 'live' || t === 'endirecto' || t === 'envivo' || t === 'tour' || t === 'concert' || t === 'unplugged' || t === 'firsttake') return 'live';
  if (t === 'instrumental' || t === 'karaoke' || t === 'offvocal' || t === 'withoutvocal' || t === 'novocal' || t === 'lessvocal' || t === 'inst') {
    return 'instrumental';
  }
  if (t === 'tvsize' || t === 'tvedit' || t === 'tvver') return 'tv';
  if (t === 'acústico' || t === 'acústica' || t === 'acustico' || t === 'acustica') return 'acoustic';
  if (t === 'maqueta') return 'demo';
  if (
    t.startsWith('rerecord') ||
    t.startsWith('regrab') ||
    t === 'reimagined' ||
    t === 'reworked' ||
    t === 'redux' ||
    t === 'revisited' ||
    t === 'nuevaversión' ||
    t === 'nuevaversion' ||
    t === 'newversion' ||
    t === 'taylorsversion'
  ) {
    return 'rerecord';
  }
  if (t === 'reechoed') return 'reechoed';
  if (raw === 'オルゴール' || t === 'musicbox' || t === 'orgel') return 'orgel';
  return t;
}

function stripVersionSuffix(s: string, namedQualifiers: string[] = []): string {
  let cur = s.trim();
  for (const q of namedQualifiers) {
    const escaped = q.trim().replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    if (escaped) {
      cur = cur.replace(new RegExp(`(?:\\s*[-–]\\s*|\\s+)${escaped}\\s+(?:ver\\.?|versi[oó]n|version|ヴァージョン|バージョン)[-\\.\\s]*$`, 'i'), '').trim();
    }
  }
  for (let i = 0; i < 3; i++) {
    const next = cur.replace(STRIP_TRAILING_VER, '').trim();
    if (!next || next === cur) break;
    cur = next;
  }
  return cur;
}

function extractVersion(title: string, path?: string | null): { version: string; qualifiers: string[] } {
  const tokens = new Set<string>();
  const qualifiers: string[] = [];
  if (isLivePath(path)) tokens.add('live');
  for (const dub of extractDubTokens(title, path)) tokens.add(dub);
  for (const m of title.matchAll(BASE_VERSION)) {
    const tok = canonicalBaseToken(m[0]!);
    if (tok) tokens.add(tok);
  }
  const notes = [
    ...extractParenGroups(title),
    ...stripParenGroups(title).split(/\s+[-–]\s+/).slice(1),
  ];
  for (const note of notes) {
    if (REMASTER_NOTE.test(note)) continue;
    if (NOTE_ANNIVERSARY.test(note)) tokens.add('anniversary');
    if (NOTE_EDITION_OR_MIX.test(note)) tokens.add('edition');
  }
  for (const m of title.matchAll(NAMED_VER)) {
    const rawQual = m[1]!.replace(/^[\s\-–]+|[\s\-–]+$/g, '');
    qualifiers.push(rawQual);
    const qual = rawQual
      .replace(BASE_VERSION, ' ')
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '');
    if (qual && qual !== 'the' && qual !== 'a' && !ORIGINAL_OR_ALBUM_VER.test(qual)) tokens.add(`ver:${qual}`);
  }
  if (!tokens.size && ANY_VER.test(title) && !/\b(?:original|album|explicit|clean|radio|standard)\s+(?:ver\.?|versi[oó]n|version)\b/i.test(title)) {
    tokens.add('ver');
  }
  return { version: [...tokens].sort().join('+'), qualifiers };
}

const FEAT_TAIL = /\s+(?:feat\.?|ft\.?|featuring)\s+.+$/i;
const WITH_TAIL = /^(.+?)\s+with\s+([^\s].*)$/i;
const WITH_COMMON_WORD = /^(?:me|you|us|him|her|them|it|my|your|our|the|a|an|this|that|all|no|nothing|someone|anyone|everyone)\b/i;

function addFeaturedVariants(text: string, keys: Set<string>, minLen = 1) {
  const featStripped = text.replace(FEAT_TAIL, '').trim();
  if (featStripped && featStripped !== text) {
    const k = norm(featStripped);
    if (k.length >= minLen) keys.add(k);
  }
  const withMatch = WITH_TAIL.exec(featStripped || text);
  if (withMatch) {
    const prefix = withMatch[1]!.trim();
    const after = withMatch[2]!.trim();
    const k = norm(prefix);
    if (k.length >= Math.max(3, minLen) && !WITH_COMMON_WORD.test(after)) keys.add(k);
  }
}

const HAS_CJK = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}]/u;
const NON_TITLE_PAREN =
  /^(?:\d{4}|.*\b(?:ver\.?|versi[oó]n|version|edici[oó]n|edition|aniversario|anniversary|live|en directo|en vivo|tour|concert|unplugged|first\s*take|remix|mix|re-?echoed|acoustic|ac[uú]stic[oa]|symphonic|orchestra|instrumental|karaoke|off\s*vocal|without\s*vocal|no\s*vocal|less\s*vocal|tv[\s-]*(?:size|edit|ver\.?)|demo|maqueta|inst\.?|music\s*box|orgel|edit|remaster(?:ed)?|re-?record(?:ed|ing)?|regrab(?:ad[oa]|aci[oó]n)|reimagined|reworked|redux|revisited|from\s+the\s+vault|bonus(?:\s+track)?|deluxe|single|album|radio|extended|explicit|clean|original|intro|outro|encore|spanish|english|japanese|korean|french|chinese|castellano|espa[ñn]ol|espanol|latino|latam|fandub|doblaje|dub|ingl[eé]s|franc[eé]s|catal[aà]n?|galego|euskera|italiano|portugu[eê]s|alem[aá]n|feat\.?|ft\.?|featuring|with|con|taylor['’]?s\s+version)\b.*)$/i;

/** Keys a title is known by: the whole title and, for "Romaji (日本語)", each name alone. */
export function titleKeys(title: string, path?: string | null): string[] {
  const { version, qualifiers } = extractVersion(title, path);
  const keys = new Set<string>();
  const withoutParens = stripParenGroups(title).replace(/\s+/g, ' ').trim();
  const baseWhole = stripVersionSuffix(withoutParens, qualifiers);
  const whole = norm(baseWhole);
  if (whole) {
    keys.add(whole);
    addFeaturedVariants(baseWhole, keys);
  }
  for (const rawInner of extractParenGroups(title)) {
    const inner = rawInner.trim();
    BASE_VERSION.lastIndex = 0;
    const stripped = stripVersionSuffix(inner, qualifiers);
    const skipInner = !HAS_CJK.test(inner) && NON_TITLE_PAREN.test(inner);
    BASE_VERSION.lastIndex = 0;
    if (!skipInner && stripped) {
      const k = norm(stripped);
      if (k) {
        keys.add(k);
        addFeaturedVariants(stripped, keys);
      }
    }
  }
  for (const part of withoutParens.split(/\s+[-–]\s+/)) {
    BASE_VERSION.lastIndex = 0;
    const stripped = stripVersionSuffix(part, qualifiers);
    const pureAsciiVer = !HAS_CJK.test(part) && (BASE_VERSION.test(part) || ANY_VER.test(part) || NOTE_ANNIVERSARY.test(part) || NOTE_EDITION_OR_MIX.test(part));
    BASE_VERSION.lastIndex = 0;
    if (!pureAsciiVer && stripped) {
      const k = norm(stripped);
      if (k.length >= 2) {
        keys.add(k);
        addFeaturedVariants(stripped, keys, 2);
      }
    }
  }
  return [...keys].map((k) => `${k}#${version}`);
}

const COMPILATION = /\b(best|greatest|hits|collection|selection|singles|anthology|complete|essential|memorial|golden|request|anniversary|recopilatorio|grandes [eé]xitos|the very)\b|ベスト|コレクション|セレクション|シングルズ/i;
const LIVE_ALBUM = /\b(live|en directo|en vivo|tour|concert|unplugged)\b/i;
const isVarious = (name: string | null | undefined) => !!name && /^(varios artistas|various artists|v\.?a\.?)\b/i.test(name);

interface Release {
  key: string;
  title: string;
  year: number | null;
  size: number;
  compilation: boolean;
  live: boolean;
  mainAlbum: boolean;
  /** Title key → the file of that song in this release (null: on the release, but your file is elsewhere or none). */
  tracks: Map<string, LibSong | null>;
  /** Track lengths by title key (mapped albums), so another recording of the same title isn't taken for it. */
  lengths?: Map<string, number | null>;
  /** A mapped album: its id, cover and Biblioteca folder. */
  id?: string;
  cover?: string | null;
  folder?: string | null;
}

/** Releases of the collection by main artist, from the files' tags (album, album artist). */
function releasesByArtist(songs: LibSong[]): Map<string, Map<string, Release>> {
  const out = new Map<string, Map<string, Release>>();
  for (const s of songs) {
    if (!s.l || s.sr) continue; // A series' files are placed by the series block.
    const credit = isVarious(s.aa) ? null : (s.aa ?? s.a);
    if (!credit) continue;
    const artist = artistKey(credit);
    const key = norm(s.l);
    if (!artist || !key) continue;
    const byAlbum = out.get(artist) ?? new Map<string, Release>();
    out.set(artist, byAlbum);
    let release = byAlbum.get(key);
    if (!release) {
      const compilation = COMPILATION.test(s.l);
      const live = isLivePath(s.p) || LIVE_ALBUM.test(s.l);
      release = { key, title: s.l, year: s.yr, size: 0, compilation, live, mainAlbum: false, tracks: new Map() };
      byAlbum.set(key, release);
    }
    if (isLivePath(s.p)) release.live = true;
    release.size++;
    release.mainAlbum = !release.compilation && !release.live && release.size >= 7;
    if (s.yr && (!release.year || s.yr < release.year)) release.year = s.yr;
    for (const k of titleKeys(s.t ?? '', s.p)) if (!release.tracks.has(k)) release.tracks.set(k, s);
  }
  return out;
}

export function rowsOf(likes: Like[], songs: LibSong[], extra: Record<string, LibSeries> = {}): Row[] {
  const byP = new Map(songs.map((s) => [s.p, s]));
  const byY = new Map<string, LibSong>();
  for (const s of songs) for (const y of s.y) byY.set(y, s);
  return likes.map((like) => {
    const own = (like.f ? byP.get(like.f) : undefined) ?? like.y?.map((y) => byY.get(y)).find(Boolean) ?? null;
    const artist = own?.a ?? like.a ?? 'Unknown artist';
    const title = own?.t ?? like.t ?? (own ? own.p.slice(own.p.lastIndexOf('/') + 1) : 'Unknown');
    const credit = own?.aa && !isVarious(own.aa) ? own.aa : artist;
    return {
      key: like.key,
      own,
      videoId: like.y?.[0] ?? own?.y[0] ?? null,
      title,
      artist,
      albumArtist: primaryArtist(credit),
      album: own?.l ?? like.l ?? title,
      year: own?.yr ?? null,
      track: own?.n ?? null,
      disc: own?.dn ?? null,
      genre: own?.g ?? null,
      duration: own?.s ?? like.s ?? null,
      series: own?.sr ?? extra[like.key] ?? null,
      release: own,
      like,
    };
  });
}

const moveTo = (r: Row, release: Release, file: LibSong | null, track: number | null = null, disc: number | null = null): Row => ({
  ...r,
  own: r.own ?? file,
  album: release.title,
  year: release.id ? (release.year ?? file?.yr ?? r.year) : (file?.yr ?? release.year ?? r.year),
  track: track ?? file?.n ?? r.track,
  disc: disc ?? file?.dn ?? r.disc,
  genre: r.genre ?? file?.g ?? null,
  release: file ?? r.release,
  albumId: release.id ?? null,
  albumCover: release.cover ?? null,
  albumFolder: release.folder ?? null,
});

/** BitChord Audio: the same recording: a shared title key (same version: live, remix… never mix) and lengths within 4 s. */
export function sameRecording(
  titleA: string,
  lengthA: number | null,
  titleB: string,
  lengthB: number | null,
  pathA?: string | null,
  pathB?: string | null,
): boolean {
  const keys = new Set(titleKeys(titleA, pathA));
  if (!titleKeys(titleB, pathB).some((k) => keys.has(k))) return false;
  return !lengthA || !lengthB || Math.abs(lengthA - lengthB) <= 4;
}

/** The mapped albums of the collection as releases, by main artist; your file per track where the mapping found one. */
function mappedReleases(albums: MappedAlbum[], songs: LibSong[]): Map<string, Map<string, Release>> {
  const byP = new Map(songs.map((s) => [s.p, s]));
  const out = new Map<string, Map<string, Release>>();
  for (const a of albums) {
    const artist = artistKey(a.artist);
    const byAlbum = out.get(artist) ?? new Map<string, Release>();
    out.set(artist, byAlbum);
    const tracks = new Map<string, LibSong | null>();
    const lengths = new Map<string, number | null>();
    const numbers = new Map<string, number>();
    const discs = new Map<string, number>();
    const live = a.folders.some((d) => isLivePath(`${d}/`)) || LIVE_ALBUM.test(a.title);
    const compilation = a.type === 'compilation' || COMPILATION.test(a.title);
    for (const t of a.tracks) {
      for (const k of titleKeys(t.t, live ? 'Lives/' : null)) {
        if (tracks.has(k)) continue;
        tracks.set(k, (t.f ? byP.get(t.f) : null) ?? null);
        lengths.set(k, t.s);
        numbers.set(k, t.n);
        discs.set(k, t.d);
      }
    }
    const release: Release & { numbers: Map<string, number>; discs: Map<string, number> } = {
      key: norm(a.title),
      title: a.title,
      year: a.year,
      size: a.tracks.length,
      compilation,
      live,
      mainAlbum: !compilation && !live && (a.type === 'album' || a.tracks.length >= 7),
      tracks,
      lengths,
      id: a.id,
      cover: a.thumbnail,
      folder: a.folders[0] ?? null,
      numbers,
      discs,
    };
    // A mapped album replaces the one the tags describe: never let a smaller or dir: release
    // overwrite a fuller or YouTube-Music-backed release of the same title (e.g. dir:Aimer vs Open a Door).
    const mappedScore = (r: Release) =>
      (r.id && !r.id.startsWith('dir:') ? 1_000_000 : 0) +
      (r.mainAlbum ? 100_000 : 0) +
      (!r.compilation ? 10_000 : 0) +
      r.size;
    const prev = byAlbum.get(release.key);
    if (!prev || mappedScore(release) > mappedScore(prev)) byAlbum.set(release.key, release);
  }
  return out;
}

const sizeClass = (size: number) => (size > 6 ? 2 : size >= 5 ? 1 : 0);

/**
 * Folds rows into fewer releases (see the file's comment). Series rows are
 * left to [seriesReleases]. Only releases of your own collection are used:
 * their track lists are known.
 */
export function consolidate(rows: Row[], songs: LibSong[], mapped: MappedAlbum[] = []): Row[] {
  const releases = releasesByArtist(songs);
  for (const [artist, byAlbum] of mappedReleases(mapped, songs)) {
    const mine = releases.get(artist) ?? new Map<string, Release>();
    for (const [key, release] of byAlbum) mine.set(key, release);
    releases.set(artist, mine);
  }
  const byArtist = new Map<string, number[]>();
  rows.forEach((r, i) => {
    if (r.series) return;
    const a = artistKey(r.albumArtist);
    byArtist.set(a, [...(byArtist.get(a) ?? []), i]);
  });
  const out = rows.slice();
  for (const [artist, indexes] of byArtist) {
    const mine = releases.get(artist);
    if (!mine) continue;
    const keysOf = new Map(indexes.map((i) => [i, titleKeys(rows[i]!.title, rows[i]!.own?.p)]));
    /** Whether row [i] is on [release]: {file} (your copy there, or null), else undefined. */
    const fileIn = (release: Release, i: number): { file: LibSong | null; n: number | null; d: number | null } | undefined => {
      for (const k of keysOf.get(i)!) {
        if (!release.tracks.has(k)) continue;
        const len = release.lengths?.get(k) ?? null;
        const own = rows[i]!.own?.s ?? rows[i]!.duration;
        if (len && own && Math.abs(len - own) > 4) continue;
        const typed = release as Release & { numbers?: Map<string, number>; discs?: Map<string, number> };
        return { file: release.tracks.get(k) ?? null, n: typed.numbers?.get(k) ?? null, d: typed.discs?.get(k) ?? null };
      }
      return undefined;
    };
    const left = new Set(indexes);
    const pass = (candidates: Release[], minCover: number) => {
      for (;;) {
        let best: { release: Release; covered: number[] } | null = null;
        for (const release of candidates) {
          const covered = [...left].filter((i) => fileIn(release, i));
          if (covered.length < minCover) continue;
          const ytm = (r: Release) => (r.id && !r.id.startsWith('dir:') ? 1 : 0);
          if (
            !best ||
            covered.length > best.covered.length ||
            (covered.length === best.covered.length &&
              (release.size > best.release.size ||
                (release.size === best.release.size &&
                  (ytm(release) > ytm(best.release) || (ytm(release) === ytm(best.release) && (release.year ?? 0) > (best.release.year ?? 0))))))
          ) {
            best = { release, covered };
          }
        }
        if (!best) return;
        for (const i of best.covered) {
          const hit = fileIn(best.release, i)!;
          out[i] = moveTo(rows[i]!, best.release, hit.file, hit.n, hit.d);
          left.delete(i);
        }
      }
    };
    const all = [...mine.values()];
    // 1. Main studio albums: nest as many liked songs as possible, prioritizing main albums over compilations and singles.
    pass(all.filter((r) => !r.compilation && !r.live && r.mainAlbum), 1);
    // 2. Compilations, for two or more songs still loose.
    pass(all.filter((r) => r.compilation && !r.live), 2);
    // 3. EPs / mini-albums (4–6 tracks) not already covered by a main album.
    pass(all.filter((r) => !r.compilation && !r.live && !r.mainAlbum && sizeClass(r.size) > 0), 1);
    // 4. Singles, when 2+ liked songs belong to the same single.
    pass(all.filter((r) => !r.compilation && !r.live && sizeClass(r.size) === 0), 2);
    // 4b. Remaining singletons (1-track singles): attach their mapped release's year, cover, albumId, and pCloud file.
    pass(all.filter((r) => !r.compilation && !r.live && sizeClass(r.size) === 0 && !!r.id), 1);
    // 5. Live albums for live recordings.
    pass(all.filter((r) => r.live), 1);
  }
  return out;
}

/**
 * A series' song shows the release it first came out on: another file of the
 * same song by the same artist outside the series' Openings/Endings/Movies
 * folders (its single, its album), the earliest one.
 */
export function seriesReleases(rows: Row[], songs: LibSong[]): Row[] {
  const index = new Map<string, LibSong[]>();
  for (const s of songs) {
    if (!s.t || !s.l) continue;
    const a = artistKey(s.a ?? s.aa ?? '');
    for (const k of titleKeys(s.t, s.p)) index.set(`${a}|${k}`, [...(index.get(`${a}|${k}`) ?? []), s]);
  }
  return rows.map((r) => {
    if (!r.series) return r;
    const dir = r.series.dir;
    const name = norm(r.series.name);
    const inSection = (s: LibSong) =>
      ['Openings', 'Endings', 'Películas', 'Recopilatories'].some((sec) => s.p.startsWith(`${dir}/${sec}/`)) || norm(s.l ?? '').startsWith(name);
    if (r.own && !inSection(r.own)) return r;
    const a = artistKey(r.artist);
    const found = new Map<string, LibSong>();
    for (const k of titleKeys(r.title, r.own?.p)) for (const s of index.get(`${a}|${k}`) ?? []) if (!inSection(s)) found.set(s.p, s);
    const first = [...found.values()].sort((x, y) => (x.yr ?? 9999) - (y.yr ?? 9999) || x.p.split('/').length - y.p.split('/').length)[0];
    if (!first) return r;
    return { ...r, album: first.l!, year: first.yr ?? r.year, release: first, own: r.own ?? first };
  });
}

/** Biblioteca's section folders, in the order a series page shows them, with their names here. */
export const SECTION_ORDER: [string, string][] = [
  ['Openings', 'Openings'],
  ['Endings', 'Endings'],
  ['Películas', 'Movies'],
  ['Singles', 'Singles'],
  ['Character songs', 'Character songs'],
  ['Soundtracks', 'Soundtracks'],
  ['Canciones en español', 'Spanish songs'],
  ['Canciones en inglés', 'English songs'],
  ['Videojuegos', 'Video games'],
  ['Recopilatories', 'Compilations'],
  ['Other', 'Other'],
];
const sectionRank = (name: string) => {
  const i = SECTION_ORDER.findIndex(([folder]) => folder.toLowerCase() === name.toLowerCase());
  return i < 0 ? SECTION_ORDER.length - 1.5 : i;
};
export const sectionLabel = (name: string) => SECTION_ORDER.find(([folder]) => folder.toLowerCase() === name.toLowerCase())?.[1] ?? name;

const bySlot = (a: Row, b: Row) =>
  (a.series?.slot ?? 9999) - (b.series?.slot ?? 9999) ||
  (a.year ?? 9999) - (b.year ?? 9999) ||
  (a.track ?? 999) - (b.track ?? 999) ||
  cmp(a.title, b.title);

export function groupsOf(rows: Row[], sortBy: SortBy): Group[] {
  const map = new Map<string, Group>();
  for (const r of rows) {
    const key = r.series ? `series:${r.series.type}/${r.series.id}` : `${artistKey(r.albumArtist)}|${norm(r.album) || r.album}`;
    let g = map.get(key);
    if (!g) {
      g = r.series
        ? { key, kind: 'series', title: r.series.name, artist: r.series.name, year: null, rows: [], sections: [], series: r.series }
        : { key, kind: 'album', title: r.album, artist: r.albumArtist, year: r.year, rows: [], sections: [], series: null };
      map.set(key, g);
    }
    g.rows.push(r);
    if (g.kind === 'album' && r.year && (!g.year || r.year < g.year)) g.year = r.year;
  }
  const groups = [...map.values()];
  for (const g of groups) {
    if (g.kind === 'series') {
      const sections = new Map<string, Row[]>();
      for (const r of g.rows) {
        const name = r.series?.section ?? 'Other';
        sections.set(name, [...(sections.get(name) ?? []), r]);
      }
      g.sections = [...sections]
        .sort(([a], [b]) => sectionRank(a) - sectionRank(b) || cmp(a, b))
        .map(([name, list]) => ({ name, rows: list.sort(bySlot) }));
      g.rows = g.sections.flatMap((s) => s.rows);
    } else {
      g.rows.sort((a, b) => (a.disc ?? 1) - (b.disc ?? 1) || (a.track ?? 999) - (b.track ?? 999) || cmp(a.title, b.title));
    }
  }
  const newest = (g: Group) => Math.max(...g.rows.map((r) => r.like.at));
  groups.sort((a, b) => {
    if (sortBy === 'album') return cmp(a.title, b.title);
    if (sortBy === 'year') return (b.year ?? 0) - (a.year ?? 0) || cmp(a.artist, b.artist);
    if (sortBy === 'added') return newest(b) - newest(a);
    return cmp(a.artist, b.artist) || (b.year ?? 0) - (a.year ?? 0) || cmp(a.title, b.title);
  });
  return groups;
}

/** The rows, folded into releases (the slow part: done once per change of likes or songs). */
export function libraryRows(likes: Like[], songs: LibSong[], extra: Record<string, LibSeries>, mapped: MappedAlbum[] = []): Row[] {
  return seriesReleases(consolidate(rowsOf(likes, songs, extra), songs, mapped), songs);
}

/** Rows matching [filter], grouped and sorted. */
export function filterGroups(rows: Row[], sortBy: SortBy, filter: string): Group[] {
  const q = norm(filter);
  return groupsOf(q ? rows.filter((r) => norm(`${r.title} ${r.artist} ${r.album} ${r.series?.name ?? ''}`).includes(q)) : rows, sortBy);
}

/** All of it: rows, folded into releases, grouped and sorted. */
export function libraryGroups(likes: Like[], songs: LibSong[], extra: Record<string, LibSeries>, sortBy: SortBy, filter: string): Group[] {
  return filterGroups(libraryRows(likes, songs, extra), sortBy, filter);
}
