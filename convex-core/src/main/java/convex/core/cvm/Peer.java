package convex.core.cvm;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import convex.core.Constants;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.ResultContext;
import convex.core.cpos.Belief;
import convex.core.cpos.BeliefMerge;
import convex.core.cpos.Block;
import convex.core.cpos.BlockResult;
import convex.core.cpos.CPoSConstants;
import convex.core.cpos.Order;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.Ed25519Signature;
import convex.core.cvm.transactions.ATransaction;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AMap;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.BadFormatException;
import convex.core.exceptions.InvalidDataException;
import convex.core.exceptions.MissingDataException;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.util.Utils;

/**
 * <p>
 * Immutable class representing the encapsulated state of a Peer
 * </p>
 *
 * SECURITY:
 * <ul>
 * <li>Needs to contain the Peer's unlocked private key for online signing.</li>
 * <li>Manages Peer state transitions given external events. Must do so
 * correctly.</li>
 * </ul>
 *
 * <p>
 * Must have at least one state, the initial state. New states will be added as
 * consensus updates happen.
 * </p>
 *
 *
 * "Don't worry about what anybody else is going to do. The best way to predict
 * the future is to invent it." - Alan Kay
 */
public class Peer {

	/**
	 * Chunk size for parallel signature validation. Each chunk is submitted
	 * as a single task to the thread pool.
	 */
	private static final int SIGN_CHUNK_SIZE = 100;

	/**
	 * Thread pool for CPU-bound signature validation work.
	 * Fixed platform threads scaled to available cores.
	 */
	private static final ExecutorService SIGN_POOL = Executors.newFixedThreadPool(
		Runtime.getRuntime().availableProcessors(),
		r -> {
			Thread t = new Thread(r, "sig-verify");
			t.setDaemon(true);
			return t;
		}
	);

	/** This Peer's key */
	private final AccountKey peerKey;

	/** 
	 * This Peer's key pair 
	 * 
	 *  Make transient to mark that this should never be Persisted by accident
	 */
	private transient final AKeyPair keyPair;
	
	/** The latest merged belief */
	private final Belief belief;

	/**
	 * The latest observed timestamp. This is increased by the Server polling the
	 * local clock.
	 */
	private final long timestamp;
	
	/**
	 * Current state index
	 */
	private final long statePosition;
	
	/**
	 * Current consensus Order
	 */
	private final Order consensusOrder;

	
	/**
	 * Current base history position, from which results are stored
	 */
	private final long historyPosition;


	/**
	 * Current consensus state 
	 */
	private final State state;
	
	/**
	 * Current consensus state 
	 */
	private final State genesis;

	/**
	 * Vector of results
	 */
	private final AVector<BlockResult> blockResults;

	/**
	 * Latest index of executed transactions and Blocks, shared with the Peers derived from
	 * this one so that each lookup indexes only newly executed Blocks. A cache: it never
	 * changes what a lookup returns.
	 */
	private final AtomicReference<PeerIndex> index;

	private Peer(AKeyPair kp, Belief belief, Order consensusOrder, long statePos, State state, State genesis, long history, AVector<BlockResult> results,
			long timeStamp) {
		this(kp,belief,consensusOrder,statePos,state,genesis,history,results,timeStamp,new AtomicReference<>(PeerIndex.EMPTY));
	}

	private Peer(AKeyPair kp, Belief belief, Order consensusOrder, long statePos, State state, State genesis, long history, AVector<BlockResult> results,
			long timeStamp, AtomicReference<PeerIndex> index) {
		this.index=index;
		this.keyPair = kp;
		this.peerKey = kp.getAccountKey();
		this.belief = belief;
		this.state = state;
		this.genesis=genesis;
		this.timestamp = timeStamp;
		
		this.consensusOrder=consensusOrder;
		this.statePosition=statePos;
		
		this.historyPosition=history;
		this.blockResults = results;
	}

	/**
	 * Constructs a Peer instance from persisted Peer Data
	 * @param keyPair Key Pair for Peer
	 * @param peerData Peer data map
	 * @return New Peer instance
	 */
	@SuppressWarnings("unchecked")
	public static Peer fromData(AKeyPair keyPair,AMap<Keyword, ACell> peerData)  {
		if (keyPair==null) throw new IllegalArgumentException("Peer restoration requires a keypair");
		if (peerData==null) throw new IllegalArgumentException("Peer data cannot be null");

		AccountKey dataKey=RT.ensureAccountKey(peerData.get(Keywords.KEY));
		if (dataKey==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :key");
		if (!dataKey.equals(keyPair.getAccountKey())) {
			throw new IllegalArgumentException("Peer key mismatch: backup is for "+dataKey
					+" but keypair is for "+keyPair.getAccountKey());
		}

		Belief belief=RT.ensureCVM(peerData.get(Keywords.BELIEF),Belief.class);
		if (belief==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :belief");
		AVector<BlockResult> results=(AVector<BlockResult>)(AVector<?>) RT.ensureVector(peerData.get(Keywords.RESULTS));
		if (results==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :results");
		State genesis=RT.ensureCVM(peerData.get(Keywords.GENESIS),State.class);
		if (genesis==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :genesis");
		State state=RT.ensureCVM(peerData.get(Keywords.STATE),State.class);
		if (state==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :state");
		CVMLong posCell=RT.ensureLong(peerData.get(Keywords.POSITION));
		if (posCell==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :position");
		Order co=RT.ensureCVM(peerData.get(Keywords.ORDER),Order.class);
		if (co==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :order");
		CVMLong hposCell=RT.ensureLong(peerData.get(Keywords.HISTORY));
		if (hposCell==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :history");
		CVMLong tsCell=RT.ensureLong(peerData.get(Keywords.TIMESTAMP));
		if (tsCell==null) throw new IllegalArgumentException("Invalid peer data: missing or invalid :timestamp");

		return new Peer(keyPair,belief,co,posCell.longValue(),state,genesis,hposCell.longValue(),results,tsCell.longValue());
	}

	/**
	 * Gets the Peer Data map for this Peer
	 * @return Peer data
	 */
	public AMap<Keyword, ACell> toData() {
		return Maps.of(
			Keywords.BELIEF,belief,
			Keywords.HISTORY,CVMLong.create(historyPosition),
			Keywords.ORDER,consensusOrder,
			Keywords.RESULTS,blockResults,
			Keywords.POSITION,CVMLong.create(statePosition),
			Keywords.STATE,state,
			Keywords.KEY,peerKey,
			Keywords.GENESIS,genesis,
			Keywords.TIMESTAMP,timestamp
		);
	}

	/**
	 * Creates a Peer
	 * @param peerKP Key Pair
	 * @param genesis Genesis State
	 * @return New Peer instance
	 */
	public static Peer create(AKeyPair peerKP, State genesis) {
		Belief belief = Belief.createSingleOrder(peerKP);
		
		
		return new Peer(peerKP, belief, Order.create(),0L,genesis,genesis, 0,Vectors.empty(),genesis.getTimestamp().longValue());
	}
	
	/**
	 * Create a Peer instance from a remotely acquired Belief
	 * @param peerKP Peer KeyPair
	 * @param genesisState Initial genesis State of the Network
	 * @param initialBelief Initial belief
	 * @return New Peer instance
	 * @throws InvalidDataException if invalid data was found in merged belief
	 */
	public static Peer create(AKeyPair peerKP, State genesisState, Belief initialBelief) throws InvalidDataException {
		Peer peer=create(peerKP,genesisState);
		peer=peer.updateTimestamp(Utils.getCurrentTimestamp());
		peer=peer.updateBelief(initialBelief);
		return peer;
	}
	
	/**
	 * Create a Peer instance from a remotely acquired State and Order
	 * @param peerKP Peer KeyPair
	 * @param genesisState Initial genesis State of the Network
	 * @param remoteBelief Remote belief to sync with
	 * @return New Peer instance
	 */
//	public static Peer create(AKeyPair peerKP, State genesisState, State consensusState, SignedData<Order> order) {
//		SignedData<Order> myOrder=peerKP.signData(order.getValue());
//		Belief b=Belief.create(order,myOrder); // two orders in Belief at least....
//		Peer peer=create(peerKP,genesisState,consensusState,b);
//		peer=peer.updateTimestamp(Utils.getCurrentTimestamp());
//		peer=peer.mergeBeliefs(remoteBelief);
//		return peer;
//	}

	/**
	 * Like {@link #restorePeer(AStore, AKeyPair, ACell)} but uses a null root key.
	 * @param store Store to restore from
	 * @param keyPair Key Pair to use for restored Peer
	 * @return Restored Peer instance
	 * @throws IOException In case of IO error
	 */
	public static Peer restorePeer(AStore store, AKeyPair keyPair) throws IOException {
		return restorePeer(store, keyPair, null);
	}

	/**
	 * Restores a Peer from the Etch database specified in Config
	 * @param store Store to restore from
	 * @param keyPair Key Pair to use for restored Peer
	 * @param rootKey When not null, assumes the root data is a map and peer data is under that key
	 * @return Peer instance, or null if root hash was not found
	 * @throws IOException If store reading failed
	 */
	public static Peer restorePeer(AStore store, AKeyPair keyPair, ACell rootKey) throws IOException {
		AMap<Keyword,ACell> peerData=getPeerData(store, rootKey);
		if (peerData==null) return null;
		Peer peer=Peer.fromData(keyPair,peerData);
		return peer;
	}

	/**
	 * Gets Peer Data from a Store.
	 * 
	 * @param store Store to retrieve Peer Data from
	 * @param rootKey When not null, assumes the root data is a map and peer data is under that key
	 * @return Peer data map, or null if not available
	 * @throws IOException If a store IO error occurs
	 */
	@SuppressWarnings("unchecked")
	public static AMap<Keyword, ACell> getPeerData(AStore store, ACell rootKey) throws IOException {
		Hash root = store.getRootHash();
		if (root==null) return null; // no root set
		Ref<ACell> ref=store.refForHash(root);
		if (ref==null) return null; // not found case
		if (ref.getStatus()<Ref.PERSISTED) return null; // not fully in store
		
		AMap<ACell,ACell> rootMap=RT.castMap(ref.getValue());
		if (rootMap==null) return null;
		if (rootKey == null) return (AMap<Keyword,ACell>)(AMap<?,?>)rootMap;
		return RT.castMap(rootMap.get(rootKey));
	}

	/**
	 * Creates a new Peer instance at server startup using the provided
	 * configuration. Current store must be set to store for server.
	 * 
	 * @param keyPair Key pair for genesis peer
	 * @param genesisState Genesis state, or null to generate fresh state
	 * @return A new Peer instance
	 */
	public static Peer createGenesisPeer(AKeyPair keyPair, State genesisState) {
		if (keyPair == null) throw new IllegalArgumentException("Peer initialisation requires a keypair");

		if (genesisState == null) {
			genesisState=Init.createState(Utils.listOf(keyPair.getAccountKey()));
			genesisState=genesisState.withTimestamp(Utils.getCurrentTimestamp());
		}

		return create(keyPair, genesisState);
	}


	/**
	 * Updates the timestamp to the specified time, going forwards only
	 *
	 * @param newTimestamp New Peer timestamp
	 * @return This peer updated with the given timestamp
	 */
	public Peer updateTimestamp(long newTimestamp) {
		if (newTimestamp <= timestamp) return this;
		return new Peer(keyPair, belief, consensusOrder,statePosition,state,genesis, historyPosition,blockResults, newTimestamp, index);
	}

	/**
	 * Compiles and executes a query on the current consensus state of this Peer.
	 *
	 * Ordinary forms receive the maximum execution Juice independently of account
	 * balance. Transaction payloads instead simulate normal transaction accounting.
	 *
	 * @param form Form to compile and execute.
	 * @param address Address to use for query execution. If null, genesis address will be used
	 * @return The Context containing the query results. Will be NOBODY error if address / account does not exist
	 */
	public ResultContext executeQuery(ACell form, Address address) {
		return executeQuery(form,address,Constants.MAX_TRANSACTION_JUICE);
	}

	/**
	 * Compiles and executes a query with an explicit execution Juice ceiling.
	 * Ordinary forms execute without transaction accounting, using the real account
	 * balance but a balance-independent Juice allowance. Any state changes are local
	 * to the returned context and never applied to this Peer. Results report execution
	 * Juice, not transaction fees. For cost estimation, pass a transaction (optionally
	 * signed), which uses {@link #executeDetached(ATransaction, long)} instead.
	 *
	 * @param form Form to compile and execute
	 * @param address Address to use for query execution, or {@code null} for the
	 *        genesis address
	 * @param maxJuice Maximum execution Juice, non-negative and capped at the transaction maximum
	 * @return Query result context, with a FORMAT error if the form's structure is invalid
	 */
	public ResultContext executeQuery(ACell form, Address address, long maxJuice) {
		form=CVMEncoder.specialise(form);
		if (maxJuice<0) throw new IllegalArgumentException("Maximum Juice cannot be negative");
		State state=getConsensusState();

		// A query can come from any caller, and this Peer does not keep it: check its
		// structure before use
		try {
			Cells.checkReceived(form);
		} catch (BadFormatException e) {
			return ResultContext.error(state,ErrorCodes.FORMAT,e.getMessage());
		}

		if (form instanceof ATransaction tx) {
			return executeDetached(tx,maxJuice);
		}
		
		if (form instanceof SignedData) {
			SignedData<?> sc=(SignedData<?>)form;
			ACell val=CVMEncoder.specialise(sc.getValue());
			if (val instanceof ATransaction tx) {
				return executeDetached(tx,maxJuice);
			}
		}
		
		if (address==null) {
			address=Init.getGenesisAddress();
		} else if (!state.hasAccount(address)) {
			return ResultContext.error(state,ErrorCodes.NOBODY,"Query for non-existent account");
		}

		Context ctx=Context.createQuery(state,address,maxJuice).run(form);
		return ResultContext.fromContext(ctx);
	}

	/**
	 * Simulates transaction execution and accounting on this Peer's current consensus
	 * state without committing changes. Balance and memory checks apply, and the result
	 * includes estimated costs. Signature and sequence validity are not checked.
	 * Use {@link #executeQuery(ACell, Address)} for ordinary balance-independent queries.
	 *
	 * @param transaction Transaction to simulate
	 * @return Context containing the simulated transaction result and costs
	 */
	public ResultContext executeDetached(ATransaction transaction) {
		return executeDetached(transaction,Constants.MAX_TRANSACTION_JUICE);
	}

	/**
	 * Simulates transaction execution and accounting with an explicit execution Juice
	 * ceiling. See {@link #executeDetached(ATransaction)} for simulation semantics.
	 *
	 * @param transaction Transaction to simulate
	 * @param maxJuice Maximum execution Juice, must be non-negative
	 * @return Simulated transaction result and costs
	 */
	public ResultContext executeDetached(ATransaction transaction, long maxJuice) {
		if (maxJuice<0) throw new IllegalArgumentException("Maximum Juice cannot be negative");
		State s=getConsensusState();
		TransactionContext tctx=TransactionContext.create(s);
		
		// This is a fake transaction
		tctx.signedTx=SignedData.create(AccountKey.ZERO, Ed25519Signature.ZERO, transaction.getRef());
		ResultContext ctx=s.applyTransaction(transaction,tctx,maxJuice);
		return ctx;
	}

	/**
	 * Executes a query in this Peer's current Consensus State, using a default address
	 * @param form Form to execute as a Query
	 * @return Context after executing query
	 */
	public ResultContext executeQuery(ACell form) {
		return executeQuery(form,Init.getGenesisAddress());
	}

	/**
	 * Gets the timestamp of this Peer
	 * @return Timestamp
	 */
	public long getTimestamp() {
		return timestamp;
	}

	/**
	 * Gets the Peer Public Key of this Peer.
	 * @return Peer Key of Peer.
	 */
 	public AccountKey getPeerKey() {
		return peerKey;
	}
 	
	/**
	 * Gets the controller Address for this Peer
	 * @return Address of Peer controller Account, or null if does not exist
	 */
 	public Address getController() {
		PeerStatus ps= getConsensusState().getPeer(peerKey);
		if (ps==null) return null;
		return ps.getController();
	}
 	
	/**
	 * Gets the Peer Key of this Peer.
	 * @return Address of Peer.
	 */
 	public AKeyPair getKeyPair() {
		return keyPair;
	}

 	/**
 	 * Get the current Belief of this Peer
 	 * @return Belief
 	 */
	public Belief getBelief() {
		return belief;
	}

	/**
	 * Signs a value with the keypair of this Peer
	 * @param <T> Type of value to sign
	 * @param value Value to sign
	 * @return Signed data value
	 */
	public <T extends ACell> SignedData<T> sign(T value) {
		return keyPair.signData(value);
	}

	/**
	 * Gets the current consensus state for this Peer
	 *
	 * @return Consensus state for this chain (genesis state if no block consensus)
	 */
	public State getConsensusState() {
		return state;
	}

	/**
	 * Merges a set of new Beliefs into this Peer's belief. Beliefs may be null, in
	 * which case they are ignored. Should call updateState() at some point after this to
	 * update the global consensus state
	 *
	 * @param beliefs An array of Beliefs. May contain nulls, which will be ignored.
	 * @return Updated Peer after Belief Merge
	 * @throws InvalidDataException if 
	 *
	 */
	public Peer mergeBeliefs(Belief... beliefs) throws InvalidDataException {
		Belief belief=getBelief();
		BeliefMerge mc = BeliefMerge.create(belief,keyPair, timestamp, getConsensusState());
		Belief newBelief = mc.merge(beliefs);

		long ocp=getFinalityPoint();
		Order newOrder=newBelief.getOrder(peerKey);
		long ncp=newOrder.getConsensusPoint(CPoSConstants.CONSENSUS_LEVEL_FINALITY);
		if (ocp>ncp) {
			// TODO: check cases where this can occur
			// System.err.println("Receding consensus? Old CP="+ocp +", New CP="+ncp);	
		}
		Peer p= updateBelief(newBelief);
		if (p==this) return this;
		
		return p;
	}
	
	/**
	 * Prunes History before the given timestamp
	 * @param ts Timestamp from which to to keep History
	 * @return Updated Peer with pruned History
	 */
	public Peer pruneHistory(long ts) {
		// Return this if we don't possibly have anything to prune
		if (blockResults.count()==0) return this;
		
		// Exit without change if there is nothing before the given timestamp to prune
		long firstTs=blockResults.get(0).getState().getTimestamp().longValue();
		if (ts<firstTs) return this;
		
		@SuppressWarnings("unused")
		long ix=Utils.binarySearch(blockResults, br->br.getState().getTimestamp(), (a,b)->a.compareTo(b), CVMLong.create(ts));
		// TODO: complete pruning
		return this;
	}

	/**
	 * Update this Peer with a new consensus Belief
	 *
	 * @param newBelief Belief to apply
	 * @return Updated Peer
	 */
	public Peer updateBelief(Belief newBelief) {
		if (belief == newBelief) return this;
		Order order=belief.getOrder(peerKey);
		if (order==null) order=this.consensusOrder;
		// System.out.println(Lists.of(order.getConsensusPoints()));
		return new Peer(keyPair, newBelief, order,statePosition,state, genesis, historyPosition,blockResults, timestamp, index);
	}	
	
	/**
	 * Updates the state of the Peer based on latest consensus Belief
	 * @return Updated Peer
	 * @throws IllegalStateException if the Belief holds no Order of this Peer
	 */
	public Peer updateState() {
		long consensusPoint = requireOwnOrder().getConsensusPoint(CPoSConstants.CONSENSUS_LEVEL_FINALITY);
		return updateState(consensusPoint);
	}

	/**
	 * Updates the state of the Peer to an exact finalised position.
	 *
	 * @param targetPosition Finalised Order position to compute
	 * @return Updated Peer at the requested position
	 * @throws IllegalStateException if the Belief holds no Order of this Peer
	 */
	public Peer updateState(long targetPosition) {
		Order myOrder = requireOwnOrder();
		long consensusPoint = myOrder.getConsensusPoint(CPoSConstants.CONSENSUS_LEVEL_FINALITY);
		if ((targetPosition < 0) || (targetPosition > consensusPoint)) {
			throw new IllegalArgumentException("State target position " + targetPosition
					+ " outside finalised range 0.." + consensusPoint);
		}

		// An exact target behind the current state first requires local truncation.
		if (targetPosition < statePosition) return truncateState(targetPosition).updateState(targetPosition);

		AVector<SignedData<Block>> blocks = myOrder.getBlocks();
		AVector<SignedData<Block>> consensusBlocks= consensusOrder.getBlocks();

		State s = this.state;
		AVector<BlockResult> newResults = this.blockResults;
		long stateIndex=statePosition;
		long consensusMatch=blocks.commonPrefixLength(consensusBlocks);
		if (consensusMatch<stateIndex) {
			if (!CPoSConstants.ENABLE_FORK_RECOVERY) {
				throw new IllegalStateException("Network Fork detected but fork recovery disabled!");
			}
			
			// We need to rollback to recover from a fork!!
			stateIndex=consensusMatch;
			s=getHistoricalState(consensusMatch);
			if (s==null) throw new IllegalStateException("Can't get historical state for position: "+consensusMatch);
			
			// Discard history
			long historyStart=consensusMatch-historyPosition;
			newResults=newResults.slice(0, historyStart);
		}
		
		// Return if we don't need to advance states
		if (stateIndex>=targetPosition) {
			if (stateIndex==statePosition) return this;
			return new Peer(keyPair, belief, myOrder,stateIndex,s, genesis, historyPosition,newResults, timestamp, index);
		}
		
		// Kick off parallel signature validation
		validateSignatures(blocks,stateIndex,targetPosition);

		// We need to compute at least one new state update
		while (stateIndex < targetPosition) { // add states until last state is at target position
			BlockResult br = applyBlockAt(s, blocks, stateIndex);
			newResults = newResults.append(br);
			s=br.getState();
			stateIndex++;
		}
		return new Peer(keyPair, belief, myOrder,stateIndex,s, genesis, historyPosition,newResults, timestamp, index);
	}

	/**
	 * Gets this Peer's Order from its latest Belief.
	 *
	 * @return This Peer's Order
	 * @throws IllegalStateException if the Belief holds no Order of this Peer
	 */
	private Order requireOwnOrder() {
		Order order=belief.getOrder(peerKey);
		if (order==null) throw new IllegalStateException("Belief holds no Order of this peer");
		return order;
	}

	/**
	 * Applies the agreed Block at a position of an Order. An entry that cannot be read
	 * as a signed value is an invalid Block, leaving the State unchanged.
	 *
	 * @param s State to apply the Block to
	 * @param blocks Blocks of the Order
	 * @param i Position of the Block
	 * @return Result of applying the Block
	 * @throws MissingDataException if the entry is not held in the local store
	 */
	@SuppressWarnings("unchecked")
	private static BlockResult applyBlockAt(State s, AVector<SignedData<Block>> blocks, long i) {
		ACell entry=readEntry(blocks,i);
		if (entry instanceof SignedData<?> signed) return s.applyBlock((SignedData<Block>)signed);
		return BlockResult.createInvalidBlock(s, null, UNREADABLE_BLOCK);
	}

	private static final AString UNREADABLE_BLOCK=Strings.intern("Block is not a signed value");

	/**
	 * Reads an element of an agreed vector without assuming its type.
	 *
	 * @param v Vector to read
	 * @param i Position within the vector's count
	 * @return Element, or null if the vector's structure does not hold it
	 * @throws MissingDataException if the element is not held in the local store
	 */
	static ACell readEntry(AVector<?> v, long i) {
		try {
			return v.get(i);
		} catch (MissingDataException e) {
			throw e;
		} catch (RuntimeException e) {
			// A received vector whose nodes disagree with its count
			return null;
		}
	}

	/**
	 * Reads the transaction entries of an agreed Block entry. A Block may be invalid
	 * and still have them: it may claim more than
	 * {@link Constants#MAX_TRANSACTIONS_PER_BLOCK}, and an entry need not be a signed
	 * transaction, so read each one with {@link #readEntry(AVector, long)}.
	 *
	 * @param entry Entry of an Order's Blocks
	 * @return Transaction entries, or null if the entry is not a signed Block with a
	 *         vector of transactions
	 * @throws MissingDataException if part of the Block is not held in the local store
	 */
	static AVector<SignedData<ATransaction>> readTransactions(ACell entry) {
		if (!(entry instanceof SignedData<?> signed)) return null;
		Block block=RT.ensureCVM(signed.getValue(),Block.class);
		if (block==null) return null;
		return block.getTransactions();
	}
	
	public Peer recalcState(long pos) {
		return recalcState(pos,getFinalityPoint());
	}

	/**
	 * Recalculates state from a local history position to an exact finalised target.
	 *
	 * @param pos Position from which to start recalculation
	 * @param targetPosition Finalised Order position to compute
	 * @return Recalculated Peer at the requested position
	 */
	public Peer recalcState(long pos, long targetPosition) {
		if ((pos < 0) || (pos > targetPosition)) {
			throw new IllegalArgumentException("Replay start position " + pos
					+ " outside target range 0.." + targetPosition);
		}
		Peer result=truncateState(pos);
		result=result.updateState(targetPosition);
		return result;
	}

	/**
	 * Truncate the peer's sate history at a given block position. Subsequent state updates will be recalculated
	 * @param pos End block at which to truncate
	 * @return Peer with truncated state
	 */
	public Peer truncateState(long pos) {
		if (pos>=statePosition) return this;
		
		AVector<BlockResult> newResults=blockResults;
		State newState=state;
		long newHistory=historyPosition;
		if (pos>historyPosition) {
			// within existing history
			newState=blockResults.get(pos-historyPosition-1).getState();
			newResults=newResults.slice(0, pos-historyPosition);
		} else {
			// recalculate from beginning
			newResults=Vectors.empty();
			newState=genesis;
			newHistory=0;
			pos=0;
		}
		return new Peer(keyPair, belief, consensusOrder, pos, newState, genesis, newHistory, newResults, timestamp, index);
	}

	/**
	 * Pre-validates signatures for transactions in the given block range.
	 * Uses a fixed thread pool with chunked tasks for parallel Ed25519 verification.
	 * Results are cached on each SignedData instance for later fast lookup.
	 */
	private void validateSignatures(AVector<SignedData<Block>> blocks, long start, long end) {
		java.util.ArrayList<Future<?>> futures = null;
		for (long b = start; b < end; b++) {
			AVector<SignedData<ATransaction>> transactions = transactionsToValidate(blocks, b);
			if (transactions == null) continue;
			int count = (int) transactions.count();
			if (count == 0) continue;

			if (count <= SIGN_CHUNK_SIZE) {
				// Small block — main thread handles directly
				verifyChunk(transactions, 0, count);
			} else {
				// Large block — chunk and submit to pool, main thread does last chunk
				int nChunks = (count + SIGN_CHUNK_SIZE - 1) / SIGN_CHUNK_SIZE;
				if (futures == null) futures = new java.util.ArrayList<>();
				for (int c = 0; c < nChunks - 1; c++) {
					final int from = c * SIGN_CHUNK_SIZE;
					final int to = from + SIGN_CHUNK_SIZE;
					futures.add(SIGN_POOL.submit(() -> verifyChunk(transactions, from, to)));
				}
				// Main thread does last chunk
				verifyChunk(transactions, (nChunks - 1) * SIGN_CHUNK_SIZE, count);
			}
		}
		// Wait for any pool tasks
		if (futures != null) {
			for (Future<?> f : futures) {
				try { f.get(); } catch (Exception e) {
					// Verification failures are cached on the SignedData instances
				}
			}
		}
	}

	/**
	 * Gets the transactions of the Block at a position whose signatures to pre-validate.
	 *
	 * @return Transactions, or null if there are none to validate
	 */
	private static AVector<SignedData<ATransaction>> transactionsToValidate(AVector<SignedData<Block>> blocks, long b) {
		AVector<SignedData<ATransaction>> txs;
		try {
			txs=readTransactions(readEntry(blocks,b));
		} catch (MissingDataException e) {
			// Left to applying the Block, which reports it
			return null;
		}
		// A Block with more transactions than it may hold is invalid: none to check
		if ((txs==null)||(txs.count()>Constants.MAX_TRANSACTIONS_PER_BLOCK)) return null;
		return txs;
	}

	/**
	 * Verify a chunk of signatures using the embedded public key in each SignedData.
	 * Caches the result so later calls to checkSignature() are a fast no-op.
	 */
	private static void verifyChunk(AVector<SignedData<ATransaction>> txns, int from, int to) {
		for (int i = from; i < to; i++) {
			// An entry that is not a signed transaction makes the Block invalid when applied
			if (readEntry(txns, i) instanceof SignedData<?> signed) signed.checkSignature();
		}
	}

	private static void verifyChunk(java.util.List<SignedData<ATransaction>> txns, int from, int to) {
		for (int i = from; i < to; i++) {
			txns.get(i).checkSignature();
		}
	}

	/**
	 * Pre-validates signatures for a list of signed transactions using the shared
	 * thread pool for parallel Ed25519 verification. Results are cached on each
	 * SignedData instance so subsequent calls to checkSignature() are a fast no-op.
	 *
	 * @param txns List of signed transactions to verify
	 */
	public static void preValidateSignatures(java.util.List<SignedData<ATransaction>> txns) {
		int count = txns.size();
		if (count == 0) return;
		if (count <= SIGN_CHUNK_SIZE) {
			verifyChunk(txns, 0, count);
			return;
		}
		int nChunks = (count + SIGN_CHUNK_SIZE - 1) / SIGN_CHUNK_SIZE;
		java.util.ArrayList<Future<?>> futures = new java.util.ArrayList<>(nChunks - 1);
		for (int c = 0; c < nChunks - 1; c++) {
			final int from = c * SIGN_CHUNK_SIZE;
			final int to = from + SIGN_CHUNK_SIZE;
			futures.add(SIGN_POOL.submit(() -> verifyChunk(txns, from, to)));
		}
		// Main thread does last chunk
		verifyChunk(txns, (nChunks - 1) * SIGN_CHUNK_SIZE, count);
		for (Future<?> f : futures) {
			try { f.get(); } catch (Exception e) {
				// Verification failures are cached on the SignedData instances
			}
		}
	}

	/**
	 * Gets a historical State for the specified position
	 * @param consensusMatch
	 * @return Historical state, or null if not available
	 */
	private State getHistoricalState(long pos) {
		if (pos==0) return genesis;
		long hpos=pos-historyPosition;
		if (hpos<1) return null;
		if (hpos>blockResults.count()) return null;
		
		BlockResult br=RT.ensureCVM(blockResults.get(hpos-1),BlockResult.class);
		return br.getState();
	}

	/**
	 * Gets the Result of a specific transaction
	 * @param blockIndex Index of Block in Order
	 * @param txIndex Index of transaction in block
	 * @return Result from transaction, or null if the transaction does not exist or is no longer stored
	 */
	public Result getResult(long blockIndex, long txIndex) {
		BlockResult br=getBlockResult(blockIndex);
		if (br==null) return null;
		return br.getResult(txIndex);
	}

	/**
	 * Gets a Block this Peer signed, at a position of its own Order
	 * @param i Position of the Block
	 * @return Block, or null if the entry there is not a Block signed by this Peer
	 * @throws MissingDataException if the entry is not held in the local store
	 */
	public Block getOwnBlock(long i) {
		ACell entry=readEntry(getIndexedBlocks(),i);
		if (!(entry instanceof SignedData<?> signed)) return null;
		if (!peerKey.equals(signed.getAccountKey())) return null;
		return RT.ensureCVM(signed.getValue(),Block.class);
	}

	/**
	 * Gets the BlockResult of a specific block index
	 * @param i Index of Block
	 * @return BlockResult, or null if the BlockResult is not ready
	 */
	public BlockResult getBlockResult(long i) {
		if (i<historyPosition) return null; // Ancient history
		long brix=i-historyPosition;
		if (brix>=blockResults.count()) return null;
		return RT.ensureCVM(blockResults.get(brix),BlockResult.class);
	}
	

	private BlockResult getBlockResult(ACell index) {
		CVMLong pos=RT.ensureLong(index);		
		if (pos==null) return null;
		return getBlockResult(pos.longValue());
	}

	/**
	 * Propose a new Block. Adds the Block to the current proposed Order for this
	 * Peer. Also increments Peer timestamp if necessary for new Block
	 *
	 * @param block Block to publish
	 * @return Peer after proposing new Block in Peer's own Order
	 */
	public Peer proposeBlock(Block block) {
		
		SignedData<Block> signedBlock=sign(block);
		@SuppressWarnings("unchecked")
		Belief newBelief=belief.proposeBlock(keyPair, signedBlock);
		
		Peer result=this;
		// Update timestamp if necessary to accommodate Block
		long blockTimeStamp=block.getTimeStamp();
		if (blockTimeStamp>result.getTimestamp()) {
			result=result.updateTimestamp(blockTimeStamp);
		}
		
		result=result.updateBelief(newBelief);
		// result=result.updateState();
		return result;
	}
	
	/**
	 * Performs all transaction checks: cheap validation followed by signature verification.
	 * @param sd Signed transaction to check
	 * @return Error Result, or null if all checks pass
	 */
	public Result checkTransaction(SignedData<ATransaction> sd) {
		Result r=checkTransactionFast(sd);
		if (r!=null) return r;

		if (!sd.checkSignature()) {
			// SECURITY: Client tried to send a badly signed transaction!
			return Result.error(ErrorCodes.SIGNATURE, Strings.BAD_SIGNATURE);
		}

		// All checks passed OK!
		return null;
	}

	/**
	 * Performs cheap transaction validation (format, account, sequence, key match)
	 * without signature verification. Use before parallel signature pre-validation.
	 * @param sd Signed transaction to check
	 * @return Error Result, or null if cheap checks pass
	 */
	public Result checkTransactionFast(SignedData<ATransaction> sd) {
		ATransaction tx=RT.ensureTransaction(sd.getValue());
		if (tx==null) {
			return Result.error(ErrorCodes.FORMAT,Strings.BAD_FORMAT);
		}

		State s=getConsensusState();
		AccountStatus as=s.getAccount(tx.getOrigin());
		if (as==null) {
			return Result.error(ErrorCodes.NOBODY, Strings.NO_SUCH_ACCOUNT);
		}

		if (tx.getSequence()<=as.getSequence()) {
			return Result.error(ErrorCodes.SEQUENCE, Strings.OLD_SEQUENCE);
		}

		AccountKey expectedKey=as.getAccountKey();
		if (expectedKey==null) {
			return Result.error(ErrorCodes.STATE, Strings.NO_TX_FOR_ACTOR);
		}

		AccountKey pubKey=sd.getAccountKey();
		if (!expectedKey.equals(pubKey)) {
			return Result.error(ErrorCodes.SIGNATURE, Strings.WRONG_KEY );
		}

		return null;
	}

	/**
	 * Gets the Final Point for this Peer
	 * @return Consensus Point value
	 */
	public long getFinalityPoint() {
		Order order=getPeerOrder();
		if (order==null) return 0;
		return order.getConsensusPoint(CPoSConstants.CONSENSUS_LEVEL_FINALITY);
	}

	/**
	 * Gets the current Order for this Peer
	 *
	 * @return The Order for this peer in its current Belief. Will return null if the Peer is not a peer in the current consensus state
	 *
	 */
	public Order getPeerOrder() {
		return getBelief().getOrder(peerKey);
	}

	/**
	 * Gets the current chain this Peer sees for a given peer address
	 *
	 * @param peerKey Peer Key
	 * @return The current Order for the specified peer
	 */
	public Order getOrder(AccountKey peerKey) {
		return getBelief().getOrder(peerKey);
	}


	/**
	 * Get the Network ID for this PEer
	 * @return Network ID
	 */
	public Hash getNetworkID() {
		return genesis.getHash();
	}

	/**
	 * Gets the state position of this Peer, which is equal to the number of state transitions executed.
	 * @return Position
	 */
	public long getStatePosition() {
		return statePosition;
	}

	/**
	 * Gets the genesis State of this Peer
	 * @return Genesis State
	 */
	public State getGenesisState() {
		return genesis;
	}

	/**
	 * Checks if the Peer is ready to publish a Block. Requires sufficient stake
	 * @return true if ready to publish, false otherwise
	 */
	public boolean isReadyToPublish() {
		// If we are the only peer, always allow publishing
		if (state.getPeers().count()<=1) return true;
		
		PeerStatus ps=state.getPeer(peerKey);
		if (ps==null) return false;
		if (ps.getBalance()<CPoSConstants.MINIMUM_EFFECTIVE_STAKE) return false; 
		return true;
	}

	/**
	 * Gets the genesis state hash for this peer
	 * @return Hash of genesis state
	 */
	public Hash getGenesisHash() {
		return getGenesisState().getHash();
	}

	public long getHistoryPosition() {
		return historyPosition;
	}

	public AVector<BlockResult> getBlockResults() {
		return blockResults;
	}

	/**
	 * Gets the result of an executed transaction. For a transaction included in more than
	 * one Block, this is the result of the copy that ran, or of the first copy if none did:
	 * running uses up the transaction's sequence number, so at most one copy runs.
	 *
	 * @param txID Hash of the signed transaction
	 * @return Result, or null if this Peer has not executed the transaction
	 */
	public Result getTransactionResult(ABlob txID) {
		AVector<CVMLong> loc=locateTransaction(txID);
		if (loc==null) return null;
		return getTransactionResult(loc);
	}

	/**
	 * Gets an executed transaction
	 * @param transactionID Hash of the signed transaction
	 * @return Signed transaction, or null if this Peer has not executed it
	 */
	public SignedData<ATransaction> getTransaction(Hash transactionID) {
		AVector<CVMLong> loc=locateTransaction(transactionID);
		if (loc==null) return null;
		Block block=RT.ensureCVM(getPeerOrder().getBlock(loc.get(0).longValue()).getValue(),Block.class);
		return block.getTransactions().get(loc.get(1).longValue());
	}

	/**
	 * Gets the location of an executed transaction: of the copy that ran, for one included
	 * in more than one Block, as {@link #getTransactionResult(ABlob)} describes
	 * @param transactionID Hash of the signed transaction
	 * @return Vector of Block position and transaction position, or null if this Peer has not executed it
	 */
	public AVector<CVMLong> getTransactionLocation(Hash transactionID) {
		return locateTransaction(transactionID);
	}

	/**
	 * Gets the position of an executed Block
	 * @param blockHash Hash of the signed Block
	 * @return Block position, or null if this Peer has not executed the Block
	 */
	public CVMLong getBlockIndex(Hash blockHash) {
		AVector<SignedData<Block>> blocks=getIndexedBlocks();
		long limit=getIndexLimit(blocks);
		return getIndex(blocks,limit).getBlockIndex(blockHash,limit);
	}

	/**
	 * Gets this Peer sharing the transaction index of the Peer it replaces, so lookups
	 * extend that index rather than rebuild it from the first Block. Use when this Peer
	 * takes over from another with the same history, for example after reloading it from
	 * persisted data. An index from another history is rebuilt on first use.
	 *
	 * @param previous Peer this one replaces, or null
	 * @return Peer sharing the index of the previous Peer
	 */
	public Peer withIndexFrom(Peer previous) {
		if ((previous==null)||(previous.index==index)) return this;
		return new Peer(keyPair, belief, consensusOrder, statePosition, state, genesis, historyPosition, blockResults, timestamp, previous.index);
	}

	private AVector<CVMLong> locateTransaction(ABlob txID) {
		AVector<SignedData<Block>> blocks=getIndexedBlocks();
		long limit=getIndexLimit(blocks);
		return getIndex(blocks,limit).getTransactionLocation(this,txID,limit);
	}

	/** Blocks of this Peer's own Order, which lookups index */
	private AVector<SignedData<Block>> getIndexedBlocks() {
		Order order=getPeerOrder();
		return (order==null)?Vectors.empty():order.getBlocks();
	}

	/**
	 * Number of leading Blocks lookups cover: those this Peer has executed. Blocks that
	 * are final but not yet executed are left out, as their results do not exist yet.
	 */
	private long getIndexLimit(AVector<SignedData<Block>> blocks) {
		return Math.min(statePosition,blocks.count());
	}

	/**
	 * Gets an index covering at least the Blocks below the limit, extending the shared
	 * index if this Peer has executed further and rebuilding it if it is from another
	 * history.
	 */
	private PeerIndex getIndex(AVector<SignedData<Block>> blocks, long limit) {
		PeerIndex shared=index.get();
		PeerIndex base=shared.agrees(blocks,limit)?shared:PeerIndex.EMPTY;
		if (base.getPosition()>=limit) return base;
		PeerIndex extended=base.extend(blocks,limit);
		// Share the extension unless another lookup has meanwhile indexed further on these Blocks
		index.accumulateAndGet(extended,(current,mine) ->
			((current==shared)||(current.getPosition()<mine.getPosition())||!current.agrees(blocks,limit))?mine:current);
		return extended;
	}

	/**
	 * Gets the number of leading Blocks covered by the index this Peer shares
	 * @return Number of Blocks indexed
	 */
	long getIndexedPosition() {
		return index.get().getPosition();
	}

	public Result getTransactionResult(AVector<CVMLong> pos) {
		if (pos.count()!=2) throw new IllegalArgumentException("Position vector must have 2 integer values");
		BlockResult br= getBlockResult(pos.get(0));
		if (br==null) return null;
		CVMLong txIndex=RT.ensureLong(pos.get(1));
		if (txIndex==null) throw new IllegalArgumentException("Transaction index must be a long value");
		Result r=br.getResult(txIndex.longValue());
		return r;
	}



}
