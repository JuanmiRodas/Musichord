# Claude dirige BitChord Library (Mac)

BitChord Library tiene acceso directo a pCloud Drive y a internet. Claude no ejecuta nada en el Mac:
**escribe órdenes**, la app las ejecuta y deja el resultado, y Claude lo lee y corrige. Las
instrucciones cambian sin actualizar la app: lo que cambia son los datos de cada orden.

## Canales

| Canal | Entrada | Respuestas | Estado en vivo |
|---|---|---|---|
| Local (Claude conectado al Mac) | `~/Music/.bitchord-live/inbox/*.json` | `~/Music/.bitchord-live/outbox/*.txt` | `~/Music/.bitchord-live/live.json`, `log.txt` |
| GitHub (siempre) | `JuanmiRodas/bitchord-logs` → `mac/inbox/*.json` | `mac/outbox/*.txt` | `mac/status/live.json` (cada minuto) |

- GitHub solo funciona si en **Ajustes → GitHub: órdenes de Claude** hay un token con lectura y
  escritura en `bitchord-logs` (se guarda en `keys.json`, solo en el Mac). La app mira el repo cada 30 s,
  pasa cada orden al buzón local y la borra del repo.
- Los planes grandes van como archivo aparte en `mac/plans/…` y la orden los cita (`"plan": "mac/plans/x.json"`).
- Una orden `job` cada vez: las demás esperan en el buzón.
- El resultado de un job es `outbox/<id>.result.txt` (JSON). Mientras corre, `live.json` dice el paso, el
  archivo en curso, cuántos van y los últimos errores. `{"cmd": "stop"}` lo para al terminar el archivo en curso.

## Órdenes

```jsonc
{"cmd": "status"}                      // resumen y versión
{"cmd": "stop"}
{"cmd": "scan"} / {"cmd": "build"} / {"cmd": "scan+build"} / {"cmd": "update"}
{"cmd": "cli", "args": ["albums", "--only", "Pokémon", "--dry-run"]}   // cualquier orden de la línea de comandos
{"cmd": "job", "id": "pokemon-tags-1", "dryRun": false, "steps": [ … ]}
```

`id` identifica el job: si se vuelve a mandar con el mismo `id`, se salta lo ya hecho (se reanuda).
`dryRun: true` lo enseña todo sin escribir nada (en `tags`, `preview` con los primeros 50 cambios).

## Pasos de un job (lista cerrada)

Las rutas son relativas a la biblioteca (`Biblioteca/`); para leer también vale `OnlineOnly/…`.
Nada fuera de la biblioteca se escribe, nada se borra, no se ejecuta código.

| op | Qué hace | Campos |
|---|---|---|
| `tags` | Escribe etiquetas en sitio (jaudiotagger: MP4 `----:com.apple.iTunes:*`, MP3 ID3 v2.3 `TXXX`) y comprueba que el archivo sigue teniendo duración | `base` (carpeta), `items` o `plan`, `workers` (1–4, por defecto 3). Cada item: `path`, `set` {title, artist, album, album_artist, date, track, disc, genre, grouping, comment, composer; `null` borra}, `custom` {NOMBRE: valor; `null` borra}, `cover` opcional ({"url"} o {"file"}) |
| `cover` | Incrusta una portada en archivos | `source` {"url": … o "file": …, "rightHalf": true para la mitad derecha de un desplegable}, `paths` y/o `folder`, `maxSide` (1000), `saveAsFolderJpg` |
| `rename` | Mueve o renombra dentro de la biblioteca (nombres nuevos en NFD, nunca sobrescribe; para deshacer: `jobs/<id>.moves.jsonl`) | `items` o `plan`: [{from, to}] |
| `write` | Escribe un `.json`, `.txt` o `.m3u` en la biblioteca (copia del anterior en `jobs/`) | `path`, `content` o `from` (archivo del repo) |
| `fetch` | Descarga de una API permitida y devuelve el texto | `url`, `post` (cuerpo JSON, p. ej. AniList) |
| `verify` | Comprueba archivos: se leen, tienen duración, tienen las etiquetas pedidas; cuenta los sin portada | `paths` y/o `folder`, `requireCustom` [...], `requireTags` [...] |
| `readTags` | Devuelve todas las etiquetas (máx. 500 archivos) | `paths` y/o `folder`, `max` |
| `list` | Lista una carpeta | `path`, `depth` (1–6) |
| `cli` | Una orden de la línea de comandos | `args` |

Hosts permitidos para descargas: iTunes/mzstatic, Deezer, pocketmonsters.net, IMDb suggestion
(media-imdb, media-amazon), TVMaze, AniList, MusicBrainz, Cover Art Archive, archive.org,
VGMdb (vgmdb.info, vgm.io), canta-per-me.net, Wikipedia/Wikimedia. Solo HTTPS.

Las portadas se comprueban antes de incrustarlas (JPEG o PNG, más de 5 KB, al menos 420 px) y se
dejan en JPEG de 1000 px como máximo.

## Ejemplo

```json
{"cmd": "job", "id": "shin-covers-1", "steps": [
  {"op": "fetch", "url": "https://itunes.apple.com/search?term=GO%20WAY%20Koda%20Kumi&country=jp&entity=album&limit=5"},
  {"op": "cover", "folder": "Crayon Shin-chan/Singles/Películas/2006 - Movie 14 - GO WAY!! - Koda Kumi (倖田來未)",
   "source": {"url": "https://is1-ssl.mzstatic.com/image/thumb/…/1200x1200bb.jpg"}},
  {"op": "verify", "folder": "Crayon Shin-chan", "requireCustom": ["ANIME_SERIES", "ANIME_ROLE", "ANIME_ERA"]}
]}
```
