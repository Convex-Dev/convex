package convex.social;

import java.util.function.Function;
import java.util.function.LongSupplier;

import convex.auth.did.DID;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.SignedData;
import convex.core.lang.RT;
import convex.lattice.AMapComponent;
import convex.lattice.LatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;

/** The sections currently known for one owner. An absent declaration means unknown. */
public final class SocialUser extends AMapComponent<Keyword,ACell,Index<Keyword,ACell>>
		implements TransactionalComponent<Index<Keyword,ACell>,SocialUser> {
	private final SocialLattice.User rule;
	private final Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer;
	private final LongSupplier clock;

	SocialUser(AForkableCursor<Index<Keyword,ACell>> cursor,SocialLattice.User rule,
			Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer,LongSupplier clock) {
		super(cursor);
		this.rule=rule;
		this.signer=signer;
		this.clock=clock;
	}

	public PublicFeed feed() {
		return new PublicFeed(entry(SocialLattice.KEY_FEED),rule.owner,rule.authority,signer,clock);
	}

	public Follows follows() { return new Follows(edit(Declaration.Kind.FOLLOWING)); }
	public Profile profile() { return new Profile(edit(Declaration.Kind.PROFILE)); }

	private <T extends ACell> AForkableCursor<T> edit(Declaration.Kind kind) {
		return new Declaration(kind,rule.owner,rule.authority).edit(entry(kind.key),signer,clock);
	}

	/** Direct did:key owners only. Hosted identities have a controller, not a key of their own. */
	public AccountKey getOwnerKey() { return DID.keyFromDID(rule.owner); }
	public AString getOwnerDID() { return rule.owner; }

	@Override protected Index<Keyword,ACell> createContainer() { return rule.zero(); }
	@Override protected Index<Keyword,ACell> requireMap(ACell stored) {
		Index<Keyword,ACell> sections=RT.ensureIndex(stored);
		if (stored!=null && sections==null) throw new IllegalStateException("Expected an index of social declarations");
		return sections;
	}

	@Override public Index<Keyword,ACell> merge(ACell incoming) {
		var next=RT.<Keyword,ACell>ensureIndex(incoming);
		return next==null?get():storage.updateAndGet(held -> rule.merge(held,next));
	}

	@Override protected Index<Keyword,ACell> mergeAtPath(ACell value,ACell... path) {
		return merge(LatticeComponent.reduce(rule,value,path));
	}

	@Override protected Index<Keyword,ACell> reconcile(Index<Keyword,ACell> own,Index<Keyword,ACell> other) {
		return rule.merge(other,own);
	}

	@Override public SocialUser fork() { return rebind(storage.fork()); }
	@Override public SocialUser snapshot() { return rebind(storage.snapshot()); }
	@Override public SocialUser rebind(AForkableCursor<Index<Keyword,ACell>> cursor) {
		return new SocialUser(cursor,rule,signer,clock);
	}
}
