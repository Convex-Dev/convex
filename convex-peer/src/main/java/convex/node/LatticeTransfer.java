package convex.node;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import convex.api.Convex;
import convex.core.Result;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Format;
import convex.core.data.Hash;
import convex.core.data.Ref;
import convex.core.data.Vectors;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.ResultException;
import convex.core.exceptions.StoreException;
import convex.core.message.Message;
import convex.core.message.MessageTag;
import convex.core.message.MessageType;
import convex.core.store.AStore;
import convex.core.util.ThreadUtils;
import convex.net.PeerConnectionException;

/**
 * One-shot transfers over a client connection. Neither operation registers a
 * route, subscribes to updates or merges into a local host. An empty path
 * addresses the remote group's root.
 */
public final class LatticeTransfer {
	private LatticeTransfer() {}

	private static final long PULL_ACQUIRE_TIMEOUT_MS=30_000;

	/**
	 * Pushes a complete value selected by the caller in one confirmed message.
	 * The receiver applies its group policy and its applications' merge rules.
	 *
	 * @param peer client connected to a lattice service
	 * @param value complete non-null value that fits in one message
	 * @param path destination path in the remote group
	 * @return the receiver's result, including any refusal
	 */
	public static CompletableFuture<Result> pushPath(Convex peer,ACell value,ACell... path) {
		Objects.requireNonNull(value);
		AVector<?> payload=Vectors.create(MessageTag.LATTICE_VALUE,null,Vectors.create(path),value);
		return peer.request(Message.create(MessageType.LATTICE_VALUE,payload));
	}

	/** Only an announced value has a serving store from which the peer can acquire it. */
	static CompletableFuture<Result> pushPublished(Convex peer,ACell value,ACell[] path,int limit) {
		AVector<ACell> envelope=Vectors.create(MessageTag.LATTICE_VALUE,null,Vectors.create(path),value);
		// The physical connection assigns the ID. Encode only once it is part of the payload.
		return peer.request(new Message(MessageType.LATTICE_VALUE,envelope,null,null) {
			@Override public Message withID(ACell id) {
				AVector<ACell> request=envelope.assoc(1,id);
				return Message.create(MessageType.LATTICE_VALUE,request,encodePush(request,limit));
			}
		});
	}

	private static Blob encodePush(AVector<ACell> request,int limit) {
		long budget=limit-request.getEncodingLength();
		ArrayList<ACell> cells=collectBranches(request,budget);
		if (cells!=null) {
			cells.add(request);
			if (Format.getDeltaEncodingLength(cells)<=limit) return Format.encodeDelta(cells,limit);
		}
		// Keep the complete path. Its vector was built here and need not exist in the
		// serving store. Only branches of the published value may be fetched by hash.
		cells=collectBranches(request.assoc(3,null),budget);
		if (cells==null) throw new IllegalArgumentException("Lattice push path exceeds message limit");
		cells.add(request);
		return Format.encodeDelta(cells,limit);
	}

	/**
	 * Queries a path and fills in any missing cells from the same peer.
	 *
	 * @param peer client connected to a lattice service
	 * @param store destination for the acquired value, also set on the client if it lacks a store
	 * @param path path in the remote group's announced view
	 * @return the complete value or null if absent, failing with {@link ResultException}
	 *         on refusal or an acquisition error if the value cannot be completed
	 */
	public static CompletableFuture<ACell> pullPath(Convex peer,AStore store,ACell... path) {
		Objects.requireNonNull(store);
		if (!peer.isConnected()) {
			return CompletableFuture.failedFuture(new PeerConnectionException("Peer is not connected"));
		}
		AVector<?> queryPayload = Vectors.create(
				MessageTag.LATTICE_QUERY, null, Vectors.create(path));
		Message queryMessage = Message.create(MessageType.LATTICE_QUERY, queryPayload);

		// A large value comes back as a partial reply (root plus direct branches,
		// possibly preceded by DATA chunks). It must decode against this store so
		// missing branches resolve lazily and the acquire fallback can complete it.
		if (peer.getStore() == null) peer.setStore(store);

		// The client's request times out and reports a closed connection as a result.
		// The reply arrives on a transport thread, which must not do store work.
		return peer.request(queryMessage)
			.thenComposeAsync(result -> acquireReply(peer,store,result),ThreadUtils.getVirtualExecutor());
	}

	/**
	 * Stores a pull reply's value locally. A complete reply is persisted directly. A
	 * partial reply (root only, or root after DATA chunks) is completed by acquiring
	 * from the peer: any cells the reply or its chunks staged in the store are found
	 * there and not fetched again. Completeness is checked first, so that a partial
	 * reply is completed by acquiring rather than refused by persisting.
	 *
	 * <p>Either way the value ends persisted, never announced.</p>
	 */
	private static CompletableFuture<ACell> acquireReply(Convex peer,AStore store,Result result) {
		if (result.isError()) return CompletableFuture.failedFuture(new ResultException(result));
		ACell receivedValue = result.getValue();
		if (receivedValue == null) return CompletableFuture.completedFuture(null);

		HashSet<Hash> missing = new HashSet<>();
		Ref.get(receivedValue).findMissing(missing, 1);
		if (!missing.isEmpty()) {
			// An embedded top cell is held by no store on its own: acquire what is
			// missing below it instead of the value by its hash
			if (receivedValue.isEmbedded()) return acquireBranches(peer,store,receivedValue);
			return peer.<ACell>acquire(Hash.get(receivedValue), store)
				.orTimeout(PULL_ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
		}
		return persistReply(store,receivedValue);
	}

	/** Most branches acquired at once while completing a reply whose top cell is embedded. */
	private static final int MAX_BRANCH_ACQUIRES=64;

	/**
	 * Completes a partial reply whose top cell is embedded: acquires the missing
	 * branches beneath it, each with its whole tree, until none is missing, then
	 * persists the value.
	 */
	private static CompletableFuture<ACell> acquireBranches(Convex peer,AStore store,ACell value) {
		HashSet<Hash> missing=new HashSet<>();
		Ref.get(value).findMissing(missing,MAX_BRANCH_ACQUIRES);
		if (missing.isEmpty()) return persistReply(store,value);
		CompletableFuture<?>[] acquires=new CompletableFuture<?>[missing.size()];
		int i=0;
		for (Hash h : missing) acquires[i++]=peer.acquire(h,store);
		return CompletableFuture.allOf(acquires)
			.orTimeout(PULL_ACQUIRE_TIMEOUT_MS,TimeUnit.MILLISECONDS)
			.thenComposeAsync(done -> acquireBranches(peer,store,value),ThreadUtils.getVirtualExecutor());
	}

	/** Persists a complete reply's value in this node's store. */
	private static CompletableFuture<ACell> persistReply(AStore store,ACell receivedValue) {
		try {
			// Not announced: the value has not been through this node's merge, and
			// announcing it would mark its cells as already shared, leaving them out of
			// the novelty of this node's next publication.
			return CompletableFuture.completedFuture(Cells.persistReceived(receivedValue, store));
		} catch (BadFormatException e) {
			// The peer's reply is not a valid value: an outcome of the pull, not a fault
			return CompletableFuture.failedFuture(e);
		} catch (IOException e) {
			// This node's own store failed: a fault, not an outcome of the pull
			return CompletableFuture.failedFuture(new StoreException("Unable to store a pulled lattice value", e));
		}
	}

	/**
	 * Collects every non-embedded cell reachable from a value, or returns null if
	 * their encodings exceed the byte budget.
	 */
	static ArrayList<ACell> collectBranches(ACell value, long byteBudget) {
		ArrayList<ACell> cells=new ArrayList<>();
		ArrayList<Ref<?>> stack=new ArrayList<>();
		HashSet<Ref<?>> seen=new HashSet<>();
		Cells.visitBranchRefs(value,stack::add);
		long total=0;
		while (!stack.isEmpty()) {
			Ref<?> ref=stack.remove(stack.size()-1);
			if (!seen.add(ref)) continue;
			ACell cell=ref.getValue();
			total+=cell.getEncodingLength();
			if (total>byteBudget) return null;
			cells.add(cell);
			Cells.visitBranchRefs(cell,stack::add);
		}
		return cells;
	}
}
