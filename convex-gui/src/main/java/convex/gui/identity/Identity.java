package convex.gui.identity;

import java.util.concurrent.CompletableFuture;

import convex.auth.did.DID;
import convex.auth.did.DIDDocuments;
import convex.auth.did.DIDKey;
import convex.auth.did.DIDResolution;
import convex.auth.did.DIDResolver;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.data.AArrayBlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.gui.keys.KeyRing;

/**
 * An identity as the GUI shows and uses it: a canonical base DID, with the
 * result of resolving it once it has been resolved. A value, so resolving again
 * gives a new identity with the newer view.
 *
 * <p>A key is an identity with nothing to set up: its {@code did:key}, which
 * resolves without a network.
 *
 * @param did Canonical base DID
 * @param resolution Result of resolving the DID, or null if not yet resolved
 */
public record Identity(AString did, DIDResolution resolution) {

	/** What the user can do with an identity, given the keys in a key ring */
	public enum Status {
		/** The key ring holds an unlocked key the identity accepts */
		CAN_SIGN,
		/** The key ring holds a key the identity accepts, which is locked */
		LOCKED,
		/** Resolved, but the key ring holds no key the identity accepts */
		WATCH_ONLY,
		/** The identity has been deactivated */
		DEACTIVATED,
		/** Not resolved yet, or resolution failed */
		UNRESOLVED
	}

	public Identity {
		if (!DID.isCanonicalBase(did)) throw new IllegalArgumentException("Not a canonical DID: "+did);
	}

	/**
	 * Gets the identity of a key: its {@code did:key}, already resolved
	 * @param key Ed25519 public key
	 * @return Resolved identity accepting that key
	 */
	public static Identity forKey(AccountKey key) {
		AString did=DID.forKey(key);
		return new Identity(did, DIDKey.resolve(did));
	}

	/**
	 * Gets an identity that has not been resolved
	 * @param did Canonical base DID
	 * @return Unresolved identity
	 * @throws IllegalArgumentException If the DID is not canonical
	 */
	public static Identity of(AString did) {
		return new Identity(did, null);
	}

	/**
	 * Reads an identity from text a user entered
	 * @param text Base DID, with or without surrounding space
	 * @return Unresolved identity, or null if the text is not a base DID
	 */
	public static Identity parse(String text) {
		if (text==null) return null;
		text=text.trim();
		// A DID URL names a resource of an identity, not the identity
		if (text.matches(".*[/?#].*")) return null;
		try {
			// Through DID, so an equivalent spelling becomes the canonical one
			AString did=Strings.create(DID.fromString(text).toString());
			return DID.isCanonicalBase(did)?of(did):null;
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * Resolves this identity
	 * @param resolver Resolver for the DID's method
	 * @return Future completing with the identity as resolved, never failing
	 */
	public CompletableFuture<Identity> resolve(DIDResolver resolver) {
		return resolver.resolve(did).thenApply(r->new Identity(did, r));
	}

	/**
	 * @return The DID method, such as {@code key} or {@code web}
	 */
	public String method() {
		String text=did.toString();
		return text.substring(4, text.indexOf(':',4));
	}

	/**
	 * Gets the keys this identity accepts for signing, in the order its
	 * document gives them
	 * @return Keys, empty if the identity is unresolved or has none
	 */
	public AVector<AccountKey> keys() {
		AMap<AString,ACell> document=(resolution==null)?null:resolution.getDocument();
		if (document==null) return Vectors.empty();
		return DIDDocuments.authenticationKeys(document);
	}

	/**
	 * Finds a key ring entry this identity accepts for signing
	 * @param keyRing Key ring to search
	 * @return Wallet entry, unlocked if there is one, or null if there is none
	 */
	public AWalletEntry signer(KeyRing keyRing) {
		return keyRing.findAny(keys());
	}

	/**
	 * Gets what the user can do with this identity
	 * @param keyRing Key ring holding the user's keys
	 * @return Status of the identity for that key ring
	 */
	public Status status(KeyRing keyRing) {
		if (resolution==null) return Status.UNRESOLVED;
		if (resolution.isDeactivated()) return Status.DEACTIVATED;
		if (resolution.getDocument()==null) return Status.UNRESOLVED;
		AWalletEntry entry=signer(keyRing);
		if (entry==null) return Status.WATCH_ONLY;
		return entry.isLocked()?Status.LOCKED:Status.CAN_SIGN;
	}

	/**
	 * @return Why resolution failed, or null if it has not failed
	 */
	public String problem() {
		if ((resolution==null)||(resolution.getErrorType()==null)) return null;
		return resolution.toString();
	}

	/**
	 * Gets the data an identicon for this identity is drawn from: the key of a
	 * {@code did:key}, so a key and its identity look the same, and otherwise the
	 * DID, so the picture stays the same when the identity's keys change.
	 * @return Identicon data
	 */
	public AArrayBlob identiconData() {
		AccountKey key=DID.keyFromDID(did);
		return (key!=null)?key:did.getHash();
	}
}
