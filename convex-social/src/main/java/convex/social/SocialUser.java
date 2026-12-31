package convex.social;

import java.util.function.Supplier;

import convex.auth.did.DID;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.prim.CVMLong;
import convex.lattice.ATimestampedComponent;
import convex.lattice.IndexComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.StampedCursor;
import convex.lattice.cursor.ThreeWayMerge;

/**
 * Index component for a single user's social state.
 *
 * <p>A {@code SocialUser} wraps a cursor at the {@link SocialLattice} level
 * (through the signing boundary). Writes are automatically signed by the
 * {@code SignedCursor} in the cursor chain. This component owns the per-user
 * level. Standard index paths preserve missing values on reads and apply
 * {@link #createContainer()} when a child edit needs to create this level.</p>
 *
 * <p>Provides domain-specific accessors:</p>
 * <ul>
 *   <li>{@link #feed()} — the user's post feed</li>
 *   <li>{@link #follows()} — the user's follow list</li>
 *   <li>{@link #profile()} — the user's public profile</li>
 * </ul>
 *
 * @see Social#user(AccountKey)
 */
public class SocialUser extends IndexComponent<Keyword, ACell> implements TransactionalComponent<Index<Keyword, ACell>,SocialUser> {
	private final Supplier<CVMLong> clock;


	private final AString ownerDid;

	SocialUser(AForkableCursor<Index<Keyword, ACell>> cursor, AString ownerDid, Supplier<CVMLong> clock) {
		super(cursor);
		this.ownerDid = ownerDid;
		this.clock=clock;
	}

	/**
	 * Gets this user's post feed.
	 *
	 * @return Feed cursor wrapper
	 */
	public Feed feed() {
		return new Feed(entry(SocialLattice.KEY_FEED),ownerDid,clock);
	}

	/**
	 * Gets this user's follow list. The {@code :following} section is a stamped
	 * layer, so this component wraps it before descending: every follow change
	 * re-stamps the section with the write clock, which is what lets its
	 * last-write-wins merge pick the freshest.
	 *
	 * @return Follows cursor wrapper
	 */
	public Follows follows() {
		AForkableCursor<Index<Keyword, ACell>> following=StampedCursor.create(
			entry(SocialLattice.KEY_FOLLOWING),
			clock,ATimestampedComponent::stamp);
		return new Following(following).follows(clock);
	}

	/** The stamped {@code :following} section, which binds the follow list to its own entry. */
	private static final class Following extends IndexComponent<Keyword, ACell> {
		Following(AForkableCursor<Index<Keyword, ACell>> cursor) { super(cursor); }

		Follows follows(Supplier<CVMLong> clock) {
			return new Follows(entry(SocialLattice.KEY_FOLLOWS),clock);
		}
	}

	/**
	 * Creates an isolated working copy of this user's unsigned social value.
	 * Multiple feed, profile and follow actions can be applied to the fork and
	 * {@link #sync() synced} through the owner boundary as one signed value,
	 * merged with {@link SocialLattice}.
	 *
	 * @return isolated working copy for this user
	 */
	@Override public SocialUser fork() {
		return rebind(storage.fork());
	}

	/** Gets this user's public profile. */
	public Profile profile() {
		return new Profile(entry(SocialLattice.KEY_PROFILE),clock);
	}

	/**
	 * Gets this user's account key.
	 *
	 * @return The owner's Ed25519 public key
	 */
	public AccountKey getOwnerKey() {
		return DID.keyFromDID(ownerDid);
	}

	/** Gets the stable social owner DID. */
	public AString getOwnerDID() {
		return ownerDid;
	}

	@Override
	public SocialUser rebind(AForkableCursor<Index<Keyword, ACell>> cursor) {
		return new SocialUser(cursor,ownerDid,clock);
	}

	/** Shared by user drafts and the enclosing collection's owner slots. */
	static final ThreeWayMerge<Index<Keyword,ACell>> RECONCILE=SocialLattice.INSTANCE;

	@Override
	protected Index<Keyword,ACell> reconcile(Index<Keyword,ACell> base,Index<Keyword,ACell> own,Index<Keyword,ACell> other) {
		return RECONCILE.merge(base,own,other);
	}
}
