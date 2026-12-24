package convex.node;

import convex.core.data.ACell;
import convex.core.message.AConnection;

/**
 * Decides, by its sender, whether an inbound lattice value may reach the host.
 *
 * <p>Which values a host takes is its applications' decision, but an
 * application is not told who sent a value. A policy that depends on the
 * sender (only an admitted peer may write, nothing is taken from a port that
 * anyone may connect to) is set on the propagation group the sender's
 * connection belongs to. A refused value is not merged and the sender gets
 * the same error as for a rejected merge; it is checked before a missing
 * part of the value is fetched, and again before the merge.</p>
 *
 * <p>The callback runs on the propagation group's ordered inbound dispatcher.
 * It must return promptly. A failure counts as a refusal.</p>
 */
@FunctionalInterface
public interface InboundAdmission {

	/**
	 * Whether a value from this connection, delivered at this path, may be merged.
	 *
	 * @param connection physical source connection, or null for local delivery
	 * @param path path at which the value would be merged; do not mutate
	 * @return true to let the host's applications merge it
	 */
	boolean admits(AConnection connection,ACell[] path);
}
