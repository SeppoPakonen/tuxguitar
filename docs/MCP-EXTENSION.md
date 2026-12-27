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

## Roadmap

- Milestone 2: partial MusicXML READER (the repo currently has writers only) +
  `export_measures_musicxml` / `replace_measures_from_musicxml` tools - the
  "read a bar, edit it, send it back" workflow. Scope: the partwise subset our own
  writer serializes (notes/durations/frets/ties/lyrics/time/key within a measure range).
- Milestone 3: note add/delete/chords, tempo & marker editing, file open/save/export
  tools, tuplet durations, hardening + resource-bundle menu label.