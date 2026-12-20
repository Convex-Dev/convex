package convex.lattice;

import java.util.Objects;
import java.util.function.BinaryOperator;
import java.util.function.Predicate;

import convex.core.data.ACell;

/**
 * Admission and incoming delivery for an unsigned payload. Local publication
 * has its own three-way reconciliation function. No zero or child paths are
 * required at a signed boundary.
 *
 * @param <V> Unsigned payload
 */
public interface PayloadMerge<V extends ACell> {
	/** Checks a payload before accepting an envelope or signing a local value.
	 * This must suffice for admission of the first envelope at an empty slot. */
	boolean checkForeign(V value);

	/** Merges a delivery into the working value, which may be absent. */
	V merge(V own,V other);

	/** Bind pure, retryable functions once for all owners using the same payload. */
	static <V extends ACell> PayloadMerge<V> of(Predicate<V> accepts,BinaryOperator<V> delivery) {
		Objects.requireNonNull(accepts);
		Objects.requireNonNull(delivery);
		return new PayloadMerge<>() {
			@Override public boolean checkForeign(V value) { return accepts.test(value); }
			@Override public V merge(V own,V other) { return delivery.apply(own,other); }
		};
	}
}
