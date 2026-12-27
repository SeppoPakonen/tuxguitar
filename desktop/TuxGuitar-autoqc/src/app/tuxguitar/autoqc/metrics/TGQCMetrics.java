package app.tuxguitar.autoqc.metrics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.NoteRec;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;

/**
 * Shared mechanical primitives used by both the built-in rule packs and the
 * Lua script layer - single implementation, no duplicated metric code.
 */
public final class TGQCMetrics {

	/** semitone distances (mod 12) considered consonant for harmony scoring */
	private static final Set<Integer> CONSONANT = new HashSet<Integer>(Arrays.asList(0, 2, 3, 4, 7, 8, 9));

	/** onset alignment tolerance in ticks (an eighth note at QUARTER_TIME=960 is 480) */
	public static final long ONSET_TOLERANCE = 120;

	/** sixteenth-note grid used to quantize drum patterns for variety hashing */
	public static final long DRUM_GRID = TGQCSongView.quarterTime() / 4;

	private TGQCMetrics() {
	}

	/**
	 * Consonance ratio between two pitched tracks: for beat positions where both
	 * tracks have notes, the share of simultaneous intervals whose semitone
	 * distance (mod 12) is consonant. Returns NaN when there are no aligned pairs.
	 */
	public static double consonanceRatio(TGQCSongView view, TrackInfo a, TrackInfo b) {
		Map<Long, List<Integer>> pitchesA = onsetsByTick(a);
		Map<Long, List<Integer>> pitchesB = onsetsByTick(b);
		int consonant = 0;
		int total = 0;
		for (Map.Entry<Long, List<Integer>> entry : pitchesA.entrySet()) {
			List<Integer> nearby = nearest(pitchesB, entry.getKey().longValue());
			if (nearby == null) {
				continue;
			}
			for (Integer pa : entry.getValue()) {
				for (Integer pb : nearby) {
					int distance = Math.abs(pa.intValue() - pb.intValue()) % 12;
					total++;
					if (CONSONANT.contains(Integer.valueOf(distance))) {
						consonant++;
					}
				}
			}
		}
		return total == 0 ? Double.NaN : (double) consonant / total;
	}

	/** Median absolute tick offset between onsets of two tracks (rhythmic sync check). */
	public static double medianOnsetOffset(TGQCSongView view, TrackInfo a, TrackInfo b) {
		List<Long> offsets = new ArrayList<Long>();
		Map<Long, List<Integer>> pitchesA = onsetsByTick(a);
		Map<Long, List<Integer>> pitchesB = onsetsByTick(b);
		for (Long tick : pitchesA.keySet()) {
			List<Integer> nearby = nearest(pitchesB, tick.longValue());
			if (nearby != null) {
				offsets.add(Long.valueOf(Math.abs(tick.longValue() - nearestTick(pitchesB, tick.longValue()))));
			}
		}
		if (offsets.isEmpty()) {
			return Double.NaN;
		}
		long[] sorted = new long[offsets.size()];
		for (int i = 0; i < sorted.length; i++) {
			sorted[i] = offsets.get(i).longValue();
		}
		Arrays.sort(sorted);
		return sorted[sorted.length / 2];
	}

	/**
	 * Drum pattern variety: distinct bar patterns divided by non-empty bars.
	 * A kit repeating one comp all song scores near 0; varied writing approaches 1.
	 * Returns {uniqueBars, nonEmptyBars, ratio}.
	 *
	 * Keys carry measure-relative sixteenth-quantized positions and percussion
	 * pitch only - no velocity, no absolute ticks: velocity jitter, tempo-map
	 * drift and unreliable GP3/GP4 measure-header starts all made every bar
	 * unique in measurements (ratio pinned at 1.00 even on one-comp songs),
	 * destroying discrimination. Positions are normalized per measure against
	 * that measure's first note onset.
	 */
	public static double[] drumBarVariety(TrackInfo drums) {
		Map<Integer, Long> measureFirstTick = new HashMap<Integer, Long>();
		for (NoteRec note : drums.notes) {
			Long first = measureFirstTick.get(Integer.valueOf(note.measure));
			if (first == null || note.tick < first.longValue()) {
				measureFirstTick.put(Integer.valueOf(note.measure), Long.valueOf(note.tick));
			}
		}
		Map<Integer, Set<String>> bars = new HashMap<Integer, Set<String>>();
		for (NoteRec note : drums.notes) {
			String key = ((note.tick - measureFirstTick.get(Integer.valueOf(note.measure)).longValue()) / DRUM_GRID) + ":" + note.pitch;
			Set<String> bar = bars.get(Integer.valueOf(note.measure));
			if (bar == null) {
				bar = new HashSet<String>();
				bars.put(Integer.valueOf(note.measure), bar);
			}
			bar.add(key);
		}
		Set<String> patterns = new HashSet<String>();
		for (Set<String> bar : bars.values()) {
			List<String> parts = new ArrayList<String>(bar);
			java.util.Collections.sort(parts);
			patterns.add(join(parts));
		}
		int unique = patterns.size();
		int total = bars.size();
		double ratio = total == 0 ? Double.NaN : (double) unique / total;
		return new double[]{unique, total, ratio};
	}

	/** Velocity standard deviation across a track's notes (dynamic range proxy). */
	public static double velocityStdDev(TrackInfo track) {
		if (track.notes.size() < 2) {
			return 0;
		}
		double sum = 0;
		for (NoteRec note : track.notes) {
			sum += note.velocity;
		}
		double mean = sum / track.notes.size();
		double variance = 0;
		for (NoteRec note : track.notes) {
			variance += (note.velocity - mean) * (note.velocity - mean);
		}
		return Math.sqrt(variance / track.notes.size());
	}

	/** Lyric coverage: lyric tokens vs non-rest beats on the same track. */
	public static double lyricCoverage(TrackInfo track) {
		if (track.nonRestBeats <= 0 || track.lyricTokens.length == 0) {
			return Double.NaN;
		}
		return (double) track.lyricTokens.length / track.nonRestBeats;
	}

	/** Share of a track's notes carrying palm-mute marks (metal/heavy-riff signal). */
	public static double palmMuteRatio(TrackInfo track) {
		if (track.notes.isEmpty()) {
			return 0;
		}
		int marked = 0;
		for (NoteRec note : track.notes) {
			if (note.palmMute) {
				marked++;
			}
		}
		return (double) marked / track.notes.size();
	}

	/** Count of tremolo-picking marks (melodic-death/black-metal signal). */
	public static int tremoloPickCount(TrackInfo track) {
		int count = 0;
		for (NoteRec note : track.notes) {
			if (note.tremoloPicking) {
				count++;
			}
		}
		return count;
	}

	/** Count of notes using at least one technique effect (hammer/slide handled caller-side). */
	public static boolean usesTechniqueMarks(TrackInfo track) {
		for (NoteRec note : track.notes) {
			if (note.palmMute || note.tremoloPicking) {
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ internals

	private static Map<Long, List<Integer>> onsetsByTick(TrackInfo track) {
		Map<Long, List<Integer>> result = new HashMap<Long, List<Integer>>();
		for (NoteRec note : track.notes) {
			if (note.tied) {
				continue; // tied continuations are not new onsets
			}
			List<Integer> list = result.get(Long.valueOf(note.tick));
			if (list == null) {
				list = new ArrayList<Integer>();
				result.put(Long.valueOf(note.tick), list);
			}
			list.add(Integer.valueOf(note.pitch));
		}
		return result;
	}

	private static List<Integer> nearest(Map<Long, List<Integer>> map, long tick) {
		Long key = nearestTick(map, tick);
		return key == null ? null : map.get(key);
	}

	private static Long nearestTick(Map<Long, List<Integer>> map, long tick) {
		Long best = null;
		long bestDelta = Long.MAX_VALUE;
		for (Long candidate : map.keySet()) {
			long delta = Math.abs(candidate.longValue() - tick);
			if (delta <= ONSET_TOLERANCE && delta < bestDelta) {
				bestDelta = delta;
				best = candidate;
			}
		}
		return best;
	}

	private static long quantize(long tick) {
		return (tick / DRUM_GRID) * DRUM_GRID;
	}

	private static String join(List<String> parts) {
		StringBuilder sb = new StringBuilder();
		for (String part : parts) {
			sb.append(part).append(',');
		}
		return sb.toString();
	}
}