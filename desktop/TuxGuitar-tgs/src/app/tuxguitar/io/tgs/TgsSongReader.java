package app.tuxguitar.io.tgs;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import app.tuxguitar.io.base.TGFileFormat;
import app.tuxguitar.io.base.TGFileFormatException;
import app.tuxguitar.io.base.TGSongReader;
import app.tuxguitar.io.base.TGSongReaderHandle;
import app.tuxguitar.song.factory.TGFactory;
import app.tuxguitar.song.managers.TGSongManager;
import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGChannel;
import app.tuxguitar.song.models.TGChannelParameter;
import app.tuxguitar.song.models.TGDuration;
import app.tuxguitar.song.models.TGMeasure;
import app.tuxguitar.song.models.TGMeasureHeader;
import app.tuxguitar.song.models.TGMarker;
import app.tuxguitar.song.models.TGNote;
import app.tuxguitar.song.models.TGNoteEffect;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGString;
import app.tuxguitar.song.models.TGTempo;
import app.tuxguitar.song.models.TGTimeSignature;
import app.tuxguitar.song.models.TGTrack;
import app.tuxguitar.song.models.effects.TGEffectBend;
import app.tuxguitar.song.models.effects.TGEffectGrace;
import app.tuxguitar.song.models.effects.TGEffectHarmonic;
import app.tuxguitar.song.models.effects.TGEffectTremoloBar;
import app.tuxguitar.song.models.effects.TGEffectTrill;
import app.tuxguitar.song.models.effects.TGEffectTremoloPicking;

/**
 * Reader for the TGS plain-text song format (docs/TGS-GRAMMAR-v1.md).
 * Two-phase: parses all statements into lightweight records first, then builds the
 * song model once the full measure-header list is known (headers are song-global,
 * exactly like TEF semantics). Unknown keys are skipped (forward compatibility).
 */
public class TgsSongReader implements TGSongReader {

	private static class NoteRow {
		String beatPosition;
		int voice;
		int string; // 0 = none
		int value;
		boolean rest; // true when both string and value cells are "-", a pure rest beat row
		String durationText;
		String effects;
		String beatText; // non-null for the dedicated voice=-1 annotation row ("tx:" payload)
	}

	private static class MeasureData {
		int number; // global (song-wide) measure number from the "meas<N>:" statement
		List<String> headerParts = new ArrayList<String>();
		List<List<NoteRow>> beatRows = new ArrayList<List<NoteRow>>();
	}

	private static class TrackData {
		List<String> propParts = new ArrayList<String>();
		List<String> strParts = new ArrayList<String>();
		List<MeasureData> measures = new ArrayList<MeasureData>();
		String lyrics; // raw syllable string exactly as stored on the track (null = absent)
		int lyricFrom = 1;
	}

	/** One song-level "chan:" registry line: a channel including those no track references. */
	private static class ChannelRecord {
		int channelId;
		short bank;
		short program;
		short volume;
		short balance;
		String name;
		List<String[]> parameters = new ArrayList<String[]>();
	}

	public TGFileFormat getFileFormat(){
		return TgsSongWriter.FILE_FORMAT;
	}

	public void read(TGSongReaderHandle handle) throws TGFileFormatException {
		try{
			BufferedReader reader = new BufferedReader(new InputStreamReader(handle.getInputStream(), StandardCharsets.UTF_8));
			TGFactory factory = handle.getFactory();

			TGSong song = factory.newSong();
			List<TrackData> tracks = new ArrayList<TrackData>();
			List<ChannelRecord> channels = new ArrayList<ChannelRecord>();
			TrackData currentTrack = null;
			MeasureData currentMeasure = null;
			boolean inNotesHeader = false;
			List<NoteRow> currentBeatRows = null;
			int currentBeatIndex = -1;

			String line;
			while((line = reader.readLine()) != null){
				if(line.length() == 0 || line.trim().length() == 0 || line.startsWith("#")){
					continue;
				}
				if(line.startsWith(TgsGrammar.MAGIC)){
					int version = TgsGrammar.parseInt(line.substring(TgsGrammar.MAGIC.length()).trim(), -1);
					if(version > TgsGrammar.FORMAT_VERSION){
						throw new TGFileFormatException("Unsupported TGS version: " + version);
					}
					continue;
				}

				String trimmed = line.trim();
				String indent = line.substring(0, line.length() - trimmed.length());

				if(trimmed.startsWith("chan:") && !trimmed.startsWith("channel")){
					// channel registry row (song-level): keeps orphan channels that no
					// track references, so GM channel routing stays identical on reload
					List<String> cells = TgsGrammar.split(stripComment(trimmed.substring(5)));
					ChannelRecord cr = new ChannelRecord();
					cr.channelId = TgsGrammar.parseInt(cells.get(0), -1);
					cr.bank = (short)TgsGrammar.parseInt(cells.size() > 1 ? cells.get(1) : String.valueOf(TGChannel.DEFAULT_BANK), TGChannel.DEFAULT_BANK);
					cr.program = (short)TgsGrammar.parseInt(cells.size() > 2 ? cells.get(2) : String.valueOf(TGChannel.DEFAULT_PROGRAM), TGChannel.DEFAULT_PROGRAM);
					cr.volume = (short)TgsGrammar.parseInt(cells.size() > 3 ? cells.get(3) : String.valueOf(TGChannel.DEFAULT_VOLUME), TGChannel.DEFAULT_VOLUME);
					cr.balance = (short)TgsGrammar.parseInt(cells.size() > 4 ? cells.get(4) : String.valueOf(TGChannel.DEFAULT_BALANCE), TGChannel.DEFAULT_BALANCE);
					cr.name = cells.size() > 5 && cells.get(5).length() > 0 ? cells.get(5) : null;
					for(int ci = 6 ; ci < cells.size() ; ci ++ ){
						int eq = cells.get(ci).indexOf('=');
						if(eq > 0){
							cr.parameters.add(new String[]{ cells.get(ci).substring(0, eq), cells.get(ci).substring(eq + 1) });
						}
					}
					channels.add(cr);
					continue;
				}
				if(trimmed.startsWith("track") && Character.isDigit(trimmed.charAt(5)) && trimmed.endsWith(":")){
					currentTrack = new TrackData();
					tracks.add(currentTrack);
					currentMeasure = null;
					continue;
				}
				if(currentTrack == null){
					readMeta(song, trimmed);
					continue;
				}
				if(indent.length() < 2){
					readMeta(song, trimmed);
					continue;
				}

				if(trimmed.startsWith("props:")){
					splitProps(currentTrack.propParts, trimmed.substring(6));
					continue;
				}
				if(trimmed.startsWith("str:")){
					currentTrack.strParts.add(trimmed.substring(4));
					continue;
				}
				if(trimmed.startsWith("lyr:")){
					List<String> cells = TgsGrammar.split(trimmed.substring(4));
					if(!cells.isEmpty()){
						currentTrack.lyricFrom = TgsGrammar.parseInt(cells.get(0), 1);
						currentTrack.lyrics = cells.size() > 1 ? cells.get(1) : "";
					}
					continue;
				}
				if(trimmed.startsWith("meas") && trimmed.contains(":")){
					int colon = trimmed.indexOf(':');
					MeasureData md = new MeasureData();
					md.number = TgsGrammar.parseInt(trimmed.substring(4, colon), currentTrack.measures.size() + 1);
					String headerPart = trimmed.substring(colon + 1).trim();
					if(headerPart.length() > 0){
						splitProps(md.headerParts, headerPart);
					}
					currentTrack.measures.add(md);
					currentMeasure = md;
					currentBeatRows = null;
					inNotesHeader = false;
					continue;
				}
				if(currentMeasure != null && trimmed.startsWith("notes") && trimmed.contains("{")){
					currentBeatIndex ++;
					while(currentMeasure.beatRows.size() <= currentBeatIndex){
						currentMeasure.beatRows.add(new ArrayList<NoteRow>());
					}
					currentBeatRows = currentMeasure.beatRows.get(currentBeatIndex);
					inNotesHeader = true;
					continue;
				}
				if(inNotesHeader && currentBeatRows != null && trimmed.length() > 0 && Character.isDigit(trimmed.charAt(0))){
					// data rows are recognized by their leading numeric beat position, NOT by
					// shape heuristics: annotation payloads may legitimately end with ':'
					// (e.g. "tx:Voi muuttaa D:"), which older endsWith(":") checks mistook
					// for a section header and silently dropped.
					List<String> cells = TgsGrammar.split(stripComment(trimmed));
					if(cells.size() >= 5){
						NoteRow row = new NoteRow();
						row.beatPosition = cells.get(0);
						row.voice = TgsGrammar.parseInt(cells.get(1), 0);
						row.string = "-".equals(cells.get(2)) ? 0 : TgsGrammar.parseInt(cells.get(2), 0);
						row.rest = "-".equals(cells.get(2)) && "-".equals(cells.get(3));
						row.value = "-".equals(cells.get(3)) ? 0 : TgsGrammar.parseInt(cells.get(3), 0);
						row.durationText = cells.get(4);
						row.effects = cells.size() > 5 ? cells.get(5) : "-";
						if(row.effects.startsWith("tx:")){
							// split() already resolved quoting; payload is everything after "tx:"
							row.beatText = row.effects.substring(3);
						}
						currentBeatRows.add(row);
					}
					continue;
				}
				// unknown statement inside a track block: skip (forward compatible)
			}

			buildSong(factory, song, tracks, channels);
			handle.setSong(song);
		}catch(Exception e){
			throw new TGFileFormatException(e);
		}
	}

	/** Cuts at the first '#' that is OUTSIDE a quoted cell; quoted values keep '#'. */
	private String stripComment(String value){
		boolean inQuote = false;
		for(int i = 0 ; i < value.length() ; i ++ ){
			char c = value.charAt(i);
			if(c == '"'){
				if(inQuote && i + 1 < value.length() && value.charAt(i + 1) == '"'){
					i ++; // doubled quote inside a quoted cell
				}else{
					inQuote = !inQuote;
				}
			}else if(c == '#' && !inQuote){
				return value.substring(0, i);
			}
		}
		return value;
	}

	private void splitProps(List<String> target, String text){
		for(String part : TgsGrammar.split(text)){
			if(part.length() > 0){
				target.add(part);
			}
		}
	}

	private void readMeta(TGSong song, String line){
		if(line.startsWith("title:")){
			song.setName(unquote(line.substring(6)));
		}else if(line.startsWith("author:")){
			song.setAuthor(unquote(line.substring(7)));
		}else if(line.startsWith("artist:")){
			song.setArtist(unquote(line.substring(7)));
		}else if(line.startsWith("album:")){
			song.setAlbum(unquote(line.substring(6)));
		}else if(line.startsWith("date:")){
			song.setDate(unquote(line.substring(5)));
		}else if(line.startsWith("copyright:")){
			song.setCopyright(unquote(line.substring(10)));
		}else if(line.startsWith("writer:")){
			song.setWriter(unquote(line.substring(7)));
		}else if(line.startsWith("transcriber:")){
			song.setTranscriber(unquote(line.substring(12)));
		}else if(line.startsWith("comments:")){
			song.setComments(unquote(line.substring(9)));
		}
	}

	private String unquote(String value){
		String trimmed = value.trim();
		if(trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")){
			return trimmed.substring(1, trimmed.length() - 1).replace("\"\"", "\"").replace("\\n", "\n").replace("\\r", "\r");
		}
		return trimmed;
	}

	private void buildSong(TGFactory factory, TGSong song, List<TrackData> tracks, List<ChannelRecord> channelRecords) throws TGFileFormatException {
		// Phase 0: channel registry in file order. The insertion order and full membership
		// (including channels no track references) must match the original song exactly,
		// because GMChannelRouterConfigurator assigns MIDI channels by iterating it.
		for(ChannelRecord cr : channelRecords){
			TGChannel channel = factory.newChannel();
			channel.setChannelId(cr.channelId);
			channel.setBank(cr.bank);
			channel.setProgram(cr.program);
			channel.setVolume(cr.volume);
			channel.setBalance(cr.balance);
			if(cr.name != null){
				channel.setName(cr.name);
			}
			for(String[] param : cr.parameters){
				TGChannelParameter parameter = factory.newChannelParameter();
				parameter.setKey(param[0]);
				parameter.setValue(param[1]);
				channel.addParameter(parameter);
			}
			song.addChannel(channel);
		}

		// Phase A: song-global measure headers keyed by the declared global measure number.
		int headerCount = 0;
		for(TrackData trackData : tracks){
			for(MeasureData md : trackData.measures){
				headerCount = Math.max(headerCount, md.number);
			}
		}
		List<TGMeasureHeader> headers = new ArrayList<TGMeasureHeader>();
		long start = TGDuration.QUARTER_TIME;
		// tempo is encoded sparsely (only when it changes): carry the last declared
		// tempo forward so undeclared measures do not fall back to the 120 BPM default
		TGTempo declaredTempo = null;
		for(int m = 1 ; m <= headerCount ; m ++ ){
			TGMeasureHeader header = factory.newHeader();
			header.setNumber(m);
			header.setStart(start);
			song.addMeasureHeader(header);
			headers.add(header);

			MeasureData md = findFirstByNumber(tracks, m);
			if(md != null){
				applyHeaderParts(factory, header, md.headerParts);
			}
			if(md != null && hasTempoPart(md.headerParts)){
				declaredTempo = header.getTempo();
			}else if(declaredTempo != null){
				header.getTempo().copyFrom(declaredTempo);
			}
			start += header.getLength();
		}

		// Phase B: tracks. Each track consumes its own measure blocks, matched by number.
		for(int t = 0 ; t < tracks.size() ; t ++ ){
			TrackData td = tracks.get(t);
			TGTrack track = factory.newTrack();
			track.setNumber(t + 1);
			song.addTrack(track);
			applyTrackProps(factory, song, track, td.propParts);

			for(int m = 1 ; m <= headers.size() ; m ++ ){
				TGMeasure measure = factory.newMeasure(headers.get(m - 1));
				MeasureData md = findByNumber(td, m);
				if(md != null){
					applyKeySignature(measure, md.headerParts);
					fillBeats(factory, measure, md);
				}
				track.addMeasure(measure);
			}
			applyStrings(factory, track, td.strParts);
			if(td.lyrics != null){
				app.tuxguitar.song.models.TGLyric lyric = factory.newLyric();
				lyric.setFrom(td.lyricFrom);
				lyric.setLyrics(td.lyrics);
				track.setLyrics(lyric);
			}
		}
	}

	private void applyKeySignature(TGMeasure measure, List<String> parts){
		for(String part : parts){
			if(part.startsWith("key:")){
				measure.setKeySignature(TgsGrammar.parseInt(part.substring(4), TGMeasure.DEFAULT_KEY_SIGNATURE));
			}else if(part.startsWith("clef:")){
				measure.setClef(TgsGrammar.parseInt(part.substring(5), TGMeasure.DEFAULT_CLEF));
			}
		}
	}

	private MeasureData findFirstByNumber(List<TrackData> tracks, int number){
		for(TrackData td : tracks){
			MeasureData md = findByNumber(td, number);
			if(md != null){
				return md;
			}
		}
		return null;
	}

	private MeasureData findByNumber(TrackData td, int number){
		for(MeasureData md : td.measures){
			if(md.number == number){
				return md;
			}
		}
		return null;
	}

	private boolean hasTempoPart(List<String> parts){
		for(String part : parts){
			if(part.startsWith("tempo:")){
				return true;
			}
		}
		return false;
	}

	private void applyHeaderParts(TGFactory factory, TGMeasureHeader header, List<String> parts){
		for(String part : parts){
			if(part.startsWith("time:")){
				String[] xy = part.substring(5).split("/");
				TGTimeSignature ts = header.getTimeSignature();
				ts.setNumerator(TgsGrammar.parseInt(xy[0], 4));
				ts.getDenominator().setValue(TgsGrammar.parseInt(xy.length > 1 ? xy[1] : "4", 4));
			}else if(part.startsWith("tempo:")){
				// written value is microseconds per quarter (TGTempo.getInUSQ); convert back
				TGTempo parsed = TGTempo.fromUSQ(factory, TgsGrammar.parseInt(part.substring(6), 500000));
				header.getTempo().copyFrom(parsed);
			}else if(part.startsWith("marker:")){
				TGMarker marker = header.getMarker();
				if(marker == null){
					marker = factory.newMarker();
					header.setMarker(marker);
				}
				// part comes from TgsGrammar.split which already resolved quoting;
				// running unquote() again would trim meaningful whitespace
				marker.setTitle(part.substring(7));
			}else if(part.startsWith("rep:o")){
				header.setRepeatOpen(true);
			}else if(part.startsWith("rep:c")){
				header.setRepeatClose(TgsGrammar.parseInt(part.substring(5), -1));
			}else if(part.startsWith("alt:")){
				// volta / alternate-ending bitmask: bit N = ending N+1 is active here;
				// MusicXMLWriter renders <ending> barlines from this exact field
				header.setRepeatAlternative(TgsGrammar.parseInt(part.substring(4), 0));
			}else if(part.startsWith("feel:t")){
				header.setTripletFeel(TgsGrammar.parseInt(part.substring(6), TGMeasureHeader.TRIPLET_FEEL_NONE));
			}
			// unknown header parts ignored
		}
	}

	private void applyTrackProps(TGFactory factory, TGSong song, TGTrack track, List<String> parts){
		boolean hasChannelValues = false;
		for(String part : parts){
			int colon = part.indexOf(':');
			if(colon < 0){
				continue;
			}
			String key = part.substring(0, colon);
			// parts come from TgsGrammar.split, which already resolved CSV quoting;
			// an extra unquote() pass would trim meaningful whitespace inside values
			String val = part.substring(colon + 1);
			if(key.equals("name")){
				track.setName(val);
			}else if(key.equals("solo")){
				track.setSolo(!"0".equals(val));
			}else if(key.equals("mute")){
				track.setMute(!"0".equals(val));
			}else if(key.equals("chan")){
				track.setChannelId(TgsGrammar.parseInt(val, track.getChannelId()));
			}else if(key.equals("color")){
				if(val.length() == 6){
					TGColorHolder.apply(track, val);
				}
			}else if(key.equals("off")){
				track.setOffset(TgsGrammar.parseInt(val, 0));
			}else if(key.equals("drums") || key.equals("bank") || key.equals("prog") || key.equals("vol") || key.equals("pan") || key.equals("cname") || key.equals("par")){
				hasChannelValues = true;
			}
			// frets: informational (derived from content); ignored on load
		}
		if(hasChannelValues){
			int channelId = track.getChannelId();
			TGChannel channel = findChannelById(song, channelId);
			if(channel == null && channelId >= 0){
				// create the channel carrying exactly this id; ids must survive round-trips
				channel = factory.newChannel();
				channel.setChannelId(channelId);
				song.addChannel(channel);
			}
			if(channel != null){
				for(String part : parts){
					int colon = part.indexOf(':');
					if(colon < 0){
						continue;
					}
					String key = part.substring(0, colon);
					String val = part.substring(colon + 1); // already CSV-decoded by split()
					if(key.equals("drums")){
						channel.setBank("0".equals(val) ? TGChannel.DEFAULT_BANK : TGChannel.DEFAULT_PERCUSSION_BANK);
					}else if(key.equals("bank")){
						channel.setBank((short)TgsGrammar.parseInt(val, TGChannel.DEFAULT_BANK));
					}else if(key.equals("prog")){
						channel.setProgram((short)TgsGrammar.parseInt(val, TGChannel.DEFAULT_PROGRAM));
					}else if(key.equals("vol")){
						channel.setVolume((short)TgsGrammar.parseInt(val, TGChannel.DEFAULT_VOLUME));
					}else if(key.equals("pan")){
						channel.setBalance((short)TgsGrammar.parseInt(val, TGChannel.DEFAULT_BALANCE));
					}else if(key.equals("cname")){
						channel.setName(val);
					}else if(key.equals("par")){
						String pv = val;
						int eq = pv.indexOf('=');
						if(eq > 0){
							TGChannelParameter param = factory.newChannelParameter();
							param.setKey(pv.substring(0, eq));
							param.setValue(pv.substring(eq + 1));
							channel.addParameter(param);
						}
					}
				}
				if(channel.getName() == null || channel.getName().isEmpty()){
					channel.setName(new TGSongManager(factory).createChannelNameFromProgram(song, channel));
				}
			}
		}
	}

	private TGChannel findChannelById(TGSong song, int channelId){
		java.util.Iterator<TGChannel> it = song.getChannels();
		while(it.hasNext()){
			TGChannel channel = it.next();
			if(channel.getChannelId() == channelId){
				return channel;
			}
		}
		return null;
	}

	private static class TGColorHolder {
		static void apply(TGTrack track, String hex){
			try{
				int r = Integer.parseInt(hex.substring(0, 2), 16);
				int g = Integer.parseInt(hex.substring(2, 4), 16);
				int b = Integer.parseInt(hex.substring(4, 6), 16);
				app.tuxguitar.song.models.TGColor color = track.getColor();
				color.setR(r);
				color.setG(g);
				color.setB(b);
			}catch(Exception e){
				System.err.println("tgs: bad color value " + hex);
			}
		}
	}

	private void applyStrings(TGFactory factory, TGTrack track, List<String> parts){
		if(parts.isEmpty()){
			return; // implicit standard tuning; nothing to restore explicitly here
		}
		for(String part : parts){
			for(String entry : part.split(";")){
				int eq = entry.indexOf('=');
				if(eq < 0){
					continue;
				}
				int number = TgsGrammar.parseInt(entry.substring(0, eq), 0);
				int value = TgsGrammar.parseInt(entry.substring(eq + 1), 0);
				while(track.getStrings().size() < number){
					TGString str = factory.newString();
					track.getStrings().add(str);
				}
				TGString str = track.getStrings().get(number - 1);
				str.setNumber(number);
				str.setValue(value);
			}
		}
	}

	private void fillBeats(TGFactory factory, TGMeasure measure, MeasureData md){
		long measureStart = measure.getHeader() != null ? measure.getHeader().getStart() : 0;
		for(int b = 0 ; b < md.beatRows.size() ; b ++ ){
			List<NoteRow> rows = md.beatRows.get(b);
			if(rows.isEmpty()){
				continue;
			}
			TGBeat beat = factory.newBeat();
			// restore the legacy beat start (absolute ticks) from the written position;
			// precise starts are recomputed later by TGSongManager.updatePreciseStart
			beat.setStart(measureStart + parseBeatTicks(rows.get(0).beatPosition));
			measure.addBeat(beat);
			for(NoteRow row : rows){
				if(row.beatText != null){
					app.tuxguitar.song.models.TGText text = factory.newText();
					text.setValue(row.beatText);
					beat.setText(text);
					continue;
				}
				int voiceIndex = Math.min(Math.max(row.voice, 0), TGBeat.MAX_VOICES - 1);
				app.tuxguitar.song.models.TGVoice voice = beat.getVoice(voiceIndex);
				if(voice == null){
					continue;
				}
				parseDuration(row.durationText, voice.getDuration());
				if(row.rest){
					// rest placeholder: the voice is intentionally present without notes.
					// Without clearing the cached empty flag, TGSongManager.updatePreciseStart
					// would treat the whole beat as removable ("empty beat?!") and drop it.
					voice.setEmpty(false);
					continue;
				}
				TGNote note = factory.newNote();
				note.setValue(row.value);
				if(row.string > 0){
					note.setString(row.string);
				}
				parseEffects(row.effects, note.getEffect(), factory);
				if(row.effects != null){
					for(String code : row.effects.split(";")){
						if(code.equals("nt")){
							note.setTiedNote(true);
						}else if(isVelocityCode(code)){
							note.setVelocity(Integer.parseInt(code.substring(1)));
						}
					}
				}
				voice.addNote(note);
			}
		}
	}

	/** Velocity code "v<N>" (only emitted when velocity differs from the default). */
	private boolean isVelocityCode(String code){
		if(code == null || code.length() < 2 || code.charAt(0) != 'v'){
			return false;
		}
		for(int i = 1 ; i < code.length() ; i ++){
			if(!Character.isDigit(code.charAt(i))){
				return false;
			}
		}
		return true;
	}

	/** Beat position in ticks; fraction is per-mille of a quarter (see writer formatPosition). */
	private long parseBeatTicks(String text){
		if(text == null || text.length() == 0 || text.equals("-")){
			return 0;
		}
		int dot = text.indexOf('.');
		if(dot < 0){
			return TgsGrammar.parseInt(text, 0) * TGDuration.QUARTER_TIME;
		}
		long whole = TgsGrammar.parseInt(text.substring(0, dot), 0);
		String fracText = text.substring(dot + 1);
		long frac = TgsGrammar.parseInt(fracText, 0);
		for(int i = fracText.length() ; i < 3 ; i ++){
			frac *= 10;
		}
		// round (not truncate): the writer's per-mille fraction can lose up to half a tick
		return whole * TGDuration.QUARTER_TIME + (TGDuration.QUARTER_TIME * frac + 500) / 1000;
	}

	private void parseDuration(String text, TGDuration duration){
		String body = text;
		int tuplet = body.indexOf(" t:");
		if(tuplet >= 0){
			String[] parts = body.substring(tuplet + 3).trim().split(":");
			if(parts.length == 2){
				duration.getDivision().setEnters(TgsGrammar.parseInt(parts[0], 1));
				duration.getDivision().setTimes(TgsGrammar.parseInt(parts[1], 1));
			}
			body = body.substring(0, tuplet);
		}
		int dots = 0;
		while(body.endsWith(".")){
			body = body.substring(0, body.length() - 1);
			dots ++;
		}
		if(body.startsWith("1/")){
			duration.setValue(TgsGrammar.parseInt(body.substring(2), TGDuration.QUARTER));
		}else{
			duration.setValue(TgsGrammar.parseInt(body, TGDuration.QUARTER));
		}
		duration.setDotted(dots >= 1);
		duration.setDoubleDotted(dots >= 2);
	}

	private void parseEffects(String text, TGNoteEffect effect, TGFactory factory){
		if(text == null || text.equals("-") || text.length() == 0){
			return;
		}
		for(String code : text.split(";")){
			if(code.length() == 0){
				continue;
			}
			if(code.startsWith("tv") && code.length() == 2){
				effect.setVibrato(true);
			}else if(code.equals("sl")){
				effect.setSlide(true);
			}else if(code.equals("hm")){
				effect.setHammer(true);
			}else if(code.equals("dh")){
				effect.setDeadNote(true);
			}else if(code.equals("gh")){
				effect.setGhostNote(true);
			}else if(code.equals("ac")){
				effect.setAccentuatedNote(true);
			}else if(code.equals("aA")){
				effect.setHeavyAccentuatedNote(true);
			}else if(code.equals("pm")){
				effect.setPalmMute(true);
			}else if(code.equals("st")){
				effect.setStaccato(true);
			}else if(code.equals("tt")){
				effect.setTapping(true);
			}else if(code.equals("sp")){
				effect.setSlapping(true);
			}else if(code.equals("pp")){
				effect.setPopping(true);
			}else if(code.equals("fi")){
				effect.setFadeIn(true);
			}else if(code.equals("lr")){
				effect.setLetRing(true);
			}else if(code.startsWith("bn[")){
				TGEffectBend bend = factory.newEffectBend();
				String[] pts = code.substring(3, code.length() - 1).split("\\|");
				for(String pt : pts){
					int sep = pt.indexOf(':');
					if(sep <= 0){
						continue;
					}
					bend.addPoint(TgsGrammar.parseInt(pt.substring(0, sep), 0), TgsGrammar.parseInt(pt.substring(sep + 1), 0));
				}
				effect.setBend(bend);
			}else if(code.startsWith("tb[")){
				TGEffectTremoloBar bar = factory.newEffectTremoloBar();
				String[] pts = code.substring(3, code.length() - 1).split("\\|");
				for(String pt : pts){
					int sep = pt.indexOf(':');
					if(sep <= 0){
						continue;
					}
					bar.addPoint(TgsGrammar.parseInt(pt.substring(0, sep), 0), TgsGrammar.parseInt(pt.substring(sep + 1), 0) - TGEffectTremoloBar.MAX_VALUE_LENGTH);
				}
				effect.setTremoloBar(bar);
			}else if(code.startsWith("hb:")){
				String[] hp = code.substring(3).split(":");
				TGEffectHarmonic harmonic = factory.newEffectHarmonic();
				harmonic.setType(TgsGrammar.parseInt(hp[0], TGEffectHarmonic.TYPE_NATURAL));
				if(hp.length > 1){
					harmonic.setData(TgsGrammar.parseInt(hp[1], 0));
				}
				effect.setHarmonic(harmonic);
			}else if(code.startsWith("gr")){
				TGEffectGrace grace = factory.newEffectGrace();
				String rest = code.substring(2);
				while(rest.startsWith("[")){
					int close = rest.indexOf(']');
					if(close < 0){
						break;
					}
					String flags = rest.substring(1, close);
					for(int f = 0 ; f < flags.length() ; f ++ ){
						if(flags.charAt(f) == 'd'){
							grace.setDead(true);
						}else if(flags.charAt(f) == 'b'){
							grace.setOnBeat(true);
						}
					}
					rest = rest.substring(close + 1);
				}
				String[] nums = rest.split(":");
				if(nums.length >= 4){
					grace.setFret(TgsGrammar.parseInt(nums[0], 0));
					grace.setDuration(TgsGrammar.parseInt(nums[1], 0));
					grace.setDynamic(TgsGrammar.parseInt(nums[2], 0));
					grace.setTransition(TgsGrammar.parseInt(nums[3], 0));
				}
				effect.setGrace(grace);
			}else if(code.startsWith("tr[")){
				TGEffectTrill trill = factory.newEffectTrill();
				String[] tp = code.substring(3, code.length() - 1).split(":");
				trill.setFret(TgsGrammar.parseInt(tp.length > 0 ? tp[0] : "0", 0));
				if(tp.length > 1){
					TGDuration td = factory.newDuration();
					td.setValue(TgsGrammar.parseInt(tp[1], TGDuration.QUARTER));
					trill.setDuration(td);
				}
				effect.setTrill(trill);
			}else if(code.startsWith("tp:")){
				TGEffectTremoloPicking picking = factory.newEffectTremoloPicking();
				TGDuration td = factory.newDuration();
				td.setValue(TgsGrammar.parseInt(code.substring(3), TGDuration.QUARTER));
				picking.setDuration(td);
				effect.setTremoloPicking(picking);
			}
			// unknown codes ignored (forward compatible)
		}
	}
}