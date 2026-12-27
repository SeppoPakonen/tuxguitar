# MCP Extension (TuxGuitar-mcp)

Embedder MCP (Model Context Protocol) server in the running TuxGuitar desktop app,
exposing editor-level song operations as MCP tools so AI agents can inspect and edit
the open song directly - focus/tracks/durations/lyrics - with every mutation routed
through the normal action system (locking, undo buffer, UI refresh behave exactly
like human edits).

Module: `desktop/TuxGuitar-mcp` (plugin id `tuxguitar-mcp`, registered like any other
plugin via `META-INF/services/app.tuxguitar.util.plugin.TGPlugin`; built by the
linux-swt flavor reactor).

## Security model (read first)

- The endpoint binds to **127.0.0.1 only**. Any local process that can reach the port
  gains full control of the running editor (read AND write, no authentication in v1).
- The server is **off by default**. Enabling is an explicit, persisted decision:
  - Tools menu → "MCP server (toggle)" starts/stops immediately, or
  - config file `~/.config/tuxguitar/config/plugins/tuxguitar-mcp.cfg`:
    ```properties
    enabled=true
    port=23456
    ```
    (read at startup; toggle writes this file too)
- Disable again when not actively agent-driving; the toggle is one click.

## Client configuration

Point any MCP client at the streamable-HTTP endpoint `http://127.0.0.1:23456/mcp`.
Qwen Code (`~/.qwen/settings.json`):

```json
{
  "mcpServers": {
    "tuxguitar": {
      "url": "http://127.0.0.1:23456/mcp"
    }
  }
}
```

Protocol surface implemented (JSON-RPC 2.0 over plain JSON responses, no SSE, stateless):
`initialize` (echoes the client's protocolVersion), `notifications/*` (accepted, 202),
`ping`, `tools/list`, `tools/call`, empty `resources/list` / `prompts/list`. Anything
else returns a clean `-32601`. Requests are serialized (single-threaded executor)
because every tool call ultimately touches the song model on the UI thread.

## Tools (v1, milestone 1)

Introspection:
- `mcp_status` - server running/port/enabled preference (no song needed)
- `get_song_info` - title/author/etc., track count, max measure number
- `list_tracks` - per track: number, name, channel (id/bank/program/volume/balance),
  mute/solo/percussion, capo, max fret, string tunings, measure count, lyricFrom
- `get_caret` - current editor focus (track/measure/string/position)
- `get_measure` - full structured dump of one measure: header state + beats/voices/
  notes (string, fret, duration, velocity, tie, effects incl. bends/harmonics/graces)
  + beat texts; positions in quarters from measure start
- `get_lyrics` - syllable list mapped onto beats using the exact rule MusicXML export
  uses: syllable n = n-th NON-REST beat counted from the track's `from` measure;
  leftovers reported with `matched:false`

Navigation (undoable selection changes):
- `focus_track`, `move_caret` (track/measure/beat/string, keepSelection option)

History:
- `undo`, `redo` - the real Ctrl+Z/Ctrl+Y action buffer; recovers from bad tool calls.
  NOTE: `set_track_flag` mutates the model directly and is NOT undoable.

Editing (undoable, via actions):
- `set_track_channel` - volume/balance/program/bank/instrumentName, any subset
- `set_note_duration` - one voice of one beat; syntax `1/n` (+dots) or word aliases;
  triplets not yet supported
- `set_lyric_syllable` / `insert_lyric_syllable` / `remove_lyric_syllable` - explicit
  0-based token indices (this is the "weak lyric-to-note mapping" fix: agents address
  syllables positionally instead of guessing note alignment)

## MusicXML round trip (milestone 2)

The core agent workflow - read a bar, edit it, send it back - is covered by two tools:

- `export_measures_musicxml(track, measureFrom?, measureTo?)` - runs the regular
  MusicXMLWriter over the song, then filters the document down to one part
  (`P<trackNumber>`) and the requested measure range. Original measure numbers are
  preserved so the same document feeds straight back into the replace tool. A
  `<divisions>` element is guaranteed on the first remaining measure (the writer only
  emits it inside measure 1).
- `replace_measures_from_musicxml(track, musicxml)` - parses the document (exactly one
  part expected) and replaces every `<measure number=N>` that exists on the track.
  The whole operation is ONE atomic undoable step: it runs as a lazily registered
  first-class action (`action.mcp.replace-measures`) wired into the app's update and
  undoable-controller maps, with per-measure before/after snapshots
  (`TGUndoableMeasureGeneric`). All validation happens before any mutation; failures
  come back as an actionable list and leave the model untouched.

What the import understands: notes, rests, durations from `<type>` + dots +
`<time-modification>` (triplets included), chords, ties (`tie start/stop` -> the
receiver's `tiedNote` flag; TG derives ties from adjacency), technical fret/string
positions (exact - no re-allocation when present), velocities via the note
`dynamics` attribute, absolute pitch as a fallback source for string+fret on
foreign files without tab notation, note effects (see below) and beat-level
lyrics. The two-staff duplication our writer emits is merged per (tick, voice)
with the tablature pass winning, since it carries explicit fret/string data -
lyrics are collected from whichever pass carries them (our writer attaches them
to the staff-1 pass only).

Known v1 limits (also stated in the tool description):
- tempo, markers, repeats and key/time/clef attributes are NOT imported
  (existing track state is kept); so are pick strokes, graces, trills and
  tremolo effects, which our writer does not emit either
- measures must already exist on the track (numbers outside the track's range are
  rejected); inserting/removing measures stays a GUI/milestone-3 concern
- ties crossing the edge of the replaced range produce warnings, not fixes
- multi-voice input IS supported now: up to TGBeat.MAX_VOICES (2) voices per beat
  land as a real layered measure; layer voices at one position with MusicXML
  `<backup>`/`<forward>` (back-to-back notes are sequential in time and get
  rejected when they overflow the measure); every voice present must tile the
  measure exactly (partial tiling would leave silent holes - it is rejected with
  an actionable message instead). `<technical>` (fret/string) is read from both
  the standard direct-child-of-note placement and our writer's nested-under-notations
  form; without it, pitch falls back to a lowest-fret string mapping.

Error contract: tools never break the protocol; failures come back as
`{isError:true, content:[{type:"text", text:"..."}]}` with actionable messages
(available tools/numbers/ranges listed inline).

## Implementation notes

- Threading: HTTP worker threads hop to the SWT UI thread via `TGSynchronizer` +
  latch (20 s timeout); already-on-UI execution runs inline.
- All edits go through `TGActionProcessor` with the documented context attributes,
  so `TGActionConfigMap` update controllers fire refreshes automatically.
- Zero new dependencies: the JSON parser/writer (`MCPJson`) and the HTTP server
  (JDK `com.sun.net.httpserver`) are hand-rolled/built-in, keeping offline builds intact.
- Lyric edits rebuild the whole space-separated token string and commit via
  `action.track.set-lyric`; whitespace layout inside the raw string is normalized to
  single spaces (inherent to TGLyric's model, same as the GUI editor's behavior).
- Milestone 2 added a provided-scope dependency on `tuxguitar-musicxml` (reuse of
  MusicXMLWriter for export; the reader is hand-rolled DOM code in the mcp module,
  zero new third-party dependencies).
- Measure replacement constructs beats the same way the GP importers do (factory
  beats with cumulative starts, `voice.addNote`, direct `measure.addBeat`) but sets
  `preciseStart` manually: `updateBeatsPreciseStart()` DELETES beats whose voices are
  all empty, which would collapse any measure beginning with a rest. Per-voice
  duration sums are validated against `header.getLength()` before anything mutates.

## Note/composition/file tools (milestone 3, batch A)

30 tools total after this batch. New groups:

- **Note operations** - `set_note_velocity(track, measure, beat, string, velocity[, fret, voice])`,
  `delete_note(...)` and `insert_chord(track, measure, beat, frets{...}[, voice, velocity])`.
  All address a single note by track/measure/1-based-beat/string with optional `fret`
  and `voice` disambiguation; ambiguous or missing matches come back as errors naming
  the candidates. Chords accept `-1` for muted strings.
- **Composition** - `list_tempo_changes`, `set_tempo(measure, bpm, base?, dotted?)`
  (`base` = the note value the bpm refers to, e.g. half; conversion is exact),
  `list_markers`, `set_marker(measure, title, color?)` and `remove_marker(measure)`.
- **Files** - `save_song(path?, overwrite?)` (path omitted = current file; refuses to
  silently clobber an existing target when `overwrite:false`), `open_song(path)`
  (opens in a new tab and focuses it), `list_file_formats`.
- **Tuplets** - `set_note_duration` now accepts ` t:enters:times` suffixes
  (`1/8 t:3:2`), restricted to the ratios TuxGuitar's own division menu offers.
  Because a lone tuplet often leaves a gap no normal duration can fill, tuplet edits
  are applied through the free-edition code path instead of being rejected by the
  measure-sum validation; undo/redo restores them exactly.
- **Effects** - `set_note_effect(track, measure, beat, string[, fret, voice], effect, value)`
  sets one note effect deterministically (the GUI's toggle actions invert state from
  selections and are unsuitable for agents). Boolean effects: palm_mute, staccato,
  let_ring, ghost_note, hammer, slide, vibrato, tapping, slapping, popping, fade_in,
  accentuated, heavy_accentuated, dead_note; typed: harmonic = none/natural/artificial/
  tapped/pinch/semi. Runs as a lazily registered first-class action
  (`action.mcp.set-note-effect`, same wiring pattern as the replace-measures action)
  so each change is one atomic Ctrl+Z step; `get_measure` dumps active effects per note.

Action-wiring gotcha found here: `TGSetDurationAction` is registered with the
beat-range undoable controller, which requires `ATTRIBUTE_BEAT_RANGE` - without it
the pre-execution listener throws before the action body runs and the call fails
SILENTLY (ok response, no change). The tool passes `TGBeatRange.single(beat)`.
Always check a target action's registration controllers for required attributes.

## Effect import, lyric realignment & hardening (milestone 3, final batch)

- **Effects through `replace_measures_from_musicxml`** - the set our writer emits
  round-trips now: `<articulations>` staccato/accent/strong-accent, `<technical>`
  hammer-on (any type marks the note), tap, harmonic (`natural`/`artificial` ->
  TGEffectHarmonic TYPE_NATURAL/TYPE_ARTIFICIAL; tapped/pinch/semi are not
  distinguishable in MusicXML and collapse to artificial on export) and bends.
  Bend values convert half-semitones (`<bend-alter>`) x2 into TG quarter-semitones,
  clamped to +/-TGEffectBend.MAX_VALUE_LENGTH; MusicXML carries no per-point timing
  for the flattened output, so point positions are spread evenly across the note
  (a lone `<pre-bend/>` starts bent at position 0). Application order is deterministic
  because TG clears incompatible effects on set: articulations first, typed bend
  LAST, so a bend wins over a hammer-on when both appear. `<technical>` and
  `<lyric>` are accepted as direct children of `<note>` and (for technical) nested
  under `<notations>`.
- **Lyric realignment** - TGLyric is purely positional (token n = n-th non-rest beat
  from the track's `from` measure), so replacing measures with a different beat count
  would silently shift every later syllable. The replace tool now plans a realignment
  against the PRE-replacement layout and reports it in the result field `lyrics`:
  - `not-in-document` - no `<lyric>` anywhere; the existing line is kept untouched.
  - `imported` - the track had no lyrics but the document does: a fresh line starts
    at the first replaced measure.
  - `realigned` - contiguous replaced range starting at/after `from`: tokens before
    the range are kept, the range's tokens come from the document (one per non-rest
    beat, melisma `syllabic=begin/middle` re-appends TG's `-` suffix), everything
    after shifts as a block.
  - `unchanged` - imported tokens equal the current layout; nothing is committed.
  - `skipped` + warning - non-contiguous range, range starting before `from`, a
    non-rest beat without lyric text, or whitespace inside a lyric token (TGLyric's
    space-separated model cannot represent those). The replacement itself still goes
    through; only the lyric line is left alone.
  The commit runs as a separate `TGSetTrackLyricsAction` step AFTER the successful
  replacement, so undoing a lyric-changing replacement takes two Ctrl+Z presses.
- **Hardening** - XML parsing enables JAXP secure processing (caps entity expansion;
  DOCTYPE stays allowed because our own writer emits one), on top of the existing
  loopback-only bind, 2 MiB request-body cap, POST-only endpoint and serialized
  single-thread handling.
- **Resource-bundle menu label** - the Tools-menu toggle now returns the resource key
  `mcp.server-toggle` resolved through the app's message bundles instead of a hardcoded
  English literal; the plugin ships `share/lang/messages.properties` (en) and
  `messages_fi.properties` (fi). Returning a literal previously logged a
  "Message ... not found" warning on every menu rebuild.

## Roadmap

- Milestone 2: DONE - partial MusicXML reader + `export_measures_musicxml` /
  `replace_measures_from_musicxml` (see above).
- Milestone 3: COMPLETE. Batch A - note add/delete/chord tools, tempo & marker
  editing, file open/save tools, tuplet durations in `set_note_duration`.
  Batch B - deterministic `set_note_effect` (custom first-class action).
  Batch C - multi-voice layering in `replace_measures_from_musicxml` (2 voices,
  backup/forward choreography, exact per-voice tiling validated post-loop,
  `<technical>` accepted in both placements). Final batch - MusicXML effect import,
  lyric realignment/import across replaced ranges, XML secure-processing hardening,
  resource-bundle menu label. Tool count: 30.