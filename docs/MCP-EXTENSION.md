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
`dynamics` attribute, and absolute pitch as a fallback source for string+fret on
foreign files without tab notation. The two-staff duplication our writer emits is
merged per (tick, voice) with the tablature pass winning, since it carries explicit
fret/string data.

Known v1 limits (also stated in the tool description):
- one voice per measure; multi-voice input is rejected with an error, not flattened
- NOT imported (existing track state is kept): lyrics, tempo, markers, repeats,
  key/time/clef attributes, articulations, bends, harmonics and other effects -
  replacing measures therefore resets effects inside the replaced range
- measures must already exist on the track (numbers outside the track's range are
  rejected); inserting/removing measures stays a GUI/milestone-3 concern
- ties crossing the edge of the replaced range produce warnings, not fixes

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

## Roadmap

- Milestone 2: DONE - partial MusicXML reader + `export_measures_musicxml` /
  `replace_measures_from_musicxml` (see above).
- Milestone 3: multi-voice measure layering on import, effect import (bends,
  harmonics, articulations, tremolo/picking), lyric alignment across replaced
  ranges, note add/delete/chord tools, tempo & marker editing, file open/save/export
  tools, tuplet durations in `set_note_duration`, hardening + resource-bundle menu
  label.