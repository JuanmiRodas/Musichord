# Canciones que la app añade a Biblioteca (`library-adds/`)

Cuando Juanmi descarga una canción que no está en `Biblioteca`, le da una estrella o la copia con «Copiar a pCloud», la app (`StarredToLibrary`) sube su descarga a la carpeta del
artista principal en `Biblioteca`. Si el catálogo dice que es de una serie con carpeta en `Biblioteca`, manda la
serie: va a esa carpeta (los temas, en `Singles/<año> - <título> - <artista>`, sin el número de opening o ending)
y el artista principal también puede salir en `alias`. No escribe en `catalog/`, `releases/`, `covers/covers.json` ni
`song-links.json`, y Android no puede crear alias de Finder. Lo que falta lo hace el Mac con este archivo:

`Biblioteca/.bitchord-library/library-adds/<dispositivo>.jsonl`, una línea por canción (solo se añade):

```jsonc
{ "id": "a-…", "at": 1766504331000, "via": "phone", "op": "add",   // at en ms
  "f": "SawanoHiroyuki[nZk]/Singles/2026 - UN-APEX/01 - ….m4a",    // relativa a Biblioteca, NFC
  "y": ["MJ1MgzHaXFw"],                                             // YouTube Music
  "t": "título", "a": "artistas, el principal primero", "l": "álbum o single", "year": 2026, "s": 257,
  "alias": ["L'Arc~en~Ciel/Proyectos paralelos/HYDE"] }             // carpetas que ya existen; puede ir vacío
```

Si la canción es un vídeo que subió un canal (un montaje, un doblaje, una resubida), la línea lleva además:

```jsonc
{ "up": { "t": "One Piece - Ending 01 (Castellano) (Versión Larga)", "c": "Desierto La Espada" }, // título y canal en YouTube
  "alone": true,                        // grabación propia: no unirla nunca a la canción oficial ni a otra versión
  "use": "One Piece — ending 1" }       // dónde se usó, en texto; puede faltar
```

`t` y `a` son ya los nombres reales. `up.c` es solo quién lo subió: nunca es el artista.

Por cada línea nueva, el Mac:

1. pone `BITCHORD_ID` si el archivo no tiene;
2. crea en cada carpeta de `alias` un alias de Finder que apunta a `f` (nunca crea la carpeta);
3. añade la entrada de `song-links.json`, con `y` y los alias en `also`;
4. anota el resultado en `library-adds/applied.json`:
   `{ "ids": ["a-…"], "failed": [{ "id": "a-…", "why": "…" }] }`.

`year` y `s` pueden faltar. Si `f` ya no existe (movido o quitado), se anota en `failed` y no se busca otro.
Una canción que ya estaba en la carpeta con otro nombre también lleva su línea, con el archivo que había.
Las líneas a medias y los archivos «conflicted» se ignoran.

Hasta que el Mac pasa, la app reconoce la canción por su propia copia de este archivo (`LibraryAdds`).

## Qué se escucha antes de subir

De dónde vino cada descarga queda anotado (`Downloads.originOf`). Lo que da YouTube (por su id) o Biblioteca (por su
vínculo) se sube sin más. Lo demás, o lo que no lleva anotado de dónde vino, se compara por sonido con la canción de
YouTube Music (`LibraryQuality.heard`), solo con Wi-Fi y una vez por descarga:

- es la misma grabación: se sube;
- hay duda, o no se ha podido escuchar: espera en la lista de Ajustes;
- es otra canción: no se sube y se descarga de nuevo, esta vez de YouTube. El archivo anterior no se borra.
