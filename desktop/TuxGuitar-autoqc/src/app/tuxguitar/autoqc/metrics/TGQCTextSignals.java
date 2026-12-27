package app.tuxguitar.autoqc.metrics;

/**
 * Shared title/text keyword signals, used by both the classifier and the rule
 * packs so keyword knowledge lives in exactly one place. English-first with a
 * few Finnish terms; deliberately conservative (word-boundary-free substring
 * matches, callers pass lower-cased text).
 */
public final class TGQCTextSignals {

	private static final String[] LESSON = {"lesson", "exercise", "scale", "arpeggio", "etude", "étude",
		"study", "drill", "harjoitus", "opetus", "course", "tutorial", "play-along", "play along"};
	private static final String[] METAL = {"metal", "death", "black metal", "thrash", "hardcore", "doom", "metalli"};
	private static final String[] ROCK = {"rock", "rolled"};
	private static final String[] POP = {"pop ", "- pop", "pop)", "ballad"};
	private static final String[] JAZZ = {"jazz", "swing", "bebop", "fusion", " blues", "- blues"};
	private static final String[] HIPHOP = {"hip hop", "hip-hop", "hiphop", "rap", "trap", "r&b"};
	private static final String[] ACOUSTIC = {"acoustic", "akustinen", "fingerstyle", "unplugged"};
	private static final String[] CLASSICAL = {"symphony", "concerto", "prelude", "fugue", "sonata",
		"opus", "bwv", "classical", "orchestral", "konserto"};
	private static final String[] CHOIR = {"choir", "acapella", "a cappella", "kuoro", "satb", "gospel"};

	private TGQCTextSignals() {
	}

	public static boolean lessonKeywords(String lowerCaseText) {
		return any(lowerCaseText, LESSON);
	}

	public static boolean metalKeywords(String lowerCaseText) {
		return any(lowerCaseText, METAL);
	}

	public static boolean rockKeywords(String lowerCaseText) {
		return any(lowerCaseText, ROCK);
	}

	public static boolean popKeywords(String lowerCaseText) {
		return any(lowerCaseText, POP);
	}

	public static boolean jazzKeywords(String lowerCaseText) {
		return any(lowerCaseText, JAZZ);
	}

	public static boolean hiphopKeywords(String lowerCaseText) {
		return any(lowerCaseText, HIPHOP);
	}

	public static boolean acousticKeywords(String lowerCaseText) {
		return any(lowerCaseText, ACOUSTIC);
	}

	public static boolean classicalKeywords(String lowerCaseText) {
		return any(lowerCaseText, CLASSICAL);
	}

	public static boolean choirKeywords(String lowerCaseText) {
		return any(lowerCaseText, CHOIR);
	}

	private static boolean any(String haystack, String[] needles) {
		for (String needle : needles) {
			if (haystack.contains(needle)) {
				return true;
			}
		}
		return false;
	}
}