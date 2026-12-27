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
import app.tuxguitar.autoqc.metrics.TGQCTextSignals;

/**
 * Checks for teaching material. One instrument is sufficient by definition;
 * additional instruments are bonus points, never blockers. The emphasis is on
 * exercise sanity: consistent meter, a reference tempo, no huge silent gaps,
 * and (for drills) an honest note when something repeats forever.
 */
public class LessonsPack implements TGQCPack {

	private static final double METER_COVERAGE_MIN = 0.85;
	private static final int SILENT_RUN_WARN = 4;
	private static final double REPETITION_LIMIT = 0.15;
	private static final int REPETITION_BARS_MIN = 16;

	public String id() {
		return "lessons";
	}

	public String displayName() {
		return "Lessons & exercises";
	}

	public boolean matches(TGQCSongView view) {
		if (view.pitchedTracks().size() <= 1) {
			return true;
		}
		return TGQCTextSignals.lessonKeywords(view.getSourceText());
	}

	public List<TGCheckResult> run(TGQCSongView view) {
		List<TGCheckResult> results = new ArrayList<TGCheckResult>();

		int pitched = view.pitchedTracks().size();
		if (pitched > 1) {
			TGCheckResult check = new TGCheckResult("lesson.support_instruments", id(), TGCheckResult.SEVERITY_INFO,
				pitched + " instruments present - extra instruments are a bonus for lesson material");
			check.metric("instruments", Integer.valueOf(pitched));
			results.add(check);
		}

		// exercise sanity across all tracks
		for (TrackInfo track : allTracks(view)) {
			if (track.measureCount < 4) {
				continue;
			}
			if (track.meterCoverage < METER_COVERAGE_MIN) {
				TGCheckResult check = new TGCheckResult("lesson.meter_consistency", id(), TGCheckResult.SEVERITY_WARN,
					String.format("track %d changes time signature often (mode %s covers %.0f%%)",
						track.number, track.modeTimeSignature, track.meterCoverage * 100));
				check.metric("meterCoverage", Double.valueOf(track.meterCoverage));
				results.add(check);
			}
			if (track.longestSilentRun >= SILENT_RUN_WARN) {
				TGCheckResult check = new TGCheckResult("lesson.gaps", id(), TGCheckResult.SEVERITY_WARN,
					String.format("track %d has %d consecutive empty measures", track.number, track.longestSilentRun));
				check.metric("longestSilentRun", Integer.valueOf(track.longestSilentRun));
				results.add(check);
			}
			if (!track.percussion && track.notes.size() >= 32) {
				double repetition = barRepetition(track);
				if (repetition < REPETITION_LIMIT) {
					TGCheckResult check = new TGCheckResult("lesson.repetition", id(), TGCheckResult.SEVERITY_INFO,
						String.format("track %d repeats very few distinct bars - fine for a drill, thin for a study",
							track.number));
					check.metric("uniqueBarRatio", Double.valueOf(repetition));
					results.add(check);
				}
			}
		}

		// technique marks are a per-song observation, not per-track
		boolean anyStringTrack = false;
		boolean anyTechnique = false;
		for (TrackInfo track : allTracks(view)) {
			if (isStringInstrument(track) && !track.percussion && track.notes.size() >= 32) {
				anyStringTrack = true;
				if (TGQCMetrics.usesTechniqueMarks(track)) {
					anyTechnique = true;
				}
			}
		}
		if (anyStringTrack && !anyTechnique) {
			results.add(new TGCheckResult("lesson.techniques", id(), TGCheckResult.SEVERITY_INFO,
				"no technique marks (palm mute, tremolo picking, ...) - consider adding articulations where useful"));
		}

		if (view.firstTempoBpm() < 0) {
			TGCheckResult check = new TGCheckResult("lesson.tempo_present", id(), TGCheckResult.SEVERITY_INFO,
				"no metronome tempo set");
			check.fixHint("set_tempo");
			results.add(check);
		}
		return results;
	}

	private static List<TrackInfo> allTracks(TGQCSongView view) {
		return view.getTracks();
	}

	private static boolean isStringInstrument(TrackInfo track) {
		return track.roles.contains(TGQCSongView.ROLE_GUITAR) || track.roles.contains(TGQCSongView.ROLE_BASS);
	}

	/** Distinct-bar share using the same sixteenth-grid quantization as drum variety. */
	private static double barRepetition(TrackInfo track) {
		Map<Integer, Set<String>> bars = new HashMap<Integer, Set<String>>();
		for (NoteRec note : track.notes) {
			long grid = (note.tick / TGQCMetrics.DRUM_GRID) * TGQCMetrics.DRUM_GRID;
			Set<String> bar = bars.get(Integer.valueOf(note.measure));
			if (bar == null) {
				bar = new HashSet<String>();
				bars.put(Integer.valueOf(note.measure), bar);
			}
			bar.add(grid + ":" + note.stringNumber + ":" + (note.velocity / 32));
		}
		Set<String> patterns = new HashSet<String>();
		for (Set<String> bar : bars.values()) {
			List<String> parts = new ArrayList<String>(bar);
			java.util.Collections.sort(parts);
			patterns.add(parts.toString());
		}
		return bars.isEmpty() ? Double.NaN : (double) patterns.size() / bars.size();
	}
}