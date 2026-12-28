package convex.p2p;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.lang.RT;
import convex.lattice.TimestampOrder;

/**
 * One principal's complete publication. {@link P2PIdentities#publications()}
 * checks the owner, signature and conventional fields. Name and metadata may
 * be absent. The envelope preserves any extension fields the owner signed.
 * Listed nodes are claims in published order. Acting for the principal or
 * receiving confidential content requires separate authority.
 */
public record IdentityInfo(AccountKey owner,long timestamp,AString name,
		AVector<AccountKey> nodes,AHashMap<?,?> metadata,SignedData<?> signed) {

	static final TimestampOrder<ACell> ORDER=new TimestampOrder<>(IdentityInfo::readTimestamp);

	/** Check the complete payload before it can take part in timestamp ordering. */
	private static ACell readTimestamp(ACell value) {
		if (!(value instanceof AHashMap<?,?> fields) || !P2PLattice.keywordFields(fields)) return null;
		ACell time=fields.get(Keywords.TIMESTAMP);
		if (fields.count()==1) return time; // timestamp-only withdrawal
		if (fields.containsKey(Keywords.NAME) && !(fields.get(Keywords.NAME) instanceof AString)) return null;
		if (fields.containsKey(Keywords.METADATA) && !(fields.get(Keywords.METADATA) instanceof AHashMap<?,?>)) return null;
		if (!(fields.get(Keywords.NODES) instanceof AVector<?> nodes)) return null;
		for (ACell node:nodes) {
			if (RT.ensureAccountKey(node)==null) return null;
		}
		return time;
	}

	static IdentityInfo parse(AccountKey owner,ACell entry) {
		if (owner==null || !(entry instanceof SignedData<?> signed) || !owner.equals(signed.getAccountKey())
				|| !signed.checkSignature()) return null;
		AInteger time=ORDER.timestamp(signed.getValue());
		if (time==null) return null;
		var fields=(AHashMap<?,?>)signed.getValue();
		if (fields.count()==1) return null;
		AVector<AccountKey> nodes=Vectors.empty();
		for (ACell node:(AVector<?>)fields.get(Keywords.NODES)) {
			nodes=nodes.conj(RT.ensureAccountKey(node));
		}
		return new IdentityInfo(owner,time.longValue(),(AString)fields.get(Keywords.NAME),
			nodes,(AHashMap<?,?>)fields.get(Keywords.METADATA),signed);
	}
}
