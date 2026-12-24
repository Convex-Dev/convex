package convex.node;

import java.util.Objects;
import java.util.function.Predicate;

import convex.core.data.AccountKey;

/**
 * Access decisions for one {@link LatticePropagator}. Except for the initial
 * {@link #shouldAuthenticate} decision, the group supplies the key
 * proved on the connection, or {@code null} when no key has been proved. A service
 * can check that key against a current membership set or an authenticated
 * {@link convex.auth.did.DIDKeyAuthorizer} snapshot.
 *
 * <p>Decisions may run concurrently on dispatch, verification, data serving and
 * publication threads. They must be quick, non-blocking and safe to repeat.
 * A local failure denies that operation and is reported through
 * {@link LatticePropagator#nextFailure()}. Access rules provide no encryption.</p>
 */
@FunctionalInterface
public interface LatticeGroupPolicy {

	/** Public reads and pushes, updates to existing routes, no automatic challenge back. */
	LatticeGroupPolicy DEFAULT=key -> true;

	/** As DEFAULT, also challenge back any node that names this group's key. */
	LatticeGroupPolicy PUBLIC=DEFAULT.withAuthentication(key -> true);

	/** Refuse all pushes. Queries, outbound updates and explicit pulls are unchanged. */
	LatticeGroupPolicy READ_ONLY=key -> false;

	/** No automatic authentication, reads, broadcasts or pushes. */
	LatticeGroupPolicy CLOSED=READ_ONLY.withRead(key -> false).withUpdates(key -> false);

	/**
	 * Challenge prospective members and permit all three operations only for
	 * current members who have proved their key.
	 * @param member predicate called only with non-null keys
	 * @return a policy consulting the predicate at each decision
	 */
	static LatticeGroupPolicy members(Predicate<AccountKey> member) {
		Objects.requireNonNull(member);
		Predicate<AccountKey> allowed=key -> key!=null && member.test(key);
		return new GroupRules(allowed,allowed,allowed,allowed);
	}

	/** Should the group challenge this claimed key back to establish its identity? */
	default boolean shouldAuthenticate(AccountKey claimedKey) { return false; }

	/** May this connection query the announced view and request cells by hash? */
	default boolean allowsRead(AccountKey key) { return true; }

	/** May an eligible route receive automatic root and delta broadcasts? */
	default boolean allowsUpdates(AccountKey key) { return true; }

	/**
	 * May this sender push a lattice value over a connection opened by either side?
	 * Checked before acquisition and again before delivery to the host.
	 *
	 * @param key authenticated remote transport key, or null for an unverified sender
	 * @return true to let the host's applications consider the value
	 */
	boolean allowsPush(AccountKey key);

	/** Keep repeated overrides flat, including when a service refreshes a rule. */
	private GroupRules rules() {
		if (this instanceof GroupRules r) return r;
		return new GroupRules(this::shouldAuthenticate,this::allowsRead,this::allowsUpdates,this::allowsPush);
	}

	/** Replace only the decision to challenge an incoming claimant. */
	default LatticeGroupPolicy withAuthentication(Predicate<AccountKey> authenticate) {
		GroupRules r=rules();
		return new GroupRules(authenticate,r.read(),r.updates(),r.push());
	}

	/** Replace only the read decision. */
	default LatticeGroupPolicy withRead(Predicate<AccountKey> read) {
		GroupRules r=rules();
		return new GroupRules(r.authenticate(),read,r.updates(),r.push());
	}

	/** Replace only the broadcast decision. */
	default LatticeGroupPolicy withUpdates(Predicate<AccountKey> updates) {
		GroupRules r=rules();
		return new GroupRules(r.authenticate(),r.read(),updates,r.push());
	}

	/** Replace only the push decision. */
	default LatticeGroupPolicy withPush(Predicate<AccountKey> push) {
		GroupRules r=rules();
		return new GroupRules(r.authenticate(),r.read(),r.updates(),push);
	}
}

record GroupRules(Predicate<AccountKey> authenticate,Predicate<AccountKey> read,
		Predicate<AccountKey> updates,Predicate<AccountKey> push) implements LatticeGroupPolicy {
	GroupRules {
		Objects.requireNonNull(authenticate);
		Objects.requireNonNull(read);
		Objects.requireNonNull(updates);
		Objects.requireNonNull(push);
	}

	@Override public boolean shouldAuthenticate(AccountKey key) { return authenticate.test(key); }
	@Override public boolean allowsRead(AccountKey key) { return read.test(key); }
	@Override public boolean allowsUpdates(AccountKey key) { return updates.test(key); }
	@Override public boolean allowsPush(AccountKey key) { return push.test(key); }
}
