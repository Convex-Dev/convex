package convex.db.psql;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.regex.Pattern;

/** PostgreSQL's statement_timeout, in milliseconds. Zero means no limit. */
final class PgStatementTimeout extends PgSetting<Long> {
	private static final Pattern VALUE = Pattern.compile("\\s*(\\d+(?:\\.\\d+)?)\\s*(ms|s|min|h|d)?\\s*");

	/**
	 * @param startup Value in the client's startup message, or null if it sent none
	 * @param server The server's setting, which then applies
	 */
	PgStatementTimeout(String startup, long server) throws SQLException {
		super("statement_timeout");
		start(startup == null ? (Long) server : (Long) millis(startup));
	}

	@Override void apply(Long value) { /* Each statement reads the value as it begins */ }

	@Override Long read(Tokens input) throws SQLException {
		String token = input.next();
		return millis(token.startsWith("'") ? unquote(token) : token);
	}

	@Override String show() {
		long millis = current();
		if (millis == 0) return "0";
		for (String unit : new String[] {"d", "h", "min", "s"}) {
			if (millis % unitMillis(unit) == 0) return millis / unitMillis(unit) + unit;
		}
		return millis + "ms";
	}

	private static long millis(String text) throws SQLException {
		var value = VALUE.matcher(text);
		if (!value.matches()) throw invalid(text);
		var millis = new BigDecimal(value.group(1)).multiply(BigDecimal.valueOf(unitMillis(value.group(2))))
				.setScale(0, RoundingMode.HALF_EVEN);
		// PostgreSQL's own limit
		if (millis.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) throw invalid(text);
		return millis.longValueExact();
	}

	private static long unitMillis(String unit) {
		return switch (unit) {
			case "s" -> 1000L;
			case "min" -> 60_000L;
			case "h" -> 3_600_000L;
			case "d" -> 86_400_000L;
			case null, default -> 1L;
		};
	}

	private static SQLException invalid(String text) {
		return new SQLException("invalid value for parameter \"statement_timeout\": \"" + text + "\"", "22023");
	}
}
