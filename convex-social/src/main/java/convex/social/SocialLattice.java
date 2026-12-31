package convex.social;

import java.util.Objects;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.lattice.ALattice;
import convex.lattice.generic.AUnionLattice;

/**
 * Routing by exact DID, then by section. Each leaf is a complete declaration.
 * Containers convey no authority. Missing owners and sections convey no deletion.
 */
public final class SocialLattice extends AUnionLattice<ACell,Index<Keyword,ACell>,AHashMap<ACell,Index<Keyword,ACell>>> {
	public static final Keyword KEY_FEED=Keyword.intern("feed");
	public static final Keyword KEY_PROFILE=Keyword.intern("profile");
	public static final Keyword KEY_FOLLOWING=Keyword.intern("following");
	public static final Keyword KEY_FOLLOWS=Keyword.intern("follows");

	final DIDKeyAuthorizer authority;

	SocialLattice(DIDKeyAuthorizer authority) {
		this.authority=Objects.requireNonNull(authority);
	}

	@Override public AHashMap<ACell,Index<Keyword,ACell>> zero() { return Maps.empty(); }
	@Override public boolean checkForeign(AHashMap<ACell,Index<Keyword,ACell>> value) { return value!=null; }
	@Override protected boolean checkEntry(ACell key,ACell value) { return value instanceof Index<?,?>; }

	@Override @SuppressWarnings("unchecked")
	public <T extends ACell> ALattice<T> path(ACell key) {
		return key instanceof AString did && Social.isOwnerDID(did)?(ALattice<T>)new User(did,authority):null;
	}

	/**
	 * For transport projection, retain signed envelopes still authorised for this owner.
	 * Nested content is checked at admission against the previously verified snapshot.
	 */
	public Index<Keyword,ACell> project(AString owner,ACell slot) {
		if (!(slot instanceof Index<?,?> index) || !Social.isOwnerDID(owner)) return null;
		return new User(owner,authority).select(null,index,true);
	}

	static final class User extends ALattice<Index<Keyword,ACell>> {
		final AString owner;
		final DIDKeyAuthorizer authority;

		User(AString owner,DIDKeyAuthorizer authority) {
			this.owner=owner;
			this.authority=authority;
		}

		@Override public Index<Keyword,ACell> zero() { return Index.none(); }
		@Override public boolean checkForeign(Index<Keyword,ACell> value) { return value!=null; }

		@Override @SuppressWarnings("unchecked")
		public <T extends ACell> ALattice<T> path(ACell key) {
			for (var kind:Declaration.KINDS) {
				if (kind.key.equals(key)) return (ALattice<T>)new Declaration(kind,owner,authority);
			}
			return null;
		}

		@Override public Index<Keyword,ACell> merge(Index<Keyword,ACell> held,Index<Keyword,ACell> incoming) {
			return incoming==null?held:select(held,incoming,false);
		}

		private Index<Keyword,ACell> select(Index<Keyword,ACell> held,Index<?,?> incoming,boolean projection) {
			var result=held;
			for (var kind:Declaration.KINDS) {
				var entry=incoming.getEntry(kind.key);
				if (entry==null || !kind.key.equals(entry.getKey())) continue;
				ACell prior=held==null?null:held.get(kind.key);
				ACell value=entry.getValue();
				if (value==null || value==prior) continue;
				var rule=new Declaration(kind,owner,authority);
				boolean accepted=projection?rule.checkForeign(value):rule.merge(prior,value)!=prior;
				if (!accepted) continue;
				if (result==null) result=zero();
				result=result.assoc(kind.key,value);
			}
			return result;
		}
	}
}
