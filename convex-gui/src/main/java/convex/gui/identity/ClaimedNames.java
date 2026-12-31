package convex.gui.identity;

import java.util.Objects;
import java.util.function.UnaryOperator;

import convex.core.data.AString;
import convex.gui.utils.UpdateTrigger;

/**
 * The names a context, such as a node, knows identities to claim for themselves.
 *
 * @param names Gives the name claimed by a canonical DID, or null if none is known.
 *        Called on any thread
 * @param changes Signals when a claimed name may have changed
 */
public record ClaimedNames(UnaryOperator<AString> names, UpdateTrigger changes) {

	/** For a context that knows of none */
	public static final ClaimedNames NONE=new ClaimedNames(did->null, UpdateTrigger.any());

	public ClaimedNames {
		Objects.requireNonNull(names);
		Objects.requireNonNull(changes);
	}

	/**
	 * Gets the name an identity claims
	 * @param did Canonical DID
	 * @return Name as received, or null if none is known
	 */
	public AString name(AString did) {
		return names.apply(did);
	}
}
