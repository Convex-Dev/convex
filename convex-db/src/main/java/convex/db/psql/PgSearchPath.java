package convex.db.psql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

import org.apache.calcite.avatica.util.Casing;

import convex.db.jdbc.ConvexConnection;

/** PostgreSQL's search_path. Keep configured names even while a schema is absent. */
final class PgSearchPath extends PgSetting<List<String>> {
	private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$]*");
	private final ConvexConnection connection;
	private final boolean lower;
	private final String user;

	PgSearchPath(Connection jdbc, String user, String startup) throws SQLException {
		super("search_path");
		connection = jdbc.unwrap(ConvexConnection.class);
		lower = connection.config().unquotedCasing() == Casing.TO_LOWER;
		this.user = user;
		start(startup == null ? null : identifiers(startup));
	}

	@Override void apply(List<String> value) throws SQLException {
		connection.setSearchPath(value == null ? null : value.stream()
				.map(s -> s.equals("$user") ? user : s).filter(Objects::nonNull).toList());
	}

	@Override String show() throws SQLException {
		var names = current() == null ? List.of(connection.getSchema()) : current();
		return String.join(", ", names.stream().map(name -> IDENTIFIER.matcher(name).matches() && fold(name).equals(name)
				? name : "\"" + name.replace("\"", "\"\"") + "\"").toList());
	}

	private String fold(String name) {
		return lower ? name.toLowerCase(Locale.ROOT) : name.toUpperCase(Locale.ROOT);
	}

	@Override List<String> read(Tokens input) throws SQLException {
		var names = new ArrayList<String>();
		do {
			String token = input.next();
			if (token.startsWith("'")) names.addAll(identifiers(unquote(token)));
			else names.add(identifier(token));
		} while (input.take(","));
		return List.copyOf(names);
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
}
