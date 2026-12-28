package app.tuxguitar.autoqc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.tuxguitar.autoqc.classify.TGAutoQCClassifier.Result;
import app.tuxguitar.autoqc.packs.TGCheckResult;

/**
 * The AutoQC result object: category verdict + quality score + the detailed,
 * agent-actionable finding list. Serialized through {@link TGAutoQCJson}.
 */
public class AutoQCReport {

	/** v3 adds the neural suggestion block (model-leads-rules-explain layer) */
	public static final String RULE_VERSION = "v3";

	private Result classify;
	private List<TGCheckResult> checks = new ArrayList<TGCheckResult>();
	private List<String> packs = new ArrayList<String>();
	private int score = 100;
	private long durationMs;
	private TGQCSongView view;

	/** The view the engine analysed - kept so callers can serialize without rebuilding it. */
	public TGQCSongView getView() {
		return view;
	}

	public void setView(TGQCSongView view) {
		this.view = view;
	}

	public Result getClassify() {
		return classify;
	}

	public void setClassify(Result classify) {
		this.classify = classify;
	}

	public List<TGCheckResult> getChecks() {
		return checks;
	}

	public List<String> getPacks() {
		return packs;
	}

	public int getScore() {
		return score;
	}

	public void setScore(int score) {
		this.score = score;
	}

	public long getDurationMs() {
		return durationMs;
	}

	public void setDurationMs(long durationMs) {
		this.durationMs = durationMs;
	}

	public String getGrade() {
		return score >= 80 ? "good" : score >= 60 ? "ok" : "poor";
	}

	public Map<String, Object> toMap(TGQCSongView view) {
		Map<String, Object> root = new LinkedHashMap<String, Object>();
		root.put("engine", "tuxguitar-autoqc");
		root.put("ruleVersion", RULE_VERSION);
		root.put("durationMs", Long.valueOf(durationMs));

		Map<String, Object> song = new LinkedHashMap<String, Object>();
		song.put("title", view.getTitle());
		song.put("artist", view.getArtist());
		song.put("tracks", Integer.valueOf(view.getTrackCount()));
		song.put("measures", Integer.valueOf(view.getTotalMeasures()));
		song.put("notes", Integer.valueOf(view.totalNotes()));
		root.put("song", song);

		root.put("category", classify.category.getLabel());
		root.put("confidence", Double.valueOf(classify.confidence));
		root.put("rationale", classify.rationale);
		// Genre evidence quality: a win backed by title/path text alone never proves the
		// tab content's genre, so it is kept but flagged degraded (Seppo's ruling).
		root.put("genreEvidence", classify.winnerTextOnly
			? "title-only (degraded)"
			: (classify.signals.get("winner_structural_points") != null
				&& classify.signals.get("winner_structural_points").doubleValue() > 0 ? "structural" : "none"));
		root.put("drumsOnly", Boolean.valueOf(classify.drumsOnly));
		root.put("singleInstrument", Boolean.valueOf(classify.singleInstrument));

		// Neural layer state: available=false means no model shipped or it failed
		// to load (QC then runs rules-only); led=true means the posterior cleared
		// the 0.6 gate and owns the category above.
		Map<String, Object> neural = new LinkedHashMap<String, Object>();
		neural.put("available", Boolean.valueOf(classify.neuralAvailable));
		neural.put("problem", classify.neuralLoadProblem);
		neural.put("filled", classify.neuralFilled);
		neural.put("label", classify.neuralLabel);
		neural.put("maxProb", Double.valueOf(classify.neuralMaxProb));
		neural.put("led", Boolean.valueOf(classify.neuralLed));
		neural.put("suggestion", classify.neuralSuggestion == null
			? null : classify.neuralSuggestion.getLabel());
		neural.put("ruleCategory", classify.ruleCategory == null
			? null : classify.ruleCategory.getLabel());
		root.put("neural", neural);

		root.put("score", Integer.valueOf(score));
		root.put("grade", getGrade());
		root.put("packs", packs);

		Map<String, Object> richness = new LinkedHashMap<String, Object>();
		Map<String, Double> dims = app.tuxguitar.autoqc.richness.TGRichnessMetrics.dimensions(view);
		for (Map.Entry<String, Double> entry : dims.entrySet()) {
			richness.put(entry.getKey(), entry.getValue());
		}
		richness.put("index", Double.valueOf(app.tuxguitar.autoqc.richness.TGRichnessMetrics.compositeIndex(dims)));
		root.put("richness", richness);

		List<Object> checkList = new ArrayList<Object>();
		for (TGCheckResult check : checks) {
			Map<String, Object> entry = new LinkedHashMap<String, Object>();
			entry.put("id", check.id);
			entry.put("pack", check.packId);
			entry.put("severity", check.severity);
			entry.put("message", check.message);
			entry.put("fixHint", check.fixHint);
			entry.put("metric", check.metric);
			checkList.add(entry);
		}
		root.put("checks", checkList);
		return root;
	}

	public String toJson(TGQCSongView view) {
		return TGAutoQCJson.write(toMap(view));
	}
}