package app.tuxguitar.autoqc.packs;

import java.util.List;

import app.tuxguitar.autoqc.TGQCSongView;

/**
 * A modular AutoQC rule pack: decides whether it applies to a song view and
 * emits findings when it does. Packs share their metrics through
 * {@link app.tuxguitar.autoqc.metrics.TGQCMetrics} so no check logic is duplicated.
 */
public interface TGQCPack {

	String id();

	String displayName();

	boolean matches(TGQCSongView view);

	List<TGCheckResult> run(TGQCSongView view);
}