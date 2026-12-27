package app.tuxguitar.autoqc.script;

import java.util.List;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.packs.TGCheckResult;

/**
 * Scripting seam for complex/custom QC checks. Kept as an interface so the
 * concrete runtime (Lua today) can be swapped without touching callers -
 * scripts only ever see the bound read-only facade, never the raw model.
 */
public interface QCScriptEngine {

	/** Evaluate every script registered for the given rule pack; never throws. */
	List<TGCheckResult> evaluate(String packId, TGQCSongView view);
}