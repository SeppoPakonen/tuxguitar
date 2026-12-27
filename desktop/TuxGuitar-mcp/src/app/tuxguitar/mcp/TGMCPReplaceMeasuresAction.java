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
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGTrack;
import app.tuxguitar.song.models.TGVelocities;
import app.tuxguitar.song.models.TGVoice;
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
 * cumulative QUARTER_TIME-tick starts, voice.addNote, direct measure.addBeat),
 * followed by the usual precise-start recomputation and tie fixing.
 *
 * Known v1 limitation: one voice per measure. Measures whose imported notes
 * span more than one voice index are rejected with an actionable error rather
 * than silently flattened (layered voices would need note splitting/ties).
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
	}

	private static class PlannedBeat {
		long ticks;
		TGDuration duration;
		boolean rest;
		List<PlannedSlot> slots = new ArrayList<PlannedSlot>();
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
			// beats whose voices are all empty (rests), collapsing measures that begin with one
			long precise = measure.getPreciseStart();
			for(PlannedBeat plannedBeat : entry.getValue()){
				TGBeat beat = factory.newBeat();
				beat.setStart(tick);
				beat.setPreciseStart(precise);
				measure.addBeat(beat);
				tick += plannedBeat.ticks;
				precise += plannedBeat.duration.getPreciseTime();
				TGVoice voice = beat.getVoice(0);
				voice.getDuration().copyFrom(plannedBeat.duration);
				if(plannedBeat.rest || plannedBeat.slots.isEmpty()){
					voice.setEmpty(true);
					continue;
				}
				voice.setEmpty(false);
				for(PlannedSlot slot : plannedBeat.slots){
					TGNote note = factory.newNote();
					note.setString(slot.string);
					note.setValue(slot.fret);
					if(slot.velocity != null){
						note.setVelocity(slot.velocity.intValue());
					}
					note.setTiedNote(slot.tieStop);
					voice.addNote(note);
				}
			}
		}
		trackManager.fixInvalidTiedNotes(track);
	}

	private static List<PlannedBeat> planMeasure(TGTrack track, TGMeasure measure,
			MusicXmlImporter.ParsedMeasure parsedMeasure, TGFactory factory, List<String> errors) {
		List<PlannedBeat> plannedBeats = new ArrayList<PlannedBeat>();
		long capacity = measure.getHeader().getLength();
		int stringCount = track.stringCount();
		int fretCap = track.getMaxFret() > 0 ? track.getMaxFret() : 24;
		long voiceTotal = 0;

		for(MusicXmlImporter.ParsedBeat parsedBeat : parsedMeasure.beats){
			if(parsedBeat.voices.size() > 1){
				errors.add("measure " + parsedMeasure.number + ": imported notes span " + parsedBeat.voices.size()
					+ " voices at one position; only single-voice measures are supported (milestone 3 will add layering)");
				return new ArrayList<PlannedBeat>();
			}
			Map.Entry<Integer, MusicXmlImporter.ParsedVoice> voiceEntry = parsedBeat.voices.entrySet().iterator().next();
			int voiceIndex = voiceEntry.getKey().intValue();
			if(voiceIndex != 0){
				errors.add("measure " + parsedMeasure.number + ": imported notes use voice " + (voiceIndex + 1)
					+ "; only voice 1 is supported for now");
				return new ArrayList<PlannedBeat>();
			}
			MusicXmlImporter.ParsedVoice parsedVoice = voiceEntry.getValue();
			PlannedBeat plannedBeat = new PlannedBeat();
			TGDuration duration = resolveDuration(factory, parsedMeasure, parsedVoice,
					"measure " + parsedMeasure.number, errors);
			if(duration == null){
				return new ArrayList<PlannedBeat>();
			}
			plannedBeat.duration = duration;
			plannedBeat.ticks = duration.getTime();
			plannedBeat.rest = parsedVoice.rest;
			for(MusicXmlImporter.ParsedSlot parsedSlot : parsedVoice.slots){
				PlannedSlot slot = new PlannedSlot();
				Integer string = parsedSlot.string;
				Integer fret = parsedSlot.fret;
				if(string == null || fret == null){
					if(parsedSlot.semitones == null){
						errors.add("measure " + parsedMeasure.number + ": note has neither technical string/fret nor a pitch to derive them from");
						return new ArrayList<PlannedBeat>();
					}
					int[] position = findStringFret(track, parsedSlot.semitones.intValue(), stringCount, fretCap);
					if(position == null){
						errors.add("measure " + parsedMeasure.number + ": no string/fret combination produces pitch semitone " + parsedSlot.semitones + " within frets 0.." + fretCap);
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
				plannedBeat.slots.add(slot);
			}
			plannedBeats.add(plannedBeat);
			voiceTotal += plannedBeat.ticks;
		}

		if(voiceTotal != capacity){
			errors.add("measure " + parsedMeasure.number + ": imported durations sum to " + voiceTotal + " ticks but the measure holds " + capacity
				+ " (" + measure.getHeader().getTimeSignature().getNumerator() + "/"
				+ measure.getHeader().getTimeSignature().getDenominator().getValue() + "); adjust the note values");
			return new ArrayList<PlannedBeat>();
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