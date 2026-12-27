package app.tuxguitar.autoqc.richness;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.NoteRec;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;
import app.tuxguitar.autoqc.metrics.TGQCMetrics;

/**
 * Musical-richness dimensions, orthogonal to the defect checks: how much
 * musical material a song actually contains, measured neutrally so genre
 * expectations can be layered on afterwards (per-category baselines come
 * from library-wide percentile statistics, not hand-picked constants).
 *
 * Every dimension is a raw, unit-bearing value (ratios 0..1, entropies in
 * bits, semitones, notes per measure). {@link #compositeIndex} blends them
 * with provisional saturation caps purely so the UI/batches have something
 * comparable day one; the blend is explicitly labeled provisional.
 */
public final class TGRichnessMetrics {

	public static final String DIM_RANGE = "rangeSemitones";
	public static final String DIM_PITCH_ENTROPY = "pitchEntropyBits";
	public static final String DIM_PITCHCLASS_ENTROPY = "pitchClassEntropyBits";
	public static final String DIM_LEAP_RATIO = "leapRatio";
	public static final String DIM_DURATION_ENTROPY = "durationEntropyBits";
	public static final String DIM_BAR_VARIETY = "barVarietyRatio";
	public static final String DIM_DYNAMIC_STDDEV = "dynamicStdDev";
	public static final String DIM_TECHNIQUE_RATIO = "techniqueRatio";
	public static final String DIM_POLYPHONY = "polyphonyDepth";
	public static final String DIM_NOTE_DENSITY = "noteDensityPerMeasure";
	public static final String DIM_LYRIC_VOCAB = "lyricVocabularyRatio";
	public static final String DIM_DRUM_VARIETY = "drumVarietyRatio";

	/** provisional saturation caps for the blended index (tuned against library percentiles later) */
	private static final Map<String, Double> CAPS = new LinkedHashMap<String, Double>();
	/** provisional weights; dimensions absent (NaN) drop out and renormalize */
	private static final Map<String, Double> WEIGHTS = new LinkedHashMap<String, Double>();

	static {
		CAPS.put(DIM_RANGE, 48.0);
		CAPS.put(DIM_PITCH_ENTROPY, 5.0);
		CAPS.put(DIM_PITCHCLASS_ENTROPY, 3.46);
		CAPS.put(DIM_LEAP_RATIO, 1.0);
		CAPS.put(DIM_DURATION_ENTROPY, 4.0);
		CAPS.put(DIM_BAR_VARIETY, 1.0);
		CAPS.put(DIM_DYNAMIC_STDDEV, 40.0);
		CAPS.put(DIM_TECHNIQUE_RATIO, 0.5);
		CAPS.put(DIM_POLYPHONY, 8.0);
		CAPS.put(DIM_NOTE_DENSITY, 30.0);
		CAPS.put(DIM_LYRIC_VOCAB, 1.0);
		CAPS.put(DIM_DRUM_VARIETY, 1.0);

		WEIGHTS.put(DIM_BAR_VARIETY, 0.20);
		WEIGHTS.put(DIM_POLYPHONY, 0.15);
		WEIGHTS.put(DIM_NOTE_DENSITY, 0.15);
		WEIGHTS.put(DIM_PITCH_ENTROPY, 0.10);
		WEIGHTS.put(DIM_PITCHCLASS_ENTROPY, 0.10);
		WEIGHTS.put(DIM_LEAP_RATIO, 0.10);
		WEIGHTS.put(DIM_DURATION_ENTROPY, 0.10);
		WEIGHTS.put(DIM_DYNAMIC_STDDEV, 0.05);
		WEIGHTS.put(DIM_TECHNIQUE_RATIO, 0.05);
		WEIGHTS.put(DIM_LYRIC_VOCAB, 0.05);
		// drum variety only meaningful when a kit exists; weight applies when present
		WEIGHTS.put(DIM_DRUM_VARIETY, 0.10);
	}

	private TGRichnessMetrics() {
	}

	/** Raw dimension vector; entries that cannot be computed are omitted (not NaN). */
	public static Map<String, Double> dimensions(TGQCSongView view) {
		Map<String, Double> dims = new LinkedHashMap<String, Double>();

		List<TrackInfo> pitched = view.pitchedTracks();
		List<NoteRec> allNotes = new ArrayList<NoteRec>();
		for (TrackInfo track : pitched) {
			allNotes.addAll(track.notes);
		}

		if (!allNotes.isEmpty()) {
			int minPitch = Integer.MAX_VALUE;
			int maxPitch = Integer.MIN_VALUE;
			Map<Integer, Integer> pitchHistogram = new HashMap<Integer, Integer>();
			Map<Integer, Integer> classHistogram = new HashMap<Integer, Integer>();
			int techniques = 0;

			for (NoteRec note : allNotes) {
				if (note.pitch < minPitch) {
					minPitch = note.pitch;
				}
				if (note.pitch > maxPitch) {
					maxPitch = note.pitch;
				}
				bump(pitchHistogram, Integer.valueOf(note.pitch));
				bump(classHistogram, Integer.valueOf(((note.pitch % 12) + 12) % 12));
				if (note.palmMute || note.tremoloPicking) {
					techniques++;
				}
			}
			dims.put(DIM_RANGE, Double.valueOf(maxPitch - minPitch));
			dims.put(DIM_PITCH_ENTROPY, Double.valueOf(entropyBits(pitchHistogram, allNotes.size())));
			dims.put(DIM_PITCHCLASS_ENTROPY, Double.valueOf(entropyBits(classHistogram, allNotes.size())));
			dims.put(DIM_TECHNIQUE_RATIO, Double.valueOf((double) techniques / allNotes.size()));
		}

		if (view.getTotalMeasures() > 0 && !allNotes.isEmpty()) {
			dims.put(DIM_NOTE_DENSITY, Double.valueOf((double) allNotes.size() / view.getTotalMeasures()));
		}

		// melodic leap share + duration vocabulary per track, averaged where defined
		List<Double> leapRatios = new ArrayList<Double>();
		Map<Integer, Integer> durationHistogram = new HashMap<Integer, Integer>();
		List<Double> barVarieties = new ArrayList<Double>();
		List<Double> dynamicStdDevs = new ArrayList<Double>();
		for (TrackInfo track : pitched) {
			if (track.notes.size() < 8) {
				continue;
			}
			List<NoteRec> ordered = new ArrayList<NoteRec>(track.notes);
			Collections.sort(ordered, byTick());
			int leaps = 0;
			int motions = 0;
			int previousPitch = -1;
			boolean previousTied = false;
			for (NoteRec note : ordered) {
				if (previousPitch >= 0 && !note.tied && !previousTied) {
					motions++;
					if (Math.abs(note.pitch - previousPitch) >= 3) {
						leaps++;
					}
				}
				previousPitch = note.pitch;
				previousTied = note.tied;
				bump(durationHistogram, Integer.valueOf(durationBucket(note.durationTicks)));
			}
			if (motions > 0) {
				leapRatios.add(Double.valueOf((double) leaps / motions));
			}
			Double variety = barVariety(track);
			if (variety != null) {
				barVarieties.add(variety);
			}
			if (track.notes.size() >= 32) {
				dynamicStdDevs.add(Double.valueOf(TGQCMetrics.velocityStdDev(track)));
			}
		}
		putAverage(dims, DIM_LEAP_RATIO, leapRatios);
		putAverage(dims, DIM_BAR_VARIETY, barVarieties);
		putAverage(dims, DIM_DYNAMIC_STDDEV, dynamicStdDevs);
		if (!durationHistogram.isEmpty() && allNotes.size() > 8) {
			dims.put(DIM_DURATION_ENTROPY, Double.valueOf(entropyBits(durationHistogram, allNotes.size())));
		}

		// texture: distinct pitches sharing a sixteenth-grid bucket - counts both
		// cross-track layering and within-track chord thickness, so solo material
		// gets a meaningful depth too
		if (!allNotes.isEmpty()) {
			Map<Long, Set<Integer>> buckets = new HashMap<Long, Set<Integer>>();
			long grid = TGQCSongView.quarterTime() / 4;
			for (TrackInfo track : pitched) {
				for (NoteRec note : track.notes) {
					Set<Integer> bucket = buckets.get(Long.valueOf(note.tick / grid));
					if (bucket == null) {
						bucket = new HashSet<Integer>();
						buckets.put(Long.valueOf(note.tick / grid), bucket);
					}
					bucket.add(Integer.valueOf(note.pitch));
				}
			}
			if (!buckets.isEmpty()) {
				double total = 0;
				for (Set<Integer> bucket : buckets.values()) {
					total += bucket.size();
				}
				dims.put(DIM_POLYPHONY, Double.valueOf(total / buckets.size()));
			}
		}

		// lyric vocabulary diversity (songs/choirs)
		int lyricTotal = 0;
		Set<String> lyricDistinct = new HashSet<String>();
		for (TrackInfo track : view.tracksWithRole(TGQCSongView.ROLE_VOCALS)) {
			for (String token : track.lyricTokens) {
				String cleaned = token.toLowerCase();
				lyricTotal++;
				lyricDistinct.add(cleaned);
			}
		}
		if (lyricTotal > 0) {
			dims.put(DIM_LYRIC_VOCAB, Double.valueOf((double) lyricDistinct.size() / lyricTotal));
		}

		// drum groove variety when a kit exists
		List<TrackInfo> drums = view.drumTracks();
		if (!drums.isEmpty()) {
			double[] variety = TGQCMetrics.drumBarVariety(drums.get(0));
			if (!Double.isNaN(variety[2]) && variety[1] >= 8) {
				dims.put(DIM_DRUM_VARIETY, Double.valueOf(variety[2]));
			}
		}

		return dims;
	}

	/**
	 * Provisional blended richness index 0..100. Saturating caps and weights
	 * are placeholders until per-category baselines are derived from
	 * library-wide percentile statistics; treat cross-genre comparisons with
	 * care until then.
	 */
	public static double compositeIndex(Map<String, Double> dims) {
		double weighted = 0;
		double weightSum = 0;
		for (Map.Entry<String, Double> entry : WEIGHTS.entrySet()) {
			Double value = dims.get(entry.getKey());
			if (value == null || Double.isNaN(value.doubleValue())) {
				continue;
			}
			Double cap = CAPS.get(entry.getKey());
			double capped = cap == null ? value.doubleValue() : Math.min(1.0, value.doubleValue() / cap.doubleValue());
			weighted += capped * entry.getValue().doubleValue();
			weightSum += entry.getValue().doubleValue();
		}
		return weightSum == 0 ? 0 : Math.max(0, Math.min(100, 100 * weighted / weightSum));
	}

	// ------------------------------------------------------------------ internals

	private static java.util.Comparator<NoteRec> byTick() {
		return new java.util.Comparator<NoteRec>() {
			public int compare(NoteRec a, NoteRec b) {
				return Long.compare(a.tick, b.tick);
			}
		};
	}

	private static void bump(Map<Integer, Integer> histogram, Integer key) {
		Integer count = histogram.get(key);
		histogram.put(key, Integer.valueOf(count == null ? 1 : count.intValue() + 1));
	}

	private static double entropyBits(Map<Integer, Integer> histogram, int total) {
		if (total <= 0 || histogram.size() <= 1) {
			return 0;
		}
		double entropy = 0;
		for (Integer count : histogram.values()) {
			double p = count.doubleValue() / total;
			if (p > 0) {
				entropy -= p * (Math.log(p) / Math.log(2));
			}
		}
		return entropy;
	}

	/** power-of-two bucket over note durations (dotted values fold into neighbours) */
	private static int durationBucket(long durationTicks) {
		if (durationTicks <= 0) {
			return 0;
		}
		int bucket = 0;
		long value = durationTicks;
		while (value > 1 && bucket < 12) {
			value /= 2;
			bucket++;
		}
		return bucket;
	}

	/**
	 * Share of non-empty bars whose pattern is unique within the track -
	 * melodic/rhythmic development instead of one riff repeated. Null for
	 * tracks with fewer than 8 content bars.
	 *
	 * Keys carry measure-relative eighth-note-quantized onsets and exact
	 * pitches, deliberately without velocity or absolute ticks: velocity
	 * jitter, tempo-map drift AND unreliable GP3/GP4 measure-header starts
	 * (measured jumping millions of ticks between consecutive bars) all made
	 * every bar look unique, pinning the ratio at 1.00 even on literal riff
	 * repetitions. Positions are therefore normalized per measure against
	 * that measure's first note onset.
	 */
	private static Double barVariety(TrackInfo track) {
		Map<Integer, Long> measureFirstTick = new HashMap<Integer, Long>();
		for (NoteRec note : track.notes) {
			Long first = measureFirstTick.get(Integer.valueOf(note.measure));
			if (first == null || note.tick < first.longValue()) {
				measureFirstTick.put(Integer.valueOf(note.measure), Long.valueOf(note.tick));
			}
		}
		Map<Integer, Set<String>> bars = new HashMap<Integer, Set<String>>();
		long grid = TGQCSongView.quarterTime() / 2;
		for (NoteRec note : track.notes) {
			if (note.tied) {
				continue;
			}
			String key = ((note.tick - measureFirstTick.get(Integer.valueOf(note.measure)).longValue()) / grid) + ":" + note.pitch;
			Set<String> bar = bars.get(Integer.valueOf(note.measure));
			if (bar == null) {
				bar = new HashSet<String>();
				bars.put(Integer.valueOf(note.measure), bar);
			}
			bar.add(key);
		}
		if (bars.size() < 8) {
			return null;
		}
		Set<String> patterns = new HashSet<String>();
		for (Set<String> bar : bars.values()) {
			List<String> parts = new ArrayList<String>(bar);
			Collections.sort(parts);
			patterns.add(join(parts));
		}
		return Double.valueOf((double) patterns.size() / bars.size());
	}

	private static void putAverage(Map<String, Double> dims, String key, List<Double> values) {
		if (values.isEmpty()) {
			return;
		}
		double sum = 0;
		for (Double value : values) {
			sum += value.doubleValue();
		}
		dims.put(key, Double.valueOf(sum / values.size()));
	}

	private static String join(List<String> parts) {
		StringBuilder sb = new StringBuilder();
		for (String part : parts) {
			sb.append(part).append(',');
		}
		return sb.toString();
	}
}