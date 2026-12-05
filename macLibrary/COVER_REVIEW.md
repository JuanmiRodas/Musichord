# Revisión de portadas en BitChord Library (diseño)

Amplía la pestaña «Portadas» para construir el contenido de `COVERS_SPEC.md`: la portada original
de cada lanzamiento (incrustada) y las alternativas de cada canción.

## Principio

**Lo propuesto se da por bueno.** Todo llega aceptado; el usuario solo actúa cuando ve algo mal.
Nada se escribe en los archivos hasta pulsar **Aplicar** (o en la siguiente «Construir y ordenar»),
y lo escrito se puede deshacer: la portada anterior se guarda en `covers/backup/`.

## Flujo

1. **Buscar** (un botón; también como orden del modo director): para cada lanzamiento de la
   biblioteca (carpetas de álbum, single, recopilatorio, banda sonora, juego) busca la portada en todas
   las fuentes de `COVERS_SPEC.md` §4, y para cada canción reúne sus lanzamientos (alias de
   recopilatorios, singles, álbumes, `works-versions.json`, álbumes de YouTube Music).
2. **Revisar**: una sola lista con scroll, agrupada por colección (serie o artista → lanzamientos,
   por fecha). Arriba, un filtro «Necesitan un vistazo» (sin portada, confianza < 90 %, menos de
   600 px, o cambio grande respecto a la actual).
3. **Aplicar**: un botón; escribe la portada original en cada archivo que cambie y `covers.json`.

## Una fila (un lanzamiento)

```
┌─────────────────────────────────────────────────────────────────────────────────────────┐
│ [ANTES 140px]  →  [DESPUÉS 140px]   Mezase Pokémon Master · single · 1997-06-21          │
│  1200×1200         1400×1400         Rica Matsumoto · 3 canciones · ZMDP-1001            │
│  162 KB            pocketmonsters    Motivo: coinciden las 3 pistas (100 %)               │
│                                                                                          │
│  Alternativas de sus canciones ▸ [mini ✕] [mini ✕] [mini ✕]                               │
│    «Pocket Monsters TV Shudaika Perfect Best» · recopilatorio · 2003 · 600×600 · 88 KB   │
└─────────────────────────────────────────────────────────────────────────────────────────┘
```

- **Antes**: la portada que lleva el archivo ahora (tamaño, peso). Si todas las canciones del
  lanzamiento no llevan la misma, se ve la más común con un aviso «3 portadas distintas».
- **Después**: la propuesta, con fuente, tamaño, peso y el motivo (pistas, título, catálogo…).
  Si es igual a la de antes (misma imagen o mayor resolución de la misma), la fila se pliega.
- **Alternativas** (a la derecha): miniaturas de las portadas de los otros lanzamientos de sus
  canciones; bajo cada una, a qué lanzamiento pertenece (tipo, título, año), tamaño y peso. **Un toque
  en ✕ la quita.** Pasar el ratón muestra qué canciones la comparten.
- **Cambiar la propuesta**: un clic en «Después» abre un panel con todas las candidatas en
  cuadrícula (fuente, tamaño, motivo) y una barra de búsqueda **ya rellena con «álbum + artista»**.
  Enter busca otra vez en todas las fuentes; si nada vale, «Buscar en la web» trae imágenes de Bing
  al mismo panel. También se puede arrastrar una imagen o pegar su dirección. Elegir = un clic.

## Menos clics

- Todo aceptado por defecto; solo se toca lo que está mal.
- Teclado: ↑/↓ cambia de fila, ← → recorre candidatas, Enter acepta, Supr quita la alternativa
  enfocada, `/` va a la barra de búsqueda.
- «Aplicar» escribe todo de una vez; se ve el progreso y se puede seguir revisando.

## Preguntas abiertas

Ver la conversación del 5-dic-2026: alcance de «archivos no modificados hoy», qué cuenta como
original cuando no hay fecha, si las propuestas de baja confianza también se aceptan solas, y dónde
guardar las imágenes grandes.
