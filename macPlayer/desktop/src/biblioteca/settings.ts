import { app } from 'electron';
import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';

/**
 * BitChord Audio: settings of the Biblioteca integration (the user's music
 * collection in pCloud Drive), kept in the app's userData folder.
 */
export interface BibliotecaSettings {
  /** The collection the app shows and the watcher keeps mapped. */
  root: string;
  /** A synced local copy (pCloud Sync): its changes trigger an immediate rescan of the same folder in `root`. */
  syncRoot: string;
  /** Full rescan of `root`, for changes made from the web or the phone (pCloud Drive reports only local ones). */
  rescanMinutes: number;
  /** Library view: an album shows its cover from this many songs up. */
  coverThreshold: number;
  /**
   * Whether new songs get a BITCHORD_ID tag (the id song-links gave them). Written by
   * BitChord Library (jaudiotagger, ID3 v2.3, checked after writing) through its order inbox.
   */
  writeIds: boolean;
  /** Whether the watcher updates the mapping by itself (off: it only logs). */
  autoMap: boolean;
  /** Start at login, hidden in the menu bar. */
  openAtLogin: boolean;
  /** pCloud's WebDAV host, as the phone names Biblioteca files (song-links `o`). */
  webdavHost: string;
}

export const DEFAULT_SETTINGS: BibliotecaSettings = {
  root: join(homedir(), 'pCloud Drive', 'Biblioteca'),
  syncRoot: join(homedir(), 'Biblioteca'),
  rescanMinutes: 10,
  coverThreshold: 3,
  writeIds: true,
  autoMap: true,
  openAtLogin: true,
  webdavHost: 'ewebdav.pcloud.com',
};

let current: BibliotecaSettings | null = null;

export function dataDir(): string {
  const dir = join(app.getPath('userData'), 'biblioteca');
  mkdirSync(dir, { recursive: true });
  return dir;
}

const file = () => join(dataDir(), 'settings.json');

export function bibliotecaSettings(): BibliotecaSettings {
  if (current) return current;
  let stored: Partial<BibliotecaSettings> = {};
  try {
    if (existsSync(file())) stored = JSON.parse(readFileSync(file(), 'utf8')) as Partial<BibliotecaSettings>;
  } catch {
    stored = {};
  }
  current = { ...DEFAULT_SETTINGS, ...stored };
  return current;
}

export function updateBibliotecaSettings(change: Partial<BibliotecaSettings>): BibliotecaSettings {
  const next: BibliotecaSettings = { ...bibliotecaSettings() };
  for (const key of Object.keys(DEFAULT_SETTINGS) as (keyof BibliotecaSettings)[]) {
    const value = change[key];
    if (value === undefined || typeof value !== typeof DEFAULT_SETTINGS[key]) continue;
    (next as unknown as Record<string, unknown>)[key] = value;
  }
  next.rescanMinutes = Math.max(2, Math.min(240, Math.round(next.rescanMinutes)));
  next.coverThreshold = Math.max(1, Math.min(50, Math.round(next.coverThreshold)));
  current = next;
  const tmp = `${file()}.tmp`;
  writeFileSync(tmp, JSON.stringify(next, null, 2));
  renameSync(tmp, file());
  return next;
}
