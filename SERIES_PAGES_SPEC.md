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
├── videos/<x>.json               # videoId de YouTube → serie y canción, partido por el 1.er carácter del id
├── anime/<id>/
│   ├── page.json                 # cabecera: nombres, hero, temporadas, lista de secciones (≤ 30 KB)
│   ├── openings.json             # o openings/<show>.json si la serie es grande (§3)
│   ├── endings.json
│   ├── movies.json               # temas de películas
│   ├── inserts.json              # insert songs
│   ├── characters.json           # character songs
│   ├── dubs.json                 # versiones dobladas (es, es-419, en, ca…)
│   ├── soundtracks.json          # tarjetas de bandas sonoras
│   ├── discography.json          # tarjetas de álbumes, singles y recopilatorios, en orden de fecha
│   ├── albums/<releaseId>.json   # lista de canciones de un lanzamiento
│   ├── videos.json               # galería de vídeos (OP/ED sin créditos, MV…)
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
4. Tamaño objetivo: **≤ 150 KB por archivo**. Si una sección se pasa, se parte por temporada o serie
   (`openings/<show>.json`) y `page.json` lo indica con `parts` (§3).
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
    { "id": "discography", "count": 120, "file": "discography.json" },
    { "id": "characters", "count": 100, "file": "characters.json" },
    { "id": "inserts", "count": 12, "file": "inserts.json" },
    { "id": "dubs", "count": 252, "file": "dubs.json" },
    { "id": "soundtracks", "count": 24, "file": "soundtracks.json" },
    { "id": "videos", "count": 145, "file": "videos.json" }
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

`themes` (opcional, texto) fija cómo se listan los openings y endings de esta serie. Sin él, o con un valor
desconocido, lo decide la app según cuántos openings tiene cada temporada. Las páginas con `sagas` no lo usan.

| Valor | Pestañas | Títulos de temporada |
|---|---|---|
| `together` | una sola | no |
| `together-by-season` | una sola | sí |
| `apart-by-season` | una para openings y otra para endings | sí |
| `apart` | una para openings y otra para endings | no (Detective Conan, a petición de Juanmi) |

Es una decisión a mano: quien regenere `page.json` la conserva (§8).

`"plain": true` en una sección (opcional) la muestra como una lista sencilla: solo sus canciones, una debajo de
otra y con su portada, sin álbumes, títulos ni fichas de filtro. Así una página puede tener una pestaña por juego:

```jsonc
"sections": [
  { "id": "ouendan-1", "title": { "es": "Osu! Tatakae! Ouendan", "en": "…", "ja": "…" }, "count": 15,
    "file": "ouendan-1.json", "plain": true }          // ouendan-1.json: { "entries": [ { "song": { … } } ] }
]
```

El `id` es libre, salvo los que ya tienen un uso propio (`openings`, `discography`…). Si la página solo lleva
secciones así, no salen más pestañas. Una canción que no está en la biblioteca ni en YouTube Music sale atenuada.

### 3.1 Sagas (páginas con muchos juegos y series)

Una página que reúne varias series y juegos (Tales of) agrupa sus `shows` en `sagas`. La app pone entonces
los mismos títulos en **todas** las pestañas, hasta tres niveles: saga, juego o anime, y temporada. Las
fichas de filtro son las sagas.

```jsonc
"sagas": [ { "id": "symphonia", "names": { "canonical": "Tales of Symphonia" } } ],   // en orden
"shows": [                                                                             // en el orden en que se ven
  { "id": "tales-of-symphonia", "names": { … }, "years": [2003, 2003],
    "saga": "symphonia", "heading": "Tales of Symphonia" },                            // nivel 1 + nivel 2
  { "id": "tales-of-symphonia-the-animation-sylvarant-arc", "names": { … }, "saga": "symphonia",
    "group": "Tales of Symphonia: The Animation", "heading": "Sylvarant-hen (2007)" }  // niveles 1 + 2 + 3
]
```

- El orden de `shows` manda; dentro de cada uno, el de su archivo. Una saga de un solo `show` con su mismo
  nombre lleva un único título.
- Los openings y endings van juntos, ya ordenados, en una sola sección `openings` (título «Openings y
  endings»), sin `endings` ni `movies`. `slot` es texto libre: `OP`, `ED1`, `OP-SNES`, `OP-PS3-Alt`, `Theme`.
- Cada tarjeta de singles, álbumes, recopilatorios, bandas sonoras, `all` y vídeos lleva `show`. Un
  lanzamiento puede salir una vez en cada uno de dos `shows` (Kaze no Uta / BURN: Zestiria the X y Berseria).
- Sin `sagas`, la página se ve como hasta ahora.
- Tales of se une con `tales-of-page/build_tales_page.py` y su `layout.json` después de cada regeneración.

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

- `library` si la copia propia es sin pérdida o de ≥ 256 kbps; si es peor, `AppSettings.sourcePreference`
  decide (como `preferredSource` en CATALOG_SPEC §3).
- `ytm` si no está en la biblioteca.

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

### Discografía (`discography.json` y `albums/<releaseId>.json`)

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

La galería: `{ "groups": [ { "id": "openings_jp", "items": [ { "ref", "kind", "lang", "slot", "show",
"title", "rec" } ] } ] }`, con `rec` para saltar a la canción.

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
- `names/<xx>.json`: clave normalizada (`OwnFileMatcher.key` y `soundKeys`) → `{ type, id }`, para series,
  juegos y canciones.
- `videos/<x>.json`: `videoId` de YouTube → `{ series, rec, section }`. Así, al abrir cualquier canción de
  YouTube Music, la app sabe al momento si está en la biblioteca o en una serie.

### 7.1 `music-rules.json`: lo que la app necesita saber de series y artistas concretos

La app no lleva nombres de series ni de artistas en el código. Lee este archivo, en la raíz de `catalog/`, como
mucho cada media hora y solo si cambió; sin conexión, o si falta, usa la copia que guardó (`MusicRules.kt`).

```jsonc
{
  "schemaVersion": 1,
  "sources": [                             // webs que se consultan para el ADN de una canción
    { "name": "Bulbapedia",
      "api": "https://…/w/api.php", "page": "https://…/wiki/",   // si es una MediaWiki
      "words": ["pokemon", "ポケモン"] },   // se consulta si salen en el título, artista, álbum o ruta
    { "name": "canta-per-me.net",          // esta y pocketmonsters.net tienen lector propio: sin api ni page
      "words": ["kajiura", "梶浦"],
      "credits": true }                    // también si salen en los créditos
  ],
  "scoreArtists": ["Yuki Kajiura"]         // si firman solos, es banda sonora: el Smart shuffle no la mete
}
```

Quien regenere el catálogo conserva este archivo.

## 8. Correcciones manuales (`overrides.json`)

Lo que Juanmi corrija a mano en la app (otro vídeo, otra portada, quitar un duplicado mal unido,
renombrar) se guarda aquí por `rec` o `slot`, y quien regenere los archivos lo aplica al final. Así una
regeneración nunca deshace una corrección.

### 8.1 Openings y endings cambiados en la app (`series-edits/`)

La app nunca escribe en `catalog/`. Cada cambio es una línea que se añade a
`Biblioteca/.bitchord-library/series-edits/<dispositivo>.jsonl` (solo se añade, nunca se reescribe):

```jsonc
{ "id": "e-…", "at": 1766504331000, "via": "phone",      // at en ms; empate: por id
  "series": "anime/pokemon", "seriesName": "Pokémon",    // carpeta exacta y names.canonical, siempre
  "op": "set",                                           // set | add | remove | series
  "section": "endings", "show": "s1", "slot": "ED1",     // la entrada que se cambia (show puede ser null)
  "rec": "bc:…",                                         // la grabación que había ahí
  "entry": { "slot": "ED1", "no": 1, "show": "s1", "episodes": "1-26", "song": { /* §4 */ } },
  "before": { /* la entrada anterior */ },
  "undoes": "e-…",                                       // si deshace otro cambio (solo informativo)
  "group": "…" }                                         // si es la mitad de un cambio de sección
```

- `set` cambia la entrada (canción, número, temporada o episodios); `add` añade `entry`; `remove` la quita
  **de la lista**: nunca borra archivos de música ni renumera las demás.
- `rec`: `bc:<BITCHORD_ID>` para un archivo de Biblioteca, `ytm:<videoId>` para YouTube Music y
  `file:<ruta>` para un archivo de pCloud fuera de Biblioteca, sin BITCHORD_ID (su `library.path` es
  `PCLOUD:<ruta>`).
- `op: "series"` crea una página: `type` (`anime` | `game`), `names` (`canonical`, `jp`?) y `cover`?. No se
  publica hasta que tiene una canción.
- Se aplican por orden de `at` después de generar los archivos. Aplicar dos veces el mismo cambio no hace
  nada. Si no está `rec` en su sitio, `set` se aplica a la entrada con el mismo `show` y `slot`.
- Las líneas a medias y los archivos «conflicted» de pCloud se ignoran.
- Cuando el catálogo ya está en pCloud, el Mac escribe `series-edits/applied.json`:
  `{ "ids": ["e-…"], "failed": [{ "id": "e-…", "why": "…" }] }`. Hasta entonces la app aplica ella misma los
  cambios al mostrar la página (`SeriesEdits`, `ThemeEdits`); los que fallan los sigue mostrando.

#### Vincular una canción a su serie

«Vincular con su serie» (`SeriesLinker`, `SeriesLinks`) escribe las mismas líneas, siempre después de que
Juanmi confirme, y dos casos más:

**Otra copia de la misma grabación.** Un `set` cuya `entry.song` puede llevar `also` (el generador lo conserva):

```jsonc
"also": { "ytm": ["<videoId>"],                     // otras canciones de YouTube Music de esta grabación
          "files": ["Serie/…/otra copia.m4a"] }     // otros archivos de Biblioteca de esta grabación
```

Si la grabación está en Biblioteca, va además una línea por cada `videoId` que `song-links.json` no tiene, con el
mismo `group` que el `set`:

```jsonc
{ "id": "e-…", "at": 1766504331000, "via": "phone", "series": "anime/yawara", "seriesName": "Yawara!",
  "op": "link", "rec": "bc:<BITCHORD_ID>", "y": "<videoId>", "group": "…" }
```

- El Mac añade `y` a esa grabación en `song-links.json` antes de generar. No lo hace, y lo anota en `failed`, si
  `y` ya es de otra grabación o si la versión o la duración no cuadran.
- `op: "unlink"`, con los mismos campos, lo deshace (`undoes` dice cuál).
- `catalog/videos/` lleva todos los `y` de cada grabación, los de `also.ytm` y los de `versions`, no solo el
  `ytm.videoId` de la página.

**Otra versión de la canción** (TV, en directo, de otro artista…). Un `set` que la añade a `entry.versions`: un
objeto `song` completo, con su propio `rec`, `library`, `ytm`, `seconds` y `version` (`tv_size`, `live`, `cover`,
`remix`, `instrumental`, `karaoke`, `localized`; sin `version` si no se sabe cuál es). La `song` principal no
cambia. Una versión **nunca** se une al archivo ni a la entrada de `song-links.json` de la original, ni cuenta
como duplicada de ella. En la app sale en «Cambiar versión».

**Insert songs y temas principales.** Las mismas líneas, con `section: "inserts"` (`slot` `IN1`, `IN2`…) y
`section: "themes"` (`MAIN1`, `MAIN2`…). El número es el siguiente al más alto de su `show` y nunca se renumera.
El generador crea la sección con su primera canción. Los `groups` que ya tuviera se conservan, con `entries` al lado
en el mismo archivo. En juegos, `themes` conserva los `slot` que ya tiene.

**Películas** (`section: "movies"`). La entrada es la que tiene los mismos `show`, `slot`, `theme` **y** `rec`; el
`theme` se lee de `before` (en `set` y `remove`), y uno que falta solo es igual a otro que falta. Si no hay ninguna, o
hay más de una, el cambio va a `failed`: nunca se busca con menos. Un `add` está ya aplicado si existe una entrada con
los cuatro iguales. La app no crea películas: añade la canción a una que ya está, escrita como las suyas:

- `slot` «Movie N»: la película es el `slot`. La nueva lleva el mismo `slot` (y `show`, si hay) y su papel en `theme`
  («Theme», «Ending», «Opening», «Insert»).
- Cualquier otro `slot`: la película es `show`. La nueva lleva el mismo `show` y su papel en `slot`, sin `theme`.
- Sin `show` y sin número («Movie» a secas) no se sabe la película: la app cambia o quita esa canción, pero no añade otra.

**Archivos repetidos.** Cuando una grabación tiene dos archivos en Biblioteca, la app enseña los dos y Juanmi elige:

```jsonc
{ "id": "e-…", "op": "retire", "series": "anime/yawara", "rec": "bc:<el que se queda>", "keep": "Yawara/…/a.mp3",
  "files": ["Yawara/…/b.mp3"], "confirmedAt": 1766504331000, "group": "…" }
```

- El Mac compara el sonido y mueve `files` a `removed/`. Si no es la misma grabación, a `failed`. No borra nada.
- Si `keep` no es el archivo que ya sonaba, va además un `set` con el mismo `group`.
- `op: "unretire"`, con los mismos `rec`, `keep` y `files`, lo devuelve a su sitio mientras siga en `removed/`.

### 8.2 Openings y endings nuevos, encontrados por la app

Al abrir la página de un anime, si ha pasado al menos una semana desde la última comprobación de esa
serie, la app busca en AnimeThemes los openings y endings que le faltan (`SeriesNews`, `NewThemes`). No hay
comprobaciones de fondo. Lo encontrado se ve la siguiente vez que se abre. Las páginas con `sagas` y los
juegos no se comprueban. Cada hallazgo es una línea más de `series-edits/<dispositivo>.jsonl`:

```jsonc
{ "id": "e-…", "at": 1766504331000, "via": "auto",       // "phone" es lo que cambia Juanmi
  "series": "anime/one-piece", "seriesName": "One Piece",
  "op": "add",                                           // o "set": la canción que faltaba ya ha salido
  "section": "openings", "show": "one-piece", "slot": "OP28", "rec": "none:be4d9ef8791e",
  "entry": { "slot": "OP28", "no": 28, "show": "one-piece", "episodes": "1123-", "song": { /* §4 */ } },
  "source": { "site": "animethemes", "anime": "one_piece", "theme": "OP28", "video": "OnePiece-OP28.webm" },
  "season": { "id": "…", "names": { "canonical": "…", "en": "…", "jp": "…" }, "years": [2026, 2026] } }
```

- Solo se añade lo que va detrás del último que la página tiene de ese anime; de un anime de este año o del
  anterior, también sus primeros. Un hueco anterior no se rellena.
- Lo de Juanmi manda. Un `add` con `via: "auto"` no se aplica (y se da por aplicado) si ya hay una entrada con
  ese `show` y `slot`, sea cual sea su `rec`, o si un `remove` suyo anterior quitó la de ese `show` y `slot`. Un
  `set` con `via: "auto"` solo se aplica si la entrada con ese `show`, `slot` y `rec` sigue ahí. La app no vuelve a
  proponer un tema que ya añadió ni una canción que Juanmi quitó o cambió.
- `song`: el archivo de Biblioteca o, si no, la canción de YouTube Music, y solo si es seguro que es esa
  grabación entera. Si no, `rec: "none:"` más las 12 primeras cifras
  hexadecimales del sha1 de `animethemes|<anime>|<tema>` (los de `source`), y `play: null`, sin `library` ni `ytm`: sale atenuada, y
  se vuelve a buscar cada semana.
- `season` solo va cuando `show` no está en `shows` de `page.json`: hay que añadirla al final de `shows`. Si la página no
  tenía `shows`, antes va el de la propia serie, con el `id` de la página; sus entradas siguen sin `show` y la app
  las muestra como del primero.
- La canción lleva siempre título y artista: un tema sin cantante en AnimeThemes espera a la siguiente vez.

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
3. Reproducir según `play` y caer a `ytm` si el archivo de pCloud no responde.
4. Usar `videos[]` directamente en el modo vídeo (sin buscar), con el orden de la lista como preferencia.
5. Búsqueda y exploración con los índices (§7). Desde una canción de YouTube Music, enlazar a su serie
   con `videos/<x>.json`.
6. Guardar las correcciones del usuario en `overrides.json` (§8).
7. Mientras una serie no tenga `anime/<id>/page.json`, seguir usando la ficha v2 `anime/<id>.json`.
