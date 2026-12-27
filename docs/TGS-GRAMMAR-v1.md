# TGS Grammar v1 (freeze candidate)

Companion to PLAIN-TEXT-SONG-FORMAT-DESIGN.md. Line-based UTF-8/LF text format for
TuxGuitar songs. Extension `.tgs`; binary sidecar `<name>.tgs.bin` optional.

## 0. Lexical rules

- One statement per line; `#` starts a comment to end-of-line (never inside quoted values).
- Statements are `key[qualifier]: value` or bare `key: value`. Qualifiers in `{}` or `[]`.
- Values: comma-separated cells; CSV-style double-quoting only when a cell contains `,`,
  `"`, or a leading/trailing space (`""` escapes an embedded quote).
- Numbers: integers, decimals with `.`; durations as `n/d`; tuplets `a:b` or alias.
- Empty value = default (writer omits; reader treats missing as model default).
- Unknown keys/qualifiers: readers keep them verbatim in an opaque side-table and re-emit
  unchanged (future-proof forward compatibility; no silent drops).
- Key order within a block: writer emits a fixed canonical order (below); diffs stay stable.

## 1. File skeleton (canonical order)

```
!tgs 1                      ; magic + format major version, exactly first line
meta{title,artist,album}: ...      ; master properties, one line each key
tempo{n}{at,bpm}:           ; tempo map rows (default single row emitted only if != 120? NO - always emit rows; defaults expressed by omission of *changes* below)
track{n}:                   ; repeated track blocks, ascending n
```

Rule: the skeleton lists what exists; absent sections mean empty/default.

## 2. Track block

```
track0:
  props: name:Clean Electric,color:ff0000,solo:0,mute:0,channel:1,port:tuxguitar-synth.port,fretcount:24,capo:0
  str{n}: string{num,tuning,pitch}       ; one row per string; omitted => standard tuning implicit
  hdr{n}{pos,type}: ...                  ; measure headers (time/tempo/repeat/marker/clef/key) as typed rows
  meas{n}:                               ; one block per measure, n = GLOBAL song-wide
                                         ; measure number (from the header chain), so tracks
                                         ; that start late or skip empty measures stay aligned
    notes{n}{beat,voice,string,fret,dur,eff}: rows...
    lyrics{n}: l: beat.offset,text,...   ; see 5.3
    bins{n}: ref:name->file | b64:<base64 <=100B>
```

Omission semantics inside measures: a measure block absent = empty measure at default
header state carried from previous measure (headers persist like TEF). Pure rest beats
(a beat slot carrying no notes) are written explicitly as a single row whose `string`
and fret/value cells are both `-`, keeping the beat's duration; this preserves mid-measure
rests exactly instead of letting them collapse on reload.

## 3. Note rows

Columns (fixed set): `beat,voice,string,fret,dur,eff`

- `beat`: decimal beat position inside the measure (TEF uses ticks internally; we store
  musical positions to survive resolution changes). Fraction `b.c` where c = subdivision
  denominator digits relative to measure time signature.
- `voice`: 0-3, omit for 0.
- `string`/`fret`: for chord notes on tab tracks; `-` when not applicable (notation-only).
- `dur`: `n/d` full note value; dots appended (`1/4.`, `1/8..`). Tuplet wrapper column
  may appear as trailing `t:a[:b]` or alias (`t3`) when inside a tuplet group; grouped
  tuplet spans share the same alias instance id via optional `g:id` suffix.
- `eff`: semicolon-joined short codes, defaults empty:
  - two-letter mnemonic families: `bn<n>` bend step n, `hb<t>` harmonic type t,
    `gr<f>` grace flags f, `tr` trill, `tv` vibrato, `tp` tremolo picking,
    `tb<n>` tremolo bar n, `sl<s>` slide source s, `hm` hammer, `dh` dead, `gh` ghost,
    `ac/aA` accent levels, `pm` palm mute, `st` staccato, `tt` tapping, `sp` slapping,
    `pp` popping, `fi` fade-in, `lr` let ring, `nt` tie-next chain marker.
- Velocity/attack columns appear ONLY when non-default: `vel:v` / `att:a` appended to eff.

Example measure:

```
meas1:
  hdr: time:4/4,clef:std,tempo:120
  notes7{beat,voice,string,fret,dur,eff}:
    1,0,2,2,1/4,-
    1,0,3,3,1/8,hb:0
    1.5,-,-,-,1/16,st;tt
    2,0,-,-,1/4,bn2
```

(`-` in string/fret marks chordless/notation notes.)

## 4. Measure headers

Typed rows, one key each, only emitted when different from inherited state:
`time:4/4`, `tempo:96`, `rep:o|c|a` (open/close/alternative), `marker:text`,
`clef:std|tab|bass...`, `key:sig` (circle-of-fifths position), `feel:triplet|dotted`.

## 5. Text-like content

### 5.1 Score texts (non-lyric)
`stext: m.b.text` lines under measure blocks.

### 5.2 Tab/song texts (annotations attached globally)
`ann:` rows keyed to measure.beat, colored.

### 5.3 Lyrics (explicit anchors per ruling #2)
`l:` rows: `l: m.beat[.sub],voice,text[,verse|choro][,color]`
- Anchor triple identifies the attachment point independently of note existence.
- Legacy loose attachments import as best-effort computed anchors, flagged
  `legacy:1` so round-trips remain lossless even when anchor guessing was approximate.

## 6. Binaries

- `bins:` rows: `ref:<name> -> <file>` (external sidecar named `<stem>.tgs.bin/<name>`)
  or `b64:<payload>` when the raw bytes are <= 100 characters... i.e. <= 100 BYTES of
  decoded data (writer checks decoded size, emits inline base64 otherwise via sidecar).
- References by name; multiple documents may reference the same sidecar file once.

## 7. Versioning & compatibility

- First line pins major version (`!tgs 1`). Minor additions must be backward-readable
  (unknown-key preservation covers this). Writers never bump major silently.
- Reader rejects `!tgs` versions > its own supported major with a clear error.

## 8. Writer guarantees (diff contract)

1. Deterministic: same model => byte-identical output (stable iteration everywhere).
2. Minimal churn: editing one entity changes exactly one line (or adds/removes one row).
3. No reordering across saves unless the user reordered entities in-app.
4. Defaults omitted; adding a field with default value writes nothing.

## 8a. Implementation notes (current reader/writer deviations)

The reference implementation (`desktop/TuxGuitar-tgs`, `TgsSongWriter`/`TgsSongReader`)
differs from the sketch above in these concrete points:

- Measure header parts are comma-joined onto the `meas<n>:` line itself (no separate
  `hdr{n}` rows): `time:`, `tempo:<USQ>`, `rep:o`, `rep:c<n>`, `marker:`, `feel:t<n>`,
  `key:<circle-of-fifths int>`, `clef:<int>` (TGMeasure clef constants, e.g. 2 = bass;
  emitted only when != treble default).
- Tempo values are microseconds-per-quarter (`TGTempo.getInUSQ()`), emitted sparsely;
  the reader carries the last declared tempo forward to measures without one.
- Note-row position cell is decimal quarters from the measure start, fraction digits
  per-mille of a quarter (rounded, not truncated).
- Velocity rides in the `eff` cell as `v<n>` (MIDI velocity int), emitted only when
  != `TGVelocities.DEFAULT`. Harmonics always carry both fields: `hb:<type>:<data>`
  (TYPE_NATURAL is 1, and natural harmonics use data as a frequency-table index).
- Beat annotation text (`TGBeat.getText()`) is a dedicated row inside the notes block:
  `<pos>,-1,-,-,-,tx:<text>`; the CSV quoting rules apply to the payload.
- Track lyrics (`TGTrack.getLyrics()`, raw syllable string + start offset) are stored
  as one track-scoped line: `lyr:<from>,<raw>` with the raw string CSV-quoted.
- Track capo/open-position offset is the track prop `off:<n>`, emitted only when != 0.
- Measure markers are emitted whenever a marker object exists, including empty titles
  (an unnamed marker still renders as a rehearsal mark in MusicXML).
- Pure-rest beats are single rows with `-` string/value cells carrying the duration
  (as specified in §2); the reader marks such voices non-empty so that downstream
  normalization (`updatePreciseStart`) does not discard the beat.
- Quoting escapes `\n` AND `\r` as two-character sequences inside quoted cells (a bare
  CR would otherwise terminate the physical line at read time); `split()` decodes both
  for quoted cells only, so literal backslash sequences in unquoted cells survive.
- Values consumed after `TgsGrammar.split()` must not be passed through another
  unquote/trim pass — split already resolves quoting, and trimming would eat
  meaningful whitespace inside values such as `"Lead "` or marker `"- "`.
- Cells containing `#` are quoted by the writer (`#` is the comment marker);
  the reader strips comments only OUTSIDE quoted cells, so values like `F#m`
  survive intact.
- Volta / alternate endings are the measure header part `alt:<bitmask>`
  (int bitmask: bit N set = ending N+1 active), emitted only when != 0 and
  restored via `TGMeasureHeader.setRepeatAlternative()` — the exact field
  MusicXML `<ending>` barlines are generated from.
- Song-level channel registry: one `chan:` line per channel BEFORE the track
  blocks, in iteration order: `chan:<id>,<bank>,<prog>,<vol>,<pan>,"name"[,k=v]...`
  where trailing `k=v` cells are channel parameters. It includes channels no
  track references (orphans): GMChannelRouterConfigurator assigns MIDI channels
  by walking the full channel list, so dropping orphans shifts every later
  assignment. Track-level `chan/bank/prog/...` props remain for readability and
  backward compatibility; the reader creates registry channels first (same
  order/membership as the source song) and track props then only decorate them.

Verified 2026-12-27: for the 13-song "01 Freshman" album (plus duplicates, 39 inputs),
MusicXML exported directly from `.tg` and MusicXML exported after `.tg -> .tgs -> read`
round-trip are byte-identical (`TgsBatchConverter -R`). Full-bookbook run (446 songs)
verified same day: see commit history for the diff-count trajectory (135 → 0 content diffs).

## 9. Round-trip test plan

- Golden fixtures: his band's `.tg` songbook converted twice (.tg -> .tgs -> .tg') and
  diffed at model level (TGFactory field walk), expecting zero deltas.
- Fuzz: random mutations of .tgs text within grammar constraints must not crash reader.
- Byte-stability: serialize(parse(serialize(x))) == serialize(x).