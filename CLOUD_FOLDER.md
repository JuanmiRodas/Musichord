# La carpeta de la app en pCloud

`Biblioteca/.bitchord-library/app/` (antes, `Music/.bitchord-audio/`). La escribe la app de Android;
el Mac solo lee `todo-phone.json`. La dirección sale de un único sitio: `data/webdav/CloudFolder.kt`.

| Qué | Contenido |
|---|---|
| `lyrics/`, `lyrics-translations/` | Letras guardadas o editadas, y sus traducciones |
| `logs/` | El registro de cada sesión y los informes de cierre |
| `backup/` | La copia de seguridad. Las tres bases grandes van una vez por semana como `<archivo>-<fecha>.gz` y se conservan las dos últimas |
| `sync.json`, `sync-files/` | Ajustes |
| `metadata.json`, `covers.json`, `release-covers.json`, `release-covers/`, `source_map.json`, `japanese_names.json`, `album-references.json` | Datos corregidos a mano o aprendidos |
| `todo-phone.json` | Canciones que solo están en el móvil, para la lista del Mac |
| `moved.json` | Que la copia está completa: con él, un móvil nuevo usa directamente esta carpeta |

## El cambio de sitio

Lo hace la app, con Wi-Fi: pCloud copia la carpeta por dentro, la app lista las dos y compara cada
archivo por tamaño y contenido (el `hash` de pCloud). Lo que falte se copia de nuevo. Solo cuando no
falta nada empieza a usar la nueva, y a los dos minutos recoge lo que se hubiera escrito en la antigua
mientras tanto. La antigua no se borra. En el registro: líneas `app folder:`.
