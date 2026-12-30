package convex.db.psql;

import java.util.regex.Pattern;

/**
 * PostgreSQL syntax used in catalogue queries. Translate expressions, leaving joins,
 * predicates, parameters, projections and ordering to Calcite. Only match SQL code.
 */
final class PgCatalogSql {
	private PgCatalogSql() {}

	private static final Pattern OPERATOR = Pattern.compile("(?i)\\boperator\\s*\\(\\s*pg_catalog\\.(=|<>|~~|!~~|~|!~)\\s*\\)");
	private static final Pattern PREFIX = Pattern.compile("(!?~)\\s*'\\^([a-zA-Z0-9_]+)'(?!')");
	private static final Pattern FIRST_SCHEMA = Pattern.compile("(?i)\\(pg_catalog\\.current_schemas\\(true\\)\\)\\[1\\]");
	private static final Pattern REPLACE = Pattern.compile("(?i)\\bpg_catalog\\.replace\\(");
	private static final Pattern REGCLASS = Pattern.compile("(?i)\\bclassoid\\s*=\\s*'pg_class'::regclass\\b");
	private static final String ID = "[a-zA-Z_][a-zA-Z_0-9]*";
	private static final Pattern RESERVED = Pattern.compile("(?i)\\b(result|cardinality|keys)\\b(?!\\s*\\()");
	private static final Pattern EXPAND = Pattern.compile("(?i)\\binformation_schema\\._pg_expandarray\\((" + ID + ")\\.(indkey|conkey)\\)");
	private static final Pattern BIT = Pattern.compile("(?i)\\b(" + ID + "\\." + ID + ")\\[(" + ID + "\\." + ID + ")\\s*-\\s*1\\]\\s*&\\s*1::smallint\\b");
	private static final Pattern END_FROM = Pattern.compile("(?i)[();]|\\b(where|group|having|order|limit|offset|union|fetch)\\b");

	static String translate(String sql) {
		sql = PgSqlScanner.replaceCode(sql, OPERATOR, m -> switch (m.group(1)) {
			case "~~" -> "LIKE";
			case "!~~" -> "NOT LIKE";
			default -> m.group(1);
		});
		// Only simple anchored literal prefixes are equivalent to SQL LIKE.
		sql = PgSqlScanner.replaceCode(sql, PREFIX, m -> (m.group(1).equals("!~") ? "NOT " : "")
				+ "LIKE '" + m.group(2).replace("_", "!_") + "%' ESCAPE '!'");
		// No temporary schema is installed. pg_catalog is implicitly searched first.
		sql = PgSqlScanner.replaceCode(sql, FIRST_SCHEMA, "'pg_catalog'");
		sql = PgSqlScanner.replaceCode(sql, REPLACE, "REPLACE(");
		sql = PgSqlScanner.replaceCode(sql, REGCLASS, "classoid = 1259");
		// int2vector subscripts start at zero, SQL array subscripts at one.
		sql = PgSqlScanner.replaceCode(sql, BIT, m -> "MOD(" + m.group(1) + "[" + m.group(2) + "], 2)");
		sql = expandKeys(sql);
		// PostgreSQL accepts these unquoted aliases where Calcite reserves them.
		return PgSqlScanner.replaceCode(sql, RESERVED, m -> "\"" + m.group().toLowerCase(java.util.Locale.ROOT) + "\"");
	}

	/** PostgreSQL projects a set of (value, position) pairs. UNNEST provides both in SQL. */
	private static String expandKeys(String sql) {
		var call = EXPAND.matcher(PgSqlScanner.code(sql));
		if (!call.find()) return sql;
		String alias = call.group(1);
		String key = alias + "." + call.group(2);
		String expression = "information_schema._pg_expandarray(" + key + ")";
		var ordinal = Pattern.compile("(?i)\\(" + Pattern.quote(expression) + "\\)\\.n\\b");
		sql = PgSqlScanner.replaceCode(sql, ordinal, "expanded.n");
		sql = PgSqlScanner.replaceCode(sql, Pattern.compile("(?i)" + Pattern.quote(expression)), "expanded.x");
		sql = PgSqlScanner.replaceCode(sql, Pattern.compile("(?i)\\((" + ID + "\\.keys)\\)\\.x\\b"), m -> m.group(1));
		var source = Pattern.compile("(?i)\\bpg_catalog\\.pg_(?:constraint|index)\\s+(?:as\\s+)?" + alias + "\\b");
		String code = PgSqlScanner.mask(sql);
		var from = source.matcher(code);
		if (!from.find()) return sql;
		// Append after the joins at this level, leaving each ON with its JOIN.
		var terms = END_FROM.matcher(code).region(from.end(), code.length());
		int depth = 0;
		int end = code.length();
		while (terms.find()) {
			if (terms.group().equals("(")) depth++;
			else if (depth == 0) {
				end = terms.start();
				break;
			} else if (terms.group().equals(")")) depth--;
		}
		return sql.substring(0, end) + " CROSS JOIN UNNEST(" + key
				+ ") WITH ORDINALITY AS expanded(x,n) " + sql.substring(end);
	}
}
