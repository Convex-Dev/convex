package convex.auth.did;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import convex.auth.keri.CESR;
import convex.auth.keri.KEL;
import convex.auth.keri.KELSource;
import convex.auth.keri.KeyState;
import convex.core.crypto.util.Multikey;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.util.Utils;

/**
 * Resolves {@code did:keri} DIDs from key event logs that a {@link KELSource} provides,
 * validating each log as CAD043 specifies.
 *
 * @see <a href="https://docs.convex.world/docs/cad/did">CAD043: Decentralised Identity</a>
 * @see <a href="https://identity.foundation/keri/did_methods/">The did:keri Method</a>
 */
public class DIDKERIResolver implements DIDResolver {

	private static final String PREFIX="did:keri:";
	private static final AString DID_CONTEXT=Strings.intern("https://www.w3.org/ns/did/v1.1");
	private static final AString MULTIKEY=Strings.intern("Multikey");
	private static final AString KEY_STATE=Strings.intern("keyState");

	private final KELSource source;

	/**
	 * @param source where key event logs are fetched from
	 */
	public DIDKERIResolver(KELSource source) {
		if (source==null) throw new IllegalArgumentException("A did:keri resolver needs a key event log source");
		this.source=source;
	}

	@Override
	public CompletableFuture<DIDResolution> resolve(AString did) {
		AString prefix=prefix(did);
		if (prefix==null) {
			return CompletableFuture.completedFuture(DIDResolution.error(DIDResolution.INVALID_DID,
				"Not a did:keri DID: "+did));
		}
		CompletableFuture<Blob> fetched;
		try {
			fetched=source.fetch(prefix);
		} catch (RuntimeException e) {
			fetched=CompletableFuture.failedFuture(e);
		}
		if (fetched==null) fetched=CompletableFuture.failedFuture(new NullPointerException("Source returned no future"));
		return fetched.handle((kel,error) -> {
			if (error!=null) {
				Throwable cause=(error instanceof CompletionException && error.getCause()!=null)?error.getCause():error;
				return DIDResolution.error(DIDResolution.INTERNAL_ERROR,"Fetching the key event log failed: "+cause.getMessage());
			}
			if (kel==null) return DIDResolution.error(DIDResolution.NOT_FOUND,"No key event log for "+prefix);
			return read(did,prefix,kel);
		});
	}

	/** Resolves a DID from its fetched key event log. */
	static DIDResolution read(AString did, AString prefix, Blob kel) {
		KeyState state;
		try {
			state=KEL.validate(prefix,kel);
		} catch (IllegalArgumentException e) {
			return DIDResolution.error(DIDResolution.INVALID_DID_DOCUMENT,"Invalid key event log: "+e.getMessage());
		} catch (Throwable t) {
			// Fallback for input that defeats the explicit checks, such as JSON nested deeply enough to overflow the stack
			Utils.checkRequestFailure(t);
			return DIDResolution.error(DIDResolution.INVALID_DID_DOCUMENT,"Unreadable key event log: "+t);
		}
		return DIDResolution.of(document(did,state),Maps.of(KEY_STATE,state.toMap()));
	}

	/**
	 * The identifier prefix of a {@code did:keri} DID.
	 *
	 * @param did DID
	 * @return prefix in CESR text, or null if {@code did} is not a {@code did:keri} DID
	 *         with a supported prefix
	 */
	public static AString prefix(AString did) {
		if (did==null) return null;
		String text=did.toString();
		if (!text.startsWith(PREFIX)) return null;
		AString prefix=Strings.create(text.substring(PREFIX.length()));
		try {
			if (CESR.hasCode(prefix,CESR.BLAKE3_256)) {
				CESR.decode(prefix,1,32);
			} else {
				CESR.decodeKey(prefix);
			}
		} catch (IllegalArgumentException e) {
			return null;
		}
		return prefix;
	}

	/**
	 * The document a {@code did:keri} DID resolves to: one {@code Multikey} verification
	 * method for each current signing key, identified by the key in CESR text, and listed
	 * in the authentication, assertion, capability invocation and capability delegation
	 * relationships only when the signing threshold is 1.
	 *
	 * @param did the DID
	 * @param state validated key state of its identifier
	 * @return DID document
	 */
	public static AMap<AString,ACell> document(AString did, KeyState state) {
		AVector<ACell> methods=Vectors.empty();
		AVector<AString> references=Vectors.empty();
		AVector<AccountKey> keys=state.signingKeys();
		for (int i=0; i<keys.count(); i++) {
			AString methodID=did.append("#").append(state.keys().get(i));
			methods=methods.conj(Maps.of(
				DIDDocuments.ID,methodID,
				DIDDocuments.TYPE,MULTIKEY,
				DIDDocuments.CONTROLLER,did,
				DIDDocuments.PUBLIC_KEY_MULTIBASE,Multikey.encodePublicKey(keys.get(i))));
			references=references.conj(methodID);
		}
		AMap<AString,ACell> document=Maps.of(
			DIDDocuments.CONTEXT,Vectors.of(DID_CONTEXT),
			DIDDocuments.ID,did,
			DIDDocuments.VERIFICATION_METHOD,methods);
		if (state.threshold()==1) {
			document=document
				.assoc(DIDDocuments.AUTHENTICATION,references)
				.assoc(DIDDocuments.ASSERTION_METHOD,references)
				.assoc(DIDDocuments.CAPABILITY_INVOCATION,references)
				.assoc(DIDDocuments.CAPABILITY_DELEGATION,references);
		}
		return document;
	}
}
