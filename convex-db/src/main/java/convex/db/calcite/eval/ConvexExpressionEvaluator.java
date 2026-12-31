package convex.db.calcite.eval;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Set;

import com.google.common.collect.Range;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.util.NlsString;
import org.apache.calcite.DataContext;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.runtime.SqlFunctions;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.util.Sarg;
import org.apache.calcite.util.TimestampString;
import org.apache.calcite.util.DateString;

import java.util.Comparator;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Cells;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.ANumeric;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.data.ABlob;
import convex.db.calcite.ConvexType;
import convex.db.calcite.ConvexColumnType;

/**
 * Evaluates RexNode expressions against ACell[] rows using CVM operations.
 *
 * <p>This keeps all values as CVM types throughout evaluation, only using
 * CVM comparison and arithmetic operations.
 */
public class ConvexExpressionEvaluator {

	/** Functions left to this class by {@link #supports}. */
	private static final Set<String> FUNCTIONS = Set.of("ABS", "SQRT", "EXP", "POWER", "SIGN", "ROUND",
			"UPPER", "LOWER", "SUBSTRING", "REPLACE");

	/** Calcite's own LIKE, which caches the compiled patterns. */
	private static final SqlFunctions.LikeFunction LIKE = new SqlFunctions.LikeFunction();

	/**
	 * Whether this class evaluates a call with SQL's semantics, for operands it supports.
	 * The planner leaves every other call to Calcite.
	 */
	public static boolean supports(RexCall call) {
		// Calcite cannot run one left in a condition either: evaluateCall reports it
		if (call instanceof RexSubQuery) return true;
		return switch (call.getKind()) {
			case IS_NULL, IS_NOT_NULL, CASE, COALESCE, SEARCH, IN, EQUALS, NOT_EQUALS,
				 IS_NOT_DISTINCT_FROM, IS_DISTINCT_FROM, LESS_THAN, LESS_THAN_OR_EQUAL,
				 GREATER_THAN, GREATER_THAN_OR_EQUAL, BETWEEN, AND, OR, NOT,
				 IS_TRUE, IS_NOT_TRUE, IS_FALSE, IS_NOT_FALSE, LIKE -> true;
			// Not date and interval arithmetic
			case PLUS, MINUS, TIMES, DIVIDE, MOD, MINUS_PREFIX -> {
				SqlTypeName type = call.getType().getSqlTypeName();
				yield type == SqlTypeName.ANY || SqlTypeName.NUMERIC_TYPES.contains(type);
			}
			case CAST -> supportsCast(call.getOperands().get(0).getType(), call.getType());
			// The text functions do not read binary strings
			case OTHER_FUNCTION -> FUNCTIONS.contains(call.getOperator().getName()) && call.getOperands().stream()
					.noneMatch(operand -> SqlTypeName.BINARY_TYPES.contains(operand.getType().getSqlTypeName()));
			default -> false;
		};
	}

	/** Casts to whole numbers and doubles, and those that need not round, shorten or pad a value. */
	private static boolean supportsCast(RelDataType from, RelDataType to) {
		SqlTypeName source = from.getSqlTypeName(), target = to.getSqlTypeName();
		if (source == SqlTypeName.ANY || target == SqlTypeName.ANY) return true;
		if (target == SqlTypeName.DECIMAL) {
			return SqlTypeName.EXACT_TYPES.contains(source) && from.getScale() <= to.getScale()
					&& from.getPrecision() - from.getScale() <= to.getPrecision() - to.getScale();
		}
		if (SqlTypeName.NUMERIC_TYPES.contains(target)) {
			return SqlTypeName.NUMERIC_TYPES.contains(source) || SqlTypeName.CHAR_TYPES.contains(source);
		}
		boolean unlimited = to.getPrecision() == RelDataType.PRECISION_NOT_SPECIFIED;
		boolean fits = unlimited || (from.getPrecision() != RelDataType.PRECISION_NOT_SPECIFIED
				&& from.getPrecision() <= to.getPrecision());
		return switch (target) {
			case CHAR -> source == target && from.getPrecision() == to.getPrecision(); // otherwise padded
			case VARCHAR -> SqlTypeName.CHAR_TYPES.contains(source) ? fits
					: unlimited && SqlTypeName.INT_TYPES.contains(source);
			default -> source == target && fits;
		};
	}

	/**
	 * Evaluates an expression against a row.
	 *
	 * @param expr The expression to evaluate
	 * @param row The input row as ACell[]
	 * @param rowType The row type for column info
	 * @return The result as an ACell
	 */
	public static ACell evaluate(RexNode expr, ACell[] row, RelDataType rowType) {
		return evaluate(expr, row, rowType, null);
	}

	/**
	 * Evaluates an expression with DataContext for resolving dynamic parameters.
	 */
	public static ACell evaluate(RexNode expr, ACell[] row, RelDataType rowType, DataContext ctx) {
		if (expr instanceof RexInputRef ref) {
			int index = ref.getIndex();
			return (index >= 0 && index < row.length) ? row[index] : null;
		}

		if (expr instanceof RexLiteral lit) {
			return literalToCell(lit);
		}

		if (expr instanceof RexDynamicParam param && ctx != null) {
			Object val = ctx.get("?" + param.getIndex());
			return val != null ? convex.db.calcite.ConvexType.ANY.toCell(val) : null;
		}

		if (expr instanceof RexCall call) {
			return evaluateCall(call, row, rowType, ctx);
		}

		throw new UnsupportedOperationException("Unsupported expression: " + expr.getClass().getSimpleName());
	}

	/**
	 * Converts a SQL literal to an ACell.
	 */
	public static ACell literalToCell(RexLiteral literal) {
		if (literal.isNull()) {
			return null;
		}

		SqlTypeName typeName = literal.getTypeName();
		return switch (typeName) {
			case INTEGER, SMALLINT, TINYINT, BIGINT -> {
				Number n = (Number) literal.getValue();
				yield CVMLong.create(n.longValue());
			}
			// Whole numbers become CVM integers of the same value, others doubles
			case DECIMAL -> ConvexType.toNumeric(literal.getValueAs(BigDecimal.class));
			case DOUBLE, FLOAT, REAL -> {
				Number n = (Number) literal.getValue();
				yield CVMDouble.create(n.doubleValue());
			}
			case CHAR, VARCHAR -> {
				String s = literal.getValueAs(String.class);
				yield Strings.create(s);
			}
			case BOOLEAN -> {
				Boolean b = literal.getValueAs(Boolean.class);
				yield CVMBool.create(b);
			}
			case TIMESTAMP -> CVMLong.create(literal.getValueAs(TimestampString.class).getMillisSinceEpoch());
			case BINARY, VARBINARY -> ConvexType.VARBINARY.toCell(literal.getValue());
			case DATE -> CVMLong.create(literal.getValueAs(DateString.class).getDaysSinceEpoch());
			case NULL -> null;
			default -> {
				// Fallback: convert to string
				Object v = literal.getValue();
				yield v != null ? Strings.create(v.toString()) : null;
			}
		};
	}

	/**
	 * Evaluates a function/operator call.
	 */
	private static ACell evaluateCall(RexCall call, ACell[] row, RelDataType rowType) {
		return evaluateCall(call, row, rowType, null);
	}

	private static ACell evaluateCall(RexCall call, ACell[] row, RelDataType rowType, DataContext ctx) {
		SqlKind kind = call.getKind();
		List<RexNode> operands = call.getOperands();

		// Handle IS NULL / IS NOT NULL specially (don't evaluate operand first)
		if (kind == SqlKind.IS_NULL) {
			ACell val = evaluate(operands.get(0), row, rowType, ctx);
			return CVMBool.create(val == null);
		}
		if (kind == SqlKind.IS_NOT_NULL) {
			ACell val = evaluate(operands.get(0), row, rowType, ctx);
			return CVMBool.create(val != null);
		}

		// Handle CASE (short-circuit evaluation)
		if (kind == SqlKind.CASE) {
			return evaluateCase(operands, row, rowType, ctx);
		}

		// Handle COALESCE (short-circuit evaluation)
		if (kind == SqlKind.COALESCE) {
			for (RexNode operand : operands) {
				ACell val = evaluate(operand, row, rowType, ctx);
				if (val != null) return val;
			}
			return null;
		}

		// Handle SEARCH (Calcite generates this for AND/OR/IN range conditions)
		if (kind == SqlKind.SEARCH) {
			return evaluateSearch(call, row, rowType, ctx);
		}

		// Calcite leaves a subquery in an outer join's ON condition that uses both tables
		if (call instanceof RexSubQuery) {
			throw new IllegalStateException(new java.sql.SQLFeatureNotSupportedException(
					"A subquery in the ON condition of an outer join can use columns of only one of the joined tables", "0A000"));
		}

		// Handle IN (short-circuit evaluation)
		if (kind == SqlKind.IN) {
			ACell lhs = evaluate(operands.get(0), row, rowType, ctx);
			for (int i = 1; i < operands.size(); i++) {
				ACell rhs = evaluate(operands.get(i), row, rowType, ctx);
				if (cellEquals(lhs, rhs) == CVMBool.TRUE) return CVMBool.TRUE;
			}
			return CVMBool.FALSE;
		}

		// Evaluate operands
		ACell[] args = new ACell[operands.size()];
		for (int i = 0; i < operands.size(); i++) {
			args[i] = evaluate(operands.get(i), row, rowType, ctx);
		}

		return switch (kind) {
			// Comparison operators - use RT functions
			case EQUALS -> cellEquals(args[0], args[1]);
			case NOT_EQUALS -> cellNotEquals(args[0], args[1]);
			case IS_NOT_DISTINCT_FROM -> cellIsNotDistinctFrom(args[0], args[1]);
			case IS_DISTINCT_FROM -> cellIsDistinctFrom(args[0], args[1]);
			case LESS_THAN, LESS_THAN_OR_EQUAL, GREATER_THAN, GREATER_THAN_OR_EQUAL -> {
				if (args[0] == null || args[1] == null) yield null;
				int c = comparatorFor(operands.get(0).getType().getSqlTypeName()).compare(args[0], args[1]);
				yield CVMBool.create(switch (kind) {
					case LESS_THAN -> c < 0;
					case LESS_THAN_OR_EQUAL -> c <= 0;
					case GREATER_THAN -> c > 0;
					default -> c >= 0;
				});
			}

			// BETWEEN: a BETWEEN b AND c -> a >= b AND a <= c
			case BETWEEN -> {
				ACell a = args[0], lo = args[1], hi = args[2];
				if (a == null || lo == null || hi == null) yield null;
				Comparator<ACell> comparator = comparatorFor(operands.get(0).getType().getSqlTypeName());
				yield CVMBool.create(comparator.compare(a, lo) >= 0 && comparator.compare(a, hi) <= 0);
			}

			// Logical operators
			case AND -> {
				boolean unknown = false;
				for (ACell arg : args) {
					if (CVMBool.FALSE.equals(arg)) yield CVMBool.FALSE;
					unknown |= arg == null;
				}
				yield unknown ? null : CVMBool.TRUE;
			}
			case OR -> {
				boolean unknown = false;
				for (ACell arg : args) {
					if (RT.bool(arg)) yield CVMBool.TRUE;
					unknown |= arg == null;
				}
				yield unknown ? null : CVMBool.FALSE;
			}
			case NOT -> args[0] == null ? null : CVMBool.create(!RT.bool(args[0]));

			// IS TRUE family, three-valued: NULL is neither true nor false. Calcite also
			// produces IS TRUE itself when it lifts a CASE out of an aggregate's argument.
			case IS_TRUE -> CVMBool.create(RT.bool(args[0]));
			case IS_NOT_TRUE -> CVMBool.create(!RT.bool(args[0]));
			case IS_FALSE -> CVMBool.create(CVMBool.FALSE.equals(args[0]));
			case IS_NOT_FALSE -> CVMBool.create(!CVMBool.FALSE.equals(args[0]));

			// Arithmetic operators - use RT functions
			case PLUS -> cellAdd(args[0], args[1]);
			case MINUS -> anyNull(args) ? null : RT.minus(args);
			case TIMES -> anyNull(args) ? null : RT.multiply(args);
			case DIVIDE -> divide(args[0], args[1], call.getType().getSqlTypeName());
			case MOD -> cellMod(args[0], args[1]);
			case MINUS_PREFIX -> cellNegate(args[0]);

			// String operators
			case LIKE -> cellLike(args);

			// CAST - proper implementation using RT functions
			case CAST -> evaluateCast(args[0], call.getType());

			// Handle OTHER (function calls like ABS, FLOOR, etc.)
			case OTHER_FUNCTION -> evaluateFunction(call, args);

			default -> throw new UnsupportedOperationException("Operator not supported: " + kind);
		};
	}

	/**
	 * Evaluates SEARCH(column, Sarg) — Calcite's optimised form for
	 * range/equality conditions like {@code x > 1 AND x < 3} or {@code x IN (1,2)}.
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static ACell evaluateSearch(RexCall call, ACell[] row, RelDataType rowType, DataContext ctx) {
		ACell value = evaluate(call.getOperands().get(0), row, rowType, ctx);
		RexLiteral sargLiteral = (RexLiteral) call.getOperands().get(1);
		Sarg sarg = sargLiteral.getValueAs(Sarg.class);

		if (value == null) {
			return switch (sarg.nullAs) {
				case TRUE -> CVMBool.TRUE;
				case FALSE -> CVMBool.FALSE;
				case UNKNOWN -> null;
			};
		}

		// Determine what Comparable type the Sarg uses from its range bounds
		Comparable comparable = cellToSargType(value, sarg);
		return CVMBool.create(sarg.rangeSet.contains(comparable));
	}

	/**
	 * Converts an ACell value to the same Comparable type used by a Sarg's ranges.
	 */
	/**
	 * Converts an ACell value to the same Comparable type used by a Sarg's ranges.
	 * Sarg uses BigDecimal for numeric types and NlsString for strings.
	 */
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Comparable cellToSargType(ACell cell, Sarg sarg) {
		// Peek at the Sarg's range bounds to determine the expected type
		Class<?> sargType = null;
		for (Range range : (Set<Range>) sarg.rangeSet.asRanges()) {
			if (range.hasLowerBound()) { sargType = range.lowerEndpoint().getClass(); break; }
			if (range.hasUpperBound()) { sargType = range.upperEndpoint().getClass(); break; }
		}

		if (sargType == BigDecimal.class) {
			if (cell instanceof AInteger i) return new BigDecimal(i.big());
			if (cell instanceof ANumeric n) return BigDecimal.valueOf(n.doubleValue());
		}
		if (sargType == TimestampString.class && cell instanceof AInteger i) {
			return TimestampString.fromMillisSinceEpoch(i.longValue());
		}
		if (sargType == DateString.class && cell instanceof AInteger i) {
			return DateString.fromDaysSinceEpoch(Math.toIntExact(i.longValue()));
		}
		Object jvm = RT.jvm(cell);
		if (jvm instanceof Long l) return BigDecimal.valueOf(l);
		if (jvm instanceof Integer i) return BigDecimal.valueOf(i);
		if (jvm instanceof String s) return new NlsString(s, null, null);
		if (jvm instanceof Comparable c) return c;
		return cell.toString();
	}

	/**
	 * Evaluates CASE WHEN expressions.
	 */
	private static ACell evaluateCase(List<RexNode> operands, ACell[] row, RelDataType rowType, DataContext ctx) {
		// CASE WHEN cond1 THEN val1 WHEN cond2 THEN val2 ... ELSE default END
		// Operands: [cond1, val1, cond2, val2, ..., default]
		// If odd number, last is ELSE value; if even, no ELSE (returns null)
		int n = operands.size();
		boolean hasElse = (n % 2) == 1;
		int pairs = hasElse ? (n - 1) / 2 : n / 2;

		for (int i = 0; i < pairs; i++) {
			ACell cond = evaluate(operands.get(i * 2), row, rowType, ctx);
			if (RT.bool(cond)) {
				return evaluate(operands.get(i * 2 + 1), row, rowType, ctx);
			}
		}

		// Return ELSE value or null
		return hasElse ? evaluate(operands.get(n - 1), row, rowType, ctx) : null;
	}

	/** SQL integer division truncates towards zero; DECIMAL division does not. */
	private static ACell divide(ACell a, ACell b, SqlTypeName type) {
		if (a == null || b == null) return null;
		checkDivisor(b);
		return switch (type) {
			case TINYINT, SMALLINT, INTEGER, BIGINT -> {
				AInteger quotient = ((AInteger) a).quot((AInteger) b);
				ConvexColumnType.toJava(quotient, type);
				yield quotient;
			}
			default -> RT.divide(new ACell[] {a, b});
		};
	}

	private static void checkDivisor(ACell b) {
		if (b instanceof ANumeric n && n.isZero()) {
			throw new IllegalArgumentException("Division by zero", new java.sql.SQLException("Division by zero", "22012"));
		}
	}

	/** Whether an operand is NULL, for operators whose result is then NULL. */
	private static boolean anyNull(ACell[] args) {
		for (ACell arg : args) if (arg == null) return true;
		return false;
	}

	/**
	 * Evaluates CAST operations using RT functions.
	 */
	private static ACell evaluateCast(ACell value, RelDataType targetType) {
		if (value == null) return null;

		SqlTypeName typeName = targetType.getSqlTypeName();
		return switch (typeName) {
			case BIGINT, INTEGER, SMALLINT, TINYINT -> {
				AInteger integer = value instanceof AString s
						? AInteger.create(new java.math.BigInteger(s.toString().trim()))
						: value instanceof ANumeric n ? n.toInteger() : null;
				if (integer == null) throw new IllegalArgumentException("Integer cast out of range",
						new java.sql.SQLDataException("Integer cast out of range", "22003"));
				ConvexColumnType.toJava(integer, typeName); // validate the SQL range before use in a filter
				yield integer;
			}
			case DOUBLE, FLOAT, REAL -> value instanceof AString s
					? CVMDouble.create(Double.parseDouble(s.toString().trim())) : RT.castDouble(value);
			case DECIMAL -> value instanceof AString s ? ConvexType.toNumeric(new BigDecimal(s.toString().trim())) : value;
			case VARCHAR, CHAR -> {
				if (value instanceof AString) yield value;
				yield Strings.create(value.toString());
			}
			case BOOLEAN -> CVMBool.create(value instanceof AString s ? SqlFunctions.toBoolean(s.toString()) : RT.bool(value));
			default -> value; // Pass through
		};
	}

	/**
	 * Evaluates SQL functions using RT math functions.
	 */
	private static ACell evaluateFunction(RexCall call, ACell[] args) {
		String funcName = call.getOperator().getName();

		return switch (funcName) {
			// Math functions using RT
			case "ABS" -> RT.abs(args[0]);
			case "SQRT" -> RT.sqrt(args[0]);
			case "EXP" -> RT.exp(args[0]);
			case "POWER" -> RT.pow(args);
			case "SIGN" -> RT.signum(args[0]);
			case "ROUND" -> cellRound(args);

			// String functions (using Java String methods since no CVM equivalents)
			case "UPPER" -> cellUpper(args[0]);
			case "LOWER" -> cellLower(args[0]);
			case "SUBSTRING" -> cellSubstring(args);
			case "REPLACE" -> cellReplace(args);

			default -> throw new UnsupportedOperationException("Function not supported: " + funcName);
		};
	}

	/**
	 * ROUND(x) rounds to the nearest integer and ROUND(x, n) to n decimal places, halves
	 * away from zero; a negative n rounds to tens, hundreds and so on. An integer stays
	 * exact: to zero or more places it is itself, to fewer it is rounded in integer
	 * arithmetic. A double is rounded through BigDecimal and stays a double.
	 */
	private static ACell cellRound(ACell[] args) {
		ANumeric value = RT.ensureNumber(args[0]);
		if (value == null) return null;
		int scale = 0;
		if (args.length > 1) {
			AInteger n = RT.ensureInteger(args[1]);
			if (n == null) return null;
			scale = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, n.longValue()));
		}
		if (value instanceof AInteger i) {
			if (scale >= 0) return i;
			BigDecimal rounded = new BigDecimal(i.big()).setScale(scale, RoundingMode.HALF_UP);
			return AInteger.create(rounded.toBigIntegerExact());
		}
		double d = value.doubleValue();
		if (!Double.isFinite(d)) return value;
		return CVMDouble.create(BigDecimal.valueOf(d).setScale(scale, RoundingMode.HALF_UP).doubleValue());
	}

	// ========== String Functions ==========
	// Now using native AString methods for upper/lower.

	private static ACell cellUpper(ACell a) {
		if (a == null) return null;
		AString s = RT.ensureString(a);
		if (s == null) return Strings.create(a.toString().toUpperCase());
		return s.toUpperCase();
	}

	private static ACell cellLower(ACell a) {
		if (a == null) return null;
		AString s = RT.ensureString(a);
		if (s == null) return Strings.create(a.toString().toLowerCase());
		return s.toLowerCase();
	}

	/** Positions count from 1, and those before it use up the length. */
	private static ACell cellSubstring(ACell[] args) {
		if (anyNull(args)) return null;
		String s = args[0].toString();
		int start = intValue(args[1]);
		return Strings.create(args.length > 2 ? SqlFunctions.substring(s, start, intValue(args[2]))
				: SqlFunctions.substring(s, start));
	}

	private static int intValue(ACell a) {
		return Math.clamp(((ANumeric) a).longValue(), Integer.MIN_VALUE, Integer.MAX_VALUE);
	}

	private static ACell cellReplace(ACell[] args) {
		if (anyNull(args)) return null;
		return Strings.create(args[0].toString().replace(args[1].toString(), args[2].toString()));
	}

	// ========== Cell Operations ==========

	/**
	 * Numeric-aware equality check.
	 * Uses RT.compare for numeric types to handle mixed Long/Double comparison.
	 */
	private static CVMBool cellEquals(ACell a, ACell b) {
		if (a == null || b == null) return null;

		// Use RT.compare for numeric comparison (handles mixed types)
		if (RT.isNumber(a) && RT.isNumber(b)) {
			Long cmp = RT.compare(a, b, null);
			if (cmp == null) return CVMBool.FALSE; // NaN case
			return CVMBool.create(cmp == 0);
		}

		return CVMBool.create(Cells.equals(a, b));
	}

	private static CVMBool cellNotEquals(ACell a, ACell b) {
		if (a == null || b == null) return null;

		if (RT.isNumber(a) && RT.isNumber(b)) {
			Long cmp = RT.compare(a, b, null);
			if (cmp == null) return CVMBool.TRUE; // NaN case
			return CVMBool.create(cmp != 0);
		}

		return CVMBool.create(!Cells.equals(a, b));
	}

	/**
	 * IS NOT DISTINCT FROM: treats NULLs as equal.
	 * NULL IS NOT DISTINCT FROM NULL = TRUE
	 * x IS NOT DISTINCT FROM NULL = FALSE (when x is not null)
	 */
	private static CVMBool cellIsNotDistinctFrom(ACell a, ACell b) {
		if (a == null && b == null) return CVMBool.TRUE;
		if (a == null || b == null) return CVMBool.FALSE;
		return cellEquals(a, b);
	}

	/**
	 * IS DISTINCT FROM: treats NULLs as equal (opposite of IS NOT DISTINCT FROM).
	 */
	private static CVMBool cellIsDistinctFrom(ACell a, ACell b) {
		if (a == null && b == null) return CVMBool.FALSE;
		if (a == null || b == null) return CVMBool.TRUE;
		return cellNotEquals(a, b);
	}

	/**
	 * Addition with string concatenation support.
	 */
	private static ACell cellAdd(ACell a, ACell b) {
		if (a == null || b == null) return null;

		// Try numeric addition first
		if (RT.isNumber(a) && RT.isNumber(b)) {
			return RT.plus(new ACell[]{a, b});
		}

		// String concatenation
		if (a instanceof AString || b instanceof AString) {
			return Strings.create(a.toString() + b.toString());
		}

		throw new UnsupportedOperationException("Cannot add: " + a.getClass() + " + " + b.getClass());
	}

	/**
	 * Modulo operation using CVM integer operations.
	 */
	private static ACell cellMod(ACell a, ACell b) {
		if (a == null || b == null) return null;
		checkDivisor(b);

		// Integer mod
		if (a instanceof AInteger ia && b instanceof AInteger ib) {
			return ia.rem(ib);
		}

		// Double mod
		ANumeric na = RT.ensureNumber(a);
		ANumeric nb = RT.ensureNumber(b);
		if (na != null && nb != null) {
			double da = na.doubleValue();
			double db = nb.doubleValue();
			return CVMDouble.create(da % db);
		}

		throw new UnsupportedOperationException("Cannot mod: " + a.getClass() + " % " + b.getClass());
	}

	/**
	 * Negation using ANumeric.negate().
	 */
	private static ACell cellNegate(ACell a) {
		if (a == null) return null;

		ANumeric n = RT.ensureNumber(a);
		if (n != null) {
			return n.negate();
		}

		throw new UnsupportedOperationException("Cannot negate: " + a.getClass());
	}

	/**
	 * SQL LIKE pattern matching, with an optional ESCAPE character.
	 */
	private static ACell cellLike(ACell[] args) {
		if (anyNull(args)) return null;
		String s = args[0].toString(), pattern = args[1].toString();
		return CVMBool.create(args.length > 2 ? LIKE.like(s, pattern, args[2].toString()) : LIKE.like(s, pattern));
	}

	// ========== Comparator Utilities ==========

	/**
	 * Returns a comparator for non-null ACell values based on SQL type.
	 * Used by ConvexSort and ConvexMergeJoin for type-specific ordering.
	 */
	public static Comparator<ACell> comparatorFor(SqlTypeName sqlType) {
		return switch (sqlType) {
			case BIGINT, INTEGER, SMALLINT, TINYINT,
				 DECIMAL, DOUBLE, FLOAT, REAL,
				 DATE, TIMESTAMP, TIMESTAMP_WITH_LOCAL_TIME_ZONE ->
				(a, b) -> ((ANumeric) a).compareTo((ANumeric) b);

			case CHAR, VARCHAR -> (a, b) -> a.toString().compareTo(b.toString());
			case BINARY, VARBINARY ->
				(a, b) -> ((ABlobLike<?>) a).compareTo((ABlobLike<?>) b);

			case BOOLEAN ->
				(a, b) -> ((CVMBool) a).compareTo((CVMBool) b);
			case ANY -> (a, b) -> {
				if (a instanceof ANumeric x && b instanceof ANumeric y) return x.compareTo(y);
				if (a instanceof AString && b instanceof AString) return a.toString().compareTo(b.toString());
				if (a instanceof ABlob x && b instanceof ABlob y) return x.compareTo(y);
				if (a instanceof CVMBool x && b instanceof CVMBool y) return x.compareTo(y);
				throw new IllegalArgumentException("Incomparable SQL values",
						new java.sql.SQLFeatureNotSupportedException("Incomparable SQL values", "0A000"));
			};

			default ->
				(a, b) -> { throw new IllegalArgumentException("Unsupported SQL comparison: " + sqlType,
						new java.sql.SQLFeatureNotSupportedException("Unsupported SQL comparison: " + sqlType, "0A000")); };
		};
	}

	/**
	 * Wraps a non-null comparator with null handling and sort direction.
	 */
	public static Comparator<ACell> nullSafeComparator(
			Comparator<ACell> inner,
			boolean nullsFirst,
			boolean desc) {
		return (a, b) -> {
			if (a == null && b == null) return 0;
			if (a == null) return nullsFirst ? -1 : 1;
			if (b == null) return nullsFirst ? 1 : -1;
			int cmp = inner.compare(a, b);
			return desc ? -cmp : cmp;
		};
	}
}
