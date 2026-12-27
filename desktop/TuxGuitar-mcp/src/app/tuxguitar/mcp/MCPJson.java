package app.tuxguitar.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal dependency-free JSON support for the MCP endpoint: a strict
 * recursive-descent parser (objects, arrays, strings with the full escape set
 * including unicode escapes, numbers as Long/Double, booleans, null) and a
 * writer for the same value graph. Deliberately small and total - every
 * malformed input raises McpJsonException instead of corrupting state or
 * hanging.
 */
public class MCPJson {

	public static class McpJsonException extends RuntimeException {
		private static final long serialVersionUID = 1L;
		public McpJsonException(String message){
			super(message);
		}
	}

	private static final int MAX_DEPTH = 64;

	public static Object parse(String text) {
		if(text == null){
			throw new McpJsonException("empty input");
		}
		Parser parser = new Parser(text);
		Object value = parser.parseValue(0);
		parser.skipWhitespace();
		if(parser.pos < parser.text.length()){
			throw parser.error("trailing content");
		}
		return value;
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> parseObject(String text) {
		Object value = parse(text);
		if(!(value instanceof Map)){
			throw new McpJsonException("expected a JSON object");
		}
		return (Map<String, Object>)value;
	}

	public static String stringify(Object value) {
		StringBuilder sb = new StringBuilder();
		write(value, sb, 0);
		return sb.toString();
	}

	// ---------------------------------------------------------------- writer

	private static void write(Object value, StringBuilder sb, int depth) {
		if(depth > MAX_DEPTH){
			throw new McpJsonException("nesting too deep");
		}
		if(value == null){
			sb.append("null");
		}else if(value instanceof String){
			writeString((String)value, sb);
		}else if(value instanceof Boolean){
			sb.append(value.toString());
		}else if(value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte){
			sb.append(value.toString());
		}else if(value instanceof Double || value instanceof Float){
			double d = ((Number)value).doubleValue();
			if(Double.isNaN(d) || Double.isInfinite(d)){
				sb.append("null"); // JSON has no NaN/Inf
			}else if(d == Math.floor(d) && Math.abs(d) < 9.0E15){
				sb.append((long)d); // keep integral doubles readable
			}else{
				sb.append(value.toString());
			}
		}else if(value instanceof Map){
			boolean first = true;
			sb.append('{');
			for(Map.Entry<?, ?> entry : ((Map<?, ?>)value).entrySet()){
				if(!first){
					sb.append(',');
				}
				first = false;
				writeString(String.valueOf(entry.getKey()), sb);
				sb.append(':');
				write(entry.getValue(), sb, depth + 1);
			}
			sb.append('}');
		}else if(value instanceof List){
			boolean first = true;
			sb.append('[');
			for(Object item : (List<?>)value){
				if(!first){
					sb.append(',');
				}
				first = false;
				write(item, sb, depth + 1);
			}
			sb.append(']');
		}else{
			writeString(String.valueOf(value), sb);
		}
	}

	private static void writeString(String s, StringBuilder sb) {
		sb.append('"');
		for(int i = 0 ; i < s.length() ; i ++ ){
			char c = s.charAt(i);
			switch(c){
				case '"': sb.append("\\\""); break;
				case '\\': sb.append("\\\\"); break;
				case '\n': sb.append("\\n"); break;
				case '\r': sb.append("\\r"); break;
				case '\t': sb.append("\\t"); break;
				case '\b': sb.append("\\b"); break;
				case '\f': sb.append("\\f"); break;
				default:
					if(c < 0x20){
						sb.append(String.format("\\u%04x", (int)c));
					}else{
						sb.append(c);
					}
			}
		}
		sb.append('"');
	}

	// ---------------------------------------------------------------- parser

	private static class Parser {
		final String text;
		int pos;

		Parser(String text){
			this.text = text;
		}

		McpJsonException error(String message) {
			return new McpJsonException(message + " at offset " + pos);
		}

		void skipWhitespace() {
			while(pos < text.length()){
				char c = text.charAt(pos);
				if(c == ' ' || c == '\t' || c == '\n' || c == '\r'){
					pos ++;
				}else{
					break;
				}
			}
		}

		Object parseValue(int depth) {
			if(depth > MAX_DEPTH){
				throw error("nesting too deep");
			}
			skipWhitespace();
			if(pos >= text.length()){
				throw error("unexpected end of input");
			}
			char c = text.charAt(pos);
			switch(c){
				case '{': return parseObjectBody(depth);
				case '[': return parseArrayBody(depth);
				case '"': return parseString();
				case 't': expect("true"); return Boolean.TRUE;
				case 'f': expect("false"); return Boolean.FALSE;
				case 'n': expect("null"); return null;
				default:
					if(c == '-' || (c >= '0' && c <= '9')){
						return parseNumber();
					}
					throw error("unexpected character '" + c + "'");
			}
		}

		void expect(String literal) {
			if(!text.startsWith(literal, pos)){
				throw error("expected '" + literal + "'");
			}
			pos += literal.length();
		}

		Map<String, Object> parseObjectBody(int depth) {
			pos ++; // '{'
			Map<String, Object> map = new LinkedHashMap<String, Object>();
			skipWhitespace();
			if(pos < text.length() && text.charAt(pos) == '}'){
				pos ++;
				return map;
			}
			while(true){
				skipWhitespace();
				if(pos >= text.length() || text.charAt(pos) != '"'){
					throw error("expected object key");
				}
				String key = parseString();
				skipWhitespace();
				if(pos >= text.length() || text.charAt(pos) != ':'){
					throw error("expected ':' after key '" + key + "'");
				}
				pos ++;
				map.put(key, parseValue(depth + 1));
				skipWhitespace();
				if(pos >= text.length()){
					throw error("unterminated object");
				}
				char c = text.charAt(pos);
				if(c == ','){
					pos ++;
					continue;
				}
				if(c == '}'){
					pos ++;
					return map;
				}
				throw error("expected ',' or '}' in object");
			}
		}

		List<Object> parseArrayBody(int depth) {
			pos ++; // '['
			List<Object> list = new ArrayList<Object>();
			skipWhitespace();
			if(pos < text.length() && text.charAt(pos) == ']'){
				pos ++;
				return list;
			}
			while(true){
				list.add(parseValue(depth + 1));
				skipWhitespace();
				if(pos >= text.length()){
					throw error("unterminated array");
				}
				char c = text.charAt(pos);
				if(c == ','){
					pos ++;
					continue;
				}
				if(c == ']'){
					pos ++;
					return list;
				}
				throw error("expected ',' or ']' in array");
			}
		}

		String parseString() {
			pos ++; // opening quote
			StringBuilder sb = new StringBuilder();
			while(true){
				if(pos >= text.length()){
					throw error("unterminated string");
				}
				char c = text.charAt(pos ++);
				if(c == '"'){
					return sb.toString();
				}
				if(c != '\\'){
					sb.append(c);
					continue;
				}
				if(pos >= text.length()){
					throw error("unterminated escape");
				}
				char e = text.charAt(pos ++);
				switch(e){
					case '"': sb.append('"'); break;
					case '\\': sb.append('\\'); break;
					case '/': sb.append('/'); break;
					case 'b': sb.append('\b'); break;
					case 'f': sb.append('\f'); break;
					case 'n': sb.append('\n'); break;
					case 'r': sb.append('\r'); break;
					case 't': sb.append('\t'); break;
					case 'u':
						if(pos + 4 > text.length()){
							throw error("truncated \\u escape");
						}
						String hex = text.substring(pos, pos + 4);
						try{
							sb.append((char)Integer.parseInt(hex, 16));
						}catch(NumberFormatException nfe){
							throw error("invalid \\u escape '" + hex + "'");
						}
						pos += 4;
						break;
					default:
						throw error("invalid escape '\\" + e + "'");
				}
			}
		}

		Object parseNumber() {
			int start = pos;
			if(pos < text.length() && text.charAt(pos) == '-'){
				pos ++;
			}
			boolean fractional = false;
			while(pos < text.length()){
				char c = text.charAt(pos);
				if(c >= '0' && c <= '9'){
					pos ++;
				}else if(c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-'){
					fractional |= (c == '.' || c == 'e' || c == 'E');
					pos ++;
				}else{
					break;
				}
			}
			String token = text.substring(start, pos);
			try{
				if(fractional){
					return Double.valueOf(Double.parseDouble(token));
				}
				return Long.valueOf(Long.parseLong(token));
			}catch(NumberFormatException nfe){
				throw error("invalid number '" + token + "'");
			}
		}
	}
}