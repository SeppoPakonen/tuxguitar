package app.tuxguitar.io.tgs;

import app.tuxguitar.io.base.TGFileFormatDetector;
import app.tuxguitar.io.base.TGSongReader;
import app.tuxguitar.io.plugin.TGSongReaderPlugin;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.plugin.TGPluginException;

public class TgsSongReaderPlugin extends TGSongReaderPlugin {

	public static final String MODULE_ID = "tuxguitar-tgs";

	public TgsSongReaderPlugin() {
		super(true);
	}

	public String getModuleId(){
		return MODULE_ID;
	}

	protected TGSongReader createInputStream(TGContext context) throws TGPluginException {
		return new TgsSongReader();
	}

	protected TGFileFormatDetector createFileFormatDetector(TGContext context) throws TGPluginException {
		return null;
	}
}