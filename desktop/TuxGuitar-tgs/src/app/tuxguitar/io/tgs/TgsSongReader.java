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
				if(inNotesHeader && currentBeatRows != null && !trimmed.contains("{") && !trimmed.endsWith(":")){
					// data rows are CSV cells only while a notes block header was just seen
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
						currentBeatRows.add(row);
					}
					continue;
				}
				// unknown statement inside a track block: skip (forward compatible)
			}

			buildSong(factory, song, tracks);
			handle.setSong(song);
		}catch(Exception e){
			throw new TGFileFormatException(e);
		}
	}

	private String stripComment(String value){
		int hash = value.indexOf('#');
		return hash >= 0 ? value.substring(0, hash) : value;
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
			return trimmed.substring(1, trimmed.length() - 1).replace("\"\"", "\"").replace("\\n", "\n");
		}
		return trimmed;
	}

	private void buildSong(TGFactory factory, TGSong song, List<TrackData> tracks) throws TGFileFormatException {
		// Phase A: song-global measure headers keyed by the declared global measure number.
		int headerCount = 0;
		for(TrackData trackData : tracks){
			for(MeasureData md : trackData.measures){
				headerCount = Math.max(headerCount, md.number);
			}
		}
		List<TGMeasureHeader> headers = new ArrayList<TGMeasureHeader>();
		long start = TGDuration.QUARTER_TIME;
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
					fillBeats(factory, measure, md);
				}
				track.addMeasure(measure);
			}
			applyStrings(factory, track, td.strParts);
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

	private void applyHeaderParts(TGFactory factory, TGMeasureHeader header, List<String> parts){
		for(String part : parts){
			if(part.startsWith("time:")){
				String[] xy = part.substring(5).split("/");
				TGTimeSignature ts = header.getTimeSignature();
				ts.setNumerator(TgsGrammar.parseInt(xy[0], 4));
				ts.getDenominator().setValue(TgsGrammar.parseInt(xy.length > 1 ? xy[1] : "4", 4));
			}else if(part.startsWith("tempo:")){
				TGTempo tempo = header.getTempo();
				tempo.setValueBase(TgsGrammar.parseInt(part.substring(6), 500000), 1, false);
			}else if(part.startsWith("marker:")){
				TGMarker marker = header.getMarker();
				if(marker == null){
					marker = factory.newMarker();
					header.setMarker(marker);
				}
				marker.setTitle(unquote(part.substring(7)));
			}else if(part.startsWith("rep:o")){
				header.setRepeatOpen(true);
			}else if(part.startsWith("rep:c")){
				header.setRepeatClose(TgsGrammar.parseInt(part.substring(5), -1));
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
			String val = unquote(part.substring(colon + 1));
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
			}else if(key.equals("drums") || key.equals("bank") || key.equals("prog") || key.equals("vol") || key.equals("pan")){
				hasChannelValues = true;
			}
			// frets: informational (derived from content); ignored on load
		}
		if(hasChannelValues){
			int channelId = track.getChannelId();
			while(song.countChannels() <= channelId){
				TGChannel channel = factory.newChannel();
				channel.setChannelId(song.countChannels());
				song.addChannel(channel);
			}
			if(channelId >= 0 && channelId < song.countChannels()){
				TGChannel channel = song.getChannel(channelId);
				for(String part : parts){
					int colon = part.indexOf(':');
					if(colon < 0){
						continue;
					}
					String key = part.substring(0, colon);
					String val = part.substring(colon + 1);
					if(key.equals("drums")){
						channel.setBank("0".equals(unquote(val)) ? TGChannel.DEFAULT_BANK : TGChannel.DEFAULT_PERCUSSION_BANK);
					}else if(key.equals("bank")){
						channel.setBank((short)TgsGrammar.parseInt(unquote(val), TGChannel.DEFAULT_BANK));
					}else if(key.equals("prog")){
						channel.setProgram((short)TgsGrammar.parseInt(unquote(val), TGChannel.DEFAULT_PROGRAM));
					}else if(key.equals("vol")){
						channel.setVolume((short)TgsGrammar.parseInt(unquote(val), TGChannel.DEFAULT_VOLUME));
					}else if(key.equals("pan")){
						channel.setBalance((short)TgsGrammar.parseInt(unquote(val), TGChannel.DEFAULT_BALANCE));
					}
				}
				channel.setName(new TGSongManager(factory).createChannelNameFromProgram(song, channel));
			}
		}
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
		for(int b = 0 ; b < md.beatRows.size() ; b ++ ){
			List<NoteRow> rows = md.beatRows.get(b);
			if(rows.isEmpty()){
				continue;
			}
			TGBeat beat = factory.newBeat();
			measure.addBeat(beat);
			for(NoteRow row : rows){
				int voiceIndex = Math.min(Math.max(row.voice, 0), TGBeat.MAX_VOICES - 1);
				app.tuxguitar.song.models.TGVoice voice = beat.getVoice(voiceIndex);
				if(voice == null){
					continue;
				}
				parseDuration(row.durationText, voice.getDuration());
				if(row.rest){
					continue; // rest beat: duration set, no note added
				}
				TGNote note = factory.newNote();
				note.setValue(row.value);
				if(row.string > 0){
					note.setString(row.string);
				}
				parseEffects(row.effects, note.getEffect(), factory);
				voice.addNote(note);
			}
		}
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