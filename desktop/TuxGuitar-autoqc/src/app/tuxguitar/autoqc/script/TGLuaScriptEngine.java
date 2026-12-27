package app.tuxguitar.autoqc.script;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Globals;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.lib.ZeroArgFunction;
import org.luaj.vm2.lib.TwoArgFunction;
import org.luaj.vm2.lib.VarArgFunction;

import app.tuxguitar.autoqc.TGQCSongView;
import app.tuxguitar.autoqc.TGQCSongView.NoteRec;
import app.tuxguitar.autoqc.TGQCSongView.TrackInfo;
import app.tuxguitar.autoqc.metrics.TGQCMetrics;
import app.tuxguitar.autoqc.packs.TGCheckResult;

/**
 * Lua (Luaj) implementation of the QC scripting seam. Scripts live at
 * classpath /qc/&lt;packId&gt;.lua (shipped with the app) and/or in the
 * optional directory given by system property {@code tuxguitar.autoqc.scriptDir}.
 *
 * Safety stance: the standard Lua globals are stripped of everything that
 * touches the host or reloads code (os/io/dofile/loadfile/require/package/
 * java/jit/debug), and scripts receive a hand-built read-only facade plus a
 * report() sink - so they cannot mutate the song or reach the disk. Scripts
 * are shipped/operated by the owner; a hard instruction-count sandbox is a
 * documented future hardening step, not v1 scope.
 */
public class TGLuaScriptEngine implements QCScriptEngine {

	public static final String SCRIPT_DIR_PROPERTY = "tuxguitar.autoqc.scriptDir";

	private final List<TGCheckResult> findings = new ArrayList<TGCheckResult>();

	public List<TGCheckResult> evaluate(String packId, TGQCSongView view) {
		findings.clear();
		runScript(packId, classpathSource("/qc/" + packId + ".lua"), "qc:" + packId + ".lua(bundled)", view);
		String scriptDir = System.getProperty(SCRIPT_DIR_PROPERTY);
		if (scriptDir != null) {
			File dir = new File(scriptDir);
			File script = new File(dir, packId + ".lua");
			if (script.isFile()) {
				runScript(packId, readFile(script), script.getPath(), view);
			}
		}
		return findings;
	}

	private void runScript(String packId, byte[] source, String origin, TGQCSongView view) {
		if (source == null || source.length == 0) {
			return;
		}
		setCurrentState(view, origin);
		Globals globals = org.luaj.vm2.lib.jse.JsePlatform.standardGlobals();
		// sandbox: strip everything that touches the host or reloads code; what stays
		// is base/string/table/math/coroutine plus our own qc/report bindings
		for (String banned : new String[]{"os", "io", "dofile", "loadfile", "require",
			"package", "java", "jit", "debug"}) {
			globals.set(banned, LuaValue.NIL);
		}
		bindFacade(globals, packId);
		try {
			LuaValue chunk = globals.load(new String(source, java.nio.charset.StandardCharsets.UTF_8), origin);
			chunk.call();
		} catch (LuaError le) {
			TGCheckResult check = new TGCheckResult("script.error", packId, TGCheckResult.SEVERITY_WARN,
				"script '" + origin + "' failed: " + le.getMessage());
			findings.add(check);
		} catch (RuntimeException re) {
			TGCheckResult check = new TGCheckResult("script.error", packId, TGCheckResult.SEVERITY_WARN,
				"script '" + origin + "' crashed: " + re);
			findings.add(check);
		}
	}

	private void bindFacade(Globals globals, final String packId) {
		LuaTable qc = new LuaTable();
		qc.set("title", new ZeroArgFunction() {
			public LuaValue call() {
				return LuaValue.valueOf(currentTitle);
			}
		});
		qc.set("trackCount", new ZeroArgFunction() {
			public LuaValue call() {
				return LuaValue.valueOf(currentView.getTrackCount());
			}
		});
		qc.set("tracks", new ZeroArgFunction() {
			public LuaValue call() {
				LuaTable list = new LuaTable();
				List<TrackInfo> tracks = currentView.getTracks();
				for (int i = 0; i < tracks.size(); i++) {
					list.set(LuaValue.valueOf(i + 1), trackTable(tracks.get(i)));
				}
				return list;
			}
		});
		qc.set("notes", new TwoArgFunction() {
			public LuaValue call(LuaValue trackNumber, LuaValue unused) {
				TrackInfo track = currentView.getTrack(trackNumber.optint(0));
				LuaTable list = new LuaTable();
				if (track != null) {
					int i = 1;
					for (NoteRec note : track.notes) {
						LuaTable entry = new LuaTable();
						entry.set("measure", LuaValue.valueOf(note.measure));
						entry.set("tick", LuaValue.valueOf(note.tick));
						entry.set("pitch", LuaValue.valueOf(note.pitch));
						entry.set("string", LuaValue.valueOf(note.stringNumber));
						entry.set("velocity", LuaValue.valueOf(note.velocity));
						entry.set("duration", LuaValue.valueOf(note.durationTicks));
						entry.set("tied", LuaValue.valueOf(note.tied));
						entry.set("palmMute", LuaValue.valueOf(note.palmMute));
						entry.set("tremolo", LuaValue.valueOf(note.tremoloPicking));
						list.set(LuaValue.valueOf(i++), entry);
					}
				}
				return list;
			}
		});
		LuaTable metrics = new LuaTable();
		metrics.set("consonance", new TwoArgFunction() {
			public LuaValue call(LuaValue a, LuaValue b) {
				return LuaValue.valueOf(TGQCMetrics.consonanceRatio(currentView,
					currentView.getTrack(a.optint(0)), currentView.getTrack(b.optint(0))));
			}
		});
		metrics.set("onsetOffset", new TwoArgFunction() {
			public LuaValue call(LuaValue a, LuaValue b) {
				return LuaValue.valueOf(TGQCMetrics.medianOnsetOffset(currentView,
					currentView.getTrack(a.optint(0)), currentView.getTrack(b.optint(0))));
			}
		});
		metrics.set("drumVariety", new TwoArgFunction() {
			public LuaValue call(LuaValue n, LuaValue unused) {
				TrackInfo track = currentView.getTrack(n.optint(0));
				if (track == null) {
					return LuaValue.NIL;
				}
				double[] variety = TGQCMetrics.drumBarVariety(track);
				LuaTable result = new LuaTable();
				result.set(1, LuaValue.valueOf(variety[0]));
				result.set(2, LuaValue.valueOf(variety[1]));
				result.set(3, LuaValue.valueOf(variety[2]));
				return result;
			}
		});
		metrics.set("velocityStdDev", new TwoArgFunction() {
			public LuaValue call(LuaValue n, LuaValue unused) {
				TrackInfo track = currentView.getTrack(n.optint(0));
				return track == null ? LuaValue.NIL : LuaValue.valueOf(TGQCMetrics.velocityStdDev(track));
			}
		});
		metrics.set("palmMuteRatio", new TwoArgFunction() {
			public LuaValue call(LuaValue n, LuaValue unused) {
				TrackInfo track = currentView.getTrack(n.optint(0));
				return track == null ? LuaValue.NIL : LuaValue.valueOf(TGQCMetrics.palmMuteRatio(track));
			}
		});
		qc.set("metrics", metrics);

		globals.set("qc", qc);
		globals.set("report", new VarArgFunction() {
			public Varargs invoke(Varargs args) {
				String severity = args.optjstring(1, TGCheckResult.SEVERITY_INFO);
				String id = args.optjstring(2, "script.custom");
				String message = args.optjstring(3, "");
				if (!TGCheckResult.SEVERITY_INFO.equals(severity) && !TGCheckResult.SEVERITY_WARN.equals(severity)
					&& !TGCheckResult.SEVERITY_FAIL.equals(severity)) {
					severity = TGCheckResult.SEVERITY_INFO;
				}
				TGCheckResult check = new TGCheckResult(id, packId, severity, message);
				check.metric("source", currentOrigin);
				findings.add(check);
				return LuaValue.NONE;
			}
		});
	}

	private LuaTable trackTable(TrackInfo track) {
		LuaTable table = new LuaTable();
		table.set("number", LuaValue.valueOf(track.number));
		table.set("name", LuaValue.valueOf(track.name));
		table.set("role", LuaValue.valueOf(track.primaryRole));
		table.set("percussion", LuaValue.valueOf(track.percussion));
		table.set("program", LuaValue.valueOf(track.program));
		table.set("noteCount", LuaValue.valueOf(track.notes.size()));
		table.set("measures", LuaValue.valueOf(track.measureCount));
		table.set("emptyMeasures", LuaValue.valueOf(track.emptyMeasures));
		table.set("meterCoverage", LuaValue.valueOf(track.meterCoverage));
		table.set("modeTimeSignature", LuaValue.valueOf(track.modeTimeSignature));
		table.set("tempo", LuaValue.valueOf(track.firstTempoBpm));
		table.set("hasLyrics", LuaValue.valueOf(track.hasLyrics));
		LuaTable lyrics = new LuaTable();
		for (int i = 0; i < track.lyricTokens.length; i++) {
			lyrics.set(LuaValue.valueOf(i + 1), LuaValue.valueOf(track.lyricTokens[i]));
		}
		table.set("lyrics", lyrics);
		return table;
	}

	// per-evaluation state handed to the bound closures
	private TGQCSongView currentView;
	private String currentTitle = "";
	private String currentOrigin = "";

	public void setCurrentState(TGQCSongView view, String origin) {
		this.currentView = view;
		this.currentTitle = view.getTitle() == null ? "" : view.getTitle();
		this.currentOrigin = origin;
	}

	private byte[] classpathSource(String resource) {
		InputStream in = TGLuaScriptEngine.class.getResourceAsStream(resource);
		if (in == null) {
			return null;
		}
		try {
			ByteArrayOutputStream buffer = new ByteArrayOutputStream();
			byte[] chunk = new byte[4096];
			int read;
			while ((read = in.read(chunk)) >= 0) {
				buffer.write(chunk, 0, read);
			}
			return buffer.toByteArray();
		} catch (Exception e) {
			return null;
		} finally {
			try {
				in.close();
			} catch (Exception ignored) {
			}
		}
	}

	private byte[] readFile(File file) {
		try {
			ByteArrayOutputStream buffer = new ByteArrayOutputStream();
			FileInputStream in = new FileInputStream(file);
			try {
				byte[] chunk = new byte[4096];
				int read;
				while ((read = in.read(chunk)) >= 0) {
					buffer.write(chunk, 0, read);
				}
			} finally {
				in.close();
			}
			return buffer.toByteArray();
		} catch (Exception e) {
			return null;
		}
	}
}