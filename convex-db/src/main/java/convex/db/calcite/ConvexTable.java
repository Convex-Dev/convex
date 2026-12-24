package convex.db.calcite;

import java.util.Collection;
import java.util.List;

import org.apache.calcite.adapter.java.AbstractQueryableTable;
import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.linq4j.QueryProvider;
import org.apache.calcite.linq4j.Queryable;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.prepare.Prepare;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.TableModify;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.schema.ModifiableTable;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.Statistics;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.util.ImmutableBitSet;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.db.calcite.convention.ConvexConvention;
import convex.db.calcite.rel.ConvexTableScan;
import convex.db.lattice.TableView;

/**
 * Calcite adapter for a logical table in a database view.
 *
 * <p>Implements TranslatableTable so Calcite uses our ConvexTableScan
 * directly — all queries go through the ConvexConvention pipeline
 * (ConvexFilter, ConvexSort, etc.) rather than Calcite's Enumerable
 * table scan. A keyed view can handle a point lookup directly.
 *
 * <p>Implements ModifiableTable for the standard writable database.
 */
public class ConvexTable extends AbstractQueryableTable
		implements TranslatableTable, ModifiableTable {

	private final ConvexSchema schema;
	private final String tableName;

	public ConvexTable(ConvexSchema schema, String tableName) {
		super(Object[].class);
		this.schema = schema;
		this.tableName = tableName;
	}

	@Override
	public RelDataType getRowType(RelDataTypeFactory typeFactory) {
		return rowType(binding(), typeFactory);
	}

	private TableView.Binding binding() {
		TableView table = schema.getView().getTableView(tableName);
		return table == null ? null : table.getBinding();
	}

	/** The row type of a table with the given binding: no columns if it has none. */
	private static RelDataType rowType(TableView.Binding binding, RelDataTypeFactory typeFactory) {
		RelDataTypeFactory.Builder builder = typeFactory.builder();
		if (binding != null) {
			String[] columnNames = binding.columnNames();
			ConvexColumnType[] columnTypes = binding.columnTypes();
			for (int i = 0; i < columnNames.length; i++) {
				RelDataType type = columnTypes[i].toRelDataType(typeFactory);
				builder.add(columnNames[i], typeFactory.createTypeWithNullability(type, true));
			}
		}
		return builder.build();
	}

	/**
	 * Returns a ConvexTableScan in CONVEX convention. This is Calcite's
	 * standard extension point for custom adapters — bypasses EnumerableTableScan
	 * entirely.
	 */
	@Override
	public RelNode toRel(RelOptTable.ToRelContext context, RelOptTable relOptTable) {
		RelOptCluster cluster = context.getCluster();
		// No PK collation is declared: CONVEX operators do not propagate collation traits (#795)
		RelTraitSet traitSet = cluster.traitSetOf(ConvexConvention.INSTANCE);
		return new ConvexTableScan(cluster, traitSet, relOptTable, bind(relOptTable, cluster.getTypeFactory()));
	}

	// ========== Plan binding (CAD039) ==========

	/**
	 * The binding a plan over this table is built for: its schema and format version now.
	 * The plan's row type was validated a moment earlier, so this checks the two agree.
	 *
	 * @param planned The table as the plan sees it
	 * @param typeFactory Type factory of the plan
	 * @throws StalePlanException if the table changed while the statement was planned
	 */
	public TableView.Binding bind(RelOptTable planned, RelDataTypeFactory typeFactory) {
		TableView.Binding binding = binding();
		if (binding == null || !rowType(binding, typeFactory).equals(planned.getRowType())) {
			throw new StalePlanException(tableName);
		}
		return binding;
	}

	/**
	 * The live table, provided it still has the binding a plan over it was built for.
	 * Every read of the table's rows by a plan goes through this: rows read under another
	 * schema or version would be misread, so the plan fails instead.
	 *
	 * @param planned Binding the plan was built for
	 * @throws StalePlanException if the table has been dropped, or its schema or version changed
	 */
	public TableView boundTable(TableView.Binding planned) {
		TableView table = schema.getView().getTableView(tableName);
		if (table == null || !planned.equals(table.getBinding())) {
			throw new StalePlanException(tableName);
		}
		return table;
	}

	/** Resolves a captured table against the executing connection's active transaction. */
	public ConvexTable executingTable(DataContext context) {
		return context == null ? this : ConvexSchemaFactory.getTable(context, schema.getName(), tableName);
	}

	/**
	 * This table, provided it still has the binding a plan over it was built for. Called
	 * from the generated code of a plan that writes the table, before any row is written.
	 *
	 * @param planned Binding the plan was built for
	 * @throws StalePlanException if the table has been dropped, or its schema or version changed
	 */
	public ConvexTable bound(TableView.Binding planned) {
		schema.requireWritable();
		boundTable(planned);
		return this;
	}

	public ConvexColumnType[] getColumnTypes() {
		TableView.Binding binding = binding();
		return binding == null ? null : binding.columnTypes();
	}

	/** Advertise only the row count and uniqueness the component actually guarantees. */
	@Override
	public Statistic getStatistic() {
		TableView table = schema.getView().getTableView(tableName);
		if (table == null) return Statistics.UNKNOWN;
		long count = table.getRowCount();
		List<Integer> key = table.getBinding().primaryKey();
		List<ImmutableBitSet> keys = key.isEmpty() ? List.of() : List.of(ImmutableBitSet.of(key));
		return Statistics.of(count < 0 ? null : (double) count, keys, List.of(), List.of());
	}

	@Override
	public Collection<Object[]> getModifiableCollection() {
		throw new UnsupportedOperationException("Use executeInsert/Update/Delete instead");
	}

	@Override
	public TableModify toModificationRel(
			RelOptCluster cluster,
			RelOptTable table,
			Prepare.CatalogReader catalogReader,
			RelNode child,
			TableModify.Operation operation,
			List<String> updateColumnList,
			List<RexNode> sourceExpressionList,
			boolean flattened) {
		return ConvexLogicalTableModify.create(
			table,
			catalogReader,
			child,
			operation,
			updateColumnList,
			sourceExpressionList,
			flattened);
	}

	@Override
	public <T> Queryable<T> asQueryable(QueryProvider queryProvider, SchemaPlus schema, String tableName) {
		@SuppressWarnings("unchecked")
		Queryable<T> queryable = (Queryable<T>) Linq4j.emptyEnumerable().asQueryable();
		return queryable;
	}

	public String getTableName() {
		return tableName;
	}

	public ConvexSchema getSchema() {
		return schema;
	}

	// ========== DML Operations (called from generated code) ==========

	/**
	 * Inserts the rows of an INSERT in one atomic write, as the SQL standard has it: every
	 * value is converted to its column's type first, and a key the table already holds, or
	 * one repeated in the statement, is an integrity constraint violation (SQLSTATE 23000).
	 * Either way nothing is written.
	 */
	public long executeInsert(Enumerable<?> input) {
		schema.requireWritable();
		try {
			List<AVector<ACell>> rows = new java.util.ArrayList<>();
			for (Object value : input) {
				Object[] row=normaliseRow(value);
				if (row != null && row.length > 0) rows.add(toCells(row));
			}
			return schema.getTables().insertNew(convex.core.data.Strings.create(tableName), rows);
		} catch (convex.db.lattice.DuplicateKeyException e) {
			throw uniqueViolation(e);
		} catch (ExceptionInInitializerError e) {
			throw wrapTypeError(e, "INSERT");
		}
	}

	public long executeUpdate(Enumerable<?> input, int columnCount, int[] updateIndices) {
		schema.requireWritable();
		try {
			// A late failure must leave even an open JDBC transaction unchanged.
			// Consume Calcite's input once, outside the retryable publication.
			var draft = schema.getDatabase().fork();
			var tables = draft.tables();
			boolean pkBeingUpdated = false;
			for (int idx : updateIndices) {
				if (idx == 0) {
					pkBeingUpdated = true;
					break;
				}
			}

			ConvexColumnType[] types = getColumnTypes();

			long count = 0;
			for (Object value : input) {
				Object[] row=normaliseRow(value);
				if (row == null) continue;

				Object[] updatedRow = new Object[columnCount];
				for (int i = 0; i < columnCount; i++) {
					updatedRow[i] = row[i];
				}
				for (int i = 0; i < updateIndices.length; i++) {
					int targetIdx = updateIndices[i];
					if (targetIdx >= 0 && targetIdx < columnCount) {
						Object newValue = row[columnCount + i];
						ConvexColumnType type = (types != null && targetIdx < types.length) ? types[targetIdx] : ConvexColumnType.of(ConvexType.ANY);
						type.toCell(newValue);
						updatedRow[targetIdx] = newValue;
					}
				}

				ACell oldPk = toCell(row[0], 0);
				ACell newPk = toCell(updatedRow[0], 0);

				// A changed key moves the row: free the old key first, once the new one is known
				// to be free. Otherwise the insert replaces the row under its key in one write;
				// deleting first would publish a tombstone that can tie with, and outlive, the
				// new row on a replica.
				if (pkBeingUpdated && !oldPk.equals(newPk)) {
					if (tables.selectByKey(tableName, newPk) != null) {
						throw uniqueViolation(new convex.db.lattice.DuplicateKeyException(toCells(updatedRow)));
					}
					tables.deleteByKey(tableName, oldPk);
				}
				if (tables.insert(tableName, toCells(updatedRow))) {
					count++;
				}
			}
			if (count > 0) draft.sync();
			return count;
		} catch (ExceptionInInitializerError e) {
			throw wrapTypeError(e, "UPDATE");
		}
	}

	public long executeDelete(Enumerable<?> input) {
		schema.requireWritable();
		try {
			var draft = schema.getDatabase().fork();
			var tables = draft.tables();
			long count = 0;
			for (Object value : input) {
				Object[] row=normaliseRow(value);
				if (row != null && row.length > 0) {
					ACell pk = toCell(row[0], 0);
					if (tables.deleteByKey(tableName, pk)) {
						count++;
					}
				}
			}
			if (count > 0) draft.sync();
			return count;
		} catch (ExceptionInInitializerError e) {
			throw wrapTypeError(e, "DELETE");
		}
	}

	/** Normalises Calcite's scalar representation for single-column rows. */
	private static Object[] normaliseRow(Object value) {
		if (value==null) return null;
		if (value instanceof Object[] row) return row;
		return new Object[] {value};
	}

	private RuntimeException wrapTypeError(ExceptionInInitializerError e, String operation) {
		Throwable cause = e.getCause();
		String message = "Type conversion error in " + operation + " on table '" + tableName + "'";
		if (cause instanceof NumberFormatException nfe) {
			message += ": invalid number format - " + nfe.getMessage();
		} else if (cause != null) {
			message += ": " + cause.getMessage();
		}
		return new RuntimeException(message, e);
	}

	/**
	 * A violation of this table's primary key: in the cause chain, the SQL standard's
	 * integrity constraint violation (SQLSTATE 23000), caused by the duplicate key.
	 */
	private RuntimeException uniqueViolation(convex.db.lattice.DuplicateKeyException duplicate) {
		String message = "Unique constraint violation: duplicate key value violates the primary key of table \""
			+ tableName + "\": key (" + duplicate.getRow().get(0) + ") already exists";
		java.sql.SQLException sql = new java.sql.SQLIntegrityConstraintViolationException(message, "23000", duplicate);
		return new IllegalStateException(message, sql);
	}

	/** A row's values as cells of their columns' types. */
	private AVector<ACell> toCells(Object[] row) {
		ConvexColumnType[] types = getColumnTypes();
		ACell[] cells = new ACell[row.length];
		for (int i = 0; i < row.length; i++) {
			ConvexColumnType type = (types != null && i < types.length) ? types[i] : ConvexColumnType.of(ConvexType.ANY);
			cells[i] = type.toCell(row[i]);
		}
		return Vectors.of(cells);
	}

	private ACell toCell(Object v, int columnIndex) {
		ConvexColumnType[] types = getColumnTypes();
		ConvexColumnType type = (types != null && columnIndex < types.length) ? types[columnIndex] : ConvexColumnType.of(ConvexType.ANY);
		return type.toCell(v);
	}
}
