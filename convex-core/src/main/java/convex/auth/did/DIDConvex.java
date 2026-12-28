package convex.auth.did;

import static convex.auth.did.DIDDocuments.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import convex.core.crypto.util.Multikey;
import convex.core.cvm.AccountStatus;
import convex.core.cvm.Address;
import convex.core.cvm.Context;
import convex.core.cvm.State;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Symbol;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.core.util.Utils;

/**
 * Account and CNS resolution under <a href="https://docs.convex.world/docs/cad/did">CAD043</a>.
 * Each lookup uses a single authenticated state supplied by the application. The
 * caller chooses the network, freshness policy and which CNS paths to trust.
 */
public final class DIDConvex {
	private static final String PREFIX="did:convex:";
	private static final Symbol REGISTRY=Symbol.intern("convex.did");
	private static final Symbol READ_RECORD=Symbol.intern("read-record");
	private static final AString DID_CONTEXT=Strings.intern("https://www.w3.org/ns/did/v1");
	private static final AString MULTIKEY_CONTEXT=Strings.intern("https://w3id.org/security/multikey/v1");
	private static final AString MULTIKEY=Strings.intern("Multikey");
	private static final AString ALSO_KNOWN_AS=Strings.intern("alsoKnownAs");

	private DIDConvex() {}

	// Resolve the operator's selected names before entering a merge or checking a signature.
	static Map<AString,AVector<AccountKey>> bindings(State state,Iterable<AString> names) {
		Map<AString,AVector<AccountKey>> keys=new HashMap<>();
		for (AString did:names) {
			AMap<AString,ACell> document=resolve(state,did).getDocument();
			if (document!=null) keys.put(did,authenticationKeys(document));
		}
		return Map.copyOf(keys);
	}

	/** Resolves afresh on each call. Supply a local snapshot, e.g. a peer's consensus state. */
	public static DIDResolver resolver(Supplier<State> source) {
		return did -> {
			try {
				return CompletableFuture.completedFuture(resolve(source.get(),did));
			} catch (Throwable e) {
				Utils.checkRequestFailure(e);
				return CompletableFuture.completedFuture(DIDResolution.error(DIDResolution.INTERNAL_ERROR,"State unavailable"));
			}
		};
	}

	/** Resolves a canonical native DID. A numeric identifier has one decimal spelling. */
	public static DIDResolution resolve(State state,AString did) {
		if (!DID.isCanonicalBase(did) || !did.toString().startsWith(PREFIX)) {
			return DIDResolution.error(DIDResolution.INVALID_DID,"Expected a canonical did:convex");
		}
		return lookup(state,did.toString().substring(PREFIX.length()),did);
	}

	/** Decimal only. General CVM address syntax also accepts hex, signs and whitespace. */
	static Address accountAddress(String id) {
		if (!decimal(id) || (id.length()>1 && id.charAt(0)=='0')) return null;
		return Address.parse(id);
	}

	private static boolean decimal(String id) {
		if (id.isEmpty()) return false;
		for (int i=0;i<id.length();i++) {
			char c=id.charAt(i);
			if (c<'0' || c>'9') return false;
		}
		return true;
	}

	/** Presents a Convex subject under the DID of a peer's did:web route. */
	public static DIDResolution resolveWeb(State state,String identifier,AString did) {
		if (identifier==null || !DID.isCanonicalBase(did) || !did.toString().startsWith("did:web:")
				|| !did.toString().endsWith(":"+identifier) || !DID.isCanonicalBase(Strings.create(PREFIX+identifier))) {
			return DIDResolution.error(DIDResolution.INVALID_DID,"Invalid identifier");
		}
		return lookup(state,identifier,did);
	}

	private static DIDResolution lookup(State state,String identifier,AString did) {
		if (state==null) return DIDResolution.error(DIDResolution.INTERNAL_ERROR,"State unavailable");
		try {
			if (decimal(identifier)) {
				Address address=accountAddress(identifier);
				if (address==null) return DIDResolution.error(DIDResolution.INVALID_DID,"Invalid account number");
				return account(state,address,did,did);
			}
			Symbol name=Symbol.create(identifier);
			if (name==null || identifier.startsWith(".") || identifier.endsWith(".") || identifier.contains("..")) {
				return DIDResolution.error(DIDResolution.INVALID_DID,"Invalid CNS name");
			}
			AVector<ACell> record=state.lookupCNSRecord(name);
			if (record==null) return DIDResolution.error(DIDResolution.NOT_FOUND,"No CNS record");
			if (record.count()!=4) return invalid("Malformed CNS record");
			AString controller=record.get(1) instanceof Address a?accountDID(a):did;
			ACell value=record.get(0);
			if (value instanceof Address a) return account(state,a,did,controller);
			if (value instanceof AVector<?> scoped) return registry(state,scoped,Strings.create(PREFIX+identifier),did,controller);
			return invalid("CNS value is not a DID subject");
		} catch (Throwable e) {
			Utils.checkRequestFailure(e);
			return DIDResolution.error(DIDResolution.INTERNAL_ERROR,"DID lookup failed");
		}
	}

	private static DIDResolution invalid(String reason) {
		return DIDResolution.error(DIDResolution.INVALID_DID_DOCUMENT,reason);
	}

	private static AString accountDID(Address a) {
		return Strings.create(PREFIX+a.longValue());
	}

	private static DIDResolution account(State state,Address address,AString did,AString controller) {
		AccountStatus account=state.getAccount(address);
		if (account==null) return DIDResolution.error(DIDResolution.NOT_FOUND,"Account does not exist");
		AMap<AString,ACell> doc=Maps.of(CONTEXT,DID_CONTEXT,ID,did,CONTROLLER,controller,
			ALSO_KNOWN_AS,Vectors.of(accountDID(address)));
		AccountKey key=account.getAccountKey();
		return DIDResolution.of(key==null?doc:withKey(doc,did,key,Map.of()),null);
	}

	/** A peer's own document has no account alias. */
	public static AMap<AString,ACell> peerDocument(AString did,AccountKey key) {
		return withKey(Maps.of(CONTEXT,DID_CONTEXT,ID,did,CONTROLLER,did),did,key,Map.of());
	}

	private static DIDResolution registry(State state,AVector<?> target,AString nativeID,AString did,AString controller) {
		if (target.count()!=2 || !(target.get(0) instanceof Address actor)
				|| !(target.get(1) instanceof CVMLong id) || id.longValue()<=0
				|| !actor.equals(state.lookupCNS(REGISTRY))) return invalid("Unsupported DID registry reference");
		Context ctx=Context.create(state).actorCall(target,0,READ_RECORD);
		if (ctx.isExceptional()) return invalid("DID registry read failed");
		ACell result=ctx.getResult();
		if (result==null) return DIDResolution.error(DIDResolution.NOT_FOUND,"No DID record");
		if (!(result instanceof AVector<?> record) || record.count()!=5
				|| !(record.get(2) instanceof CVMLong created) || !(record.get(3) instanceof CVMLong updated)) {
			return invalid("Malformed DID record");
		}
		boolean deactivated=record.get(0)==null;
		AMap<AString,ACell> metadata=Maps.of("created",timestamp(created),"updated",timestamp(updated),"deactivated",deactivated);
		if (deactivated) return DIDResolution.deactivated(metadata);
		if (!(record.get(0) instanceof AString stored)) return invalid("Invalid DID document");
		AMap<AString,ACell> doc;
		try {
			doc=stored.toString().isBlank()?Maps.empty():RT.ensureMap(JSON.parse(stored));
		} catch (RuntimeException e) {
			return invalid("Invalid JSON");
		}
		if (doc==null) return invalid("Expected a JSON object");
		if (!nativeID.equals(did)) {
			// Relative ids can collide with native absolute ids before the base changes.
			String nativeError=problem(doc.assoc(ID,nativeID));
			if (nativeError!=null) return invalid(nativeError);
			doc=presentMethods(doc,nativeID,did);
		}
		doc=doc.assoc(ID,did).assoc(CONTROLLER,controller);
		AVector<ACell> contexts=items(doc.get(CONTEXT));
		if (contexts.isEmpty()) doc=doc.assoc(CONTEXT,DID_CONTEXT);
		else if (!DID_CONTEXT.equals(contexts.get(0))) doc=doc.assoc(CONTEXT,Vectors.<ACell>of(DID_CONTEXT).concat(contexts));

		// A method only grants signing authority through authentication. An account
		// and a stored declaration can independently authorise the same key.
		if (record.get(4)!=null) {
			if (!(record.get(4) instanceof ASet<?> accounts)) return invalid("Malformed authorised accounts");
			var declared=declaredMethods(doc,did);
			Set<AccountKey> keys=new HashSet<>(authenticationKeys(doc,did,declared));
			for (ACell member:accounts) {
				if (!(member instanceof Address address)) return invalid("Invalid authorised account");
				AccountStatus account=state.getAccount(address);
				if (account==null) return invalid("Missing authorised account");
				AccountKey key=account.getAccountKey();
				if (key!=null && keys.add(key)) doc=withKey(doc,did,key,declared);
			}
		}
		String error=problem(doc);
		return error==null?DIDResolution.of(doc,metadata):invalid(error);
	}

	private static AMap<AString,ACell> withKey(AMap<AString,ACell> doc,AString did,AccountKey key,
			Map<String,AMap<AString,ACell>> declared) {
		AString encoded=Multikey.encodePublicKey(key);
		AString ref=did.append("#").append(encoded);
		// A stored key may already serve another purpose. Only reuse the exact
		// self-controlled Multikey. A conflicting id fails the final duplicate check.
		var existing=declared.get(ref.toString());
		if (existing==null || !did.equals(existing.get(CONTROLLER)) || !MULTIKEY.equals(existing.get(TYPE))
				|| !encoded.equals(existing.get(PUBLIC_KEY_MULTIBASE))) {
			AMap<AString,ACell> method=Maps.of(ID,ref,TYPE,MULTIKEY,CONTROLLER,did,PUBLIC_KEY_MULTIBASE,encoded);
			doc=doc.assoc(VERIFICATION_METHOD,items(doc.get(VERIFICATION_METHOD)).conj(method));
		}
		AVector<ACell> contexts=items(doc.get(CONTEXT));
		if (!contexts.contains(MULTIKEY_CONTEXT)) doc=doc.assoc(CONTEXT,contexts.conj(MULTIKEY_CONTEXT));
		return doc.assoc(AUTHENTICATION,items(doc.get(AUTHENTICATION)).conj(ref));
	}

	private static String timestamp(CVMLong millis) {
		return Instant.ofEpochMilli(millis.longValue()).truncatedTo(ChronoUnit.SECONDS).toString();
	}
}
