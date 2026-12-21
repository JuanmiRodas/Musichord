# Vínculo entre BitChord (móvil) y BitChord Library (Mac)

Contrato entre las dos apps, para que el móvil sepa siempre qué archivo es qué canción
aunque el Mac renombre, mueva o rehaga la biblioteca. **Las dos sesiones de Claude leen
este archivo**: cada una apunta aquí lo que cambia de su lado (sección «Estado»), y la
otra lo lee con `git pull`. No hay otro canal entre sesiones: el repo es el canal.

## El problema

El móvil guarda casi todo por la dirección del archivo (`webdav:https://…/Música/…/x.mp3`):
me gusta, listas, escuchas, letras elegidas, desfases, vídeos alineados, ediciones de
metadatos, fuentes elegidas… (unos 35 almacenes). Si el Mac cambia el nombre o la carpeta,
o copia la canción a `Biblioteca/` desde la biblioteca antigua, todo eso deja de
encontrarse.

## La solución: tres capas, de la más segura a la más dudosa

### 1. El Mac dice qué es qué (exacto)

El Mac ya escribe `Biblioteca/.bitchord-library/built.json` (archivo de la biblioteca →
archivo de origen) y lo actualiza al renombrar. **Versión 2** que necesita el móvil
(escrita de golpe: `.tmp` y renombrar, como ahora):

```jsonc
{
  "version": 2,
  "updated": 1763800000000,
  "files": {
    "Yuki Kajiura (梶浦由記)/2026 - Kanata (彼方)/01 - Kanata.mp3": {
      "id": "b3f1c0e2-…",                 // estable para siempre (UUID); también en la etiqueta TXXX:BITCHORD_ID del MP3
      "source": "/Users/…/pCloud Drive/Música/FictionJunction/Kanata.flac",
      "copies": ["/Users/…/pCloud Drive/Música/…/Kanata.mp3", "…"],   // todas las copias que se juntaron en esta
      "seconds": 329.4,
      "title": "Kanata", "artist": "FictionJunction", "album": "Kanata"
    }
  },
  "moves": [                              // los últimos 5000 cambios de nombre/carpeta dentro de la biblioteca
    { "id": "b3f1c0e2-…", "from": "…/Kanata.mp3", "to": "…/01 - Kanata.mp3", "at": 1763799000000 }
  ],
  "removed": [                            // quitados de la biblioteca (karaoke, duplicado), con el que queda en su lugar si hay
    { "id": "…", "path": "…", "keptAs": "b3f1c0e2-…", "at": 1763799000000 }
  ]
}
```

- Rutas de la biblioteca relativas a `Biblioteca/`; las de origen absolutas del Mac. El
  móvil traduce `~/pCloud Drive/X` ⇄ WebDAV `/X` (mismo árbol).
- `id` nace la primera vez que el Mac crea el archivo y no cambia al renombrar ni al
  rehacer el MP3 (se copia del archivo viejo al nuevo, en la etiqueta y aquí).
- Cada archivo que el Mac escribe lleva `TXXX:BITCHORD_ID=<id>`, así el vínculo sobrevive
  aunque `built.json` se pierda.

### 2. El móvil aplica el vínculo

- Lee `built.json` (pocos KB) al abrir la app y cada 30 min con Wi‑Fi, solo si cambió
  (fecha/tamaño WebDAV).
- Tabla `links.json` en el móvil (copiada a pCloud): dirección antigua → `id` → dirección
  actual. Cada `source` y cada `copies` apunta al archivo nuevo de la biblioteca: lo que
  tenías en la biblioteca antigua (me gusta, listas, letras, vídeos…) pasa a la copia limpia,
  y las copias antiguas se esconden como duplicados.
- Un solo resolvedor (`LibraryLinks.current(id)`) al que preguntan todos los almacenes, más
  una migración que reescribe sus claves (con registro para deshacer). Nada se borra.

### 3. Sin manifiesto: el móvil empareja solo (dudoso → to-do)

Para archivos que desaparecen y aparecen sin que el Mac lo diga (otra herramienta, el Finder):

- **Seguro:** mismo título y artista (en cualquier alfabeto), mismo álbum y misma duración
  (±1 s) → vínculo automático.
- **Probable:** misma canción según SongDNA (mismo ISRC o misma grabación) pero en otro
  álbum, un sencillo o un recopilatorio → vínculo automático solo si la duración coincide
  ±1 s; si no, es otra versión y no se vincula.
- **Dudoso:** propuesta en la to-do («¿es el mismo archivo?»), confirmada de noche con la
  huella de AudioCheck si hace falta.

## Qué le toca a cada app

- **Mac (BitChord Library):** `built.json` v2 (`id`, `copies`, `moves`, `removed`) y la
  etiqueta `TXXX:BITCHORD_ID`. Nada más: sin red, sin hablar con el móvil.
- **Móvil (BitChord):** leer `built.json`, `links.json`, resolvedor y migración, emparejar
  sin manifiesto, to-do de dudosos.

## Estado

- 2026-11-22 · móvil: propuesto este contrato; el móvil aún no lo lee.
- 2026-11-22 · Mac: `built.json` v1 (archivo → origen) existe; falta la v2.
- 2026-11-22 · Mac (BitChord Library 1.0.20): `built.json` **v2** escrito tal como dice este contrato (`id`, `source`, `copies`, `seconds`, `title`, `artist`, `album`; `moves` y `removed`, 5000 como máximo; `keptAs` cuando se quita una segunda copia). Lee también la v1. Cada MP3 que el Mac escribe lleva `TXXX:BITCHORD_ID`; al mover o reescribir un archivo se conserva su `id`. Ojo: la biblioteca en pCloud ahora se maneja con la API de pCloud (no con pCloud Drive), y `built.json` se sube con ella al final de cada fase y cada 100–200 archivos. Las rutas de `source`/`copies` son las del Mac (`/Users/juanmi/Desktop/Música/…`, `/Users/juanmi/Music/Música(1)/…`, `/Users/juanmi/Downloads/Discografías/…`, `/Users/juanmi/pCloud Drive/OnlineOnly/Yuki Kajiura/…`); solo la última está en pCloud. La biblioteca antigua del móvil (`pCloud Backup/MacBookAirdeJuanmi/Music/Música`) **no es una fuente** del Mac: sus canciones solo se pueden vincular por la capa 3 (título/artista/álbum/duración) o con la to-do.

### 2026-12-08 · móvil (sin publicar aún) · catálogo v3: páginas de serie, piloto Pokémon

Integrado en el código del móvil (pendiente de compilar en CI y de probar en el teléfono):

- **Sincronización** (`CatalogStore`): `manifest.json` al abrir la app y cada 30 min con Wi‑Fi; solo se
  vuelve a bajar lo que el móvil ya tenía y cambió de `sha1`, más `anime-index.json` y `games-index.json`.
  `page.json` y cada sección se bajan al abrirlas; sin conexión se usa la última copia.
- **Búsqueda** (`CatalogSearch`): `key` y `loose` como en §7, en `names/<xx>.json` (exacta y por prefijo) y
  por subcadena en los `names` de los índices. La serie sale arriba como un perfil (nombre, japonés, años,
  temporadas); `also` trae también la otra ficha. Probado contra el catálogo real: «pokemon», «Pokémon»,
  «pocket monsters», «Pocketto monsuta», «ポケモン» y «ポケットモンスター» dan `anime/pokemon`.
- **Página** (`SeriesV3` + `DetailScreen`): cabecera de artista (póster; vídeo de `hero.localVideos`
  silenciado, solo con Wi‑Fi, desde un segundo al azar), nombres jp/romaji/en y años, enlace a
  `related` (Pokémon ⇄ `games/pokemon-games`), fichas por temporada + «Todas» y una pestaña por sección
  con su `count`, en el orden de `sections`. Las `parts` se leen en orden y se juntan; una parte ilegible
  se salta y una sección sin ninguna se oculta. Openings/endings con `OPn`/`EDn` por temporada.
  Discografía y bandas sonoras como tarjetas; un álbum abre `albums/<id>.json` y sus `parts`
  (`ytm_only` abre el álbum de YouTube Music). Doblajes con un encabezado por idioma. Vídeos: la galería
  con sus grupos (`animethemes-<show>` como «AnimeThemes · temporada»); al tocar uno suena su canción
  (`rec`) con ese vídeo.
- **Reproducción**: `play: "library"` siempre desde el archivo; `play: "ytm"` solo sin copia en la
  biblioteca; sin ninguno, la fila sale atenuada. Unión con lo que ya tiene el móvil: por `BITCHORD_ID`
  (ahora se lee de `TXXX:BITCHORD_ID` y `----:com.apple.iTunes:BITCHORD_ID` y se guarda con las
  etiquetas), luego por `library.path` (NFC, sin mayúsculas) contra la lista de la biblioteca y contra los
  me gusta, y por último la dirección del archivo.
- **Modo vídeo**: `song.videos[]` tal cual y en ese orden, sin buscar nada. Si AnimeThemes responde 403,
  aviso una vez y pasa al siguiente vídeo sin reintentar; con 503/429 descansa 20 min como antes.
- **«Cambiar versión»** en el menú del reproductor: las `versions` de ese opening/ending.
- **Me gusta tras los renombrados**: al abrir una sección, los me gusta de archivos de la serie que ya
  no están donde dice el catálogo se comprueban en pCloud; si el archivo antiguo da 404, el me gusta
  pasa a la misma canción (mismo título, artista y duración ±3 s), primero en la misma carpeta.
- **Botón de serie en el reproductor** (arriba a la derecha): sale cuando la canción es de una serie y
  abre su página justo en esa canción (su pestaña, su temporada y su fila). Solo con el catálogo (§7):
  el `BITCHORD_ID` del archivo en `recs/<x>.json`; sin la etiqueta leída, `sha1` de la ruta en
  `paths/<x>.json` → id → `recs`; canciones de YouTube Music en `videos/<x>.json`; y `folders.json` como
  último recurso. Los `00 - <Serie> Bitchord Mapping.json` no se leen.

Falta:

- Compilar (no hay JDK ni SDK de Android en el Mac de esta sesión) y probar en el teléfono los seis
  puntos de la prueba (búsqueda, OP1–OP5 de 1997 y 37 en «Todas», OP1 desde la biblioteca y su vídeo,
  doblajes y vídeos, me gusta/escuchas, sin conexión).
- `videos/<x>.json`: enlazar una canción de YouTube Music con su copia de la biblioteca y su serie.
- Búsqueda de canciones por las entradas `type: "song"` del índice de nombres.
- Escribir `overrides.json` (§8) con las correcciones del usuario.
- Las **escuchas** guardadas con la ruta antigua no se migran. **Para el Mac:** un
  `catalog/moves.json` (`{ "ruta antigua": "ruta nueva" }`, relativas a `/Biblioteca/`) haría exacta la
  migración de me gusta, escuchas y listas; ahora los me gusta se mueven por parecido.
- Lo que se sabe de cada canción del catálogo (vídeos, versiones) vive en memoria: tras reiniciar la
  app, hay que abrir la página otra vez para que el modo vídeo use `videos[]`.
- No comprobado: que el aviso por un archivo de pCloud que no responde no pase solo a YouTube Music.

### 1.0.28 (Mac) · `releases`, formatos y recopilatorios

- **`files[ruta].releases`** (nuevo): todos los álbumes en los que está esa grabación, para
  que el móvil la muestre dentro de cada uno con su portada:
  `[{ "album": "HOLD ME", "artist": "ZARD", "year": "1992", "track": 3, "disc": 1, "cover": "1a2b3c4d5e6f7a8b.jpg" }, …]`.
  `cover` es un archivo de `Biblioteca/.bitchord-library/covers/` (o `null` si aún no se tiene).
  El primero es aquel en el que está guardado el archivo cuando se guardó en un recopilatorio.
- **Menos álbumes** (Ajustes, activado por defecto): cada canción se guarda una sola vez, en el
  best-of o recopilatorio más grande en el que sale (lista de canciones de MusicBrainz), con
  el nombre, número y año de ese recopilatorio en sus etiquetas. Su álbum original sigue en
  `releases`. El móvil debería:
  1. En la página del artista, listar como discografía **todos** los álbumes de `releases`
     (originales y recopilatorios), unidos con los de YouTube Music por título normalizado.
  2. Al abrir un álbum, mostrar las canciones cuyo `releases` lo incluye, ordenadas por
     `disc`/`track` de ese álbum, con la portada de ese álbum; las que falten, de YouTube Music.
  3. Al reproducir desde ese álbum, usar su portada; en aleatorio, una portada al azar entre
     las de `releases` de la canción.
- **Formatos** (1.0.29): el objetivo es **AAC 320 (`.m4a`)**. Los MP3 320 se quedan como
  están; los AAC se guardan tal cual (los de menos de ~290 kbps van a la to-do con poca
  prioridad); lo sin pérdida (FLAC) se convierte a AAC 320 y sustituye al MP3 320 que hubiera;
  los Opus (`.webm`) no se guardan como tales: se convierten a AAC 320 y van a la to-do. Así
  que en la biblioteca solo hay `.mp3` y `.m4a`. Los `.m4a` llevan el id como etiqueta libre
  `BITCHORD_ID` (átomo `----`); en todo caso el id está en `built.json`.
- **Fuera de la biblioteca**: las pistas instrumentales de las bandas sonoras de las series
  (Sailor Moon, Pokémon…) ya no están en `Biblioteca`; se apartan a
  `pCloud Drive/Bandas sonoras instrumentales/<serie>/…` (en `built.json` figuran en
  `removed`), pendientes de decidir.
- **«Otros artistas»** se divide por tipo: `Otros artistas/<JPOP|Español|Inglés|Francés|80s en España|Clásica y bandas sonoras>/<Artista>/…`.
- **Nueva fuente**: `pCloud Drive/Music/BitChord` (las descargas del móvil). Sus archivos son
  `source`/`copies` en `built.json` como los demás.

### 1.0.31 (Mac) · `wanted-320.json`, sobrantes, .hack, remixes

- **`Biblioteca/.bitchord-library/wanted-320.json`** (nuevo, al final de cada construcción):
  `{ "updated": …, "songs": [{ "file": "Amaral/…/01 - ….m4a", "id": "…", "title": "…", "artist": "…",
  "album": "…", "year": "2019", "seconds": 241.3, "have": "aac 256" }, …] }` — canciones que
  estarían mejor a 320 (AAC < 290 kbps, MP3 < 320, falsos 320, Opus). **El móvil** debería
  descargarlas en 320 con su búsqueda estricta de siempre a `pCloud Drive/Music/BitChord`
  (como cualquier descarga); la siguiente construcción del Mac las cambia sola (mismo `id`).
- **Sobrantes**: lo que hay en la biblioteca y no hizo la app se mueve a
  `pCloud Drive/Sobrantes de la Biblioteca`, que es una fuente más: la siguiente construcción
  coloca cada canción donde toca; las que ya estaban se quedan allí para borrarlas.
- **Hack**: la saga .hack (anime y juegos) es una colección («Hack»), con sus bandas sonoras.
- **Remixes**: los álbumes de remixes, trance, orquesta u orgel de un artista van en
  `<Artista>/Remixes/…`, como `Directos`.
- **1.0.32**: «L'Arc~en~Ciel» sin el nombre japonés detrás. Comprobación con Spotify (catálogo de
  Japón y luego de España) si se ponen Client ID/secret en Ajustes: año que falte, portada
  propuesta y, en el informe, los álbumes que Spotify no tiene, con otro año o con menos canciones.
- **1.0.33**: claves de AcoustID, Discogs, Last.fm y fanart.tv en Ajustes (se guardan solo en el
  Mac). `built.json` gana **`artists`**: `{ "Utada Hikaru (宇多田ヒカル)": { "thumb": url, "logo": url,
  "background": url } }` (fanart.tv), para la página de artista del móvil. AcoustID reconoce por
  el sonido las canciones sin nombre útil; Last.fm decide el tipo en «Otros artistas»; Discogs
  añade recopilatorios que MusicBrainz no tiene.

## 1.0.36 — limpieza tras la auditoría

- Duplicados: el seguro que impedía cualquier borrado con más de 50 sobrantes ahora solo actúa si el plan es menor que el 70 % de la biblioteca (fuentes sin leer).
- `Words.fix`: UTF-8 leído como Latin-1 («CatatÃ³nica» → «Catatónica»); para Big5/GBK/Shift-JIS se elige la decodificación más plausible.
- Cuarentena: copia local en `Store.dir/quarantine.json` y regla fija para «Música de los vídeos OPS» y los nombres «a1 jap …».
- Basura de YouTube fuera de títulos y álbumes; AcoustID también para vídeos, canciones sueltas y sin álbum (15 min por pasada).
- Series: `Openings/`, `Endings/` (subcarpeta por serie si hay varias), `Personajes/`, `Canciones en español/`, `Otras/`; se conservan todas las versiones, solo se quitan copias idénticas.
- NANA: las canciones acreditadas a los personajes (inspi' NANA/REIRA, NANA starring MIKA NAKASHIMA) van a la carpeta NANA; el resto, a la artista.
- Artistas unificados a mano (`SAME_PEOPLE`) y nunca unidos (`OTHER_PEOPLE`: Miho Morikawa ≠ 福原美穂, Hitomi ≠ Hitomi Kuroishi).
- Un álbum con dos nombres (japonés / romaji) se une al latino; la misma pista dos veces en el mismo álbum → la mejor copia.

### 2026-12-09 · móvil · `song-links.json`: una referencia por grabación (Me gusta ↔ Biblioteca ↔ descargas)

El móvil no lista `Biblioteca` (y `built.json` no está en pCloud), así que los Me gusta, las descargas y la
biblioteca nueva no se reconocían como la misma canción. Ahora hay un archivo propio:
`Biblioteca/.bitchord-library/song-links.json` (escrito desde el Mac a partir de las etiquetas de toda la
biblioteca, los alias de Finder, la lista de Me gusta exportada y la copia de `source_map.json`/`bitchord_local_likes`):

```jsonc
{ "version": 1, "updated": 1796776000000, "songs": [ {
  "id": "778eac47-…",            // BITCHORD_ID del archivo (o "bc-<uuid5 de la ruta>" si aún no tiene)
  "f": "Carly Rae Jepsen/2026 - Day and Night (Continued)/20 - Diver - Carly Rae Jepsen - Day and Night - 2026.m4a",
  "s": 186.9, "k": 330, "t": "Diver", "a": "Carly Rae Jepsen", "l": "Day and Night",
  "also": ["…/otro álbum/….alias"],        // otros sitios de Biblioteca con la misma grabación
  "y": ["Cx_OhfuuHnM"],                      // canciones de YouTube Music que son esta grabación
  "o": ["webdav:https://…/Music/BitChord/…/20. Diver - … .m4a", "src:…::bq9lf0j6"]  // ids antiguos del móvil
} ] }
```

En el móvil (`data/library/LibraryLinks.kt`):
- Se lee al abrir y cada 30 min con Wi‑Fi (6 h con datos); copia en `files/library_links.json`.
- Todos los ids de una grabación (archivo, alias, ids antiguos, otros ids de YouTube) se enlazan al Me gusta
  (`LocalLikes.aliasAll`): un corazón en cualquiera es el mismo corazón, y la descarga de uno sirve para todos.
- `SourceMap.entry/lookup` dan el archivo de Biblioteca antes que cualquier emparejado antiguo; `fileSong` lo
  construye sin listar la biblioteca. Los Me gusta guardados solo en el móvil de un archivo antiguo pasan al archivo nuevo.
- Descargas: la primera vez que suena una canción descargada desde otra copia, se vuelve a descargar desde el
  archivo de Biblioteca (con su nombre y carpetas) y la antigua se borra cuando termina (`DownloadUpgrader`).
- Las páginas de álbum/lista enlazan sus canciones con el Me gusta de la misma grabación en otro lanzamiento
  (p. ej. «Day and Night» ⇄ «Day and Night (Continued)»), como ya hacía la búsqueda.

**Para el Mac:** si `built.json` v2 llega a pCloud, puede escribir también este archivo (o el móvil leer ambos).
Las entradas `bc-…` son archivos sin `BITCHORD_ID`: al ponérselo, conviene usar ese mismo valor.

### 2026-12-15 · móvil · `likes-import.json`: Me gusta revisados en el Mac (Spotify y otros)

El revisor de Me gusta del Mac deja en `Biblioteca/.bitchord-library/likes-import.json` las canciones que deben estar
en Me gusta (por ejemplo, los Me gusta de Spotify ya emparejados con la biblioteca o con YouTube Music):

```jsonc
{ "version": 1, "updated": 1797000000000, "likes": [ {
  "key": "spotify:track:4uLU6hMCjMI75M1A2tKUQC", // id estable del Me gusta (se aplica una sola vez)
  "f": "Carly Rae Jepsen/2026 - Day and Night/20 - Diver - … .m4a", // archivo de Biblioteca, si lo hay
  "id": "778eac47-…",          // BITCHORD_ID, opcional
  "y": "Cx_OhfuuHnM",          // canción de YouTube Music, si la hay
  "t": "Diver", "a": "Carly Rae Jepsen", "l": "Day and Night", "s": 186.9, "from": "spotify"
} ] }
```

En el móvil (`data/library/LikesImport.kt`), con Wi‑Fi, cada 30 min y solo si pCloud cambió el archivo (tamaño o fecha):
- Con `y` (o un id de YouTube de esa grabación en `song-links.json`): Me gusta en YouTube Music, de uno en uno y con
  4 s entre cada uno; el archivo de Biblioteca queda unido a esa canción.
- Sin canción de YouTube pero con archivo: Me gusta local de BitChord en el archivo.
- Lo que quitaste de Me gusta en la app no se vuelve a añadir. Cada `key` se aplica una vez; para repetir una, cambia su `key`.
- `key` que empieza por `reviewer:sustituir:` (el revisor decidió **sustituir** la versión de YouTube Music `y` —una
  versión, un TV size…— por el archivo `f`): el Me gusta pasa al archivo. Si el archivo tiene su propia canción de
  YouTube Music en `song-links.json`, se da Me gusta a esa y se une el archivo; si no, Me gusta local en el archivo.
  Después se quita el Me gusta de `y` en YouTube Music y se anota `unlike` en BitChord Likes. Si `y` ya es la canción
  de YouTube del propio archivo, no se mueve nada. Si no hay `y` (el revisor la nombró solo por título y artista:
  la clave es `reviewer:sustituir:` + título y artista en minúsculas, solo letras y números), la app busca esa canción
  en su Me gusta de YouTube Music: las mismas letras que la clave, o el mismo título a ±4 s de `s`.
- `key` que empieza por `reviewer:quitar:` + título y artista (como en «sustituir»), con `t`, `a`, `s` y, si se
  sabe, `y`: el revisor decidió **quitar** ese Me gusta sin poner otro. La app le quita el Me gusta en YouTube
  Music, lo marca como quitado (no vuelve) y anota `unlike` en BitChord Likes; si era un Me gusta local con ese
  título y artista, también lo quita. No lleva `f`.
- Después de cada pasada la app escribe en el log `likes check: N of M reviewer likes in place`, con los archivos
  que no tienen Me gusta y las versiones anteriores que siguen con Me gusta.

### 2026-12-15 · Mac (BitChord Audio for Mac) · BitChord Likes y registro del vigilante

**BitChord Likes** es la lista maestra de Me gusta: más amplia que la de YouTube Music y funciona sin ella.
Vive en `Biblioteca/.bitchord-library/likes/`, un archivo por dispositivo (solo se añaden líneas, nadie
sobrescribe a nadie):

```jsonc
// likes/<dispositivo>.jsonl   (mac-<equipo>.jsonl, phone-<modelo>.jsonl…)
{"at": 1797360000000, "op": "like", "key": "832f457e-…", "f": "Pokémon/…/04 - ….m4a", "y": "lCNE7wS0Akw",
 "t": "Challenger!!", "a": "Rica Matsumoto (松本梨香)", "l": "…", "s": 230.2, "via": "mac"}
{"at": 1797360500000, "op": "unlike", "key": "y:Cx_OhfuuHnM", "via": "phone"}
// likes/likes.json: la lista unida (la reescribe el Mac); para leer, no para escribir
```

- `key`: el `id` de `song-links.json` si es un archivo de Biblioteca; si no, `y:<videoId>`; si no, `k:<título|artista>`.
  Las claves de una misma grabación se unen con `song-links.json` (`f`, `also`, `y`).
- Manda la última operación (`at`) de cada canción, venga del dispositivo que venga. `via`: mac, phone, ytm, import.
- YouTube Music (el Mac, cada 30 min con la sesión iniciada): lo que tiene Me gusta allí y no está aquí entra con
  `via: "ytm"`; lo que se quitó allí después de verlo se quita aquí; lo que se quitó aquí se quita allí; lo que tiene
  Me gusta aquí con `y` y nunca se vio allí se marca allí (uno cada 4 s, como mucho 150 por pasada).
- **Móvil** (`data/library/BitChordLikes.kt`): cada Me gusta o «ya no me gusta» (de YouTube Music o de un archivo de
  Biblioteca) se añade a `likes/phone-<modelo>.jsonl` al minuto, o cada 30 min con Wi‑Fi. Lee los `*.jsonl` de los otros
  dispositivos (solo si cambió su tamaño o fecha) y aplica como Me gusta local las canciones que solo son archivos
  (sin `y`); las de YouTube Music llegan por Liked Music, porque el Mac las marca allí.

**Registro del vigilante** (`changes/YYYY-MM.jsonl`): una línea por cambio que el Mac ve en Biblioteca
(`add`, `remove`, `move` con `from`/`to`, `modify`, `folder-move`, `mapped` con `touched`, `note`, `held`).
Tras cada tanda, el vigilante actualiza solo: `song-links.json` (`f`, `also`, dirección WebDAV antigua en `o`,
canciones nuevas, `gone: true` en las borradas, que se conservan), `catalog/moves/`, `catalog/paths/`, todas las
fichas del catálogo que nombran la ruta o la carpeta antigua, `catalog/folders.json`, `manifest.json` y los
`00 - Lista completa.m3u` / `00 - Dónde está cada canción.txt` de las carpetas afectadas. Copia de cada archivo antes
de escribirlo en `claude-changes/watcher/<fecha>/`. A las canciones nuevas sin `BITCHORD_ID` se lo pone BitChord
Library (orden `tags` en su buzón), con el mismo valor que les dio `song-links.json`.

### 2026-12-16 · Mac · `song-links.json`: todos los lanzamientos de YouTube Music de cada grabación

El Mac (BitChord Audio for Mac, `biblioteca/discography.ts`) lee de noche (01:00–07:00, una petición cada 4 s, los
artistas con más Me gusta primero; cada artista otra vez a los 30 días) los álbumes y singles de cada artista en
YouTube Music y añade a `y` de cada grabación los ids de todos los lanzamientos donde sale: recopilatorios, best-ofs,
reediciones. Solo cuando la pista es claramente esa grabación: mismo artista principal, mismo título (romaji o
japonés), misma versión (live, remix, cover, instrumental…) y duración a ±4 s; si podría ser dos grabaciones, no se
añade. Así una canción reproducida desde un recopilatorio (p. ej. «ZARD Best Request ~35th Anniversary~») se reconoce
como tu archivo. Copia de `song-links.json` antes del primer cambio de cada día en
`claude-changes/discography/<fecha>/`; cada artista deja una línea en `changes/<mes>.jsonl`.

### 2026-12-16 · Mac · `releases/`: en qué álbumes y recopilatorios está cada canción

El mismo trabajo nocturno escribe, para cada grabación de Biblioteca **y** de los Me gusta (también las que no son
archivo), todos los lanzamientos de YouTube Music donde sale. No se carga al abrir la app: el reproductor lo consulta
al reproducir una canción, leyendo solo dos trozos pequeños.

```
.bitchord-library/releases/
  videos/<1.er carácter del videoId en minúscula; no alfanumérico → _>.json
      { "<videoId>": "<clave de grabación>" }
  recordings/<1.er carácter hex de sha1(clave)>.json
      { "<clave>": { "t": título, "a": artista, "f"?: ruta en Biblioteca, "series"?: "anime/<id>"|"games/<id>",
                     "seriesRoles"?: [ { "series": "anime/<id>", "section": "openings|endings|movies|characters", "slot"?: "OP1" } ],
                     "y": [todos sus videoIds],
                     "releases": [ { "id": "MPREb_…", "title", "type": "single|ep|album|compilation",
                                     "year": 1993|null, "thumbnail": url|null, "y": videoId en ese lanzamiento,
                                     "n": nº de pista } ] } }   // releases ordenados por año
```

La clave es el `id` de `song-links.json` si la grabación es un archivo de Biblioteca; si no, la clave de BitChord
Likes. Al reproducir el videoId X: `videos/<x>.json[X]` → clave → `recordings/<sha1>.json[clave]`: `f` dice qué
archivo propio sonar y `releases` en qué álbumes, singles y recopilatorios está (con su portada). Los archivos se
fusionan en cada pasada (no se pierde lo de otros artistas) y se escriben de forma atómica.

### 2026-12-16 · Móvil · song-links y `releases/` bajo demanda

- `song-links.json` ya no se lee entero al abrir la app: cuando pCloud tiene una copia nueva se descarga y se
  escribe, registro a registro, en `song_links.db` (una fila por grabación y una fila indexada por cada id).
  Cada canción se busca cuando se pide (al sonar, al mostrar su corazón o su descarga).
- `releases/`: al sonar una canción se piden solo `videos/<x>.json` y `recordings/<h>.json` (si pCloud tiene una
  versión nueva; las carpetas se listan como mucho cada 15 min) y se guardan en `song_releases.db`. `f` decide el
  archivo propio cuando song-links no conoce ese videoId, y `y` da el corazón de otra publicación en Me gusta.

### 2026-12-16 · Mac · `releases/albums/`: cada carpeta enlazada a su álbum de YouTube Music, y la auditoría

Para cada artista con **5 o más Me gusta**, el Mac (`biblioteca/albums.ts`) junta sus carpetas de Biblioteca y sus
lanzamientos de YouTube Music en una sola lista de álbumes. Una carpeta se enlaza al lanzamiento que es: la mayoría de
sus canciones están en la lista de pistas del lanzamiento y además coincide el nombre, o casi todas están y coincide el
número de pistas. Así, un álbum que está a la vez en pCloud y en YouTube Music es un solo álbum. Las canciones de un
artista se buscan en las carpetas con su nombre (aunque el archivo lleve el nombre de un miembro) y en cualquier
archivo etiquetado con él (también en carpetas de series).

```
.bitchord-library/releases/
  albums/<2 hex de sha1(id del álbum)>.json
      { "<id>": { "id": "MPREb_…" | "dir:<carpeta>", "artist", "title", "type": "album|single|ep|compilation",
                  "year", "thumbnail": url|null, "folders": [carpetas de Biblioteca que son este álbum],
                  "tracks": [ { "d": disco, "n": pista, "t": título, "y": videoId|null, "s": segundos|null,
                                "f": tu archivo (la mejor copia)|null } ] } }
  folders/<2 hex de sha1(carpeta)>.json     { "<carpeta>": "<id del álbum>" }
  artists/<1 hex de sha1(clave del artista)>.json  { "<clave>": { "name", "albums": [ids, por año] } }
  audit.json   { "updated", "issues": [ { "kind": "duplicate-song|stray|duplicate-folder", "artist", "folder",
                                          "keep"?, "files": [...], "belongsTo"?, "note" } ] }
```

- Si el álbum está en YouTube Music (`MPREb_…`), sus pistas, orden y portada son las de YouTube Music; `f` dice qué
  pistas tienes como archivo (las demás se reproducen desde YouTube Music). Un álbum solo de pCloud usa `dir:<carpeta>`,
  con una copia por canción, en orden de disco y pista.
- La clave del artista es `mainArtist` (minúsculas, sin puntuación, primer crédito).
- Al abrir un álbum: `folders/<sha1(carpeta)>` → id → `albums/<sha1(id)>`. No se lee nada al arrancar.
- `progress.md`: una línea por artista mapeado (fecha, álbumes, problemas), para saber hasta dónde llegó.
- `audit.json` solo informa; no se mueve ni se borra nada. Se rehace por artista en cada pasada nocturna o con
  «Check albums now» en la página Watcher.
- Álbumes (móvil): al abrir un álbum de la biblioteca se piden `folders/<sha1(carpeta)>` y `albums/<sha1(id)>` de la
  carpeta donde están la mayoría de sus canciones (guardados en `song_releases.db`). Si existe, la página es ese
  álbum: las pistas, el orden y la portada del Mac (de YouTube Music si es `MPREb_`), con tu archivo `f` en su sitio y
  la pista de YouTube Music donde no lo tienes. Si no, la página se hace como antes.


### 2026-12-21 · Móvil → Mac · BitChord Likes: lo que se quitó no vuelve

Cambios en el móvil (la versión siguiente a 1.9.474):

- **Quitar un Me gusta es definitivo en el móvil.** Ya no hay ventana de 30 minutos: aunque YouTube Music siga
  listando la canción, el móvil no la da por recuperada, y se la vuelve a quitar allí (una vez por arranque,
  cada 4 s). Solo vuelve si se le da Me gusta en la app o si una línea `like` de otro dispositivo en
  `likes/*.jsonl` tiene un `at` **posterior** al momento en que se quitó.
- **Cada línea del móvil lleva `ids`**: todos los ids de esa grabación según `song-links.json` (archivo, otros
  sitios en Biblioteca, sus canciones de YouTube Music, ids antiguos). `key`, `y` y `f` siguen como antes.
- **Envío inmediato, con cualquier conexión:** unos segundos después del cambio, solo las líneas nuevas, añadidas
  al final de `likes/phone-<modelo>.jsonl` con la API de pCloud (`file_open` con `O_APPEND`). Si eso falla,
  con Wi‑Fi se reescribe el archivo entero, como antes.
- **`likes-import.json`:** una entrada solo puede volver a dar Me gusta a algo que quitaste si trae su propia
  fecha `at` (ms, cuándo lo decidió el revisor) y es posterior a cuando se quitó. Sin `at`, nunca. `updated`
  no cuenta, porque el Mac reescribe el archivo entero por cualquier cambio.

**Regla para el Mac (pendiente de aplicar allí):**

1. Al arrancar, y antes de cada pasada con YouTube Music, leer **todos** los `likes/*.jsonl` (los del móvil
   incluidos) y quedarse, para cada grabación, con la operación de `at` más reciente. La grabación se reconoce
   por cualquiera de sus ids: `key`, `y`, `f` o cualquiera de `ids`.
2. Si la última operación es `unlike`, **no** volver a marcarla en YouTube Music ni en `likes-import.json`, aunque
   el Mac la tuviera con Me gusta antes o la viera en YouTube Music antes de apagarse.
3. Un Me gusta que el Mac vea nuevo en YouTube Music (`via: "ytm"`) solo se anota si es posterior al último
   `unlike` de esa grabación. Si no lo es, se quita en YouTube Music. (El móvil nunca deshace un `unlike` por una
   línea `via: "ytm"`: solo por `like` hechos a mano en el Mac, en la revisión o en otro dispositivo.)
4. En `likes-import.json`, añadir `at` a cada entrada con la fecha de la decisión del revisor.

El Mac puede estar apagado días: al encenderse, primero aplica lo que hizo el móvil (punto 1) y solo después
sincroniza con YouTube Music.
