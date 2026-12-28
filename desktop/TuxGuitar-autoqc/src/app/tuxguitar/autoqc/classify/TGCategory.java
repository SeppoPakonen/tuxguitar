package app.tuxguitar.autoqc.classify;

/** Mechanical AutoQC categories (Seppo's taxonomy, 2026-12-27). */
public enum TGCategory {
	ROCK("rock"),
	METAL("metal"),
	POP("pop"),
	JAZZ("jazz"),
	HIPHOP_RAP("hiphop/rap"),
	ACOUSTIC_BAND("acoustic band"),
	CLASSICAL("classic"),
	CHOIR_ACAPPELLA("choir/acapella"),
	GUITAR_LESSON("guitar lesson"),
	BASS_LESSON("bass lesson"),
	DRUMS_LESSON("drums lesson"),
	PIANO_LESSON("piano lesson"),
	COUNTRY("country"),
	ELECTRONIC("electronic"),
	GAME_CINEMATIC("game/cinematic"),
	INSTRUMENTAL_SCORE("instrumental score"),
	OTHER("other/unsorted");

	private final String label;

	TGCategory(String label) {
		this.label = label;
	}

	public String getLabel() {
		return label;
	}
}