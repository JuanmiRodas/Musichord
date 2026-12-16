import { spawn } from 'node:child_process';

/**
 * BitChord Audio: whether pCloud Drive answers.
 *
 * Biblioteca lives on pCloud Drive, a FUSE disk. When pCloud hangs, any synchronous read
 * of it (readFileSync, statSync, existsSync…) blocks Electron's main thread for good: the
 * app freezes and can't even be quit. So the disk is asked off the main thread (an async
 * stat with a deadline) every few seconds, and nothing in the main process touches it
 * while it doesn't answer: the service waits, the page gets nothing, the watcher pauses.
 */
const DEADLINE_MS = 4000;
const EVERY_MS = 10_000;

let root = '';
let alive = false;
let checkedOnce = false;
let pending: Promise<boolean> | null = null;
let timer: NodeJS.Timeout | null = null;
const waiters = new Set<(ok: boolean) => void>();
const listeners = new Set<(alive: boolean) => void>();

export const mountAlive = () => alive;

/** Calls [listener] whenever the disk starts or stops answering. */
export function onMountChange(listener: (alive: boolean) => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

function set(next: boolean) {
  checkedOnce = true;
  for (const w of waiters) w(next);
  waiters.clear();
  if (next === alive) return;
  alive = next;
  for (const l of listeners) l(next);
}

/** One check. A stat still pending from before means the disk is still stuck. */
export function probeMount(): Promise<boolean> {
  if (pending) return pending.then(() => alive);
  // An open and a read, not a stat: macOS answers a stat of a stuck FUSE disk from its cache,
  // while opening anything on it (what fs.watch and every read do) hangs. And in a child
  // process, not Node's thread pool: a read stuck there would keep the app from ever quitting.
  const probe = new Promise<boolean>((resolve) => {
    try {
      const child = spawn('/bin/ls', ['-f', root], { stdio: 'ignore', detached: true });
      child.unref();
      child.once('error', () => resolve(false));
      child.once('exit', (code) => resolve(code === 0));
    } catch {
      resolve(false);
    }
  });
  pending = probe;
  const deadline = new Promise<boolean>((resolve) => setTimeout(() => resolve(false), DEADLINE_MS));
  void probe.finally(() => {
    if (pending === probe) pending = null;
  });
  // The stat may answer late: then it counts as soon as it does.
  void probe.then((ok) => set(ok));
  return Promise.race([probe, deadline]).then((ok) => {
    set(ok);
    return ok;
  });
}

/** Starts watching [dir] (Biblioteca's root); safe to call again with a new root. */
export function watchMount(dir: string): void {
  if (root !== dir) {
    root = dir;
    alive = false;
    checkedOnce = false;
  }
  if (timer) clearInterval(timer);
  timer = setInterval(() => void probeMount(), EVERY_MS);
  void probeMount();
}

/** Resolves once the disk has answered (true) or the first check failed (false). */
export function firstCheck(): Promise<boolean> {
  if (checkedOnce) return Promise.resolve(alive);
  return new Promise((resolve) => waiters.add(resolve));
}
