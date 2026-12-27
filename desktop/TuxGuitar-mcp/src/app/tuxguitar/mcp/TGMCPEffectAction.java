package app.tuxguitar.mcp;

import app.tuxguitar.action.TGActionContext;
import app.tuxguitar.action.TGActionManager;
import app.tuxguitar.app.action.TGActionAdapterManager;
import app.tuxguitar.app.action.listener.cache.controller.TGUpdateSongController;
import app.tuxguitar.document.TGDocumentContextAttributes;
import app.tuxguitar.editor.action.TGActionBase;
import app.tuxguitar.editor.undo.TGUndoableActionController;
import app.tuxguitar.editor.undo.TGUndoableEdit;
import app.tuxguitar.editor.undo.impl.TGUndoableEditBase;
import app.tuxguitar.editor.undo.impl.measure.TGUndoableMeasureGeneric;
import app.tuxguitar.song.factory.TGFactory;
import app.tuxguitar.song.managers.TGSongManager;
import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGMeasure;
import app.tuxguitar.song.models.TGNote;
import app.tuxguitar.song.models.TGNoteEffect;
import app.tuxguitar.song.models.effects.TGEffectHarmonic;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.singleton.TGSingletonFactory;
import app.tuxguitar.util.singleton.TGSingletonUtil;

/**
 * Applies one deterministic note effect (boolean flag or typed harmonic)
 * to a single note. Registered as a first-class action like
 * TGMCPReplaceMeasuresAction so every change is one atomic Ctrl+Z step
 * (measure snapshot) and marked as a document modification. The GUI's own
 * toggle actions carry inverted-state semantics that assume a selection,
 * which agents should never trip over - this action always sets the exact
 * requested value.
 */
public class TGMCPEffectAction extends TGActionBase {

	public static final String NAME = "action.mcp.set-note-effect";
	public static final String ATTRIBUTE_EFFECT_KIND = "mcp.effectKind";
	public static final String ATTRIBUTE_EFFECT_VALUE = "mcp.effectValue";

	private static volatile boolean installed;

	/** Idempotent; must run once the desktop app's action adapters exist. */
	public static synchronized void install(TGContext context) {
		if(installed){
			return;
		}
		TGActionManager.getInstance(context).mapAction(NAME, new TGMCPEffectAction(context, NAME));
		TGActionAdapterManager adapter = TGSingletonUtil.getInstance(context, TGActionAdapterManager.class.getName(), new TGSingletonFactory<TGActionAdapterManager>(){
			public TGActionAdapterManager createInstance(TGContext ctx){
				throw new IllegalStateException("the desktop action adapters are not initialized");
			}
		});
		adapter.getUpdatableActionListener().getControllers().set(NAME, new TGUpdateSongController());
		adapter.getUndoableActionListener().getControllers().set(NAME, new EffectUndoController());
		adapter.getDocumentModifierListener().addActionId(NAME);
		installed = true;
	}

	public TGMCPEffectAction(TGContext context, String name) {
		super(context, name);
	}

	protected void processAction(TGActionContext context) {
		TGNote note = (TGNote)context.getAttribute(TGDocumentContextAttributes.ATTRIBUTE_NOTE);
		String kind = (String)context.getAttribute(ATTRIBUTE_EFFECT_KIND);
		Object value = context.getAttribute(ATTRIBUTE_EFFECT_VALUE);
		if(note == null || kind == null){
			return;
		}
		TGNoteEffect effect = note.getEffect();
		if("harmonic".equals(kind)){
			Integer type = (Integer)value;
			if(type == null || type.intValue() == 0){
				effect.setHarmonic(null);
				return;
			}
			TGFactory factory = getSongManager(context).getFactory();
			TGEffectHarmonic harmonic = effect.getHarmonic();
			if(harmonic == null){
				harmonic = factory.newEffectHarmonic();
				effect.setHarmonic(harmonic);
			}
			harmonic.setType(type.intValue());
			return;
		}
		boolean newValue = Boolean.TRUE.equals(value);
		if("palm_mute".equals(kind)){
			effect.setPalmMute(newValue);
		}else if("staccato".equals(kind)){
			effect.setStaccato(newValue);
		}else if("let_ring".equals(kind)){
			effect.setLetRing(newValue);
		}else if("ghost_note".equals(kind)){
			effect.setGhostNote(newValue);
		}else if("hammer".equals(kind)){
			effect.setHammer(newValue);
		}else if("slide".equals(kind)){
			effect.setSlide(newValue);
		}else if("vibrato".equals(kind)){
			effect.setVibrato(newValue);
		}else if("tapping".equals(kind)){
			effect.setTapping(newValue);
		}else if("slapping".equals(kind)){
			effect.setSlapping(newValue);
		}else if("popping".equals(kind)){
			effect.setPopping(newValue);
		}else if("fade_in".equals(kind)){
			effect.setFadeIn(newValue);
		}else if("accentuated".equals(kind)){
			effect.setAccentuatedNote(newValue);
		}else if("heavy_accentuated".equals(kind)){
			effect.setHeavyAccentuatedNote(newValue);
		}else if("dead_note".equals(kind)){
			effect.setDeadNote(newValue);
		}
	}

	// ---------------------------------------------------------------- undo wiring

	private static class EffectUndoController implements TGUndoableActionController {

		public TGUndoableEdit startUndoable(TGContext context, TGActionContext actionContext) {
			TGNote note = (TGNote)actionContext.getAttribute(TGDocumentContextAttributes.ATTRIBUTE_NOTE);
			TGMeasure measure = measureOf(note);
			if(measure == null){
				return null;
			}
			return TGUndoableMeasureGeneric.startUndo(context, measure);
		}

		public TGUndoableEdit endUndoable(TGContext context, TGActionContext actionContext, TGUndoableEdit undoableEdit) {
			if(undoableEdit instanceof TGUndoableMeasureGeneric){
				TGNote note = (TGNote)actionContext.getAttribute(TGDocumentContextAttributes.ATTRIBUTE_NOTE);
				TGMeasure measure = measureOf(note);
				if(measure != null){
					((TGUndoableMeasureGeneric)undoableEdit).endUndo(measure);
				}
			}
			return undoableEdit;
		}

		private static TGMeasure measureOf(TGNote note) {
			if(note == null){
				return null;
			}
			TGBeat beat = note.getVoice() == null ? null : note.getVoice().getBeat();
			return beat == null ? null : beat.getMeasure();
		}
	}
}