package app.tuxguitar.autoqc.packs;

import java.util.ArrayList;
import java.util.List;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;
import app.tuxguitar.autoqc.metrics.TGQCMetrics;

/**
 * Checks for drum-only files (the library's unidentified drum-lesson/performance
 * material). Pattern variety is the core quality signal here: a kit repeating one
 * comp for the whole song scores low, varied writing with fills scores high.
 */
public class DrumsOnlyPack implements TGQCPack {

	private static final double VARIETY_GOOD = 0.6;
	private static final double VARIETY_POOR = 0.2;
	private static final int BARS_MIN = 8;
	private static final double DYNAMICS_FLAT_STDDEV = 8;

	public String id() {
		return "drums-only";
	}

	public String displayName() {
		return "Drum-only material";
	}

	public boolean matches(TGQCSongView view) {
		return !view.drumTracks().isEmpty() && view.pitchedTracks().isEmpty()
			&& !view.hasRole(TGQCSongView.ROLE_VOCALS);
	}

	public List<TGCheckResult> run(TGQCSongView view) {
		List<TGCheckResult> results = new ArrayList<TGCheckResult>();

		TrackInfo primary = null;
		for (TrackInfo drum : view.drumTracks()) {
			if (primary == null || drum.notes.size() > primary.notes.size()) {
				primary = drum;
			}
		}
		double[] variety = TGQCMetrics.drumBarVariety(primary);
		int bars = (int) variety[1];

		if (bars < BARS_MIN) {
			TGCheckResult check = new TGCheckResult("drums.length", id(), TGCheckResult.SEVERITY_INFO,
				"only " + bars + " bars of drum material - too short for a variety verdict");
			check.metric("bars", Integer.valueOf(bars));
			results.add(check);
		} else {
			String severity = variety[2] >= VARIETY_GOOD ? TGCheckResult.SEVERITY_INFO
				: variety[2] <= VARIETY_POOR ? TGCheckResult.SEVERITY_WARN : TGCheckResult.SEVERITY_INFO;
			String message = variety[2] <= VARIETY_POOR
				? String.format("same comp repeated throughout (%d unique of %d bars) - low quality drum tab",
					(int) variety[0], bars)
				: String.format("drum pattern variety: %d unique patterns across %d bars (%.0f%%)",
					(int) variety[0], bars, variety[2] * 100);
			TGCheckResult check = new TGCheckResult("drums.variety", id(), severity, message);
			check.metric("uniqueBars", Integer.valueOf((int) variety[0]));
			check.metric("bars", Integer.valueOf(bars));
			check.metric("varietyRatio", Double.valueOf(variety[2]));
			results.add(check);
		}

		double stddev = TGQCMetrics.velocityStdDev(primary);
		if (stddev < DYNAMICS_FLAT_STDDEV && primary.notes.size() >= 32) {
			TGCheckResult check = new TGCheckResult("drums.dynamics", id(), TGCheckResult.SEVERITY_INFO,
				String.format("flat velocity dynamics (stddev %.1f) - hits sound machine-like", stddev));
			check.metric("velocityStdDev", Double.valueOf(stddev));
			results.add(check);
		}

		if (primary.meterCoverage < 0.8 && primary.measureCount >= 8) {
			TGCheckResult check = new TGCheckResult("drums.structure", id(), TGCheckResult.SEVERITY_WARN,
				String.format("time signature changes mid-file (mode %s covers only %.0f%% of bars)",
					primary.modeTimeSignature, primary.meterCoverage * 100));
			check.metric("meterCoverage", Double.valueOf(primary.meterCoverage));
			results.add(check);
		}

		if (view.firstTempoBpm() < 0) {
			TGCheckResult check = new TGCheckResult("drums.tempo_present", id(), TGCheckResult.SEVERITY_INFO,
				"no tempo marked - set one so playback/practice has a reference");
			check.fixHint("set_tempo");
			results.add(check);
		}
		return results;
	}
}