package app.tuxguitar.mcp;

import app.tuxguitar.action.TGActionContext;
import app.tuxguitar.action.TGActionManager;
import app.tuxguitar.app.action.TGActionAdapterManager;
import app.tuxguitar.app.action.listener.cache.controller.TGUpdateSongController;
import app.tuxguitar.document.TGDocumentContextAttributes;
import app.tuxguitar.editor.action.TGActionBase;
import app.tuxguitar.editor.undo.TGCannotRedoException;
import app.tuxguitar.editor.undo.TGCannotUndoException;
import app.tuxguitar.editor.undo.TGUndoableActionController;
import app.tuxguitar.editor.undo.TGUndoableEdit;
import app.tuxguitar.editor.undo.impl.TGUndoableEditBase;
import app.tuxguitar.editor.undo.impl.measure.TGUndoableMeasureGeneric;
import app.tuxguitar.song.factory.TGFactory;
import app.tuxguitar.song.managers.TGMeasureManager;
import app.tuxguitar.song.managers.TGSongManager;
import app.tuxguitar.song.managers.TGTrackManager;
import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGDuration;
import app.tuxguitar.song.models.TGMeasure;
import app.tuxguitar.song.models.TGNote;
import app.tuxguitar.song.models.TGNoteEffect;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGTrack;
import app.tuxguitar.song.models.TGVelocities;
import app.tuxguitar.song.models.TGVoice;
import app.tuxguitar.song.models.effects.TGEffectBend;
import app.tuxguitar.song.models.effects.TGEffectHarmonic;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.singleton.TGSingletonFactory;
import app.tuxguitar.util.singleton.TGSingletonUtil;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Replaces the note content of existing measures with data parsed from
 * MusicXML (see MusicXmlImporter). Runs as a first-class action so the
 * standard machinery applies: registered lazily into TGActionManager plus
 * the app's update/undoable listener maps, which makes every replacement a
 * single atomic Ctrl+Z step built from per-measure before/after snapshots
 * (TGUndoableMeasureGeneric), refreshed like a song-level edit.
 *
 * Validation happens up front and mutates nothing on failure: collected
 * problems are appended to the ATTRIBUTE_ERRORS list the caller supplies.
 * Beat construction mirrors the GP importer pattern (factory beats with
 * cumulative QUARTER_TIME-tick starts, voice.addNote, direct measure.addBeat);
 * beat preciseStarts are accumulated manually (the manager's own recompute would
 * drop interior rests and realign the first beat), followed by tie fixing.
 *
 * Voice handling: up to TGBeat.MAX_VOICES (2) voices per beat are imported as a
 * real layered measure - each voice keeps its own durations and the beat advances
 * by the longest voice. Every voice present must tile the measure exactly; voices
 * beyond the limit or timelines overflowing the measure end are rejected with an
 * actionable error rather than silently flattened.
 *
 * Note effects (articulations, hammer-ons, taps, harmonics, bends) carried by the
 * MusicXML are applied to the constructed notes; see applyNoteEffects for the
 * precedence rules when incompatible effects collide.
 */
public class TGMCPReplaceMeasuresAction extends TGActionBase {

	public static final String NAME = "action.mcp.replace-measures";
	public static final String ATTRIBUTE_MEASURES = "mcp.parsedMeasures";
	public static final String ATTRIBUTE_ERRORS = "mcp.errors";

	private static final int MAX_SANITY_FRET = 99;

	private static final Map<String, Integer> TYPE_VALUES = new LinkedHashMap<String, Integer>();

	public TGMCPReplaceMeasuresAction(TGContext context, String name) {
		super(context, name);
	}

	static {
		TYPE_VALUES.put("whole", Integer.valueOf(TGDuration.WHOLE));
		TYPE_VALUES.put("half", Integer.valueOf(TGDuration.HALF));
		TYPE_VALUES.put("quarter", Integer.valueOf(TGDuration.QUARTER));
		TYPE_VALUES.put("eighth", Integer.valueOf(TGDuration.EIGHTH));
		TYPE_VALUES.put("16th", Integer.valueOf(TGDuration.SIXTEENTH));
		TYPE_VALUES.put("sixteenth", Integer.valueOf(TGDuration.SIXTEENTH));
		TYPE_VALUES.put("32nd", Integer.valueOf(TGDuration.THIRTY_SECOND));
		TYPE_VALUES.put("thirty-second", Integer.valueOf(TGDuration.THIRTY_SECOND));
		TYPE_VALUES.put("64th", Integer.valueOf(TGDuration.SIXTY_FOURTH));
		TYPE_VALUES.put("sixty-fourth", Integer.valueOf(TGDuration.SIXTY_FOURTH));
	}

	private static volatile boolean installed;

	/** Idempotent; must run once the desktop app's action adapters exist (i.e. after startup). */
	public static synchronized void install(TGContext context) {
		if(installed){
			return;
		}
		TGActionManager.getInstance(context).mapAction(NAME, new TGMCPReplaceMeasuresAction(context, NAME));
		TGActionAdapterManager adapter = TGSingletonUtil.getInstance(context, TGActionAdapterManager.class.getName(), new TGSingletonFactory<TGActionAdapterManager>(){
			public TGActionAdapterManager createInstance(TGContext ctx){
				throw new IllegalStateException("the desktop action adapters are not initialized");
			}
		});
		adapter.getUpdatableActionListener().getControllers().set(NAME, new TGUpdateSongController());
		adapter.getUndoableActionListener().getControllers().set(NAME, new ReplaceMeasuresUndoController());
		adapter.getDocumentModifierListener().addActionId(NAME);
		installed = true;
	}

	// ---------------------------------------------------------------- planning model

	private static class PlannedSlot {
		int string;
		int fret;
		Integer velocity;
		boolean tieStop;
		boolean staccato;
		boolean accent;
		boolean strongAccent;
		boolean hammer;
		boolean tapping;
		String harmonic;
		List<Double> bendAlters;
		boolean bendPreBend;
	}

	private static class PlannedVoiceContent {
		int voiceIndex;
		TGDuration duration;
		boolean rest;
		List<PlannedSlot> slots = new ArrayList<PlannedSlot>();
	}

	private static class PlannedBeat {
		long advanceTicks;
		long advancePrecise;
		List<PlannedVoiceContent> contents = new ArrayList<PlannedVoiceContent>();
	}

	// ---------------------------------------------------------------- execution

	@SuppressWarnings("unchecked")
	protected void processAction(TGActionContext context) {
		TGTrack track = (TGTrack)context.getAttribute(TGDocumentContextAttributes.ATTRIBUTE_TRACK);
		List<MusicXmlImporter.ParsedMeasure> parsed = (List<MusicXmlImporter.ParsedMeasure>)context.getAttribute(ATTRIBUTE_MEASURES);
		List<String> errors = (List<String>)context.getAttribute(ATTRIBUTE_ERRORS);
		if(track == null || parsed == null || parsed.isEmpty()){
			errors.add("missing track or parsed measures");
			return;
		}
		TGSongManager songManager = getSongManager(context);
		TGTrackManager trackManager = songManager.getTrackManager();
		TGMeasureManager measureManager = songManager.getMeasureManager();
		TGFactory factory = songManager.getFactory();

		// phase 1: resolve everything, fail without touching the model
		Map<TGMeasure, List<PlannedBeat>> plan = new LinkedHashMap<TGMeasure, List<PlannedBeat>>();
		for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
			TGMeasure measure = trackManager.getMeasure(track, parsedMeasure.number);
			if(measure == null){
				errors.add("track " + track.getNumber() + " has no measure numbered " + parsedMeasure.number + "; inspect with get_song_info");
				continue;
			}
			List<PlannedBeat> plannedBeats = planMeasure(track, measure, parsedMeasure, factory, errors);
			plan.put(measure, plannedBeats);
		}
		if(errors.size() > 0){
			return;
		}
		// phase 2: apply
		for(Map.Entry<TGMeasure, List<PlannedBeat>> entry : plan.entrySet()){
			TGMeasure measure = entry.getKey();
			measureManager.cleanMeasure(measure);
			long tick = 0;
			// precise starts are accumulated manually: updateBeatsPreciseStart() would DELETE
			// beats whose voices are all empty (interior rests), collapsing the timeline, and it
			// force-aligns the first beat to the measure start (destroying leading rests)
			long precise = measure.getPreciseStart();
			for(PlannedBeat plannedBeat : entry.getValue()){
				TGBeat beat = factory.newBeat();
				beat.setStart(tick);
				beat.setPreciseStart(precise);
				measure.addBeat(beat);
				tick += plannedBeat.advanceTicks;
				precise += plannedBeat.advancePrecise;
				for(PlannedVoiceContent content : plannedBeat.contents){
					TGVoice voice = beat.getVoice(content.voiceIndex);
					voice.getDuration().copyFrom(content.duration);
					if(content.rest || content.slots.isEmpty()){
						voice.setEmpty(true);
						continue;
					}
					voice.setEmpty(false);
					for(PlannedSlot slot : content.slots){
						TGNote note = factory.newNote();
						note.setString(slot.string);
						note.setValue(slot.fret);
						if(slot.velocity != null){
							note.setVelocity(slot.velocity.intValue());
						}
						note.setTiedNote(slot.tieStop);
						applyNoteEffects(note, slot, factory);
						voice.addNote(note);
					}
				}
			}
		}
		trackManager.fixInvalidTiedNotes(track);
	}

	/**
	 * Maps the parsed effect payload onto a fresh note's TGNoteEffect. Application
	 * order matters because TG clears incompatible effects when a flag is set:
	 * boolean articulations first, then the typed bend LAST so a bend wins over a
	 * hammer-on (setBend clears the hammer flag) when both appear in one note.
	 */
	private static void applyNoteEffects(TGNote note, PlannedSlot slot, TGFactory factory){
		TGNoteEffect effect = note.getEffect();
		if(slot.tapping){
			effect.setTapping(true);
		}
		if(slot.staccato){
			effect.setStaccato(true);
		}
		if(slot.accent){
			effect.setAccentuatedNote(true);
		}
		if(slot.strongAccent){
			effect.setHeavyAccentuatedNote(true);
		}
		if(slot.hammer){
			effect.setHammer(true);
		}
		if(slot.harmonic != null){
			TGEffectHarmonic harmonic = factory.newEffectHarmonic();
			harmonic.setType("natural".equals(slot.harmonic) ? TGEffectHarmonic.TYPE_NATURAL : TGEffectHarmonic.TYPE_ARTIFICIAL);
			effect.setHarmonic(harmonic);
		}
		if(slot.bendAlters != null && !slot.bendAlters.isEmpty()){
			int count = slot.bendAlters.size();
			TGEffectBend bend = factory.newEffectBend();
			for(int i = 0 ; i < count ; i ++ ){
				// MusicXML stores bends in half-semitones; TG bend values are quarter-semitones
				int value = (int)Math.round(slot.bendAlters.get(i).doubleValue() * 2);
				if(value > TGEffectBend.MAX_VALUE_LENGTH){
					value = TGEffectBend.MAX_VALUE_LENGTH;
				}else if(value < -TGEffectBend.MAX_VALUE_LENGTH){
					value = -TGEffectBend.MAX_VALUE_LENGTH;
				}
			// MusicXML carries no per-point timing for our writer's flattened output,
			// so positions are spread evenly across the note; a lone pre-bend starts bent
			int position;
			if(count == 1){
				position = slot.bendPreBend ? 0 : 12;
			}else{
				position = (int)Math.round(12.0 * i / (count - 1));
			}
			bend.addPoint(position, value);
			}
			effect.setBend(bend);
		}
	}

	private static List<PlannedBeat> planMeasure(TGTrack track, TGMeasure measure,
			MusicXmlImporter.ParsedMeasure parsedMeasure, TGFactory factory, List<String> errors) {
		long capacity = measure.getHeader().getLength();
		int stringCount = track.stringCount();
		int fretCap = track.getMaxFret() > 0 ? track.getMaxFret() : 24;
		long[] voiceTotals = new long[TGBeat.MAX_VOICES];
		List<PlannedBeat> plannedBeats = new ArrayList<PlannedBeat>();
		long globalTick = 0;

		for(MusicXmlImporter.ParsedBeat parsedBeat : parsedMeasure.beats){
			if(parsedBeat.voices.isEmpty()){
				errors.add("measure " + parsedMeasure.number + ": beat at tick " + parsedBeat.startTicks + " carries no voice content");
				return new ArrayList<PlannedBeat>();
			}
			PlannedBeat plannedBeat = new PlannedBeat();
			long maxTicks = 0;
			long maxPrecise = 0;
			for(Map.Entry<Integer, MusicXmlImporter.ParsedVoice> voiceEntry : parsedBeat.voices.entrySet()){
				int voiceIndex = voiceEntry.getKey().intValue();
				if(voiceIndex < 0 || voiceIndex >= TGBeat.MAX_VOICES){
					errors.add("measure " + parsedMeasure.number + ": imported notes use voice " + (voiceIndex + 1)
						+ "; TuxGuitar beats carry at most " + TGBeat.MAX_VOICES + " voices");
					return new ArrayList<PlannedBeat>();
				}
				MusicXmlImporter.ParsedVoice parsedVoice = voiceEntry.getValue();
				TGDuration duration = resolveDuration(factory, parsedMeasure, parsedVoice,
						"measure " + parsedMeasure.number + " voice " + (voiceIndex + 1), errors);
				if(duration == null){
					return new ArrayList<PlannedBeat>();
				}
				voiceTotals[voiceIndex] += duration.getTime();
				PlannedVoiceContent content = new PlannedVoiceContent();
				content.voiceIndex = voiceIndex;
				content.duration = duration;
				content.rest = parsedVoice.rest;
				for(MusicXmlImporter.ParsedSlot parsedSlot : parsedVoice.slots){
					PlannedSlot slot = new PlannedSlot();
					Integer string = parsedSlot.string;
					Integer fret = parsedSlot.fret;
					if(string == null || fret == null){
						if(parsedSlot.semitones == null){
							errors.add("measure " + parsedMeasure.number + " voice " + (voiceIndex + 1) + ": note has neither technical string/fret nor a pitch to derive them from");
							return new ArrayList<PlannedBeat>();
						}
						int[] position = findStringFret(track, parsedSlot.semitones.intValue(), stringCount, fretCap);
						if(position == null){
							errors.add("measure " + parsedMeasure.number + " voice " + (voiceIndex + 1) + ": no string/fret combination produces pitch semitone " + parsedSlot.semitones + " within frets 0.." + fretCap);
							return new ArrayList<PlannedBeat>();
						}
						string = Integer.valueOf(position[0]);
						fret = Integer.valueOf(position[1]);
					}
					if(string.intValue() < 1 || string.intValue() > stringCount){
						errors.add("measure " + parsedMeasure.number + ": string " + string + " out of range 1.." + stringCount);
						return new ArrayList<PlannedBeat>();
					}
					if(fret.intValue() < 0 || fret.intValue() > MAX_SANITY_FRET){
						errors.add("measure " + parsedMeasure.number + ": fret " + fret + " out of plausible range 0.." + MAX_SANITY_FRET);
						return new ArrayList<PlannedBeat>();
					}
					slot.string = string.intValue();
					slot.fret = fret.intValue();
					if(parsedSlot.dynamicsPercent != null){
						slot.velocity = Integer.valueOf((int)Math.round(parsedSlot.dynamicsPercent.doubleValue() / 100.0 * TGVelocities.DEFAULT));
					}
					slot.tieStop = parsedSlot.tieStop;
					slot.staccato = parsedSlot.staccato;
					slot.accent = parsedSlot.accent;
					slot.strongAccent = parsedSlot.strongAccent;
					slot.hammer = parsedSlot.hammer;
					slot.tapping = parsedSlot.tapping;
					slot.harmonic = parsedSlot.harmonic;
					slot.bendAlters = parsedSlot.bendAlters;
					slot.bendPreBend = parsedSlot.bendPreBend;
					content.slots.add(slot);
				}
				plannedBeat.contents.add(content);
				maxTicks = Math.max(maxTicks, duration.getTime());
				maxPrecise = Math.max(maxPrecise, duration.getPreciseTime());
			}
			globalTick += maxTicks;
			if(globalTick > capacity){
				errors.add("measure " + parsedMeasure.number + ": the imported timeline extends to tick " + globalTick
					+ " but the measure holds " + capacity + "; layer voices at the same position with MusicXML <backup>/<forward>, not back-to-back notes");
				return new ArrayList<PlannedBeat>();
			}
			plannedBeat.advanceTicks = maxTicks;
			plannedBeat.advancePrecise = maxPrecise;
			plannedBeats.add(plannedBeat);
		}
		// every voice that appears must tile the measure exactly - partial tiling would
		// leave silent holes behind (the manual beat construction does not gap-fill)
		for(int voiceIndex = 0 ; voiceIndex < TGBeat.MAX_VOICES ; voiceIndex ++ ){
			if(voiceTotals[voiceIndex] > 0 && voiceTotals[voiceIndex] != capacity){
				errors.add("measure " + parsedMeasure.number + ": voice " + (voiceIndex + 1) + " durations sum to " + voiceTotals[voiceIndex]
					+ " ticks but the measure holds " + capacity + " (" + measure.getHeader().getTimeSignature().getNumerator()
					+ "/" + measure.getHeader().getTimeSignature().getDenominator().getValue() + "); every voice must tile the measure exactly - adjust note values or add explicit rests");
				return new ArrayList<PlannedBeat>();
			}
		}
		return plannedBeats;
	}
	private static TGDuration resolveDuration(TGFactory factory, MusicXmlImporter.ParsedMeasure parsedMeasure,
			MusicXmlImporter.ParsedVoice parsedVoice, String where, List<String> errors) {
		if(parsedVoice.typeName != null){
			Integer base = TYPE_VALUES.get(parsedVoice.typeName.toLowerCase());
			if(base == null){
				errors.add(where + ": unsupported note type '" + parsedVoice.typeName + "'");
				return null;
			}
			if(parsedVoice.dots > 2){
				errors.add(where + ": more than two dots are not supported");
				return null;
			}
			TGDuration duration = factory.newDuration();
			duration.setValue(base.intValue());
			duration.setDotted(parsedVoice.dots >= 1);
			duration.setDoubleDotted(parsedVoice.dots >= 2);
			if(parsedVoice.actualNotes != null && parsedVoice.normalNotes != null){
				if(parsedVoice.actualNotes.intValue() <= 0 || parsedVoice.normalNotes.intValue() <= 0){
					errors.add(where + ": time-modification needs positive actual-notes/normal-notes");
					return null;
				}
				duration.getDivision().setEnters(parsedVoice.actualNotes.intValue());
				duration.getDivision().setTimes(parsedVoice.normalNotes.intValue());
			}
			return duration;
		}
		// duration-ticks-only input: convert through the document's divisions and let TG pick a canonical shape
		if(parsedMeasure.divisions <= 0){
			errors.add(where + ": note has no <type> and the document declares no <divisions>; add note types");
			return null;
		}
		long scaled = parsedVoice.durationTicks * TGDuration.QUARTER_TIME / parsedMeasure.divisions;
		if(scaled <= 0){
			errors.add(where + ": duration " + parsedVoice.durationTicks + " subdivisions is too fine for divisions=" + parsedMeasure.divisions);
			return null;
		}
		TGDuration duration = TGDuration.fromTime(factory, scaled);
		errors.add(where + ": derived duration " + parsedVoice.durationTicks + " ticks approximates to value " + duration.getValue() + " (dots/tuplets may differ)");
		return duration;
	}

	/** Picks the string/fret pair with the lowest fret that realizes the pitch; ties prefer the lower string number. */
	private static int[] findStringFret(TGTrack track, int semitones, int stringCount, int fretCap) {
		int[] best = null;
		for(int string = 1 ; string <= stringCount ; string ++ ){
			int open = track.getString(string).getValue();
			int fret = semitones - open;
			if(fret < 0 || fret > fretCap){
				continue;
			}
			if(best == null || fret < best[1] || (fret == best[1] && string < best[0])){
				best = new int[]{ string, fret };
			}
		}
		return best;
	}

	// ---------------------------------------------------------------- undo wiring

	private static class ReplaceMeasuresUndoController implements TGUndoableActionController {

		@SuppressWarnings("unchecked")
		public TGUndoableEdit startUndoable(TGContext context, TGActionContext actionContext) {
			List<MusicXmlImporter.ParsedMeasure> parsed = (List<MusicXmlImporter.ParsedMeasure>)actionContext.getAttribute(ATTRIBUTE_MEASURES);
			if(parsed == null || parsed.isEmpty()){
				return null;
			}
			MultiMeasureEdit edit = new MultiMeasureEdit();
			TGSongManager songManager = TGUndoableEditBase.getSongManager(context);
			TGTrack track = (TGTrack)actionContext.getAttribute(TGDocumentContextAttributes.ATTRIBUTE_TRACK);
			for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
				TGMeasure measure = songManager.getTrackManager().getMeasure(track, parsedMeasure.number);
				if(measure == null){
					continue;
				}
				edit.edits.add(TGUndoableMeasureGeneric.startUndo(context, measure));
				edit.numbers.add(Integer.valueOf(measure.getNumber()));
			}
			return edit.edits.isEmpty() ? null : edit;
		}

		public TGUndoableEdit endUndoable(TGContext context, TGActionContext actionContext, TGUndoableEdit undoableEdit) {
			if(!(undoableEdit instanceof MultiMeasureEdit)){
				return undoableEdit;
			}
			MultiMeasureEdit edit = (MultiMeasureEdit)undoableEdit;
			TGSongManager songManager = TGUndoableEditBase.getSongManager(context);
			TGTrack track = (TGTrack)actionContext.getAttribute(TGDocumentContextAttributes.ATTRIBUTE_TRACK);
			for(int i = 0 ; i < edit.edits.size() ; i ++ ){
				TGUndoableMeasureGeneric generic = (TGUndoableMeasureGeneric)edit.edits.get(i);
				TGMeasure measure = songManager.getTrackManager().getMeasure(track, edit.numbers.get(i).intValue());
				if(measure != null){
					generic.endUndo(measure);
				}
			}
			return edit;
		}
	}

	private static class MultiMeasureEdit implements TGUndoableEdit {
		final List<TGUndoableEdit> edits = new ArrayList<TGUndoableEdit>();
		final List<Integer> numbers = new ArrayList<Integer>();

		public void undo(TGActionContext actionContext) throws TGCannotUndoException {
			for(TGUndoableEdit edit : edits){
				edit.undo(actionContext);
			}
		}

		public void redo(TGActionContext actionContext) throws TGCannotRedoException {
			for(TGUndoableEdit edit : edits){
				edit.redo(actionContext);
			}
		}

		public boolean canUndo() {
			for(TGUndoableEdit edit : edits){
				if(!edit.canUndo()){
					return false;
				}
			}
			return true;
		}

		public boolean canRedo() {
			for(TGUndoableEdit edit : edits){
				if(!edit.canRedo()){
					return false;
				}
			}
			return true;
		}
	}
}