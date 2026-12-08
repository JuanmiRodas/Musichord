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
  abre su página. Primero se busca en el mapeo de la serie (`<Serie>/00 - <Serie> Bitchord Mapping.json`:
  `ytm_video_id`, `bitchord_id` y `path`); el móvil lo baja solo cuando cambia su tamaño o fecha, lo lee
  por partes y guarda un índice pequeño. Si el mapeo no tiene la canción: la página donde se leyó,
  `videos/<letra>.json` o la carpeta de Biblioteca de la serie (la de su `cover` en `anime-index.json`).
  **Mac:** el móvil sigue leyendo este mapeo; no lo borréis sin que el catálogo lleve lo mismo.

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
