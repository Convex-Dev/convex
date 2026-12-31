package convex.db.calcite.rel;

import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.AbstractEnumerable;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Enumerator;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.linq4j.TransformedEnumerator;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.lang.RT;
import convex.db.calcite.Cancellation;
import convex.db.calcite.ConvexColumnType;
import convex.db.calcite.ConvexSchemaFactory.StatementContext;
import convex.db.calcite.convention.ConvexEnumerable;
import convex.db.calcite.convention.ConvexRel;

/**
 * Converts ConvexRel results (ACell[]) to Java types for JDBC consumption.
 *
 * <p>Called from Calcite-generated code at the ConvexConvention → Enumerable
 * boundary. The ConvexRel tree is passed via {@code implementor.stash()}.
 * Each value is converted to the Java value Calcite expects for its result
 * column's type, by {@link ConvexColumnType#toJava(ACell, SqlTypeName)}.
 *
 * <p>Two methods match Calcite's row format contracts:
 * <ul>
 *   <li>{@link #execute} — ARRAY format, returns {@code Enumerable<Object[]>}</li>
 *   <li>{@link #executeScalar} — SCALAR format, returns {@code Enumerable<Object>}</li>
 * </ul>
 */
public class ConvexResultConverter {

	/**
	 * Executes in ARRAY format — each row is {@code Object[]}.
	 * Used for multi-column results.
	 */
	public static Enumerable<Object[]> execute(ConvexRel rel, int fieldCount, DataContext ctx) {
		SqlTypeName[] types = fieldTypes(rel);
		ConvexEnumerable convexResult = rel.execute(ctx);

		List<Object[]> results = new ArrayList<>();
		for (ACell[] row : convexResult) {
			Cancellation.check(ctx);
			Object[] javaRow = new Object[fieldCount];
			for (int i = 0; i < Math.min(row.length, fieldCount); i++) {
				javaRow[i] = value(row[i], types[i], ctx);
			}
			results.add(javaRow);
		}
		return stoppable(results, ctx);
	}

	/**
	 * Executes in SCALAR format — each element is the column value directly.
	 * Used for single-column results.
	 */
	public static Enumerable<Object> executeScalar(ConvexRel rel, DataContext ctx) {
		SqlTypeName type = fieldTypes(rel)[0];
		ConvexEnumerable convexResult = rel.execute(ctx);

		List<Object> results = new ArrayList<>();
		for (ACell[] row : convexResult) {
			Cancellation.check(ctx);
			results.add(row.length > 0 ? value(row[0], type, ctx) : null);
		}
		return stoppable(results, ctx);
	}

	/** Rows whose reader can be cancelled, as Calcite's nested loop joins read them many times over. */
	private static <T> Enumerable<T> stoppable(List<T> rows, DataContext ctx) {
		return new AbstractEnumerable<>() {
			@Override public Enumerator<T> enumerator() {
				return new TransformedEnumerator<T, T>(Linq4j.enumerator(rows)) {
					@Override public boolean moveNext() {
						Cancellation.check(ctx);
						return super.moveNext();
					}
					@Override protected T transform(T row) { return row; }
				};
			}
			@Override public List<T> toList() { return rows; }
		};
	}

	private static Object value(ACell cell, SqlTypeName type, DataContext context) {
		if (context instanceof StatementContext) return ConvexColumnType.toWriteValue(cell, type);
		return ConvexColumnType.toJava(cell, type);
	}

	/** The Calcite type of each result column, which decides its Java values. */
	private static SqlTypeName[] fieldTypes(ConvexRel rel) {
		List<RelDataTypeField> fields = rel.getRowType().getFieldList();
		SqlTypeName[] types = new SqlTypeName[fields.size()];
		for (int i = 0; i < types.length; i++) {
			types[i] = fields.get(i).getType().getSqlTypeName();
		}
		return types;
	}

	/**
	 * Converts a CVM cell to a Java object for JDBC consumption, by the cell's own type.
	 */
	public static Object cellToJava(ACell cell) {
		if (cell == null) return null;
		if (cell instanceof ABlob blob) return blob.getBytes();
		return RT.jvm(cell);
	}
}
