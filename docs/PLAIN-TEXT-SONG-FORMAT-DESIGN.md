# Design Note: Plain-Text Song File Format ("TGS")

Status: draft v0.1 — open questions ruled by Seppo 2026-12-24, decisions folded in below. Tracked as mgr task SeppoPakonen/TuxGuitar/1/1.
Goal: git-friendly, human-readable, compact alternative storage for songs whose content
is otherwise identical to the default TuxGuitar 2.0 (.tg / TEF) song model.

## Why not just "uncompressed TEF XML"

TEF2/TEF3 already exist as parsers in-tree (`desktop/TuxGuitar-tef`), but they are
verbose (tag-per-field style). The requirement is TOON-like compactness while keeping
diffs meaningful: every edit should touch few lines, added bars should append cleanly,
and nothing should reorder itself between saves.

## Format identity

- Extension: `.tgs` (working name), magic first line `!tgs <version>` (e.g. `!tgs 1`).
- UTF-8 plain text, LF newlines, exactly one entity per line wherever possible.
- Grammar inspiration: TOON (indentation + `key[N]{fields}:` tabular headers, CSV-style
  rows) applied to the TuxGuitar song model. Not strictly TOON-conformant; we borrow
  its compactness patterns only.

## Design rules (diff-first)

1. Stable order everywhere: tracks by index, measures by number, voices 0..3, notes in
   timeline order. Writers never shuffle; readers ignore unknown keys.
2. Omit defaults: a key absent means the model default (velocity 720, duration = beat
   fill, direction neutral, effects off, etc.). This is where most verbosity dies.
3. One line = one musical decision (a note, a chord, a lyric syllable, a bend point).
4. Tabular blocks for uniform repeats (notes, fret positions); free-form `key: value`
   lines for everything else.
5. Never encode derived data (names of generated chords, computed offsets beyond what
   the reader needs) — store facts, recompute the rest.

## Sketch (informal, for discussion)

```
!tgs 1
title: Nimeton kappale
artist: -
tracks[2]:
  t{0} name:Clean Electric,channel:1,fx:MIDI
  t{1} name:Percussion,channel:10,drummap:gm
track 0:
  meta: tempo@0=120,time@0=4/4
  m{1}:
    n{beats}{voice,string,fret,dur,eff}:
      1,0,2,2,1/4,-
      1,0,3,3,1/8,h
      2,1,1,0,1/4,b:2
  l{1}: 1.1,Sin-
  l{1}: 1.2-,
```

Reading of the sketch: track block keyed by index; measure blocks carry their own beat
rows; `n` rows are uniform tuples (beat, voice, string, fret, duration, effect code);
lyric syllables get their own single-purpose lines so editing lyrics diffs to one line.
Effect codes are short mnemonics (`h` harmic? -> `hr`, `b:2` bend step 2, sl, tr, vibr...)
kept two characters or fewer plus optional argument.

Notes on choices visible above:
- Durations as fractions (`1/8`, `3/16`) with optional tuplet marker instead of TGDuration
  enum indexes — self-describing and stable under editor changes.
- Frets as numbers per string column; multi-string chords become consecutive rows sharing
  a beat reference rather than nested objects (flat rows diff better).
- Rests implied by absence of a note row; explicit rest rows only when needed for voice
  alignment.

## Data-model coverage checklist (from TGStream flag inventory)

Must round-trip losslessly: tracks (solo/mute/color/name), measure headers (time sig,
tempo change, repeat open/close/alternative, marker, triplet feel, clef, key signature),
beats (flags: next/stroke/chord/text/voice), voices (duration incl. dotted/double-dotted,
tuplet start/end + actual size, direction), notes (tie, velocity, articulations/effect
bitmask incl. bend type+step, harmonic type, grace flags, tremolo bar, tre/picking,
vibrato, dead, slide, hammer, ghost, accents, palm mute, staccato, tapping, slapping,
popping, fade-in, let-ring), chords (string/fret lists), texts/lyrics (position, syllable,
verse/choro coloring), master properties (title/artist/album/tempo map), page/format
settings used by renderer.

## Integration plan

1. New module `TuxGuitar-tgs`: `TGFileFormatDetector` + reader/writer plugins implementing
   existing `TGSongReaderPlugin`/`TGSongWriterPlugin` interfaces (same pattern as
   `TuxGuitar-compat` v1.5 or musicxml writer).
2. Register `.tgs` in file dialogs + batch converter (`tuxguitar-converter` jar) so
   `.tg -> .tgs` conversion is a one-click batch operation.
3. Round-trip test harness: read .tg -> write .tgs -> read back -> compare models field by
   field; fuzz over real-world files (his band's songbooks are ideal fixtures).

## Rulings (Seppo, 2026-12-24)

1. **Extension:** `.tgs` confirmed.
2. **Lyrics pinned explicitly:** every lyric syllable stores `(track, measure, beat, voice, offset-within-beat)` plus verse/chorus coloring and its own line entry. This is intentionally richer than today's loose note mapping; writers may still *read* legacy loose attachments on import and keep them verbatim, but new files always carry explicit anchors. Syllable edits then diff to exactly one line (helps the future MCP lyric tools directly).
3. **Binaries:** default is a sidecar `*.tgs.bin`. Exception: payloads **<= 100 bytes** are inlined as base64 in the main file (keeps tiny icons/stamps self-contained while the doc stays mostly ASCII-safe).
4. **Tuplets:** fraction notation (`3:2`, `5:4`, ...) is the canonical form; additionally any ratio whose names save characters gets a short mnemonic alias — at minimum `t3`=triplet (`3:2`), extendable (e.g. `d`=duplet `2:3`). Aliases are sugar only: readers accept both, writers emit the shorter form when an alias exists. Multiple tuplet sizes per measure stay supported since each row carries its own marker.

Sketch updates implied by rulings 2 and 3 (illustrative):

```
l{1}: t:0,m:1,b:1.1,v:0,o:0,s:Sin-,verse:V
img: b64:iVBORw0KGgo...      # <=100 B inline
bin: staff.png -> staff.tgs.bin  # larger payloads via sidecar
```

Next step after review: freeze grammar v1, then design reader/writer classes
(`TuxGuitar-tgs` module skeleton + converter wiring + round-trip harness).