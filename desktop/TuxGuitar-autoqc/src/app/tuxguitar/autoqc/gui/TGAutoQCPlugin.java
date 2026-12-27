package app.tuxguitar.autoqc.gui;

import app.tuxguitar.app.tools.custom.TGToolItemPlugin;
import app.tuxguitar.util.TGContext;

/**
 * Tools-menu entry point for the AutoQC window: mechanical category
 * classification + rule-pack findings over the open song, read-only.
 */
public class TGAutoQCPlugin extends TGToolItemPlugin {

	public static final String MODULE_ID = "tuxguitar-autoqc";

	protected void doAction(TGContext context) {
		new TGAutoQCWindow(context).show();
	}

	protected String getItemName() {
		return "autoqc.run";
	}

	public String getModuleId() {
		return MODULE_ID;
	}
}