package convex.db.calcite;

import java.util.HashMap;
import java.util.Map;

import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.apache.calcite.schema.lookup.CompatibilityLookup;
import org.apache.calcite.schema.lookup.Lookup;

import convex.db.lattice.SchemaCatalog;

/** The connection's live schema directory. All children follow the same JDBC transaction. */
public final class CatalogRoot extends AbstractSchema {
	private final SchemaCatalog database;
	private SchemaCatalog transaction;
	private boolean readOnly;
	private final Lookup<Schema> schemas = new CompatibilityLookup<>(this::resolve, () -> current().schemaNames());

	public CatalogRoot(SchemaCatalog database) {
		this.database = database;
		readOnly = database.isReadOnly();
	}

	public SchemaCatalog current() { return transaction == null ? database : transaction; }
	public boolean inTransaction() { return transaction != null; }
	public void begin(boolean readOnly) { transaction = readOnly ? database.snapshot() : database.fork(); }
	public void end() { transaction = null; }
	public void setReadOnly(boolean value) { readOnly = value || database.isReadOnly(); }
	public boolean isReadOnly() { return readOnly; }

	private ConvexSchema resolve(String name) {
		return ConvexSchema.mount(current(), name, readOnly);
	}

	@Override public Lookup<Schema> subSchemas() { return schemas; }

	@Override protected Map<String, Schema> getSubSchemaMap() {
		var result = new HashMap<String, Schema>();
		for (String name : current().schemaNames()) {
			var schema = resolve(name);
			if (schema != null) result.put(name, schema);
		}
		return result;
	}
}
