package convex.db.calcite;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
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
import convex.db.calcite.DatabaseWriter.Operation;
import convex.db.calcite.DatabaseWriter.RowChange;
import convex.db.calcite.DatabaseWriter.StatementChanges;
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
 * <p>Implements ModifiableTable through the executing schema's DML capability.
 */
public class ConvexTable extends AbstractQueryableTable
		implements TranslatableTable, ModifiableTable {

	private final ConvexSchema schema;
	private final String tableName;
	private final TableView.Binding plannedBinding;

	public ConvexTable(ConvexSchema schema, String tableName) {
		this(schema, tableName, null);
	}

	private ConvexTable(ConvexSchema schema, String tableName, TableView.Binding plannedBinding) {
		super(Object[].class);
		this.schema = schema;
		this.tableName = tableName;
		this.plannedBinding = plannedBinding;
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
		schema.requireWriter();
		boundTable(planned);
		return new ConvexTable(schema, tableName, planned);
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

	public long executeInsert(Enumerable<?> input) {
		return execute(Operation.INSERT, input, List.of());
	}

	public long executeUpdate(Enumerable<?> input, int columnCount, int[] updateIndices) {
		if (plannedBinding != null && plannedBinding.columnNames().length != columnCount) {
			throw new StalePlanException(tableName);
		}
		return execute(Operation.UPDATE, input, Arrays.stream(updateIndices).boxed().toList());
	}

	public long executeDelete(Enumerable<?> input) {
		return execute(Operation.DELETE, input, List.of());
	}

	private long execute(Operation operation, Enumerable<?> input, List<Integer> targets) {
		DatabaseWriter writer = schema.requireWriter();
		TableView.Binding definition = plannedBinding != null ? plannedBinding : binding();
		if (definition == null) throw new StalePlanException(tableName);
		ConvexColumnType[] types = definition.columnTypes();
		List<RowChange> rows = new ArrayList<>();
		try {
			// Consume the enumerable once. Only immutable, typed values cross into
			// the writer, which may have to retry its atomic state change.
			for (Object value : input) {
				Object[] row = value instanceof Object[] array ? array : new Object[] {value};
				if (row.length != types.length + targets.size()) {
					throw new IllegalArgumentException("Unexpected row width for " + operation + " on " + tableName);
				}
				ACell[] cells = new ACell[types.length];
				for (int i = 0; i < cells.length; i++) cells[i] = types[i].toCell(row[i]);
				AVector<ACell> original = Vectors.create(cells);
				switch (operation) {
					case INSERT -> rows.add(new RowChange(null, original));
					case DELETE -> rows.add(new RowChange(original, null));
					case UPDATE -> {
						AVector<ACell> updated = original;
						for (int i = 0; i < targets.size(); i++) {
							int col = targets.get(i);
							updated = updated.assoc(col, types[col].toCell(row[types.length + i]));
						}
						rows.add(new RowChange(original, updated));
					}
				}
			}
			// Input evaluation may itself have observed other tables or taken time.
			boundTable(definition);
			return writer.apply(tableName, definition, new StatementChanges(operation, targets, rows));
		} catch (SQLException e) {
			throw new IllegalStateException(e.getMessage(), e);
		} catch (ExceptionInInitializerError e) {
			throw wrapTypeError(e, operation.name());
		}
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
}
