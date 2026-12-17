package org.apache.calcite.runtime;

/**
 * Exposes the resource method name of a Calcite {@link Resources.Element}
 * so callers can classify Calcite errors structurally without matching
 * formatted English messages.
 *
 * <p>Must live in {@code org.apache.calcite.runtime} to access the protected
 * {@code method} field on {@link Resources.Element}.</p>
 */
public final class CalciteResourceKey {
	private CalciteResourceKey() {}

	/**
	 * Returns the {@link CalciteResource} interface method name for the given
	 * resource element, or {@code null} if unavailable.
	 */
	public static String methodName(Resources.Element element) {
		return (element == null || element.method == null) ? null : element.method.getName();
	}
}
