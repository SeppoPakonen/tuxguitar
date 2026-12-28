package app.tuxguitar.autoqc.classify;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.oululinux.convnet.ModelIO;
import org.oululinux.convnet.Net;

/**
 * Neural genre layer for AutoQC (Seppo ruling 2026-12-27: model leads, rules
 * explain). Loads the trained dense net shipped in share/qc/model/ (classpath
 * /qc/model/, overridable with -Dtuxguitar.autoqc.modelDir=<dir>) and turns
 * the classifier's mechanical signals + richness dimensions into a softmax
 * posterior over the 16-genre training vocabulary.
 *
 * The GATE lives in the engine caller: this class only proposes. Normalization
 * mirrors GenreTrainer/GrooveInfer exactly - v=(raw-p5)/(p95-p5) clamped to
 * [0,1], zero/negative span (constant feature) maps to 0.5 - so in-app
 * posteriors match the offline harness bit-for-bit.
 *
 * Failure policy: any problem loading the model disables the layer silently
 * (available=false + loadProblem); quality control must never break because
 * an optional artifact is missing or corrupt.
 */
public final class TGNeuralGenre {

	/** Posterior at or above which the model leads and overrides the rule winner. */
	public static final double LEAD_THRESHOLD = 0.6;

	/** Optional filesystem override for the model directory. */
	public static final String MODEL_DIR_PROPERTY = "tuxguitar.autoqc.modelDir";

	private static final String CLASSPATH_DIR = "/qc/model";
	private static final String[] RESOURCE_NAMES = {
		"labels_vocab.txt", "scaler_norm.tsv", "genre_model.txt"
	};

	public static final class Suggestion {
		public boolean available;
		public String loadProblem;
		/** Training-vocabulary label of the argmax class (null when unavailable). */
		public String label;
		public double maxProb;
		/** Enum home for the label, or null when the category has no TGCategory yet. */
		public TGCategory category;
		/** Features the live song view omitted and the p50 filler stood in for
		 *  (mirrors export_matrix.py's imputation policy exactly). */
		public List<String> filled = new ArrayList<String>();
	}

	private static volatile boolean attempted;
	private static List<String> vocab = new ArrayList<String>();
	private static String[] featNames = new String[0];
	private static double[] lo = new double[0];
	private static double[] mid = new double[0];
	private static double[] span = new double[0];
	private static Net net;
	private static String problem;
	private static Map<String, TGCategory> byLabel;

	private TGNeuralGenre() {
	}

	/** Drops cached state so the next suggest() reloads (tests / hot model swap). */
	public static synchronized void reset() {
		attempted = false;
		vocab = new ArrayList<String>();
		featNames = new String[0];
		lo = new double[0];
		mid = new double[0];
		span = new double[0];
		net = null;
		problem = null;
	}

	/**
	 * @param signals  classifier Result.signals (bpm, roles, programs, ...)
	 * @param richness TGRichnessMetrics.dimensions(view) (rangeSemitones, ...)
	 *                 - together these cover the 26 training features.
	 */
	public static Suggestion suggest(Map<String, Double> signals,
			Map<String, Double> richness) {
		ensureLoaded();
		Suggestion s = new Suggestion();
		if (problem != null || net == null) {
			s.loadProblem = problem != null ? problem : "model not loaded";
			return s;
		}
		float[] x = new float[featNames.length];
		for (int f = 0; f < featNames.length; f++) {
			Double raw = signals.get(featNames[f]);
			if (raw == null && richness != null) {
				raw = richness.get(featNames[f]);
			}
			double value;
			if (raw == null || raw.isInfinite() || raw.isNaN()) {
				// The live view omits e.g. lyricVocabularyRatio on instrumental
				// songs and drumVarietyRatio without an 8+ bar kit; training rows
				// got export_matrix.py's p50 imputation for exactly these cases,
				// so mirror it instead of refusing the whole inference.
				value = mid[f];
				s.filled.add(featNames[f]);
			} else {
				value = raw.doubleValue();
			}
			double v;
			if (span[f] > 1e-9) {
				v = (value - lo[f]) / span[f];
				if (v < 0) {
					v = 0;
				}
				if (v > 1) {
					v = 1;
				}
			} else {
				v = 0.5;
			}
			x[f] = (float) v;
		}
		float[] probs;
		try {
			probs = net.probabilities(x);
		} catch (RuntimeException re) {
			// e.g. scaler rows disagree with the model's input dimension
			s.loadProblem = "inference failed: " + re;
			return s;
		}
		int pred = 0;
		float maxP = probs[0];
		for (int c = 1; c < probs.length; c++) {
			if (probs[c] > maxP) {
				maxP = probs[c];
				pred = c;
			}
		}
		s.available = true;
		s.label = vocab.get(pred);
		s.maxProb = maxP;
		if (byLabel == null) {
			byLabel = new HashMap<String, TGCategory>();
			for (TGCategory c : TGCategory.values()) {
				byLabel.put(c.getLabel(), c);
			}
		}
		s.category = byLabel.get(s.label);
		return s;
	}

	private static synchronized void ensureLoaded() {
		if (attempted) {
			return;
		}
		attempted = true;
		try {
			List<String> vocabLines = readText("labels_vocab.txt");
			for (String line : vocabLines) {
				if (!line.trim().isEmpty()) {
					vocab.add(line.trim());
				}
			}
			int k = vocab.size();
			if (k == 0) {
				throw new IOException("empty labels_vocab.txt");
			}
			List<String> scalerLines = readText("scaler_norm.tsv");
			List<String> names = new ArrayList<String>();
			List<Double> lows = new ArrayList<Double>();
			List<Double> mids = new ArrayList<Double>();
			List<Double> spans = new ArrayList<Double>();
			for (String line : scalerLines) {
				if (line.trim().isEmpty()) {
					continue;
				}
				String[] parts = line.split("\t");
				names.add(parts[0].trim());
				lows.add(Double.valueOf(parseOr(parts[1], 0)));
				mids.add(Double.valueOf(parseOr(parts.length > 2 ? parts[2] : "0", 0)));
				spans.add(Double.valueOf(parseOr(parts[3], 0) - parseOr(parts[1], 0)));
			}
			if (names.isEmpty()) {
				throw new IOException("empty scaler_norm.tsv");
			}
			featNames = names.toArray(new String[0]);
			lo = new double[featNames.length];
			mid = new double[featNames.length];
			span = new double[featNames.length];
			for (int i = 0; i < featNames.length; i++) {
				lo[i] = lows.get(i).doubleValue();
				mid[i] = mids.get(i).doubleValue();
				span[i] = spans.get(i).doubleValue();
			}
			net = ModelIO.load(modelFile("genre_model.txt"));
			problem = null;
		} catch (Throwable t) {
			net = null;
			problem = t.getClass().getSimpleName() + ": " + t.getMessage();
		}
	}

	private static File modelFile(String name) throws IOException {
		String dirOverride = System.getProperty(MODEL_DIR_PROPERTY);
		if (dirOverride != null) {
			File f = new File(dirOverride, name);
			if (f.isFile()) {
				return f;
			}
		}
		// classpath resource: extract to a temp file (ModelIO only takes Files)
		InputStream in = TGNeuralGenre.class.getResourceAsStream(CLASSPATH_DIR + "/" + name);
		if (in == null) {
			throw new IOException("model resource not found: " + CLASSPATH_DIR + "/" + name);
		}
		try {
			File tmp = File.createTempFile("tg-neural-", ".bin");
			tmp.deleteOnExit();
			OutputStream out = new FileOutputStream(tmp);
			try {
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) > 0) {
					out.write(buf, 0, n);
				}
			} finally {
				out.close();
			}
			return tmp;
		} finally {
			in.close();
		}
	}

	private static List<String> readText(String name) throws IOException {
		String dirOverride = System.getProperty(MODEL_DIR_PROPERTY);
		if (dirOverride != null) {
			File f = new File(dirOverride, name);
			if (f.isFile()) {
				return linesFrom(f);
			}
		}
		InputStream in = TGNeuralGenre.class.getResourceAsStream(CLASSPATH_DIR + "/" + name);
		if (in == null) {
			throw new IOException("resource not found: " + CLASSPATH_DIR + "/" + name);
		}
		try {
			StringBuilder sb = new StringBuilder();
			java.io.InputStreamReader r = new java.io.InputStreamReader(in, StandardCharsets.UTF_8);
			char[] buf = new char[4096];
			int n;
			while ((n = r.read(buf)) > 0) {
				sb.append(buf, 0, n);
			}
			r.close();
			List<String> out = new ArrayList<String>();
			for (String line : sb.toString().split("\n")) {
				out.add(line);
			}
			return out;
		} finally {
			in.close();
		}
	}

	private static List<String> linesFrom(File file) throws IOException {
		List<String> out = new ArrayList<String>();
		java.io.InputStream fi = new java.io.FileInputStream(file);
		try {
			java.io.BufferedReader r = new java.io.BufferedReader(
				new java.io.InputStreamReader(fi, StandardCharsets.UTF_8));
			String line;
			while ((line = r.readLine()) != null) {
				out.add(line);
			}
			r.close();
		} finally {
			fi.close();
		}
		return out;
	}

	private static double parseOr(String s, double fallback) {
		try {
			return Double.parseDouble(s);
		} catch (NumberFormatException e) {
			return fallback;
		}
	}
}