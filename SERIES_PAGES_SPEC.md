# Páginas de series y videojuegos por secciones (`SERIES_PAGES_SPEC.md`, catálogo v3)

Especificación para **BitChord (Android)**. Amplía [`CATALOG_SPEC.md`](CATALOG_SPEC.md) (v2) para que cada
serie de anime y cada videojuego tenga una página que funcione como el perfil de un artista: lo que
hay en la biblioteca de pCloud y lo que hay en YouTube Music, juntos, en orden y **sin duplicados**.
La diferencia con la v2 es que la página ya no es un único JSON: son varios archivos pequeños que la
app carga poco a poco.

Estado: **diseño**. El primer contenido real será Pokémon (`anime/pokemon/` y `games/pokemon-games/`),
que sirve de piloto para probar la app. Las demás series se escriben con este mismo formato después.

---

## 1. Dónde está y quién lo escribe

Todo vive en `Biblioteca/.bitchord-library/catalog/` (WebDAV: `/Biblioteca/.bitchord-library/catalog/`).

- Ahora lo escribe Claude desde el Mac. En el futuro lo mantendrá BitChord Library (Mac) cuando se
  añadan canciones a la biblioteca.
- Cada archivo se escribe de golpe (`.tmp` y renombrar). Nadie lo edita a mano.
- Los archivos `00 - <Serie> Bitchord Mapping.json` de cada carpeta de serie desaparecen: su contenido
  pasa a estos archivos (copia de seguridad en `pCloud Drive/Backups/`).
- Nunca se copian `keys.json`, `pcloud.json`, `spotify.json` ni `remote.json`.

```text
catalog/
├── manifest.json                 # versión, fecha y lista de TODOS los archivos con sha1 y tamaño (§2)
├── anime-index.json              # lista ligera de series (tarjetas de explorar y búsqueda)
├── games-index.json              # lista ligera de videojuegos
├── names/<xx>.json               # índice de nombres partido por los 2 primeros caracteres de la clave (§7)
├── recs/<x>.json                 # BITCHORD_ID → serie, dónde sale y su `song` (§7), partido por el 1.er carácter del id
├── moves/<x>.json                # ruta antigua → ruta actual de cada archivo renombrado o movido (relativas a Biblioteca, NFC), partido por el 1.er carácter hex del sha1 de la ruta antigua; si la actual está en `.bitchord-library/claude-changes/removed/`, el archivo salió de la biblioteca
├── songs/<x>.json                # grabación (`s:…`) → todos sus lanzamientos y el original (§7.1), partido por el 1.er carácter hex del id
├── paths/<x>.json                # ruta en Biblioteca → BITCHORD_ID (§7), partido por el 1.er carácter hex del sha1 de la ruta
├── folders.json                  # carpeta de Biblioteca → serie (respaldo)
├── videos/<x>.json               # videoId de YouTube → serie y canción, partido por el 1.er carácter del id en minúscula (`A…` y `a…` van juntos en `a.json`: pCloud y macOS no distinguen mayúsculas)
├── anime/<id>/
│   ├── page.json                 # cabecera: nombres, hero, temporadas, lista de secciones (≤ 30 KB)
│   ├── openings/<show>.json      # una parte por temporada (las lista page.json en `parts`, §2.4)
│   ├── endings/<show>.json
│   ├── movies.json               # temas de películas
│   ├── inserts.json              # insert songs (o inserts/N.json)
│   ├── characters/N.json         # character songs, en partes
│   ├── dubs/<idioma>/N.json      # versiones dobladas (es-ES, es-419, en, ca…), en partes
│   ├── soundtracks.json          # tarjetas de bandas sonoras de la serie (sin películas)
│   ├── movie-soundtracks.json    # bandas sonoras de películas
│   ├── singles.json              # tarjetas de singles
│   ├── recopilatories.json       # tarjetas de recopilatorios
│   ├── albums.json               # tarjetas de álbumes
│   ├── all.json                  # todos los lanzamientos ordenados por fecha
│   ├── albums/<releaseId>.json   # lista de canciones de un lanzamiento (o ficha + albums/<id>/discN.json)
│   ├── videos/N.json             # galería de vídeos (propios de pCloud y AnimeThemes), en partes
│   └── overrides.json            # correcciones manuales que sobreviven a cada regeneración (§8)
├── games/<id>/                   # igual que anime, con entries.json (§6)
└── assets/                       # como en v2: logos, fondos, pósters
    ├── anime/<id>/logo.png|svg, background.jpg, poster.jpg, shows/<showId>.jpg
    └── games/<id>/…
```

Las portadas de lanzamientos y canciones siguen [`COVERS_SPEC.md`](COVERS_SPEC.md)
(`.bitchord-library/covers/covers.json` e `img/`); aquí solo se citan por su `rel:` y su archivo.

## 2. Carga progresiva y sincronización

1. Al abrir la app (y cada 30 min con Wi‑Fi), descargar `manifest.json` (unos KB). Comparar el `sha1`
   de cada archivo con la copia local y bajar **solo lo que cambió**. Nada más se descarga solo.
2. Al abrir una serie: `page.json` primero (cabecera y pestañas). La sección visible se descarga
   enseguida; las demás, al abrir su pestaña. Con Wi‑Fi se pueden precargar en segundo plano.
3. `albums/<releaseId>.json`, al abrir ese álbum.
4. Tamaño objetivo: **≤ 100 KB por archivo** (ninguno pasa de 150 KB). Las secciones grandes van en
   **una carpeta por sección**, y `page.json` lista sus archivos en `parts` (§3), en orden:
   - `openings/<show>.json` y `endings/<show>.json`: una parte por temporada o serie.
   - `dubs/<idioma>/1.json, 2.json…`, `characters/1.json…`, `videos/1.json…`: grupos enteros repartidos
     hasta llenar cada parte (un grupo nunca se corta entre dos archivos).
   - Un álbum grande: `albums/<id>.json` lleva la ficha y `parts: ["albums/<id>/disc1.json", …]`,
     un archivo por disco (o `disc1-1`, `disc1-2` si un disco solo ya es muy grande).
   Cada parte repite `schemaVersion` y `section`, y añade `part` (su id) y, en openings y endings, `show`.
   Las rutas de `parts` son relativas a la carpeta de la serie.
5. Sin conexión: se usa la última copia. Si un archivo no se puede leer, la pestaña se oculta; la
   página no falla entera.

```jsonc
// manifest.json
{
  "schemaVersion": 3,
  "generatedAt": "2026-12-08T10:00:00Z",
  "generator": "Claude (BitChord catalog v3)",
  "files": {
    "anime-index.json": { "sha1": "9c1d…", "bytes": 81234 },
    "anime/pokemon/page.json": { "sha1": "…", "bytes": 21877 },
    "anime/pokemon/openings/pokemon-1997.json": { "sha1": "…", "bytes": 40211 }
  }
}
```

## 3. `page.json`: la cabecera

```jsonc
{
  "schemaVersion": 3,
  "id": "pokemon",
  "type": "anime",                        // anime | game
  "names": { … },                         // bloque names de CATALOG_SPEC §2, siempre con jp, romaji y en
  "years": [1997, 2025],
  "inUserLibrary": true,
  "hero": { … },                          // igual que v2 (+ localVideos: vídeos de OnlineOnly, §5)
  "shows": [                              // temporadas / series / sagas, en orden de emisión
    { "id": "pokemon-1997", "names": { … }, "years": [1997, 2002], "episodes": "1–276",
      "poster": "assets/anime/pokemon/shows/pokemon-1997.jpg" },
    { "id": "pokemon-ag", "names": { … }, "years": [2002, 2006], "episodes": "1–192", "poster": "…" }
  ],
  "sections": [                           // las pestañas, en este orden; solo las que tienen algo
    { "id": "openings", "title": { "es": "Openings", "en": "Openings", "ja": "オープニング" },
      "count": 37, "parts": ["openings/pokemon-1997.json", "openings/pokemon-ag.json"] },
    { "id": "endings", "count": 49, "file": "endings.json" },
    { "id": "movies", "count": 30, "file": "movies.json" },
    { "id": "characters", "count": 100, "file": "characters.json" },
    { "id": "singles", "count": 65, "file": "singles.json" },
    { "id": "recopilatories", "count": 12, "file": "recopilatories.json" },
    { "id": "albums", "count": 10, "file": "albums.json" },
    { "id": "soundtracks", "count": 3, "file": "soundtracks.json" },
    { "id": "movie_soundtracks", "count": 22, "file": "movie-soundtracks.json" },
    { "id": "inserts", "count": 12, "file": "inserts.json" },
    { "id": "dubs", "count": 252, "file": "dubs.json" },
    { "id": "videos", "count": 145, "file": "videos.json" },
    { "id": "all", "count": 154, "file": "all.json" }
  ],
  "related": {
    "games": ["pokemon-games"],
    "anime": [],
    "artists": [ { "slug": "rica-matsumoto", "ytmChannelId": "UC…" } ]
  },
  "composers": [ { "name": "Shinji Miyazaki (宮崎慎二)", "artistSlug": "shinji-miyazaki" } ],
  "stats": { "libraryTracks": 1489, "ytmOnlyTracks": 310, "videos": 412 }
}
```

## 4. La canción (`song`): un solo objeto para todas las secciones

Todas las secciones y álbumes usan el mismo objeto. Cada archivo lleva sus canciones completas,
para que se lea solo. Una misma grabación puede salir en varias secciones: se reconoce por `rec`.

```jsonc
{
  "rec": "bc:968c9e71-660d-460b-b235-1198a31e7b55",  // identidad de la GRABACIÓN (§4.1)
  "work": "w:mezase-pokemon-master",                  // la OBRA (works-versions.json): todas sus versiones
  "version": "original",        // original | tv_size | instrumental | karaoke | remix | live | remaster | localized | cover
  "lang": "ja",
  "names": {
    "canonical": "Mezase Pokémon Master (めざせポケモンマスター)",
    "jp": "めざせポケモンマスター",
    "romaji": ["Mezase Pokémon Master", "Mezase Pokemon Masuta"],
    "en": "Aim to Be a Pokémon Master",   // nombre oficial en inglés si existe (evita romajis rotos: "Rival!" y no "Riva!")
    "es": null,
    "autoRomaji": "mezase pokemon masutaa",
    "soundKeys": ["mezasepokemonmaster", "mezasepokemonmasuta"],
    "aliases": ["…"]
  },
  "artists": [
    { "name": "Rica Matsumoto (松本梨香)", "jp": "松本梨香", "romaji": "Rica Matsumoto", "en": "Rica Matsumoto",
      "artistSlug": "rica-matsumoto", "ytmChannelId": "UC…",
      "character": null, "cv": null }     // character songs: "character": "Ash Ketchum", "cv": "Rica Matsumoto"
  ],
  "seconds": 252.4,
  "year": 1997,
  "release": {                    // el lanzamiento de esta aparición (el álbum que se está viendo, o el original)
    "id": "rel:7f3a…", "title": "Mezase Pokémon Master (めざせポケモンマスター)",
    "type": "single", "date": "1997-06-21", "track": 1, "disc": 1,
    "cover": "covers/img/9c1d….jpg"
  },
  "library": {                    // null si no está en la biblioteca
    "path": "Pokémon/Singles/1997 - OP 1 & ED 1 - Mezase Pokémon Master (めざせポケモンマスター) - Rica Matsumoto (松本梨香)/01 - ….m4a",
    "bitchordId": "968c9e71-…",
    "format": "aac", "kbps": 320, "lossless": false,
    "aliasPaths": ["Pokémon/Openings/01 - ….alias"]
  },
  "ytm": {                        // null si no está en YouTube Music ni en YouTube
    "videoId": "xxxxxxxxxxx",
    "albumBrowseId": "MPREb_…",
    "source": "topic",            // topic (audio oficial, ATV) | omv (vídeo oficial) | ugc (subida de otra persona)
    "twinVideoId": "yyyyyyyyyyy"  // el otro lado del gemelo audio ⇄ vídeo oficial, si existe
  },
  "play": "library",              // library | ytm: qué suena al pulsar (§4.2)
  "videos": [                     // ya buscados: la app no tiene que buscarlos, solo usarlos (§5)
    { "ref": "ANIMETHEMES:https://v.animethemes.moe/Pokemon-OP1.webm|https://a.animethemes.moe/Pokemon-OP1.ogg",
      "kind": "creditless", "res": 720, "source": "animethemes" },
    { "ref": "YOUTUBE:abcdefghijk", "kind": "tv", "res": 1080, "source": "phone" },
    { "ref": "PCLOUD:OnlineOnly/Openings/Pokémon/Pokémon - Opening 01 (Japanese) - Mezase Pokémon Master - Rica Matsumoto.mp4",
      "kind": "tv", "lang": "ja", "subtitles": ["OnlineOnly/Openings/Pokémon/….srt"], "source": "pcloud" }
  ]
}
```

- `ref` usa el mismo texto que `VideoRef.encode()` en el móvil (`YOUTUBE:`, `BILIBILI:`, `ANIMETHEMES:`,
  `PCLOUD:`). En `PCLOUD:` la ruta es relativa a la raíz de pCloud Drive (WebDAV `/<ruta>`).
  VK queda fuera por ahora.
- Los campos que no se conocen se omiten o van a `null`. La app tiene que tolerar campos nuevos.

### 4.1 Sin duplicados

- `rec` identifica una grabación: `bc:<BITCHORD_ID>` si está en la biblioteca; si no, `ytm:<videoId>`.
  Si la misma grabación está en los dos sitios, el objeto lleva `library` y `ytm` a la vez, y sale **una
  sola tarjeta**.
- Para unir biblioteca y YouTube Music se usa, en este orden: `BITCHORD_ID`, `videoId`, y por último
  cualquier nombre (jp, romaji, en, soundKeys) + artista + duración ±3 s. Los nombres de la biblioteca
  van en formato `Romaji (日本語)` y en YouTube Music suelen estar solo en japonés o solo en romaji: hay
  que comparar por todas las variantes de `names`.
- `work` agrupa las versiones de una obra (TV size, instrumental, versión en español…). En una lista,
  cada versión es una fila distinta; en el reproductor, «Cambiar versión» va de una a otra.
- Un vídeo oficial (OMV) y su audio de Topic (ATV) son la misma canción: una tarjeta con `twinVideoId`.
- Una subida no oficial (`ugc`) solo aparece si no hay ni copia en la biblioteca ni audio oficial.
  Nunca se usa para algo que sea otra versión (cover, nightcore, TV size cuando se busca la completa).

### 4.2 Qué suena

- **Siempre la biblioteca** si la canción está en ella (`play: "library"`), sea cual sea su calidad: la
  copia propia es la buena. `page.json` lo deja escrito en `playback: { default: "library", ytmRole: "reference" }`.
- `ytm` es **solo una referencia** para organizar: unir la canción con su álbum y su artista en YouTube
  Music, mostrar lo que falta en la colección y enlazar desde YouTube Music a la serie. No se usa para
  reproducir algo que ya está en la biblioteca.
- `play: "ytm"` solo en canciones que no están en la biblioteca (`availability: "ytm_only"`).

## 5. Secciones

### Openings y endings (`openings.json`, `endings.json` o sus `parts`)

```jsonc
{
  "schemaVersion": 3,
  "section": "openings",
  "show": "pokemon-1997",          // solo si el archivo es una parte
  "entries": [
    { "slot": "OP1", "show": "pokemon-1997", "no": 1, "episodes": "1–82", "aired": "1997-04-01",
      "song": { …song… },
      "versions": [ { …song TV size… }, { …song en español… } ] }   // otras versiones de este mismo opening
  ]
}
```

- Numeración **por serie**: `OP1`, `OP2`… dentro de cada `show` (Naruto OP1–9 y Shippuden OP1–20).
  Endings: `ED1`…; especiales: `SP1`….
- La app muestra fichas de filtro por `show` y una vista «Todas» en orden de emisión (`aired`).
- Si el tema no está ni en la biblioteca ni en YouTube Music, la entrada va igual con `song.play: null`:
  la lista se ve completa y la canción sale atenuada.

### Películas (`movies.json`)

Igual que openings, con `slot: "Movie 21"` y `movie: { names, year, poster }`; las películas con varios
temas tienen varias entradas.

### Lanzamientos por carpeta (`singles.json`, `recopilatories.json`, `albums.json`, `soundtracks.json`, `movie-soundtracks.json`, `all.json` y `albums/<releaseId>.json`)

> Nota (2026-12-17): Se sustituyó la pestaña genérica `discography.json` («Discografía») por secciones espejo de las carpetas reales de la serie (`singles`, `recopilatories`, `albums`, `soundtracks` sin películas, `movie_soundtracks` y `all` ordenado por fecha). Cada archivo sigue el esquema `{ "schemaVersion": 3, "section": "<id>", "items": [ … ] }` soportado nativamente por `SeriesV3.kt` y `SeriesPage.tsx`.

```jsonc
// discography.json: solo tarjetas, en orden de fecha
{ "groups": [
  { "id": "albums", "items": [ { "id": "rel:…", "title": "…", "names": { … }, "type": "album", "date": "1998-03-21",
      "cover": "covers/img/….jpg", "tracks": 14, "availability": "both", "ytmBrowseId": "MPREb_…" } ] },
  { "id": "singles", "items": [ … ] },
  { "id": "compilations", "items": [ … ] },
  { "id": "soundtracks", "items": [ … ] } ] }

// albums/<releaseId>.json: la lista de canciones
{ "id": "rel:…", "title": "…", "names": { … }, "type": "single", "date": "…", "cover": "…",
  "ytmBrowseId": "MPREb_…", "ytmPlaylistId": "OLAK5uy_…",
  "availability": "both",               // both | library_only | ytm_only (CATALOG_SPEC §3)
  "tracks": [ { …song… } ] }
```

- Un álbum que existe a la vez en la biblioteca y en YouTube Music es **una sola tarjeta**, con las pistas
  que faltan en un lado completadas con el otro.
- Si casan el título del álbum y algunas pistas, el resto se une por número de pista y parecido del título.
- `ytm_only`: lanzamientos que solo están en YouTube Music, incluidos los que solo existen como subidas de
  YouTube, para que la colección quede completa.

### Character songs, inserts y doblajes

Lista de `song` agrupada por álbum (`groups[].release` + `songs[]`). En `characters.json`, cada artista lleva
`character` y `cv`. En `dubs.json` hay un grupo por idioma (`es`, `es-419`, `en`, `ca`…), y cada canción
apunta a su original con `work`.

### Vídeos (`videos.json`)

La galería, en `videos/1.json, 2.json…`: `{ "groups": [ { "id": "openings_jp", "items": [ { "ref", "kind",
"lang", "slot", "show", "title", "rec" } ] } ] }`, con `rec` para saltar a la canción.

- Primero los grupos de vídeos propios (`PCLOUD:`, carpeta OnlineOnly) y después un grupo
  `animethemes-<show>` por temporada, con `source: "animethemes"`, `res`, `episodes` y `atSlot`
  (la numeración de AnimeThemes, que no siempre coincide con la nuestra: AnimeThemes cuenta como
  temas aparte variantes que aquí son versiones del mismo).
- Los enlaces de AnimeThemes ya vienen resueltos: `ANIMETHEMES:<vídeo .webm>|<audio .ogg>`. La app
  **no tiene que llamar a la API** de AnimeThemes (api.animethemes.moe da error 503 detrás de Cloudflare).
  Los archivos de v.animethemes.moe y a.animethemes.moe se abren bien en un navegador; fuera de él
  Cloudflare puede responder 403, así que conviene reproducirlos con el reproductor del sistema
  (WebView / AVPlayer / ExoPlayer) y avisar si falla, sin reintentar en bucle.
- En `song.videos[]`, el orden es la preferencia: primero los vídeos propios, después AnimeThemes sin
  créditos (`creditless`) y por último los de TV.

## 6. Videojuegos (`games/<id>/`)

Igual que anime, con un nivel más: `page.json` lleva `entries[]` (cada juego: `id`, `names`, `year`,
`platforms`, `cover`) en lugar de `shows[]`. Las secciones son `themes.json` (temas vocales y principales),
`discography.json` + `albums/` (OST, arreglos, conciertos), `videos.json`, y para cada juego
`entries/<entryId>.json` si la saga es grande. `related.anime` enlaza con su anime (Pokémon ⇄ `pokemon-games`,
Tales of ⇄ sus OVAs, .hack ⇄ .hack//SIGN).

## 7. Índices globales

- `anime-index.json` / `games-index.json`: `id`, `names` (canonical, jp, en, romaji), `years`,
  `inUserLibrary`, `cover` y `logo` pequeños, `counts`. Así funcionan la pantalla de explorar y la búsqueda
  sin abrir ninguna página.
- `names/<xx>.json`: clave normalizada → `{ type, id }` (series y juegos; `also: [{ type, id }]` si el
  mismo nombre lleva a otra ficha, p. ej. el anime y los videojuegos de Pokémon) o
  `{ type: "song", series, recs }` para canciones. `<xx>` = 2 primeros caracteres de la clave.
  - **Clave** (`key`): NFKC, minúsculas, quitar espacios y signos; si no tiene kana/kanji, quitar acentos
    (NFKD → ASCII). «Pokémon» → `pokemon`; «ポケット モンスター» → `ポケットモンスター`.
  - **Clave suelta** (`loose`, solo ASCII), para romaji escrito de oído: `ck`→`k`, `c` (no seguida de
    `h`)→`k`, `ou`→`o`, letras repetidas → una, y quitar la `s` final si la clave tiene más de 4 letras.
    «Pocketto monsuta» → `poketomonsuta`, igual que «Poketto Monsutā». El índice guarda las dos claves.
  - Búsqueda en la app: calcular `key` y `loose` de lo escrito y buscar ambas (exacta y por prefijo) en
    `names/`; después, buscar por subcadena en los `names` de `anime-index.json` / `games-index.json`
    (canonical, jp, en, es, romaji, aliases). Una serie encontrada sale como **perfil** arriba del todo,
    como un artista, antes que las canciones.
- **Canción → serie** (para el botón de serie del reproductor y cualquier «¿de qué serie es esto?»):
  - `recs/<1.er carácter del BITCHORD_ID>.json`: `id → { series, type, path, in: [ { series, section, file, slot?, show? } ], song }`.
    `song` es el id de la grabación (§7.1).
    `in` dice en qué archivos del catálogo sale (openings/pokemon-1997.json con su `slot`, un álbum…).
  - `paths/<1.er carácter hex de sha1(ruta)>.json`: `"Pokémon/…/x.m4a" → id`, para archivos cuya etiqueta
    aún no se ha leído. La ruta es relativa a `/Biblioteca/`, en NFC.
  - `videos/<x>.json` para canciones de YouTube Music, y `folders.json` (carpeta → serie) como último recurso.
  - Los `00 - <Serie> Bitchord Mapping.json` son el formato antiguo: **la app no los lee**; se retiran.
- `videos/<x>.json`: `videoId` de YouTube → `{ series, rec, section }`. Así, al abrir cualquier canción de
  YouTube Music, la app sabe al momento si está en la biblioteca o en una serie.

### 7.1 Canción → lanzamientos (`songs/<x>.json`)

Para el botón de álbum del reproductor y para «Aparece en». Camino: BITCHORD_ID → `recs/<x>.json` → `song`
→ `songs/<x>.json`. Son dos archivos pequeños; no hace falta abrir ningún álbum.

```jsonc
// songs/3.json  (x = 1.er carácter hex del id, sin «s:»)
{
  "schemaVersion": 3,
  "songs": {
    "s:3fa9c2d1": {
      "original": "rel:ad40f7aa769f",          // donde salió por primera vez (null si el archivo no está en ningún lanzamiento)
      "releases": [                            // TODOS los lanzamientos del catálogo con esta grabación, de cualquier página
        { "page": "anime/pokemon", "id": "rel:ad40f7aa769f", "rec": "bc:…", "type": "single", "date": "1997" },
        { "page": "anime/pokemon", "id": "rel:08dbbf28c75e", "rec": "bc:…", "type": "compilation", "date": "1999" }
      ],
      "otherVersions": ["s:1b1449e1", "s:30f75643"]   // opcional: otras grabaciones de la misma obra (§7.1, reglas)
    }
  }
}
```

- **Una grabación = un `song`.** Lo comparten todos los archivos que son la misma grabación aunque estén en
  lanzamientos distintos (single, álbum, recopilatorio, banda sonora), y también las pistas de un álbum que
  son un alias de un archivo de otro lanzamiento (el `rec` es entonces el del archivo al que apunta).
- **Cualquier otra grabación o versión tiene su propio `song`:** regrabaciones («… '98», «… 2001»,
  «-20th Anniversary-»), instrumental/off vocal, karaoke, TV size, versión de película, remix, directo,
  remaster, acústica y doblajes. Esas salen en `otherVersions` («Otras versiones de la canción»), nunca en
  `releases`, y nunca sustituyen a la original.
- Cómo se decide (en el generador, no en la app): mismo título (en romaji o japonés, con plurales y
  `ck`/`k`, `ou`/`o` igualados), misma etiqueta de versión y **huella de audio**: tasa de bits distintos
  ≤ 0,20 entre las dos grabaciones (≤ 0,26 si el título completo, con su versión, es idéntico). Lo dudoso
  no se junta. Una regrabación da ~0,49; un karaoke frente a la vocal, ~0,23 (y su etiqueta ya es distinta).
- `id` del song: `s:` + 8 primeros hex del sha1 del `rec` (con su `bc:`) del primer lanzamiento de la lista.
  Estable entre generaciones mientras no cambie el grupo.
- `releases`, del primero en salir al último. A igual fecha: single (y tema de película) → album →
  soundtrack (y juego) → compilation → other. `id` = el de `albums/<id>.json`; `page` = página donde vive
  ese álbum (`anime/pokemon`, `games/pokemon-games`…); `rec` = el archivo de esa grabación en ese
  lanzamiento; `date` = `AAAA`, `AAAA-MM` o `AAAA-MM-DD`, la más precisa que haya (se omite si no hay).
- `original` suele ser el primero de `releases`, pero va aparte: el mapeo puede fijarlo a mano (p. ej. el
  single oficial de un opening que salió después del álbum).
- Las canciones que solo están en un lanzamiento también llevan entrada, con un único elemento. Los
  archivos que viven solo en una sección suelta (p. ej. `Canciones en español/Openings`) llevan
  `releases: []` y `original: null`.
- Cada `songs/<x>.json` < 100 KB y aparece en `manifest.json` con su sha1.

**En la app:** botón de álbum del reproductor = el álbum desde el que se reprodujo; si no se reprodujo desde
un álbum (shuffle, pestaña, búsqueda…), `original`. «Aparece en» = todo `releases`, en ese orden.
«Otras versiones» = `otherVersions`.

## 8. Correcciones manuales (`overrides.json`)

Lo que Juanmi corrija a mano en la app (otro vídeo, otra portada, quitar un duplicado mal unido,
renombrar) se guarda aquí por `rec` o `slot`, y quien regenere los archivos lo aplica al final. Así una
regeneración nunca deshace una corrección.

## 9. Registro de cambios en la biblioteca

Cada cambio en archivos de `Biblioteca` (renombrar, etiquetas, portada, alias) queda en
`Biblioteca/.bitchord-library/claude-changes/<YYYY-MM-DD>.jsonl`, una línea por cambio:

```jsonc
{ "at": "2026-12-08T10:12:03Z", "job": "pokemon-pilot", "op": "tags",   // rename | tags | cover | alias | write
  "path": "Pokémon/Singles/…/01 - ….m4a", "bitchordId": "…",
  "field": "album", "before": "Aquella música que conocimos", "after": "Mezase Pokémon Master",
  "backup": "Backups/Pokémon 2026-12-08/…" }
```

BitChord Library (Mac) debería mostrarlo en una pantalla «Cambios de Claude» (filtrar por fecha, serie
y tipo; ver antes y después; las portadas, en miniatura) y poder deshacer un cambio con su `backup`.

## 10. Qué tiene que hacer la app (Android)

1. Sincronizar `manifest.json` y bajar solo lo cambiado (§2).
2. Página de serie y de juego, como la de un artista: cabecera `hero` (fondo, logo, vídeo silenciado solo
   con Wi‑Fi), pestañas de `sections`, filtro por `show` y vista «Todas».
3. Reproducir según `play` (§4.2): la copia de la biblioteca. Si el archivo de pCloud no responde,
   avisar y dejar elegir; no pasar a YouTube Music sin que el usuario lo pida.
4. Usar `videos[]` directamente en el modo vídeo (sin buscar), con el orden de la lista como preferencia.
5. Búsqueda y exploración con los índices (§7). Desde una canción de YouTube Music, enlazar a su serie
   con `videos/<x>.json`.
6. Guardar las correcciones del usuario en `overrides.json` (§8).
7. Mientras una serie no tenga `anime/<id>/page.json`, seguir usando la ficha v2 `anime/<id>.json`.
