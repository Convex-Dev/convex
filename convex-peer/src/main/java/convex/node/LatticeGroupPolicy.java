package convex.node;

import java.util.function.Predicate;

import convex.core.data.AccountKey;

/**
 * Access decisions for one {@link LatticePropagator}. The group supplies the key
 * proved on the connection, or {@code null} when no key has been proved. A service
 * can check that key against a current membership set or an authenticated
 * {@link convex.auth.did.DIDKeyAuthorizer} snapshot.
 *
 * <p>Decisions run on the group's inbound dispatcher and may be repeated for the
 * same message. They must be quick and non-blocking. A local failure refuses the
 * push and is reported through {@link LatticePropagator#nextFailure()}.</p>
 */
@FunctionalInterface
public interface LatticeGroupPolicy {

	/** Accept pushes subject to the usual protocol checks and application merge rules. */
	LatticeGroupPolicy DEFAULT=key -> true;

	/** Refuse all pushes. Queries, outbound updates and explicit pulls are unchanged. */
	LatticeGroupPolicy READ_ONLY=key -> false;

	/**
	 * May this sender push a lattice value over a connection opened by either side?
	 * Checked before acquisition and again before delivery to the host.
	 *
	 * @param key authenticated remote transport key, or null for an unverified sender
	 * @return true to let the host's applications consider the value
	 */
	boolean allowsPush(AccountKey key);

	/**
	 * Returns a policy with the push decision replaced.
	 *
	 * @param push predicate accepting a transport key or null
	 * @return policy using the supplied decision
	 */
	default LatticeGroupPolicy withPush(Predicate<AccountKey> push) {
		return push::test;
	}
}
