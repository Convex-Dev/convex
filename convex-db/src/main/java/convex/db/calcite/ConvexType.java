package convex.db.calcite;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Timestamp;
import java.util.Map;

import org.apache.calcite.avatica.util.ByteString;
import org.apache.calcite.runtime.SqlFunctions;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.util.DateString;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.ANumeric;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMDouble;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * Defines the mapping between SQL types and Convex CVM types.
 *
 * <p>Each ConvexType represents a logical column in a ConvexTable.
 * Stored version 0 types retain their original identifiers and SQL mappings.
 * The ANY type allows dynamic typing (any CVM value).
 */
public enum ConvexType {

	/** Arbitrary precision integer. SQL: NUMERIC with scale 0, Convex: AInteger */
	BIGINT(SqlTypeName.DECIMAL, AInteger.class),

	/** 64-bit signed integer. SQL: BIGINT, Convex: CVMLong */
	INTEGER(SqlTypeName.BIGINT, CVMLong.class),

	/** Exact decimal number. SQL: DECIMAL, Convex: CVMDouble (approximation) */
	DECIMAL(SqlTypeName.DECIMAL, CVMDouble.class),

	/** Double-precision floating point. SQL: DOUBLE, Convex: CVMDouble */
	DOUBLE(SqlTypeName.DOUBLE, CVMDouble.class),

	/** Fixed-length string. SQL: CHAR, Convex: AString */
	CHAR(SqlTypeName.CHAR, AString.class),

	/** Variable-length string. SQL: VARCHAR, Convex: AString */
	VARCHAR(SqlTypeName.VARCHAR, AString.class),

	/** Boolean. SQL: BOOLEAN, Convex: CVMBool */
	BOOLEAN(SqlTypeName.BOOLEAN, CVMBool.class),

	/** Variable-length binary data. SQL: VARBINARY, Convex: ABlob */
	VARBINARY(SqlTypeName.VARBINARY, ABlob.class),

	/** Binary large object. SQL: BLOB, Convex: ABlob */
	BLOB(SqlTypeName.BINARY, ABlob.class),

	/** Timestamp (milliseconds since epoch). SQL: TIMESTAMP, Convex: CVMLong */
	TIMESTAMP(SqlTypeName.TIMESTAMP, CVMLong.class),

	/** SQL DATE on a logical view, as signed days since 1970-01-01. */
	DATE(SqlTypeName.DATE, CVMLong.class),

	/** JSON/Map data. SQL: OTHER (JSON), Convex: AMap */
	JSON(SqlTypeName.OTHER, AMap.class),

	/** Dynamic type - accepts any CVM value. SQL: ANY, Convex: ACell */
	ANY(SqlTypeName.ANY, ACell.class);

	private final SqlTypeName sqlType;
	private final Class<? extends ACell> cvmType;

	ConvexType(SqlTypeName sqlType, Class<? extends ACell> cvmType) {
		this.sqlType = sqlType;
		this.cvmType = cvmType;
	}

	/** Gets the Calcite SQL type name. */
	public SqlTypeName getSqlType() {
		return sqlType;
	}

	/** Gets the usual representation. JSON also accepts text and integer ranges depend on value. */
	public Class<? extends ACell> getCvmType() {
		return cvmType;
	}

	/** The version 0 storage identifier. Logical views can also expose types absent from that format. */
	public AString storedName() {
		if (this == DATE) throw unsupported(sqlType);
		return this == ANY ? null : Strings.create(name());
	}

	private static final int FIRST_DAY = new DateString(1, 1, 1).getDaysSinceEpoch();
	private static final int LAST_DAY = new DateString(9999, 12, 31).getDaysSinceEpoch();

	/** Calcite stores SQL DATE as an int and supports four-digit calendar years. */
	static int dateDays(Object value) {
		if (value instanceof java.sql.Date date) value = SqlFunctions.toInt(date);
		if (value instanceof AInteger i && i.isLong()) value = i.longValue();
		if (value instanceof Integer || value instanceof Long) {
			long days = ((Number) value).longValue();
			if (days >= FIRST_DAY && days <= LAST_DAY) return (int) days;
		}
		throw new IllegalArgumentException("Invalid DATE epoch day",
				new java.sql.SQLDataException("Invalid DATE epoch day", "22008"));
	}

	/**
	 * Converts a Java/SQL value to a CVM cell, validating the type.
	 *
	 * @param value The value to convert
	 * @return The CVM cell
	 * @throws IllegalArgumentException if the value cannot be converted to this type
	 */
	public ACell toCell(Object value) {
		if (value == null) return null;
		if (value instanceof ACell cell) {
			if (this == DATE) return CVMLong.create(dateDays(cell));
			if ((this == INTEGER || this == TIMESTAMP) && cell instanceof AInteger i) {
				if (!i.isLong()) throw outOfRange(i);
				return i;
			}
			if (cvmType.isInstance(cell) || (this == JSON && cell instanceof AString)) return cell;
			throw new IllegalArgumentException("Expected " + this + " but got " + cell.getClass().getSimpleName());
		}

		return switch (this) {
			case BIGINT -> {
				if (value instanceof Number n) yield toInteger(n);
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case INTEGER -> {
				if (value instanceof Number n) yield toLongCell(n);
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case DECIMAL, DOUBLE -> {
				if (value instanceof Number n) yield CVMDouble.create(n.doubleValue());
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case CHAR, VARCHAR -> {
				if (value instanceof String s) yield Strings.create(s);
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case BOOLEAN -> {
				if (value instanceof Boolean b) yield CVMBool.create(b);
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case VARBINARY, BLOB -> {
				if (value instanceof byte[] b) yield Blob.wrap(b);
				if (value instanceof ByteString b) yield Blob.wrap(b.getBytes());
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case DATE -> CVMLong.create(dateDays(value));
			case TIMESTAMP -> {
				if (value instanceof Number n) yield toLongCell(n);
				if (value instanceof Timestamp ts) yield CVMLong.create(ts.getTime());
				if (value instanceof java.util.Date d) yield CVMLong.create(d.getTime());
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case JSON -> {
				if (value instanceof Map<?,?> m) yield mapToAMap(m);
				if (value instanceof String s) yield Strings.create(s);
				throw new IllegalArgumentException("Cannot convert " + value.getClass().getSimpleName() + " to " + this);
			}
			case ANY -> convertAny(value);
		};
	}

	/**
	 * Converts a CVM cell to a Java value for JDBC.
	 *
	 * @param cell The CVM cell
	 * @return The Java value
	 */
	public Object toJava(ACell cell) {
		if (cell == null) return null;

		return switch (this) {
			case BIGINT -> cell instanceof AInteger i ? i.big() : null;
			case INTEGER -> cell instanceof AInteger i && i.isLong() ? i.longValue() : null;
			case DECIMAL -> cell instanceof CVMDouble d ? java.math.BigDecimal.valueOf(d.doubleValue()) : null;
			case DOUBLE -> cell instanceof CVMDouble d ? d.doubleValue() : null;
			case CHAR, VARCHAR -> cell instanceof AString s ? s.toString() : null;
			case BOOLEAN -> cell instanceof CVMBool b ? b.booleanValue() : null;
			case VARBINARY, BLOB -> cell instanceof ABlob b ? b.getBytes() : null;
			case DATE -> SqlFunctions.internalToDate(dateDays(cell));
			case TIMESTAMP -> cell instanceof AInteger i && i.isLong() ? new Timestamp(i.longValue()) : null;
			case JSON -> cell instanceof AMap<?,?> || cell instanceof AString ? cell.toString() : null;
			case ANY -> convertAnyToJava(cell);
		};
	}

	/**
	 * Converts a Java number to a CVM number of the same value. Integers, and decimals
	 * without a fractional part, become canonical CVM integers; other numbers, and
	 * integers beyond the range of CVM integers, become doubles.
	 *
	 * @param n Java number
	 * @return CVM number
	 */
	public static ANumeric toNumeric(Number n) {
		if (n instanceof Double || n instanceof Float) return CVMDouble.create(n.doubleValue());
		BigInteger bi;
		if (n instanceof BigInteger b) {
			bi = b;
		} else if (n instanceof BigDecimal bd) {
			if (!isIntegral(bd) || integerDigits(bd) > ConvexTypeSystem.MAX_DECIMAL_PRECISION) {
				return CVMDouble.create(bd.doubleValue());
			}
			bi = bd.toBigIntegerExact();
		} else {
			return CVMLong.create(n.longValue());
		}
		AInteger result = AInteger.create(bi);
		return (result != null) ? result : CVMDouble.create(bi.doubleValue());
	}

	/** Preserve truncation towards zero, but never wrap or saturate an out-of-range input. */
	private CVMLong toLongCell(Number n) {
		if (n instanceof BigDecimal d) {
			if (d.signum() == 0 || integerDigits(d) <= 0) return CVMLong.ZERO;
			if (integerDigits(d) > 19) throw outOfRange(n);
			n = d.toBigInteger();
		}
		if (n instanceof BigInteger b && b.bitLength() > 63) throw outOfRange(n);
		if (n instanceof Float || n instanceof Double) {
			double d = n.doubleValue();
			if (!(d >= -0x1p63 && d < 0x1p63)) throw outOfRange(n);
		}
		return CVMLong.create(n.longValue());
	}

	private IllegalArgumentException outOfRange(Object value) {
		String message = this + " out of range: " + value;
		return new IllegalArgumentException(message, new SQLException(message, "22003"));
	}

	/** Converts a Java number to a canonical CVM integer, dropping any fractional part. */
	private ACell toInteger(Number n) {
		BigInteger bi;
		if (n instanceof BigInteger b) {
			bi = b;
		} else if (n instanceof BigDecimal bd) {
			if (integerDigits(bd) > ConvexTypeSystem.MAX_DECIMAL_PRECISION) throw tooLarge(n);
			bi = bd.toBigInteger();
		} else {
			return CVMLong.create(n.longValue());
		}
		AInteger result = AInteger.create(bi);
		if (result == null) throw tooLarge(n);
		return result;
	}

	private IllegalArgumentException tooLarge(Number n) {
		return new IllegalArgumentException("Cannot convert " + n + " to " + this + ": beyond the range of CVM integers");
	}

	private static boolean isIntegral(BigDecimal bd) {
		return bd.signum() == 0 || bd.stripTrailingZeros().scale() <= 0;
	}

	/** Digits before the decimal point, computed without expanding the value. */
	private static long integerDigits(BigDecimal bd) {
		return (long) bd.precision() - bd.scale();
	}

	/** Converts any Java value to a CVM cell (for ANY type). */
	private static ACell convertAny(Object value) {
		if (value == null) return null;
		if (value instanceof ACell c) return c;
		if (value instanceof Number n) return toNumeric(n);
		if (value instanceof String s) return Strings.create(s);
		if (value instanceof Boolean b) return CVMBool.create(b);
		if (value instanceof byte[] b) return Blob.wrap(b);
		if (value instanceof ByteString b) return Blob.wrap(b.getBytes());
		if (value instanceof Map<?,?> m) return mapToAMap(m);
		if (value instanceof Timestamp ts) return CVMLong.create(ts.getTime());
		return Strings.create(value.toString());
	}

	/** Converts a Java Map to an AMap. */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static AMap<ACell, ACell> mapToAMap(Map<?,?> map) {
		AMap result = Maps.empty();
		for (Map.Entry<?,?> entry : map.entrySet()) {
			ACell key = convertAny(entry.getKey());
			ACell val = convertAny(entry.getValue());
			result = result.assoc(key, val);
		}
		return result;
	}

	/** Converts any CVM cell to a Java value (for ANY type).
	 * Uses the same conversion as {@link convex.db.calcite.rel.ConvexResultConverter#cellToJava}. */
	private static Object convertAnyToJava(ACell cell) {
		if (cell == null) return null;
		if (cell instanceof ABlob b) return b.getBytes();
		return RT.jvm(cell);
	}

	/**
	 * Maps a Calcite SqlTypeName to a ConvexType.
	 *
	 * @param sqlTypeName The Calcite type
	 * @return The ConvexType
	 * @throws IllegalArgumentException if the SQL type has no column representation;
	 *         the cause carries SQLSTATE 0A000. Only explicit ANY is untyped.
	 */
	public static ConvexType fromSqlTypeName(SqlTypeName sqlTypeName) {
		return switch (sqlTypeName) {
			case BIGINT -> BIGINT;
			case INTEGER, SMALLINT, TINYINT -> INTEGER;
			case DECIMAL -> DECIMAL;
			case DOUBLE, FLOAT, REAL -> DOUBLE;
			case CHAR -> CHAR;
			case VARCHAR -> VARCHAR;
			case BOOLEAN -> BOOLEAN;
			case VARBINARY -> VARBINARY;
			case BINARY -> BLOB;
			case DATE -> DATE;
			case TIMESTAMP -> TIMESTAMP;
			case ANY -> ANY;
			default -> throw unsupported(sqlTypeName);
		};
	}

	private static IllegalArgumentException unsupported(SqlTypeName type) {
		String message = "Unsupported SQL column type: " + type;
		return new IllegalArgumentException(message, new SQLFeatureNotSupportedException(message, "0A000"));
	}

	/**
	 * Parses a type name string to a ConvexType.
	 *
	 * @param name Type name (case-insensitive)
	 * @return The ConvexType
	 * @throws IllegalArgumentException if unknown type
	 */
	public static ConvexType fromName(String name) {
		return switch (name.toUpperCase()) {
			case "BIGINT", "LONG" -> BIGINT;
			case "INTEGER", "INT", "SMALLINT", "TINYINT" -> INTEGER;
			case "DECIMAL", "NUMERIC", "DEC" -> DECIMAL;
			case "DOUBLE", "FLOAT", "REAL" -> DOUBLE;
			case "CHAR", "CHARACTER" -> CHAR;
			case "VARCHAR", "STRING", "TEXT" -> VARCHAR;
			case "BOOLEAN", "BOOL" -> BOOLEAN;
			case "VARBINARY", "BYTES" -> VARBINARY;
			case "BINARY", "BLOB" -> BLOB;
			case "DATE" -> DATE;
			case "TIMESTAMP", "DATETIME" -> TIMESTAMP;
			case "JSON", "MAP", "OBJECT" -> JSON;
			case "ANY", "VARIANT", "DYNAMIC" -> ANY;
			default -> throw new IllegalArgumentException("Unknown type: " + name);
		};
	}
}
