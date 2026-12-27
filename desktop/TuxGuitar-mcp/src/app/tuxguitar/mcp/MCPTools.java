package app.tuxguitar.mcp;

import app.tuxguitar.app.TuxGuitar;
import app.tuxguitar.app.action.impl.file.TGReadURLAction;
import app.tuxguitar.app.action.impl.file.TGWriteFileAction;
import app.tuxguitar.app.action.impl.marker.TGRemoveMarkerAction;
import app.tuxguitar.app.action.impl.marker.TGUpdateMarkerAction;
import app.tuxguitar.app.document.TGDocument;
import app.tuxguitar.app.document.TGDocumentListManager;
import app.tuxguitar.app.util.TGFileUtils;
import app.tuxguitar.app.ui.TGApplication;
import app.tuxguitar.app.view.component.tab.Caret;
import app.tuxguitar.app.view.component.tab.TablatureEditor;
import app.tuxguitar.document.TGDocumentContextAttributes;
import app.tuxguitar.document.TGDocumentManager;
import app.tuxguitar.editor.action.TGActionProcessor;
import app.tuxguitar.editor.action.channel.TGUpdateChannelAction;
import app.tuxguitar.editor.action.composition.TGChangeTempoAction;
import app.tuxguitar.editor.action.duration.TGSetDurationAction;
import app.tuxguitar.editor.action.note.TGChangeVelocityAction;
import app.tuxguitar.editor.action.note.TGDeleteNoteAction;
import app.tuxguitar.editor.action.note.TGInsertChordAction;
import app.tuxguitar.editor.action.track.TGSetTrackLyricsAction;
import app.tuxguitar.graphics.control.TGMeasureImpl;
import app.tuxguitar.graphics.control.TGTrackImpl;
import app.tuxguitar.io.base.TGFileFormat;
import app.tuxguitar.io.base.TGFileFormatManager;
import app.tuxguitar.io.base.TGFileFormatUtils;
import app.tuxguitar.song.factory.TGFactory;
import app.tuxguitar.song.managers.TGSongManager;
import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGChannel;
import app.tuxguitar.song.models.TGChord;
import app.tuxguitar.song.models.TGColor;
import app.tuxguitar.song.models.TGDivisionType;
import app.tuxguitar.util.TGBeatRange;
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
import app.tuxguitar.util.TGNoteRange;
import app.tuxguitar.util.TGSynchronizer;
import app.tuxguitar.util.error.TGErrorHandler;

import java.io.File;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
		registerNoteOperations();
		registerLyrics();
		registerComposition();
		registerMusicXml();
		registerFiles();
		registerAutoQc();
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

	/** Synchronous dispatch with exception capture: callers run inside ui(), so failures surface as tool errors instead of silent log lines. */
	private static void processActionSync(String actionName, Object... attributePairs) throws Exception {
		TGActionProcessor processor = new TGActionProcessor(context, actionName);
		for(int i = 0 ; i + 1 < attributePairs.length ; i += 2 ){
			processor.setAttribute((String)attributePairs[i], attributePairs[i + 1]);
		}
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
	}

	// ---------------------------------------------------------------- registrations

	private static void registerStatus() {
		TOOLS.add(new ToolDef("mcp_status",
			"Server state of the TuxGuitar MCP bridge: whether it is running, the port, and the persisted enable preference. Does not require an open song.",
			new SchemaBuilder().build(), false, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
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
			"Change the duration of every note in one voice of one beat (undoable). Duration syntax: 'n/d' with d in {1,2,4,8,16,32,64} plus up to two dots ('1/8.', '1/4..'), or word aliases whole/half/quarter/eighth/sixteenth/thirty-second/sixty-fourth with optional dots. Tuplets: append ' t:enters:times' (same spelling get_measure prints), e.g. '1/8 t:3:2' for triplet eighths; only the tuplet ratios TuxGuitar itself offers are accepted (3:2, 5:4, 6:4, 7:4, 9:8, 10:8, 11:8, 12:8, 13:8). Tuplet changes are applied even when the resulting measure no longer sums to its nominal length (a gap may remain until the next beat); normal durations follow the usual fit rules and can be rejected.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.integer("beat", "1-based beat index within the measure")
				.optionalInteger("voice", "0-based voice index (default 0)")
				.string("duration", "e.g. '1/8.', 'half' or '1/8 t:3:2'")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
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
					// Tuplets often leave gaps that no normal duration can fill, so the validated
					// changeDuration path silently reverts them. The free-edition path applies the
					// duration directly, which is what an explicit tuplet request wants. Only flip
					// the mode when the measure is not already treated as free (raw flag false +
					// valid measure), so the flag is restored exactly afterwards.
					boolean tupletRequested = duration.getDivision() != null && !duration.getDivision().isEqual(TGDivisionType.NORMAL);
					boolean applyViaFreeEdition = tupletRequested && !songManager().isFreeEditionMode(measure);
					if(applyViaFreeEdition){
						songManager().setFreeEditionMode(true);
					}
					try{
						// The action's undo/update controllers read ATTRIBUTE_BEAT_RANGE; without it
						// their pre-execution listener throws before the action body ever runs.
						processActionSync(TGSetDurationAction.NAME,
							TGDocumentContextAttributes.ATTRIBUTE_BEAT, beat,
							TGDocumentContextAttributes.ATTRIBUTE_BEAT_RANGE, TGBeatRange.single(beat),
							TGDocumentContextAttributes.ATTRIBUTE_DURATION, duration,
							TGDocumentContextAttributes.ATTRIBUTE_VOICE, voice);
					}finally{
						if(applyViaFreeEdition){
							songManager().setFreeEditionMode(false);
						}
					}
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

	private static void registerNoteOperations() {
		TOOLS.add(new ToolDef("set_note_velocity",
			"Set the MIDI velocity (1-127) of ONE note, addressed by track/measure/beat/string (optional fret and voice to disambiguate chords and multi-voice beats). Undoable.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.integer("beat", "1-based beat index within the measure")
				.integer("string", "string number carrying the note")
				.optionalInteger("fret", "fret number, when several notes share the string")
				.optionalInteger("voice", "0-based voice index to search (default: all voices)")
				.integer("velocity", "new velocity, 1-127")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					int beatIndex = intArg(args, "beat");
					int stringNumber = intArg(args, "string");
					Integer fretNumber = optIntArg(args, "fret");
					Integer voiceIndex = optIntArg(args, "voice");
					int velocity = intArg(args, "velocity");
					checkRange("velocity", velocity, 1, 127);
					TGNote note = findNote(trackNumber, measureNumber, beatIndex, voiceIndex, stringNumber, fretNumber);
					processActionSync(TGChangeVelocityAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_NOTE_RANGE, TGNoteRange.single(note),
						TGDocumentContextAttributes.ATTRIBUTE_VELOCITY, Integer.valueOf(velocity),
						TGDocumentContextAttributes.ATTRIBUTE_BEAT, note.getVoice().getBeat());
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("measure", measureNumber);
					result.put("beat", beatIndex);
					result.put("string", stringNumber);
					result.put("velocity", velocity);
					return result;
				}
			}));

		TOOLS.add(new ToolDef("delete_note",
			"Delete ONE note (addressed by track/measure/beat/string, optional fret and voice). Following beats shift left to fill the gap (the usual delete-key behaviour). Undoable.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.integer("beat", "1-based beat index within the measure")
				.integer("string", "string number carrying the note")
				.optionalInteger("fret", "fret number, when several notes share the string")
				.optionalInteger("voice", "0-based voice index to search (default: all voices)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					int beatIndex = intArg(args, "beat");
					int stringNumber = intArg(args, "string");
					Integer fretNumber = optIntArg(args, "fret");
					Integer voiceIndex = optIntArg(args, "voice");
					TGNote note = findNote(trackNumber, measureNumber, beatIndex, voiceIndex, stringNumber, fretNumber);
					TGMeasure measure = note.getVoice().getBeat().getMeasure();
					processActionSync(TGDeleteNoteAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_NOTE, note,
						TGDocumentContextAttributes.ATTRIBUTE_MEASURE, measure,
						TGDocumentContextAttributes.ATTRIBUTE_HEADER, measure.getHeader());
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("measure", measureNumber);
					result.put("beat", beatIndex);
					result.put("deletedString", stringNumber);
					result.put("deletedFret", note.getValue());
					return result;
				}
			}));

		TOOLS.add(new ToolDef("insert_chord",
			"Insert a chord (or any group of fretted strings) into one beat, replacing whatever notes that voice held - the same effect as inserting a chord diagram. 'frets' maps string number -> fret; strings omitted from the map or set to -1 end up without a note.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.integer("beat", "1-based beat index within the measure")
				.object("frets", "JSON object mapping string number to fret, e.g. {\"1\": 0, \"3\": 2}; -1 marks a string without a note")
				.optionalInteger("voice", "0-based voice index (default 0)")
				.optionalInteger("velocity", "1-127 (default: the standard velocity)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					int beatIndex = intArg(args, "beat");
					Object fretsRaw = args.get("frets");
					if(!(fretsRaw instanceof Map)){
						throw new IllegalArgumentException("argument 'frets' must be a JSON object mapping string number to fret");
					}
					Map<?, ?> frets = (Map<?, ?>)fretsRaw;
					if(frets.isEmpty()){
						throw new IllegalArgumentException("argument 'frets' is empty; map at least one string to a fret >= 0");
					}
					TGTrack track = trackByNumber(trackNumber);
					TGMeasure measure = measureByNumber(track, measureNumber);
					TGBeat beat = beatAt(measure, beatIndex);
					Integer voiceIndex = optIntArg(args, "voice");
					if(voiceIndex == null){
						voiceIndex = 0;
					}
					TGVoice voice = beat.getVoice(voiceIndex.intValue());
					if(voice == null){
						throw new IllegalArgumentException("voice " + voiceIndex + " does not exist on beat " + beatIndex + "; inspect with get_measure");
					}
					int stringCount = track.stringCount();
					TGChord chord = factory().newChord(stringCount);
					int noteCount = 0;
					for(Map.Entry<?, ?> entry : frets.entrySet()){
						int stringNumber;
						try{
							stringNumber = Integer.parseInt(String.valueOf(entry.getKey()).trim());
						}catch(NumberFormatException nfe){
							throw new IllegalArgumentException("'frets' keys must be string numbers, got '" + entry.getKey() + "'");
						}
						if(!(entry.getValue() instanceof Number)){
							throw new IllegalArgumentException("'frets' values must be integers, got '" + entry.getValue() + "' for string " + stringNumber);
						}
						int fret = ((Number)entry.getValue()).intValue();
						if(stringNumber < 1 || stringNumber > stringCount){
							throw new IllegalArgumentException("string " + stringNumber + " out of range 1.." + stringCount);
						}
						if(fret < -1 || fret > 99){
							throw new IllegalArgumentException("fret " + fret + " for string " + stringNumber + " out of plausible range -1..99");
						}
						chord.addFretValue(stringNumber - 1, fret);
						if(fret >= 0){
							noteCount ++;
						}
					}
					if(noteCount == 0){
						throw new IllegalArgumentException("every fret in 'frets' is -1; the chord would contain no notes");
					}
					Integer velocity = optIntArg(args, "velocity");
					if(velocity == null){
						velocity = Integer.valueOf(TGVelocities.DEFAULT);
					}else{
						checkRange("velocity", velocity.intValue(), 1, 127);
					}
					processActionSync(TGInsertChordAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_TRACK, track,
						TGDocumentContextAttributes.ATTRIBUTE_BEAT, beat,
						TGDocumentContextAttributes.ATTRIBUTE_VOICE, voice,
						TGDocumentContextAttributes.ATTRIBUTE_CHORD, chord,
						TGDocumentContextAttributes.ATTRIBUTE_VELOCITY, velocity,
						TGDocumentContextAttributes.ATTRIBUTE_MEASURE, measure);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("measure", measureNumber);
					result.put("beat", beatIndex);
					result.put("notes", noteCount);
					return result;
				}
			}));
		TOOLS.add(new ToolDef("set_note_effect",
			"Set ONE effect on a single note to an exact value (undoable, deterministic - not a GUI toggle). Note addressed by track/measure/beat/string with optional fret/voice, same rules as set_note_velocity. Boolean effects pass value true/false: palm_mute, staccato, let_ring, ghost_note, hammer, slide, vibrato, tapping, slapping, popping, fade_in, accentuated, heavy_accentuated, dead_note. Effect 'harmonic' takes a string value: none, natural, artificial, tapped, pinch or semi.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("measure", "measure number")
				.integer("beat", "1-based beat index within the measure")
				.integer("string", "string number carrying the note")
				.optionalInteger("fret", "fret number, when several notes share the string")
				.optionalInteger("voice", "0-based voice index to search (default: all voices)")
				.string("effect", "one of: palm_mute, staccato, let_ring, ghost_note, hammer, slide, vibrato, tapping, slapping, popping, fade_in, accentuated, heavy_accentuated, dead_note, harmonic")
				.string("value", "true/false for boolean effects; none/natural/artificial/tapped/pinch/semi for harmonic")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int trackNumber = intArg(args, "track");
					int measureNumber = intArg(args, "measure");
					int beatIndex = intArg(args, "beat");
					int stringNumber = intArg(args, "string");
					Integer fretNumber = optIntArg(args, "fret");
					Integer voiceIndex = optIntArg(args, "voice");
					String effect = strArg(args, "effect").trim().toLowerCase();
					Object rawValue = args.get("value");
					if(rawValue == null){
						throw new IllegalArgumentException("argument 'value' is required");
					}
					TGNote note = findNote(trackNumber, measureNumber, beatIndex, voiceIndex, stringNumber, fretNumber);
					Object actionValue;
					if("harmonic".equals(effect)){
						String name = strArg(args, "value").trim().toLowerCase();
						Integer type;
						if("none".equals(name)){
							type = Integer.valueOf(0);
						}else if("natural".equals(name)){
							type = Integer.valueOf(TGEffectHarmonic.TYPE_NATURAL);
						}else if("artificial".equals(name)){
							type = Integer.valueOf(TGEffectHarmonic.TYPE_ARTIFICIAL);
						}else if("tapped".equals(name)){
							type = Integer.valueOf(TGEffectHarmonic.TYPE_TAPPED);
						}else if("pinch".equals(name)){
							type = Integer.valueOf(TGEffectHarmonic.TYPE_PINCH);
						}else if("semi".equals(name)){
							type = Integer.valueOf(TGEffectHarmonic.TYPE_SEMI);
						}else{
							throw new IllegalArgumentException("harmonic value must be none/natural/artificial/tapped/pinch/semi, got '" + name + "'");
						}
						actionValue = type;
					}else if(BOOLEAN_EFFECTS.contains(effect)){
						if(!(rawValue instanceof Boolean)){
							throw new IllegalArgumentException("effect '" + effect + "' expects a boolean value, got " + rawValue);
						}
						actionValue = rawValue;
					}else{
						throw new IllegalArgumentException("unknown effect '" + effect + "'; supported: " + booleanEffectList() + ", harmonic");
					}
					TGMCPEffectAction.install(context);
					processActionSync(TGMCPEffectAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_NOTE, note,
						TGMCPEffectAction.ATTRIBUTE_EFFECT_KIND, effect,
						TGMCPEffectAction.ATTRIBUTE_EFFECT_VALUE, actionValue);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("measure", measureNumber);
					result.put("beat", beatIndex);
					result.put("string", stringNumber);
					result.put("effect", effect);
					result.put("value", rawValue);
					return result;
				}
			}));
	}

	private static final List<String> BOOLEAN_EFFECTS = Arrays.asList(
		"palm_mute", "staccato", "let_ring", "ghost_note", "hammer", "slide", "vibrato",
		"tapping", "slapping", "popping", "fade_in", "accentuated", "heavy_accentuated", "dead_note");

	private static String booleanEffectList() {
		StringBuilder sb = new StringBuilder();
		for(String name : BOOLEAN_EFFECTS){
			if(sb.length() > 0){
				sb.append(", ");
			}
			sb.append(name);
		}
		return sb.toString();
	}

	/** Resolves exactly one note inside a beat; ambiguity (chords, voices) is an error, never a guess. */
	private static TGNote findNote(int trackNumber, int measureNumber, int beatIndex,
			Integer voiceIndex, int stringNumber, Integer fretNumber) {
		TGTrack track = trackByNumber(trackNumber);
		TGMeasure measure = measureByNumber(track, measureNumber);
		TGBeat beat = beatAt(measure, beatIndex);
		int voiceLimit = voiceIndex != null ? voiceIndex.intValue() + 1 : TGBeat.MAX_VOICES;
		List<TGNote> matches = new ArrayList<TGNote>();
		for(int v = 0 ; v < voiceLimit ; v ++ ){
			TGVoice voice = beat.getVoice(v);
			if(voice == null){
				continue;
			}
			for(int n = 0 ; n < voice.countNotes() ; n ++ ){
				TGNote note = voice.getNote(n);
				if(note.getString() != stringNumber){
					continue;
				}
				if(fretNumber != null && note.getValue() != fretNumber.intValue()){
					continue;
				}
				matches.add(note);
			}
		}
		if(matches.isEmpty()){
			throw new IllegalArgumentException("no note on string " + stringNumber + " in beat " + beatIndex
				+ " of measure " + measureNumber + " (track " + trackNumber + "); inspect with get_measure");
		}
		if(matches.size() > 1){
			throw new IllegalArgumentException(matches.size() + " notes match string " + stringNumber
				+ " in that beat; narrow the target down with 'fret' and/or 'voice'");
		}
		return matches.get(0);
	}

	private static void registerLyrics() {
		TOOLS.add(new ToolDef("set_lyric_syllable",
			"Replace the syllable at a 0-based index in a track's lyric token list (indices map to non-rest beats, see get_lyrics). Undoable. The syllable must be a single token: no spaces or newlines; a lone '-' marks melisma continuation.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("index", "0-based syllable index")
				.string("syllable", "replacement token, no whitespace")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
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
				public Object call(Map<String, Object> args) throws Exception {
					return modifyLyrics("insert", args);
				}
			}));

		TOOLS.add(new ToolDef("remove_lyric_syllable",
			"Remove the syllable at a 0-based index; later syllables shift earlier. Undoable.",
			new SchemaBuilder()
				.integer("track", "track number")
				.integer("index", "0-based syllable index")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					return modifyLyrics("remove", args);
				}
			}));
	}

	// ---------------------------------------------------------------- composition & markers

	private static void registerComposition() {
		TOOLS.add(new ToolDef("list_tempo_changes",
			"All tempo changes in the song: measure number and quarter-note BPM (plus raw value/base/dotted when a non-quarter base is used). Read-only.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					List<Object> tempos = new ArrayList<Object>();
					Iterator<TGMeasureHeader> headers = song().getMeasureHeaders();
					while(headers.hasNext()){
						TGMeasureHeader header = headers.next();
						TGTempo tempo = header.getTempo();
						if(tempo == null){
							continue;
						}
						Map<String, Object> entry = new LinkedHashMap<String, Object>();
						entry.put("measure", header.getNumber());
						entry.put("bpm", tempo.getQuarterValue());
						if(tempo.getBase() != TGDuration.QUARTER || tempo.isDotted()){
							entry.put("rawValue", tempo.getRawValue());
							entry.put("base", tempo.getBase());
							entry.put("dotted", tempo.isDotted());
						}
						tempos.add(entry);
					}
					return tempos;
				}
			}));

		TOOLS.add(new ToolDef("set_tempo",
			"Set the tempo starting at a measure (undoable). 'bpm' is quarters per minute; optionally give the metronome base as a word alias (whole/half/quarter/eighth/sixteenth/thirty-second/sixty-fourth, default quarter) plus dotted=true for a dotted base. Applies from that measure onward, like the GUI tempo dialog.",
			new SchemaBuilder()
				.integer("measure", "measure number the tempo starts at")
				.integer("bpm", "quarters per minute, e.g. 120")
				.optionalString("base", "metronome note value word alias (default 'quarter')")
				.optionalBoolean("dotted", "true when the base note is dotted (default false)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int measureNumber = intArg(args, "measure");
					int bpm = intArg(args, "bpm");
					checkRange("bpm", bpm, 1, 999);
					String baseWord = args.containsKey("base") ? strArg(args, "base") : "quarter";
					int base = durationBaseValue(baseWord);
					boolean dotted = args.containsKey("dotted") && boolArg(args, "dotted");
					TGMeasureHeader header = headerByNumber(song(), measureNumber);
					if(header == null){
						throw new IllegalArgumentException("the song has no measure numbered " + measureNumber);
					}
					TGTempo tempo = factory().newTempo();
					tempo.setValueBase(bpm, base, dotted);
					processActionSync(TGChangeTempoAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_HEADER, header,
						TGDocumentContextAttributes.ATTRIBUTE_TEMPO, tempo);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("measure", measureNumber);
					result.put("bpm", tempo.getQuarterValue());
					return result;
				}
			}));

		TOOLS.add(new ToolDef("list_markers",
			"All rehearsal/folder markers in the song: measure number, title and colour (#rrggbb). Read-only.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					List<Object> markers = new ArrayList<Object>();
					for(TGMarker marker : songManager().getMarkers(song())){
						markers.add(markerDump(marker));
					}
					return markers;
				}
			}));

		TOOLS.add(new ToolDef("set_marker",
			"Create or update the marker at a measure (undoable). 'title' is the displayed text; 'color' optional #rrggbb hex (existing colour kept when omitted on update, red on create).",
			new SchemaBuilder()
				.integer("measure", "measure number the marker sits on")
				.string("title", "marker text, may contain spaces")
				.optionalString("color", "hex colour like '#ff0000'")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int measureNumber = intArg(args, "measure");
					String title = strArg(args, "title");
					TGSong song = song();
					TGMeasureHeader header = headerByNumber(song, measureNumber);
					if(header == null){
						throw new IllegalArgumentException("the song has no measure numbered " + measureNumber);
					}
					TGMarker marker = factory().newMarker();
					marker.setMeasure(measureNumber);
					marker.setTitle(title);
					TGMarker existing = header.hasMarker() ? header.getMarker() : null;
					if(args.containsKey("color")){
						TGColor color = parseColor(strArg(args, "color"));
						marker.getColor().copyFrom(color);
					}else if(existing != null){
						marker.getColor().copyFrom(existing.getColor());
					}
					processActionSync(TGUpdateMarkerAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_SONG, song,
						TGDocumentContextAttributes.ATTRIBUTE_MARKER, marker);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("marker", markerDump(marker));
					return result;
				}
			}));

		TOOLS.add(new ToolDef("remove_marker",
			"Remove the marker at a measure (undoable). Fails when the measure carries no marker.",
			new SchemaBuilder()
				.integer("measure", "measure number whose marker should be removed")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					int measureNumber = intArg(args, "measure");
					TGSong song = song();
					TGMarker existing = songManager().getMarker(song, measureNumber);
					if(existing == null){
						throw new IllegalArgumentException("measure " + measureNumber + " has no marker; list them with list_markers");
					}
					TGMarker marker = factory().newMarker();
					marker.setMeasure(measureNumber);
					processActionSync(TGRemoveMarkerAction.NAME,
						TGDocumentContextAttributes.ATTRIBUTE_SONG, song,
						TGDocumentContextAttributes.ATTRIBUTE_MARKER, marker);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("removedMeasure", measureNumber);
					return result;
				}
			}));
	}

	private static Map<String, Object> markerDump(TGMarker marker) {
		Map<String, Object> out = new LinkedHashMap<String, Object>();
		out.put("measure", marker.getMeasure());
		out.put("title", marker.getTitle());
		TGColor color = marker.getColor();
		if(color != null){
			out.put("color", String.format("#%02x%02x%02x", color.getR(), color.getG(), color.getB()));
		}
		return out;
	}

	private static TGMeasureHeader headerByNumber(TGSong song, int number) {
		Iterator<TGMeasureHeader> headers = song.getMeasureHeaders();
		while(headers.hasNext()){
			TGMeasureHeader header = headers.next();
			if(header.getNumber() == number){
				return header;
			}
		}
		return null;
	}

	private static int durationBaseValue(String word) {
		Map<String, Integer> bases = new LinkedHashMap<String, Integer>();
		bases.put("whole", Integer.valueOf(TGDuration.WHOLE));
		bases.put("half", Integer.valueOf(TGDuration.HALF));
		bases.put("quarter", Integer.valueOf(TGDuration.QUARTER));
		bases.put("eighth", Integer.valueOf(TGDuration.EIGHTH));
		bases.put("sixteenth", Integer.valueOf(TGDuration.SIXTEENTH));
		bases.put("thirty-second", Integer.valueOf(TGDuration.THIRTY_SECOND));
		bases.put("sixty-fourth", Integer.valueOf(TGDuration.SIXTY_FOURTH));
		Integer base = bases.get(word.trim().toLowerCase());
		if(base == null){
			throw new IllegalArgumentException("unknown base '" + word + "'; use whole/half/quarter/eighth/sixteenth/thirty-second/sixty-fourth");
		}
		return base.intValue();
	}

	private static TGColor parseColor(String text) {
		String value = text.trim();
		if(value.startsWith("#")){
			value = value.substring(1);
		}
		if(value.length() != 6){
			throw new IllegalArgumentException("colour must be six hex digits like '#ff0000', got '" + text + "'");
		}
		try{
			TGColor color = factory().newColor();
			color.setR(Integer.parseInt(value.substring(0, 2), 16));
			color.setG(Integer.parseInt(value.substring(2, 4), 16));
			color.setB(Integer.parseInt(value.substring(4, 6), 16));
			return color;
		}catch(NumberFormatException nfe){
			throw new IllegalArgumentException("colour '" + text + "' is not valid hex");
		}
	}

	// ---------------------------------------------------------------- files

	private static void registerFiles() {
		TOOLS.add(new ToolDef("save_song",
			"Write the open song to disk through the normal save action (undo-safe, document bookkeeping updated). Without 'path' saves to the file the song is already bound to; with 'path' performs save-as - the extension picks the format (.tg native, .mid, .musicxml, ... see list_file_formats). refuses to overwrite an existing foreign file silently: passing overwrite=false on an existing path errors instead.",
			new SchemaBuilder()
				.optionalString("path", "absolute target path incl. extension (omit to save to the current file)")
				.optionalBoolean("overwrite", "allow overwriting an existing file (default true)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					String path = args.containsKey("path") ? strArg(args, "path") : null;
					boolean overwrite = !args.containsKey("overwrite") || boolArg(args, "overwrite");
					if(path == null){
						path = currentDocumentFilePath();
						if(path == null){
							throw new IllegalStateException("the song has never been saved; pass an absolute 'path'");
						}
					}else{
						path = expandUserPath(path);
						File file = new File(path);
						if(file.exists() && !overwrite){
							throw new IllegalArgumentException("refusing to overwrite existing file " + path + "; pass overwrite=true to confirm");
						}
					}
					processActionSync(TGWriteFileAction.NAME,
						TGWriteFileAction.ATTRIBUTE_FILE_NAME, path);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("path", path);
					result.put("format", formatCodeOf(path));
					return result;
				}
			}));

		TOOLS.add(new ToolDef("open_song",
			"Open a song file in a new editor tab (the same flow as File > Open, minus the chooser): local paths only. The new song becomes the focused document, so subsequent tools act on it. Existing unsaved tabs are left untouched.",
			new SchemaBuilder()
				.string("path", "absolute path to a readable song file (.tg, .gp5, .mid, ...)")
				.build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					String path = expandUserPath(strArg(args, "path"));
					File file = new File(path);
					if(!file.isFile() || !file.canRead()){
						throw new IllegalArgumentException("not a readable file: " + path);
					}
					URL url;
					try{
						url = file.toURI().toURL();
					}catch(Exception wrapped){
						throw new IllegalArgumentException("cannot build a file URL for " + path + ": " + rootMessage(wrapped));
					}
					processActionSync(TGReadURLAction.NAME,
						TGReadURLAction.ATTRIBUTE_URL, url);
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("path", path);
					result.put("song", song().getName());
					result.put("note", "the opened song is now the focused document");
					return result;
				}
			}));

		TOOLS.add(new ToolDef("list_file_formats",
			"File formats this TuxGuitar build can read and write (name, MIME type, extensions), useful before save_song/open_song/export. Read-only.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("read", formatSummaries(TGFileFormatManager.getInstance(context).findReadFileFormats(true)));
					result.put("write", formatSummaries(TGFileFormatManager.getInstance(context).findWriteFileFormats(true)));
					return result;
				}
			}));
	}

	private static List<Object> formatSummaries(List<TGFileFormat> formats) {
		List<Object> summaries = new ArrayList<Object>();
		for(TGFileFormat format : formats){
			Map<String, Object> summary = new LinkedHashMap<String, Object>();
			summary.put("name", format.getName());
			summary.put("mimeType", format.getMimeType());
			summary.put("extensions", Arrays.asList(format.getSupportedFormats()));
			summaries.add(summary);
		}
		return summaries;
	}

	private static String formatCodeOf(String path) {
		return TGFileFormatUtils.getFileFormatCode(path);
	}

	private static String expandUserPath(String path) {
		String value = path.trim();
		if(value.startsWith("~")){
			String home = System.getProperty("user.home");
			value = home + (value.length() > 1 ? value.substring(1) : "");
		}
		if(!new File(value).isAbsolute()){
			throw new IllegalArgumentException("path must be absolute (or start with ~): '" + path + "'");
		}
		return value;
	}

	/** The file the focused document is bound to, or null when it was never saved / is remote. */
	private static String currentDocumentFilePath() {
		TGDocument document = TGDocumentListManager.getInstance(context).findCurrentDocument();
		if(document == null){
			return null;
		}
		URI uri = document.getUri();
		if(uri == null || uri.isOpaque() || !TGFileUtils.isLocalFile(uri)){
			return null;
		}
		return new File(uri).getAbsolutePath();
	}

	// ---------------------------------------------------------------- autoqc

	private static void registerAutoQc() {
		TOOLS.add(new ToolDef("auto_qc_song",
			"Run the AutoQC engine over the currently open song: mechanical category classification "
				+ "(rock/metal/pop/jazz/hiphop-rap/acoustic band, classic, choir/acapella, guitar/bass/drums/piano lessons) "
				+ "plus every matching rule pack and its Lua script checks. Strictly read-only. Returns "
				+ "{category, confidence, rationale[], score, grade, packs[], checks[]} where each check has id/severity/"
				+ "message/fixHint - fixHint names the MCP tool that can act on the finding. The bound file path (when the "
				+ "song came from disk) feeds keyword signals such as 'exercise'.",
			new SchemaBuilder().build(), true, new Handler(){
				public Object call(Map<String, Object> args) throws Exception {
					TGSong song = song();
					app.tuxguitar.autoqc.AutoQCReport report = app.tuxguitar.autoqc.TGAutoQCEngine
						.run(song, currentDocumentFilePath());
					return report.toMap(report.getView());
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
				+ "chords, ties, fret/string positions, velocities, pitches without fret data mapped onto the track's "
				+ "tunings, and note effects - articulations (staccato/accent/strong-accent), hammer-ons, taps, "
				+ "harmonics (natural/artificial) and bends (point values; per-point timing is approximated by even "
				+ "spacing). Lyrics: when the document carries <lyric> elements they realign the track's positional "
				+ "syllable line (result field 'lyrics': imported/realigned/unchanged/skipped with reasons in warnings); "
				+ "without lyrics in the document the existing line is kept. NOT imported (kept as-is): tempo, markers, "
				+ "repeats, key/time/clef state, pick strokes, graces, trills and tremolo effects. "
				+ "Up to 2 voices per beat are imported as a layered measure.",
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
					// planned against the PRE-replacement layout; committed only if replacement succeeds
					LyricPlan lyricPlan = planLyricRealignment(track, parsed, warnings);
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
					if(lyricPlan.updated != null){
						// separate undo step (TGSetTrackLyricsAction has its own controller), so a
						// full revert of a lyric-changing replacement takes two Ctrl+Z presses
						processAction(TGSetTrackLyricsAction.NAME,
							TGDocumentContextAttributes.ATTRIBUTE_TRACK, track,
							TGDocumentContextAttributes.ATTRIBUTE_LYRIC, lyricPlan.updated);
					}
					Map<String, Object> result = new LinkedHashMap<String, Object>();
					result.put("ok", true);
					result.put("track", trackNumber);
					result.put("replacedMeasures", numbers);
					result.put("warnings", warnings);
					result.put("lyrics", lyricPlan.status);
					result.put("note", "tempo and markers were not part of the import; 'lyrics' reports realignment status - imported effects cover articulations, hammer-ons, taps, harmonics and bends");
					return result;
				}
			}));
	}

	/** Outcome of lyric realignment planning; computed against the pre-replacement layout. */
	private static class LyricPlan {
		// null = nothing to commit
		TGLyric updated;
		String status = "skipped";
	}

	/**
	 * Plans how a replacement's <lyric> content maps onto the track's positional TGLyric
	 * (token n = n-th non-rest beat from the 'from' measure). Rules, all checked BEFORE any
	 * mutation so a rejected plan leaves lyrics untouched:
	 * - document without lyrics: no-op ("not-in-document")
	 * - track without lyrics: fresh line starting at the first replaced measure ("imported")
	 * - otherwise the replaced measures must be contiguous and start at/after 'from'; the
	 *   old tokens before the range are kept, the range's tokens are replaced by one imported
	 *   token per non-rest beat, and everything after the range shifts as a block ("realigned")
	 * - every non-rest beat inside the range needs lyric text free of whitespace, else the
	 *   positional model cannot represent partial alignment and we bail out with a warning
	 * Melisma: syllabic begin/middle re-appends the "-" suffix TGLyric uses for continuation.
	 */
	private static LyricPlan planLyricRealignment(TGTrack track, List<MusicXmlImporter.ParsedMeasure> parsed, List<String> warnings) {
		LyricPlan plan = new LyricPlan();
		boolean docHasLyrics = false;
		for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
			for(MusicXmlImporter.ParsedBeat parsedBeat : parsedMeasure.beats){
				if(parsedBeat.lyricText != null){
					docHasLyrics = true;
					break;
				}
			}
			if(docHasLyrics){
				break;
			}
		}
		if(!docHasLyrics){
			plan.status = "not-in-document";
			return plan;
		}
		List<Integer> numbers = new ArrayList<Integer>();
		for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
			numbers.add(Integer.valueOf(parsedMeasure.number));
		}
		Collections.sort(numbers);
		int from0 = numbers.get(0).intValue();
		for(int i = 1 ; i < numbers.size() ; i ++ ){
			if(numbers.get(i).intValue() != numbers.get(i - 1).intValue() + 1){
				warnings.add("replaced measures are not contiguous; lyric syllables may drift onto other beats - inspect with get_lyrics and fix with the lyric tools");
				return plan;
			}
		}
		int last = numbers.get(numbers.size() - 1).intValue();
		List<String> middle = new ArrayList<String>();
		for(int number = from0 ; number <= last ; number ++ ){
			MusicXmlImporter.ParsedMeasure parsedMeasure = parsedMeasureByNumber(parsed, number);
			for(MusicXmlImporter.ParsedBeat parsedBeat : parsedMeasure.beats){
				boolean nonRest = false;
				for(MusicXmlImporter.ParsedVoice parsedVoice : parsedBeat.voices.values()){
					if(!parsedVoice.rest && !parsedVoice.slots.isEmpty()){
						nonRest = true;
						break;
					}
				}
				if(!nonRest){
					continue;
				}
				String text = parsedBeat.lyricText;
				if(text == null){
					warnings.add("measure " + number + ": non-rest beat at tick " + parsedBeat.startTicks + " carries no <lyric> text; TuxGuitar's positional lyric model cannot keep partial alignment - lyrics left untouched, inspect with get_lyrics");
					return plan;
				}
				if(!text.equals(text.trim()) || text.indexOf(' ') >= 0 || text.indexOf('\n') >= 0
					|| text.indexOf('\r') >= 0 || text.indexOf('\t') >= 0){
					warnings.add("measure " + number + ": lyric '" + text + "' contains whitespace which space-separated TGLyric tokens cannot represent - lyrics left untouched");
					return plan;
				}
				middle.add(("begin".equals(parsedBeat.lyricSyllabic) || "middle".equals(parsedBeat.lyricSyllabic)) ? text + "-" : text);
			}
		}
		TGLyric lyrics = track.getLyrics();
		if(lyrics == null || lyrics.isEmpty()){
			TGLyric fresh = factory().newLyric();
			fresh.setFrom(from0);
			fresh.setLyrics(joinTokens(middle));
			plan.updated = fresh;
			plan.status = "imported";
			return plan;
		}
		int from = lyrics.getFrom();
		if(from0 < from){
			warnings.add("the lyric line starts at measure " + from + " but the replaced range starts at " + from0
				+ "; realigning would be ambiguous - lyrics left untouched");
			return plan;
		}
		String[] oldTokens = lyrics.getLyricBeats();
		// pre-replacement non-rest beat counts: everything before the range stays put, the
		// range's old tokens are dropped wholesale, the tail keeps its relative order
		int prefix = 0;
		int rangeOld = 0;
		Iterator<TGMeasure> measures = track.getMeasures();
		while(measures.hasNext()){
			TGMeasure measure = measures.next();
			TGMeasureHeader header = measure.getHeader();
			if(header == null){
				continue;
			}
			int number = header.getNumber();
			if(number < from || number > last){
				continue;
			}
			int count = 0;
			List<TGBeat> beats = measure.getBeats();
			if(beats != null){
				for(TGBeat beat : beats){
					if(!beat.isRestBeat()){
						count ++;
					}
				}
			}
			if(number < from0){
				prefix += count;
			}else{
				rangeOld += count;
			}
		}
		int suffixStart = Math.min(prefix + rangeOld, oldTokens.length);
		List<String> combined = new ArrayList<String>();
		for(int i = 0 ; i < prefix && i < oldTokens.length ; i ++ ){
			combined.add(oldTokens[i]);
		}
		combined.addAll(middle);
		for(int i = suffixStart ; i < oldTokens.length ; i ++ ){
			combined.add(oldTokens[i]);
		}
		boolean unchanged = combined.size() == oldTokens.length;
		for(int i = 0 ; unchanged && i < oldTokens.length ; i ++ ){
			unchanged = oldTokens[i].equals(combined.get(i));
		}
		if(unchanged){
			plan.status = "unchanged";
			return plan;
		}
		TGLyric updated = factory().newLyric();
		updated.setFrom(from);
		updated.setLyrics(joinTokens(combined));
		plan.updated = updated;
		plan.status = "realigned";
		return plan;
	}

	private static MusicXmlImporter.ParsedMeasure parsedMeasureByNumber(List<MusicXmlImporter.ParsedMeasure> parsed, int number) {
		for(MusicXmlImporter.ParsedMeasure parsedMeasure : parsed){
			if(parsedMeasure.number == number){
				return parsedMeasure;
			}
		}
		// unreachable: fail-fast check already verified every parsed measure exists on the track
		throw new IllegalStateException("parsed measure " + number + " vanished");
	}

	private static String joinTokens(List<String> tokens) {
		StringBuilder sb = new StringBuilder();
		for(String token : tokens){
			if(sb.length() > 0){
				sb.append(' ');
			}
			sb.append(token);
		}
		return sb.toString();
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
		// longest voice wins: layered beats may hold different note values per voice
		TGDuration duration = null;
		long longest = 0;
		for(int v = 0 ; v < TGBeat.MAX_VOICES ; v ++ ){
			TGVoice voice = beat.getVoice(v);
			if(voice != null && voice.countNotes() > 0){
				long ticks = voice.getDuration().getTime();
				if(ticks > longest){
					longest = ticks;
					duration = voice.getDuration();
				}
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
		int tupleEnters = 0;
		int tupleTimes = 0;
		int tupleAt = normalized.lastIndexOf("t:");
		if(tupleAt >= 0){
			String tupleText = normalized.substring(tupleAt + 2).trim();
			normalized = normalized.substring(0, tupleAt).trim();
			String[] pair = tupleText.split(":");
			if(pair.length != 2){
				throw new IllegalArgumentException("unsupported tuplet '" + text + "': expected the form 't:enters:times', e.g. '1/8 t:3:2'");
			}
			try{
				tupleEnters = Integer.parseInt(pair[0].trim());
				tupleTimes = Integer.parseInt(pair[1].trim());
			}catch(NumberFormatException nfe){
				throw new IllegalArgumentException("unsupported tuplet '" + text + "': enters/times must be integers");
			}
			if(!isSupportedTuplet(tupleEnters, tupleTimes)){
				throw new IllegalArgumentException("tuplet " + tupleEnters + ":" + tupleTimes + " is not a ratio TuxGuitar supports; supported: " + supportedTuplets());
			}
		}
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
		if(tupleEnters > 0){
			duration.getDivision().setEnters(tupleEnters);
			duration.getDivision().setTimes(tupleTimes);
		}
		return duration;
	}

	/** Only the ratios TuxGuitar's own division-type menu offers, so saved files stay GUI-editable. */
	private static boolean isSupportedTuplet(int enters, int times) {
		for(TGDivisionType division : TGDivisionType.DIVISION_TYPES){
			if(division.getEnters() == enters && division.getTimes() == times && !division.isEqual(TGDivisionType.NORMAL)){
				return true;
			}
		}
		return false;
	}

	private static String supportedTuplets() {
		StringBuilder sb = new StringBuilder();
		for(TGDivisionType division : TGDivisionType.DIVISION_TYPES){
			if(!division.isEqual(TGDivisionType.NORMAL)){
				if(sb.length() > 0){
					sb.append(", ");
				}
				sb.append(division.getEnters()).append(':').append(division.getTimes());
			}
		}
		return sb.toString();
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

		SchemaBuilder object(String name, String description) {
			return add(name, "object", description, true);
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