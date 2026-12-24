# Design Note: "Virtual MIDI Device Output" Extension

Status: draft for review (2026-12-24). Tracked as task SeppoPakonen/TuxGuitar/1/3 (investigation done).

## Goal

Let TuxGuitar send each track (or one merged stream) out as system-wide virtual MIDI
devices/ports, so external DAWs (Cubase, Reaper, Ardour, qtractor, ...) can receive
per-track MIDI and generate the sounds themselves. The connection must also convey tempo
(MIDI clock) so the DAW can lock to TuxGuitar playback.

## Use case

- Play high-quality instrument sounds from advanced DAW softeners while tabbing/editing in TuxGuitar.
- Replace internal synth rendering with a preferred hardware/software rack.
- Give the DAW a sync reference (MIDI clock / ALSA transport) instead of audio from TuxGuitar.

## Current architecture (verified against source, 2026-12-24)

- MIDI output is pluggable through `app.tuxguitar.player.base.MidiOutputPortProvider`
  (`listPorts()` returns `MidiOutputPort`s; user picks one in audio settings).
- Existing backends:
  - `desktop/TuxGuitar-alsa`: native JNI over the ALSA sequencer API
    (`snd_seq_open(..., SND_SEQ_OPEN_DUPLEX)` in its JNI layer). TuxGuitar is already a
    full ALSA seq client; all system seq destinations appear in its port list.
  - `desktop/TuxGuitar-jsa`: generic backend via `javax.sound.midi`
    (`MidiSystem.getMidiDeviceInfo()`).
  - `desktop/TuxGuitar-jack`: JACK audio backend that already handles "8 bit raw midi"
    JACK-MIDI event types internally for its GM synthesizer path.
  - `desktop/TuxGuitar-AudioUnit`: macOS CoreMIDI precedent (input side).
- Native modules live under `desktop/build-scripts/native-modules/*-linux` with their own
  JNI `.c` sources and ant/antrun compile steps (see tuxguitar-alsa-linux/pom.xml).

## Proposed design

New plugin module `TuxGuitar-virtualmidi` implementing `MidiOutputPortProvider`, plus one
small native helper per platform. Two routing modes offered as options:

1. **Single multi-channel device** (default): one virtual device exposing all tracks on
   different MIDI channels. Drums conventionally on channel 10 (multiple drum channels
   supported if a track map asks for it). Cheapest to implement; one clock stream.
2. **Per-track devices**: one named virtual port per track ("TuxGuitar - <track name>",
   capped or configurable), each emitting only that track's events. Cheap once the native
   layer can register N ports.

Both modes emit timing info:
- Standard MIDI clock (0xF8 ticks, 24 PPQN) + song position pointer where useful.
- On ALSA additionally proper ALSA transport events so ALSA-aware DAWs get real
  transport control (start/stop/continue, bar/beat positions).

### Platform strategy

| OS | Mechanism | Effort | Notes |
|----|-----------|--------|-------|
| Linux | Multiple named ALSA seq client ports via libasound (extend the TuxGuitar-alsa JNI pattern); optional JACK-MIDI output ports when a jack server runs | Low–medium | Confirmed: snd_seq stack is live on dev machine (`aseqdump -l` works). DAWs see seq ports natively. |
| macOS | CoreMIDI virtual source endpoints created programmatically (no IAC bus setup needed) | Medium | Precedent exists in TuxGuitar-AudioUnit JNI. Phase 2. |
| Windows | Microsoft MIDI Services (`Windows.Devices.Midi2`, WinRT): apps can create virtual device endpoints in userspace — no kernel driver. Small C++/WinRT bridge component still needed for the JVM. | Medium | See next section. Phase 2–3 depending on target Windows versions. |

### Windows: Microsoft MIDI Services (no kernel driver needed)

Verified against microsoft.github.io/MIDI (overview + sdk-overview + best-practices,
2026-12-24): the new Windows MIDI Services stack replumbs legacy WinMM through
`midisrv.exe` and exposes a WinRT API (`Windows.Devices.Midi2`) whose SDK explicitly
supports **"creating virtual device apps"** in userspace — **no kernel driver required**.
Virtual-cable functionality that used to mean third-party drivers (loopMIDI et al.) now
exists as built-in transport plugins inside the service (BLOOP basic loopback, LOOP, and
the APP device-app transport; BLOOP is described as "working like existing third-party
loopback solutions"). A planned virtual patch bay/router may simplify routing further.

Integration shape for TuxGuitar (JVM):

1. **Small C++/WinRT helper process** (this is the "small C/C++ program" Seppo proposed —
   just without any driver): hosts the virtual endpoints via `Windows.Devices.Midi2`
   (one multi-channel endpoint, or N named per-track endpoints), receives MIDI events +
   clock from the JVM over a local IPC channel (named pipe / stdin-stdout), forwards them
   via the fast send paths (`IMemoryBuffer` / single-word sends per best-practices page;
   avoid strongly-typed `IMidiMessage` allocations).
2. Device discovery on the Windows side uses `MidiEndpointDeviceWatcher` on a background
   thread; no restart needed when our endpoints appear.
3. Show UMP group numbers (1–16), not indices; exclude diagnostic loopback endpoints from
   the UI.

Availability caveat: MIDI Services ships in parts — in-box MIDI 1.0 plumbing plus
separately-installed MIDI 2.0 components that were in preview as of late 2026. Exact
inbox OS build requirements were not stated on the fetched pages; confirm before
promising "works out of the box". Fallback ladder for old/unsupported Windows stays:
document-and-rely on loopMIDI/rtpMIDI (zero code), which remains the MVP-safe default.
The kernel-driver route (own WDM streaming driver) is retired from consideration.

## UI integration sketch

- New entry in the player/audio settings device list (existing MidiOutputPortProvider
  wiring makes this nearly free), e.g. provider "TuxGuitar Virtual MIDI".
- Mode selector: "Multi-channel (all tracks)" vs "One device per track".
- Channel map preview dialog reusing existing track-color/channel conventions.

## MVP scope proposal (Linux first)

1. `TuxGuitar-virtualmidi` Java module + provider implementation.
2. Native ALSA seq multi-port registration (extend alsa JNI patterns into a new
   native-module directory `tuxguitar-virtualmidi-linux`).
3. Clock emission (0xF8 + ALSA transport) during playback.
4. Settings UI entries for mode and per-track enable.
5. Manual test matrix: Ardour/qtractor ingest, cubase-style multichannel capture via
   a recording track, drums-on-ch10 sanity check.

macOS CoreMIDI variant afterwards; Windows per the option ladder above.

## Open questions

- Should per-track ports be dynamic (appear/disappear as tracks change) or fixed at
  startup? Suggest fixed-at-playback-start to avoid seq client churn.
- Tempo changes mid-song: clock derives from current tempo continuously — verify DAWs
  resync correctly rather than latching at first value.
- Interaction with JACK: if both ALSA and JACK backends active, prefer exposing JACK-MIDI
  ports when jackd runs, fall back to ALSA seq otherwise.
- Naming/locale of per-track port names (use track names verbatim; sanitize separators).