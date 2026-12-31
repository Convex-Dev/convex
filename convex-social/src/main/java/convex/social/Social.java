package convex.social;

import java.util.Objects;
import java.util.function.Supplier;

import convex.auth.did.DID;
import convex.auth.did.DIDKey;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.AMapComponent;
import convex.lattice.LatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;

/**
 * Public social graph. Each DID has independently signed declarations. The
 * application supplies a resolver, a signer for local owners and a clock.
 * Incoming declarations are always relayed intact, even on an authoring node.
 */
public final class Social extends AMapComponent<ACell,Index<Keyword,ACell>,AHashMap<ACell,Index<Keyword,ACell>>>
		implements TransactionalComponent<AHashMap<ACell,Index<Keyword,ACell>>,Social> {
	public static final Keyword KEY_SOCIAL=Keyword.intern("social");
	public static final SocialLattice SOCIAL_LATTICE=ownerLattice(DIDKeyAuthorizer.CONVEX);

	/** Signs events and declarations for an exact DID. Return null for an unavailable owner. */
	@FunctionalInterface
	public interface Signer {
		SignedData<AHashMap<Keyword,ACell>> sign(AString owner,AHashMap<Keyword,ACell> value);
	}

	private final SocialLattice rule;
	private final Signer signer;
	private final Supplier<CVMLong> clock;

	public static boolean isOwnerDID(AString did) {
		return DID.isCanonicalBase(did) && (!did.startsWith("did:key:") || DIDKey.controllerKey(did)!=null);
	}

	public static SocialLattice ownerLattice(DIDKeyAuthorizer authority) {
		return new SocialLattice(authority);
	}

	private Social(AForkableCursor<AHashMap<ACell,Index<Keyword,ACell>>> cursor,SocialLattice rule,
			Signer signer,Supplier<CVMLong> clock) {
		super(cursor);
		this.rule=rule;
		this.signer=signer;
		this.clock=Objects.requireNonNull(clock);
	}

	public static Social create(AKeyPair keyPair) {
		return create((owner,value) -> keyPair.signData(value),Utils::getCurrentTimestampCell);
	}

	public static Social create(Signer signer,Supplier<CVMLong> clock) {
		return create(DIDKeyAuthorizer.CONVEX,signer,clock);
	}

	public static Social create(DIDKeyAuthorizer authority,Signer signer,Supplier<CVMLong> clock) {
		return connect(Cursors.root(Maps.empty()),authority,signer,clock);
	}

	public static Social connect(AForkableCursor<AHashMap<ACell,Index<Keyword,ACell>>> cursor) {
		return connect(cursor,DIDKeyAuthorizer.CONVEX,null,Utils::getCurrentTimestampCell);
	}

	/** Bind trusted storage. Callbacks must support concurrent use and atomic retries. */
	public static Social connect(AForkableCursor<AHashMap<ACell,Index<Keyword,ACell>>> cursor,
			DIDKeyAuthorizer authority,Signer signer,Supplier<CVMLong> clock) {
		return new Social(cursor,ownerLattice(authority),signer,clock);
	}

	public SocialLattice getLattice() { return rule; }

	public SocialUser user(AString did) {
		if (!isOwnerDID(did)) throw new IllegalArgumentException("Unsupported social owner DID");
		return new SocialUser(entry(did),new SocialLattice.User(did,rule.authority),
			signer==null?null:value -> signer.sign(did,value),() -> clock.get().longValue());
	}

	public SocialUser user(AccountKey key) { return user(DID.forKey(key)); }

	@Override protected AHashMap<ACell,Index<Keyword,ACell>> createContainer() { return rule.zero(); }
	@Override protected AHashMap<ACell,Index<Keyword,ACell>> requireMap(ACell stored) {
		AHashMap<ACell,Index<Keyword,ACell>> graph=RT.ensureHashMap(stored);
		if (stored!=null && graph==null) throw new IllegalStateException("Expected a social graph map");
		return graph;
	}

	@Override public AHashMap<ACell,Index<Keyword,ACell>> merge(ACell incoming) {
		var next=RT.<ACell,Index<Keyword,ACell>>ensureHashMap(incoming);
		return next==null?get():storage.updateAndGet(held -> rule.merge(held,next));
	}

	@Override protected AHashMap<ACell,Index<Keyword,ACell>> mergeAtPath(ACell value,ACell... path) {
		return merge(LatticeComponent.reduce(rule,value,path));
	}

	@Override protected AHashMap<ACell,Index<Keyword,ACell>> reconcile(AHashMap<ACell,Index<Keyword,ACell>> own,
			AHashMap<ACell,Index<Keyword,ACell>> other) {
		return rule.merge(other,own);
	}

	@Override public Social fork() { return rebind(storage.fork()); }
	@Override public Social snapshot() { return rebind(storage.snapshot()); }
	@Override public Social rebind(AForkableCursor<AHashMap<ACell,Index<Keyword,ACell>>> cursor) {
		return new Social(cursor,rule,signer,clock);
	}
}
