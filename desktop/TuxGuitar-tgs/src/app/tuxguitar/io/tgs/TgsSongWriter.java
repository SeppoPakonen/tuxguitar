package app.tuxguitar.io.tgs;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;

import app.tuxguitar.io.base.TGFileFormat;
import app.tuxguitar.io.base.TGFileFormatException;
import app.tuxguitar.io.base.TGSongWriter;
import app.tuxguitar.io.base.TGSongWriterHandle;
import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGChannel;
import app.tuxguitar.song.models.TGChannelParameter;
import app.tuxguitar.song.models.TGColor;
import app.tuxguitar.song.models.TGDivisionType;
import app.tuxguitar.song.models.TGDuration;
import app.tuxguitar.song.models.effects.TGEffectBend;
import app.tuxguitar.song.models.effects.TGEffectGrace;
import app.tuxguitar.song.models.effects.TGEffectHarmonic;
import app.tuxguitar.song.models.effects.TGEffectTremoloBar;
import app.tuxguitar.song.models.effects.TGEffectTrill;
import app.tuxguitar.song.models.effects.TGEffectTremoloPicking;
import app.tuxguitar.song.models.TGMeasure;
import app.tuxguitar.song.models.TGMarker;
import app.tuxguitar.song.models.TGMeasureHeader;
import app.tuxguitar.song.models.TGNote;
import app.tuxguitar.song.models.TGNoteEffect;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGString;
import app.tuxguitar.song.models.TGTempo;
import app.tuxguitar.song.models.TGTimeSignature;
import app.tuxguitar.song.models.TGTrack;
import app.tuxguitar.song.models.TGVoice;

/**
 * Writer for the TGS plain-text song format (docs/TGS-GRAMMAR-v1.md).
 * Deterministic and diff-stable: defaults omitted, one entity per line.
 */
public class TgsSongWriter implements TGSongWriter {

	public static final TGFileFormat FILE_FORMAT = new TGFileFormat("TuxGuitar Plain Text", "application/x-tuxguitar-tgs", new String[]{ "tgs" });

	private BufferedWriter writer;
	// USQ of 120 BPM (microseconds per quarter): treat as implicit default so it is not emitted
	private long lastTempo = 500000L;

	public TgsSongWriter() {
		super();
	}

	public TGFileFormat getFileFormat(){
		return FILE_FORMAT;
	}

	public void write(TGSongWriterHandle handle) throws TGFileFormatException {
		try{
			this.writer = new BufferedWriter(new OutputStreamWriter(handle.getOutputStream(), StandardCharsets.UTF_8));
			this.lastTempo = 500000L;
			writeSong(handle.getSong());
			this.writer.flush();
		}catch(Throwable throwable){
			throw new TGFileFormatException(throwable);
		}
	}

	private void line(String text) throws IOException {
		this.writer.write(text);
		this.writer.newLine();
	}

	private void value(String key, String val){
		if(val != null && val.length() > 0){
			try{
				line(key + ":" + TgsGrammar.row(val));
			}catch(IOException e){
				throw new RuntimeException(e);
			}
		}
	}

	private void writeSong(TGSong song) throws IOException {
		line(TgsGrammar.MAGIC + " " + TgsGrammar.FORMAT_VERSION);

		value("title", song.getName());
		value("author", song.getAuthor());
		value("artist", song.getArtist());
		value("album", song.getAlbum());
		value("date", song.getDate());
		value("copyright", song.getCopyright());
		value("writer", song.getWriter());
		value("transcriber", song.getTranscriber());
		value("comments", song.getComments());

		// Channel registry: one row per channel in iteration order, including channels no
		// track references. GMChannelRouterConfigurator assigns MIDI channels by walking
		// this exact list, so both membership and order must survive the round-trip.
		Iterator<TGChannel> channels = song.getChannels();
		while(channels.hasNext()){
			TGChannel channel = channels.next();
			List<Object> cells = new java.util.ArrayList<Object>();
			cells.add(channel.getChannelId());
			cells.add(channel.getBank());
			cells.add(channel.getProgram());
			cells.add(channel.getVolume());
			cells.add(channel.getBalance());
			cells.add(channel.getName() == null ? "" : channel.getName());
			Iterator<TGChannelParameter> params = channel.getParameters();
			while(params.hasNext()){
				TGChannelParameter param = params.next();
				cells.add(param.getKey() + "=" + param.getValue());
			}
			line("chan:" + TgsGrammar.row(cells.toArray()));
		}

		int tracks = song.countTracks();
		for(int i = 0 ; i < tracks ; i ++ ){
			writeTrack(song, song.getTrack(i), i);
		}
	}

	private TGChannel findChannelById(TGSong song, int channelId){
		Iterator<TGChannel> it = song.getChannels();
		while(it.hasNext()){
			TGChannel channel = it.next();
			if(channel.getChannelId() == channelId){
				return channel;
			}
		}
		return null;
	}

	private void writeTrack(TGSong song, TGTrack track, int index) throws IOException {
		line("track" + index + ":");

		StringBuilder props = new StringBuilder();
		appendProp(props, "name", track.getName());
		TGColor color = track.getColor();
		if(color != null){
			appendPropRaw(props, "color", String.format("%02x%02x%02x", color.getR(), color.getG(), color.getB()));
		}
		if(track.isSolo()){
			appendPropRaw(props, "solo", "1");
		}
		if(track.isMute()){
			appendPropRaw(props, "mute", "1");
		}
		if(track.isPercussion()){
			appendPropRaw(props, "drums", "1");
		}
		int channelId = track.getChannelId();
		if(channelId >= 0){
			appendPropRaw(props, "chan", String.valueOf(channelId));
			TGChannel channel = findChannelById(song, channelId);
			if(channel != null){
				if(channel.getBank() != TGChannel.DEFAULT_BANK && channel.getBank() != TGChannel.DEFAULT_PERCUSSION_BANK){
					appendPropRaw(props, "bank", String.valueOf(channel.getBank()));
				}
				if(channel.getProgram() != TGChannel.DEFAULT_PROGRAM){
					appendPropRaw(props, "prog", String.valueOf(channel.getProgram()));
				}
				if(channel.getVolume() != TGChannel.DEFAULT_VOLUME){
					appendPropRaw(props, "vol", String.valueOf(channel.getVolume()));
				}
				if(channel.getBalance() != TGChannel.DEFAULT_BALANCE){
					appendPropRaw(props, "pan", String.valueOf(channel.getBalance()));
				}
				if(channel.getName() != null && !channel.getName().isEmpty()){
					appendProp(props, "cname", channel.getName());
				}
				Iterator<TGChannelParameter> params = channel.getParameters();
				while(params.hasNext()){
					TGChannelParameter param = params.next();
					appendPropRaw(props, "par", param.getKey() + "=" + param.getValue());
				}
			}
		}
		if(track.getMaxFret() != TGTrack.DEFAULT_MAX_FRET){
			appendPropRaw(props, "frets", String.valueOf(track.getMaxFret()));
		}
		if(track.getOffset() != 0){
			// capo / open-position offset of the whole track
			appendPropRaw(props, "off", String.valueOf(track.getOffset()));
		}
		line("  props:" + props);

		writeStrings(track);

		app.tuxguitar.song.models.TGLyric lyrics = track.getLyrics();
		if(lyrics != null && (!lyrics.isEmpty() || lyrics.getFrom() != 1)){
			// raw syllable string preserved verbatim; tokens are space/newline separated
			line("  lyr:" + lyrics.getFrom() + "," + TgsGrammar.row(lyrics.getLyrics()));
		}

		Iterator<TGMeasure> measures = track.getMeasures();
		while(measures.hasNext()){
			TGMeasure measure = measures.next();
			TGMeasureHeader header = measure.getHeader();
			int number = header != null ? header.getNumber() : 0;
			if(number <= 0){
				number = fallbackNumber++; // degenerate model guard: keep order monotonic
			}
			writeMeasure(measure, number);
		}
		fallbackNumber = 1;
	}

	private int fallbackNumber = 1;

	private void appendProp(StringBuilder sb, String key, String val){
		if(val != null && val.length() > 0){
			appendPropRaw(sb, key, val);
		}
	}

	private void appendPropRaw(StringBuilder sb, String key, String val){
		if(sb.length() > 0){
			sb.append(",");
		}
		String cell = TgsGrammar.row(val);
		sb.append(key).append(":").append(cell);
	}

	private void writeStrings(TGTrack track) throws IOException {
		List<TGString> strings = track.getStrings();
		if(strings == null || strings.isEmpty()){
			return;
		}
		// Emit explicit rows only when tunings differ from standard EADGBE pitches;
		// otherwise absence means implicit standard tuning.
		boolean allStandard = strings.size() == STANDARD_TUNING.length;
		if(allStandard){
			for(int i = 0 ; i < strings.size() ; i ++ ){
				if(strings.get(i).getValue() != STANDARD_TUNING[i]){
					allStandard = false;
					break;
				}
			}
		}
		if(allStandard){
			return;
		}
		StringBuilder sb = new StringBuilder();
		for(int i = 0 ; i < strings.size() ; i ++ ){
			if(i > 0){
				sb.append(";");
			}
			sb.append(strings.get(i).getNumber()).append("=").append(strings.get(i).getValue());
		}
		line("  str:" + sb);
	}

	private static final int[] STANDARD_TUNING = new int[]{ 40, 45, 50, 55, 59, 64 }; // E2 A2 D3 G3 B3 E4 (MIDI-style pitches)

	private void writeMeasure(TGMeasure measure, int index) throws IOException {
		StringBuilder header = new StringBuilder();

		TGTimeSignature ts = measure.getTimeSignature();
		if(ts != null){
			header.append("time:").append(ts.getNumerator()).append("/").append(ts.getDenominator().getValue());
		}
		TGTempo tempo = measure.getTempo();
		if(tempo != null && tempo.getInUSQ() != this.lastTempo){
			this.lastTempo = tempo.getInUSQ();
			if(header.length() > 0){
				header.append(",");
			}
			header.append("tempo:").append(tempo.getInUSQ());
		}
		if(measure.isRepeatOpen()){
			appendHeaderPart(header, "rep:o");
		}
		if(measure.getRepeatClose() > 0){
			appendHeaderPart(header, "rep:c" + measure.getRepeatClose());
		}
		TGMeasureHeader hdr = measure.getHeader();
		if(hdr != null && hdr.getRepeatAlternative() != 0){
			// volta / alternate-ending bitmask; MusicXML renders <ending> barlines from it
			appendHeaderPart(header, "alt:" + hdr.getRepeatAlternative());
		}
		TGMarker marker = measure.getMarker();
		if(marker != null){
			// emit for empty titles too: a present-but-unnamed marker still renders
			// as a rehearsal mark in MusicXML, so dropping it would lose information
			String title = marker.getTitle() == null ? "" : marker.getTitle();
			appendHeaderPart(header, "marker:" + TgsGrammar.row(title));
		}
		if(measure.getTripletFeel() != TGMeasureHeader.TRIPLET_FEEL_NONE){
			appendHeaderPart(header, "feel:t" + measure.getTripletFeel());
		}
		if(measure.getKeySignature() != TGMeasure.DEFAULT_KEY_SIGNATURE){
			appendHeaderPart(header, "key:" + measure.getKeySignature());
		}
		if(measure.getClef() != TGMeasure.DEFAULT_CLEF){
			appendHeaderPart(header, "clef:" + measure.getClef());
		}

		List<TGBeat> beats = measure.getBeats();
		boolean hasContent = beats != null && !beats.isEmpty();
		if(header.length() == 0 && !hasContent){
			return; // empty measure at inherited state: nothing to say
		}
		String suffix = header.length() > 0 ? " " + header : "";
		line("  meas" + index + ":" + suffix);

		writeBeats(measure, beats);
	}

	private void appendHeaderPart(StringBuilder sb, String part){
		if(sb.length() > 0){
			sb.append(",");
		}
		sb.append(part);
	}

	private void writeBeats(TGMeasure measure, List<TGBeat> beats) throws IOException {
		int b = 1;
		long ticks = 0; // cumulative beat start in tick space (QUARTER_TIME per quarter)
		for(int bi = 0 ; bi < beats.size() ; bi ++ ){
			TGBeat beat = beats.get(bi);
			StringBuilder rows = new StringBuilder();
			boolean anyDurationVoice = false;
			for(int v = 0 ; v < TGBeat.MAX_VOICES ; v ++ ){
				TGVoice voice = beat.getVoice(v);
				if(voice == null){
					continue;
				}
				if(voice.countNotes() > 0){
					for(int n = 0 ; n < voice.countNotes() ; n ++ ){
						TGNote note = voice.getNote(n);
						if(rows.length() > 0){
							rows.append("\n");
						}
						String eff = formatEffects(note.getEffect());
						if(note.isTiedNote()){
							eff = "-".equals(eff) ? "nt" : eff + ";nt";
						}
						if(note.getVelocity() != app.tuxguitar.song.models.TGVelocities.DEFAULT){
							eff = "-".equals(eff) ? "v" + note.getVelocity() : eff + ";v" + note.getVelocity();
						}
						rows.append("    ")
							.append(TgsGrammar.row(
								formatPosition(ticks),
								v,
								note.getString() > 0 ? note.getString() : "-",
								note.getValue(),
								formatDuration(voice.getDuration()),
								eff
							));
					}
				}else if(voice.getDuration() != null){
					anyDurationVoice = true;
					if(voice.isEmpty() && isDefaultDuration(voice.getDuration())){
						continue; // reader rebuilds exactly this state; no row needed
					}
					// noteless voice holding a noteworthy rest: autoCompleteSilences and the
					// MusicXML writer consume both its duration AND its cleared empty-flag
					// state (an empty flag is indistinguishable from the default at read
					// time), so the row must carry it explicitly.
					if(rows.length() > 0){
						rows.append("\n");
					}
					rows.append("    ")
						.append(TgsGrammar.row(
							formatPosition(ticks),
							v,
							"-",
							"-",
							formatDuration(voice.getDuration()),
							"-"
						));
				}
			}
			if(rows.length() == 0 && anyDurationVoice){
				// beat without emitted rows but with rested voices (e.g. an all-empty beat
				// in an un-normalized model): still emit one row so the beat is not lost
				for(int v = 0 ; v < TGBeat.MAX_VOICES ; v ++ ){
					TGVoice voice = beat.getVoice(v);
					if(voice != null && voice.getDuration() != null){
						rows.append("    ")
							.append(TgsGrammar.row(
								formatPosition(ticks),
								v,
								"-",
								"-",
								formatDuration(voice.getDuration()),
								"-"
							));
						break;
					}
				}
			}
			app.tuxguitar.song.models.TGText beatText = beat.getText();
			if(beatText != null && !beatText.isEmpty()){
				// beat-attached annotation text: dedicated row with voice -1, payload in eff cell
				if(rows.length() > 0){
					rows.append("\n");
				}
				rows.append("    ")
					.append(TgsGrammar.row(
						formatPosition(ticks),
						-1,
						"-",
						"-",
						"-",
						"tx:" + beatText.getValue()
					));
			}
			if(rows.length() > 0){
				line("  notes" + b + "{beat,voice,string,value,dur,eff}:");
				this.writer.write(rows.toString());
				this.writer.newLine();
			}
			ticks += beatTicks(beat);
			b ++;
		}
	}

	/** True when the duration equals what TGFactory.newDuration() constructs (QUARTER,
	 *  undotted, normal division); such rows can be omitted losslessly because the
	 *  reader's freshly built voices carry exactly this state. */
	private boolean isDefaultDuration(TGDuration duration){
		return duration.getValue() == TGDuration.QUARTER
			&& !duration.isDotted()
			&& !duration.isDoubleDotted()
			&& (duration.getDivision() == null || duration.getDivision().isEqual(TGDivisionType.NORMAL));
	}

	/** Duration of a beat in tick space, derived from its first note-bearing voice, rest beats included. */
	private long beatTicks(TGBeat beat){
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
		} else if(duration.isDoubleDotted()){
			base = base * 7 / 4;
		}
		TGDivisionType division = duration.getDivision();
		if(division != null && !division.isEqual(TGDivisionType.NORMAL)){
			base = base * division.getTimes() / division.getEnters();
		}
		return base;
	}

	/** Beat position in quarter-note units from the measure start, max 3 decimals. */
	private String formatPosition(long ticks){
		long unit = TGDuration.QUARTER_TIME;
		long whole = ticks / unit;
		// round to nearest per-mille so the reader can reconstruct ticks exactly
		long frac = ((ticks % unit) * 2000 + unit) / (unit * 2);
		if(frac == 0){
			return String.valueOf(whole);
		}
		String digits = String.format("%03d", frac);
		while(digits.length() > 1 && digits.endsWith("0")){
			digits = digits.substring(0, digits.length() - 1);
		}
		return whole + "." + digits;
	}

	private String formatDuration(TGDuration duration){
		if(duration == null){
			return "-";
		}
		StringBuilder sb = new StringBuilder();
		int value = duration.getValue();
		if(value == TGDuration.WHOLE || value == TGDuration.HALF || value == TGDuration.QUARTER
			|| value == TGDuration.EIGHTH || value == TGDuration.SIXTEENTH || value == TGDuration.THIRTY_SECOND
			|| value == TGDuration.SIXTY_FOURTH){
			sb.append("1/").append(value); // numerator always 1 in this encoding family
		}else{
			sb.append(value); // unusual index: emit raw, round-trips exactly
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

	private String formatEffects(TGNoteEffect effect){
		if(effect == null){
			return "-";
		}
		StringBuilder sb = new StringBuilder();
		appendCode(sb, effect.isVibrato() ? "tv" : null);
		appendCode(sb, effect.isSlide() ? "sl" : null);
		appendCode(sb, effect.isHammer() ? "hm" : null);
		appendCode(sb, effect.isDeadNote() ? "dh" : null);
		appendCode(sb, effect.isGhostNote() ? "gh" : null);
		appendCode(sb, effect.isHeavyAccentuatedNote() ? "aA" : (effect.isAccentuatedNote() ? "ac" : null));
		appendCode(sb, effect.isPalmMute() ? "pm" : null);
		appendCode(sb, effect.isStaccato() ? "st" : null);
		appendCode(sb, effect.isTapping() ? "tt" : null);
		appendCode(sb, effect.isSlapping() ? "sp" : null);
		appendCode(sb, effect.isPopping() ? "pp" : null);
		appendCode(sb, effect.isFadeIn() ? "fi" : null);
		appendCode(sb, effect.isLetRing() ? "lr" : null);
		// tie-to-next lives on TGNote itself (isTiedNote marks incoming ties only in this model version)

		TGEffectBend bend = effect.getBend();
		if(bend != null && !bend.getPoints().isEmpty()){
			StringBuilder pts = new StringBuilder();
			Iterator<TGEffectBend.BendPoint> it = bend.getPoints().iterator();
			while(it.hasNext()){
				TGEffectBend.BendPoint p = it.next();
				if(pts.length() > 0){
					pts.append("|");
				}
				pts.append(p.getPosition()).append(":").append(p.getValue());
			}
			appendCode(sb, "bn[" + pts + "]");
		}
		TGEffectTremoloBar bar = effect.getTremoloBar();
		if(bar != null && !bar.getPoints().isEmpty()){
			StringBuilder pts = new StringBuilder();
			Iterator<TGEffectTremoloBar.TremoloBarPoint> it = bar.getPoints().iterator();
			while(it.hasNext()){
				TGEffectTremoloBar.TremoloBarPoint p = it.next();
				if(pts.length() > 0){
					pts.append("|");
				}
				pts.append(p.getPosition()).append(":").append(p.getValue() + TGEffectTremoloBar.MAX_VALUE_LENGTH);
			}
			appendCode(sb, "tb[" + pts + "]");
		}
		TGEffectHarmonic harmonic = effect.getHarmonic();
		if(harmonic != null){
			// always emit type and data: TYPE_NATURAL is 1 (not 0) and natural
			// harmonics carry a frequency-table index in data that MusicXML needs
			appendCode(sb, "hb:" + harmonic.getType() + ":" + harmonic.getData());
		}
		TGEffectGrace grace = effect.getGrace();
		if(grace != null){
			StringBuilder g = new StringBuilder("gr[");
			if(grace.isDead()){
				g.append("d");
			}
			if(grace.isOnBeat()){
				g.append("b");
			}
			g.append("]").append(grace.getFret()).append(":")
				.append(grace.getDuration()).append(":")
				.append(grace.getDynamic()).append(":")
				.append(grace.getTransition());
			appendCode(sb, g.toString());
		}
		TGEffectTrill trill = effect.getTrill();
		if(trill != null){
			appendCode(sb, "tr[" + trill.getFret() + ":" + trill.getDuration().getValue() + "]");
		}
		TGEffectTremoloPicking picking = effect.getTremoloPicking();
		if(picking != null){
			appendCode(sb, "tp:" + picking.getDuration().getValue());
		}

		if(sb.length() == 0){
			return "-";
		}
		return sb.toString();
	}

	private void appendCode(StringBuilder sb, String code){
		if(code == null){
			return;
		}
		if(sb.length() > 0){
			sb.append(";");
		}
		sb.append(code);
	}
}