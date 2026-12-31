package convex.db.psql;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

import convex.db.psql.msg.DataRow;
import convex.db.psql.msg.RowDescription;

/**
 * A session setting that clients change with SET and RESET, and read with SHOW. As in
 * PostgreSQL, SET LOCAL lasts until the transaction ends, and a rollback undoes any SET.
 *
 * @param <T> Type of the setting's value
 */
abstract class PgSetting<T> {
	private static final Pattern COMMAND = Pattern.compile("(?is)\\s*(SET|SHOW|RESET)\\b");
	private static final Pattern WORD = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$]*|\\d+");

	private final String name;
	private T initial;
	private T current;
	private T session;
	private T before;

	PgSetting(String name) {
		this.name = name;
	}

	/** Reads the value that follows SET ... TO. */
	abstract T read(Tokens input) throws SQLException;

	/** Puts a new value into effect. */
	abstract void apply(T value) throws SQLException;

	/** The current value as SHOW reports it. */
	abstract String show() throws SQLException;

	/** Sets the value that a session starts with, and that RESET returns to. */
	final void start(T value) throws SQLException {
		apply(value);
		initial = current = session = value;
	}

	final T current() { return current; }

	/** Notes the start of a transaction. */
	final void begin() { before = session; }

	/** Ends a transaction, dropping its local value and, unless it committed, its session value. */
	final void end(boolean commit) throws SQLException {
		if (!commit) session = before;
		change(session);
	}

	private void change(T value) throws SQLException {
		if (Objects.equals(current, value)) return;
		apply(value);
		current = value;
	}

	/** A parsed SET, RESET or SHOW, named by its tag. The value is that of the first two. */
	record Command<T>(String tag, boolean local, T value) {
		boolean shows() { return tag.equals("SHOW"); }
	}

	/** Runs a SET or RESET. */
	final void set(Command<T> command, boolean inTransaction) throws SQLException {
		if (command.local() && !inTransaction) return;
		change(command.value());
		if (!command.local()) session = current;
	}

	/** Describes the single row that SHOW returns. */
	final RowDescription description() {
		return new RowDescription(new RowDescription.Column[]{
				new RowDescription.Column(name, 0, 0, PgType.TEXT, (short) -1, -1, 0)});
	}

	/** The single row that SHOW returns. */
	final DataRow row() throws SQLException {
		return new DataRow(new byte[][]{show().getBytes(StandardCharsets.UTF_8)});
	}

	/** Parses a SET, RESET or SHOW of this setting, or returns null for any other statement. */
	final Command<T> parse(String sql) throws SQLException {
		var head = COMMAND.matcher(sql);
		if (!head.lookingAt()) return null;
		String tag = head.group(1).toUpperCase(Locale.ROOT);
		var input = new Tokens(sql.substring(head.end()));
		boolean local = tag.equals("SET") && input.take("LOCAL");
		if (!local && tag.equals("SET")) input.take("SESSION");
		if (!input.take(name)) return null;
		T value = initial;
		if (tag.equals("SET")) {
			if (!input.take("TO") && !input.take("=")) throw syntax();
			if (!input.take("DEFAULT")) value = read(input);
		}
		input.finish();
		return new Command<>(tag, local, value);
	}

	final SQLException syntax() { return new SQLException("Invalid " + name, "42601"); }

	/** The contents of a quoted token. */
	final String unquote(String token) throws SQLException {
		String quote = token.substring(0, 1);
		if (token.length() < 2 || !token.endsWith(quote)) throw syntax();
		return token.substring(1, token.length() - 1).replace(quote + quote, quote);
	}

	/** Reads SQL text as words, numbers, quoted text and single symbols, skipping comments. */
	final class Tokens {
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
				var word = WORD.matcher(sql).region(start, sql.length());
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
