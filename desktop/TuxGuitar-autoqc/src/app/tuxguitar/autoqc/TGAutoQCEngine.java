package app.tuxguitar.autoqc;

import java.util.ArrayList;
import java.util.List;

import app.tuxguitar.autoqc.classify.TGAutoQCClassifier;
import app.tuxguitar.autoqc.classify.TGAutoQCClassifier.Result;
import app.tuxguitar.autoqc.packs.TGCheckResult;
import app.tuxguitar.autoqc.packs.TGQCPack;
import app.tuxguitar.autoqc.packs.TGQCPacks;
import app.tuxguitar.song.models.TGSong;

/**
 * AutoQC engine entry point: runs classification + every matching rule pack
 * over a normalized song and produces an {@link AutoQCReport}. Strictly
 * read-only - the engine never mutates the song; fixes are applied separately
 * through the action system / MCP tools using each finding's fixHint.
 *
 * The caller must normalize first (TGSongManager.updatePreciseStart +
 * autoCompleteSilences), exactly like any other analysis consumer of the model.
 */
public final class TGAutoQCEngine {

	private static final int PENALTY_FAIL = 20;
	private static final int PENALTY_WARN = 8;

	private TGAutoQCEngine() {
	}

	public static AutoQCReport run(TGSong song) {
		return run(song, null);
	}

	/**
	 * @param sourceHint optional provenance text (original file name/path); keyword signals
	 *        like "exercise" often live only there, mirroring how the library was curated
	 */
	public static AutoQCReport run(TGSong song, String sourceHint) {
		long start = System.currentTimeMillis();
		AutoQCReport report = new AutoQCReport();

		TGQCSongView view = new TGQCSongView(song, sourceHint);
		report.setView(view);
		Result classify = TGAutoQCClassifier.classify(view);
		report.setClassify(classify);

		List<TGCheckResult> checks = new ArrayList<TGCheckResult>();
		app.tuxguitar.autoqc.script.TGLuaScriptEngine scripts = new app.tuxguitar.autoqc.script.TGLuaScriptEngine();
		for (TGQCPack pack : TGQCPacks.all()) {
			if (pack.matches(view)) {
				report.getPacks().add(pack.id());
				checks.addAll(pack.run(view));
				checks.addAll(scripts.evaluate(pack.id(), view));
			}
		}
		report.getChecks().addAll(checks);

		int score = 100;
		for (TGCheckResult check : checks) {
			if (TGCheckResult.SEVERITY_FAIL.equals(check.severity)) {
				score -= PENALTY_FAIL;
			} else if (TGCheckResult.SEVERITY_WARN.equals(check.severity)) {
				score -= PENALTY_WARN;
			}
		}
		report.setScore(Math.max(0, Math.min(100, score)));
		report.setDurationMs(System.currentTimeMillis() - start);
		return report;
	}
}