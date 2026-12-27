package app.tuxguitar.autoqc.packs;

import java.util.LinkedHashMap;
import java.util.Map;

/** One mechanical QC finding. Read-only by contract - fixes go through actions/MCP tools. */
public class TGCheckResult {

	public static final String SEVERITY_INFO = "info";
	public static final String SEVERITY_WARN = "warn";
	public static final String SEVERITY_FAIL = "fail";

	public String id;
	public String packId;
	public String severity = SEVERITY_INFO;
	public String message;
	/** optional hint naming an MCP tool that can act on this finding, e.g. "set_tempo" */
	public String fixHint;
	public Map<String, Object> metric = new LinkedHashMap<String, Object>();

	public TGCheckResult(String id, String packId, String severity, String message) {
		this.id = id;
		this.packId = packId;
		this.severity = severity;
		this.message = message;
	}

	public TGCheckResult metric(String key, Object value) {
		metric.put(key, value);
		return this;
	}

	public TGCheckResult fixHint(String hint) {
		this.fixHint = hint;
		return this;
	}
}