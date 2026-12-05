# Portadas por lanzamiento y portadas alternativas

Especificación compartida entre **BitChord Library (Mac)**, que construye el contenido, y
**BitChord Audio (Android)**, que lo usará en una actualización futura. Estado: *diseño*.
Lo que hay hoy en el Mac (pestaña «Portadas», `CoverReview.kt`) es la base y se amplía con esto.

## 1. Conceptos

- **Lanzamiento** (*release*): cada edición en la que salió una canción. Tipos: `single`, `album`,
  `ep`, `compilation` (recopilatorio), `soundtrack`, `game`, `movie`, `live`, `other`.
  En la biblioteca corresponde a una carpeta (álbum, single o recopilatorio). Las canciones de un
  recopilatorio suelen ser alias del archivo real (ver `LIBRARY_LINK.md` y el skill de la biblioteca).
- **Lanzamiento original** de una canción: el primero en el que se editó (fecha más antigua; si
  coinciden, el single antes que el álbum y el álbum antes que el recopilatorio).
- **Portada del lanzamiento**: la portada frontal de esa edición. Todas las canciones de un mismo
  lanzamiento comparten la misma.
- **Portada incrustada**: la que va dentro del archivo de audio. **Siempre es la del lanzamiento
  original.** Así cualquier reproductor muestra la portada correcta.
- **Portadas alternativas** de una canción: las de los demás lanzamientos en los que aparece
  (single, álbum, recopilatorios, banda sonora, versión de YouTube Music…). Cada una guarda **por qué**
  está ahí (el lanzamiento al que pertenece) y su tamaño.

## 2. Qué portada se ve en la app (Android, actualización futura)

| Desde dónde se abre la canción | Portada que se ve |
|---|---|
| La página de un álbum, single o recopilatorio | La de **ese** lanzamiento |
| La página de una serie o artista, en la estantería de un lanzamiento | La de ese lanzamiento |
| Cualquier otro sitio: listas, cola, búsqueda, «Me gusta», mezclas, radio | **Rotación**: cada vez que empieza a sonar, una portada distinta entre la original y las alternativas |

- La portada elegida al empezar a sonar se mantiene mientras la canción suena, y es la misma en la
  pantalla de reproducción, la notificación, la pantalla de bloqueo, el cast, Discord y el widget.
- La rotación no repite la portada anterior de esa canción, y no se usa cuando solo hay una portada.
- Ajuste «Portadas alternativas»: `Rotar` (por defecto) / `Siempre la original`.
- Mantener pulsada la portada en el reproductor: lista de las portadas de la canción con su
  lanzamiento; se puede quitar una (se sincroniza con el Mac).
- Sin `covers.json` o sin conexión: la portada incrustada, como hoy.
- Las canciones de YouTube Music que también están en la biblioteca (vínculo de `name-index.json` /
  `works-versions.json`) usan las mismas portadas; las que solo están en YouTube Music, la suya.

## 3. Datos (los escribe el Mac en pCloud)

`Biblioteca/.bitchord-library/covers/covers.json` (escrito de golpe: `.tmp` y renombrar) e imágenes
en `Biblioteca/.bitchord-library/covers/img/<sha1-16>.jpg`.

```jsonc
{
  "version": 1,
  "updated": 1764900000000,
  "releases": {
    "rel:7f3a…": {                                  // id estable: hash de tipo+artista+título+año
      "type": "single",                             // single | album | ep | compilation | soundtrack | game | movie | live | other
      "title": "Mezase Pokémon Master (めざせポケモンマスター)",
      "artist": "Rica Matsumoto (松本梨香)",
      "date": "1997-06-21",                         // fecha de salida (lo más exacta posible)
      "catalog": "ZMDP-1001",
      "folder": "Pokémon/Singles/1997 - OP 1 & ED 1 - …",   // carpeta de la biblioteca, si la hay
      "ytmBrowseId": "MPREb_…",                     // si existe en YouTube Music
      "cover": {
        "file": "img/9c1d…jpg",                     // relativo a covers/
        "width": 1000, "height": 1000, "bytes": 184233,
        "original": { "width": 1400, "height": 1400, "file": "img/9c1d…@hq.jpg" },   // copia grande para la app
        "source": "iTunes JP", "url": "https://is1-ssl.mzstatic.com/…/1400x1400bb.jpg",
        "confidence": 96,                           // 0–100: lo segura que es la coincidencia
        "chosenBy": "auto"                          // auto | user
      }
    }
  },
  "tracks": {
    "<BITCHORD_ID o ruta relativa a Biblioteca>": {
      "original": "rel:7f3a…",                      // su portada va incrustada en el archivo
      "releases": ["rel:7f3a…", "rel:a21b…", "rel:c99e…"],   // todos los lanzamientos donde aparece, en orden de fecha
      "removed": ["rel:c99e…"],                     // alternativas quitadas por el usuario (Mac o móvil)
      "embeddedSha": "9c1d…"                        // lo que lleva hoy el archivo, para saber si hay que escribirlo
    }
  }
}
```

- Las alternativas de una canción son `releases` menos `removed`; el motivo de cada una es el
  propio lanzamiento (tipo, título, fecha).
- `covers/removed-phone.json`: lo que el móvil quita, para que el Mac lo junte en `removed`.
- Imágenes: JPEG baseline; la de incrustar a 1000 px como máximo; la `@hq` hasta 1400 px para la app.

## 4. Cómo encuentra el Mac las portadas

Por cada lanzamiento, en este orden (el primero seguro gana; los demás quedan como opciones):

1. **Escaneos propios**: `Booklet/`, `Scans/`, `Imágenes/`, `folder.jpg`, `cover.jpg` (reglas de
   elección de la portada frontal del skill de la biblioteca).
2. **Catálogos con coincidencia de pistas** (las duraciones encajan): VGMdb, MusicBrainz + Cover Art
   Archive, pocketmonsters.net (Pokémon), canta-per-me.net (Yuki Kajiura).
3. **Tiendas**: iTunes (JP y US, 1400 px), Deezer (`cover_xl`), JioSaavn, NetEase, YouTube Music
   (álbum oficial, recortado a cuadrado).
4. **Pósters** (temporadas y películas): IMDb suggestion, TVMaze, AniList.
5. **Búsqueda web** (solo si el usuario no acepta ninguna): imágenes de Bing, como hace el móvil.

Confianza: 100 si coinciden pistas y duraciones; 90 si coinciden título, artista y número de pistas;
menos si solo coincide el texto. Una portada de menos de 500 px nunca sustituye a una mayor.

## 5. Pendiente de decidir

Ver las preguntas abiertas en `macLibrary/COVER_REVIEW.md`.
