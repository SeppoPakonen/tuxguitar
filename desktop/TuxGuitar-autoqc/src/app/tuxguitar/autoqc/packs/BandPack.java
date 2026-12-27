package app.tuxguitar.autoqc.packs;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.NoteRec;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;
import app.tuxguitar.autoqc.metrics.TGQCMetrics;

/** Quality checks for multi-instrument band arrangements (rock/metal/pop/jazz/hiphop/acoustic). */
public class BandPack implements TGQCPack {

	private static final double HARMONY_MIN = 0.55;
	private static final double DRUM_VARIETY_MIN = 0.25;
	private static final int DRUM_BARS_MIN = 8;
	private static final double EMPTY_RATIO_MAX = 0.3;
	/** cross-track onset concurrence below this suggests rhythm sections playing past each other */
	private static final double CONCURRENCE_MIN = 0.25;

	public String id() {
		return "band";
	}

	public String displayName() {
		return "Band arrangements";
	}

	public boolean matches(TGQCSongView view) {
		List<TrackInfo> pitched = view.pitchedTracks();
		boolean hasStructure = view.hasRole(TGQCSongView.ROLE_DRUMS) || view.hasRole(TGQCSongView.ROLE_VOCALS);
		return !pitched.isEmpty() && (hasStructure || view.getTrackCount() >= 3);
	}

	public List<TGCheckResult> run(TGQCSongView view) {
		List<TGCheckResult> results = new ArrayList<TGCheckResult>();

		boolean hasDrums = view.hasRole(TGQCSongView.ROLE_DRUMS);
		boolean hasBass = view.hasRole(TGQCSongView.ROLE_BASS);
		List<TrackInfo> guitars = view.tracksWithRole(TGQCSongView.ROLE_GUITAR);
		boolean hasVocals = view.hasRole(TGQCSongView.ROLE_VOCALS);

		// required roles
		if (!hasDrums) {
			TGCheckResult check = new TGCheckResult("band.required_roles", id(), TGCheckResult.SEVERITY_FAIL,
				"no drum track found");
			check.metric("missing", "drums");
			results.add(check);
		}
		if (!hasBass && (hasDrums || guitars.size() >= 2)) {
			TGCheckResult check = new TGCheckResult("band.required_roles", id(), TGCheckResult.SEVERITY_WARN,
				"no bass track - a full-band arrangement usually has one");
			check.metric("missing", "bass");
			results.add(check);
		}
		if (guitars.isEmpty() && view.pitchedTracks().isEmpty()) {
			TGCheckResult check = new TGCheckResult("band.required_roles", id(), TGCheckResult.SEVERITY_FAIL,
				"no melodic/harmonic instrument found");
			check.metric("missing", "melody");
			results.add(check);
		}

		// Seppo's incompleteness signal: clearly a whole-band song but vocals/bass missing
		if (hasDrums && !hasBass && !hasVocals && guitars.size() >= 1) {
			results.add(new TGCheckResult("band.fullband_no_vocals_bass", id(), TGCheckResult.SEVERITY_WARN,
				"full-band style layout (drums+guitar) without bass or vocals - likely an incomplete rip"));
		} else if (hasDrums && hasBass && !hasVocals && guitars.size() >= 2) {
			results.add(new TGCheckResult("band.no_vocals", id(), TGCheckResult.SEVERITY_INFO,
				"multi-instrument arrangement without a vocal part (instrumental release?)"));
		}

		// harmony consistency between pitched pairs
		List<TrackInfo> pitched = view.pitchedTracks();
		double ratioSum = 0;
		int pairs = 0;
		for (int i = 0; i < pitched.size(); i++) {
			for (int j = i + 1; j < pitched.size(); j++) {
				double ratio = TGQCMetrics.consonanceRatio(view, pitched.get(i), pitched.get(j));
				if (!Double.isNaN(ratio)) {
					ratioSum += ratio;
					pairs++;
				}
			}
		}
		if (pairs > 0) {
			double average = ratioSum / pairs;
			TGCheckResult check = new TGCheckResult("band.harmony_consistency", id(),
				average < HARMONY_MIN ? TGCheckResult.SEVERITY_WARN : TGCheckResult.SEVERITY_INFO,
				String.format("consonant interval share across simultaneous notes: %.0f%%", average * 100));
			check.metric("consonance", Double.valueOf(average));
			check.metric("pairs", Integer.valueOf(pairs));
			if (average < HARMONY_MIN) {
				check.fixHint("export_measures_musicxml");
			}
			results.add(check);
		}

		// rhythmic tightness: do the drums and the rest attack together?
		for (TrackInfo drum : view.drumTracks()) {
			double concurrence = onsetConcurrence(drum, pitched);
			if (!Double.isNaN(concurrence) && concurrence < CONCURRENCE_MIN) {
				TGCheckResult check = new TGCheckResult("band.rhythm_sync", id(), TGCheckResult.SEVERITY_WARN,
					String.format("drum onsets align with other parts only %.0f%% of the time - possible late/early entries",
						concurrence * 100));
				check.metric("concurrence", Double.valueOf(concurrence));
				check.fixHint("get_measure");
				results.add(check);
				break; // one finding per song is enough
			}
		}

		// drum variety inside band songs (same comp all the way through = low quality)
		for (TrackInfo drum : view.drumTracks()) {
			double[] variety = TGQCMetrics.drumBarVariety(drum);
			int bars = (int) variety[1];
			if (bars >= DRUM_BARS_MIN && variety[2] < DRUM_VARIETY_MIN) {
				TGCheckResult check = new TGCheckResult("band.drum_variety", id(), TGCheckResult.SEVERITY_WARN,
					String.format("drums repeat nearly the same pattern all song (%d unique of %d bars)",
						(int) variety[0], bars));
				check.metric("uniqueBars", Integer.valueOf((int) variety[0]));
				check.metric("bars", Integer.valueOf(bars));
				check.metric("varietyRatio", Double.valueOf(variety[2]));
				results.add(check);
				break;
			}
		}

		// data quality: heavy padding from malformed sources
		double emptyRatio = view.overallEmptyRatio();
		if (emptyRatio > EMPTY_RATIO_MAX) {
			TGCheckResult check = new TGCheckResult("band.data_quality", id(), TGCheckResult.SEVERITY_WARN,
				String.format("%.0f%% of all measures are empty - source file may be padded/corrupt", emptyRatio * 100));
			check.metric("emptyRatio", Double.valueOf(emptyRatio));
			results.add(check);
		}

		if (view.firstTempoBpm() < 0) {
			TGCheckResult check = new TGCheckResult("band.tempo_present", id(), TGCheckResult.SEVERITY_INFO,
				"no tempo marked in the song");
			check.fixHint("set_tempo");
			results.add(check);
		}
		return results;
	}

	/** Share of this track's onsets that have a matching onset within tolerance on any other track. */
	private static double onsetConcurrence(TrackInfo drums, List<TrackInfo> others) {
		if (drums.notes.isEmpty() || others.isEmpty()) {
			return Double.NaN;
		}
		Map<Long, Boolean> otherTicks = new HashMap<Long, Boolean>();
		for (TrackInfo other : others) {
			for (NoteRec note : other.notes) {
				otherTicks.put(Long.valueOf(note.tick), Boolean.TRUE);
			}
		}
		int matched = 0;
		int total = 0;
		Set<Long> seen = new HashSet<Long>();
		for (NoteRec note : drums.notes) {
			if (note.tied || !seen.add(Long.valueOf(note.tick))) {
				continue;
			}
			total++;
			for (long delta = -TGQCMetrics.ONSET_TOLERANCE; delta <= TGQCMetrics.ONSET_TOLERANCE; delta += 60) {
				if (otherTicks.containsKey(Long.valueOf(note.tick + delta))) {
					matched++;
					break;
				}
			}
		}
		return total == 0 ? Double.NaN : (double) matched / total;
	}
}