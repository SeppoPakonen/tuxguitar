package app.tuxguitar.io.tgs;

import app.tuxguitar.io.base.TGSongWriter;
import app.tuxguitar.io.plugin.TGSongWriterPlugin;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.plugin.TGPluginException;

public class TgsSongWriterPlugin extends TGSongWriterPlugin {

	public static final String MODULE_ID = "tuxguitar-tgs";

	public TgsSongWriterPlugin() {
		super();
	}

	public String getModuleId(){
		return MODULE_ID;
	}

	protected TGSongWriter createOutputStream(TGContext context) throws TGPluginException {
		return new TgsSongWriter();
	}
}