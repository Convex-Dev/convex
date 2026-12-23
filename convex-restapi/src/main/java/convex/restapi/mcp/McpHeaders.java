package convex.restapi.mcp;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.MapEntry;
import convex.core.data.StringShort;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.lang.RT;
import io.javalin.http.Context;

/**
 * Checks the HTTP headers that mirror a 2026-07-28 request's body.
 *
 * <p>An intermediary may route or authorise on the headers alone, so a header that differs
 * from the body is refused, never ignored.</p>
 *
 * @see <a href="https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http#request-metadata">Request metadata</a>
 */
class McpHeaders {

	static final String PROTOCOL_VERSION = "MCP-Protocol-Version";
	static final String METHOD = "Mcp-Method";
	static final String NAME = "Mcp-Name";
	static final String PARAM_PREFIX = "Mcp-Param-";

	private static final String BASE64_PREFIX = "=?base64?";
	private static final String BASE64_SUFFIX = "?=";

	/** Longest header taken as a number, which bounds the cost of comparing it */
	private static final int MAX_NUMBER_LENGTH = 64;

	private static final StringShort PROPERTIES = Strings.intern("properties");
	private static final StringShort X_MCP_HEADER = Strings.intern("x-mcp-header");

	private McpHeaders() {}

	/** Checks a header that must be present and equal the body's value; returns a problem, or null. */
	static String checkPlain(Context ctx, String header, String expected) {
		List<String> values = values(ctx, header);
		if (values.isEmpty()) return "missing " + header;
		if (values.size() > 1) return "repeated " + header;
		return values.get(0).trim().equals(expected) ? null : header + " does not match the request body";
	}

	/** Checks a header that must mirror a body value and may be Base64; returns a problem, or null. */
	static String checkValue(Context ctx, String header, ACell expected) {
		List<String> values = values(ctx, header);
		if (expected == null) {
			return values.isEmpty() ? null : header + " has no value in the request body";
		}
		if (values.isEmpty()) return "missing " + header;
		if (values.size() > 1) return "repeated " + header;
		byte[] bytes = decode(values.get(0).trim());
		if (bytes == null) return "malformed " + header;
		return matches(bytes, expected) ? null : header + " does not match the request body";
	}

	/**
	 * Checks the {@code Mcp-Param-*} headers for each argument that the tool's input schema
	 * marks with {@code x-mcp-header}; returns a problem, or null.
	 */
	static String checkToolParams(Context ctx, AMap<?, ?> schema, ACell arguments) {
		if (!(schema.get(PROPERTIES) instanceof AMap<?, ?> properties)) return null;
		AMap<?, ?> values = (arguments instanceof AMap<?, ?> map) ? map : null;
		long n = properties.count();
		for (long i = 0; i < n; i++) {
			MapEntry<?, ?> property = properties.entryAt(i);
			if (!(property.getValue() instanceof AMap<?, ?> definition)) continue;
			ACell value = (values == null) ? null : values.get(property.getKey());
			AString header = RT.ensureString(definition.get(X_MCP_HEADER));
			String problem = (header != null)
				? checkValue(ctx, PARAM_PREFIX + header, value)
				: checkToolParams(ctx, definition, value);
			if (problem != null) return problem;
		}
		return null;
	}

	private static List<String> values(Context ctx, String header) {
		return Collections.list(ctx.req().getHeaders(header));
	}

	/** Decodes a header value to bytes, or returns null if it is malformed. */
	private static byte[] decode(String value) {
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (((c < 0x20) && (c != '\t')) || (c > 0x7e)) return null;
		}
		if ((value.length() < BASE64_PREFIX.length() + BASE64_SUFFIX.length())
				|| !value.startsWith(BASE64_PREFIX) || !value.endsWith(BASE64_SUFFIX)) {
			return value.getBytes(StandardCharsets.US_ASCII);
		}
		String encoded = value.substring(BASE64_PREFIX.length(), value.length() - BASE64_SUFFIX.length());
		// The decoder accepts missing padding, which the specification does not
		if ((encoded.length() % 4) != 0) return null;
		try {
			return Base64.getDecoder().decode(encoded);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	private static boolean matches(byte[] header, ACell expected) {
		if (expected instanceof AString s) {
			return Arrays.equals(header, s.toString().getBytes(StandardCharsets.UTF_8));
		}
		String text = new String(header, StandardCharsets.UTF_8);
		if (expected instanceof CVMBool b) return text.equals(b.booleanValue() ? "true" : "false");
		if ((expected instanceof AInteger) || (expected instanceof CVMDouble)) {
			// Numerically, so that 42.0 and 42 are equal
			String number = expected.toString();
			if ((text.length() > MAX_NUMBER_LENGTH) || (number.length() > MAX_NUMBER_LENGTH)) return false;
			try {
				return new BigDecimal(text).compareTo(new BigDecimal(number)) == 0;
			} catch (NumberFormatException e) {
				return false;
			}
		}
		return false;
	}
}
