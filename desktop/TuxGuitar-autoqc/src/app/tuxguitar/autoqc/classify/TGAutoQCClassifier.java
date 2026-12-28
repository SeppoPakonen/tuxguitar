package app.tuxguitar.autoqc.classify;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.NoteRec;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;

/**
 * Deterministic category scoring over the mechanical signals of a song view.
 * Every point a signal contributes is reported back as rationale, so a human
 * (or agent) can see exactly why a category won and override it.
 */
public final class TGAutoQCClassifier {

	// GM program ranges used as distortion/acoustic signals (approximations on purpose)
	private static final int PROGRAM_OVERDRIVE_LO = 29;
	private static final int PROGRAM_OVERDRIVE_HI = 32;
	private static final int PROGRAM_ACOUSTIC_GUITAR_LO = 24;
	private static final int PROGRAM_ACOUSTIC_GUITAR_HI = 28;

	private static final double PALM_MUTE_HEAVY = 0.35;
	private static final int TREMOLO_STRONG = 40;
	private static final int METAL_BPM_MIN = 140;
	private static final int POP_BPM_LO = 90;
	private static final int POP_BPM_HI = 150;
	private static final int HIPHOP_BPM_HI = 105;

	public static final class Result {
		public TGCategory category;
		public double confidence;   // 0..1
		public List<String> rationale = new ArrayList<String>();
		public Map<TGCategory, Double> scores = new LinkedHashMap<TGCategory, Double>();
		/** Points per category backed by title/path text signals (never proves content genre). */
		public Map<TGCategory, Double> textPoints = new LinkedHashMap<TGCategory, Double>();
		/** Points per category backed by measured structure (programs, effects, roles, tempo). */
		public Map<TGCategory, Double> structuralPoints = new LinkedHashMap<TGCategory, Double>();
		/** True when the winning category rests on text signals alone -> degraded quality. */
		public boolean winnerTextOnly;
		/** Raw measurements behind the decision, for diagnostics and genre-linked richness baselines. */
		public Map<String, Double> signals = new LinkedHashMap<String, Double>();
		public boolean drumsOnly;
		public boolean singleInstrument;
		/** Genre the deterministic rules picked BEFORE any neural override (always set by the engine). */
		public TGCategory ruleCategory;
		/** Neural layer state (engine fills these after classify()). */
		public boolean neuralAvailable;
		/** Why the neural layer is unavailable (load failure detail), null when healthy. */
		public String neuralLoadProblem;
		/** Training-vocabulary label of the neural argmax (null when unavailable). */
		public String neuralLabel;
		public double neuralMaxProb;
		/** Enum home for neuralLabel, or null when the label has no TGCategory yet. */
		public TGCategory neuralSuggestion;
		/** True when the neural posterior cleared the lead gate and overrode the rules. */
		public boolean neuralLed;
		/** Features p50-imputed because the live view omitted them (empty when none). */
		public String neuralFilled;
	}

	private TGAutoQCClassifier() {
	}

	public static Result classify(TGQCSongView view) {
		Result result = new Result();
		Map<TGCategory, Double> scores = result.scores;

		boolean hasDrums = view.hasRole(TGQCSongView.ROLE_DRUMS);
		boolean hasBass = view.hasRole(TGQCSongView.ROLE_BASS);
		List<TrackInfo> guitars = view.tracksWithRole(TGQCSongView.ROLE_GUITAR);
		List<TrackInfo> vocals = view.tracksWithRole(TGQCSongView.ROLE_VOCALS);
		List<TrackInfo> pitched = view.pitchedTracks();
		List<TrackInfo> drums = view.drumTracks();
		int bpm = view.firstTempoBpm();

		boolean vocalWithLyrics = false;
		for (TrackInfo vocal : vocals) {
			if (vocal.hasLyrics) {
				vocalWithLyrics = true;
				break;
			}
		}

		int orchestraFamilies = 0;
		if (view.hasRole(TGQCSongView.ROLE_STRINGS_ORCH)) {
			orchestraFamilies++;
		}
		if (view.hasRole(TGQCSongView.ROLE_WINDS_ORCH)) {
			orchestraFamilies++;
		}
		if (view.hasRole(TGQCSongView.ROLE_BRASS_ORCH)) {
			orchestraFamilies++;
		}

		String text = view.getSourceText();
		boolean lessonKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.lessonKeywords(text);
		boolean metalKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.metalKeywords(text);
		boolean rockKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.rockKeywords(text);
		boolean popKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.popKeywords(text);
		boolean jazzKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.jazzKeywords(text);
		boolean hiphopKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.hiphopKeywords(text);
		boolean acousticKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.acousticKeywords(text);
		boolean classicalKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.classicalKeywords(text);
		boolean choirKeywords = app.tuxguitar.autoqc.metrics.TGQCTextSignals.choirKeywords(text);

		boolean distortedGuitars = false;
		boolean acousticGuitars = false;
		double palmMutePeak = 0;
		int tremoloTotal = 0;
		for (TrackInfo guitar : guitars) {
			if (guitar.program >= PROGRAM_OVERDRIVE_LO && guitar.program <= PROGRAM_OVERDRIVE_HI) {
				distortedGuitars = true;
			}
			if (guitar.program >= PROGRAM_ACOUSTIC_GUITAR_LO && guitar.program <= PROGRAM_ACOUSTIC_GUITAR_HI) {
				acousticGuitars = true;
			}
			palmMutePeak = Math.max(palmMutePeak, app.tuxguitar.autoqc.metrics.TGQCMetrics.palmMuteRatio(guitar));
			tremoloTotal += app.tuxguitar.autoqc.metrics.TGQCMetrics.tremoloPickCount(guitar);
		}

		result.drumsOnly = pitched.isEmpty() && !drums.isEmpty();
		result.singleInstrument = pitched.size() <= 1 && drums.isEmpty();

		// ---- choir / acapella: vocals dominate and nothing instrumental carries the song
		if (!vocals.isEmpty() && pitched.isEmpty() && (choirKeywords || vocalWithLyrics)) {
			add(result, scores, TGCategory.CHOIR_ACAPPELLA, 4, choirKeywords, true);
			result.rationale.add("vocal-only arrangement" + (vocalWithLyrics ? " with lyrics" : ""));
		}

		// ---- classical: orchestral families or classical-form title words
		if (orchestraFamilies >= 2) {
			add(result, scores, TGCategory.CLASSICAL, 4, false, true);
			result.rationale.add(orchestraFamilies + " orchestral instrument families detected");
		}
		if (classicalKeywords) {
			add(result, scores, TGCategory.CLASSICAL, 2, true, false);
			result.rationale.add("classical form words in title");
		}

		// ---- lessons: keywords win even with support instruments (Seppo's rule: one
		// melody instrument is enough, the rest are bonus points); without keywords a
		// strictly single-instrument piece still counts as a low-confidence lesson guess
		TGCategory lessonTarget = null;
		if (lessonKeywords) {
			TrackInfo dominant = null;
			for (TrackInfo track : pitched) {
				if (dominant == null || track.notes.size() > dominant.notes.size()) {
					dominant = track;
				}
			}
			if (dominant != null) {
				lessonTarget = lessonCategoryFor(dominant);
			}
			if (drums.size() == 1 && pitched.isEmpty()) {
				lessonTarget = TGCategory.DRUMS_LESSON;
			}
			if (lessonTarget != null) {
				add(result, scores, lessonTarget, 4, true, true);
				result.rationale.add("lesson keywords in title/source"
					+ (pitched.size() > 1 ? " + " + (pitched.size() - 1) + " support instrument(s) (bonus)" : ""));
			}
		} else if (pitched.size() == 1) {
			lessonTarget = lessonCategoryFor(pitched.get(0));
			if (lessonTarget != null) {
				add(result, scores, lessonTarget, 1.5, false, true);
				result.rationale.add("single-instrument piece (no lesson keywords - low confidence)");
			}
		}
		if (drums.size() == 1 && pitched.isEmpty() && !lessonKeywords) {
			result.rationale.add("drum-only performance, no lesson keywords - filed as other/drums");
		}

		// ---- band genres
		boolean heavySignal = metalKeywords
			|| distortedGuitars && (palmMutePeak >= PALM_MUTE_HEAVY || tremoloTotal >= TREMOLO_STRONG || bpm >= METAL_BPM_MIN);
		if (heavySignal) {
			add(result, scores, TGCategory.METAL, 3, metalKeywords,
				distortedGuitars && (palmMutePeak >= PALM_MUTE_HEAVY || tremoloTotal >= TREMOLO_STRONG || bpm >= METAL_BPM_MIN));
			if (metalKeywords) {
				result.rationale.add("metal keywords in title");
			}
			if (distortedGuitars) {
				result.rationale.add("overdrive/distortion guitar programs");
			}
			if (palmMutePeak >= PALM_MUTE_HEAVY) {
				result.rationale.add(String.format("heavy palm-mute usage (%.0f%%)", palmMutePeak * 100));
			}
			if (tremoloTotal >= TREMOLO_STRONG) {
				result.rationale.add("tremolo picking marks present");
			}
			if (bpm >= METAL_BPM_MIN) {
				result.rationale.add("fast tempo " + bpm + " bpm");
			}
		}

		boolean fullBandish = hasDrums && hasBass && guitars.size() >= 1;
		if (fullBandish || rockKeywords) {
			add(result, scores, TGCategory.ROCK, 2, rockKeywords, fullBandish);
			if (fullBandish) {
				result.rationale.add("drums+bass+guitar band layout");
			}
			if (rockKeywords) {
				result.rationale.add("rock keywords in title");
			}
		}

		boolean popSignal = vocalWithLyrics && hasDrums && bpm >= POP_BPM_LO && bpm <= POP_BPM_HI && !heavySignal;
		if (popSignal || popKeywords) {
			add(result, scores, TGCategory.POP, popSignal ? 2.5 : 2, popKeywords, popSignal);
			if (popSignal) {
				result.rationale.add("sung vocals + moderate tempo band layout");
			}
			if (popKeywords) {
				result.rationale.add("pop keywords in title");
			}
		}

		if (jazzKeywords) {
			add(result, scores, TGCategory.JAZZ, 3, true, false);
			result.rationale.add("jazz/blues keywords in title");
		} else if (polyphonicDensity(view) >= 3.0 && chromaticVariety(view) >= 0.55) {
			add(result, scores, TGCategory.JAZZ, 1, false, true);
			result.rationale.add("high simultaneous-note density + wide pitch-class variety (weak jazz signal)");
		}

		boolean rapSignal = vocalWithLyrics && hasDrums && bpm > 0 && bpm <= HIPHOP_BPM_HI && !heavySignal && guitars.isEmpty();
		if (hiphopKeywords) {
			add(result, scores, TGCategory.HIPHOP_RAP, 3, true, false);
			result.rationale.add("hiphop/rap keywords in title");
		} else if (rapSignal) {
			add(result, scores, TGCategory.HIPHOP_RAP, 1, false, true);
			result.rationale.add("slow tempo vocal-over-beats layout (weak rap signal)");
		}

		boolean allAcousticish = !guitars.isEmpty() && acousticGuitars && !distortedGuitars
			&& view.tracksWithRole(TGQCSongView.ROLE_KEYS).isEmpty();
		if (acousticKeywords || (allAcousticish && !heavySignal)) {
			add(result, scores, TGCategory.ACOUSTIC_BAND, acousticKeywords ? 3 : 1.5, acousticKeywords,
				!acousticKeywords && allAcousticish && !heavySignal);
			if (acousticKeywords) {
				result.rationale.add("acoustic keywords in title");
			}
			if (allAcousticish && !acousticKeywords) {
				result.rationale.add("clean/nylon guitar programs without distortion (weak acoustic signal)");
			}
		}

		if (scores.isEmpty()) {
			scores.put(TGCategory.OTHER, Double.valueOf(1));
			result.rationale.add("no category signal fired - manual review suggested");
		}

		// deterministic winner: highest score, ties broken by enum declaration order
		TGCategory winner = null;
		double best = -1;
		for (Map.Entry<TGCategory, Double> entry : scores.entrySet()) {
			if (entry.getValue().doubleValue() > best) {
				best = entry.getValue().doubleValue();
				winner = entry.getKey();
			}
		}
		result.category = winner;
		// confidence blends how much of the total evidence the winner holds with how far
		// it leads the runner-up; both are 0..1 so the blend stays in range
		double total = 0;
		for (Double value : scores.values()) {
			total += value.doubleValue();
		}
		double second = 0;
		for (Double value : scores.values()) {
			if (value.doubleValue() < best && value.doubleValue() > second) {
				second = value.doubleValue();
			}
		}
		double share = total <= 0 ? 0 : best / total;
		double dominance = best <= 0 ? 0 : (best - second) / best;
		double blended = 0.5 * share + 0.5 * dominance;
		// a lone signal should not read as certainty: scale by how many fired
		double evidenceScale = Math.min(1.0, 0.35 + 0.22 * result.rationale.size());
		result.confidence = blended * evidenceScale;

		// Evidence quality of the winning genre: file names/paths never prove the tab
		// content's genre, so a win backed by text signals alone is kept but flagged
		// degraded (Seppo's ruling 2026-12-27). Structural points come from measured
		// programs/effects/roles/tempo only.
		double winnerText = pointsOf(result.textPoints, winner);
		double winnerStructural = pointsOf(result.structuralPoints, winner);
		result.winnerTextOnly = winnerStructural == 0 && winnerText > 0;
		populateSignals(result, view, bpm, hasDrums, hasBass, guitars.size(), vocalWithLyrics,
			orchestraFamilies, distortedGuitars, acousticGuitars, palmMutePeak, tremoloTotal,
			metalKeywords, rockKeywords, popKeywords, jazzKeywords, hiphopKeywords, acousticKeywords,
			classicalKeywords, choirKeywords, lessonKeywords, winnerText, winnerStructural);
		return result;
	}

	private static double pointsOf(Map<TGCategory, Double> tracker, TGCategory category) {
		Double value = tracker.get(category);
		return value == null ? 0 : value.doubleValue();
	}

	private static void populateSignals(Result result, TGQCSongView view, int bpm, boolean hasDrums,
			boolean hasBass, int guitarTracks, boolean vocalWithLyrics, int orchestraFamilies,
			boolean distortedGuitars, boolean acousticGuitars, double palmMutePeak, int tremoloTotal,
			boolean metalKeywords, boolean rockKeywords, boolean popKeywords, boolean jazzKeywords,
			boolean hiphopKeywords, boolean acousticKeywords, boolean classicalKeywords,
			boolean choirKeywords, boolean lessonKeywords, double winnerText, double winnerStructural) {
		Map<String, Double> sig = result.signals;
		sig.put("bpm", Double.valueOf(bpm));
		sig.put("palm_mute_peak", Double.valueOf(palmMutePeak));
		sig.put("tremolo_picks", Double.valueOf(tremoloTotal));
		sig.put("orchestra_families", Double.valueOf(orchestraFamilies));
		sig.put("guitar_tracks", Double.valueOf(guitarTracks));
		sig.put("role_drums", Double.valueOf(hasDrums ? 1 : 0));
		sig.put("role_bass", Double.valueOf(hasBass ? 1 : 0));
		sig.put("vocals_with_lyrics", Double.valueOf(vocalWithLyrics ? 1 : 0));
		sig.put("distorted_programs", Double.valueOf(distortedGuitars ? 1 : 0));
		sig.put("acoustic_programs", Double.valueOf(acousticGuitars ? 1 : 0));
		sig.put("single_instrument", Double.valueOf(result.singleInstrument ? 1 : 0));
		sig.put("drums_only", Double.valueOf(result.drumsOnly ? 1 : 0));
		sig.put("poly_density", Double.valueOf(polyphonicDensity(view)));
		sig.put("chromatic_variety", Double.valueOf(chromaticVariety(view)));
		sig.put("kw_metal", Double.valueOf(metalKeywords ? 1 : 0));
		sig.put("kw_rock", Double.valueOf(rockKeywords ? 1 : 0));
		sig.put("kw_pop", Double.valueOf(popKeywords ? 1 : 0));
		sig.put("kw_jazz", Double.valueOf(jazzKeywords ? 1 : 0));
		sig.put("kw_hiphop", Double.valueOf(hiphopKeywords ? 1 : 0));
		sig.put("kw_acoustic", Double.valueOf(acousticKeywords ? 1 : 0));
		sig.put("kw_classical", Double.valueOf(classicalKeywords ? 1 : 0));
		sig.put("kw_choir", Double.valueOf(choirKeywords ? 1 : 0));
		sig.put("kw_lesson", Double.valueOf(lessonKeywords ? 1 : 0));
		sig.put("winner_text_points", Double.valueOf(winnerText));
		sig.put("winner_structural_points", Double.valueOf(winnerStructural));
		sig.put("text_only_genre", Double.valueOf(result.winnerTextOnly ? 1 : 0));
	}

	private static TGCategory lessonCategoryFor(TrackInfo track) {
		if (track.roles.contains(TGQCSongView.ROLE_GUITAR)) {
			return TGCategory.GUITAR_LESSON;
		}
		if (track.roles.contains(TGQCSongView.ROLE_BASS)) {
			return TGCategory.BASS_LESSON;
		}
		if (track.roles.contains(TGQCSongView.ROLE_KEYS)) {
			return TGCategory.PIANO_LESSON;
		}
		return null; // lesson keywords but no recognisable teaching instrument
	}

	private static void add(Result result, Map<TGCategory, Double> scores, TGCategory category, double points, boolean textBased, boolean structural) {
		Double current = scores.get(category);
		scores.put(category, Double.valueOf((current == null ? 0 : current.doubleValue()) + points));
		bumpTracker(result.textPoints, category, textBased ? points : 0);
		bumpTracker(result.structuralPoints, category, structural ? points : 0);
	}

	private static void bumpTracker(Map<TGCategory, Double> tracker, TGCategory category, double points) {
		if(points <= 0){
			return;
		}
		Double current = tracker.get(category);
		tracker.put(category, Double.valueOf((current == null ? 0 : current.doubleValue()) + points));
	}

	private static double polyphonicDensity(TGQCSongView view) {
		int notes = 0;
		int beats = 0;
		for (TrackInfo track : view.pitchedTracks()) {
			notes += track.notes.size();
			beats += track.nonRestBeats;
		}
		return beats == 0 ? 0 : (double) notes / beats;
	}

	private static double chromaticVariety(TGQCSongView view) {
		Set<Integer> classes = new HashSet<Integer>();
		for (TrackInfo track : view.pitchedTracks()) {
			for (NoteRec note : track.notes) {
				classes.add(Integer.valueOf(((note.pitch % 12) + 12) % 12));
			}
		}
		return classes.size() / 12.0;
	}
}