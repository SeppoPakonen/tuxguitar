package app.tuxguitar.autoqc.packs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;

/**
 * Feel & meter axis pack (wired 2027-01-02 on Seppo's directive).
 * Surfaces the frozen library stack inside the app, rule-only:
 *  - whole-track eighth/sixteenth=trioli declaration => swing (Seppo blanket
 *    ruling 2026-12-30); partial declarations get the deploy-config review flag
 *  - notation-truth odd verdicts via the feel_train/meter_gate.py cascade over
 *    CONT/ODD/OPEN signature classes (validated 17/19 vs Seppo's B2 verdicts)
 * The neural model path stays library-side (deploy frozen); this pack never
 * infers, it reports notation and declarations only.
 */
public class FeelPack implements TGQCPack {

	// mirror of feel_train/meter_gate.py -- provenance and validation recorded there
	private static final Set<String> CONT = new HashSet<String>(Arrays.asList(
		"4/4", "2/4", "3/4", "2/2", "4/2", "6/8", "9/8", "12/8", "3/8",
		"6/16", "12/16", "8/4", "12/4", "4/1", "2/1", "8/8", "2/8", "1/4",
		"4/8", "16/8", "32/8"));
	private static final Set<String> ODD = new HashSet<String>(Arrays.asList(
		"5/4", "7/4", "5/8", "7/8", "11/8", "13/8", "14/8", "9/16", "10/4",
		"11/16", "7/16", "10/8"));
	private static final int DECL_MIN_MEASURES = 8;

	public String id() {
		return "feel";
	}

	public String displayName() {
		return "Feel & meter";
	}

	public boolean matches(TGQCSongView view) {
		return true; // the feel axis applies to every song
	}

	public List<TGCheckResult> run(TGQCSongView view) {
		List<TGCheckResult> results = new ArrayList<TGCheckResult>();

		// 1) triplet-feel declarations (playback flags in the score)
		boolean declaredSwing = false;
		for (TrackInfo t : view.getTracks()) {
			int e = t.tripletFeelEighthMeasures;
			int s = t.tripletFeelSixteenthMeasures;
			if (t.measureCount >= DECL_MIN_MEASURES && e == t.measureCount) {
				declaredSwing = true;
				TGCheckResult check = new TGCheckResult("feel.declaration_swing", id(),
					TGCheckResult.SEVERITY_INFO,
					String.format("track %d: whole track marked 8ths=trioli (%d/%d measures) => swing by ruling",
						t.number, e, t.measureCount));
				check.metric("track", Integer.valueOf(t.number));
				check.metric("declaredMeasures", Integer.valueOf(e));
				results.add(check);
			} else if (t.measureCount >= DECL_MIN_MEASURES && s == t.measureCount) {
				declaredSwing = true;
				TGCheckResult check = new TGCheckResult("feel.declaration_swing_sixteenth", id(),
					TGCheckResult.SEVERITY_INFO,
					String.format("track %d: whole track marked 16ths=trioli (%d/%d measures) => swing by ruling",
						t.number, s, t.measureCount));
				check.metric("track", Integer.valueOf(t.number));
				results.add(check);
			} else if ((e > 0 || s > 0) && t.measureCount >= DECL_MIN_MEASURES) {
				TGCheckResult check = new TGCheckResult("feel.partial_declaration", id(),
					TGCheckResult.SEVERITY_WARN,
					String.format("track %d carries a PARTIAL triplet-feel declaration (%d+%d of %d measures) - review-flag per deploy config rule 3",
						t.number, e, s, t.measureCount));
				check.metric("partialShare", Double.valueOf((double) (e + s) / t.measureCount));
				results.add(check);
			}
		}

		// 2) notation-truth cascade over aggregated measure signatures
		Map<String, Integer> sigs = new HashMap<String, Integer>();
		int total = 0;
		for (TrackInfo t : view.getTracks()) {
			for (Map.Entry<String, Integer> en : t.meterCounts.entrySet()) {
				Integer old = sigs.get(en.getKey());
				sigs.put(en.getKey(), Integer.valueOf(old == null ? en.getValue().intValue()
					: old.intValue() + en.getValue().intValue()));
				total += en.getValue().intValue();
			}
		}
		if (total == 0) {
			TGCheckResult check = new TGCheckResult("feel.no_meter_data", id(), TGCheckResult.SEVERITY_INFO,
				"no readable time signatures in the song - meter axis silent");
			results.add(check);
			return results;
		}
		int contM = 0;
		int oddM = 0;
		StringBuilder mix = new StringBuilder();
		List<Map.Entry<String, Integer>> sorted = new ArrayList<Map.Entry<String, Integer>>(sigs.entrySet());
		java.util.Collections.sort(sorted, new java.util.Comparator<Map.Entry<String, Integer>>() {
			public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
				return b.getValue().intValue() - a.getValue().intValue();
			}
		});
		for (Map.Entry<String, Integer> en : sorted) {
			int n = en.getValue().intValue();
			if (CONT.contains(en.getKey())) {
				contM += n;
			} else if (ODD.contains(en.getKey())) {
				oddM += n;
			}
			if (mix.length() < 60) {
				if (mix.length() > 0) {
					mix.append(' ');
				}
				mix.append(en.getKey()).append(':').append(n);
			}
		}
		double c = (double) contM / total;
		double o = (double) oddM / total;
		double p = 1 - c - o;
		String verdict;
		boolean midzone = false;
		if (o + p <= 0.05) {
			verdict = "NOT-ODD (stray measures ignored)";
		} else if (o >= 0.80) {
			verdict = "ODD (uniform true odd)";
		} else if (p >= 0.50 && o < 0.15) {
			verdict = "TEST (open-class dominant, parked pending external oracle)";
		} else if (o >= 0.15 && c < 0.85) {
			verdict = "ODD (shifting / non-reducible mix)";
		} else {
			verdict = "NOT-ODD (container-dominant)";
			midzone = o > 0.05 && o < 0.15;
		}
		TGCheckResult check = new TGCheckResult("feel.notation_verdict", id(),
			TGCheckResult.SEVERITY_INFO,
			String.format("meter truth: %s | odd share %.0f%% open share %.0f%% | %s",
				verdict, o * 100, p * 100, mix));
		check.metric("oddShare", Double.valueOf(o));
		check.metric("openShare", Double.valueOf(p));
		check.metric("midzone", Boolean.valueOf(midzone));
		results.add(check);

		// 3) summary line combining both axes with the library's precedence
		String summary;
		if (declaredSwing) {
			summary = "swing by whole-track declaration"
				+ (verdict.startsWith("ODD") ? " (also notated odd - odd-edge family)" : "");
		} else {
			summary = verdict.startsWith("ODD") ? "odd-meter" : "straight/container";
		}
		TGCheckResult sum = new TGCheckResult("feel.classification", id(), TGCheckResult.SEVERITY_INFO, summary);
		sum.metric("declaredSwing", Boolean.valueOf(declaredSwing));
		sum.metric("notationVerdict", verdict);
		results.add(sum);
		return results;
	}
}