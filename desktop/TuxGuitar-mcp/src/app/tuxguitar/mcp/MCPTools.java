package app.tuxguitar.mcp;

import app.tuxguitar.app.TuxGuitar;
import app.tuxguitar.app.ui.TGApplication;
import app.tuxguitar.app.view.component.tab.Caret;
import app.tuxguitar.app.view.component.tab.TablatureEditor;
import app.tuxguitar.document.TGDocumentContextAttributes;
import app.tuxguitar.document.TGDocumentManager;
import app.tuxguitar.editor.action.TGActionProcessor;
import app.tuxguitar.editor.action.channel.TGUpdateChannelAction;
import app.tuxguitar.editor.action.duration.TGSetDurationAction;
import app.tuxguitar.editor.action.track.TGSetTrackLyricsAction;
import app.tuxguitar.graphics.control.TGMeasureImpl;
import app.tuxguitar.graphics.control.TGTrackImpl;
import app.tuxguitar.song.factory.TGFactory;
import app.tuxguitar.song.managers.TGSongManager;
import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGChannel;
import app.tuxguitar.song.models.TGDivisionType;
import app.tuxguitar.song.models.TGDuration;
import app.tuxguitar.song.models.effects.TGEffectBend;
import app.tuxguitar.song.models.effects.TGEffectGrace;
import app.tuxguitar.song.models.effects.TGEffectHarmonic;
import app.tuxguitar.song.models.effects.TGEffectTrill;
import app.tuxguitar.song.models.effects.TGEffectTremoloBar;
import app.tuxguitar.song.models.effects.TGEffectTremoloPicking;
import app.tuxguitar.song.models.TGLyric;
import app.tuxguitar.song.models.TGMarker;
import app.tuxguitar.song.models.TGMeasure;
import app.tuxguitar.song.models.TGMeasureHeader;
import app.tuxguitar.song.models.TGNote;
import app.tuxguitar.song.models.TGNoteEffect;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGString;
import app.tuxguitar.song.models.TGTempo;
import app.tuxguitar.song.models.TGText;
import app.tuxguitar.song.models.TGTimeSignature;
import app.tuxguitar.song.models.TGTrack;
import app.tuxguitar.song.models.TGVelocities;
import app.tuxguitar.song.models.TGVoice;
import app.tuxguitar.ui.UIApplication;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.TGSynchronizer;
import app.tuxguitar.util.error.TGErrorHandler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Tool registry for the MCP endpoint: introspection, navigation, track/channel
 * editing, note duration, and explicit lyric-syllable control.
 *
 * Design rules baked in here:
 * - Every model/view touch runs on the SWT UI thread (ui()), because the
 *   toolkit is not thread-safe; HTTP worker threads block on a latch instead.
 * - Mutations go through the action system (TGActionProcessor) so locking,
 *   undo buffers and refresh controllers behave exactly like GUI edits.
 * - Tools never throw across the protocol boundary: failures become
 *   {isError:true, content:[text]} results with actionable messages.
 */
public class MCPTools {

	public interface Handler {
		Object call(Map<String, Object> args) throws Exception;
	}

	public static class ToolDef {
		final String name;
		final String description;
		final Map<String, Object> schema;
		final boolean needsUi;
		final Handler handler;

		ToolDef(String name, String description, Map<String, Object> schema, boolean needsUi, Handler handler){
			this.name = name;
			this.description = description;
			this.schema = schema;
			this.needsUi = needsUi;
			this.handler = handler;
		}
	}

	private static TGContext context;
	// set by MCPPlugin for status reporting without coupling tools to the server lifecycle
	static MCPServer server;
	static Boolean configEnabled;

	private static final List<ToolDef> TOOLS = new ArrayList<ToolDef>();

	static {
		registerStatus();
		registerIntrospection();
		registerNavigation();
		registerHistory();
		registerTrackEditing();
		registerNoteEditing();
		registerLyrics();
		registerMusicXml();
	}

	public static void init(TGContext ctx) {
		context = ctx;
	}

	public static List<ToolDef> tools() {
		return TOOLS;
	}

	/** Dispatches one tools/call; never throws - protocol-level failures become error results. */
	public static Map<String, Object> call(String name, Map<String, Object> args) {
		ToolDef def = null;
		for(ToolDef candidate : TOOLS){
			if(candidate.name.equals(name)){
				def = candidate;
				break;
			}
		}
		if(def == null){
			return errorResult("Unknown tool '" + name + "'. Available tools: " + toolNames());
		}
		final ToolDef tool = def;
		try{
			Object result;
			if(tool.needsUi){
				result = ui(new Callable<Object>(){
					public Object call() throws Exception {
						return tool.handler.call(args);
					}
				});
			}else{
				result = tool.handler.call(args);
			}
			return textResult(result instanceof String ? (String)result : MCPJson.stringify(result));
		}catch(Throwable throwable){
			return errorResult("Tool '" + name + "' failed: " + rootMessage(throwable));
		}
	}

	private static String toolNames() {
		StringBuilder sb = new StringBuilder();
		for(ToolDef def : TOOLS){
			if(sb.length() > 0){
				sb.append(", ");
			}
			sb.append(def.name);
		}
		return sb.toString();
	}

	private static String rootMessage(Throwable throwable) {
		Throwable cursor = throwable;
		while(cursor.getCause() != null && cursor.getMessage() == null){
			cursor = cursor.getCause();
		}
		String message = cursor.getMessage();
		return message != null ? message : cursor.toString();
	}

	private static Map<String, Object> textResult(String text) {
		Map<String, Object> result = new LinkedHashMap<String, Object>();
		List<Object> content = new ArrayList<Object>();
		Map<String, Object> item = new LinkedHashMap<String, Object>();
		item.put("type", "text");
		item.put("text", text);
		content.add(item);
		result.put("content", content);
		result.put("isError", false);
		return result;
	}

	private static Map<String, Object> errorResult(String message) {
		Map<String, Object> result = textResult(message);
		result.put("isError", true);
		return result;
	}

	// ---------------------------------------------------------------- threading

	private static Object ui(final Callable<Object> task) throws Exception {
		UIApplication application = TGApplication.getInstance(context).getApplication();
		if(application.isInUiThread()){
			return task.call();
		}
		final Object[] out = new Object[1];
		final Throwable[] err = new Throwable[1];
		final CountDownLatch latch = new CountDownLatch(1);
		TGSynchronizer.getInstance(context).executeLater(new Runnable(){
			public void run(){
				try{
					out[0] = task.call();
				}catch(Throwable throwable){
					err[0] = throwable;
				}finally{
					latch.countDown();
				}
			}
		});
		if(!latch.await(20, TimeUnit.SECONDS)){
			throw new Exception("the UI thread did not answer within 20 seconds");
		}
		if(err[0] != null){
			throw new Exception(rootMessage(err[0]), err[0]);
		}
		return out[0];
	}

	// ---------------------------------------------------------------- argument helpers

	private static int intArg(Map<String, Object> args, String key) {
		Object value = args.get(key);
		if(!(value instanceof Number)){
			throw new IllegalArgumentException("argument '" + key + "' must be an integer, got: " + value);
		}
		return ((Number)value).intValue();
	}

	private static Integer optIntArg(Map<String, Object> args, String key) {
		Object value = args.get(key);
		if(value == null){
			return null;
		}
		if(!(value instanceof Number)){
			throw new IllegalArgumentException("argument '" + key + "' must be an integer, got: " + value);
		}
		return ((Number)value).intValue();
	}

	private static String strArg(Map<String, Object> args, String key) {
		Object value = args.get(key);
		if(!(value instanceof String) || ((String)value).length() == 0){
			throw new IllegalArgumentException("argument '" + key + "' must be a non-empty string");
		}
		return (String)value;
	}

	private static boolean boolArg(Map<String, Object> args, String key) {
		Object value = args.get(key);
		if(value instanceof Boolean){
			return (Boolean)value;
		}
		if("true".equals(value) || "false".equals(value)){
			return Boolean.valueOf((String)value);
		}
		throw new IllegalArgumentException("argument '" + key + "' must be a boolean, got: " + value);
	}

	private static void checkRange(String key, int value, int min, int max) {
		if(value < min || value > max){
			throw new IllegalArgumentException("argument '" + key + "' must be between " + min + " and " + max);
		}
	}

	// ---------------------------------------------------------------- model helpers

	private static TGSong song() {
		TGSong song = TGDocumentManager.getInstance(context).getSong();
		if(song == null){
			throw new IllegalStateException("no song is open in the editor");
		}
		return song;
	}

	private static TGSongManager songManager() {
		return TGDocumentManager.getInstance(context).getSongManager();
	}

	private static TGFactory factory() {
		return songManager().getFactory();
	}

	private static TGTrack trackByNumber(int number) {
		Iterator<TGTrack> tracks = song().getTracks();
		while(tracks.hasNext()){
			TGTrack track = tracks.next();
			if(track.getNumber() == number){
				return track;
			}
		}
		throw new IllegalArgumentException("no track with number " + number + "; open tracks: " + trackNumbers());
	}

	private static String trackNumbers() {
		StringBuilder sb = new StringBuilder();
		Iterator<TGTrack> tracks = song().getTracks();
		while(tracks.hasNext()){
			if(sb.length() > 0){
				sb.append(", ");
			}
			sb.append(tracks.next().getNumber());
		}
		return sb.length() == 0 ? "(none)" : sb.toString();
	}

	private static TGTrackImpl trackImpl(int number) {
		TGTrack track = trackByNumber(number);
		if(!(track instanceof TGTrackImpl)){
			throw new IllegalStateException("track " + number + " is not a controllable track implementation");
		}
		return (TGTrackImpl)track;
	}

	private static TGMeasure measureByNumber(TGTrack track, int number) {
		Iterator<TGMeasure> measures = track.getMeasures();
		while(measures.hasNext()){
			TGMeasure measure = measures.next();
			TGMeasureHeader header = measure.getHeader();
			if(header != null && header.getNumber() == number){
				return measure;
			}
		}
		throw new IllegalArgumentException("track " + track.getNumber() + " has no measure numbered " + number);
	}

	private static TGBeat beatAt(TGMeasure measure, int oneBasedIndex) {
		List<TGBeat> beats = measure.getBeats();
		if(beats == null || oneBasedIndex < 1 || oneBasedIndex > beats.size()){
			throw new IllegalArgumentException("beat index must be between 1 and " + (beats == null ? 0 : beats.size()));
		}
		return beats.get(oneBasedIndex - 1);
	}

	private static TGChannel channelOf(TGSong song, TGTrack track) {
		int channelId = track.getChannelId();
		if(channelId < 0){
			return null;
		}
		Iterator<TGChannel> channels = song.getChannels();
		while(channels.hasNext()){
			TGChannel channel = channels.next();
			if(channel.getChannelId() == channelId){
				return channel;
			}
		}
		return null;
	}

	private static Caret caret() {
		return TablatureEditor.getInstance(context).getTablature().getCaret();
	}

	private static void processAction(String actionName, Object... attributePairs) {
		TGActionProcessor processor = new TGActionProcessor(context, actionName);
		for(int i = 0 ; i + 1 < attributePairs.length ; i += 2 ){
			processor.setAttribute((String)attributePairs[i], attributePairs[i + 1]);
		}
		processor.process();
	}

	// ---------------------------------------------------------------- registrations

	private static void registerStatus() {
		TOOLS.add(new ToolDef("mcp_status",
			"Server state of the TuxGuitar MCP bridge: whether it is running, the port, and the persisted enable preference. Does not require an open song.",
			new SchemaBuilder().build(), false, new Handler(){
				public Object call(Map<String, Object> args) {
					Map<String, Object> status = new LinkedHashMap<String, Object>();
					status.put("module", "tuxguitar-mcp");
					status.put("version", MCPServer.VERSION);
					status.put("running", server != null && server.isRunning());
					status.put("port", server != null ? server.getPort() : null);
					status.put("enabledPreference", configEnabled);
					status.put("endpoint", "http://127.0.0.1:" + (server != null ? server.getPort() : MCPServer.DEFAULT_PORT) + "/mcp");
					return status;
				}
			}));
	}

	private static void registerIntrospection() {
		TOOLS.add(new ToolDef("get_song_info",
			"Metadata and shape of the song currently loaded in the focused editor tab: title/author/etc., track count, highest measure number. Call this first to orient.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					TGSong song = song();
					Map<String, Object> info = new LinkedHashMap<String, Object>();
					info.put("title", song.getName());
					info.put("author", song.getAuthor());
					info.put("artist", song.getArtist());
					info.put("album", song.getAlbum());
					info.put("writer", song.getWriter());
					info.put("transcriber", song.getTranscriber());
					info.put("comments", song.getComments());
					info.put("tracks", song.countTracks());
					int maxMeasure = 0;
					Iterator<TGTrack> tracks = song.getTracks();
					while(tracks.hasNext()){
						Iterator<TGMeasure> measures = tracks.next().getMeasures();
						while(measures.hasNext()){
							TGMeasureHeader header = measures.next().getHeader();
							if(header != null && header.getNumber() > maxMeasure){
								maxMeasure = header.getNumber();
							}
						}
					}
					info.put("maxMeasureNumber", maxMeasure);
					return info;
				}
			}));

		TOOLS.add(new ToolDef("list_tracks",
			"All tracks of the current song with channel/instrument data: number, name, MIDI channel (id/bank/program/volume/balance), mute/solo/percussion flags, capo offset, max fret, string tunings, measure count and lyric start measure. 'number' is the identifier used by every other tool.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					List<Object> list = new ArrayList<Object>();
					Iterator<TGTrack> tracks = song().getTracks();
					int index = 0;
					while(tracks.hasNext()){
						TGTrack track = tracks.next();
						Map<String, Object> entry = new LinkedHashMap<String, Object>();
						entry.put("number", track.getNumber());
						entry.put("index", index);
						entry.put("name", track.getName());
						TGChannel channel = channelOf(song(), track);
						if(channel != null){
							Map<String, Object> chan = new LinkedHashMap<String, Object>();
							chan.put("id", channel.getChannelId());
							chan.put("bank", channel.getBank());
							chan.put("program", channel.getProgram());
							chan.put("volume", channel.getVolume());
							chan.put("balance", channel.getBalance());
							chan.put("name", channel.getName());
							entry.put("channel", chan);
						}else{
							entry.put("channel", null);
						}
						entry.put("mute", track.isMute());
						entry.put("solo", track.isSolo());
						entry.put("percussion", track.isPercussion());
						entry.put("capo", track.getOffset());
						entry.put("maxFret", track.getMaxFret());
						List<Object> strings = new ArrayList<Object>();
						List<TGString> trackStrings = track.getStrings();
						if(trackStrings != null){
							for(TGString tgString : trackStrings){
								Map<String, Object> s = new LinkedHashMap<String, Object>();
								s.put("number", tgString.getNumber());
								s.put("pitch", tgString.getValue());
								strings.add(s);
							}
						}
						entry.put("strings", strings);
						int measureCount = 0;
						Iterator<TGMeasure> measures = track.getMeasures();
						while(measures.hasNext()){
							measures.next();
							measureCount ++;
						}
						entry.put("measures", measureCount);
						TGLyric lyrics = track.getLyrics();
						entry.put("lyricFrom", lyrics != null ? lyrics.getFrom() : null);
						list.add(entry);
						index ++;
					}
					return list;
				}
			}));

		TOOLS.add(new ToolDef("get_caret",
			"The current editor focus: focused track number, measure number, string, and position (ticks plus quarters). Reflects what a human sees selected right now.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					Caret caret = caret();
					Map<String, Object> focus = new LinkedHashMap<String, Object>();
					focus.put("track", caret.getTrack() != null ? caret.getTrack().getNumber() : null);
					focus.put("measure", caret.getMeasure() != null && caret.getMeasure().getHeader() != null ? caret.getMeasure().getHeader().getNumber() : null);
					focus.put("string", caret.getStringNumber());
					long position = caret.getPosition();
					focus.put("positionTicks", position);
					focus.put("positionQuarters", (double)position / TGDuration.QUARTER_TIME);
					focus.put("selectedDuration", caret.getDuration() != null ? formatDuration(caret.getDuration()) : null);
					return focus;
				}
			}));

		TOOLS.add(new ToolDef("get_measure",
			"Full structured dump of one measure: header state (time signature, tempo in USQ, repeats, volta bitmask, marker, clef, key, triplet feel) and every beat with voices, notes (string, fret, duration, velocity, tie, effects incl. bends/harmonics/graces) and annotation texts. Positions are quarters from the measure start. Use before editing to learn indices.",
			new SchemaBuilder()
				.integer("track", "track number (see list_tracks)")
				.integer("measure", "measure number")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					TGTrack track = trackByNumber(trackNumber);
					TGMeasure measure = measureByNumber(track, measureNumber);
					return measureDump(track, measure);
				}
			}));

		TOOLS.add(new ToolDef("get_lyrics",
			"Lyrics of a track as an indexed syllable list mapped onto actual beats. Syllable n belongs to the n-th NON-REST beat counted from the track's 'from' measure onward - the exact rule MusicXML export uses. Each match gives measure number and position; leftovers are listed with matched=false. Rest beats consume no syllable.",
			new SchemaBuilder()
				.integer("track", "track number")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					TGTrack track = trackByNumber(trackNumber);
					return lyricMapping(track);
				}
			}));
	}

	private static void registerNavigation() {
		TOOLS.add(new ToolDef("focus_track",
			"Move the editor focus (caret) to a track, like clicking its row in the editor. Selection change, undoable.",
			new SchemaBuilder()
				.integer("track", "track number to focus")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					TGTrack track = trackByNumber(trackNumber);
					processAction("action.track.goto", TGDocumentContextAttributes.ATTRIBUTE_TRACK, track);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("focusedTrack", track.getNumber());
					return result;
				}
			}));

		TOOLS.add(new ToolDef("move_caret",
			"Move the caret to a specific beat: track + measure numbers, optional 1-based beat index within the measure (default 1) and string number (default: keep current or first string). Clears the current selection unless keepSelection is true.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.optionalInteger("beat", "1-based beat index within the measure (default 1)")
				.optionalInteger("string", "string number (default: current or first)")
				.optionalBoolean("keepSelection", "true to keep an existing selection (default false)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					Integer beatIndex = optIntArg(args, "beat");
					if(beatIndex == null){
						beatIndex = 1;
					}
					TGTrackImpl track = trackImpl(trackNumber);
					TGMeasure measure = measureByNumber(track, measureNumber);
					if(!(measure instanceof TGMeasureImpl)){
						throw new IllegalStateException("measure " + measureNumber + " is not a controllable measure implementation");
					}
					TGBeat beat = beatAt(measure, beatIndex.intValue());
					Integer stringNumber = optIntArg(args, "string");
					if(stringNumber == null){
						stringNumber = caret().getStringNumber();
					}
					TGString targetString = null;
					List<TGString> strings = track.getStrings();
					if(strings != null){
						for(TGString tgString : strings){
							if(tgString.getNumber() == stringNumber.intValue()){
								targetString = tgString;
								break;
							}
						}
						if(targetString == null && !strings.isEmpty()){
							targetString = strings.get(0);
						}
					}
					if(targetString == null){
						throw new IllegalStateException("track " + trackNumber + " has no strings");
					}
					boolean keep = args.containsKey("keepSelection") && boolArg(args, "keepSelection");
					processAction("action.caret.move-to",
						TGDocumentContextAttributes.ATTRIBUTE_TRACK, track,
						TGDocumentContextAttributes.ATTRIBUTE_MEASURE, measure,
						TGDocumentContextAttributes.ATTRIBUTE_BEAT, beat,
						TGDocumentContextAttributes.ATTRIBUTE_STRING, targetString,
						TGDocumentContextAttributes.ATTRIBUTE_KEEP_SELECTION, Boolean.valueOf(keep));
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", track.getNumber());
					result.put("measure", measureNumber);
					result.put("beat", beatIndex);
					result.put("string", targetString.getNumber());
					return result;
				}
			}));
	}

	private static void registerHistory() {
		TOOLS.add(new ToolDef("undo",
			"Undo the last undoable editor action (the same buffer Ctrl+Z uses): recovers from a bad tool call. Actions applied outside the action system (set_track_flag) are NOT undoable.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					processAction("action.edit.undo");
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("operation", "undo");
					return result;
				}
			}));

		TOOLS.add(new ToolDef("redo",
			"Redo the last undone editor action (Ctrl+Y / Ctrl+Shift+Z equivalent).",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					processAction("action.edit.redo");
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("operation", "redo");
					return result;
				}
			}));
	}

	private static void registerTrackEditing() {
		TOOLS.add(new ToolDef("set_track_channel",
			"Update a track's MIDI channel attributes through the undoable channel action. Provide any subset of: volume (0-127), balance (0-127, 64=center), program (0-127 GM program), bank (0-127), instrumentName. Omitted fields keep their current values.",
			new SchemaBuilder()
				.integer("track", "track number")
				.optionalInteger("volume", "0-127")
				.optionalInteger("balance", "0-127")
				.optionalInteger("program", "0-127")
				.optionalInteger("bank", "0-127")
				.optionalString("instrumentName", "new instrument name")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					TGSong song = song();
					TGTrack track = trackByNumber(trackNumber);
					TGChannel channel = channelOf(song, track);
					if(channel == null){
						throw new IllegalStateException("track " + trackNumber + " references no MIDI channel");
					}
					TGActionProcessor processor = new TGActionProcessor(context, TGUpdateChannelAction.NAME);
					processor.setAttribute(TGDocumentContextAttributes.ATTRIBUTE_SONG, song);
					processor.setAttribute(TGDocumentContextAttributes.ATTRIBUTE_CHANNEL, channel);
					boolean any = false;
					Integer volume = optIntArg(args, "volume");
					if(volume != null){
						checkRange("volume", volume.intValue(), 0, 127);
						processor.setAttribute(TGUpdateChannelAction.ATTRIBUTE_VOLUME, Short.valueOf(volume.shortValue()));
						any = true;
					}
					Integer balance = optIntArg(args, "balance");
					if(balance != null){
						checkRange("balance", balance.intValue(), 0, 127);
						processor.setAttribute(TGUpdateChannelAction.ATTRIBUTE_BALANCE, Short.valueOf(balance.shortValue()));
						any = true;
					}
					Integer program = optIntArg(args, "program");
					if(program != null){
						checkRange("program", program.intValue(), 0, 127);
						processor.setAttribute(TGUpdateChannelAction.ATTRIBUTE_PROGRAM, Short.valueOf(program.shortValue()));
						any = true;
					}
					Integer bank = optIntArg(args, "bank");
					if(bank != null){
						checkRange("bank", bank.intValue(), 0, 127);
						processor.setAttribute(TGUpdateChannelAction.ATTRIBUTE_BANK, Short.valueOf(bank.shortValue()));
						any = true;
					}
					Object name = args.get("instrumentName");
					if(name instanceof String){
						processor.setAttribute(TGUpdateChannelAction.ATTRIBUTE_NAME, name);
						any = true;
					}
					if(!any){
						throw new IllegalArgumentException("provide at least one of volume/balance/program/bank/instrumentName");
					}
					processor.process();
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("channel", channel.getChannelId());
					return result;
				}
			}));

		TOOLS.add(new ToolDef("set_track_flag",
			"Set mute or solo on a track (direct model change + editor refresh; NOT undoable via the action system - use with care during automated sessions).",
			new SchemaBuilder()
				.integer("track", "track number")
				.optionalBoolean("mute", "true/false - omit to leave unchanged")
				.optionalBoolean("solo", "true/false - omit to leave unchanged")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					TGTrack track = trackByNumber(trackNumber);
					boolean changed = false;
					if(args.containsKey("mute")){
						track.setMute(boolArg(args, "mute"));
						changed = true;
					}
					if(args.containsKey("solo")){
						track.setSolo(boolArg(args, "solo"));
						changed = true;
					}
					if(!changed){
						throw new IllegalArgumentException("provide mute and/or solo");
					}
					TuxGuitar.getInstance().updateCache(true);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("mute", track.isMute());
					result.put("solo", track.isSolo());
					return result;
				}
			}));
	}

	private static void registerNoteEditing() {
		TOOLS.add(new ToolDef("set_note_duration",
			"Change the duration of every note in one voice of one beat (undoable). Duration syntax: 'n/d' with d in {1,2,4,8,16,32,64} plus up to two dots ('1/8.', '1/4..'), or word aliases whole/half/quarter/eighth/sixteenth/thirty-second/sixty-fourth with optional dots. Triplets are not supported yet.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.integer("beat", "1-based beat index within the measure")
				.optionalInteger("voice", "0-based voice index (default 0)")
				.string("duration", "e.g. '1/8.' or 'half'")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					int beatIndex = intArg(args, "beat");
					Integer voiceIndex = optIntArg(args, "voice");
					if(voiceIndex == null){
						voiceIndex = 0;
					}
					String durationText = strArg(args, "duration");
					TGTrack track = trackByNumber(trackNumber);
					TGMeasure measure = measureByNumber(track, measureNumber);
					TGBeat beat = beatAt(measure, beatIndex);
					TGVoice voice = beat.getVoice(voiceIndex.intValue());
					if(voice == null){
						throw new IllegalArgumentException("voice " + voiceIndex + " does not exist on beat " + beatIndex + "; inspect with get_measure");
					}
					TGDuration duration = parseDuration(durationText);
					processAction(TGSetDurationAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_BEAT, beat,
						TGDocumentContextAttributes.ATTRIBUTE_DURATION, duration,
						TGDocumentContextAttributes.ATTRIBUTE_VOICE, voice);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("measure", measureNumber);
					result.put("beat", beatIndex);
					result.put("voice", voiceIndex);
					result.put("duration", formatDuration(duration));
					return result;
				}
			}));
	}

	private static void registerLyrics() {
		TOOLS.add(new ToolDef("set_lyric_syllable",
			"Replace the syllable at a 0-based index in a track's lyric token list (indices map to non-rest beats, see get_lyrics). Undoable. The syllable must be a single token: no spaces or newlines; a lone '-' marks melisma continuation.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("index", "0-based syllable index")
				.string("syllable", "replacement token, no whitespace")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					return modifyLyrics("set", args);
				}
			}));

		TOOLS.add(new ToolDef("insert_lyric_syllable",
			"Insert a syllable at a 0-based index (== token count appends at the end), shifting later syllables to later beats. Undoable. Single token, no whitespace.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("index", "0-based insertion index (0..count)")
				.string("syllable", "token to insert, no whitespace")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					return modifyLyrics("insert", args);
				}
			}));

		TOOLS.add(new ToolDef("remove_lyric_syllable",
			"Remove the syllable at a 0-based index; later syllables shift earlier. Undoable.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("index", "0-based syllable index")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) {
					return modifyLyrics("remove", args);
				}
			}));
	}

	// ---------------------------------------------------------------- musicxml

	private static void registerMusicXml() {
		TOOLS.add(new ToolDef("export_measures_musicxml",
			"Export one track's measures as MusicXML (score-partwise) text. Defaults to the full measure range of the track; "
				+ "measure numbers in the output are preserved so the same document can be edited and fed back through "
				+ "replace_measures_from_musicxml. Contains notes, durations, chords, ties, fret/string notation and velocities.",
			new SchemaBuilder()
				.integer("track", "track number")
				.optionalInteger("measureFrom", "first measure number to include (default 1)")
				.optionalInteger("measureTo", "last measure number to include (default: the track's highest measure)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int trackNumber = intArg(args, "track");
					Integer from = optIntArg(args, "measureFrom");
					Integer to = optIntArg(args, "measureTo");
					TGTrack track = trackByNumber(trackNumber);
					int maxMeasure = 0;
					Iterator<TGMeasure> measures = track.getMeasures();
					while(measures.hasNext()){
						TGMeasure measure = measures.next();
						if(measure.getHeader() != null && measure.getHeader().getNumber() > maxMeasure){
							maxMeasure = measure.getHeader().getNumber();
						}
					}
					if(maxMeasure == 0){
						throw new IllegalArgumentException("track " + trackNumber + " has no measures");
					}
					if(from == null){
						from = Integer.valueOf(1);
					}
					if(to == null){
						to = Integer.valueOf(maxMeasure);
					}
					checkRange("measureFrom", from.intValue(), 1, maxMeasure);
					checkRange("measureTo", to.intValue(), from.intValue(), maxMeasure);
					return MusicXmlExport.exportPart(song(), track, from.intValue(), to.intValue());
				}
			}));

		TOOLS.add(new ToolDef("replace_measures_from_musicxml",
			"Replace the note content of existing measures with a MusicXML document (usually one previously returned by "
				+ "export_measures_musicxml). Every <measure number=N> whose N exists on the track is replaced wholesale; "
				+ "the whole operation is a single undoable step. Imported: notes, rests, durations (type/dots/triplets), "
				+ "chords, ties, fret/string positions, velocities; pitches without fret data are mapped onto the track's "
				+ "tunings. NOT imported (kept as-is): lyrics, tempo, markers, repeats, key/time/clef state, articulations "
				+ "and other effects. Only voice 1 per measure is supported.",
			new SchemaBuilder()
				.integer("track", "track number")
				.string("musicxml", "full MusicXML document text with exactly one part")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int trackNumber = intArg(args, "track");
					String xml = strArg(args, "musicxml");
					TGTrack track = trackByNumber(trackNumber);
					List<MusicXmlImporter.ParsedMeasure> parsed = MusicXmlImporter.parse(xml);
					// fail fast on unknown measures before touching anything
					for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
						measureByNumber(track, parsedMeasure.number);
					}
					List<String> warnings = tieBoundaryWarnings(track, parsed);
					final List<String> errors = new ArrayList<String>();
					TGMCPReplaceMeasuresAction.install(context);
					TGActionProcessor processor = new TGActionProcessor(context, TGMCPReplaceMeasuresAction.NAME);
					processor.setAttribute(TGDocumentContextAttributes.ATTRIBUTE_TRACK, track);
					processor.setAttribute(TGMCPReplaceMeasuresAction.ATTRIBUTE_MEASURES, parsed);
					processor.setAttribute(TGMCPReplaceMeasuresAction.ATTRIBUTE_ERRORS, errors);
					final Throwable[] caught = new Throwable[1];
					processor.setErrorHandler(new TGErrorHandler(){
						public void handleError(Throwable throwable){
							caught[0] = throwable;
						}
					});
					processor.processOnCurrentThread();
					if(caught[0] != null){
						throw new Exception(rootMessage(caught[0]), caught[0]);
					}
					if(errors.size() > 0){
						StringBuilder sb = new StringBuilder("replacement aborted, nothing changed:");
						for(String error : errors){
							sb.append("\n- ").append(error);
						}
						throw new IllegalArgumentException(sb.toString());
					}
					List<Integer> numbers = new ArrayList<Integer>();
					for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
						numbers.add(Integer.valueOf(parsedMeasure.number));
					}
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("replacedMeasures", numbers);
					result.put("warnings", warnings);
					result.put("note", "lyrics, tempo, markers and effects were not part of the import; existing track lyrics keep their alignment");
					return result;
				}
			}));
	}

	/** Notes tied across the edge of the replaced range keep their flag but the neighbouring measure was not touched. */
	private static List<String> tieBoundaryWarnings(TGTrack track, List<MusicXmlImporter.ParsedMeasure> parsed) {
		List<String> warnings = new ArrayList<String>();
		List<Integer> numbers = new ArrayList<Integer>();
		for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
			numbers.add(Integer.valueOf(parsedMeasure.number));
		}
		MusicXmlImporter.ParsedMeasure first = null;
		MusicXmlImporter.ParsedMeasure last = null;
		for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
			if(first == null || parsedMeasure.number < first.number){
				first = parsedMeasure;
			}
			if(last == null || parsedMeasure.number > last.number){
				last = parsedMeasure;
			}
		}
		boolean firstHasStop = false;
		boolean lastHasStart = false;
		for(MusicXmlImporter.ParsedBeat beat : first.beats){
			for(MusicXmlImporter.ParsedVoice voice : beat.voices.values()){
				for(MusicXmlImporter.ParsedSlot slot : voice.slots){
					if(slot.tieStop){
						firstHasStop = true;
					}
				}
			}
		}
		for(MusicXmlImporter.ParsedBeat beat : last.beats){
			for(MusicXmlImporter.ParsedVoice voice : beat.voices.values()){
				for(MusicXmlImporter.ParsedSlot slot : voice.slots){
					if(slot.tieStart){
						lastHasStart = true;
					}
				}
			}
		}
		if(firstHasStop && !numbers.contains(Integer.valueOf(first.number - 1))){
			warnings.add("measure " + first.number + " starts with a tied note but measure " + (first.number - 1)
				+ " was not replaced; the tie source may no longer match");
		}
		if(lastHasStart && !numbers.contains(Integer.valueOf(last.number + 1))){
			warnings.add("measure " + last.number + " ends with a tie start but measure " + (last.number + 1)
				+ " was not replaced; check the continuation manually");
		}
		return warnings;
	}

	// ---------------------------------------------------------------- lyrics plumbing

	private static Object modifyLyrics(String operation, Map<String, Object> args) {
		int trackNumber = intArg(args, "track");
		int index = intArg(args, "index");
		TGTrack track = trackByNumber(trackNumber);
		TGLyric lyrics = track.getLyrics();
		List<String> tokens;
		int from;
		if(lyrics == null){
			if("remove".equals(operation)){
				throw new IllegalStateException("track " + trackNumber + " has no lyrics to remove from");
			}
			TGLyric fresh = factory().newLyric();
			fresh.setFrom(1);
			fresh.setLyrics("");
			track.setLyrics(fresh);
			tokens = new ArrayList<String>();
			from = 1;
		}else{
			tokens = new ArrayList<String>(Arrays.asList(lyrics.getLyricBeats()));
			from = lyrics.getFrom();
		}
		if("set".equals(operation) || "insert".equals(operation)){
			String syllable = strArg(args, "syllable");
			if(syllable.trim().length() == 0 || !syllable.equals(syllable.trim())
				|| syllable.indexOf('\n') >= 0 || syllable.indexOf('\r') >= 0 || syllable.indexOf('\t') >= 0){
				throw new IllegalArgumentException("syllable must be a single token without surrounding or inner whitespace");
			}
		}
		if("set".equals(operation)){
			if(index < 0 || index >= tokens.size()){
				throw new IllegalArgumentException("index " + index + " out of range; track has " + tokens.size() + " syllables");
			}
			tokens.set(index, strArg(args, "syllable"));
		}else if("insert".equals(operation)){
			if(index < 0 || index > tokens.size()){
				throw new IllegalArgumentException("index " + index + " out of range; track has " + tokens.size() + " syllables (append at " + tokens.size() + ")");
			}
			tokens.add(index, strArg(args, "syllable"));
		}else{
			if(index < 0 || index >= tokens.size()){
				throw new IllegalArgumentException("index " + index + " out of range; track has " + tokens.size() + " syllables");
			}
			tokens.remove(index);
		}
		StringBuilder raw = new StringBuilder();
		for(String token : tokens){
			if(raw.length() > 0){
				raw.append(' ');
			}
			raw.append(token);
		}
		TGLyric updated = factory().newLyric();
		updated.setFrom(from);
		updated.setLyrics(raw.toString());
		processAction(TGSetTrackLyricsAction.NAME,
			TGDocumentContextAttributes.ATTRIBUTE_TRACK, track,
			TGDocumentContextAttributes.ATTRIBUTE_LYRIC, updated);
		Map<String, Object> result = new LinkedHashMap<String, Object>();
		result.put("ok", true);
		result.put("track", trackNumber);
		result.put("operation", operation);
		result.put("index", index);
		result.put("count", tokens.size());
		result.put("syllables", tokens);
		return result;
	}

	/** Mirrors MusicXMLLyricWriter's consumption: non-rest beats from 'from' onward eat tokens in order. */
	private static Object lyricMapping(TGTrack track) {
		Map<String, Object> result = new LinkedHashMap<String, Object>();
		result.put("track", track.getNumber());
		TGLyric lyrics = track.getLyrics();
		if(lyrics == null){
			result.put("hasLyrics", false);
			result.put("tokenCount", 0);
			result.put("syllables", new ArrayList<Object>());
			return result;
		}
		result.put("hasLyrics", true);
		int from = lyrics.getFrom();
		result.put("from", from);
		String[] tokens = lyrics.getLyricBeats();
		result.put("raw", lyrics.getLyrics());
		result.put("tokenCount", tokens.length);
		List<Object> matches = new ArrayList<Object>();
		int index = 0;
		Iterator<TGMeasure> measures = track.getMeasures();
		while(measures.hasNext()){
			TGMeasure measure = measures.next();
			TGMeasureHeader header = measure.getHeader();
			if(header == null || header.getNumber() < from){
				continue;
			}
			List<TGBeat> beats = measure.getBeats();
			long ticks = 0;
			if(beats != null){
				for(TGBeat beat : beats){
					if(!beat.isRestBeat() && index < tokens.length){
						Map<String, Object> match = new LinkedHashMap<String, Object>();
						match.put("index", index);
						match.put("syllable", tokens[index]);
						match.put("measure", header.getNumber());
						match.put("positionQuarters", (double)ticks / TGDuration.QUARTER_TIME);
						matches.add(match);
						index ++;
					}
					ticks += beatTicks(beat);
				}
			}
		}
		for(; index < tokens.length ; index ++ ){
			Map<String, Object> unmatched = new LinkedHashMap<String, Object>();
			unmatched.put("index", index);
			unmatched.put("syllable", tokens[index]);
			unmatched.put("matched", false);
			matches.add(unmatched);
		}
		result.put("syllables", matches);
		return result;
	}

	// ---------------------------------------------------------------- measure dump

	private static Map<String, Object> measureDump(TGTrack track, TGMeasure measure) {
		Map<String, Object> dump = new LinkedHashMap<String, Object>();
		dump.put("track", track.getNumber());
		TGMeasureHeader header = measure.getHeader();
		if(header != null){
			dump.put("measure", header.getNumber());
			Map<String, Object> head = new LinkedHashMap<String, Object>();
			TGTimeSignature ts = measure.getTimeSignature();
			if(ts != null){
				head.put("time", ts.getNumerator() + "/" + ts.getDenominator().getValue());
			}
			TGTempo tempo = measure.getTempo();
			if(tempo != null){
				head.put("tempoUSQ", tempo.getInUSQ());
			}
			head.put("repeatOpen", measure.isRepeatOpen());
			head.put("repeatCloseTimes", measure.getRepeatClose());
			head.put("repeatAlternative", header.getRepeatAlternative());
			TGMarker marker = measure.getMarker();
			if(marker != null){
				head.put("marker", marker.getTitle() == null ? "" : marker.getTitle());
			}
			head.put("clef", measure.getClef());
			head.put("keySignature", measure.getKeySignature());
			head.put("tripletFeel", measure.getTripletFeel());
			dump.put("header", head);
		}
		List<Object> beatsOut = new ArrayList<Object>();
		List<TGBeat> beats = measure.getBeats();
		long ticks = 0;
		if(beats != null){
			for(TGBeat beat : beats){
				Map<String, Object> beatOut = new LinkedHashMap<String, Object>();
				beatOut.put("start", (double)ticks / TGDuration.QUARTER_TIME);
				List<Object> voices = new ArrayList<Object>();
				for(int v = 0 ; v < TGBeat.MAX_VOICES ; v ++ ){
					TGVoice voice = beat.getVoice(v);
					if(voice == null){
						continue;
					}
					Map<String, Object> voiceOut = new LinkedHashMap<String, Object>();
					if(voice.countNotes() > 0){
						List<Object> notes = new ArrayList<Object>();
						for(int n = 0 ; n < voice.countNotes() ; n ++ ){
							notes.add(noteDump(voice.getNote(n)));
						}
						voiceOut.put("notes", notes);
					}else if(voice.getDuration() != null && (!voice.isEmpty() || !isDefaultDuration(voice.getDuration()))){
						voiceOut.put("rest", true);
					}
					voiceOut.put("duration", formatDuration(voice.getDuration()));
					if(voiceOut.size() > 1 || voiceOut.containsKey("rest")){
						voices.add(voiceOut);
					}
				}
				beatOut.put("voices", voices);
				TGText text = beat.getText();
				if(text != null && !text.isEmpty()){
					beatOut.put("text", text.getValue());
				}
				beatsOut.add(beatOut);
				ticks += beatTicks(beat);
			}
		}
		dump.put("beats", beatsOut);
		return dump;
	}

	private static Map<String, Object> noteDump(TGNote note) {
		Map<String, Object> out = new LinkedHashMap<String, Object>();
		if(note.getString() > 0){
			out.put("string", note.getString());
		}
		out.put("fret", note.getValue());
		if(note.isTiedNote()){
			out.put("tied", true);
		}
		if(note.getVelocity() != TGVelocities.DEFAULT){
			out.put("velocity", note.getVelocity());
		}
		TGNoteEffect effect = note.getEffect();
		if(effect != null){
			Map<String, Object> effects = new LinkedHashMap<String, Object>();
			putFlag(effects, "vibrato", effect.isVibrato());
			putFlag(effects, "slide", effect.isSlide());
			putFlag(effects, "hammer", effect.isHammer());
			putFlag(effects, "deadNote", effect.isDeadNote());
			putFlag(effects, "ghostNote", effect.isGhostNote());
			putFlag(effects, "heavyAccent", effect.isHeavyAccentuatedNote());
			putFlag(effects, "accent", effect.isAccentuatedNote());
			putFlag(effects, "palmMute", effect.isPalmMute());
			putFlag(effects, "staccato", effect.isStaccato());
			putFlag(effects, "tapping", effect.isTapping());
			putFlag(effects, "slapping", effect.isSlapping());
			putFlag(effects, "popping", effect.isPopping());
			putFlag(effects, "fadeIn", effect.isFadeIn());
			putFlag(effects, "letRing", effect.isLetRing());
			TGEffectBend bend = effect.getBend();
			if(bend != null && !bend.getPoints().isEmpty()){
				List<Object> points = new ArrayList<Object>();
				Iterator<TGEffectBend.BendPoint> it = bend.getPoints().iterator();
				while(it.hasNext()){
					TGEffectBend.BendPoint p = it.next();
					Map<String, Object> point = new LinkedHashMap<String, Object>();
					point.put("position", p.getPosition());
					point.put("value", p.getValue());
					points.add(point);
				}
				effects.put("bend", points);
			}
			TGEffectTremoloBar bar = effect.getTremoloBar();
			if(bar != null && !bar.getPoints().isEmpty()){
				List<Object> points = new ArrayList<Object>();
				Iterator<TGEffectTremoloBar.TremoloBarPoint> it = bar.getPoints().iterator();
				while(it.hasNext()){
					TGEffectTremoloBar.TremoloBarPoint p = it.next();
					Map<String, Object> point = new LinkedHashMap<String, Object>();
					point.put("position", p.getPosition());
					point.put("value", p.getValue() + TGEffectTremoloBar.MAX_VALUE_LENGTH);
					points.add(point);
				}
				effects.put("tremoloBar", points);
			}
			TGEffectHarmonic harmonic = effect.getHarmonic();
			if(harmonic != null){
				Map<String, Object> h = new LinkedHashMap<String, Object>();
				h.put("type", harmonic.getType());
				h.put("data", harmonic.getData());
				effects.put("harmonic", h);
			}
			TGEffectGrace grace = effect.getGrace();
			if(grace != null){
				Map<String, Object> g = new LinkedHashMap<String, Object>();
				g.put("dead", grace.isDead());
				g.put("onBeat", grace.isOnBeat());
				g.put("fret", grace.getFret());
				g.put("duration", grace.getDuration());
				g.put("dynamic", grace.getDynamic());
				g.put("transition", grace.getTransition());
				effects.put("grace", g);
			}
			TGEffectTrill trill = effect.getTrill();
			if(trill != null){
				Map<String, Object> t = new LinkedHashMap<String, Object>();
				t.put("fret", trill.getFret());
				t.put("duration", trill.getDuration().getValue());
				effects.put("trill", t);
			}
			TGEffectTremoloPicking picking = effect.getTremoloPicking();
			if(picking != null){
				effects.put("tremoloPicking", picking.getDuration().getValue());
			}
			if(!effects.isEmpty()){
				out.put("effects", effects);
			}
		}
		return out;
	}

	private static void putFlag(Map<String, Object> map, String key, boolean value) {
		if(value){
			map.put(key, true);
		}
	}

	// ---------------------------------------------------------------- duration helpers (mirror TgsSongWriter semantics)

	private static boolean isDefaultDuration(TGDuration duration) {
		return duration.getValue() == TGDuration.QUARTER
			&& !duration.isDotted()
			&& !duration.isDoubleDotted()
			&& (duration.getDivision() == null || duration.getDivision().isEqual(TGDivisionType.NORMAL));
	}

	private static long beatTicks(TGBeat beat) {
		TGDuration duration = null;
		for(int v = 0 ; v < TGBeat.MAX_VOICES && duration == null ; v ++ ){
			TGVoice voice = beat.getVoice(v);
			if(voice != null && voice.countNotes() > 0){
				duration = voice.getDuration();
			}
		}
		if(duration == null){
			for(int v = 0 ; v < TGBeat.MAX_VOICES && duration == null ; v ++ ){
				TGVoice voice = beat.getVoice(v);
				if(voice != null){
					duration = voice.getDuration();
				}
			}
		}
		if(duration == null || duration.getValue() <= 0){
			return 0;
		}
		long base = TGDuration.QUARTER_TIME * 4 / duration.getValue();
		if(duration.isDotted()){
			base = base * 3 / 2;
		}else if(duration.isDoubleDotted()){
			base = base * 7 / 4;
		}
		TGDivisionType division = duration.getDivision();
		if(division != null && !division.isEqual(TGDivisionType.NORMAL)){
			base = base * division.getTimes() / division.getEnters();
		}
		return base;
	}

	private static String formatDuration(TGDuration duration) {
		if(duration == null){
			return null;
		}
		StringBuilder sb = new StringBuilder();
		int value = duration.getValue();
		if(value == TGDuration.WHOLE || value == TGDuration.HALF || value == TGDuration.QUARTER
			|| value == TGDuration.EIGHTH || value == TGDuration.SIXTEENTH || value == TGDuration.THIRTY_SECOND
			|| value == TGDuration.SIXTY_FOURTH){
			sb.append("1/").append(value);
		}else{
			sb.append(value);
		}
		if(duration.isDotted()){
			sb.append(".");
		}
		if(duration.isDoubleDotted()){
			sb.append("..");
		}
		TGDivisionType division = duration.getDivision();
		if(division != null && !division.isEqual(TGDivisionType.NORMAL)){
			sb.append(" t:").append(division.getEnters()).append(":").append(division.getTimes());
		}
		return sb.toString();
	}

	private static TGDuration parseDuration(String text) {
		String normalized = text.trim().toLowerCase();
		int dots = 0;
		while(dots < 2 && normalized.endsWith(".")){
			dots ++;
			normalized = normalized.substring(0, normalized.length() - 1);
		}
		int denominator;
		if(normalized.contains("/")){
			String[] parts = normalized.split("/");
			if(parts.length != 2 || !"1".equals(parts[0].trim())){
				throw new IllegalArgumentException("unsupported duration '" + text + "': only 1/n forms are accepted");
			}
			try{
				denominator = Integer.parseInt(parts[1].trim());
			}catch(NumberFormatException nfe){
				throw new IllegalArgumentException("unsupported duration '" + text + "'");
			}
		}else{
			Map<String, Integer> aliases = new LinkedHashMap<String, Integer>();
			aliases.put("whole", TGDuration.WHOLE);
			aliases.put("half", TGDuration.HALF);
			aliases.put("quarter", TGDuration.QUARTER);
			aliases.put("eighth", TGDuration.EIGHTH);
			aliases.put("eighths", TGDuration.EIGHTH);
			aliases.put("sixteenth", TGDuration.SIXTEENTH);
			aliases.put("sixteenths", TGDuration.SIXTEENTH);
			aliases.put("thirty-second", TGDuration.THIRTY_SECOND);
			aliases.put("sixty-fourth", TGDuration.SIXTY_FOURTH);
			Integer alias = aliases.get(normalized);
			if(alias == null){
				throw new IllegalArgumentException("unsupported duration '" + text + "'; use 1/n or a word alias");
			}
			denominator = alias.intValue();
		}
		if(denominator != TGDuration.WHOLE && denominator != TGDuration.HALF && denominator != TGDuration.QUARTER
			&& denominator != TGDuration.EIGHTH && denominator != TGDuration.SIXTEENTH && denominator != TGDuration.THIRTY_SECOND
			&& denominator != TGDuration.SIXTY_FOURTH){
			throw new IllegalArgumentException("denominator must be one of 1,2,4,8,16,32,64");
		}
		TGDuration duration = factory().newDuration();
		duration.setValue(denominator);
		duration.setDotted(dots >= 1);
		duration.setDoubleDotted(dots >= 2);
		return duration;
	}

	// ---------------------------------------------------------------- schema builder

	/** Fluent JSON-Schema object builder so tool registrations read declaratively. */
	private static class SchemaBuilder {
		private final Map<String, Object> properties = new LinkedHashMap<String, Object>();
		private final List<String> required = new ArrayList<String>();

		SchemaBuilder integer(String name, String description) {
			return add(name, "integer", description, true);
		}

		SchemaBuilder optionalInteger(String name, String description) {
			return add(name, "integer", description, false);
		}

		SchemaBuilder string(String name, String description) {
			return add(name, "string", description, true);
		}

		SchemaBuilder optionalString(String name, String description) {
			return add(name, "string", description, false);
		}

		SchemaBuilder optionalBoolean(String name, String description) {
			return add(name, "boolean", description, false);
		}

		private SchemaBuilder add(String name, String type, String description, boolean isRequired) {
			Map<String, Object> prop = new LinkedHashMap<String, Object>();
			prop.put("type", type);
			prop.put("description", description);
			properties.put(name, prop);
			if(isRequired){
				required.add(name);
			}
			return this;
		}

		Map<String, Object> build() {
			Map<String, Object> schemaMap = new LinkedHashMap<String, Object>();
			schemaMap.put("type", "object");
			schemaMap.put("properties", properties);
			if(!required.isEmpty()){
				schemaMap.put("required", required);
			}
			return schemaMap;
		}
	}
}