package convex.p2p;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import convex.api.Convex;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.node.LatticeGroupPolicy;
import convex.node.LatticePropagator;
import convex.social.RoomManager;
import convex.social.Rooms;

/**
 * Delivery adapters for an application's private room collection. Does not
 * install a handler, publish the collection or join a room on receipt.
 */
public final class P2PRooms {
	private static final AString PAGE=Strings.intern("convex-social-room-page-v1");
	private static final AString METADATA=Strings.intern("convex-social-room-metadata-v1");
	private final P2PNode node;
	private final Rooms rooms;

	public P2PRooms(P2PNode node,Rooms rooms) {
		this.node=Objects.requireNonNull(node);
		this.rooms=Objects.requireNonNull(rooms);
	}

	/** Send a page through the encrypted point channel. True means first-hop acceptance only. */
	public boolean sendPage(Blob id,AccountKey peer,Blob before,int limit) {
		var manager=rooms.get(id);
		if (manager==null) return false;
		var page=manager.pageFor(peer,before,limit);
		return page!=null && node.sendPrivateMessage(peer,Vectors.create(PAGE,id,page));
	}

	/** Forward one observed event of any type without inferring its position from arrival time. */
	public boolean sendPost(Blob id,AccountKey peer,Blob postID) {
		var manager=rooms.get(id);
		if (manager==null) return false;
		var page=manager.postFor(peer,postID);
		return page!=null && node.sendPrivateMessage(peer,Vectors.create(PAGE,id,page));
	}

	/** Only this explicit send includes metadata. */
	public boolean sendMetadata(Blob id,AccountKey peer) {
		var manager=rooms.get(id);
		if (manager==null) return false;
		var metadata=manager.metadataFor(peer);
		return metadata!=null && node.sendPrivateMessage(peer,Vectors.create(METADATA,id,metadata));
	}

	/** Dispatch a verified P2P message. Run potentially expensive merges outside the node handler. */
	public boolean receive(P2PNode.ReceivedMessage message) {
		return deliver(message,PAGE);
	}

	/** Explicitly apply a fresh metadata message from the pinned sender. */
	public boolean adoptMetadata(P2PNode.ReceivedMessage message) {
		return deliver(message,METADATA);
	}

	private boolean deliver(P2PNode.ReceivedMessage message,AString type) {
		if (message==null || !message.encrypted() || message.destination()==null
				|| !message.destination().equals(node.getApplication().ownKey())
				|| !(message.value() instanceof AVector<?> packet) || packet.count()!=3
				|| !type.equals(packet.get(0)) || !(packet.get(1) instanceof Blob id)) return false;
		var manager=rooms.get(id);
		if (manager==null) return false;
		if (type==PAGE) return manager.receive(message.sender(),packet.get(2));
		try {
			return manager.adoptMetadata(message.sender(),packet.get(2));
		} catch (IllegalArgumentException badMetadata) {
			return false;
		}
	}

	/**
	 * Live access rules for a dedicated propagation group serving this room only.
	 * Use a separate serving store. A group policy applies to every reachable cell.
	 */
	public static LatticeGroupPolicy groupPolicy(RoomManager manager) {
		return LatticeGroupPolicy.CLOSED
			.withAuthentication(key -> manager.acceptsFrom(key) || manager.sharesWith(key))
			.withPush(manager::acceptsFrom)
			.withRead(manager::sharesWith)
			.withUpdates(manager::sharesWith);
	}

	/** Pull a room record from an authenticated peer without merging arbitrary paths into the host. */
	public CompletableFuture<Boolean> pull(Blob id,Convex peer,ACell... path) {
		var manager=rooms.get(id);
		if (manager==null) return CompletableFuture.completedFuture(false);
		return pull(manager,node.propagationGroup(),peer,path);
	}

	/** Pull through an application-selected group. */
	public static CompletableFuture<Boolean> pull(RoomManager manager,LatticePropagator group,Convex peer,ACell... path) {
		AccountKey sender=peer.getVerifiedPeer();
		if (!manager.acceptsFrom(sender)) return CompletableFuture.completedFuture(false);
		return group.pullPath(peer,path).thenApply(value -> manager.receive(sender,value));
	}
}
