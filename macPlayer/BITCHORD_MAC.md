# BitChord Audio for Mac

Upstream BitChord's desktop app (`web/` of kushagrasinghx/BitChord, Electron + React, copied here as
`macPlayer/` at upstream commit 84e796c) with the fork's own Biblioteca. Built by
`.github/workflows/mac-player.yml` → pre-release `mac-player-2.0.N` (Apple Silicon, ad-hoc signed).

## What the fork adds (comments start with `BitChord Audio:`)

| Where | What |
|---|---|
| `desktop/src/biblioteca/service.ts` | The watcher: FSEvents on `~/pCloud Drive/Biblioteca` and on the pCloud Sync copy `~/Biblioteca`, a full rescan every 10 min, outage guard (a listing that lost most files waits for a second scan) |
| `desktop/src/biblioteca/diff.ts` | Two listings → add / remove / move (inode, else unique size) / modify; folder moves |
| `desktop/src/biblioteca/mapping.ts` | Keeps song-links, catalog (moves, paths, pages, folders.json, manifest) and folder playlists in step |
| `desktop/src/biblioteca/changeLog.ts` | Log: app folder + `Biblioteca/.bitchord-library/changes/YYYY-MM.jsonl` |
| `desktop/src/biblioteca/likes.ts` | BitChord Likes (`.bitchord-library/likes/`, see LIBRARY_LINK.md) and its YouTube Music sync rules |
| `desktop/src/biblioteca/protocol.ts` | `bitchord-lib://` songs (Range), covers by context folder, catalog and Biblioteca images |
| `desktop/src/biblioteca/index.ts`, `tags.ts`, `alias.ts` | The index (userData), tags (music-metadata; from the sync copy when possible, from pCloud Drive only 01:00–07:00), Finder aliases |
| `app/src/biblioteca/` | Page API, own-files-first lookup, BitChord Likes ⇄ YouTube Music (`likesSync.ts`) |
| `app/src/pages/MyLibraryPage.tsx` | Library: BitChord Likes as iTunes "album by artist"; cover from N songs; click → whole album from YouTube Music; cloud icon = in pCloud |
| `app/src/pages/CollectionPage.tsx` | Music collection: Biblioteca's folders; aliases play the real file with the folder's cover |
| `app/src/pages/SeriesPage.tsx` | Series pages from `catalog/<type>/<id>/page.json` (v3) |
| `app/src/pages/WatcherPage.tsx` | Watcher status, log and settings |
| `app/src/playback/youtube/engine.ts`, `addons/resolve.ts` | Biblioteca songs play as `src:biblioteca::<path>`; a YouTube song that is a Biblioteca file (song-links `y`) plays the file |

| `desktop/src/biblioteca/importer.ts`, `app/src/biblioteca/importer.ts`, `app/src/pages/ReviewPage.tsx` | New likes not in Biblioteca: YouTube Music audio → WAV → AAC 256 (afconvert) → tags + cover + BITCHORD_ID + YTM_VIDEO_ID → placed (folder of a credited artist that has one, then the catalog's series `Other/`, then a new artist folder), song-links entry with `y`, notification and "Review new songs". Automatic only for likes made after it first ran; older ones with "Download all" |

## Still to do
- Phone: write and read `likes/*.jsonl`.
- Offline sync of only the Library's songs to the Mac (to replace the full pCloud Sync).
