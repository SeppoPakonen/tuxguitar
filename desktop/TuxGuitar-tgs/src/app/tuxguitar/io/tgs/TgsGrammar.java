package app.tuxguitar.io.tgs;

import java.util.ArrayList;
import java.util.List;

/**
 * Line-level grammar helpers for the TGS plain-text song format.
 * See docs/TGS-GRAMMAR-v1.md for the normative spec.
 */
public class TgsGrammar {

	public static final String MAGIC = "!tgs";
	public static final int FORMAT_VERSION = 1;

	/** Builds one CSV-style row; quotes cells only when required. */
	public static String row(Object... cells){
		StringBuilder sb = new StringBuilder();
		for(int i = 0 ; i < cells.length ; i ++ ){
			if( i > 0 ) sb.append(",");
			sb.append(quote(String.valueOf(cells[i])));
		}
		return sb.toString();
	}

	private static String quote(String value){
		boolean needed = false;
		for(int i = 0 ; i < value.length() && !needed ; i ++ ){
			char c = value.charAt(i);
			if(c == ',' || c == '"' || c == '\n' || c == ' ' && (i == 0 || i == value.length() - 1)){
				needed = true;
			}
		}
		if(value.startsWith(" ") || value.endsWith(" ")){
			needed = true;
		}
		if(!needed){
			return value;
		}
		return "\"" + value.replace("\"", "\"\"").replace("\n", "\\n") + "\"";
	}

	/** Splits one logical line into its cells, honoring doubled-quote escaping. */
	public static List<String> split(String line){
		List<String> cells = new ArrayList<String>();
		StringBuilder current = new StringBuilder();
		boolean quoted = false;
		for(int i = 0 ; i < line.length() ; i ++ ){
			char c = line.charAt(i);
			if(quoted){
				if(c == '"'){
					if(i + 1 < line.length() && line.charAt(i + 1) == '"'){
						current.append('"');
						i ++;
					}else{
						quoted = false;
					}
				}else{
					current.append(c);
				}
			}else{
				if(c == '"'){
					quoted = true;
				}else if(c == ','){
					cells.add(current.toString());
					current.setLength(0);
				}else{
					current.append(c);
				}
			}
		}
		cells.add(current.toString());
		return cells;
	}

	/** Parses "key[qual]: rest" style headers; returns null when malformed. */
	public static String[] parseHeader(String line){
		int colon = line.indexOf(':');
		if(colon < 0){
			return null;
		}
		String head = line.substring(0, colon);
		String value = line.substring(colon + 1);
		return new String[]{ head.trim(), value };
	}

	public static int parseInt(String value, int defaultValue){
		try{
			return Integer.parseInt(value.trim());
		}catch(Exception e){
			return defaultValue;
		}
	}
}