package convex.p2p;

import java.util.HashSet;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Sets;
import convex.core.data.SignedData;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.lattice.LocalLattice;

/**
 * A node advertisement. {@link P2PRegion#nodes()} checks the signature, owner
 * and fields. Advertised routes and relay availability are claims by the node.
 * Software type and version may be absent.
 */
public record NodeInfo(AccountKey peerKey,AVector<AString> transports,AString type,
		AString version,ASet<Keyword> regions,AVector<AccountKey> pointsOfPresence,
		boolean relay,long timestamp) {

	/** Strictly validates a signed NodeInfo and normalises its routing fields. */
	@SuppressWarnings("unchecked")
	static NodeInfo parse(AccountKey peerKey,ACell entry) {
		if (peerKey==null || !(entry instanceof SignedData<?> signed) || !peerKey.equals(signed.getAccountKey())
				|| !signed.checkSignature()) return null;
		if (!(signed.getValue() instanceof AHashMap<?,?> info) || !P2PLattice.keywordFields(info)) return null;
		ACell timestamp=info.get(Keywords.TIMESTAMP);
		if (!AInteger.isLong(timestamp)) return null;

		AVector<?> rawTransports=RT.ensureVector(info.get(Keywords.TRANSPORTS));
		if (rawTransports==null) return null;
		for (long i=0; i<rawTransports.count(); i++) {
			if (RT.ensureString(rawTransports.get(i))==null) return null;
		}
		AVector<AString> transports=(AVector<AString>)rawTransports;

		ACell rawType=info.get(Keywords.TYPE);
		ACell rawVersion=info.get(Keywords.VERSION);
		AString type=RT.ensureString(rawType);
		AString version=RT.ensureString(rawVersion);
		if ((rawType!=null && type==null) || (rawVersion!=null && version==null)) return null;

		ACell rawRegions=info.get(Keywords.REGIONS);
		ASet<Keyword> regions=Sets.empty();
		if (rawRegions!=null) {
			if (!(rawRegions instanceof ASet<?> regionSet)) return null;
			for (ACell region:regionSet) {
				if (!(region instanceof Keyword) || LocalLattice.KEY_LOCAL.equals(region)) return null;
			}
			regions=(ASet<Keyword>)regionSet;
		}

		ACell declaredPops=info.get(Keywords.POPS);
		AVector<?> rawPops=(declaredPops==null)?Vectors.empty():RT.ensureVector(declaredPops);
		if (rawPops==null) return null;
		if (rawPops.count()>P2PLattice.MAX_POINTS_OF_PRESENCE) return null;
		HashSet<AccountKey> unique=new HashSet<>();
		AVector<AccountKey> pops=Vectors.empty();
		for (long i=0; i<rawPops.count(); i++) {
			AccountKey pop=RT.ensureAccountKey(rawPops.get(i));
			if (pop==null || pop.equals(peerKey) || !unique.add(pop)) return null;
			pops=pops.conj(pop);
		}

		ACell rawRelay=info.get(Keywords.RELAY);
		if (rawRelay!=null && !(rawRelay instanceof CVMBool)) return null;
		boolean relay=(rawRelay instanceof CVMBool flag) && flag.booleanValue();
		return new NodeInfo(peerKey,transports,type,version,regions,pops,relay,((AInteger)timestamp).longValue());
	}
}
