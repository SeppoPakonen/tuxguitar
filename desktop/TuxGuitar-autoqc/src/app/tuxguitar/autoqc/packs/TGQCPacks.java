package app.tuxguitar.autoqc.packs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The MVP rule-pack registry (2026-12-27); extend with new packs/categories over time. */
public final class TGQCPacks {

	private static final List<TGQCPack> ALL = new ArrayList<TGQCPack>(Arrays.<TGQCPack>asList(
		new BandPack(),
		new DrumsOnlyPack(),
		new LessonsPack(),
		new FeelPack()
	));

	private TGQCPacks() {
	}

	public static List<TGQCPack> all() {
		return ALL;
	}
}