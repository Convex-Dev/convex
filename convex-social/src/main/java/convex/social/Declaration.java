package convex.social;

import java.util.function.Function;
import java.util.function.LongSupplier;

import convex.auth.did.DIDKeyAuthorizer;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.util.Utils;
import convex.lattice.TimestampOrder;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ProjectionCursor;
import convex.lattice.generic.AValueLattice;
import convex.lattice.generic.SignedLattice;

/** Shared owner binding, versioning and atomic publication for public graph sections. */
final class Declaration extends AValueLattice<ACell> {
	enum Kind {
		FEED(SocialLattice.KEY_FEED,"public-feed",Keyword.intern("events")),
		PROFILE(SocialLattice.KEY_PROFILE,"profile",SocialLattice.KEY_PROFILE),
		FOLLOWING(SocialLattice.KEY_FOLLOWING,"following",SocialLattice.KEY_FOLLOWS);

		final Keyword key;
		final AString type;
		final Keyword payload;

		Kind(Keyword key,String name,Keyword payload) {
			this.key=key;
			this.type=Strings.intern("convex-social-"+name+"-v1");
			this.payload=payload;
		}
	}
	static final Kind[] KINDS=Kind.values();

	private final Kind kind;
	private final AString owner;
	private final DIDKeyAuthorizer authority;
	private final SignedLattice<AHashMap<Keyword,ACell>> signed;

	Declaration(Kind kind,AString owner,DIDKeyAuthorizer authority) {
		this.kind=kind;
		this.owner=owner;
		this.authority=authority;
		var order=new TimestampOrder<AHashMap<Keyword,ACell>>(m -> validHeader(m)?m.get(SocialEvent.TS):null);
		signed=SignedLattice.create(order).withOwner(owner,authority::verifiesOwner);
	}

	static long time(AHashMap<?,?> header) {
		var ts=header.get(SocialEvent.TS);
		return AInteger.isLong(ts)?((AInteger)ts).longValue():-1;
	}

	boolean validHeader(AHashMap<Keyword,ACell> header) {
		return header!=null && header.count()==4 && kind.type.equals(header.get(Keywords.TYPE))
			&& owner.equals(header.get(Keywords.OWNER)) && time(header)>=0
			&& (kind==Kind.FEED?header.get(kind.payload) instanceof Index<?,?>:header.get(kind.payload) instanceof AHashMap<?,?>);
	}

	@Override public ACell zero() { return null; }

	@Override @SuppressWarnings("unchecked")
	public boolean checkForeign(ACell value) {
		return value instanceof SignedData<?> envelope && envelope.getValue() instanceof AHashMap<?,?>
			&& signed.checkForeign((SignedData<AHashMap<Keyword,ACell>>)envelope);
	}

	@Override public ACell merge(ACell held,ACell incoming) {
		if (!(incoming instanceof SignedData<?> envelope) || !(envelope.getValue() instanceof AHashMap<?,?> header)
				|| (held!=null && time(header)<=time((AHashMap<?,?>)((SignedData<?>)held).getValue()))
				|| !checkForeign(incoming)) return held;
		return validChanges(payload(held),header.get(kind.payload))?incoming:held;
	}

	private boolean validChanges(ACell previous,ACell next) {
		return switch (kind) {
			case FEED -> PublicFeed.validChanges(previous,next,authority);
			case PROFILE -> Profile.valid(next);
			case FOLLOWING -> Follows.validChanges(previous,next);
		};
	}

	@SuppressWarnings("unchecked")
	private <T extends ACell> T payload(ACell envelope) {
		return envelope==null?null:(T)((AHashMap<?,?>)((SignedData<?>)envelope).getValue()).get(kind.payload);
	}

	/** Only the domain component can edit the unsigned projection. Replicas receive envelopes. */
	<T extends ACell> AForkableCursor<T> edit(AForkableCursor<SignedData<AHashMap<Keyword,ACell>>> slot,
			Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer,LongSupplier clock) {
		var held=slot.getOrDefault(null);
		if (held!=null && !validHeader(held.getValue())) throw new IllegalArgumentException("Mismatched social declaration");
		var view=ProjectionCursor.create(slot,this::<T>payload,(current,next) -> {
			ACell previous=payload(current);
			if (Utils.equals(previous,next)) return current;
			if (next==null || (kind!=Kind.FEED && !validChanges(previous,next))) {
				throw new IllegalArgumentException("Invalid social declaration");
			}
			// Selection verifies each event on include. Re-reading the entire feed here
			// would make a single publication proportional to the owner's history.
			long ts=Math.max(clock.getAsLong(),current==null?0:Math.incrementExact(time(current.getValue())));
			AHashMap<Keyword,ACell> header=Maps.of(Keywords.TYPE,kind.type,Keywords.OWNER,owner,SocialEvent.TS,ts,kind.payload,next);
			var result=signed.sign(header,signer);
			if (result==null) throw new IllegalStateException("No authorised social signer");
			return result;
		});
		return signer==null?view.readOnly():view;
	}
}
