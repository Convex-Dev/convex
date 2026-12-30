package convex.db.calcite;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.apache.calcite.DataContext;
import org.apache.calcite.DataContexts;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.jdbc.ConvexMeta;

import convex.db.lattice.TableView;

/** Descriptions of visible user tables. Resolving metadata never scans table rows. */
public final class CatalogMetadata {
	public record Relation(String schema, String name, TableView table) {
		/** A display name for the implicit key, which has no stored index name. */
		public String primaryName() { return name + "_pkey"; }
		public String indexName(TableView.IndexInfo index) {
			return index.name() == null && index.primary() ? primaryName() : index.name();
		}
	}

	private final DataContext context;
	private final Map<Class<?>, Object> projections = new HashMap<>();

	/** All catalogue scans and functions in one SELECT share this read scope. */
	public static CatalogMetadata of(DataContext context) {
		return context instanceof ConvexSchemaFactory.QueryContext query ? query.metadata() : new CatalogMetadata(context);
	}

	/** Build a derived, immutable description once per statement for a catalogue convention. */
	public synchronized <T> T projection(Class<T> type, Function<CatalogMetadata, T> build) {
		var value = projections.get(type);
		if (value == null) {
			value = build.apply(this);
			projections.put(type, value);
		}
		return type.cast(value);
	}

	public CatalogMetadata(DataContext context) {
		this.context = context instanceof ConvexSchemaFactory.QueryContext || context instanceof ConvexSchemaFactory.StatementContext
				? context : new ConvexSchemaFactory.QueryContext(context);
	}

	public static CatalogMetadata forConnection(CalciteConnection connection) {
		return new CatalogMetadata(DataContexts.of(connection, connection.getRootSchema()));
	}

	public Set<String> schemaNames() { return ConvexSchemaFactory.schemaNames(context); }

	/** Existing application schemas in lookup order, respecting the session identifier policy. */
	public List<String> searchPath() {
		var path = ConvexMeta.searchPath(context);
		if (path == null) {
			String current = CurrentSchema.value(context);
			if (current == null) return List.of();
			path = List.of(current);
		}
		var names = schemaNames();
		var result = new ArrayList<String>();
		boolean exact = ((CalciteConnection) context.getQueryProvider()).config().caseSensitive();
		for (var entry : path) {
			if (names.contains(entry)) result.add(entry);
			else if (!exact) names.stream().filter(entry::equalsIgnoreCase).findFirst().ifPresent(result::add);
		}
		return List.copyOf(result);
	}

	/** JDBC schema/table arguments are exact stored names here. A null filter selects all. */
	public List<Relation> relations(String schema, String table) {
		var result = new ArrayList<Relation>();
		for (String name : schemaNames()) {
			if (schema != null && !schema.equals(name)) continue;
			var view = ConvexSchemaFactory.getSchema(context, name).getView();
			var names = table == null ? view.getTableNames().clone() : new String[]{table};
			Arrays.sort(names);
			for (String candidate : names) {
				var value = view.getTableView(candidate);
				if (value != null) result.add(new Relation(name, candidate, value));
			}
		}
		return result;
	}
}
