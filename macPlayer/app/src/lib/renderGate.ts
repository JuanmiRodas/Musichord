/**
 * BitChord Audio: whether the window is out of sight (minimised, hidden) or in
 * the background (another app has focus), from the Mac app's main process.
 * While it is, decorative motion stops — the playing bars, the full-screen
 * player's colour mesh, animated covers, CSS animations — so the GPU rests and
 * the Mac stays cool. Playback is untouched.
 */
type Listener = () => void;
let idle = false;
const listeners = new Set<Listener>();

function set(next: boolean) {
  if (next === idle) return;
  idle = next;
  if (typeof document !== 'undefined') {
    if (idle) document.documentElement.dataset.renderIdle = '';
    else delete document.documentElement.dataset.renderIdle;
  }
  for (const listener of listeners) listener();
}

const api =
  typeof window !== 'undefined'
    ? (window as { bitchordDesktop?: { onRenderState?: (cb: (s: { visible: boolean; focused: boolean }) => void) => () => void } })
        .bitchordDesktop?.onRenderState
    : undefined;
api?.((state) => set(!state.visible || !state.focused));

export const renderIdle = () => idle;
export function subscribeRenderIdle(listener: Listener): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}
