package app.tuxguitar.mcp;

import app.tuxguitar.io.musicxml.MusicXMLWriter;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.song.models.TGTrack;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Exports one track's measures as MusicXML by running the regular
 * MusicXMLWriter over the whole song and then filtering the resulting DOM:
 * only the requested part survives, limited to the [from, to] measure range
 * (original measure numbers preserved so replace_measures_from_musicxml can
 * map them back). A <divisions> element is guaranteed on the first remaining
 * measure because the writer only emits it on measure 1.
 */
public class MusicXmlExport {

	public static String exportPart(TGSong song, TGTrack track, int fromMeasure, int toMeasure) throws Exception {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		new MusicXMLWriter(buffer).writeSong(song);
		Document document = MusicXmlImporter.safeParse(buffer.toByteArray());
		Element root = document.getDocumentElement();

		long divisions = findDivisions(document);
		String partId = "P" + track.getNumber();

		List<Node> partsToRemove = new ArrayList<Node>();
		NodeList parts = root.getChildNodes();
		Element keptPart = null;
		for(int i = 0 ; i < parts.getLength() ; i ++ ){
			Node node = parts.item(i);
			if(node instanceof Element && "part".equals(node.getNodeName())){
				Element part = (Element)node;
				if(partId.equals(part.getAttribute("id"))){
					keptPart = part;
				}else{
					partsToRemove.add(node);
				}
			}
		}
		if(keptPart == null){
			throw new IllegalArgumentException("no part '" + partId + "' in the exported document; check the track number");
		}
		for(Node node : partsToRemove){
			root.removeChild(node);
		}

		List<Node> measuresToRemove = new ArrayList<Node>();
		NodeList measures = keptPart.getChildNodes();
		int keptCount = 0;
		Element firstKept = null;
		for(int i = 0 ; i < measures.getLength() ; i ++ ){
			Node node = measures.item(i);
			if(node instanceof Element && "measure".equals(node.getNodeName())){
				int number = Integer.parseInt(((Element)node).getAttribute("number"));
				if(number >= fromMeasure && number <= toMeasure){
					keptCount ++;
					if(firstKept == null){
						firstKept = (Element)node;
					}
				}else{
					measuresToRemove.add(node);
				}
			}
		}
		if(keptCount == 0){
			throw new IllegalArgumentException("track " + track.getNumber() + " has no measures in range " + fromMeasure + ".." + toMeasure);
		}
		for(Node node : measuresToRemove){
			keptPart.removeChild(node);
		}
		ensureDivisions(firstKept, divisions);

		// drop part-list entries whose part no longer exists
		NodeList rootChildren = root.getChildNodes();
		List<Node> partLists = new ArrayList<Node>();
		for(int i = 0 ; i < rootChildren.getLength() ; i ++ ){
			Node node = rootChildren.item(i);
			if(node instanceof Element && "part-list".equals(node.getNodeName())){
				partLists.add(node);
			}
		}
		for(Node partList : partLists){
			List<Node> scoreParts = new ArrayList<Node>();
			NodeList scorePartNodes = partList.getChildNodes();
			for(int i = 0 ; i < scorePartNodes.getLength() ; i ++ ){
				Node node = scorePartNodes.item(i);
				if(node instanceof Element && "score-part".equals(node.getNodeName())){
					scoreParts.add(node);
				}
			}
			for(Node scorePart : scoreParts){
				if(!partId.equals(((Element)scorePart).getAttribute("id"))){
					partList.removeChild(scorePart);
				}
			}
		}

		Transformer transformer = TransformerFactory.newInstance().newTransformer();
		transformer.setOutputProperty(javax.xml.transform.OutputKeys.INDENT, "yes");
		StreamResult result = new StreamResult(new java.io.StringWriter());
		transformer.transform(new DOMSource(document), result);
		return ((java.io.StringWriter)result.getWriter()).toString();
	}

	private static long findDivisions(Document document) {
		NodeList nodes = document.getElementsByTagName("divisions");
		if(nodes.getLength() > 0){
			try{
				return Long.parseLong(nodes.item(0).getTextContent().trim());
			}catch(NumberFormatException nfe){
				// fall through to default
			}
		}
		return app.tuxguitar.song.models.TGDuration.QUARTER_TIME;
	}

	/** The writer emits <divisions> only inside measure 1's attributes; re-attach it when that measure was filtered out. */
	private static void ensureDivisions(Element measure, long divisions) {
		NodeList children = measure.getChildNodes();
		Element attributes = null;
		for(int i = 0 ; i < children.getLength() ; i ++ ){
			Node node = children.item(i);
			if(node instanceof Element){
				Element element = (Element)node;
				if("attributes".equals(element.getTagName())){
					attributes = element;
					break;
				}
			}
		}
		if(attributes != null){
			NodeList attributeChildren = attributes.getChildNodes();
			for(int i = 0 ; i < attributeChildren.getLength() ; i ++ ){
				Node node = attributeChildren.item(i);
				if(node instanceof Element && "divisions".equals(node.getNodeName())){
					return;
				}
			}
			insertFirst(attributes, measure, "divisions", String.valueOf(divisions));
			return;
		}
		attributes = measure.getOwnerDocument().createElement("attributes");
		measure.insertBefore(attributes, measure.getFirstChild());
		insertFirst(attributes, measure, "divisions", String.valueOf(divisions));
	}

	private static void insertFirst(Element parent, Element context, String tagName, String text) {
		Element element = context.getOwnerDocument().createElement(tagName);
		element.setTextContent(text);
		parent.insertBefore(element, parent.getFirstChild());
	}
}