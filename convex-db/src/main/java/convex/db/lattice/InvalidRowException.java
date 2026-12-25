package convex.db.lattice;

/** A row cannot be interpreted under the standard table's current definition. */
public final class InvalidRowException extends IllegalArgumentException {
	private static final long serialVersionUID = 1L;
	private final boolean outOfRange;

	InvalidRowException(String message) {
		this(message, false);
	}

	InvalidRowException(String message, boolean outOfRange) {
		super(message);
		this.outOfRange = outOfRange;
	}

	public boolean isOutOfRange() { return outOfRange; }
}
