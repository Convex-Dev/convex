package convex.auth.did;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import convex.core.cvm.AccountStatus;
import convex.core.cvm.Address;
import convex.core.cvm.State;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.util.Utils;

/**
 * Resolves whether an {@link AccountKey} is currently authorised for a DID.
 *
 * <p>This is the shared key-resolution seam for lattice owner checks and
 * signature protocols. Implementations are expected to be bound to an
 * authenticated resolver snapshot and must fail closed for unsupported or stale
 * identities. Signature verification remains a separate, cached operation on
 * {@code SignedData}; this predicate answers only the DID-to-key binding.</p>
 */
@FunctionalInterface
public interface DIDKeyAuthorizer {

	/** Returns true iff {@code key} is authorised for the canonical base DID. */
	boolean authorises(AString did, AccountKey key);

	/** Standard direct Ed25519 did:key only. Excludes Convex hosted identities. */
	DIDKeyAuthorizer STRICT = (did,key) -> {
		AccountKey expected=DID.keyFromDID(did);
		return expected!=null && expected.equals(key);
	};

	/**
	 * Default Convex binding for direct keys and hosted identities such as
	 * did:key:…:u:alice:g:scout. The root key can sign for each distinct subject.
	 * The signed data must bind the full subject DID. Apply permissions to that
	 * complete identifier. See {@link DIDKey#controllerKey}.
	 */
	DIDKeyAuthorizer CONVEX = (did,key) -> {
		AccountKey expected=DIDKey.controllerKey(did);
		return expected!=null && expected.equals(key);
	};

	/** Alias for the Convex default, retained for callers explicitly choosing hosted identities. */
	DIDKeyAuthorizer HOSTED = CONVEX;

	/**
	 * Resolves direct and hosted {@code did:key} plus canonical numeric {@code did:convex:N}
	 * against one authenticated CVM state snapshot.
	 */
	static DIDKeyAuthorizer forState(State state) {
		if (state==null) return CONVEX;
		return (did,key) -> {
			if (CONVEX.safeAuthorises(did,key)) return true;
			AccountKey accountKey=convexAccountKey(state,did);
			return accountKey!=null && accountKey.equals(key);
		};
	}

	/**
	 * As {@link #forState(State)}, also trusting the given CNS DIDs in this
	 * snapshot. Resolves them once, outside merges. Rebuild on a state change.
	 */
	static DIDKeyAuthorizer forState(State state,Iterable<AString> names) {
		var keys=DIDConvex.bindings(state,names);
		return forState(state).or((did,key) -> {
			var allowed=keys.get(did);
			return allowed!=null && allowed.contains(key);
		});
	}

	/**
	 * Builds an authoriser from authenticated {@code alsoKnownAs} aliases.
	 * A {@code did:key} alias authorises exactly the key encoded by that alias;
	 * aliases never rewrite or equate the subject DID itself.
	 *
	 * @deprecated An alias proves nothing by itself, and Convex's DID documents no
	 * longer list a key's {@code did:key} as one
	 * (<a href="https://docs.convex.world/docs/cad/did">CAD043</a>). Authorise the keys
	 * a DID document lists, read with {@link DIDDocuments#authenticationKeys} from a
	 * {@link DIDResolver} result.
	 */
	@Deprecated
	static DIDKeyAuthorizer fromAlsoKnownAs(
			Function<AString,? extends Iterable<AString>> aliases) {
		if (aliases==null) return (did,key) -> false;
		return (did,key) -> {
			if (did==null || key==null) return false;
			try {
				Iterable<AString> values=aliases.apply(did);
				if (values==null) return false;
				for (AString alias:values) {
					AccountKey aliasKey=DID.keyFromDID(alias);
					if (aliasKey!=null && aliasKey.equals(key)) return true;
				}
			} catch (Throwable t) {
				Utils.checkRequestFailure(t);
				return false;
			}
			return false;
		};
	}

	/** Composes two independent authenticated resolution mechanisms. */
	default DIDKeyAuthorizer or(DIDKeyAuthorizer other) {
		if (other==null) return this;
		return (did,key) -> safeAuthorises(did,key)||other.safeAuthorises(did,key);
	}

	/**
	 * Fail-closed invocation suitable for security boundaries: a check that fails counts
	 * as not authorised, unless the failure is of the JVM itself, which propagates.
	 */
	default boolean safeAuthorises(AString did, AccountKey key) {
		try {
			return DID.isCanonicalBase(did) && key!=null && authorises(did,key);
		} catch (Throwable t) {
			Utils.checkRequestFailure(t);
			return false;
		}
	}

	/**
	 * Returns a bounded LRU cache around an immutable/snapshot resolver.
	 * Do not wrap a live rotating resolver without replacing the cache when its
	 * authenticated version changes.
	 */
	static DIDKeyAuthorizer cached(DIDKeyAuthorizer delegate, int maxEntries) {
		if (delegate==null) throw new IllegalArgumentException("Delegate must not be null");
		if (maxEntries<=0) throw new IllegalArgumentException("Cache size must be positive");
		record Binding(AString did,AccountKey key) {}
		Map<Binding,Boolean> cache=new LinkedHashMap<>(16,0.75f,true) {
			private static final long serialVersionUID=1L;
			@Override protected boolean removeEldestEntry(Map.Entry<Binding,Boolean> eldest) {
				return size()>maxEntries;
			}
		};
		return (did,key) -> {
			Binding binding=new Binding(did,key);
			synchronized (cache) {
				Boolean known=cache.get(binding);
				if (known!=null) return known;
			}
			boolean authorised=delegate.safeAuthorises(did,key);
			synchronized (cache) {
				cache.put(binding,authorised);
			}
			return authorised;
		};
	}

	/** Adapter for {@link convex.lattice.LatticeContext#withOwnerVerifier}. */
	default boolean verifiesOwner(ACell owner, AccountKey key) {
		return (owner instanceof AString did) && safeAuthorises(did,key);
	}

	static AccountKey convexAccountKey(State state, AString did) {
		if (!DID.isCanonicalBase(did)) return null;
		String s=did.toString();
		if (!s.startsWith("did:convex:")) return null;
		try {
			Address address=DIDConvex.accountAddress(s.substring("did:convex:".length()));
			if (address==null) return null;
			AccountStatus account=state.getAccount(address);
			return (account==null)?null:account.getAccountKey();
		} catch (Exception e) {
			return null;
		}
	}
}
