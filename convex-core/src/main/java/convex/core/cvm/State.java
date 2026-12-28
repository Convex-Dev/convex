package convex.core.cvm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.function.LongFunction;

import convex.core.Constants;
import convex.core.ErrorCodes;
import convex.core.Result;
import convex.core.ResultContext;
import convex.core.SourceCodes;
import convex.core.cpos.Block;
import convex.core.cpos.BlockResult;
import convex.core.cpos.CPoSConstants;
import convex.core.cvm.impl.InvalidBlockException;
import convex.core.cvm.transactions.ATransaction;
import convex.core.data.AArrayBlob;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.MapEntry;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.Symbol;
import convex.core.data.Vectors;
import convex.core.data.impl.LongBlob;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.InvalidDataException;
import convex.core.exceptions.MissingDataException;
import convex.core.exceptions.UpgradeError;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.util.Counters;
import convex.core.util.Economics;
import convex.core.util.Utils;

/**
 * Class representing the immutable state of the CVM
 *
 * State transitions are represented by blocks of transactions, according to the logic: s[n+1] = s[n].applyBlock(b[n])
 *
 * State contains the following elements - Map of AccountStatus for every
 * Address - Map of PeerStatus for every Peer Address - Global values - Schedule
 * data structure
 *
 * "State. You're doing it wrong" - Rich Hickey
 *
 */
public class State extends ARecordGeneric {
	public static final Index<AArrayBlob, AVector<ACell>> EMPTY_SCHEDULE = Index.none();
	public static final Index<AArrayBlob, PeerStatus> EMPTY_PEERS = Index.none();

	private static final Keyword[] STATE_KEYS = new Keyword[] { Keywords.ACCOUNTS, Keywords.PEERS,
			Keywords.GLOBALS, Keywords.SCHEDULE };

	private static final RecordFormat FORMAT = RecordFormat.of(STATE_KEYS);
	
	private static final long FIELD_COUNT=FORMAT.count();

	private static final System.Logger log=System.getLogger(State.class.getName());

	/**
	 * Symbols for global values in :globals Vector
	 */
	public static final AVector<Symbol> GLOBAL_SYMBOLS=Vectors.of(
			Symbols.TIMESTAMP,
			Symbols.FEES,
			Symbols.JUICE_PRICE,
			Symbols.MEMORY,
			Symbols.MEMORY_VALUE,
			Symbols.BLOCK,
			Symbols.PROTOCOL,
			Symbols.UPGRADES);

	// Indexes for globals in :globals Vector
	public static final int GLOBAL_TIMESTAMP=0;
	public static final int GLOBAL_FEES=1;
	public static final int GLOBAL_JUICE_PRICE=2;
	public static final int GLOBAL_MEMORY_MEM=3;
	public static final int GLOBAL_MEMORY_CVX=4;
	public static final int GLOBAL_BLOCK=5;
	public static final int GLOBAL_PROTOCOL=6; // protocol version watermark, see UPGRADE.md
	public static final int GLOBAL_UPGRADES=7; // upgrade vector of activation timestamps, see UPGRADE.md

	/**
	 * An empty State
	 */
	public static final State EMPTY = create(Vectors.empty(), EMPTY_PEERS, Constants.INITIAL_GLOBALS, EMPTY_SCHEDULE);

	private State(AVector<AccountStatus> accounts, Index<AArrayBlob, PeerStatus> peers,
			AVector<ACell> globals, Index<AArrayBlob, AVector<ACell>> schedule) {
		super(CVMTag.STATE,FORMAT,Vectors.of(accounts,peers,globals,schedule).toVector());
	}
	
	public State(AVector<ACell> values) {
		super(CVMTag.STATE,FORMAT,values.toVector());
	}

	static State create(AVector<ACell> values) {
		if (values.count()!=FIELD_COUNT) return null;
		return new State(values);
	}

	@Override
	public ACell get(Keyword k) {
		if (Keywords.ACCOUNTS.equals(k)) return getAccounts();
		if (Keywords.PEERS.equals(k)) return getPeers();
		if (Keywords.GLOBALS.equals(k)) return getGlobals();
		if (Keywords.SCHEDULE.equals(k)) return getSchedule();
		return null;
	}

	/**
	 * Create a State
	 * @param accounts Accounts
	 * @param peers Peers
	 * @param globals Globals
	 * @param schedule Schedule (may be null)
	 * @return New State instance
	 */
	public static State create(AVector<AccountStatus> accounts, Index<AArrayBlob, PeerStatus> peers,
			AVector<ACell> globals, Index<AArrayBlob, AVector<ACell>> schedule) {
		return new State(accounts, peers, globals, schedule);
	}

	/**
	 * Get all Accounts in this State
	 * @return Vector of Accounts
	 */
	@SuppressWarnings("unchecked")
	public AVector<AccountStatus> getAccounts() {
		return (AVector<AccountStatus>) values.get(0);
	}

	/**
	 * Gets the map of Peers for this State
	 *
	 * @return A map of addresses to PeerStatus records
	 */
	@SuppressWarnings("unchecked")
	public Index<AArrayBlob, PeerStatus> getPeers() {
		return(Index<AArrayBlob, PeerStatus>) values.get(1);
	}

	/**
	 * Gets the balance of a specific address, or null if the Address does not exist
	 * @param address Address to check
	 * @return Long balance, or null if Account does not exist
	 */
	public Long getBalance(Address address) {
		AccountStatus acc = getAccount(address);
		if (acc == null) return null;
		return acc.getBalance();
	}

	public State withBalance(Address address, long newBalance) {
		AccountStatus acc = getAccount(address);
		if (acc == null) {
			throw new Error("No account for " + address);
		} else {
			acc = acc.withBalance(newBalance);
		}
		return putAccount(address, acc);
	}

	/**
	 * Applies a signed Block to the current state, i.e. the State Transition function
	 * 
	 * @param signedBlock Signed Block to apply
	 * @return The BlockResult from applying the given Block to this State
	 * @throws MissingDataException If the Block or this State is not wholly held
	 */
	public BlockResult applyBlock(SignedData<Block> signedBlock) {
		Block block=null;
		TransactionContext tctx=null;
		try {
			block=RT.ensureCVM(signedBlock.getValue(),Block.class);
			Counters.applyBlock++;
	
			// First check the Block passes pre-conditions for application
			BlockResult maybeFailed=checkBlock(signedBlock);
			if (maybeFailed!=null) {
				return maybeFailed;
			}
			
			// Prepare block, including scheduled transactions and time based updates
			State state = prepareBlock(block);
			
			// Create TransactionContext after Block is prepared so we have correct timestamp etc.
			tctx=TransactionContext.create(state);
			tctx.block=signedBlock;

			BlockResult blockResult= state.applyTransactions(block,tctx);
			return blockResult;
		} catch (InvalidBlockException e) {
			// Invalid block, so no state updates
			return BlockResult.createInvalidBlock(this,block,Strings.create(e.getMessage()));
		} catch (MissingDataException e) {
			// Before the catch-all: this peer failed to hold what it must, a fault of the
			// peer and never a result of the block
			throw e;
		} catch (Exception e) {
			// Unexpected, but still an invalid block: a peer that does not fail the same
			// way forks, so this must be loud
			logUnexpectedException(signedBlock,tctx,e);
			return BlockResult.createInvalidBlock(this,block,Strings.create(e.getMessage()));
		}
	}

	/**
	 * Logs an unexpected exception that made a Block invalid, as an error.
	 *
	 * @param signedBlock Block being applied
	 * @param tctx Transaction context of the Block, or null if not yet created
	 * @param e Exception thrown
	 */
	private static void logUnexpectedException(SignedData<Block> signedBlock, TransactionContext tctx, Exception e) {
		String tx=((tctx==null)||(tctx.signedTx==null))?"none":(tctx.txNumber+" "+tctx.signedTx.getHash());
		log.log(System.Logger.Level.ERROR,"UNEXPECTED EXCEPTION IN STATE TRANSITION: block "+signedBlock.getHash()
			+" is invalid on this peer. A peer that does not fail the same way forks from this one,"
			+" so an operator must review this block. Last transaction started: "+tx,e);
	}

	/**
	 * Checks if a block is valid for application to the current state
	 * @param signedBlock Signed Block
	 * @return BlockResult instance if an error occurred, or nil if checks pass
	 */
	public BlockResult checkBlock(SignedData<Block> signedBlock) {
		Block block=RT.ensureCVM(signedBlock.getValue(),Block.class);
		// Before the checks below, which read the Block: a value that is not a readable
		// Block is invalid whoever signed it
		if ((block==null)||(block.getTransactions()==null)) return BlockResult.createInvalidBlock(this,block,UNREADABLE_BLOCK);
		// First of the remaining checks: the key below means nothing until the signature verifies
		if (!signedBlock.checkSignature()) return BlockResult.createInvalidBlock(this,block,Strings.BAD_SIGNATURE);
		AccountKey peerKey=signedBlock.getAccountKey();
		PeerStatus ps=getPeer(peerKey);

		// If no current peer for this block, dump it
		if (ps==null) return BlockResult.createInvalidBlock(this,block,Strings.MISSING_PEER);
		
		// If peer stake is insufficient, dump it
		if (ps.getPeerStake()<CPoSConstants.MINIMUM_EFFECTIVE_STAKE) {
			return BlockResult.createInvalidBlock(this,block,Strings.INSUFFICIENT_STAKE);
		}	
		
		// if block is out of order for the peer, dump it
		if (block.getTimeStamp()<ps.getTimestamp()) {
			return BlockResult.createInvalidBlock(this,block,Strings.MISORDERED_BLOCK);
		}
		
		// if block is too old, dump it
		if (block.getTimeStamp()<(this.getTimestamp().longValue()-CPoSConstants.MAX_BLOCK_BACKDATE)) {
			return BlockResult.createInvalidBlock(this,block,Strings.BACKDATED_BLOCK);
		}
		
		// if block looks like having too many transactions, dump it
		if (block.getTransactions().count()>Constants.MAX_TRANSACTIONS_PER_BLOCK) {
			return BlockResult.createInvalidBlock(this,block,Strings.ILLEGAL_BLOCK_SIZE);
		}
		
		return null;
	}

	private static final AString UNREADABLE_BLOCK=Strings.intern("Signed value is not a readable Block");

	/**
	 * Apply state updates consistent with time advancing to a given timestamp
	 * @param b Block to apply
	 * @return Updated state after block preparation
	 */
	private State prepareBlock(Block b) {
		State state = this;
		// Network upgrades fire first, so the entire block (time update, scheduled
		// and ordinary transactions) executes under the new protocol version
		state = state.applyUpgrades(b.getTimeStamp());
		AVector<ACell> globals=state.getGlobals();
		long blockNum=state.getBlockNumber();
		state = state.withGlobals(globals.assoc(GLOBAL_BLOCK,CVMLong.create(blockNum+1)));
		state = state.applyTimeUpdate(b.getTimeStamp());
		state = state.applyScheduledTransactions();
		return state;
	}

	/**
	 * Applies any network upgrades due at the given block timestamp: pending
	 * entries of the upgrade vector with {@code activation <= timestamp}, applied
	 * in order, each advancing the protocol version watermark by one. This is a
	 * no-op for states with no due upgrades (including all pre-upgrade states).
	 * See UPGRADE.md.
	 *
	 * @param timestamp Timestamp of the Block being applied (consensus time)
	 * @return Updated State, or this State if no upgrades are due
	 * @throws UpgradeError if a due migration is missing from this release or
	 *         fails. Deliberately an Error so it is never converted into an
	 *         invalid-block result: it propagates to the peer layer, which
	 *         withdraws from consensus until updated.
	 */
	public State applyUpgrades(long timestamp) {
		return applyUpgrades(timestamp, Migrations::get);
	}

	/**
	 * Applies due network upgrades from the given migration source. Testing seam:
	 * normal execution uses the release's {@link Migrations} registry.
	 *
	 * @param timestamp Timestamp of the Block being applied
	 * @param source Source of migrations by version index
	 * @return Updated State, or this State if no upgrades are due
	 */
	State applyUpgrades(long timestamp, LongFunction<Migrations.Migration> source) {
		// Version index being attempted, for error attribution
		long version = 0;

		// The ENTIRE upgrade machinery is guarded: no RuntimeException may escape as
		// an Exception, or applyBlock's catch(Exception) would convert it into an
		// invalid-block result — consensus history that a corrected release would
		// replay differently. Any failure here (deterministic migration bug, malformed
		// upgrade vector, or peer-local conditions such as MissingDataException)
		// resolves to UpgradeError instead: produce no state, peer withdraws. True
		// Errors (e.g. OutOfMemoryError) propagate unwrapped as fatal.
		try {
			State state = this;
			while (true) {
				// Re-read protocol globals each iteration: a migration may legitimately
				// modify any part of the state, including the upgrade vector itself
				version = state.getProtocolVersion();
				AVector<CVMLong> upgrades = state.getUpgradeVector();
				if (version >= upgrades.count()) return state; // nothing pending
				long activation = ((CVMLong) upgrades.get(version)).longValue();
				if (activation > timestamp) return state; // earliest pending upgrade not yet due

				Migrations.Migration migration = source.apply(version);
				if (migration == null) throw UpgradeError.missing(version + 1);
				state = migration.apply(state);

				// Advance the watermark: this is the protocol version increment
				state = state.withProtocolGlobals(version + 1, state.getUpgradeVector());
			}
		} catch (RuntimeException e) {
			throw UpgradeError.failed(version + 1, e);
		}
	}
	
	/**
	 * Updates the State based on passage of time.
	 * 
	 * Note: while this can be applied independently, normal correct State updates
	 * should go via `applyBlock`
	 * 
	 * @param newTimestamp New timestamp to apply
	 * @return Updates State
	 */
	public State applyTimeUpdate(long newTimestamp) {
		State state = this;
		AVector<ACell> glbs = state.getGlobals();
		long oldTimestamp=((CVMLong)glbs.get(GLOBAL_TIMESTAMP)).longValue();
		
		// Exit if no time elapsed
		if (newTimestamp <= oldTimestamp) return this;
		// long elapsed=newTimestamp-oldTimestamp;
		
		// Update timestamp
		glbs=glbs.assoc(GLOBAL_TIMESTAMP,CVMLong.create(newTimestamp));
		
		// Grow memory pool if required
		{
			long memAdditions=(newTimestamp/Constants.MEMORY_POOL_GROWTH_INTERVAL)-(oldTimestamp/Constants.MEMORY_POOL_GROWTH_INTERVAL);
			if (memAdditions>0) {
				long mem=((CVMLong)glbs.get(GLOBAL_MEMORY_MEM)).longValue();
				long add=memAdditions*Constants.MEMORY_POOL_GROWTH;
				if (add>0) {
					long  newMem=mem+add;
					glbs=glbs.assoc(GLOBAL_MEMORY_MEM, CVMLong.create(newMem));
				} else {
					throw new Error("Bad memory additions?");
				}
			}
		}
		
		state = state.withGlobals(glbs);
		return state;
	}

	@SuppressWarnings("unchecked")
	public State applyScheduledTransactions() {
		long tcount = 0;
		Index<ABlob, AVector<ACell>> sched = this.getSchedule();
		CVMLong timestamp = this.getTimestamp();

		// ArrayList to accumulate the transactions to apply. Null until we need it
		ArrayList<ACell> al = null;

		// walk schedule entries to determine how many there are
		// and remove from the current schedule
		// we can optimise bulk removal later
		while (tcount < CPoSConstants.MAX_SCHEDULED_TRANSACTIONS_PER_BLOCK) {
			if (sched.isEmpty()) break;
			MapEntry<ABlob, AVector<ACell>> me = sched.entryAt(0);
			ABlob key = me.getKey();
			long time = key.longValue();
			if (time > timestamp.longValue()) break; // exit if we are still in the future
			AVector<ACell> trans = me.getValue();
			long numScheduled = trans.count(); // number scheduled at this schedule timestamp
			long take = Math.min(numScheduled, CPoSConstants.MAX_SCHEDULED_TRANSACTIONS_PER_BLOCK - tcount);

			// add scheduled transactions to List
			if (al == null) al = new ArrayList<>();
			for (long i = 0; i < take; i++) {
				al.add(trans.get(i));
			}
			tcount += take;
			// remove schedule entries taken. Delete key if no more entries remaining
			trans = trans.slice(take, numScheduled);
			sched = trans.isEmpty() ? sched.dissoc(key) : sched.assoc(key, trans);
		}
		if (al==null) return this; // nothing to do if no transactions to execute

		// update state with amended schedule
		State state = this.withSchedule(sched);

		// now apply the transactions!
		int n = al.size();
		for (int i = 0; i < n; i++) {
			AVector<ACell> st = (AVector<ACell>) al.get(i);
			Address origin = RT.ensureAddress(st.get(0));
			AOp<?> op = Ops.ensureOp(st.get(1));
			Context ctx;
			
			// TODO juice limit? juice refund?
			ctx = Context.create(state, origin, Constants.MAX_TRANSACTION_JUICE);
			ctx = ctx.run(op);
			if (ctx.isExceptional()) {
				// TODO: what to do here? probably ignore
				// we maybe need to think about reporting scheduled results?
			} else {
				state = ctx.getState();
			}
		}

		return state;
	}

	private BlockResult applyTransactions(Block block, TransactionContext tctx) throws InvalidBlockException {
		State state = this;
		int blockLength = block.length();
		Result[] results = new Result[blockLength];
		long fees=0L;

		// Untyped until checked: some compilers cast a typed element before instanceof tests it
		AVector<?> transactions = block.getTransactions();
		for (int i = 0; i < blockLength; i++) {
			// No catch here: an unexpected exception makes the whole Block invalid (applyBlock)
			// extract the signed transaction from the block
			if (!(transactions.get(i) instanceof SignedData<?> entry)) {
				throw new InvalidBlockException("Not a signed transaction at position "+i);
			}
			@SuppressWarnings("unchecked")
			SignedData<ATransaction> signed = (SignedData<ATransaction>)entry;

			// Update transaction context
			tctx.signedTx=signed;
			tctx.txNumber=i;
			
			// execute the transaction using the *latest* state (not necessarily "this")
			ResultContext rc = state.applyTransaction(signed,tctx);

			// record results from result context
			results[i] = Result.fromContext(CVMLong.create(i),rc);
			
			// Get fees from ResultContext
			// NOTE: Juice fees includes transaction overhead fees
			fees+=rc.getJuiceFees();
			
			// state update
			state = rc.context.getState();
		}
		
		state=distributeFees(state,tctx.getPeer(),fees, block);

		// TODO: any other things for complete block?
		return BlockResult.create(state, results);
	}

	static State distributeFees(State state, AccountKey peer, long fees, Block block) {
		PeerStatus ps=state.getPeer(peer);
		AccountStatus rewardPool=state.getAccount(Address.ZERO);
		long poolBalance=rewardPool.getBalance();
		
		long timeStamp=block.getTimeStamp();
		long timeReward=0;
		
		if (ps==null) {
			// this can happen, e.g. if the peer evicted itself
		} else {
			// immediate fees to peer
			long peerFees=fees/2;
			fees-=peerFees;
			
			long oldTimestamp=ps.getTimestamp();
			long elapsed=Math.max(0, Math.min(timeStamp-oldTimestamp, CPoSConstants.MAX_REWARD_TIME));
			timeReward=Math.max(0, Math.min(0, elapsed)); // TODO: update with reward calc
			
			ps=ps.distributeBlockReward(state,peerFees+timeReward,timeStamp); // this also increases timestamp

			state=state.withPeer(peer, ps);
			
		}
		
		// Remaining fees burned to reward pool
		if (fees>0) {
			state=state.putAccount(Address.ZERO,rewardPool.withBalance(poolBalance+fees-timeReward));
		}		
		return state;
	}

	/**
	 * Applies a signed transaction to the State.
	 *
	 * SECURITY: Checks digital signature and correctness of account key
	 * @param signedTx Signed transaction
	 * @param tctx Transaction context
	 *
	 * @return ResultContext containing the result of the transaction
	 * @throws InvalidBlockException If block is invalid (bad transaction)
	 */
	public ResultContext applyTransaction(SignedData<ATransaction> signedTx, TransactionContext tctx) throws InvalidBlockException {
		// Extract transaction
		ATransaction t=RT.ensureTransaction(signedTx.getValue());
		if (t==null) throw new InvalidBlockException("Not a signed transaction: "+signedTx.getHash());

		Address addr=t.getOrigin();
		tctx.origin=addr;
		
		AccountStatus as = getAccount(addr);
		if (as==null) {
			ResultContext rc=ResultContext.error(this,ErrorCodes.NOBODY,"Transaction for non-existent Account: "+addr);
			return rc.withSource(SourceCodes.CVM);
		} else {
			// Update sequence number for target account
			long sequence=t.getSequence();
			long expectedSequence=as.getSequence()+1;
			if (sequence!=expectedSequence) {
				ResultContext rc=ResultContext.error(this,ErrorCodes.SEQUENCE, "Sequence = "+sequence+" but expected "+expectedSequence);
				return rc.withSource(SourceCodes.CVM);
			}
			
			AccountKey key=as.getAccountKey();
			if (key==null) {
				ResultContext rc= ResultContext.error(this,ErrorCodes.STATE,"Transaction for account that is an Actor: "+addr);
				return rc.withSource(SourceCodes.CVM);
			}
			
			// Perform Signature check
			boolean sigValid=signedTx.checkSignature(key);
			if (!sigValid) {
				ResultContext rc= ResultContext.error(this,ErrorCodes.SIGNATURE, Strings.BAD_SIGNATURE);
				return rc.withSource(SourceCodes.CVM);
			}
		}

		ResultContext ctx=applyTransaction(t,tctx);
		return ctx;
	}
	
	/**
	 * Applies a transaction to the State.
	 *
	 * There are three phases in application of a transaction:
	 * <ol>
	 * <li>Preparation for accounting, with {@link #prepareTransaction(ResultContext,TransactionContext) prepareTransaction}</li>
	 * <li>Functional application of the transaction with ATransaction.apply(....)</li>
	 * <li>Completion of accounting, with completeTransaction</li>
	 * </ol>
	 *
	 * SECURITY: Assumes digital signature and sequence number already checked.
	 *
	 * @param t Transaction to apply
	 * @return Context containing the updated chain State (may be exceptional)
	 */
	public ResultContext applyTransaction(ATransaction t, TransactionContext tctx) {
		return applyTransaction(t,tctx,Constants.MAX_TRANSACTION_JUICE);
	}

	/**
	 * Applies a transaction with an explicit upper bound on execution Juice.
	 * Useful for transaction simulations where the normal transaction maximum would
	 * permit excessive work. Ordinary queries do not use transaction accounting.
	 *
	 * @param t Transaction to apply
	 * @param tctx Transaction context
	 * @param maxJuice Maximum execution Juice, must be non-negative
	 * @return Result context after transaction application
	 */
	public ResultContext applyTransaction(ATransaction t, TransactionContext tctx, long maxJuice) {
		if (maxJuice<0) throw new IllegalArgumentException("Maximum Juice cannot be negative");
		ResultContext rc=createResultContext(t);
		
		// Create prepared context 
		Context ctx = prepareTransaction(rc,tctx,maxJuice);
		
		if (!ctx.isExceptional()) {
			State preparedState=ctx.getState();

			// apply transaction. This may result in an error / exceptional result!
			ctx = t.apply(ctx);
			
			// Set context, might be needed by completeTransaction
			rc.context=ctx;

			// complete transaction including handling of fees
			// NOTE: completeTransaction handles error cases as well
			ctx = ctx.completeTransaction(preparedState,rc);	
		} else {
			// We hit some error while preparing transaction. Possible culprits:
			// - Non-existent Origin account
			// - Bad sequence number
			// Return context with no change, i.e. before executing the transaction
			rc.source=SourceCodes.CVM;
		}

		return rc.withContext(ctx);
	}
	
	/**
	 * Applies a transaction in a detached context, mainly for tests and transaction
	 * simulation. Includes resource accounting but assumes signature and sequence
	 * validity have already been checked.
	 * @param t Transaction
	 * @return ResultContext after transaction is applied
	 */
	public ResultContext applyTransaction(ATransaction t) {
		return applyTransaction(t,TransactionContext.create(this));
	}
	
	/**
	 * Prepares a CVM execution context and ResultContext for a transaction
	 * @param rc ResultContext to populate
	 * @param tctx 
	 * @return
	 */
	protected Context prepareTransaction(ResultContext rc, TransactionContext tctx) {
		return prepareTransaction(rc,tctx,Constants.MAX_TRANSACTION_JUICE);
	}

	private Context prepareTransaction(ResultContext rc, TransactionContext tctx, long maxJuice) {
		ATransaction t=rc.tx;
		long juicePrice=rc.juicePrice;
		Address origin = t.getOrigin();
		tctx.origin=origin;
		
		// Pre-transaction state updates (persisted even if transaction fails)
		AccountStatus account = getAccount(origin);
		if (account == null) {
			return Context.create(this).withError(ErrorCodes.NOBODY);
		}

		// Create context with juice limit
		long balance=account.getBalance();
		long juiceLimit=Juice.calcAvailable(balance, juicePrice);
		juiceLimit=Math.min(Constants.MAX_TRANSACTION_JUICE,Math.min(maxJuice,juiceLimit));
		long initialJuice=0;
		if (juiceLimit<=initialJuice) {
			return Context.create(this,origin).withJuiceError();
		}
		
		// Create context ready to execute, with at least some available juice
		Context ctx = Context.create(this, origin, juiceLimit);
		ctx=ctx.withJuice(initialJuice);
		ctx=ctx.withTransactionContext(tctx);
		return ctx;
	}
	
	/**
	 * Creates an initial ResultContext for a transaction
	 * @param t
	 * @return
	 */
	private ResultContext createResultContext(ATransaction t) {
		long juicePrice=getJuicePrice().longValue();
		ResultContext rc=new ResultContext(t,juicePrice);
		return rc;
	}


	@Override
	public boolean isCanonical() {
		return true;
	}

	/**
	 * Computes the weighted effective stake for each peer. Adds a single entry for the null
	 * key, containing the total stake
	 *
	 * @return Map of Stakes
	 */
	public HashMap<AccountKey, Double> computeStakes() {
		HashMap<AccountKey, Double> hm = new HashMap<>(getPeers().size());
		long timeStamp=this.getTimestamp().longValue();
		Double totalStake = getPeers().reduceEntries((acc, e) -> {
			PeerStatus ps=RT.ensureCVM(e.getValue(),PeerStatus.class);
			double stake = (double) (ps.getTotalStakeShares());
			
			long peerTimestamp=ps.getTimestamp();
			double decay=Economics.stakeDecay(timeStamp,peerTimestamp);
			stake*=decay;
			
			hm.put(RT.ensureAccountKey(e.getKey()), stake);
			return stake + acc;
		}, 0.0);
		hm.put(null, totalStake);
		return hm;
	}

	/**
	 * Updates the Accounts in this State
	 * @param newAccounts New Accounts vector
	 * @return Updated State
	 */
	public State withAccounts(AVector<AccountStatus> newAccounts) {
		if (newAccounts == getAccounts()) return this;
		return create(values.assoc(0, newAccounts));
	}

	/**
	 * Returns this state after updating the given account
	 *
	 * @param address Address of Account to update
	 * @param accountStatus New Account Status
	 * @return Updates State, or this state if Account was unchanged
	 * @throws IndexOutOfBoundsException if Address represents an illegal account position
	 */
	public State putAccount(Address address, AccountStatus accountStatus) {
		long ix=address.longValue();
		long n=getAccounts().count();
		if (ix>n) {
			throw new IndexOutOfBoundsException("Trying to add an account beyond accounts array at position: "+ix);
		}
		
		AVector<AccountStatus> accounts=getAccounts();
		AVector<AccountStatus> newAccounts;
		if (ix==n) {
			// adding a new account in next position
			newAccounts=accounts.conj(accountStatus);
		} else {
			newAccounts = accounts.assoc(ix, accountStatus);
		}

		return withAccounts(newAccounts);
	}

	/**
	 * Gets the AccountStatus for a given account, or null if not found.
	 *
	 * @param target Address to look up. Must not be null
	 * @return The AccountStatus for the given account, or null.
	 */
	public AccountStatus getAccount(Address target) {
		long ix=target.longValue();
		return getAccount(ix);
	}
	
	public AccountStatus getAccount(long ix) {
		AVector<AccountStatus> accts=getAccounts();
		if ((ix<0)||(ix>=accts.count())) return null;
		return RT.ensureCVM(accts.get(ix),AccountStatus.class);
	}

	/**
	 * Gets the environment for a given account, or null if not found.
	 *
	 * @param addr Address of account to obtain
	 * @return The environment of the given account, or null if not found.
	 */
	public AMap<Symbol, ACell> getEnvironment(Address addr) {
		AccountStatus as = getAccount(addr);
		if (as == null) return null;
		return as.getEnvironment();
	}

	/**
	 * Updates the Peers in this State
	 * @param newPeers New Peer Map
	 * @return Updated State
	 */
	public State withPeers(Index<AArrayBlob, PeerStatus> newPeers) {
		if (getPeers() == newPeers) return this;
		return create(values.assoc(1,newPeers));
	}

	/**
	 * Adds a new Actor Account. The actor will be the last Account in the resulting State, and will
	 * have a default empty Actor environment.
	 *
	 * @return The updated state with the Actor Account added.
	 */
	public State addActor() {
		AccountStatus as = AccountStatus.createActor();
		AVector<AccountStatus> newAccounts = getAccounts().conj(as);
		return withAccounts(newAccounts);
	}

	/**
	 * Compute the total funds existing within this state.
	 *
	 * Should be constant! 1,000,000,000,000,000,000 in full deployment mode
	 *
	 * @return The total value of all funds
	 */
	public long computeTotalBalance() {
		long total = getAccounts().reduce((Long acc,ACell as) -> acc + RT.ensureCVM(as,AccountStatus.class).getBalance(), (Long)0L);
		total += getPeers().reduceValues((Long acc,ACell ps) -> acc + RT.ensureCVM(ps,PeerStatus.class).getBalance(), 0L);
		total += getGlobalFees().longValue();
		total += getGlobalMemoryValue().longValue();
		return total;
	}
	
	/**
	 * Compute the issued coin supply. This is the maximum supply cap minus the unissued
	 * coin balance held in the reserve governance accounts.
	 *
	 * Account #0 is the reward pool (issued coins in transit to peers via fees, see
	 * {@link #distributeFees}), NOT unissued, so it is excluded — consistent with the
	 * CVM `coin-supply` core function.
	 *
	 * @return The current Convex Coin Supply
	 */
	public long computeSupply() {
		long supply=Constants.MAX_SUPPLY;
		for (int i=1; i<Init.NUM_GOVERNANCE_ACCOUNTS; i++) {
			supply-=getAccount(i).getBalance();
		}
		return supply;
	}
	
	/**
	 * Compute the total memory allowance, including the memory pool. WARNING: expensive full account scan.
	 *
	 * @return The total amount of CVM memory available
	 */
	public long computeTotalMemory() {
		long total = getAccounts().reduce((Long acc,ACell as) -> acc + RT.ensureCVM(as,AccountStatus.class).getMemory(), (Long)0L);
		total+=getGlobalMemoryPool().longValue();
		return total;
	}

	@Override
	public void validate() throws InvalidDataException {
		super.validate();
	}

	/**
	 * Gets the current global timestamp from this state.
	 *
	 * @return The timestamp from this state.
	 */
	public CVMLong getTimestamp() {
		return (CVMLong) getGlobals().get(GLOBAL_TIMESTAMP);
	}

	@Override
	public void validateCell() throws InvalidDataException {
		// nothing to do?
	}

	/**
	 * Gets the current Juice price
	 * 
	 * @return Juice Price
	 */
	public CVMLong getJuicePrice() {
		return (CVMLong) getGlobals().get(GLOBAL_JUICE_PRICE);
	}

	/**
	 * Schedules an operation with the given timestamp and Op in this state
	 *
	 * @param time Timestamp at which to execute the scheduled op
	 *
	 * @param address AccountAddress to schedule op for
	 * @param op Op to execute in schedule
	 * @return The updated State
	 */
	public State scheduleOp(long time, Address address, AOp<?> op) {
		AVector<ACell> v = Vectors.of(address, op);

		LongBlob key = LongBlob.create(time);
		AVector<ACell> list = getSchedule().get(key);
		if (list == null) {
			list = Vectors.of(v);
		} else {
			list = list.append(v);
		}
		Index<ABlob, AVector<ACell>> newSchedule = getSchedule().assoc(key, list);

		return this.withSchedule(newSchedule);
	}

	/**
	 * Gets the current schedule data structure for this state
	 *
	 * @return The schedule data structure.
	 */
	@SuppressWarnings("unchecked")
	public Index<ABlob, AVector<ACell>> getSchedule() {
		return (Index<ABlob, AVector<ACell>>) values.get(3);
	}

	/**
	 * Gets the Global Fees accumulated in the State
	 * @return Global Fees
	 */
	public CVMLong getGlobalFees() {
		return (CVMLong) getGlobals().get(GLOBAL_FEES);
	}

	/**
	 * Update Global Fees
	 * @param newFees New Fees
	 * @return Updated State
	 */
	public State withGlobalFees(CVMLong newFees) {
		return withGlobals(getGlobals().assoc(GLOBAL_FEES,newFees));
	}


	/**
	 * Gets the PeerStatus record for the given Address, or null if it does not
	 * exist
	 *
	 * @param peerAddress Address of Peer to check
	 * @return PeerStatus
	 */
	public PeerStatus getPeer(AccountKey peerAddress) {
		return RT.ensureCVM(getPeers().get(peerAddress),PeerStatus.class);
	}

	/**
	 * Updates the specified peer status
	 *
	 * @param peerKey Peer Key
	 * @param updatedPeer New Peer Status
	 * @return Updated state
	 */
	public State withPeer(AccountKey peerKey, PeerStatus updatedPeer) {
		return withPeers(getPeers().assoc(peerKey, updatedPeer));
	}

	/**
	 * Gets the next available address for allocation, i.e. the lowest Address
	 * that does not yet exist in this State.
	 * 
	 * @return Next address available
	 */
	public Address nextAddress() {
		return Address.create(getAccounts().count());
	}

	/**
	 * Look up an value from CNS. Prefer the Symbol overload for performance.
	 * @param name CNS name String
	 * @return Value from CNS, or null if not found
	 */
	public ACell lookupCNS(String name) {
		return lookupCNS(Symbol.create(name));
	}

	/**
	 * Look up (resolve) an value from CNS
	 * @param name CNS name Symbol
	 * @return Value from CNS, or null if not found / invalid
	 */
	public ACell lookupCNS(Symbol name) {
		Context ctx=Context.create(this);
		ctx= ctx.lookupCNS(name);
		if (ctx.isExceptional()) {
			return null;
		}
		return ctx.getResult();
	}

	/**
	 * Look up (resolve) a full record from CNS
	 * @param name CNS name Symbol
	 * @return Record from CNS, or null if not found / invalid
	 */
	public AVector<ACell> lookupCNSRecord(Symbol name) {
		Context ctx=Context.create(this);
		ctx= ctx.lookupCNSRecord(name);
		if (ctx.isExceptional()) {
			return null;
		}
		return RT.ensureVector(ctx.getResult());
	}

	/**
	 * Gets globals.
	 *
	 * @return Vector of global values
	 */
	@SuppressWarnings("unchecked")
	public AVector<ACell> getGlobals() {
		return (AVector<ACell>) values.get(2);		
	}

	/**
	 * Updates the State with a new timestamp
	 * @param timestamp New timestamp
	 * @return Updated State
	 */
	public State withTimestamp(long timestamp) {
		return withGlobals(getGlobals().assoc(GLOBAL_TIMESTAMP, CVMLong.create(timestamp)));
	}

	/**
	 * Gets the protocol version, i.e. the number of upgrades applied to this State.
	 * Acts as a watermark into the upgrade vector: entries below this index are
	 * applied, entries at or above it are pending. States without the protocol
	 * global (including any genesis state) are version 0. See UPGRADE.md.
	 *
	 * @return Protocol version
	 */
	public long getProtocolVersion() {
		AVector<ACell> glbs = getGlobals();
		if (glbs.count() <= GLOBAL_PROTOCOL) return 0;
		return ((CVMLong) glbs.get(GLOBAL_PROTOCOL)).longValue();
	}

	/**
	 * Gets the upgrade vector: activation timestamps for network upgrades, where
	 * entry k is the consensus timestamp at which the upgrade producing protocol
	 * version k+1 fires (or fired). States without the upgrades global read as
	 * the empty vector. See UPGRADE.md.
	 *
	 * @return Upgrade vector of activation timestamps
	 */
	@SuppressWarnings("unchecked")
	public AVector<CVMLong> getUpgradeVector() {
		AVector<ACell> glbs = getGlobals();
		if (glbs.count() <= GLOBAL_UPGRADES) return Vectors.empty();
		return (AVector<CVMLong>) glbs.get(GLOBAL_UPGRADES);
	}

	/**
	 * Updates the protocol version and upgrade vector, extending the globals
	 * vector if this State predates the protocol globals. Normally used only by
	 * the upgrade mechanism: see UPGRADE.md.
	 *
	 * @param version New protocol version
	 * @param upgrades New upgrade vector of activation timestamps
	 * @return Updated State
	 */
	public State withProtocolGlobals(long version, AVector<CVMLong> upgrades) {
		AVector<ACell> glbs = getGlobals();
		while (glbs.count() <= GLOBAL_UPGRADES) {
			glbs = glbs.conj(null); // extend with placeholders, both assoc'd below
		}
		glbs = glbs.assoc(GLOBAL_PROTOCOL, CVMLong.create(version));
		glbs = glbs.assoc(GLOBAL_UPGRADES, upgrades);
		return withGlobals(glbs);
	}
	
	@Override 
	public boolean equals(ACell a) {
		if (a instanceof State) {
			State as=(State)a;
			return equals(as);
		} else {
			return Cells.equalsEncoding(this, a);
		}
	}
	
	/**
	 * Tests if this State is equal to another
	 * @param a State to compare with
	 * @return true if equal, false otherwise
	 */
	public boolean equals(State a) {
		if (this == a) return true; // important optimisation for e.g. hashmap equality
		if (a == null) return false;
		
		// fast check on cached hash
		Hash h=this.cachedHash();
		if (h!=null) {
			Hash ha=a.cachedHash();
			if (ha!=null) return Cells.equals(h, ha);
		}
		return values.equals(a.values);
	}

	/**
	 * Gets the Convex Coin value in the memory exchange pool
	 * @return Memory pool Convex Coin amount (coppers)
	 */
	public CVMLong getGlobalMemoryValue() {
		return (CVMLong)(getGlobals().get(GLOBAL_MEMORY_CVX));
	}

	/**
	 * Gets the amount of memory in the memory exchange pool
	 * @return Memory in pool, in bytes
	 */
	public CVMLong getGlobalMemoryPool() {
		return (CVMLong)(getGlobals().get(GLOBAL_MEMORY_MEM));
	}
	
	public double getMemoryPrice() {
		long pool=getGlobalMemoryPool().longValue();
		long value=getGlobalMemoryValue().longValue();
				
		return ((double)value)/pool;
	}
	
	private State withSchedule(Index<ABlob, AVector<ACell>> newSchedule) {
		if (getSchedule() == newSchedule) return this;
		return new State(values.assoc(3, newSchedule));
	}

	private State withGlobals(AVector<ACell> newGlobals) {
		if (newGlobals == getGlobals()) return this;
		return new State(values.assoc(2, newGlobals));
	}

	public State updateMemoryPool(long cvx, long mem) {
		AVector<ACell> r=getGlobals();
		r=r.assoc(GLOBAL_MEMORY_CVX, CVMLong.create(cvx));
		r=r.assoc(GLOBAL_MEMORY_MEM, CVMLong.create(mem));
		return withGlobals(r);
	}

	public boolean hasAccount(Address address) {
		long av=address.longValue();
		return (av>=0) &&(av<getAccounts().count());
	}

	public static AVector<State> statesAsOfRange(AVector<State> states, CVMLong timestamp, long interval, int count) {
		AVector<State> v = Vectors.empty();
	
		for (int i = 0; i < count; i++) {
			v = v.conj(stateAsOf(states, timestamp));
	
			timestamp = CVMLong.create(timestamp.longValue() + interval);
		}
	
		return v;
	}

	public static State stateAsOf(AVector<State> states, CVMLong timestamp) {
		return Utils.binarySearchLeftmost(states, State::getTimestamp, Comparator.comparingLong(CVMLong::longValue), timestamp);
	}

	@Override
	protected State withValues(AVector<ACell> newValues) {
		if (values==newValues) return this;
		return create(newValues);
	}

	public long getBlockNumber() {
		
		return RT.ensureLong(getGlobals().get(GLOBAL_BLOCK)).longValue();
	}








}
