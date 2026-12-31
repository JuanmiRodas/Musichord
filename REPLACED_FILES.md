# Archivos de Biblioteca sustituidos (`replaced/`)

Juanmi eligió (30-12-2026) guardar el archivo antiguo 6 meses o hasta que el nuevo suene 5 veces, lo que llegue antes.
**Quien sustituye o aparta un archivo** (el Mac, un hilo o la app) mueve el antiguo a
`Biblioteca/.bitchord-library/removed/<fecha>/…` y añade una línea a su propio archivo
`Biblioteca/.bitchord-library/replaced/<quién>.jsonl` (solo se añade; cada uno escribe solo en el suyo):

```jsonc
{ "id": "r-…",                       // único
  "at": 1767108784000,               // cuándo, en ms
  "op": "replaced",
  "f": "Amaia/Volando Voy - ….m4a",  // el archivo que suena ahora, relativo a Biblioteca, NFC
  "was": "Amaia/Volando Voy - ….m4a",// dónde estaba el antiguo (igual que f si ocupa su sitio)
  "backup": "removed/2026-12-30/Amaia/Volando Voy - ….m4a",  // relativo a .bitchord-library
  "s": 129.8 }                       // duración del nuevo en segundos; puede faltar
```

La app (`ReplacedFiles`) escribe en `phone-<modelo>.jsonl`:

- `{ "id", "at", "op": "restored", "of": "<id>" }`: el antiguo ha vuelto a `was` («Recuperar»). El que había allí pasa a
  `removed/`, con su propia línea `replaced`.
- `{ "id", "at", "op": "deleted", "of": "<id>" }`: se ha borrado al cumplirse el plazo.

Reglas:

- **Lo que no tiene línea no se borra nunca.** Tampoco nada que esté fuera de `removed/`.
- Las reproducciones se cuentan desde el día siguiente, en todos los dispositivos sincronizados. Las de una descarga del
  móvil anterior al cambio no cuentan.
- Antes de borrar, la app descarga los dos archivos y los escucha enteros, por tramos de 45 s. El antiguo se queda, y se
  vuelve a mirar una semana después, si el nuevo falta, está cortado, tiene 16 KB seguidos de ceros en el sonido, un tramo que no se decodifica, está mudo donde
  el antiguo suena o deja de parecerse a él a mitad de canción (`WholeSound`).
- Los archivos que se apartan sin que otro ocupe su lugar no llevan línea.
