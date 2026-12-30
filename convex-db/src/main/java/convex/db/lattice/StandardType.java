package convex.db.lattice;

import java.util.Comparator;
import java.util.Locale;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;

/** Built-in logical column types. Other providers can supply their own ColumnType. */
public enum StandardType implements TableView.ColumnType {
	BIGINT, INTEGER, DECIMAL, DOUBLE, CHAR, VARCHAR, BOOLEAN, VARBINARY, BLOB,
	TIMESTAMP, DATE, JSON, ANY;

	@Override public String typeName() { return name(); }

	/** Resolve a standard identifier or one of its historical aliases. */
	public static StandardType fromName(String name) {
		return switch (name.toUpperCase(Locale.ROOT)) {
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

	/** Ascending order of non-null values, or null if no stored ordering is defined. */
	public static Comparator<ACell> orderFor(String typeName) {
		StandardType type;
		try {
			type = valueOf(typeName);
		} catch (IllegalArgumentException unknown) {
			return null;
		}
		return switch (type) {
			case BIGINT, INTEGER, DATE, TIMESTAMP -> (a, b) -> ((AInteger) a).compareTo((AInteger) b);
			case CHAR, VARCHAR -> Comparator.comparing(ACell::toString);
			case BOOLEAN -> (a, b) -> ((CVMBool) a).compareTo((CVMBool) b);
			case BLOB, VARBINARY -> (a, b) -> ((ABlob) a).compareTo((ABlob) b);
			default -> null;
		};
	}
}
