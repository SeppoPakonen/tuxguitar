package app.tuxguitar.autoqc;

import java.util.List;
import java.util.Map;

/**
 * Minimal JSON writer for AutoQC reports - same hand-rolled philosophy as the
 * MCP module's MCPJson, keeping this module dependency-free apart from Lua.
 */
public final class TGAutoQCJson {

	private final StringBuilder sb = new StringBuilder();

	public static String write(Object value) {
		TGAutoQCJson writer = new TGAutoQCJson();
		writer.writeValue(value);
		return writer.sb.toString();
	}

	private void writeValue(Object value) {
		if (value == null) {
			sb.append("null");
		} else if (value instanceof String) {
			writeString((String) value);
		} else if (value instanceof Boolean) {
			sb.append(value.toString());
		} else if (value instanceof Number) {
			sb.append(number(((Number) value).doubleValue()));
		} else if (value instanceof Map) {
			writeMap((Map<?, ?>) value);
		} else if (value instanceof List) {
			writeList((List<?>) value);
		} else if (value instanceof double[] ) {
			writeDoubleArray((double[]) value);
		} else {
			writeString(value.toString());
		}
	}

	private void writeMap(Map<?, ?> map) {
		sb.append('{');
		boolean first = true;
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			if (!first) {
				sb.append(',');
			}
			first = false;
			writeString(String.valueOf(entry.getKey()));
			sb.append(':');
			writeValue(entry.getValue());
		}
		sb.append('}');
	}

	private void writeList(List<?> list) {
		sb.append('[');
		for (int i = 0; i < list.size(); i++) {
			if (i > 0) {
				sb.append(',');
			}
			writeValue(list.get(i));
		}
		sb.append(']');
	}

	private void writeDoubleArray(double[] array) {
		sb.append('[');
		for (int i = 0; i < array.length; i++) {
			if (i > 0) {
				sb.append(',');
			}
			sb.append(number(array[i]));
		}
		sb.append(']');
	}

	private static String number(double value) {
		if (Double.isNaN(value) || Double.isInfinite(value)) {
			return "null"; // JSON has no NaN; consumers treat null as "not measurable"
		}
		if (value == Math.floor(value) && Math.abs(value) < 1e15) {
			return String.valueOf((long) value);
		}
		return String.format(java.util.Locale.US, "%.3f", value);
	}

	private void writeString(String value) {
		sb.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"':
					sb.append("\\\"");
					break;
				case '\\':
					sb.append("\\\\");
					break;
				case '\n':
					sb.append("\\n");
					break;
				case '\r':
					sb.append("\\r");
					break;
				case '\t':
					sb.append("\\t");
					break;
				default:
					if (c < 0x20) {
						sb.append(String.format(java.util.Locale.US, "\\u%04x", Integer.valueOf(c)));
					} else {
						sb.append(c);
					}
			}
		}
		sb.append('"');
	}
}