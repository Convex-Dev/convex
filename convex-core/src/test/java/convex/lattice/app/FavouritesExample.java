package convex.lattice.app;

import java.util.function.Supplier;
import java.util.function.Function;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.ASet;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.SignedData;
import convex.core.data.prim.CVMLong;
import convex.core.util.Utils;
import convex.lattice.ASignedComponent;
import convex.lattice.KeyOwnedIndex;
import convex.lattice.MapComponent;
import convex.lattice.LatticeHost;
import convex.lattice.SetComponent;
import convex.lattice.SingleRegion;
import convex.lattice.ATimestampedComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.StampedCursor;
import convex.lattice.generic.SignedLattice;

/**
 * A complete favourites application assembled from standard lattice components.
 * Each public key owns a signed record containing a timestamp and a set of item IDs.
 * Local operations author numeric IDs; replicas may carry unfamiliar item values.
 * The host root and owner collection are indexes; each unsigned record is a hash map:
 * <pre>{@code
 * {:favourites {owner #Signed {:timestamp t :items #{item-ids}}}}
 * }</pre>
 *
 * <p>The composition has four responsibilities:</p>
 * <ul>
 *   <li>{@link FavouritesApp} serves only {@code :favourites}, preserving other host regions.</li>
 *   <li>{@link FavouritesIndex}, a {@link KeyOwnedIndex}, verifies ownership, stages the
 *       owner collection and opens each owner's record.</li>
 *   <li>{@link Favourites} signs local records with its explicitly supplied user's key.</li>
 *   <li>{@link ATimestampedComponent} orders whole records; {@link SetComponent} edits their items.</li>
 * </ul>
 *
 * <p>A changed local edit updates the items, stamps the record and signs it in one
 * atomic storage operation. Repeated user handles share that signed working state.
 * A user handle can fork the same domain API for a batch: edits then stamp private
 * unsigned state, and sync signs the reconciled record into the region. A nested
 * draft sync stops at its enclosing draft, without signing early. Local changes on
 * both sides conflict, at a draft's sync or a transaction's commit, since keeping one
 * whole record would lose the other's edits.
 * Incoming envelopes are verified and compared by their signed timestamps; a selected
 * envelope keeps its signature and is never stamped with the receiver's clock.
 * The newer record replaces the entire older record, so removed items stay removed.
 * This is a last-write-wins record, not a union of independently edited replica sets.</p>
 *
 * <p>Publication is explicit: {@code app.sync()} publishes the region to the host;
 * {@code host.sync()} handles host persistence/publication. Neither creating a user
 * handle nor syncing its embedded components publishes the region. Application
 * sync does not publish outstanding user drafts; each draft is explicitly synced
 * first. The main method demonstrates a fork alongside an atomic transaction.</p>
 *
 * <p>Run {@link #main(String[])} as a Java application (for example, Eclipse's
 * Run As &gt; Java Application). It edits two owners' favourites, publishes them,
 * and delivers the signed state to a second in-memory host. No disk store or
 * network is needed; persistence is covered by {@link FavouritesPersistenceTest}.</p>
 *
 * <p>The seeded keys and manually advanced clocks in tests are deterministic fixtures.
 * The application receives only a timestamp supplier, so it does not depend
 * on how time is maintained. Equal timestamps deliberately retain the local value
 * on incoming merges; tests advance time when an update must supersede a replica.</p>
 *
 * @see FavouritesApplicationTest
 * @see FavouritesPersistenceTest
 */
public final class FavouritesExample {
	private FavouritesExample() {}
	static final AKeyPair ALICE=AKeyPair.createSeeded(7310);
	static final AKeyPair BOB=AKeyPair.createSeeded(7311);
	static final AKeyPair CHARLIE=AKeyPair.createSeeded(7312);

	static final Keyword FAVOURITES=Keyword.intern("favourites");
	private static final Keyword ITEMS=Keyword.intern("items");
	static final Keyword TIMESTAMP=ATimestampedComponent.TIMESTAMP;

	/** Runs the complete example using the demo keys and the runtime clock. */
	public static void main(String[] args) {
		var host=LatticeHost.create();
		var app=host.addApplication(new FavouritesApp(host,Utils::getCurrentTimestampCell));

		// A domain fork stamps each edit privately and signs the completed batch on sync.
		var alice=app.user(ALICE).fork();
		alice.add(42);
		alice.add(7);
		alice.remove(42);
		alice.sync(); // One signature, into the region only.
		// A transaction reruns these operations on conflict instead of reconciling snapshots.
		app.user(BOB).execute(bob -> {
			bob.add(99);
			bob.add(100);
		}); // One signature at local commit; no explicit draft sync needed.
		System.out.println("Alice's favourites: "+alice.items());
		System.out.println("Bob's favourites: "+app.items(BOB.getAccountKey()));
		System.out.println("Host empty before publication: "+host.cursor().get().isEmpty());

		app.sync(); // Publishes only [:favourites]; host.sync() would persist a store-backed host.
		System.out.println("Host empty after publication: "+host.cursor().get().isEmpty());

		// A replica verifies and merges complete signed records without authoring them.
		var replicaHost=LatticeHost.create();
		var replica=replicaHost.addApplication(new FavouritesApp(replicaHost,Utils::getCurrentTimestampCell));
		replicaHost.merge(host.cursor().get());
		replica.sync();
		System.out.println("Alice on replica: "+replica.items(ALICE.getAccountKey()));
		System.out.println("Bob on replica: "+replica.items(BOB.getAccountKey()));
		System.out.println("Published hosts agree: "+host.cursor().get().equals(replicaHost.cursor().get()));
	}

	/**
	 * A root application serving an owner index at {@code [:favourites]}. The shared
	 * timestamp rule selects whole payloads during both incoming merge and publication
	 * conflicts. The region needs no signing capability to accept another user's record.
	 */
	static final class FavouritesApp extends SingleRegion<FavouritesIndex> {
		private final Supplier<CVMLong> getTimestamp;

		FavouritesApp(LatticeHost<Index<Keyword,ACell>> host,Supplier<CVMLong> getTimestamp) {
			// The region is the host index's entry, created by its first publication
			super(host.cursor(),FAVOURITES,(AForkableCursor<Index<AccountKey,SignedData<AHashMap<Keyword,ACell>>>> region) ->
				new FavouritesIndex(region).fork());
			this.getTimestamp=getTimestamp;
		}

		/**
		 * Shares the supplied region's pending state and destination; the clock is
		 * authoring policy. The application that made the region publishes it.
		 */
		FavouritesApp(LatticeHost<Index<Keyword,ACell>> host,
				FavouritesIndex shared,Supplier<CVMLong> getTimestamp) {
			super(host.cursor(),FAVOURITES,shared);
			this.getTimestamp=getTimestamp;
		}

		/** Opens a live authoring handle. An absent owner is created only by a changed edit. */
		Favourites user(AKeyPair user) {
			return component().user(user.getAccountKey(),user::signData,getTimestamp);
		}

		/** Reads the relayed field without assuming the remote owner's item representation. */
		ACell items(AccountKey user) {
			var record=component().get(user);
			return record==null?null:record.getValue().get(ITEMS);
		}
	}

	/**
	 * The owner index. {@link KeyOwnedIndex} checks that each envelope's signer matches
	 * its owner key. It checks only ownership, signatures and ordering metadata,
	 * preserving all payload fields even when a local domain view cannot interpret them.
	 */
	static final class FavouritesIndex extends KeyOwnedIndex<AHashMap<Keyword,ACell>> {
		FavouritesIndex(AForkableCursor<Index<AccountKey,SignedData<AHashMap<Keyword,ACell>>>> region) {
			super(region,ATimestampedComponent.lattice());
		}

		@Override public FavouritesIndex rebind(AForkableCursor<Index<AccountKey,SignedData<AHashMap<Keyword,ACell>>>> cursor) {
			return new FavouritesIndex(cursor);
		}
		@Override public FavouritesIndex fork() { return rebind(storage.fork()); }

		/**
		 * Opens a live view of an owner's record, signed with the supplied signer and
		 * stamped with the supplied clock. An absent record is created by its first changed edit.
		 */
		Favourites user(AccountKey owner,
				Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer,
				Supplier<CVMLong> getTimestamp) {
			return new Favourites(path(owner),signingFor(owner),signer,getTimestamp);
		}
	}

	/**
	 * A live view of one owner's record. Local writes pass through the embedded set,
	 * then the timestamp wrapper, then the signing boundary. All handles at this path
	 * observe the same edits. Calling fork creates the same domain API over a private
	 * unsigned draft; its sync signs once into the region, without publishing the app.
	 *
	 * <p>The set supplies ordinary collection operations. Timestamp ordering belongs
	 * to the whole record, so clearing items retains a newer signed record with an empty set rather
	 * than removing the owner entry and losing the evidence of deletion.</p>
	 */
	static final class Favourites extends ASignedComponent<AHashMap<Keyword,ACell>>
			implements TransactionalComponent<AHashMap<Keyword,ACell>,Favourites> {
		private final Supplier<CVMLong> getTimestamp;
		private final AForkableCursor<AHashMap<Keyword,ACell>> record;
		final SetComponent<ACell> itemSet;

		Favourites(AForkableCursor<SignedData<AHashMap<Keyword,ACell>>> destination,
				SignedLattice<AHashMap<Keyword,ACell>> rule,
				Function<AHashMap<Keyword,ACell>,SignedData<AHashMap<Keyword,ACell>>> signer,
				Supplier<CVMLong> getTimestamp) {
			// The application supplies this owner's signer; forks keep it at the destination.
			super(destination,rule,signer);
			this.getTimestamp=getTimestamp;
			// Wrap the base signing view once; every domain edit uses cursor().
			record=stamped(super.cursor(),getTimestamp);
			// The items are the record's entry, created by the first add
			itemSet=new Fields(cursor()).items();
		}

		private Favourites(AForkableCursor<AHashMap<Keyword,ACell>> cursor,
				SignedLattice<AHashMap<Keyword,ACell>> rule,Supplier<CVMLong> getTimestamp) {
			super(rule,cursor);
			this.getTimestamp=getTimestamp;
			record=stamped(super.cursor(),getTimestamp);
			itemSet=new Fields(cursor()).items();
		}

		@Override public Favourites rebind(AForkableCursor<AHashMap<Keyword,ACell>> cursor) {
			return new Favourites(cursor,lattice,getTimestamp);
		}
		@Override public Favourites fork() { return rebind(storage.fork()); }

		/** The record's fields, each made on its entry, which refuses a record that is not a map */
		private static final class Fields extends MapComponent<Keyword,ACell> {
			Fields(AForkableCursor<AHashMap<Keyword,ACell>> record) { super(record); }
			/** The items, created with the record by the first add */
			SetComponent<ACell> items() { return new SetComponent<>(entry(ITEMS)); }
		}

		/** The record's editing view, which stamps every changed write; an absent record reads as empty */
		private static AForkableCursor<AHashMap<Keyword,ACell>> stamped(AForkableCursor<AHashMap<Keyword,ACell>> record,
				Supplier<CVMLong> getTimestamp) {
			return StampedCursor.create(DefaultCursor.create(record,Maps.empty()),getTimestamp,ATimestampedComponent::stamp);
		}

		/** Direct local edits use the same timestamped path as the embedded set. */
		@Override protected AForkableCursor<AHashMap<Keyword,ACell>> cursor() { return record; }

		void add(long item) { itemSet.add(CVMLong.create(item)); }
		void remove(long item) { itemSet.remove(CVMLong.create(item)); }

		/** Returns null for missing items. Set operations preserve unfamiliar members. */
		ASet<ACell> items() { return itemSet.get(); }
	}

}
