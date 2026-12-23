package convex.restapi.mcp;

import java.math.BigDecimal;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.MapEntry;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;

/**
 * Writes the YAML header of a {@code SKILL.md}.
 *
 * <p>A client parses the header and compares it with the JSON frontmatter it was given, so
 * each value must read back as itself in both YAML 1.1 and 1.2. Strings and keys are always
 * quoted, since a plain {@code no} or {@code 1e5} is not a string to every parser, and
 * nested values use flow style.</p>
 */
class SkillYaml {

	/** Most levels of nesting: far beyond any real header, and safe to recurse */
	private static final int MAX_DEPTH = 32;

	private SkillYaml() {}

	/**
	 * Writes a header with its {@code ---} lines, name and description first.
	 *
	 * @throws IllegalArgumentException if a value has no JSON equivalent
	 */
	static String header(AMap<AString, ACell> frontmatter) {
		StringBuilder sb = new StringBuilder("---\n");
		field(sb, McpProtocol.FIELD_NAME, frontmatter.get(McpProtocol.FIELD_NAME));
		field(sb, McpResource.FIELD_DESCRIPTION, frontmatter.get(McpResource.FIELD_DESCRIPTION));
		long n = frontmatter.count();
		for (long i = 0; i < n; i++) {
			MapEntry<AString, ACell> entry = frontmatter.entryAt(i);
			ACell key = entry.getKey();
			if (McpProtocol.FIELD_NAME.equals(key) || McpResource.FIELD_DESCRIPTION.equals(key)) continue;
			field(sb, key, entry.getValue());
		}
		return sb.append("---\n").toString();
	}

	private static void field(StringBuilder sb, ACell key, ACell value) {
		key(sb, key);
		value(sb, value, 0);
		sb.append('\n');
	}

	private static void key(StringBuilder sb, ACell key) {
		if (!(key instanceof AString name)) throw new IllegalArgumentException("Skill frontmatter keys must be strings: " + key);
		String text = name.toString();
		if (isPlainKey(text)) {
			sb.append(text);
		} else {
			quoted(sb, text);
		}
		sb.append(": ");
	}

	/** Whether a key reads as a string unquoted: YAML 1.1 takes y, n, yes, no, on, off, true, false and null as values. */
	private static boolean isPlainKey(String key) {
		if (key.length() < 4) return false;
		if (key.equalsIgnoreCase("true") || key.equalsIgnoreCase("false") || key.equalsIgnoreCase("null")) return false;
		for (int i = 0; i < key.length(); i++) {
			char c = key.charAt(i);
			boolean letter = ((c >= 'a') && (c <= 'z')) || ((c >= 'A') && (c <= 'Z'));
			if (!letter && ((i == 0) || (c != '-'))) return false;
		}
		return true;
	}

	private static void value(StringBuilder sb, ACell value, int depth) {
		if (depth > MAX_DEPTH) throw new IllegalArgumentException("Skill frontmatter is nested too deeply");
		if (value == null) {
			sb.append("null");
		} else if (value instanceof AString s) {
			quoted(sb, s.toString());
		} else if ((value instanceof CVMBool) || (value instanceof AInteger)) {
			sb.append(value);
		} else if ((value instanceof CVMDouble d) && Double.isFinite(d.doubleValue())) {
			// No exponent: YAML 1.1 reads 1.0E10 as a string
			String plain = new BigDecimal(Double.toString(d.doubleValue())).toPlainString();
			sb.append(plain);
			if (plain.indexOf('.') < 0) sb.append(".0");
		} else if (value instanceof AMap<?, ?> map) {
			sb.append('{');
			long n = map.count();
			for (long i = 0; i < n; i++) {
				if (i > 0) sb.append(", ");
				MapEntry<?, ?> entry = map.entryAt(i);
				key(sb, entry.getKey());
				value(sb, entry.getValue(), depth + 1);
			}
			sb.append('}');
		} else if (value instanceof AVector<?> vector) {
			sb.append('[');
			long n = vector.count();
			for (long i = 0; i < n; i++) {
				if (i > 0) sb.append(", ");
				value(sb, vector.get(i), depth + 1);
			}
			sb.append(']');
		} else {
			throw new IllegalArgumentException("Skill frontmatter value has no JSON equivalent: " + value);
		}
	}

	private static void quoted(StringBuilder sb, String text) {
		sb.append('"');
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				default -> {
					if (isPrintable(c)) {
						sb.append(c);
					} else {
						sb.append(String.format("\\u%04x", (int) c));
					}
				}
			}
		}
		sb.append('"');
	}

	/** Whether YAML allows a character unescaped, excluding its line breaks and the byte order mark. */
	private static boolean isPrintable(char c) {
		if (c < 0x20) return false;
		if ((c >= 0x7f) && (c <= 0x9f)) return false;
		return (c != 0x2028) && (c != 0x2029) && (c != 0xfeff) && (c < 0xfffe);
	}
}
