package convex.db.psql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

import org.apache.calcite.avatica.util.Casing;

import convex.db.calcite.pgcatalog.PgCatalogSchema;
import convex.db.jdbc.ConvexConnection;

/** PostgreSQL session setting. Keep configured names even while a schema is absent. */
final class PgSearchPath {
	private static final Pattern COMMAND = Pattern.compile("(?is)\\s*(SET|SHOW|RESET)\\b");
	private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$]*");
	private final ConvexConnection connection;
	private final boolean lower;
	private final String user;
	private final List<String> initial;
	private List<String> current;
	private List<String> session;
	private List<String> before;

	PgSearchPath(Connection jdbc, String user, String startup) throws SQLException {
		connection = jdbc.unwrap(ConvexConnection.class);
		lower = connection.config().unquotedCasing() == Casing.TO_LOWER;
		this.user = user;
		String name = lower ? "pg_catalog" : "PG_CATALOG";
		var root = connection.getRootSchema();
		if (root.getSubSchema(name) == null) root.add(name, PgCatalogSchema.root(lower));
		initial = startup == null ? null : identifiers(startup);
		apply(initial);
		session = current;
	}

	void begin() { before = session; }

	List<String> current() { return current; }

	void end(boolean commit) throws SQLException {
		if (!commit) session = before;
		apply(session);
	}

	private void apply(List<String> value) throws SQLException {
		if (Objects.equals(current, value)) return;
		connection.setSearchPath(value == null ? null : value.stream()
				.map(s -> s.equals("$user") ? user : s).filter(Objects::nonNull).toList());
		current = value;
	}

	String show() throws SQLException {
		var names = current == null ? List.of(connection.getSchema()) : current;
		return String.join(", ", names.stream().map(name -> IDENTIFIER.matcher(name).matches() && fold(name).equals(name)
				? name : "\"" + name.replace("\"", "\"\"") + "\"").toList());
	}

	record Command(String tag, boolean local, List<String> names) {}

	void set(Command command, boolean inTransaction) throws SQLException {
		if (command.local() && !inTransaction) return;
		apply(command.names());
		if (!command.local()) session = current;
	}

	private String fold(String name) {
		return lower ? name.toLowerCase(Locale.ROOT) : name.toUpperCase(Locale.ROOT);
	}

	Command parse(String sql) throws SQLException {
		var head = COMMAND.matcher(sql);
		if (!head.lookingAt()) return null;
		String tag = head.group(1).toUpperCase(Locale.ROOT);
		var input = new Tokens(sql.substring(head.end()));
		boolean local = tag.equals("SET") && input.take("LOCAL");
		if (!local && tag.equals("SET")) input.take("SESSION");
		if (!input.take("search_path")) return null;
		if (!tag.equals("SET")) {
			input.finish();
			return new Command(tag, false, initial);
		}
		if (!input.take("TO") && !input.take("=")) throw syntax();
		if (input.take("DEFAULT")) {
			input.finish();
			return new Command(tag, local, initial);
		}
		var names = new ArrayList<String>();
		do {
			String token = input.next();
			if (token.startsWith("'")) names.addAll(identifiers(unquote(token)));
			else names.add(identifier(token));
		} while (input.take(","));
		input.finish();
		return new Command(tag, local, List.copyOf(names));
	}

	private List<String> identifiers(String text) throws SQLException {
		var list = new Tokens(text);
		if (list.empty()) return List.of();
		var names = new ArrayList<String>();
		do { names.add(identifier(list.next())); } while (list.take(","));
		if (!list.empty()) throw syntax();
		return List.copyOf(names);
	}

	private String identifier(String token) throws SQLException {
		if (token.startsWith("\"") && token.length() > 2) return unquote(token);
		if (!IDENTIFIER.matcher(token).matches()) throw syntax();
		return fold(token);
	}

	private static String unquote(String token) throws SQLException {
		String quote = token.substring(0, 1);
		if (token.length() < 2 || !token.endsWith(quote)) throw syntax();
		return token.substring(1, token.length() - 1).replace(quote + quote, quote);
	}

	private static SQLException syntax() { return new SQLException("Invalid search_path", "42601"); }

	private static final class Tokens {
		private final String sql;
		private int position;

		Tokens(String sql) { this.sql = sql; }

		boolean empty() {
			while (position < sql.length()) {
				char c = sql.charAt(position);
				if (Character.isWhitespace(c)) position++;
				else if (sql.startsWith("--", position) || sql.startsWith("/*", position)) position = PgSqlScanner.skip(sql, position);
				else return false;
			}
			return true;
		}

		String next() throws SQLException {
			if (empty()) throw syntax();
			int start = position;
			position = PgSqlScanner.skip(sql, start);
			if (position == start) {
				var word = IDENTIFIER.matcher(sql).region(start, sql.length());
				position = word.lookingAt() ? word.end() : start + 1;
			}
			return sql.substring(start, position);
		}

		boolean take(String expected) throws SQLException {
			int start = position;
			if (!empty() && expected.equalsIgnoreCase(next())) return true;
			position = start;
			return false;
		}

		void finish() throws SQLException {
			take(";");
			if (!empty()) throw syntax();
		}
	}
}
