package app.tuxguitar.mcp;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Partial MusicXML reader scoped to the score-partwise subset that
 * MusicXMLWriter serializes: note/rest events with durations (type + dots +
 * optional time-modification), voices, chords, ties (start/stop flags),
 * technical fret/string notation, velocity via the note dynamics attribute,
 * and absolute pitch as a fallback source for string+fret.
 *
 * The two-staff duplication our writer emits (score pass, then backup, then
 * tablature pass) is merged per (tick, voice): when a group contains staff 2
 * entries those win outright because they carry explicit fret/string data.
 * Single-staff foreign files work through the pitch fallback instead.
 *
 * Note effects that ARE imported (the set our writer emits): articulations
 * staccato/accent/strong-accent, hammer-on, tap, harmonics (natural/artificial)
 * and bend point values - per-point bend timing is not carried by MusicXML, so
 * positions get spread evenly over the note. Lyrics are collected per beat
 * (first verse only, text + syllabic) for the replace action's realignment.
 *
 * Deliberately NOT imported: tempo/metronome, markers, barlines/repeats,
 * key/time/clef attributes, pick strokes, graces, trills and tremolo effects.
 * Replacing measures therefore keeps whatever header state the track already had.
 *
 * Pure DOM-to-data parsing: no song-model dependencies, so parse failures
 * surface before any mutation is attempted.
 */
public class MusicXmlImporter {

	public static class ParsedSlot {
		public Integer string;
		public Integer fret;
		public Integer semitones;
		public Double dynamicsPercent;
		public boolean tieStart;
		public boolean tieStop;
		public boolean staccato;
		public boolean accent;
		public boolean strongAccent;
		public boolean hammer;
		public boolean tapping;
		// null, "natural" or "artificial"
		public String harmonic;
		// ordered <bend-alter> values in half-semitones; null when the note carries no <bend>
		public List<Double> bendAlters;
		public boolean bendPreBend;
	}

	public static class ParsedVoice {
		public long durationTicks;
		public String typeName;
		public int dots;
		public Integer actualNotes;
		public Integer normalNotes;
		public boolean rest;
		public final List<ParsedSlot> slots = new ArrayList<ParsedSlot>();
	}

	public static class ParsedBeat {
		public long startTicks;
		public final Map<Integer, ParsedVoice> voices = new LinkedHashMap<Integer, ParsedVoice>();
		// beat-level lyric of the first note carrying one; the writer attaches lyrics to
		// the staff-1 voice-0 pass only, so the tab pass that wins note merging drops them
		public String lyricText;
		public String lyricSyllabic;
	}

	public static class ParsedMeasure {
		public int number;
		// document-wide <divisions> value; 0 when the document declares none
		public long divisions;
		public final List<ParsedBeat> beats = new ArrayList<ParsedBeat>();
	}

	private static final Map<String, Integer> STEP_OFFSETS = new LinkedHashMap<String, Integer>();
	static {
		STEP_OFFSETS.put("C", 0);
		STEP_OFFSETS.put("D", 2);
		STEP_OFFSETS.put("E", 4);
		STEP_OFFSETS.put("F", 5);
		STEP_OFFSETS.put("G", 7);
		STEP_OFFSETS.put("A", 9);
		STEP_OFFSETS.put("B", 11);
	}

	/** Parses a whole document; expects exactly one part, any number of measures. */
	public static List<ParsedMeasure> parse(String xml) throws Exception {
		Document document = safeParse(xml.getBytes("UTF-8"));
		Element root = document.getDocumentElement();
		if(!"score-partwise".equals(root.getTagName())){
			throw new IllegalArgumentException("expected a score-partwise root element, found '" + root.getTagName() + "'");
		}
		List<Element> parts = childElements(root, "part");
		if(parts.isEmpty()){
			throw new IllegalArgumentException("document contains no <part> elements");
		}
		if(parts.size() > 1){
			StringBuilder ids = new StringBuilder();
			for(Element part : parts){
				if(ids.length() > 0){
					ids.append(", ");
				}
				ids.append('\'').append(part.getAttribute("id")).append('\'');
			}
			throw new IllegalArgumentException("document contains " + parts.size() + " parts (" + ids + "); supply exactly one part");
		}
		long divisions = 0;
		NodeList divisionNodes = root.getElementsByTagName("divisions");
		if(divisionNodes.getLength() > 0){
			try{
				divisions = Long.parseLong(divisionNodes.item(0).getTextContent().trim());
			}catch(NumberFormatException nfe){
				divisions = 0;
			}
		}
		Element part = parts.get(0);
		List<ParsedMeasure> result = new ArrayList<ParsedMeasure>();
		for(Element measureEl : childElements(part, "measure")){
			ParsedMeasure parsedMeasure = parseMeasure(measureEl);
			parsedMeasure.divisions = divisions;
			result.add(parsedMeasure);
		}
		if(result.isEmpty()){
			throw new IllegalArgumentException("part '" + part.getAttribute("id") + "' contains no <measure> elements");
		}
		return result;
	}

	private static ParsedMeasure parseMeasure(Element measureEl) {
		String numberText = measureEl.getAttribute("number");
		ParsedMeasure measure = new ParsedMeasure();
		try{
			measure.number = Integer.parseInt(numberText.trim());
		}catch(NumberFormatException nfe){
			throw new IllegalArgumentException("measure element without a valid 'number' attribute: " + numberText);
		}
		// raw notes in document order, grouped by (start tick, voice), staves merged afterwards
		Map<Long, Map<Integer, List<MergeCandidate>>> groups = new LinkedHashMap<Long, Map<Integer, List<MergeCandidate>>>();
		long cursor = 0;
		for(Element child : directChildren(measureEl)){
			String name = child.getTagName();
			if("note".equals(name)){
				MergeCandidate candidate = parseNote(child);
				if(candidate.chord){
					Map<Integer, List<MergeCandidate>> voiceGroup = groups.get(cursor);
					if(voiceGroup == null || voiceGroup.get(candidate.voiceIndex) == null || voiceGroup.get(candidate.voiceIndex).isEmpty()){
						throw new IllegalArgumentException("measure " + measure.number + ": <chord> note at tick " + cursor + " has no preceding note in voice " + (candidate.voiceIndex + 1));
					}
					groups.get(cursor).get(candidate.voiceIndex).add(candidate);
					continue;
				}
				Map<Integer, List<MergeCandidate>> voiceGroup = groups.get(cursor);
				if(voiceGroup == null){
					voiceGroup = new LinkedHashMap<Integer, List<MergeCandidate>>();
					groups.put(cursor, voiceGroup);
				}
				List<MergeCandidate> list = voiceGroup.get(candidate.voiceIndex);
				if(list == null){
					list = new ArrayList<MergeCandidate>();
					voiceGroup.put(candidate.voiceIndex, list);
				}
				list.add(candidate);
				cursor += candidate.durationTicks;
			}else if("backup".equals(name)){
				cursor -= durationOf(child);
			}else if("forward".equals(name)){
				cursor += durationOf(child);
			}
			if(cursor < 0){
				throw new IllegalArgumentException("measure " + measure.number + ": backup moved the position before the measure start");
			}
		}
		for(Map.Entry<Long, Map<Integer, List<MergeCandidate>>> tickEntry : groups.entrySet()){
			ParsedBeat beat = new ParsedBeat();
			beat.startTicks = tickEntry.getKey().longValue();
			for(Map.Entry<Integer, List<MergeCandidate>> voiceEntry : tickEntry.getValue().entrySet()){
				List<MergeCandidate> candidates = pickStaffCandidates(voiceEntry.getValue());
				ParsedVoice voice = new ParsedVoice();
				for(MergeCandidate candidate : candidates){
					voice.durationTicks = candidate.durationTicks;
					voice.typeName = candidate.typeName;
					voice.dots = candidate.dots;
					voice.actualNotes = candidate.actualNotes;
					voice.normalNotes = candidate.normalNotes;
					if(candidate.rest){
						voice.rest = true;
						continue;
					}
					ParsedSlot slot = new ParsedSlot();
					slot.string = candidate.string;
					slot.fret = candidate.fret;
					slot.semitones = candidate.semitones;
					slot.dynamicsPercent = candidate.dynamicsPercent;
					slot.tieStart = candidate.tieStart;
					slot.tieStop = candidate.tieStop;
					slot.staccato = candidate.staccato;
					slot.accent = candidate.accent;
					slot.strongAccent = candidate.strongAccent;
					slot.hammer = candidate.hammer;
					slot.tapping = candidate.tapping;
					slot.harmonic = candidate.harmonic;
					slot.bendAlters = candidate.bendAlters;
					slot.bendPreBend = candidate.bendPreBend;
					voice.slots.add(slot);
				}
				if(voice.slots.isEmpty() && !voice.rest && voice.durationTicks <= 0){
					throw new IllegalArgumentException("measure " + measure.number + ": voice " + (voiceEntry.getKey() + 1) + " at tick " + beat.startTicks + " has neither notes nor a duration");
				}
				beat.voices.put(voiceEntry.getKey(), voice);
			}
			// beat-level lyric: first candidate carrying one - the writer attaches lyrics to
			// the staff-1 voice-0 first note only, and the tab pass wins note merging
			for(List<MergeCandidate> candidates : tickEntry.getValue().values()){
				boolean found = false;
				for(MergeCandidate candidate : candidates){
					if(candidate.lyricText != null){
						beat.lyricText = candidate.lyricText;
						beat.lyricSyllabic = candidate.lyricSyllabic;
						found = true;
						break;
					}
				}
				if(found){
					break;
				}
			}
			measure.beats.add(beat);
		}
		return measure;
	}

	/** Our writer duplicates every event on staff 1 and staff 2; staff 2 wins because it carries fret/string. */
	private static List<MergeCandidate> pickStaffCandidates(List<MergeCandidate> candidates) {
		List<MergeCandidate> tab = new ArrayList<MergeCandidate>();
		List<MergeCandidate> others = new ArrayList<MergeCandidate>();
		for(MergeCandidate candidate : candidates){
			if(candidate.staff == 2){
				tab.add(candidate);
			}else{
				others.add(candidate);
			}
		}
		return tab.isEmpty() ? others : tab;
	}

	private static MergeCandidate parseNote(Element noteEl) {
		MergeCandidate candidate = new MergeCandidate();
		candidate.staff = intAttributeValue(noteEl, "staff", 1);
		NodeList children = noteEl.getChildNodes();
		for(int i = 0 ; i < children.getLength() ; i ++ ){
			Node node = children.item(i);
			if(!(node instanceof Element)){
				continue;
			}
			Element child = (Element)node;
			String name = child.getTagName();
			if("rest".equals(name)){
				candidate.rest = true;
			}else if("chord".equals(name)){
				candidate.chord = true;
			}else if("duration".equals(name)){
				candidate.durationTicks = parseLong(child.getTextContent(), "duration");
			}else if("voice".equals(name)){
				int voice = (int)parseLong(child.getTextContent(), "voice");
				if(voice < 1 || voice > 8){
					throw new IllegalArgumentException("voice " + voice + " out of supported range 1..8");
				}
				candidate.voiceIndex = voice - 1;
			}else if("type".equals(name)){
				candidate.typeName = child.getTextContent().trim();
			}else if("staff".equals(name)){
				// MusicXMLWriter emits <staff> as an ELEMENT, not an attribute
				candidate.staff = (int)parseLong(child.getTextContent(), "staff");
			}else if("dot".equals(name)){
				candidate.dots ++;
			}else if("tie".equals(name)){
				String type = child.getAttribute("type");
				if("start".equals(type)){
					candidate.tieStart = true;
				}else if("stop".equals(type)){
					candidate.tieStop = true;
				}
			}else if("pitch".equals(name)){
				parsePitch(child, candidate);
			}else if("technical".equals(name)){
				// standard MusicXML placement: <technical> as a direct child of <note>
				parseTechnical(child, candidate);
			}else if("lyric".equals(name)){
				parseLyric(child, candidate);
			}else if("articulations".equals(name)){
				parseArticulations(child, candidate);
			}else if("notations".equals(name)){
				// TuxGuitar's own writer nests technical notation one level down, under <notations>
				for(Element technical : childElements(child, "technical")){
					parseTechnical(technical, candidate);
				}
				for(Element articulations : childElements(child, "articulations")){
					parseArticulations(articulations, candidate);
				}
			}else if("time-modification".equals(name)){
				for(Element tm : childElements(child, "actual-notes")){
					candidate.actualNotes = (int)parseLong(tm.getTextContent(), "actual-notes");
				}
				for(Element tm : childElements(child, "normal-notes")){
					candidate.normalNotes = (int)parseLong(tm.getTextContent(), "normal-notes");
				}
			}
		}
		String dynamics = noteEl.getAttribute("dynamics");
		if(dynamics != null && dynamics.length() > 0){
			try{
				candidate.dynamicsPercent = Double.valueOf(dynamics.trim());
			}catch(NumberFormatException nfe){
				// unparsable dynamics attribute: keep default velocity
			}
		}
		if(!candidate.rest && candidate.durationTicks <= 0 && candidate.typeName == null){
			throw new IllegalArgumentException("note without <duration> or <type> cannot be placed");
		}
		return candidate;
	}

	private static void parsePitch(Element pitchEl, MergeCandidate candidate) {
		Integer offset = null;
		Integer alter = null;
		Integer octave = null;
		for(Element child : directChildren(pitchEl)){
			String name = child.getTagName();
			if("step".equals(name)){
				offset = STEP_OFFSETS.get(child.getTextContent().trim().toUpperCase());
				if(offset == null){
					throw new IllegalArgumentException("unknown pitch step '" + child.getTextContent().trim() + "'");
				}
			}else if("alter".equals(name)){
				alter = (int)parseLong(child.getTextContent(), "alter");
			}else if("octave".equals(name)){
				octave = (int)parseLong(child.getTextContent(), "octave");
			}
		}
		if(offset != null && octave != null){
			candidate.semitones = (octave + 1) * 12 + offset + (alter != null ? alter : 0);
		}
	}

	private static void parseTechnical(Element technicalEl, MergeCandidate candidate) {
		for(Element child : directChildren(technicalEl)){
			String name = child.getTagName();
			if("string".equals(name)){
				candidate.string = (int)parseLong(child.getTextContent(), "technical string");
			}else if("fret".equals(name)){
				candidate.fret = (int)parseLong(child.getTextContent(), "technical fret");
			}else if("hammer-on".equals(name)){
				// both type="start" and type="stop" mark the hammered note in TuxGuitar's per-note flag model
				candidate.hammer = true;
			}else if("tap".equals(name)){
				candidate.tapping = true;
			}else if("harmonic".equals(name)){
				candidate.harmonic = "natural";
				for(Element h : directChildren(child)){
					if("artificial".equals(h.getTagName())){
						candidate.harmonic = "artificial";
					}
				}
			}else if("bend".equals(name)){
				parseBend(child, candidate);
			}
		}
	}

	private static void parseArticulations(Element articulationsEl, MergeCandidate candidate) {
		for(Element child : directChildren(articulationsEl)){
			String name = child.getTagName();
			if("staccato".equals(name)){
				candidate.staccato = true;
			}else if("accent".equals(name)){
				candidate.accent = true;
			}else if("strong-accent".equals(name)){
				candidate.strongAccent = true;
			}
		}
	}

	/** First <lyric> element with non-empty text wins; further verses are ignored (TGLyric holds one line). */
	private static void parseLyric(Element lyricEl, MergeCandidate candidate) {
		if(candidate.lyricText != null){
			return;
		}
		String text = null;
		String syllabic = null;
		for(Element child : directChildren(lyricEl)){
			if("text".equals(child.getTagName())){
				text = child.getTextContent();
			}else if("syllabic".equals(child.getTagName())){
				syllabic = child.getTextContent().trim();
			}
		}
		if(text != null && text.trim().length() > 0){
			candidate.lyricText = text;
			candidate.lyricSyllabic = syllabic;
		}
	}

	private static void parseBend(Element bendEl, MergeCandidate candidate) {
		boolean first = candidate.bendAlters == null || candidate.bendAlters.isEmpty();
		for(Element child : directChildren(bendEl)){
			String name = child.getTagName();
			if("bend-alter".equals(name)){
				double alter;
				try{
					alter = Double.parseDouble(child.getTextContent().trim());
				}catch(NumberFormatException nfe){
					throw new IllegalArgumentException("non-numeric <bend-alter> value: '" + child.getTextContent() + "'");
				}
				if(Double.isNaN(alter) || Double.isInfinite(alter)){
					throw new IllegalArgumentException("<bend-alter> is not a finite number: '" + child.getTextContent() + "'");
				}
				if(candidate.bendAlters == null){
					candidate.bendAlters = new ArrayList<Double>();
				}
				candidate.bendAlters.add(Double.valueOf(alter));
			}else if("pre-bend".equals(name) && first){
				candidate.bendPreBend = true;
			}
		}
	}

	private static long durationOf(Element parent) {
		for(Element child : directChildren(parent)){
			if("duration".equals(child.getTagName())){
				return parseLong(child.getTextContent(), "duration");
			}
		}
		throw new IllegalArgumentException("<" + parent.getTagName() + "> without a <duration> child");
	}

	private static class MergeCandidate {
		int staff = 1;
		int voiceIndex = 0;
		boolean rest;
		boolean chord;
		long durationTicks;
		String typeName;
		int dots;
		Integer actualNotes;
		Integer normalNotes;
		Integer string;
		Integer fret;
		Integer semitones;
		Double dynamicsPercent;
		boolean tieStart;
		boolean tieStop;
		boolean staccato;
		boolean accent;
		boolean strongAccent;
		boolean hammer;
		boolean tapping;
		String harmonic;
		List<Double> bendAlters;
		boolean bendPreBend;
		String lyricText;
		String lyricSyllabic;
	}

	// ---------------------------------------------------------------- dom helpers

	static Document safeParse(byte[] bytes) throws Exception {
		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setValidating(false);
		factory.setNamespaceAware(false);
		// caps entity expansion (billion-laughs style internal blowups) without banning the
		// DOCTYPE our own writer emits - disallow-doctype-decl would reject every export
		try{
			factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
		}catch(Exception ignored){
			// feature unsupported by this parser: the entity resolver below still blocks fetches
		}
		// exported documents reference the external MusicXML DTD; never fetch it
		disable(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd");
		disable(factory, "http://xml.org/sax/features/external-general-entities");
		disable(factory, "http://xml.org/sax/features/external-parameter-entities");
		DocumentBuilder builder = factory.newDocumentBuilder();
		builder.setEntityResolver(new org.xml.sax.EntityResolver(){
			public org.xml.sax.InputSource resolveEntity(String publicId, String systemId){
				return new org.xml.sax.InputSource(new ByteArrayInputStream(new byte[0]));
			}
		});
		return builder.parse(new ByteArrayInputStream(bytes));
	}

	private static void disable(DocumentBuilderFactory factory, String feature) {
		try{
			factory.setFeature(feature, false);
		}catch(Exception ignored){
			// feature unsupported by this parser: the entity resolver above still blocks fetches
		}
	}

	private static List<Element> childElements(Node parent, String name) {
		List<Element> result = new ArrayList<Element>();
		NodeList children = parent.getChildNodes();
		for(int i = 0 ; i < children.getLength() ; i ++ ){
			Node node = children.item(i);
			if(node instanceof Element && name.equals(((Element)node).getTagName())){
				result.add((Element)node);
			}
		}
		return result;
	}

	private static List<Element> directChildren(Node parent) {
		List<Element> result = new ArrayList<Element>();
		NodeList children = parent.getChildNodes();
		for(int i = 0 ; i < children.getLength() ; i ++ ){
			Node node = children.item(i);
			if(node instanceof Element){
				result.add((Element)node);
			}
		}
		return result;
	}

	private static int intAttributeValue(Element element, String name, int fallback) {
		String value = element.getAttribute(name);
		if(value == null || value.trim().length() == 0){
			return fallback;
		}
		try{
			return Integer.parseInt(value.trim());
		}catch(NumberFormatException nfe){
			return fallback;
		}
	}

	private static long parseLong(String text, String what) {
		try{
			return Long.parseLong(text.trim());
		}catch(NumberFormatException nfe){
			throw new IllegalArgumentException("non-integer <" + what + "> value: '" + text + "'");
		}
	}
}