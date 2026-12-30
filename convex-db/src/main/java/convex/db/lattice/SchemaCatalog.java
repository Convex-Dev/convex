package convex.db.lattice;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Objects;
import java.util.Set;

import convex.core.data.ACell;
import convex.db.calcite.ConvexSchema;
import convex.db.calcite.ConvexTable;
import convex.db.calcite.DatabaseWriter;
import convex.db.calcite.IndexDdl;
import convex.db.calcite.TableDdl;

/**
 * A database of named SQL schemas sharing one snapshot and publication boundary.
 * Names are resolved as stored. A mount grants writes and each kind of DDL
 * independently. All grants must operate on this catalogue's current state.
 */
public interface SchemaCatalog {
	/** Construct Calcite metadata against the actual mount being planned or read. */
	@FunctionalInterface
	interface TableFactory {
		ConvexTable create(ConvexSchema schema, String table);
	}

	record Mount(DatabaseView view, DatabaseWriter writer, IndexDdl indexes, TableDdl tables, TableFactory factory) {
		public Mount(DatabaseView view, DatabaseWriter writer, IndexDdl indexes, TableDdl tables) {
			this(view, writer, indexes, tables, ConvexTable::new);
		}

		public Mount {
			Objects.requireNonNull(view);
			Objects.requireNonNull(factory);
		}
	}

	Set<String> schemaNames();
	/** Returns null for an absent schema. Looking up a name must never create it. */
	Mount mount(String name);
	/** Capture all sibling views together, including the set of schema names. */
	SchemaCatalog snapshot();
	default boolean isReadOnly() { return true; }
	/** Writable catalogues supply a private fork with the same grants. */
	default SchemaCatalog fork() { throw new UnsupportedOperationException("Read-only catalogue"); }
	/** Publish a writable fork only to its immediate parent. */
	default ACell sync() { throw new UnsupportedOperationException("Read-only catalogue"); }

	default void createSchema(String name, boolean ifNotExists) throws SQLException {
		throw new SQLFeatureNotSupportedException("CREATE SCHEMA is not supported", "0A000");
	}
	/** Drop only an empty schema. */
	default void dropSchema(String name, boolean ifExists) throws SQLException {
		throw new SQLFeatureNotSupportedException("DROP SCHEMA is not supported", "0A000");
	}

	@FunctionalInterface
	interface Statement {
		long apply(SchemaCatalog draft) throws SQLException;
	}

	/** Evaluate once on a private draft. Publish only a successful result to this catalogue. */
	default long statement(Statement action) throws SQLException {
		throw new SQLException("Catalogue does not grant row writes", "25006");
	}
}
