package convex.p2p;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DID;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.util.Utils;
import convex.lattice.Watch;
import convex.node.LatticeConnectionManager;
import convex.node.LatticePropagator;
import convex.social.Profile;
import convex.social.Social;
import convex.social.SocialLattice;

/**
 * A connected node's public introductions. The node signs the list in its identity
 * metadata. Each member independently names the node in a signed Social profile
 * or direct-key identity. No membership, relationship or authority follows from
 * the presence of another user's data in a node's replica.
 *
 * <p>Open once on a running node. Initial reads and identity changes use the
 * authenticated route. Browsing refreshes older snapshots in the background.
 * The transient Social graph never enters the host's interests or publication.
 * Close before closing the node.</p>
 */
public final class SocialDirectory implements AutoCloseable {
	private static final Logger log=LoggerFactory.getLogger(SocialDirectory.class);
	public static final int MAX_MEMBERS=64;
	private static final long REFRESH=TimeUnit.SECONDS.toNanos(30);

	/** One exact Social subject and its active public follows. */
	public record Entry(AString did,AString name,Set<AString> follows) {}
	/** The node's own identity and Social data, alongside the consenting subjects. */
	public record Listing(IdentityInfo identity,Entry node,List<Entry> members) {}

	/** Replace only the directory in the metadata for a new signed identity publication. */
	public static AHashMap<Keyword,ACell> metadata(AHashMap<Keyword,ACell> existing,Collection<AString> members) {
		var unique=new LinkedHashSet<AString>();
		for (AString did:members) {
			if (!valid(did)) throw new IllegalArgumentException("Invalid directory DID");
			unique.add(did);
			if (unique.size()>MAX_MEMBERS) throw new IllegalArgumentException("Directory is full");
		}
		if (existing==null) existing=Maps.empty();
		return unique.isEmpty()?existing.dissoc(Social.KEY_SOCIAL):existing.assoc(Social.KEY_SOCIAL,Vectors.create(unique));
	}

	private static boolean valid(AString did) {
		return did!=null && did.count()<=1024 && Social.isOwnerDID(did);
	}

	/** Has the subject publicly named this node? */
	public static boolean isListed(Profile profile,AccountKey node) {
		return profile.get(Keywords.NODES) instanceof AVector<?> keys && keys.contains(node);
	}

	/** Edit the subject's signed profile, preserving other associations and fields. */
	public static void setListed(Profile profile,AccountKey node,boolean listed) {
		if (node==null) throw new IllegalArgumentException("Expected a node key");
		profile.transact(draft -> {
			if (listed==isListed(draft,node)) return null;
			ACell old=draft.get(Keywords.NODES);
			if (old!=null && !(old instanceof AVector<?>)) throw new IllegalArgumentException("Expected a vector of nodes");
			AVector<ACell> keys=Vectors.empty();
			if (old instanceof AVector<?> nodes) for (ACell key:nodes) if (!node.equals(key)) keys=keys.conj(key);
			if (listed) keys=keys.conj(node);
			if (keys.isEmpty()) draft.remove(Keywords.NODES);
			else draft.put(Keywords.NODES,keys);
			return null;
		});
	}

	private static List<AString> candidates(IdentityInfo identity) {
		if (identity==null || identity.metadata()==null || !identity.nodes().contains(identity.owner())
				|| !(identity.metadata().get(Social.KEY_SOCIAL) instanceof AVector<?> ids)
				|| ids.count()>MAX_MEMBERS) return List.of();
		var result=new LinkedHashSet<AString>();
		for (ACell id:ids) if (id instanceof AString did && valid(did)) result.add(did);
		result.remove(DID.forKey(identity.owner()));
		return List.copyOf(result);
	}

	private final P2PNode node;
	private final LatticePropagator group;
	private final P2PIdentities identities;
	private final ConcurrentHashMap<AccountKey,Visit> visits=new ConcurrentHashMap<>();
	private final ArrayBlockingQueue<Boolean> changes=new ArrayBlockingQueue<>(1);
	private final Watch routes,publications;
	private final Thread observer;
	private volatile boolean closed;

	public static SocialDirectory open(P2PNode node) {
		if (!node.isRunning()) throw new IllegalStateException("Start the node first");
		return new SocialDirectory(node);
	}

	private SocialDirectory(P2PNode node) {
		this.node=node;
		group=node.getNodeServer().getPropagators().getFirst();
		identities=new P2PIdentities(node.getCursor().path(P2PLattice.KEY_ID));
		routes=node.routes().watch((a,b) -> changes.offer(true));
		publications=identities.watch((a,b) -> changes.offer(true));
		observer=Thread.startVirtualThread(this::observe);
	}

	/** Current read, or null before the first response or after loss of the route. */
	public Listing lookup(AccountKey key) {
		var visit=visits.get(key);
		if (closed || visit==null || !node.routes().value().containsKey(key)) return null;
		if (System.nanoTime()-visit.updated>=REFRESH) visit.request(false);
		return visit.listing;
	}

	private void observe() {
		try {
			while (!closed) {
				var current=node.routes().value();
				visits.forEach((key,visit) -> {
					if (!current.containsKey(key) && visits.remove(key,visit)) visit.stop();
				});
				current.forEach((key,flags) -> {
					var visit=visits.computeIfAbsent(key,Visit::new);
					visit.changed(identities.publication(key),flags);
				});
				changes.take();
			}
		} catch (InterruptedException stopped) {
			Thread.currentThread().interrupt();
		} finally {
			visits.values().forEach(Visit::stop);
			visits.clear();
		}
	}

	/** At most one sequential acquisition per peer. Coalesce further changes while it runs. */
	private final class Visit {
		final AccountKey key;
		volatile Listing listing;
		volatile long updated=System.nanoTime();
		private AHashMap<Keyword,CVMBool> routes;
		private IdentityInfo identity;
		private Thread worker;
		private boolean pending;

		Visit(AccountKey key) { this.key=key; }

		synchronized void changed(IdentityInfo next,AHashMap<Keyword,CVMBool> flags) {
			if (flags.equals(routes) && Objects.equals(next,identity)) return;
			routes=flags;
			identity=next;
			listing=new Listing(next,new Entry(DID.forKey(key),null,Set.of()),List.of());
			request(true);
		}

		synchronized void request(boolean change) {
			if (!active()) return;
			if (worker==null) worker=Thread.startVirtualThread(this::read);
			else if (change) pending=true;
		}

		synchronized void stop() {
			if (worker!=null) worker.interrupt();
		}

		boolean active() { return !closed && visits.get(key)==this; }

		private void read() {
			try {
				var flags=node.routes().value().get(key);
				if (flags==null || node.isBlocked(key)) return;
				boolean outbound=CVMBool.TRUE.equals(flags.get(LatticeConnectionManager.OUTBOUND));
				if (!outbound) {
					// Only a dialler bootstraps :id. Ask for just this principal on the return route.
					node.getNodeServer().pullInboundPath(group,key,P2PLattice.KEY_ID,key).get(10,TimeUnit.SECONDS);
				}
				var info=identities.publication(key);
				Social graph=Social.create(node.getDIDAuthorizer(),null,Utils::getCurrentTimestampCell);
				Entry own=entry(graph,DID.forKey(key),outbound);
				List<Entry> members=new ArrayList<>();
				for (AString did:candidates(info)) {
					if (!active() || Thread.interrupted()) return;
					Entry member=entry(graph,did,outbound);
					if (isListed(graph.user(did).profile(),key) || namesNode(did)) members.add(member);
				}
				synchronized (this) {
					if (active() && Objects.equals(identity,info)) listing=new Listing(info,own,List.copyOf(members));
				}
			} catch (InterruptedException stopped) {
				Thread.currentThread().interrupt();
			} catch (ExecutionException | TimeoutException | RuntimeException e) {
				log.debug("Could not read public directory of {}",key,e);
			} finally {
				synchronized (this) {
					updated=System.nanoTime();
					worker=null;
					if (pending) {
						pending=false;
						request(false);
					}
				}
			}
		}

		private boolean namesNode(AString did) {
			AccountKey principal=DID.keyFromDID(did);
			if (principal==null || !did.equals(DID.forKey(principal))) return false;
			var published=identities.publication(principal);
			return published!=null && published.nodes().contains(key);
		}

		private Entry entry(Social graph,AString did,boolean outbound)
				throws InterruptedException, ExecutionException, TimeoutException {
			for (Keyword section:List.of(SocialLattice.KEY_PROFILE,SocialLattice.KEY_FOLLOWING)) {
				ACell[] path={Social.KEY_SOCIAL,did,section};
				if (!active() || node.isBlocked(key)) throw new InterruptedException();
				var pull=outbound?group.pullPath(node.whenConnected(key).get(10,TimeUnit.SECONDS),true,path)
					:group.pullInboundPath(key,path);
				ACell value=pull.get(10,TimeUnit.SECONDS);
				if (value!=null) graph.merge(Maps.of(did,Index.create(section,value)));
			}
			var user=graph.user(did);
			var follows=user.follows().getActive();
			return new Entry(did,user.profile().name(),follows==null?Set.of():Set.copyOf(follows));
		}
	}

	@Override public void close() {
		closed=true;
		routes.close();
		publications.close();
		observer.interrupt();
	}
}
