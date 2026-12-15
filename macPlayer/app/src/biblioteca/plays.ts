import { useSyncExternalStore } from 'react';
import { usePlayer } from '@/state/player';

/**
 * BitChord Audio: how many times each song was played in this app (the
 * Library view's Plays column, as iTunes counts them). Kept on this Mac, by
 * the key the song played under: `src:biblioteca::<path>` or a YouTube id.
 */
const KEY = 'bitchord.plays.v1';
let counts: Record<string, number> = {};
try {
  counts = JSON.parse(localStorage.getItem(KEY) ?? '{}') as Record<string, number>;
} catch {
  counts = {};
}
const listeners = new Set<() => void>();
let version = 0;
let saveTimer: ReturnType<typeof setTimeout> | null = null;

function bump(id: string) {
  counts[id] = (counts[id] ?? 0) + 1;
  version++;
  for (const l of listeners) l();
  saveTimer ??= setTimeout(() => {
    saveTimer = null;
    try {
      localStorage.setItem(KEY, JSON.stringify(counts));
    } catch {
      // Storage full: the counts stay for this run.
    }
  }, 5_000);
}

export const playsOf = (...ids: (string | null | undefined)[]) => ids.reduce((n, id) => n + (id ? (counts[id] ?? 0) : 0), 0);

/** Re-renders when a count changes. */
export function usePlaysVersion(): number {
  return useSyncExternalStore(
    (l) => {
      listeners.add(l);
      return () => listeners.delete(l);
    },
    () => version,
  );
}

let started = false;
/** Counts a play when a new song starts. Called once (AppShell). */
export function countPlays(): void {
  if (started) return;
  started = true;
  let last: string | null = usePlayer.getState().nowPlaying?.videoId ?? null;
  usePlayer.subscribe((s) => {
    const id = s.nowPlaying?.videoId ?? null;
    if (id === last) return;
    last = id;
    if (id) bump(id);
  });
}
