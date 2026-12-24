package app.tuxguitar.player.impl.midiport.lv2;

import app.tuxguitar.player.impl.midiport.lv2.jni.LV2Plugin;

public class LV2MidiPluginValidator implements LV2PluginValidator {

	@Override
	public boolean validate(LV2Plugin plugin) {
		if( plugin == null ) {
			return false;
		}
		if( plugin.getName() == null ) {
			System.err.println("Name not found: " + plugin.getUri());
			return false;
		}
		String category = plugin.getCategory();
		boolean instrument = category != null && category.toLowerCase().indexOf("instrument") >= 0;
		return (instrument && plugin.getMidiInputPortCount() > 0 && plugin.getAudioOutputPortCount() > 0);
	}
}
