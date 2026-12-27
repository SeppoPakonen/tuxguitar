# TuxGuitar AutoQC

Mechanical, read-only quality control for songs open in the editor: category
classification plus per-category rule-pack checks, exposed both as an MCP tool
and as a Tools-menu window. Built for curating large tab collections where
every file needs the same verdicts an agent would apply by hand - but run
inside the editor, on the real model, with no export/import round trips.

## Categories

Fixed set (`app.tuxguitar.autoqc.classify.TGCategory`):

- **band**: rock / metal / pop / jazz / hiphop-rap / acoustic band
- **classic** (classical/orchestral)
- **choir/acapella**
- **lessons**: guitar / bass / drums / piano

Classification is additive scoring over extracted signals (track roles from
name/channel/GM program, distortion & palm-mute & tremolo-picking techniques,
BPM, drum presence, lyrics coverage, filename/title keyword hits in Finnish
and English). Each result carries a confidence value and a human-readable
rationale list; a single weak signal can never claim certainty (confidence is
scaled by the number of corroborating signals).

The optional *source hint* - the bound file path when a song came from disk -
feeds keyword signals such as "exercise" that often live only in the filename.

## Rule packs

Each pack decides its own applicability (`TGQCPack.matches`) and emits findings
with severity `fail` / `warn` / `info`, an optional `fixHint` naming the MCP
tool that can act on it, and raw metric values:

| Pack | Applies to | Core checks |
|---|---|---|
| `band` | multi-track songs with vocals/drums | required roles, harmony consonance, rhythm sync, drum variety, data quality, tempo present |
| `drums-only` | percussion without pitched content | length, pattern variety, dynamics, structure, tempo present |
| `lessons` | single pitched instrument or lesson keywords | support instruments, meter consistency, gaps, bar repetition, technique marks used once, tempo present |

Score = `100 - 20*fails - 8*warns`, clamped to 0..100. Grades: >= 80 good,
>= 60 ok, otherwise poor.

## Lua scripting layer

Every matching pack additionally runs Lua scripts loaded from the classpath
(`/qc/<packId>.lua` in the plugin jar). User overrides can replace a bundled
script without rebuilding:

```
-Dtuxguitar.autoqc.scriptDir=/path/to/dir   # dir/<packId>.lua wins over bundled
```

Scripts see a sandboxed facade (`qc.title()`, `qc.tracks()`, `qc.notes(n)`,
`qc.metrics.consonance(a,b)`, ...) and add findings via
`report(severity, id, message)`. Dangerous globals (`os`, `io`, `require`,
`java`, `debug`, ...) are removed from the Lua environment.

## Interfaces

### MCP tool `auto_qc_song`

Runs classification + all matching packs over the open song and returns the
full report map: `{category, confidence, rationale[], score, grade, packs[],
checks[{id, pack, severity, message, fixHint, metric}]}`. Read-only; the
agent applies fixes separately through the action tools named in each
finding's `fixHint`. This makes batch evaluation over a large library a
matter of `open_song` + `auto_qc_song` per file.

### Tools menu window "Auto Quality Control"

Opens via the Tools menu entry (Tools > Auto Quality Control). Shows:

- **Quality tab**: score/grade, editable category field (curators can correct
  a misclassification; v1 treats the edit as an annotation - pack selection
  stays mechanical), confidence, active packs, duration, signal rationale.
- **Findings tab**: every check with severity tag, pack, message and fixHint.
- **Auto-refresh checkbox**: re-runs the analysis automatically 10 seconds
  after the last document-modifying action (exact change detection via the
  action system's modifier-action list; setting persisted in the
  `tuxguitar-autoqc` config module under key `autoRefresh`).
- **Run now** button for manual refresh.

Strings resolve through the plugin's `share/lang/messages*.properties`
(English default + Finnish).

## Module layout

```
desktop/TuxGuitar-autoqc/
  src/app/tuxguitar/autoqc/
    TGQCSongView.java        read-only normalized view of the song
    TGAutoQCEngine.java      entry point: classify + packs + scripts + score
    AutoQCReport.java        result object, JSON serialization
    classify/                TGCategory, TGAutoQCClassifier
    metrics/                 TGQCMetrics (music), TGQCTextSignals (keywords)
    packs/                   TGQCPack, BandPack, DrumsOnlyPack, LessonsPack
    script/                  QCScriptEngine seam, TGLuaScriptEngine (LuaJ)
    gui/                     TGAutoQCPlugin, TGAutoQCWindow
  share/qc/band.lua          bundled Lua script example
  share/lang/                i18n bundles
```

The Maven shade plugin bundles LuaJ (~650 kB) into the plugin jar so the
distribution ships no extra third-party file. The module is part of the
linux-swt reactor and copied into `share/plugins` by the assembly.

## Limitations / next steps

- Pack coverage is MVP: three packs. More category-specific packs (jazz,
  choir, classic detail rules) slot in without touching existing code.
- The editable category field does not yet feed back into pack selection or
  exported metadata; it is a curation annotation.
- Only `band.lua` is bundled; `drums-only` and `lessons` scripts are empty
  slots ready to fill.
- Batch evaluation across a library is agent-driven today (one open + auto_qc
  per song); a native batch queue is a possible follow-up.