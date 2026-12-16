import { contextBridge, ipcRenderer } from 'electron';
import {
  BRIDGE_CHANNEL,
  errorResponse,
  isBridgeRequest,
  type BridgeEvent,
  type BridgeEventMessage,
} from '@bitchord/shared/bridge';

/**
 * The desktop app's half of the bridge's relay transport, the one the
 * Firefox extension's content script (web/extension/entrypoints/relay.content.ts)
 * provides: the page's window messages go to the main process over IPC, and
 * the answers and pushes come back as window messages. The page's own code
 * (detectExtension, relayBridge) is unchanged.
 *
 * It runs in an isolated world, so the page can't reach ipcRenderer.
 */

/**
 * Tells the site it's the desktop app (web/app/src/config.ts), so it doesn't
 * ask for the extension, and gives its Settings page the app's own settings
 * (web/app/src/desktop.ts).
 */
contextBridge.exposeInMainWorld('bitchordDesktop', {
  platform: process.platform,
  // BitChord Audio: whether the window can be seen and has focus (main.ts), to stop drawing when not.
  onRenderState: (callback: (state: { visible: boolean; focused: boolean }) => void) => {
    const handler = (_event: unknown, state: { visible: boolean; focused: boolean }) => callback(state);
    ipcRenderer.on('bitchord-window:render', handler);
    return () => ipcRenderer.removeListener('bitchord-window:render', handler);
  },
  settings: {
    get: () => ipcRenderer.invoke('bitchord-desktop:settings'),
    set: (change: unknown) => ipcRenderer.invoke('bitchord-desktop:set-settings', change),
  },
  paths: {
    root: () => ipcRenderer.invoke('bitchord-app:get-root'),
  },
  downloads: {
    save: (name: string, extension: string, bytes: Uint8Array) =>
      ipcRenderer.invoke('bitchord-downloads:save', name, extension, bytes),
    reveal: (path: string | null) => ipcRenderer.invoke('bitchord-downloads:reveal', path),
  },
  config: {
    get: () => ipcRenderer.invoke('bitchord-config:get'),
    set: (patch: unknown) => ipcRenderer.invoke('bitchord-config:set', patch),
  },
  playback: {
    get: () => ipcRenderer.invoke('bitchord-playback:get'),
    set: (state: unknown) => ipcRenderer.invoke('bitchord-playback:set', state),
    saveNow: (state: unknown) => ipcRenderer.send('bitchord-playback:save-now', state),
    updateThumbar: (state: {
      hasTrack: boolean;
      playing: boolean;
      hasNext: boolean;
      shuffle: boolean;
      repeat: 'off' | 'all' | 'one';
    }) => ipcRenderer.send('bitchord-playback:thumbar', state),
    onThumbarAction: (callback: (action: 'toggleShuffle' | 'previous' | 'togglePlay' | 'next' | 'cycleRepeat') => void) => {
      const handler = (_event: unknown, action: 'toggleShuffle' | 'previous' | 'togglePlay' | 'next' | 'cycleRepeat') =>
        callback(action);
      ipcRenderer.on('bitchord-playback:thumbar-action', handler);
      return () => ipcRenderer.removeListener('bitchord-playback:thumbar-action', handler);
    },
  },
  // BitChord Audio: Biblioteca (biblioteca/ipc.ts).
  biblioteca: {
    status: () => ipcRenderer.invoke('biblioteca:status'),
    settings: () => ipcRenderer.invoke('biblioteca:settings'),
    setSettings: (change: unknown) => ipcRenderer.invoke('biblioteca:set-settings', change),
    folder: (dir: string) => ipcRenderer.invoke('biblioteca:folder', dir),
    songs: () => ipcRenderer.invoke('biblioteca:songs'),
    seriesFor: (items: unknown) => ipcRenderer.invoke('biblioteca:series-for', items),
    discographyArtists: () => ipcRenderer.invoke('biblioteca:discography-artists'),
    discography: (disco: unknown) => ipcRenderer.invoke('biblioteca:discography', disco),
    releasesOf: (videoId: string) => ipcRenderer.invoke('biblioteca:releases-of', videoId),
    albumAudit: () => ipcRenderer.invoke('biblioteca:album-audit'),
    albumOf: (id: string) => ipcRenderer.invoke('biblioteca:album-of', id),
    artistAlbums: (names: string[]) => ipcRenderer.invoke('biblioteca:artist-albums', names),
    changes: (limit?: number) => ipcRenderer.invoke('biblioteca:changes', limit),
    rescan: (dir?: string) => ipcRenderer.invoke('biblioteca:rescan', dir ?? ''),
    reveal: (rel: string) => ipcRenderer.invoke('biblioteca:reveal', rel),
    likes: () => ipcRenderer.invoke('biblioteca:likes'),
    like: (ops: unknown[]) => ipcRenderer.invoke('biblioteca:like', ops),
    syncYouTube: (liked: unknown[]) => ipcRenderer.invoke('biblioteca:sync-youtube', liked),
    importSong: (audio: Uint8Array, kind: string, meta: unknown) => ipcRenderer.invoke('biblioteca:import', audio, kind, meta),
    importSince: () => ipcRenderer.invoke('biblioteca:import-since'),
    notifyPlaced: (count: number) => ipcRenderer.invoke('biblioteca:notify-placed', count),
    review: () => ipcRenderer.invoke('biblioteca:review'),
    reviewSeen: (paths: string[] | null) => ipcRenderer.invoke('biblioteca:review-seen', paths),
    move: (rel: string, folder: string) => ipcRenderer.invoke('biblioteca:move', rel, folder),
    folderChoices: () => ipcRenderer.invoke('biblioteca:folder-choices'),
    onEvent: (callback: (event: unknown) => void) => {
      const handler = (_event: unknown, value: unknown) => callback(value);
      ipcRenderer.on('biblioteca:event', handler);
      return () => ipcRenderer.removeListener('biblioteca:event', handler);
    },
  },
  windowControls: {
    minimize: () => ipcRenderer.send('window:minimize'),
    maximize: () => ipcRenderer.send('window:maximize'),
    close: () => ipcRenderer.send('window:close'),
  },
  window: {
    state: () => ipcRenderer.invoke('bitchord-window:state'),
    setFullScreen: (on: boolean) => ipcRenderer.invoke('bitchord-window:set-fullscreen', on),
    onStateChange: (callback: (state: { maximized: boolean; fullscreen: boolean }) => void) => {
      const handler = (_event: unknown, value: { maximized: boolean; fullscreen: boolean }) => callback(value);
      ipcRenderer.on('bitchord-desktop:window-state', handler);
      return () => ipcRenderer.removeListener('bitchord-desktop:window-state', handler);
    },
  },
});

window.addEventListener('message', (event: MessageEvent) => {
  if (event.source !== window || event.origin !== location.origin) return;
  if (!isBridgeRequest(event.data)) return;
  const request = event.data;
  ipcRenderer
    .invoke('bitchord-bridge:call', request)
    .then((response: unknown) => {
      if (response) window.postMessage(response, location.origin);
    })
    .catch((error: unknown) => window.postMessage(errorResponse(request.id, 'internal', String(error)), location.origin));
});

ipcRenderer.on('bitchord-bridge:event', (_event, payload: BridgeEvent) => {
  const message: BridgeEventMessage = { channel: BRIDGE_CHANNEL, direction: 'event', payload };
  window.postMessage(message, location.origin);
});
