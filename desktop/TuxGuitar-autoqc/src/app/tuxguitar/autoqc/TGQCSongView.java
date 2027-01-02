package app.tuxguitar.autoqc;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import app.tuxguitar.song.models.TGBeat;
import app.tuxguitar.song.models.TGChannel;
import app.tuxguitar.song.models.TGDuration;
import app.tuxguitar.song.models.TGLyric;
import app.tuxguitar.song.models.TGMeasure;
import app.tuxguitar.song.models.TGMeasureHeader;
import app.tuxguitar.song.models.TGNote;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGString;
import app.tuxguitar.song.models.TGTrack;
import app.tuxguitar.song.models.TGVoice;

/**
 * Read-only analysis facade over a (normalized) TGSong for the AutoQC engine.
 * The song model must already be normalized by the caller (updatePreciseStart +
 * autoCompleteSilences); this class never mutates anything it wraps.
 */
public class TGQCSongView {

	public static final String ROLE_DRUMS = "drums";
	public static final String ROLE_VOCALS = "vocals";
	public static final String ROLE_BASS = "bass";
	public static final String ROLE_GUITAR = "guitar";
	public static final String ROLE_KEYS = "keys";
	public static final String ROLE_STRINGS_ORCH = "orchestra-strings";
	public static final String ROLE_WINDS_ORCH = "orchestra-winds";
	public static final String ROLE_BRASS_ORCH = "orchestra-brass";
	public static final String ROLE_OTHER = "other";

	public static final class NoteRec {
		public int measure;        // 1-based measure number
		public long tick;          // global tick position from song start
		public int voice;          // 0-based voice index
		public int pitch;          // note value (MIDI-like, includes transposition)
		public int stringNumber;   // 1-based string on the track
		public long durationTicks;
		public int velocity;
		public boolean tied;
		public boolean palmMute;
		public boolean tremoloPicking;
	}

	public static final class TrackInfo {
		public int number;
		public String name = "";
		public Set<String> roles = new LinkedHashSet<String>();
		public String primaryRole = ROLE_OTHER;
		public boolean percussion;
		public int channelId = -1;
		public int program = -1;
		public int volume = -1;
		public int stringCount;
		public int maxFret;
		public List<NoteRec> notes = new ArrayList<NoteRec>();
		public int measureCount;
		public int emptyMeasures;
		public double emptyMeasuresRatio;
		public int longestSilentRun;
		public int nonRestBeats;
		public int firstTempoBpm = -1;
		public String modeTimeSignature = "";
		public double meterCoverage;   // share of measures using the mode time signature
		public Map<String, Integer> meterCounts = new LinkedHashMap<String, Integer>();
		public int tripletFeelEighthMeasures;
		public int tripletFeelSixteenthMeasures;
		public String[] lyricTokens = new String[0];
		public int lyricFromMeasure = 1;
		public boolean hasLyrics;
	}

	private final String title;
	private final String artist;
	private final String author;
	private final String sourceText;
	private final List<TrackInfo> tracks = new ArrayList<TrackInfo>();
	private int totalMeasures;

	public TGQCSongView(TGSong song) {
		this(song, null);
	}

	/**
	 * @param sourceHint optional provenance text (usually the original file name/path);
	 *        libraries often carry category keywords (lesson, medley, ...) only there
	 */
	public TGQCSongView(TGSong song, String sourceHint) {
		this.title = song.getName();
		this.artist = song.getArtist();
		this.author = song.getAuthor();
		StringBuilder text = new StringBuilder();
		if (title != null) {
			text.append(title);
		}
		text.append(' ');
		if (artist != null) {
			text.append(artist);
		}
		if (sourceHint != null) {
			text.append(' ').append(sourceHint);
		}
		this.sourceText = text.toString().toLowerCase();

		Map<Integer, TGChannel> channels = new LinkedHashMap<Integer, TGChannel>();
		for (Iterator<TGChannel> it = song.getChannels(); it != null && it.hasNext(); ) {
			TGChannel channel = it.next();
			channels.put(Integer.valueOf(channel.getChannelId()), channel);
		}

		for (Iterator<TGTrack> it = song.getTracks(); it.hasNext(); ) {
			tracks.add(buildTrack(it.next(), channels));
		}
		for (TrackInfo track : tracks) {
			totalMeasures += track.measureCount;
		}
	}

	private TrackInfo buildTrack(TGTrack track, Map<Integer, TGChannel> channels) {
		TrackInfo info = new TrackInfo();
		info.number = track.getNumber();
		info.name = track.getName() == null ? "" : track.getName();

		TGChannel channel = channels.get(Integer.valueOf(track.getChannelId()));
		if (channel != null) {
			info.channelId = channel.getChannelId();
			info.program = channel.getProgram();
			info.volume = channel.getVolume();
		}
		List<TGString> strings = track.getStrings();
		info.stringCount = strings == null ? 0 : strings.size();
		info.maxFret = track.getHighestFret();
		info.percussion = track.isPercussion()
			|| (channel != null && channel.isPercussionChannel())
			|| (info.channelId == TGChannel.DEFAULT_PERCUSSION_CHANNEL && channel != null && channel.getBank() >= 128);

		detectRoles(info, track);

		int run = 0;
		Map<String, Integer> meterCounts = new LinkedHashMap<String, Integer>();
		for (Iterator<TGMeasure> mit = track.getMeasures(); mit.hasNext(); ) {
			TGMeasure measure = mit.next();
			TGMeasureHeader header = measure.getHeader();
			info.measureCount++;

			if (header != null) {
				if (info.firstTempoBpm < 0 && header.getTempo() != null) {
					info.firstTempoBpm = header.getTempo().getQuarterValue();
				}
				try {
					String sig = header.getTimeSignature().getNumerator()
						+ "/" + header.getTimeSignature().getDenominator().getValue();
					Integer count = meterCounts.get(sig);
					meterCounts.put(sig, count == null ? Integer.valueOf(1) : Integer.valueOf(count.intValue() + 1));
				} catch (RuntimeException ignored) {
					// unusual headers may lack a usable time signature; coverage simply stays partial
				}
				int feel = header.getTripletFeel();
				if (feel == TGMeasureHeader.TRIPLET_FEEL_EIGHTH) {
					info.tripletFeelEighthMeasures++;
				} else if (feel == TGMeasureHeader.TRIPLET_FEEL_SIXTEENTH) {
					info.tripletFeelSixteenthMeasures++;
				}
			}

			long measureStart = 0;
			if (header != null) {
				Long precise = header.getPreciseStart();
				measureStart = precise != null ? precise.longValue() : header.getStart();
			}

			boolean measureHasNotes = false;
			for (TGBeat beat : measure.getBeats()) {
				boolean beatHasNote = false;
				for (int v = 0; v < TGBeat.MAX_VOICES; v++) {
					TGVoice voice = beat.getVoice(v);
					if (voice == null || voice.isEmpty()) {
						continue;
					}
					beatHasNote = true;
					long durationTicks = voice.getDuration() == null ? 0 : voice.getDuration().getTime();
					for (TGNote note : voice.getNotes()) {
						NoteRec rec = new NoteRec();
						rec.measure = header == null ? info.measureCount : header.getNumber();
						rec.tick = measureStart + beat.getStart();
						rec.voice = v;
						rec.pitch = note.getValue();
						rec.stringNumber = note.getString();
						rec.durationTicks = durationTicks;
						rec.velocity = note.getVelocity();
						rec.tied = note.isTiedNote();
						if (note.getEffect() != null) {
							rec.palmMute = note.getEffect().isPalmMute();
							rec.tremoloPicking = note.getEffect().isTremoloPicking();
						}
						info.notes.add(rec);
					}
				}
				if (beatHasNote) {
					info.nonRestBeats++;
					measureHasNotes = true;
				}
			}
			if (!measureHasNotes) {
				info.emptyMeasures++;
				run++;
				if (run > info.longestSilentRun) {
					info.longestSilentRun = run;
				}
			} else {
				run = 0;
			}
		}
		if (info.measureCount > 0) {
			info.emptyMeasuresRatio = (double) info.emptyMeasures / info.measureCount;
			int best = 0;
			String bestSig = "";
			for (Map.Entry<String, Integer> entry : meterCounts.entrySet()) {
				if (entry.getValue().intValue() > best) {
					best = entry.getValue().intValue();
					bestSig = entry.getKey();
				}
			}
			info.modeTimeSignature = bestSig;
			info.meterCoverage = (double) best / info.measureCount;
			info.meterCounts.putAll(meterCounts);
		}

		TGLyric lyrics = track.getLyrics();
		if (lyrics != null && !lyrics.isEmpty()) {
			String raw = lyrics.getLyrics();
			if (raw != null) {
				String[] tokens = raw.trim().split("\\s+");
				List<String> cleaned = new ArrayList<String>();
				for (String token : tokens) {
					if (token.length() > 0) {
						cleaned.add(token);
					}
				}
				info.lyricTokens = cleaned.toArray(new String[0]);
				info.hasLyrics = info.lyricTokens.length > 0;
				info.lyricFromMeasure = lyrics.getFrom();
			}
		}
		return info;
	}

	private void detectRoles(TrackInfo info, TGTrack track) {
		String name = info.name.toLowerCase();
		Set<String> roles = info.roles;

		if (info.percussion || contains(name, "drum", "rummut", "percuss", "bateri", "lyonti")) {
			roles.add(ROLE_DRUMS);
		}
		if (contains(name, "vocal", "voice", "laulu", "vox", "kuoro", "chorus", "sopraano", "alto", "tenori", "acapella", "a cappella")) {
			roles.add(ROLE_VOCALS);
		}
		boolean bassish = contains(name, "bass", "basso") && !contains(name, "double");
		if (bassish && (info.stringCount == 0 || info.stringCount <= 6)) {
			roles.add(ROLE_BASS);
		}
		boolean guitarish = contains(name, "guitar", "kitara", "gitu");
		if (guitarish || ((info.stringCount == 6 || info.stringCount == 7) && info.maxFret > 0 && !bassish && roles.isEmpty())) {
			roles.add(ROLE_GUITAR);
		}
		if (contains(name, "piano", "keyboards", "keyboard", "organ", "synth", "urut", "harpsi", "electric piano")) {
			roles.add(ROLE_KEYS);
		}
		if (contains(name, "violin", "viola", "cello", "harp", "jousi", "kontrabasso", "string ensemble")) {
			roles.add(ROLE_STRINGS_ORCH);
		}
		if (contains(name, "flute", "clarinet", "oboe", "bassoon", "piccolo", "recorder", "huilu", "saxophone", "saksi")) {
			roles.add(ROLE_WINDS_ORCH);
		}
		if (contains(name, "trumpet", "trombone", "tuba", "french horn", "horn", "passari", "torvi")) {
			roles.add(ROLE_BRASS_ORCH);
		}
		if (roles.isEmpty()) {
			roles.add(ROLE_OTHER);
		}

		// primary role precedence: most structural first
		String[] precedence = {ROLE_DRUMS, ROLE_VOCALS, ROLE_BASS, ROLE_GUITAR, ROLE_KEYS,
			ROLE_STRINGS_ORCH, ROLE_WINDS_ORCH, ROLE_BRASS_ORCH};
		for (String role : precedence) {
			if (roles.contains(role)) {
				info.primaryRole = role;
				return;
			}
		}
		info.primaryRole = ROLE_OTHER;
	}

	private static boolean contains(String haystack, String... needles) {
		for (String needle : needles) {
			if (haystack.contains(needle)) {
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ accessors

	public String getTitle() {
		return title;
	}

	public String getArtist() {
		return artist;
	}

	public String getAuthor() {
		return author;
	}

	/** Lower-cased title + artist + source hint, for keyword signals. */
	public String getSourceText() {
		return sourceText;
	}

	public List<TrackInfo> getTracks() {
		return tracks;
	}

	public int getTrackCount() {
		return tracks.size();
	}

	public int getTotalMeasures() {
		return totalMeasures;
	}

	public TrackInfo getTrack(int number) {
		for (TrackInfo info : tracks) {
			if (info.number == number) {
				return info;
			}
		}
		return null;
	}

	public List<TrackInfo> tracksWithRole(String role) {
		List<TrackInfo> result = new ArrayList<TrackInfo>();
		for (TrackInfo info : tracks) {
			if (info.roles.contains(role)) {
				result.add(info);
			}
		}
		return result;
	}

	public boolean hasRole(String role) {
		return !tracksWithRole(role).isEmpty();
	}

	public List<TrackInfo> pitchedTracks() {
		List<TrackInfo> result = new ArrayList<TrackInfo>();
		for (TrackInfo info : tracks) {
			if (!info.percussion && !info.roles.contains(ROLE_VOCALS)) {
				result.add(info);
			}
		}
		return result;
	}

	public List<TrackInfo> drumTracks() {
		return tracksWithRole(ROLE_DRUMS);
	}

	public int totalNotes() {
		int count = 0;
		for (TrackInfo info : tracks) {
			count += info.notes.size();
		}
		return count;
	}

	public int firstTempoBpm() {
		for (TrackInfo info : tracks) {
			if (info.firstTempoBpm > 0) {
				return info.firstTempoBpm;
			}
		}
		return -1;
	}

	public boolean hasAnyLyrics() {
		for (TrackInfo info : tracks) {
			if (info.hasLyrics) {
				return true;
			}
		}
		return false;
	}

	public double overallEmptyRatio() {
		if (totalMeasures == 0) {
			return 0;
		}
		int empty = 0;
		for (TrackInfo info : tracks) {
			empty += info.emptyMeasures;
		}
		return (double) empty / totalMeasures;
	}

	public static long quarterTime() {
		return TGDuration.QUARTER_TIME;
	}
}