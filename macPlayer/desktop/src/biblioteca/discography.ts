import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { logLines } from './changeLog';
import { mainArtist, sameArtist, type SongLink } from './likes';
import { nfc } from './paths';
import { dataDir } from './settings';

/**
 * BitChord Audio: every YouTube Music release a recording of Biblioteca is on.
 *
 * A song is on YouTube Music many times: its single, its album, each best-of
 * and compilation. song-links.json only knew one or two of those ids, so a
 * song played from a compilation (ZARD Best Request ~35th Anniversary~) wasn't
 * recognised as your file, and played from YouTube with YouTube's cover. The
 * page reads each artist's albums and singles from YouTube Music (one request
 * every 4 s, at night) and hands them here; every track that is clearly one of
 * the artist's recordings (same main artist, same title, same version — live,
 * remix, cover… —, length within 4 s) adds its video id to that recording's
 * `y`. A track that could be two recordings is left out. The releases are kept
 * in userData/discography/ for the Library view.
 */

export interface YtTrack {
  videoId: string;
  title: string;
  durationSec: number | null;
  artists: string[];
}
export interface YtRelease {
  id: string;
  title: string;
  subtitle: string;
  thumbnail: string | null;
  tracks: YtTrack[];
}
export interface ArtistDiscography {
  artist: string;
  artistId: string | null;
  ytmName?: string | null;
  releases: YtRelease[];
}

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
  const p = nfc(path);
  const langMatch = DUB_PATH_LANG_RE.exec(p);
  if (langMatch) return dubTagForLang(langMatch[1]!);
  if (/(?:^|\/)fandubs?(?:\/|$)/i.test(p)) return 'dub:fandub';
  if (DUB_PATH_DIR_RE.test(p)) return 'dub';
  return null;
};

function extractDubTokens(title: string, path?: string | null): string[] {
  const out = new Set<string>();
  const cleanTitle = title.replace(SUBTITLE_NOISE_RE, ' ');
  const cleanPath = path ? nfc(path).replace(SUBTITLE_NOISE_RE, ' ') : '';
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
  // Track-title-only anniversary/edition/dated-mix markers (never read off album names, so
  // Best-Of / Anniversary compilations holding the original studio track still match).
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

export const versionOf = (title: string, path?: string | null) => extractVersion(title, path).version;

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
  stripParenGroups(nfc(s).normalize('NFKC').toLowerCase())
    .replace(/～.*?～|〜.*?〜/g, '')
    .replace(/[^\p{L}\p{N}]+/gu, '');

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

/** Keys a title is known by: the whole title and, for "Romaji (日本語)", each name alone; with its version. */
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
  // "春はゆく - haruhayuku": each name alone too (skipping pure version segments).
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

const cacheDir = () => {
  const dir = join(dataDir(), 'discography');
  mkdirSync(dir, { recursive: true });
  return dir;
};
const artistFile = (artist: string) => join(cacheDir(), `${createHash('sha1').update(mainArtist(artist)).digest('hex').slice(0, 16)}.json`);
const indexFile = () => join(cacheDir(), 'index.json');

function readIndex(): Record<string, { at: number; releases: number; added: number }> {
  try {
    return JSON.parse(readFileSync(indexFile(), 'utf8')) as Record<string, { at: number; releases: number; added: number }>;
  } catch {
    return {};
  }
}

/** Normalized keys an artist is known by (e.g. "Utada Hikaru (宇多田ヒカル)" → utadahikaru, 宇多田ヒカル, hikaruutada). */
export function artistAliases(name: string): Set<string> {
  const out = new Set<string>();
  const outer = stripParenGroups(firstCredit(name)).replace(/\s+/g, ' ').trim();
  const kOuter = mainArtist(outer);
  if (kOuter) out.add(kOuter);
  const kMain = mainArtist(firstCredit(name));
  if (kMain) out.add(kMain);
  for (const m of name.matchAll(/[(（]([^)）]+)[)）]/g)) {
    const k = mainArtist(m[1]!);
    if (k) out.add(k);
  }
  if (/^[A-Za-zÀ-ÿ'-]+\s+[A-Za-zÀ-ÿ'-]+$/.test(outer)) {
    const [w1, w2] = outer.split(/\s+/);
    if (w1 && w2) {
      const rev = mainArtist(`${w2} ${w1}`);
      if (rev) out.add(rev);
    }
  }
  return out;
}

/** The main credit of a name: "Aitana, Fangoria" → "Aitana". */
export const firstCredit = (name: string) => name.split(/\s*(?:,|、|&|＆|\bfeat\.?|\bft\.?|×|\sx\s|\swith\s)\s*/)[0]!.trim();

/** A liked song as the mapping needs it (BitChord Likes). */
export interface LikedSong {
  key: string;
  f?: string;
  y?: string[];
  t?: string;
  a?: string;
  s?: number;
}

/**
 * The artists of Biblioteca (song-links) and of your likes, most liked and
 * biggest first, with when each was last read.
 */
export function discographyArtists(links: SongLink[], likes: LikedSong[]) {
  const likedIds = new Set(likes.map((l) => l.key));
  const byArtist = new Map<string, { name: string; records: number; liked: number }>();
  const add = (artist: string | undefined, liked: boolean, record: boolean) => {
    if (!artist) return;
    const name = firstCredit(artist);
    const key = mainArtist(name);
    if (!key || /^(varios artistas|various artists)/i.test(name)) return;
    const entry = byArtist.get(key) ?? { name, records: 0, liked: 0 };
    if (record) entry.records++;
    if (liked) entry.liked++;
    byArtist.set(key, entry);
  };
  for (const link of links) if (!link.gone) add(link.a, likedIds.has(link.id), true);
  const linkIds = new Set(links.map((l) => l.id));
  for (const like of likes) if (!linkIds.has(like.key)) add(like.a, true, false);
  const index = readIndex();
  return [...byArtist.entries()]
    .map(([key, v]) => ({ ...v, doneAt: index[key]?.at ?? 0, releases: index[key]?.releases ?? 0 }))
    .sort((a, b) => b.liked - a.liked || b.records - a.records);
}

/** The cached releases of [artist], or null. */
export function cachedDiscography(artist: string): ArtistDiscography | null {
  try {
    return JSON.parse(readFileSync(artistFile(artist), 'utf8')) as ArtistDiscography;
  } catch {
    return null;
  }
}

/** One release a recording is on, as the mapping keeps it. */
export interface ReleaseRef {
  /** YouTube Music album id (MPREb_…). */
  id: string;
  title: string;
  /** album, single, ep, compilation (best-of, collection…). */
  type: string;
  year: number | null;
  thumbnail: string | null;
  /** The recording's video id on this release, and its track number. */
  y: string;
  n: number;
}

const COMPILATION = /\b(best|greatest|hits|collection|selection|singles|anthology|complete|essential|memorial|golden|request|anniversary)\b|ベスト|コレクション|セレクション/i;
export function releaseType(r: YtRelease): string {
  const kind = /^\s*(single|ep|album)/i.exec(r.subtitle)?.[1]?.toLowerCase() ?? 'album';
  return kind === 'album' && COMPILATION.test(r.title) ? 'compilation' : kind;
}
export const yearOf = (subtitle: string) => {
  const m = /\b(19|20)\d\d\b/.exec(subtitle);
  return m ? Number(m[0]) : null;
};

type SongLinksFile = { version: number; updated: number; songs: (SongLink & { y?: string[] })[] };
function readSongLinks(file: string): SongLinksFile | null {
  try {
    return JSON.parse(readFileSync(file, 'utf8')) as SongLinksFile;
  } catch {
    return null;
  }
}

export interface SeriesRole {
  series: string;
  section: string;
  slot?: string;
}

type Recording = {
  key: string;
  t: string;
  a?: string;
  s?: number;
  f?: string;
  y: Set<string>;
  seriesRoles?: SeriesRole[];
  record?: SongLink & { y?: string[] };
};

/**
 * Maps [disco]'s releases onto the recordings of Biblioteca and of your likes:
 *  - song-links.json: each record's `y` gains the video ids of its other releases;
 *  - .bitchord-library/releases/: video id → recording, and recording → every release it is on
 *    (title, type, year, cover, its track there), so a player knows at once, for any copy it
 *    plays, which file is yours and which albums and compilations the song is on.
 * A track is a recording's when its video id is already one of the recording's, or when the
 * main artist, title (romaji or Japanese), version and length (±4 s) all agree and no other
 * recording fits. Returns the ids added and the tracks left out as unsure.
 */
export function applyDiscography(
  root: string,
  disco: ArtistDiscography,
  likes: LikedSong[] = [],
): { added: number; unsure: number; releases: number; mapped: number; pruned?: number } {
  writeFileSync(artistFile(disco.artist), JSON.stringify(disco));
  const file = join(root, '.bitchord-library', 'song-links.json');
  const data = readSongLinks(file);
  const artistKey = mainArtist(disco.artist);
  const artistKeys = artistAliases(disco.artist);
  if (disco.ytmName) for (const k of artistAliases(disco.ytmName)) artistKeys.add(k);
  const owner = new Map<string, string>();
  for (const s of data?.songs ?? []) for (const y of s.y ?? []) owner.set(y, s.id);

  // The recordings of this artist: Biblioteca's (song-links) and the liked songs that aren't files.
  const recordings: Recording[] = [];
  for (const s of data?.songs ?? []) {
    if (s.gone || !s.t || mainArtist(firstCredit(s.a ?? '')) !== artistKey) continue;
    recordings.push({ key: s.id, t: s.t, a: s.a, s: s.s, f: s.f, y: new Set(s.y ?? []), record: s });
  }
  const recordIds = new Set(recordings.map((r) => r.key));
  for (const like of likes) {
    if (!like.t || recordIds.has(like.key) || mainArtist(firstCredit(like.a ?? '')) !== artistKey) continue;
    if ((like.y ?? []).some((y) => owner.has(y))) continue; // Its recording is a file: covered above.
    recordings.push({ key: like.key, t: like.t, a: like.a, s: like.s, f: like.f, y: new Set(like.y ?? []) });
  }
  const byVideo = new Map<string, Recording>();
  const byKey = new Map<string, Recording[]>();
  for (const r of recordings) {
    for (const y of r.y) byVideo.set(y, r);
    for (const k of titleKeys(r.t, r.f)) byKey.set(k, [...(byKey.get(k) ?? []), r]);
  }

  let added = 0;
  let pruned = 0;
  let unsure = 0;
  const lines: string[] = [];
  const prunedPairs: { videoId: string; recordingKey: string }[] = [];
  const found = new Map<string, { recording: Recording; refs: ReleaseRef[] }>();
  for (const release of disco.releases) {
    const type = releaseType(release);
    const year = yearOf(release.subtitle);
    const liveRelease = /\b(live|en directo|en vivo|tour|concert|unplugged)\b/i.test(release.title);
    const dubReleaseLang = DUB_PATH_LANG_RE.exec(release.title) ?? /\bcanciones\s+en\s+(espa[ñn]ol|espanol|castellano|latino|ingl[eé]s|ingles|english|franc[eé]s|frances|french|italiano|alem[aá]n|catal[aà]n?)\b/i.exec(release.title);
    const dubReleaseHint = dubReleaseLang
      ? `Canciones en ${dubReleaseLang[1]}/`
      : /\bfandubs?\b/i.test(release.title)
        ? 'Fandubs/'
        : /\bdoblajes?\b/i.test(release.title)
          ? 'Doblajes/'
          : '';
    const releasePathHint = `${liveRelease ? 'Lives/' : ''}${dubReleaseHint}` || null;
    release.tracks.forEach((track, i) => {
      if (!track.videoId) return;
      if (track.artists.length && !track.artists.some((a) => [...artistAliases(firstCredit(a))].some((k) => artistKeys.has(k)))) return;
      let recording = byVideo.get(track.videoId);
      if (recording) {
        const trackVersion = versionOf(track.title, releasePathHint);
        const recVersion = versionOf(recording.t, recording.f);
        const versionMismatch = trackVersion !== recVersion;
        const durationMismatch = !!recording.s && !!track.durationSec && Math.abs(recording.s - track.durationSec) > 4;
        if (versionMismatch || durationMismatch) {
          recording.y.delete(track.videoId);
          if (recording.record?.y) {
            recording.record.y = recording.record.y.filter((y) => y !== track.videoId);
          }
          byVideo.delete(track.videoId);
          if (owner.get(track.videoId) === recording.key) owner.delete(track.videoId);
          prunedPairs.push({ videoId: track.videoId, recordingKey: recording.key });
          pruned++;
          lines.push(`unlinked ${track.title} (${release.title}) ≠ ${recording.f ?? recording.t}`);
          recording = undefined;
        }
      }
      if (!recording) {
        const candidates = new Map<string, Recording>();
        for (const k of titleKeys(track.title, releasePathHint)) for (const r of byKey.get(k) ?? []) candidates.set(r.key, r);
        const fits = [...candidates.values()].filter((r) => !r.s || !track.durationSec || Math.abs(r.s - track.durationSec) <= 4);
        if (fits.length !== 1) {
          if (fits.length > 1) unsure++;
          return;
        }
        const r = fits[0]!;
        // No length on either side: only when the whole title is the same.
        if ((!r.s || !track.durationSec) && norm(r.t) !== norm(track.title)) {
          unsure++;
          return;
        }
        if (owner.has(track.videoId) && owner.get(track.videoId) !== r.key) {
          unsure++;
          return;
        }
        recording = r;
        r.y.add(track.videoId);
        byVideo.set(track.videoId, r);
        if (r.record) {
          r.record.y = [...(r.record.y ?? []), track.videoId];
          owner.set(track.videoId, r.key);
          added++;
          lines.push(`${track.title} (${release.title}) → ${r.f}`);
        }
      }
      const entry = found.get(recording.key) ?? { recording, refs: [] };
      if (!entry.refs.some((x) => x.id === release.id && x.y === track.videoId)) {
        entry.refs.push({ id: release.id, title: release.title, type, year, thumbnail: release.thumbnail, y: track.videoId, n: i + 1 });
      }
      found.set(recording.key, entry);
    });
  }

  if ((added || pruned) && data) {
    backupOnce(root, file, 'song-links.json');
    data.updated = Date.now();
    atomic(file, JSON.stringify(data));
  }
  const mapped = writeReleases(root, [...found.values()], prunedPairs);
  if (added || pruned || mapped) {
    logLines(root, [
      {
        at: Date.now(),
        kind: 'note',
        text: `YouTube Music releases of ${disco.artist}: ${disco.releases.length} read, ${mapped} recordings mapped to their releases, ${added} more ids in song-links${pruned ? `, ${pruned} stale ids pruned` : ''}, ${unsure} tracks left out as unsure. ${lines.slice(0, 15).join('; ')}`,
      },
    ]);
  }
  const index = readIndex();
  index[artistKey] = { at: Date.now(), releases: disco.releases.length, added };
  writeFileSync(indexFile(), JSON.stringify(index));
  return { added, unsure, releases: disco.releases.length, mapped, ...(pruned ? { pruned } : {}) };
}

export function atomic(abs: string, text: string) {
  const tmp = `${abs}.tmp`;
  writeFileSync(tmp, text);
  renameSync(tmp, abs);
}

function backupOnce(root: string, abs: string, name: string) {
  const stamp = new Date().toISOString().slice(0, 10);
  const dir = join(root, '.bitchord-library', 'claude-changes', 'discography', stamp);
  const target = join(dir, name);
  if (existsSync(target) || !existsSync(abs)) return;
  mkdirSync(dir, { recursive: true });
  copyFileSync(abs, target);
}

export const shardOfKey = (key: string) => createHash('sha1').update(key).digest('hex')[0]!;
export const shardOfVideo = (id: string) => id[0]!.toLowerCase().replace(/[^a-z0-9]/, '_');

export interface SeriesCache {
  folders: [string, string][];
  recs: Map<string, Record<string, { type?: string; series?: string }>>;
}

function loadSeriesCache(root: string): SeriesCache {
  const catalog = join(root, '.bitchord-library', 'catalog');
  let folders: [string, string][] = [];
  try {
    const raw = JSON.parse(readFileSync(join(catalog, 'folders.json'), 'utf8')) as
      | { folders?: Record<string, { type: string; id: string }> }
      | Record<string, { type: string; id: string }>;
    const map = ('folders' in raw && raw.folders ? raw.folders : raw) as Record<string, { type: string; id: string }>;
    folders = Object.entries(map)
      .filter(([, ref]) => ref?.type && ref?.id)
      .map(([dir, ref]): [string, string] => [nfc(dir), `${ref.type}/${ref.id}`])
      .sort((a, b) => b[0].length - a[0].length);
  } catch {
    folders = [];
  }
  return { folders, recs: new Map() };
}

/** Series reference ("anime/sailor-moon", "games/...") for a recording from catalog/recs or folders.json. */
export function seriesRefForRecording(root: string, key: string, file?: string | null, cache?: SeriesCache): string | null {
  const c = cache ?? loadSeriesCache(root);
  const shard = key[0]?.toLowerCase().replace(/[^a-f0-9]/, '');
  if (shard && key.includes('-')) {
    if (!c.recs.has(shard)) {
      try {
        c.recs.set(
          shard,
          JSON.parse(readFileSync(join(root, '.bitchord-library', 'catalog', 'recs', `${shard}.json`), 'utf8')) as Record<
            string,
            { type?: string; series?: string }
          >,
        );
      } catch {
        c.recs.set(shard, {});
      }
    }
    const rec = c.recs.get(shard)![key];
    if (rec?.series) return `${rec.type ?? 'anime'}/${rec.series}`;
  }
  if (file) {
    const f = nfc(file);
    const hit = c.folders.find(([dir]) => f.startsWith(`${dir}/`));
    if (hit) return hit[1];
  }
  return null;
}

/**
 * `.bitchord-library/releases/`:
 *   videos/<1st char of the id, lower case>.json      { "<videoId>": "<recording key>" }
 *   recordings/<1st hex of sha1(key)>.json            { "<recording key>": { t, a, f?, series?, y: [...], releases: [ReleaseRef] } }
 * The recording key is the song-links id for a Biblioteca file, else the BitChord Likes key.
 */
export function writeReleases(
  root: string,
  entries: { recording: Recording; refs: ReleaseRef[] }[],
  pruned: { videoId: string; recordingKey: string }[] = [],
): number {
  if (!entries.length && !pruned.length) return 0;
  const base = join(root, '.bitchord-library', 'releases');
  mkdirSync(join(base, 'videos'), { recursive: true });
  mkdirSync(join(base, 'recordings'), { recursive: true });
  const read = <T>(abs: string): T => {
    try {
      return JSON.parse(readFileSync(abs, 'utf8')) as T;
    } catch {
      return {} as T;
    }
  };
  const seriesCache = loadSeriesCache(root);
  const recShards = new Map<string, Record<string, unknown>>();
  const vidShards = new Map<string, Record<string, string>>();
  const prunedByRec = new Map<string, Set<string>>();
  for (const p of pruned) {
    const set = prunedByRec.get(p.recordingKey) ?? new Set<string>();
    set.add(p.videoId);
    prunedByRec.set(p.recordingKey, set);
  }
  const writtenKeys = new Set<string>();
  const writtenVideos = new Set<string>();
  for (const { recording, refs } of entries) {
    writtenKeys.add(recording.key);
    const rs = shardOfKey(recording.key);
    if (!recShards.has(rs)) recShards.set(rs, read(join(base, 'recordings', `${rs}.json`)));
    const prevObj = recShards.get(rs)![recording.key] as { releases?: ReleaseRef[]; series?: string; seriesRoles?: SeriesRole[] } | undefined;
    const prunedSet = prunedByRec.get(recording.key);
    const previous = (prevObj?.releases ?? []).filter((p) => !prunedSet?.has(p.y));
    const merged = [...previous.filter((p) => !refs.some((r) => r.id === p.id && r.y === p.y)), ...refs].sort(
      (a, b) => (a.year ?? 9999) - (b.year ?? 9999) || a.title.localeCompare(b.title),
    );
    const series = seriesRefForRecording(root, recording.key, recording.f, seriesCache) ?? prevObj?.series ?? null;
    const prevRoles = prevObj?.seriesRoles ?? [];
    const incomingRoles = recording.seriesRoles ?? [];
    const roleMap = new Map<string, SeriesRole>();
    for (const sr of [...prevRoles, ...incomingRoles]) {
      const k = `${sr.series}|${sr.section}|${sr.slot ?? ''}`;
      if (!roleMap.has(k)) roleMap.set(k, sr);
    }
    const seriesRoles = [...roleMap.values()];
    recShards.get(rs)![recording.key] = {
      t: recording.t,
      a: recording.a,
      ...(recording.f ? { f: recording.f } : {}),
      ...(series ? { series } : {}),
      ...(seriesRoles.length ? { seriesRoles } : {}),
      y: [...recording.y],
      releases: merged,
    };
    for (const y of recording.y) {
      writtenVideos.add(y);
      const vs = shardOfVideo(y);
      if (!vidShards.has(vs)) vidShards.set(vs, read(join(base, 'videos', `${vs}.json`)));
      vidShards.get(vs)![y] = recording.key;
    }
  }
  // Remove pruned videoIds from recording and video shards (even if that recording had no new refs in this pass).
  for (const [recKey, vids] of prunedByRec) {
    if (!writtenKeys.has(recKey)) {
      const rs = shardOfKey(recKey);
      if (!recShards.has(rs)) recShards.set(rs, read(join(base, 'recordings', `${rs}.json`)));
      const prevObj = recShards.get(rs)![recKey] as { y?: string[]; releases?: ReleaseRef[] } | undefined;
      if (prevObj) {
        recShards.get(rs)![recKey] = {
          ...prevObj,
          y: (prevObj.y ?? []).filter((y) => !vids.has(y)),
          releases: (prevObj.releases ?? []).filter((r) => !vids.has(r.y)),
        };
      }
    }
    for (const y of vids) {
      if (writtenVideos.has(y)) continue;
      const vs = shardOfVideo(y);
      if (!vidShards.has(vs)) vidShards.set(vs, read(join(base, 'videos', `${vs}.json`)));
      if (vidShards.get(vs)![y] === recKey) {
        delete vidShards.get(vs)![y];
      }
    }
  }
  for (const [s, obj] of recShards) atomic(join(base, 'recordings', `${s}.json`), JSON.stringify(obj));
  for (const [s, obj] of vidShards) atomic(join(base, 'videos', `${s}.json`), JSON.stringify(obj));
  return entries.length;
}

export interface RecordingReleases {
  key: string;
  t: string;
  a?: string;
  f?: string;
  series?: string;
  seriesRoles?: SeriesRole[];
  y: string[];
  releases: ReleaseRef[];
}

/**
 * BitChord Audio: at play time, the recording [videoId] is and every release it is on, from
 * `releases/`. Reads only the two small shards it needs.
 */
export async function releasesOf(root: string, videoId: string): Promise<RecordingReleases | null> {
  if (!videoId) return null;
  const base = join(root, '.bitchord-library', 'releases');
  try {
    // BitChord Audio: off the main thread: a stuck pCloud mount must not freeze the app.
    const videos = JSON.parse(await readFile(join(base, 'videos', `${shardOfVideo(videoId)}.json`), 'utf8')) as Record<string, string>;
    const key = videos[videoId];
    if (!key) return null;
    const recordings = JSON.parse(await readFile(join(base, 'recordings', `${shardOfKey(key)}.json`), 'utf8')) as Record<string, Omit<RecordingReleases, 'key'>>;
    const entry = recordings[key];
    return entry ? { key, ...entry } : null;
  } catch {
    return null;
  }
}
