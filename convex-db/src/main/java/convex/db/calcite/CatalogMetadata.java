package convex.db.calcite;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.apache.calcite.DataContext;
import org.apache.calcite.DataContexts;
import org.apache.calcite.jdbc.CalciteConnection;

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

	public CatalogMetadata(DataContext context) {
		this.context = context instanceof ConvexSchemaFactory.QueryContext || context instanceof ConvexSchemaFactory.StatementContext
				? context : new ConvexSchemaFactory.QueryContext(context);
	}

	public static CatalogMetadata forConnection(CalciteConnection connection) {
		return new CatalogMetadata(DataContexts.of(connection, connection.getRootSchema()));
	}

	public Set<String> schemaNames() { return ConvexSchemaFactory.schemaNames(context); }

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
