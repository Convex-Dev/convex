package convex.db.calcite;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.apache.calcite.jdbc.CalcitePrepare.CalciteSignature;
import org.apache.calcite.jdbc.CalcitePrepare.Context;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.parser.SqlParserUtil;

/**
 * Connection-local Calcite plans for repeated integer primary-key SELECTs.
 * No rows, JDBC statements or parameter values are shared between callers.
 */
public final class PointQueryPlans {
	private static final int CAPACITY = 32;
	private record Key(String sql, long maxRows) {}
	private final LinkedHashMap<Key, CalciteSignature<?>> plans = new LinkedHashMap<>(16, 0.75f, true);
	private ConvexSchema mount;
	private record Parsed(String sql, String template, String table, String column, long value) {}
	private final AtomicReference<Parsed> pending = new AtomicReference<>();

	/** An optional hint for the next ad hoc prepare. A racing statement can
	 * only lose the hint, since lookup requires identical source text. */
	public boolean parsed(String sql, SqlNode node) {
		if (!(node instanceof SqlSelect select) || sql.length() > 4096 || sql.indexOf('?') >= 0
				|| !(select.getFrom() instanceof SqlIdentifier table) || !table.isSimple()
				|| select.getGroup() != null || select.getHaving() != null || select.getQualify() != null
				|| select.getFetch() != null || select.getOffset() != null || select.hasOrderBy()
				|| !select.getWindowList().isEmpty() || select.hasHints()
				|| select.getSelectList().stream().anyMatch(n -> !(n instanceof SqlIdentifier))
				|| !(select.getWhere() instanceof SqlCall test) || test.getKind() != SqlKind.EQUALS
				|| !(test.operand(0) instanceof SqlIdentifier column) || !column.isSimple()
				|| !(test.operand(1) instanceof SqlNumericLiteral literal) || !literal.isExact() || !literal.isInteger()) {
			return false;
		}

		// Replace only the token identified by Calcite. Leave quoting, comments,
		// and the original result column labels intact.
		var pos = literal.getParserPosition();
		int start = SqlParserUtil.lineColToIndex(sql, pos.getLineNum(), pos.getColumnNum());
		int end = start + pos.getEndColumnNum() - pos.getColumnNum() + 1;
		if (start < 0 || end > sql.length() || start >= end || pos.getLineNum() != pos.getEndLineNum()) return false;
		String token = sql.substring(start, end);
		if (!token.equals(literal.toString())) return false;
		long value;
		try { value = Long.parseLong(token); }
		catch (NumberFormatException tooLarge) { return false; }
		pending.set(new Parsed(sql, sql.substring(0, start) + "?" + sql.substring(end),
				table.getSimple(), column.getSimple(), value));
		return true;
	}

	/** Release signatures whose planning contexts may retain an old transaction. */
	public synchronized void clear() {
		pending.set(null);
		plans.clear();
		mount = null;
	}

	// A catalogue resolves fresh adapters. The name and current root together
	// identify the mount. Execution still checks the table binding on each read.
	private boolean sameMount(ConvexSchema current) {
		return mount == current || (mount != null && current.catalog() != null
				&& mount.catalog() == current.catalog() && mount.getName().equals(current.getName()));
	}

	// The driver prepares JDBC queries with Object[].class. Do not share
	// signatures with other element types or across different schema mounts.
	@SuppressWarnings("unchecked")
	<T> CalciteSignature<T> lookup(Context context, String sql, long maxRows,
			Function<String, CalciteSignature<T>> prepare) {
		var parsed = pending.getAndSet(null);
		if (parsed == null || !parsed.sql.equals(sql) || !context.config().caseSensitive()) return null;
		var path = context.getDefaultSchemaPath();
		if (path.size() != 1) return null;
		var schema = context.getRootSchema().getSubSchema(path.getFirst(), true);
		if (schema == null || !(schema.schema instanceof ConvexSchema current)) return null;
		var template = new Key(parsed.template, maxRows);
		CalciteSignature<T> plan;
		synchronized (this) {
			if (!sameMount(current)) {
				clear();
				mount = current;
			}
			plan = (CalciteSignature<T>) plans.get(template);
		}
		if (plan == null) {
			var entry = schema.getTable(parsed.table, true);
			if (entry == null || entry.getTable().getClass() != ConvexTable.class) return null;
			var view = current.getView().getTableView(parsed.table);
			if (view == null) return null;
			var binding = view.getBinding();
			if (binding.primaryKey().size() != 1) return null;
			int key = binding.primaryKey().getFirst();
			if (!parsed.column.equals(binding.columnNames()[key])
					|| !"INTEGER".equals(binding.columnTypes()[key].typeName())) return null;
			plan = prepare.apply(template.sql);
			if (plan.parameters.size() != 1 || plan.parameters.getFirst().parameterType != java.sql.Types.BIGINT) return null;
			synchronized (this) {
				if (sameMount(current)) {
					plans.put(template, plan);
					if (plans.size() > CAPACITY) plans.pollFirstEntry();
				}
			}
		}
		// Calcite adds internal parameters to this execution's DataContext.
		// The inner signature still binds a fresh QueryContext and checks the
		// table against the actual plan binding before reading any rows.
		return new CalciteSignature<>(sql, List.of(), Map.of("?0", parsed.value), plan.rowType, plan.columns,
				plan.cursorFactory, plan.rootSchema, plan.getCollationList(), -1, plan::enumerable, plan.statementType);
	}
}
