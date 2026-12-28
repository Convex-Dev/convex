package convex.core.data;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import convex.core.exceptions.InvalidDataException;
import convex.core.exceptions.TODOException;
import convex.core.lang.RT;
import convex.core.util.Bits;
import convex.core.util.MergeFunction;
import convex.core.util.ThreeWayMerge;
import convex.core.util.Utils;

/**
 * Index node implementation, providing an efficient radix tree based immutable data structure for indexed access and sorting.
 * 
 * Supporting: 
 * 
 * <ul>
 * <li>An optional prefix string</li>
 * <li>An optional entry with this exact prefix </li>
 * <li>Up to 16 child entries at the next level of depth</li>
 * </ul>
 *
 * <p>Stack safety: recursive structural operations and traversals normally keep
 * traversal state on the Java stack. Recursion descends one node level per call,
 * which only approaches the {@link #MAX_DEPTH} bound on an adversarial "comb" whose
 * keys diverge at nearly every nibble. If that recursion overflows the thread
 * stack, the public entry point catches the {@link StackOverflowError} once the
 * stack has fully unwound and completes the operation with an explicit-stack
 * variant, as {@link ACell#getMemorySize()} does. Structural operations are pure,
 * so they simply restart; traversals resume from the number of entries already
 * delivered, so each callback completes exactly once (an entry whose own callback
 * overflowed is delivered again).</p>
 * <p>Rank access and seeking use iterative descent directly.</p>
 *
 * @param <K> Type of Keys
 * @param <V> Type of values
 */
public final class Index<K extends ABlobLike<?>, V extends ACell> extends AIndex<K, V> {

	@SuppressWarnings({ "unchecked", "rawtypes" })
	public static final Ref<Index>[] EMPTY_CHILDREN = new Ref[0];
	
	/**
	 * Maximum depth of an Index key, in hex digits. This permits keys up to
	 * 255 bytes, matching the common filesystem NAME_MAX boundary.
	 */
	public static final int MAX_DEPTH=510;
	
	/**
	 *  Maximum usable size of keys, in bytes
	 */
	private static final int MAX_KEY_BYTES=MAX_DEPTH/2;

	/**
	 * Empty Index singleton
	 */
	public static final Index<?, ?> EMPTY = Cells.intern(new Index<ABlobLike<?>, ACell>(0, null, EMPTY_CHILDREN,(short) 0, 0L));
	
	/**
	 * Entry for this node of the radix tree. Invariant assumption that the prefix
	 * is correct. Will be null if there is no entry at this node.
	 */
	private final MapEntry<K, V> entry;

	/**
	 * Depth of radix tree entry in number of hex digits.
	 *
	 * <p>A single-entry node does not encode its depth: it is the hex length of the
	 * entry key. When such a node is decoded with a non-embedded key the key is not
	 * loaded at decode time, so the depth is held as {@link #UNRESOLVED_DEPTH} and
	 * derived from the key on first use by {@link #getDepth()}. The cached value is
	 * idempotent and int writes are atomic, so the unsynchronised write is benign.</p>
	 */
	private int depth;

	/** Depth of a decoded single-entry node whose key has not yet been loaded. */
	static final int UNRESOLVED_DEPTH=-1;

	/**
	 * Mask of child entries, 16 bits for each hex digit that may be present.
	 */
	private final short mask;
	
	/**
	 * Child entries, i.e. nodes with keys where this node is a common prefix. Only contains children where mask is set.
	 * Child entries must have at least one entry.
	 */
	private final Ref<Index<K, V>>[] children;

	/**
	 * Cached prefix blob for entry-less nodes, lazily computed by getPrefix().
	 * Not part of the encoding. Nodes with an entry use the entry key directly.
	 */
	private ABlob cachedPrefix;

	@SuppressWarnings({ "rawtypes", "unchecked" })
	protected Index(long depth, MapEntry<K, V> entry, Ref<Index>[] entries,
			short mask, long count) {
		super(count);
		if (depth<UNRESOLVED_DEPTH||depth>MAX_DEPTH) throw new IllegalArgumentException("Index depth out of range: "+depth);
		if (depth==UNRESOLVED_DEPTH&&(count!=1||entry==null)) throw new IllegalArgumentException("Unresolved depth requires a single-entry node");
		this.depth = (int)depth;
		this.entry = entry;
		this.children = (Ref[]) entries;
		this.mask = mask;
	}
	
	@SuppressWarnings("rawtypes")
	public  static <K extends ABlobLike<?>, V extends ACell> Index<K, V> unsafeCreate(long depth, MapEntry<K, V> entry, Ref<Index>[] entries,
			int mask, long count) {
		return new Index<K,V>(depth,entry,entries,(short)mask,count);
	}

	@SuppressWarnings("unchecked")
	public static <K extends ABlobLike<?>, V extends ACell> Index<K, V> create(MapEntry<K, V> me) {
		ACell k=me.getKey();
		if (!(k instanceof ABlobLike)) return null; // check in case invalid key type
		long depth = effectiveLength((K)k);
		return new Index<K, V>(depth, me, EMPTY_CHILDREN, (short) 0, 1L);
	}

	public static <K extends ABlobLike<?>, V extends ACell> Index<K, V> create(K k, V v) {
		MapEntry<K, V> me = MapEntry.create(k, v);
		long hexLength = effectiveLength(k);
		return new Index<K, V>(hexLength, me, EMPTY_CHILDREN, (short) 0, 1L);
	}
	
	public static <K extends ABlobLike<?>, V extends ACell> Index<K, V> of(Object k, Object v) {
		return create(RT.cvm(k),RT.cvm(v));
	}
	
	@SuppressWarnings("unchecked")
	public static <K extends ABlobLike<?>, V extends ACell> Index<K, V> of(Object... kvs) {
		int n = kvs.length;
		if (Utils.isOdd(n)) throw new IllegalArgumentException("Even number of key + values required");
		Index<K, V> result = (Index<K, V>) EMPTY;
		for (int i = 0; i < n; i += 2) {
			V value=RT.cvm(kvs[i + 1]);
			result = result.assoc((K) kvs[i], value);
		}

		return (Index<K, V>) result;
	}

	@Override
	public boolean isCanonical() {
		return true;
	}
	
	@Override public final boolean isCVMValue() {
		return true;
	}

	@SuppressWarnings("unchecked")
	@Override
	protected Index<K,V> rebuildRefs(IRefFunction func) {
		MapEntry<K, V> newEntry = Ref.update(entry,func);
		Ref<Index<K, V>>[] newChildren = Ref.updateRefs(children, func);
		if ((entry == newEntry) && (children == newChildren)) return this;
		Index<K,V> result= new Index<K, V>(depth, newEntry, (Ref[])newChildren, mask, count);
		result.cachedPrefix=cachedPrefix; // a fact about the value, like the caches updateRefs carries
		return result;
	}

	@Override
	public V get(K key) {
		MapEntry<K, V> me = getEntry(key);
		if (me == null) return null;
		return me.getValue();
	}

	@Override
	public MapEntry<K, V> getEntry(K key) {
		if (key==null) return null;
		long kl = key.hexLength();
		Index<K,V> node=this;
		while (true) {
			long pl = node.getDepth();
			if (kl < pl) return null; // key is too short to start with current prefix

			if (kl == pl) {
				if (entryKeyMatch(key,node.entry)) return node.entry;
				if (pl<MAX_DEPTH) return null;
			}

			// At maximum depth all longer keys sharing the first 255 bytes alias.
			if (pl==MAX_DEPTH) {
				return entryKeyMatch(key,node.entry) ? node.entry : null;
			}

			int digit = key.getHexDigit(pl);
			Index<K,V> child=node.getChild(digit);
			if (child == null) return null;
			if (child.getDepth() <= pl) return null; // malformed: descent must make progress
			node=child;
		}
	}

	/**
	 * Gets the child for a specific digit, or null if not found.
	 *
	 * Returns null for a non-Index child, which is possible in malformed
	 * encodings: child refs are lazy so the type cannot be checked at decode time.
	 *
	 * @param digit
	 * @return
	 */
	@SuppressWarnings("unchecked")
	private Index<K, V> getChild(int digit) {
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) return null;
		ACell c = children[i].getValue();
		if (!(c instanceof Index)) return null;
		return (Index<K, V>) c;
	}

	@Override
	public int getRefCount() {
		// Refs as encoded, mirroring encodeRaw: an empty node has none, a single
		// entry contributes only its key and value, larger nodes add their children.
		// Keeps the encoding length invariant even for malformed nodes.
		if (count==0) return 0;
		int erc=Cells.refCount(entry); // note entry might be null
		if (count==1) return erc;
		return erc + children.length;
	}

	@SuppressWarnings("unchecked")
	@Override
	public <R extends ACell> Ref<R> getRef(int i) {
		if (count>0 && entry != null) {
			int erc = entry.getRefCount();
			if (i < erc) return entry.getRef(i);
			i -= erc;
		}
		if (count>1) {
			int cl = children.length;
			if (i < cl) return (Ref<R>) children[i];
		}
		throw new IndexOutOfBoundsException("No ref for index:" + i);
	}
	
	@SuppressWarnings("unchecked")
	public Index<K, V> assoc(ACell key, ACell value) {
		if (!(key instanceof ABlobLike)) return null;
		return assocEntry(MapEntry.create((K)key, (V)value));
	}

	/**
	 * Updates the value for a key, as {@link AMap#update(ACell, BiFunction, Object)}.
	 * A present key takes one descent; an absent key is inserted with {@link #assoc}.
	 *
	 * @param <A> Type of the function argument
	 * @param key Key to update
	 * @param function Function of the current value and the argument
	 * @param arg Argument passed to the function
	 * @return Updated Index, or null if the key is null
	 */
	@Override
	public <A> Index<K, V> update(K key, BiFunction<? super V, ? super A, ? extends V> function, A arg) {
		if (key==null) return null;
		Index<K,V> updated;
		try {
			updated=updatePresent(key,key.hexLength(),function,arg);
		} catch (StackOverflowError e) {
			// Fully unwound; the structure is immutable, so use the two stack-safe descents.
			return assoc(key,function.apply(get(key),arg));
		}
		if (updated!=null) return updated;
		return assoc(key,function.apply(null,arg));
	}

	@Override
	public Index<K, V> update(K key, UnaryOperator<V> function) {
		return update(key,(v,f) -> f.apply(v),function);
	}

	/**
	 * Replaces the value of a present key in one descent, following {@link #getEntry}.
	 * Builds the same cells as {@link #assoc} for that key.
	 *
	 * @return Updated Index, or null if the key is absent
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private <A> Index<K, V> updatePresent(K key, long kl, BiFunction<? super V, ? super A, ? extends V> function, A arg) {
		long pl=getDepth();
		if (kl<pl) return null;
		if ((kl==pl)||(pl==MAX_DEPTH)) {
			if (!entryKeyMatch(key,entry)) return null;
			V value=entry.getValue();
			V newValue=function.apply(value,arg);
			if (newValue==value) return this;
			MapEntry<K,V> e=MapEntry.create(key,newValue);
			return (count==1)?create(e):new Index<K,V>(getDepth(),e,(Ref[])children,mask,count);
		}
		int digit=key.getHexDigit(pl);
		Index<K,V> child=getChild(digit);
		if (child==null) return null;
		if (child.getDepth()<=pl) return null; // malformed: descent must make progress
		Index<K,V> newChild=child.updatePresent(key,kl,function,arg);
		if (newChild==null) return null;
		if (newChild==child) return this;
		return withChild(digit,child,newChild);
	}

	@Override
	public Index<K, V> dissoc(K k) {
		try {
			return dissocRecursive(k);
		} catch (StackOverflowError e) {
			// Fully unwound; the structure is immutable, so restart iteratively.
			return dissocDeep(k);
		}
	}

	/** Recursive dissociation, without an overflow handler at each level. */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private Index<K, V> dissocRecursive(K k) {
		if (count <= 1) {
			if (count == 0) return this; // Must already be empty singleton
			if (entryKeyMatch(k,entry)) {
				return empty();
			}
			return this; // leave existing entry in place
		}
		long pDepth = getDepth(); // hex depth of this node including prefix
		long kl = effectiveLength(k); // hex length of key to dissoc
		if (kl < pDepth) {
			// no match for sure, so no change
			return this;
		}
		if (kl == pDepth) {
			// need to check for match with current entry
			if (!entryKeyMatch(k,entry)) return this;
			// at this point have matched entry exactly. So need to remove it safely while
			// preserving invariants
			if (children.length == 1) {
				Index<K, V> c = (Index<K, V>) children[0].getValue();
				return c;
			} else {
				// Clearing current entry, keeping existing children (must be 2+)
				return new Index(getDepth(), null, children, mask, count - 1);
			}
		}
		// dissoc beyond current prefix length, so need to check children
		int digit = k.getHexDigit(pDepth);
		Index<K, V> oldChild = getChild(digit);
		if (oldChild == null) return this; // key miss (or malformed non-Index child)
		if (oldChild.getDepth() <= pDepth) return this; // malformed: child depth must increase, bounds recursion
		Index<K, V> newChild = oldChild.dissocRecursive(k);
		Index<K,V> r=this.withChild(digit, oldChild, newChild);

		return r;
	}

	/**
	 * Dissociation with an explicit path stack, used once {@link #dissocRecursive}
	 * has overflowed the thread stack. Package-private so tests can reach it directly.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	Index<K,V> dissocDeep(K k) {
		Index<K,V>[] parents=(Index<K,V>[])new Index[MAX_DEPTH+1];
		Index<K,V>[] oldChildren=(Index<K,V>[])new Index[MAX_DEPTH+1];
		byte[] childDigits=new byte[MAX_DEPTH+1];
		int pathLength=0;
		long kl=effectiveLength(k);
		Index<K,V> node=this;
		Index<K,V> result;

		while (true) {
			if (node.count<=1) {
				result=(node.count==1&&entryKeyMatch(k,node.entry)) ? empty() : node;
				break;
			}
			long pDepth=node.getDepth();
			if (kl<pDepth) {
				result=node;
				break;
			}
			if (kl==pDepth) {
				if (!entryKeyMatch(k,node.entry)) {
					result=node;
				} else if (node.children.length==1) {
					result=(Index<K,V>)node.children[0].getValue();
				} else {
					result=new Index(node.getDepth(),null,node.children,node.mask,node.count-1);
				}
				break;
			}

			int childDigit=k.getHexDigit(pDepth);
			Index<K,V> oldChild=node.getChild(childDigit);
			if (oldChild==null||oldChild.getDepth()<=pDepth) {
				result=node;
				break;
			}
			parents[pathLength]=node;
			oldChildren[pathLength]=oldChild;
			childDigits[pathLength]=(byte)childDigit;
			pathLength++;
			node=oldChild;
		}

		for (int i=pathLength-1;i>=0;i--) {
			Index<K,V> parent=parents[i];
			result=parent.withChild(childDigits[i]&0xFF,oldChildren[i],result);
		}
		return result;
	}

	/**
	 * Tests if two keys match (up to the maximum index key depth)
	 * @param a First key
	 * @param b second key
	 * @return True if keys match
	 */
	public static <K extends ABlobLike<?>>boolean keyMatch(K a, K b) {
		long n=a.count();
		if (n<MAX_KEY_BYTES) {
			return a.equalsBytes(b.toBlob());
		}
		if (b.count()<MAX_KEY_BYTES) return false;
		return a.hexMatch(b.toBlob(), 0, MAX_DEPTH)==MAX_DEPTH;

	}

	/**
	 * Tests if a key matches an entry's key, tolerating malformed entries.
	 *
	 * Decoded entry keys cannot be type-checked (entry refs are lazy), and generic
	 * erasure means any access via the K-typed getter would throw ClassCastException
	 * on a non-blob-like key. This helper checks the type on an untyped reference
	 * first, returning false (a deterministic miss) for malformed entries.
	 *
	 * @param key Key to look for (never null, correctly typed)
	 * @param me Entry to check (may be null, key may be any cell type)
	 * @return True if the entry is present with a matching blob-like key
	 */
	private static boolean entryKeyMatch(ABlobLike<?> key, MapEntry<?,?> me) {
		if (me==null) return false;
		ACell k=me.getKey();
		if (!(k instanceof ABlobLike)) return false; // malformed entry key
		return keyMatch(key,(ABlobLike<?>)k);
	}

	/**
	 * Common Prefix blob, must contain hex digits in range [0,depth).
	 *
	 * May contain more hex digits, this is irrelevant from the
	 * perspective of serialisation.
	 *
	 * Typically we populate with the key of the first entry added to avoid
	 * unnecessary blob instances being created. For entry-less nodes the result
	 * is cached, so repeated calls (e.g. during assoc descent) are O(1).
	 *
	 * Iterative rather than recursive, and returns Blob.EMPTY on malformed
	 * structure (non-Index child, missing entries): stack depth and hex digit
	 * reads must not depend on untrusted encodings.
	 */
	@SuppressWarnings("unchecked")
	private ABlob getPrefix() {
		if (entry!=null) return keyBlob(entry);
		ABlob result=cachedPrefix;
		if (result!=null) return result;
		// Walk to the first descendant entry or cached prefix.
		Index<K,V> node=this;
		while (true) {
			if (node.entry!=null) { result=keyBlob(node.entry); break; }
			result=node.cachedPrefix;
			if (result!=null) break;
			if (node.children.length==0) { result=Blob.EMPTY; break; } // only valid for EMPTY
			ACell c=node.children[0].getValue();
			if (!(c instanceof Index)) { result=Blob.EMPTY; break; } // malformed child
			node=(Index<K,V>)c;
		}
		// A second walk caches the path without allocating a temporary list.
		// Benign race: all threads compute the same immutable prefix.
		Index<K,V> end=node;
		node=this;
		while (node.entry==null && node.cachedPrefix==null) {
			node.cachedPrefix=result;
			if (node==end) break;
			node=(Index<K,V>)node.children[0].getValue();
		}
		return result;
	}

	/**
	 * Gets an entry's key as a Blob, or Blob.EMPTY if the key is not blob-like
	 * (possible in malformed encodings, since entry refs are lazy).
	 */
	private static ABlob keyBlob(MapEntry<?,?> me) {
		ACell k=me.getKey();
		if (!(k instanceof ABlobLike)) return Blob.EMPTY;
		return ((ABlobLike<?>)k).toBlob();
	}

	/**
	 * Progress of a traversal, so that it can resume after a stack overflow.
	 *
	 * @param <R> Accumulator type for reductions (unused by plain visits)
	 */
	private static final class Walk<R> {
		/** Number of entries whose visitor call has completed, in key order. */
		long done;
		/** Running accumulator for reductions, updated before {@link #done}. */
		R acc;
	}

	/**
	 * Visits every entry in key order (entry before children, children by digit,
	 * the same order as {@link #entryAt(long)}).
	 *
	 * The recursive walk is attempted first. If it overflows the thread stack,
	 * the visit resumes from the first entry whose visitor call did not complete,
	 * using the iterative {@link #entryAt(long)}. An entry whose own visitor call
	 * overflowed is therefore delivered again; every other entry is delivered
	 * exactly once.
	 *
	 * @param visitor Visitor returning false to stop the traversal early
	 * @param w Progress holder, fresh for each top-level traversal
	 * @return false if the visitor stopped the traversal, true otherwise
	 */
	private boolean walk(Predicate<? super MapEntry<K, V>> visitor, Walk<?> w) {
		try {
			return walkRecursive(visitor, w);
		} catch (StackOverflowError e) {
			// Fully unwound. Entries [0, w.done) have been delivered and completed.
		}
		for (long i = w.done; i < count; i++) {
			if (!visitor.test(entryAt(i))) return false;
			w.done++;
		}
		return true;
	}

	/** Recursive walk, without an overflow handler at each level. */
	private boolean walkRecursive(Predicate<? super MapEntry<K, V>> visitor, Walk<?> w) {
		if (entry != null) {
			if (!visitor.test(entry)) return false;
			w.done++; // no call between the visitor returning and this increment
		}
		for (int i = 0; i < children.length; i++) {
			if (!children[i].getValue().walkRecursive(visitor, w)) return false;
		}
		return true;
	}

	@Override
	protected void accumulateEntries(Collection<Entry<K, V>> h) {
		walk(me -> {
			h.add(me);
			return true;
		}, new Walk<Void>());
	}

	@Override
	protected void accumulateKeySet(Set<K> h) {
		walk(me -> {
			h.add(me.getKey());
			return true;
		}, new Walk<Void>());
	}

	@Override
	protected void accumulateValues(java.util.List<V> al) {
		walk(me -> {
			al.add(me.getValue());
			return true;
		}, new Walk<Void>());
	}

	@Override
	protected int copyKeys(ACell[] keys, int offset) {
		Walk<Void> progress=new Walk<>();
		walk(entry -> {
			// walk advances done only after this completes, so overflow recovery
			// retries the same output position if loading a key overflows the stack.
			keys[offset+(int)progress.done]=entry.getKey();
			return true;
		},progress);
		return offset+(int)count;
	}

	@Override
	public void forEach(BiConsumer<? super K, ? super V> action) {
		walk(me -> {
			action.accept(me.getKey(), me.getValue());
			return true;
		}, new Walk<Void>());
	}

	@Override
	public Index<K, V> assocEntry(MapEntry<K, V> e) {
		try {
			return assocEntry(e,0);
		} catch (StackOverflowError t) {
			// Fully unwound; the structure is immutable, so restart iteratively.
			return assocEntryDeep(e,0);
		}
	}
	
	/**
	 * Associates an entry, assuming the first {@code match} hex digits of the new key
	 * are already known to match all keys in this subtree (i.e. this node's prefix).
	 *
	 * The caller establishes this invariant structurally: descent into a child at
	 * digit position d implies the key matched the parent prefix up to depth d. This
	 * makes prefix matching incremental — each digit of the key is compared at most
	 * once over the whole descent, rather than re-matched from position 0 at every level.
	 *
	 * Robustness: encodings are not deep-validated on receipt, so a malformed Index
	 * (declared depth longer than the physical prefix, non-increasing child depths,
	 * non-blob keys, non-Index children) may reach this code. All hex digit reads are
	 * clamped to physical blob lengths, and detected impossibilities return null
	 * (deterministically), mirroring the invalid-key-type case. Results on malformed
	 * input are unspecified but deterministic, with no out-of-bounds reads.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private Index<K, V> assocEntry(MapEntry<K, V> e, long match) {
		if (count == 0L) return create(e);
		ACell maybeValidKey=e.getKey();
		if (!(maybeValidKey instanceof ABlobLike)) return null; // invalid key type!
		ABlobLike<?> k = (ABlobLike)maybeValidKey;

		long newKeyLength = effectiveLength(k); // hex length of new key, up to MAX_DEPTH
		ABlobLike prefix=getPrefix(); // prefix of current node (should be valid up to depth)
		long plen = effectiveLength(prefix);
		// Defensive clamps for malformed encodings: never read hex digits beyond the
		// physical length of either blob. For valid structures plen >= depth >= match,
		// so pDepth == depth and the clamps are no-ops.
		long pDepth = Math.min(getDepth(), plen);
		if (match > pDepth) match = pDepth;
		if (match > newKeyLength) match = newKeyLength;
		long mkl; // matched key length
		if (newKeyLength >= pDepth) {
			// constrain relevant key length by match with current prefix
			mkl = match + k.hexMatch(prefix, match, pDepth-match);
		} else {
			mkl = match + k.hexMatch(prefix, match, newKeyLength - match);
		}
		if (mkl < getDepth()) {
			// we collide at a point shorter than the current prefix length
			if (mkl >= plen) return null; // malformed: prefix physically shorter than declared depth
			if (mkl == newKeyLength) {
				// new key is subset of the current prefix, so split prefix at key position mkl
				// doesn't need to adjust child depths, since they are splitting at the same
				// point
				int splitDigit = prefix.getHexDigit(mkl);
				short splitMask = (short) (1 << splitDigit);
				Index<K, V> result = new Index<K, V>(mkl, e, new Ref[] { this.getRef() }, splitMask, count + 1);
				return result;
			} else {
				// we need to fork the current prefix in two at position mkl
				Index<K, V> branch1 = this;
				Index<K, V> branch2 = create(e);
				int d1 = prefix.getHexDigit(mkl);
				int d2 = k.getHexDigit(mkl);
				if (d1 > d2) {
					// swap to get in right order
					Index<K, V> temp = branch1;
					branch1 = branch2;
					branch2 = temp;
				}
				Ref[] newChildren = new Ref[] { branch1.getRef(), branch2.getRef() };
				short newMask = (short) ((1 << d1) | (1 << d2));
				Index<K, V> fork = new Index<K, V>(mkl, null, newChildren, newMask, count + 1L);
				return fork;
			}
		}
		// past the collision branch we must have mkl == depth == pDepth, hence:
		assert (newKeyLength >= getDepth());
		if (newKeyLength == getDepth()) {
			// we must have matched the current entry exactly
			if (entry == null) {
				// just add entry at this position
				return new Index<K, V>(getDepth(), e, (Ref[]) children, mask, count + 1);
			}
			if (sameEntry(entry, e)) return this;

			// swap entry, no need to change count
			return new Index<K, V>(getDepth(), e, (Ref[]) children, mask, count);
		}
		// at this point we have matched full prefix, but new key length is longer.
		// so we need to update (or add) exactly one child
		int childDigit = k.getHexDigit(getDepth());
		Index<K, V> oldChild = getChild(childDigit);
		Index<K, V> newChild;
		if (oldChild == null) {
			if (Bits.indexForDigit(childDigit, mask) >= 0) return null; // malformed: child ref is not an Index
			newChild = create(e); // Must be at least 1 beyond current prefix. Safe because pDepth < MAX_DEPTH
		} else {
			if (oldChild.getDepth() <= getDepth()) return null; // malformed: child depth must increase, bounds recursion
			// digits [0,depth) matched this node's prefix, so also match all child keys
			newChild = oldChild.assocEntry(e, getDepth());
			if (newChild == null) return null; // malformed structure detected in child
		}
		return withChild(childDigit, oldChild, newChild);
	}

	/**
	 * Association with an explicit path stack, used once the recursive
	 * {@link #assocEntry(MapEntry, long)} has overflowed the thread stack. This is a
	 * cold path: its arrays are sized for the maximum trie depth. Package-private so
	 * tests can reach it directly.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	Index<K,V> assocEntryDeep(MapEntry<K,V> e, long match) {
		ACell maybeValidKey=e.getKey();
		if (!(maybeValidKey instanceof ABlobLike)) return null;
		ABlobLike<?> k=(ABlobLike)maybeValidKey;
		long newKeyLength=effectiveLength(k);

		Index<K,V>[] parents=(Index<K,V>[])new Index[MAX_DEPTH+1];
		Index<K,V>[] oldChildren=(Index<K,V>[])new Index[MAX_DEPTH+1];
		byte[] childDigits=new byte[MAX_DEPTH+1];
		int pathLength=0;
		Index<K,V> node=this;
		Index<K,V> result;

		while (true) {
			if (node.count==0L) {
				result=create(e);
				break;
			}

			ABlobLike<?> prefix=node.getPrefix();
			long plen=effectiveLength(prefix);
			long pDepth=Math.min(node.getDepth(),plen);
			if (match>pDepth) match=pDepth;
			if (match>newKeyLength) match=newKeyLength;
			long mkl=match+k.hexMatch(prefix,match,Math.min(newKeyLength,pDepth)-match);

			if (mkl<node.getDepth()) {
				if (mkl>=plen) return null;
				if (mkl==newKeyLength) {
					int splitDigit=prefix.getHexDigit(mkl);
					short splitMask=(short)(1<<splitDigit);
					result=new Index<K,V>(mkl,e,new Ref[] { node.getRef() },splitMask,node.count+1);
				} else {
					Index<K,V> branch1=node;
					Index<K,V> branch2=create(e);
					int d1=prefix.getHexDigit(mkl);
					int d2=k.getHexDigit(mkl);
					if (d1>d2) {
						Index<K,V> temp=branch1;
						branch1=branch2;
						branch2=temp;
					}
					Ref[] newChildren=new Ref[] { branch1.getRef(),branch2.getRef() };
					short newMask=(short)((1<<d1)|(1<<d2));
					result=new Index<K,V>(mkl,null,newChildren,newMask,node.count+1L);
				}
				break;
			}

			assert newKeyLength>=node.getDepth();
			if (newKeyLength==node.getDepth()) {
				if (node.entry==null) {
					result=new Index<K,V>(node.getDepth(),e,(Ref[])node.children,node.mask,node.count+1);
				} else if (sameEntry(node.entry,e)) {
					result=node;
				} else {
					result=new Index<K,V>(node.getDepth(),e,(Ref[])node.children,node.mask,node.count);
				}
				break;
			}

			int childDigit=k.getHexDigit(node.getDepth());
			Index<K,V> oldChild=node.getChild(childDigit);
			if (oldChild==null) {
				if (Bits.indexForDigit(childDigit,node.mask)>=0) return null;
				result=node.withChild(childDigit,null,create(e));
				break;
			}
			if (oldChild.getDepth()<=node.getDepth()) return null;
			parents[pathLength]=node;
			oldChildren[pathLength]=oldChild;
			childDigits[pathLength]=(byte)childDigit;
			pathLength++;
			match=node.getDepth();
			node=oldChild;
		}

		for (int i=pathLength-1;i>=0;i--) {
			Index<K,V> parent=parents[i];
			result=parent.withChild(childDigits[i]&0xFF,oldChildren[i],result);
		}
		return result;
	}

	/**
	 * Updates this Index with a new child.
	 * 
	 * Either oldChild or newChild may be null. Empty maps are treated as null.
	 * 
	 * @param childDigit Digit for new child
	 * @param newChild
	 * @return Index with child removed, or null if Index was deleted entirely
	 */
	@SuppressWarnings({ "rawtypes", "unchecked", "null"})
	private Index<K, V> withChild(int childDigit, Index<K, V> oldChild, Index<K, V> newChild) {
		// consider empty children as null
		if (oldChild == EMPTY) oldChild = null;
		if (newChild == EMPTY) newChild = null;
		if (oldChild == newChild) return this;

		int n = children.length;
		// we need a new child array
		Ref[] newChildren = children;
		if (oldChild == null) {
			// definitely need a new entry
			newChildren = new Ref[n + 1];
			int newPos = Bits.positionForDigit(childDigit, mask);
			short newMask = (short) (mask | (1 << childDigit));

			System.arraycopy(children, 0, newChildren, 0, newPos); // earlier entries
			newChildren[newPos] = newChild.getRef();
			System.arraycopy(children, newPos, newChildren, newPos + 1, n - newPos); // later entries
			return new Index<K, V>(getDepth(), entry, newChildren, newMask,
					count + newChild.count());
		} else {
			// dealing with an existing child
			if (newChild == null) {
				// need to delete an existing child
				int delPos = Bits.positionForDigit(childDigit, mask);

				// handle special case where entry is null and we need to promote the one remaining child
				if (entry == null) {
					if (n == 2) {
						Index<K, V> rm = (Index<K, V>) children[1 - delPos].getValue();
						return rm;
					} 
				}
				newChildren = new Ref[n - 1];
				short newMask = (short) (mask & ~(1 << childDigit));
				System.arraycopy(children, 0, newChildren, 0, delPos); // earlier entries
				System.arraycopy(children, delPos + 1, newChildren, delPos, n - delPos - 1); // later entries
				return new Index<K, V>(getDepth(), entry, newChildren, newMask,
						count - oldChild.count());
			} else {
				// need to replace a child
				int childPos = Bits.positionForDigit(childDigit, mask);
				newChildren = children.clone();
				newChildren[childPos] = newChild.getRef();
				long newCount = count + newChild.count() - oldChild.count();
				return new Index<K, V>(getDepth(), entry, newChildren, mask, newCount);
			}
		}
	}

	@Override
	public <R> R reduceValues(BiFunction<? super R, ? super V, ? extends R> func, R initial) {
		Walk<R> w = new Walk<>();
		w.acc = initial;
		walk(me -> {
			w.acc = func.apply(w.acc, me.getValue());
			return true;
		}, w);
		return w.acc;
	}

	@Override
	public <R> R reduceEntries(BiFunction<? super R, MapEntry<K, V>, ? extends R> func, R initial) {
		Walk<R> w = new Walk<>();
		w.acc = initial;
		walk(me -> {
			w.acc = func.apply(w.acc, me);
			return true;
		}, w);
		return w.acc;
	}

	@Override
	public Index<K, V> filterValues(Predicate<V> pred) {
		try {
			return filterValuesRecursive(pred);
		} catch (StackOverflowError e) {
			// Fully unwound; the structure is immutable, so restart iteratively.
			// The predicate is re-applied to entries already tested.
		}
		Index<K,V> result=this;
		for (long i=0;i<count;i++) {
			MapEntry<K,V> me=entryAt(i);
			if (!pred.test(me.getValue())) {
				result=result.dissocDeep(me.getKey());
				if (result==null) return empty();
			}
		}
		return result;
	}

	/** Recursive filter, without an overflow handler at each level. */
	private Index<K, V> filterValuesRecursive(Predicate<V> pred) {
		Index<K, V> r=this;
		for (int i=0; i<16; i++) {
			if (r==null) break; // might be null from dissoc
			Index<K,V> oldChild=r.getChild(i);
			if (oldChild==null) continue;
			Index<K,V> newChild=oldChild.filterValuesRecursive(pred);
			r=r.withChild(i, oldChild, newChild);
		}
		
		// check entry at this level. A child might have moved here during the above loop!
		if (r!=null) {
			if ((r.entry!=null)&&!pred.test(r.entry.getValue())) r=r.dissocRecursive(r.entry.getKey());
		}
		
		// check if whole Index was emptied
		if (r==null) {
			// everything deleted, but need 
			return empty();
		}
		return r;
	}

	@Override
	public int encode(byte[] bs, int pos) {
		bs[pos++]=Tag.INDEX;
		return encodeRaw(bs,pos);
	}

	@Override
	public int encodeRaw(byte[] bs, int pos) {
		pos = Format.writeVLQCount(bs,pos, count);
		if (count == 0) return pos; // nothing more to know... this must be the empty singleton

		if (count == 1) {
			// directly encode single entry
			pos=entry.getKeyRef().encode(bs,pos);
			pos=entry.getValueRef().encode(bs,pos);
			return pos; // must be a single entry, exit early
		} else {
			if (entry==null) {
				bs[pos++]=Tag.NULL; // no entry present
			} else {
				bs[pos++]=Tag.VECTOR;
				pos=entry.getKeyRef().encode(bs,pos);
				pos=entry.getValueRef().encode(bs,pos);
			}
		}

		// We only have a meaningful depth if more than one entry. Preserve the
		// historical one-byte fast path; extended depths use canonical VLQ.
		if (getDepth() < 128) {
			bs[pos++] = (byte)getDepth();
		} else {
			pos = Format.writeVLQCount(bs,pos,getDepth());
		}
		
		// write mask
		pos = Utils.writeShort(bs,pos,mask);

		// finally write children
		int n = children.length;
		for (int i = 0; i < n; i++) {
			pos = encodeChild(bs,pos,i);
		}
		return pos;
	}
	
	@Override
	public int calcHeaderLength() {
		// tag plus VLQ count; multiple entries add the entry marker, VLQ depth and mask
		int hl=1+Format.getVLQCountLength(count);
		if (count>1) hl+=1+Format.getVLQCountLength(depth)+2;
		return hl;
	}
	
	private int encodeChild(byte[] bs, int pos, int i) {
		Ref<Index<K, V>> cref = children[i];
		return cref.encode(bs, pos);
		
		// TODO: maybe compress single entries?
//		AIndex<K, V> c=cref.getValue();
//		if (c.count==1) {
//			MapEntry<K,V> me=c.entryAt(0);
//			pos = me.getRef().encode(bs, pos);
//		} else {
//			pos = cref.encode(bs,pos);
//		}
//		return pos;
	}
		
	@Override
	protected MapEntry<K, V> getEntryByHash(Hash hash) {
		throw new UnsupportedOperationException();
	}

	/** Whether an entry given to assoc has the identical key and the identical value as the entry held. */
	private static <K extends ACell, V extends ACell> boolean sameEntry(MapEntry<K, V> held, MapEntry<K, V> e) {
		if (held == e) return true;
		return identical(held.getKeyRef(), e.getKeyRef()) && identical(held.getValueRef(), e.getValueRef());
	}

	/** Whether two references are known, without a store read, to hold the identical object. */
	private static <T extends ACell> boolean identical(Ref<T> held, Ref<T> given) {
		if (held == given) return true;
		// Not read back: an unloaded reference counts as a change, though a read might find the identical object
		if (unloaded(held) || unloaded(given)) return false;
		return held.getValue() == given.getValue();
	}

	private static boolean unloaded(Ref<?> ref) {
		return (ref instanceof RefSoft<?> soft) && !soft.hasReference();
	}

	private static long effectiveLength(ABlobLike<?> prefix) {
		return Math.min(MAX_DEPTH, prefix.hexLength());
	}

	/**
	 * Gets the depth of this Index node, i.e. the hex length of the common prefix (up to MAX_DEPTH)
	 * 
	 * @return
	 */
	long getDepth() {
		int d=depth;
		if (d!=UNRESOLVED_DEPTH) return d;
		// Decoded single-entry node: the depth is the entry key's hex length
		ACell k=(entry==null)?null:entry.getKey();
		d=(k instanceof ABlobLike<?> key)?(int)effectiveLength(key):0;
		depth=d;
		return d;
	}

	@Override
	public void validateCell() throws InvalidDataException {
		if (count == 0) {
			if (this != EMPTY) throw new InvalidDataException("Non-singleton empty Index", this);
			return;
		} else if (count == 1) {
			if (entry == null) throw new InvalidDataException("Single entry Index with null entry?", this);
			if (mask != 0) throw new InvalidDataException("Single entry Index with child mask?", this);
			return;
		}
		
		long pDepth=getDepth();
		if (pDepth>MAX_DEPTH) throw new InvalidDataException("Excessive Prefix Depth beyond MAX_DEPTH", this);
		if (pDepth==MAX_DEPTH) {
			if (count!=1) throw new InvalidDataException("Can only have a single entry at MAX_DEPTH",this);
		}
		
		// at least count 2 from this point
		int cn = Utils.bitCount(mask);
		if (cn != children.length) throw new InvalidDataException(
				"Illegal mask: " + Utils.toHexString(mask) + " for given number of children: " + children.length, this);

		if (entry != null) {
			entry.validateCell();
			if (cn == 0)
				throw new InvalidDataException("Index with entry and count=" + count + " must have children", this);
		} else {
			if (cn <= 1) throw new InvalidDataException(
					"Index with no entry and count=" + count + " must have two or more children", this);
		}
	}
	
	@SuppressWarnings("unchecked")
	@Override
	public void validateStructure() throws InvalidDataException {
		// Decoding bounds the depth. A child deeper than this node holds a longer prefix,
		// so this node's prefix is at least as long as its depth.
		if (entry!=null) {
			ABlobLike<K> k=RT.ensureBlobLike(entry.getKey());
			if (k==null) throw new InvalidDataException("Invalid entry key type: "+Utils.getClassName(entry.getKey()),this);
			if (getDepth()!=effectiveLength(k)) throw new InvalidDataException("Entry at inconsistent depth",this);
		}

		ABlobLike<?> prefix=getPrefix();

		long ecount = (entry == null) ? 0 : 1;
		int n = children.length;
		for (int i = 0; i < n; i++) {
			ACell o = children[i].getValue();
			if (!(o instanceof Index))
				throw new InvalidDataException("Illegal Index child type: " + Utils.getClass(o), this);
			Index<K, V> c = (Index<K, V>) o;

			long ccount=c.count();
			// An empty child has depth 0, so fails the depth check
			if (c.getDepth() <= getDepth()) {
				throw new InvalidDataException("Child must have greater depth than parent", this);
			}
			
			ABlobLike<?> childPrefix=c.getPrefix();
			long ml=prefix.hexMatch(childPrefix, 0, getDepth());
			if (ml<getDepth()) throw new InvalidDataException("Child does not have matching common prefix", this);
			
			// check child has correct digit for mask position
			int digit=childPrefix.getHexDigit(getDepth());
			if (i!=Bits.indexForDigit(digit, mask)) throw new InvalidDataException("Child does not have correct digit", this);

			ecount += ccount;
		}

		if (count != ecount) throw new InvalidDataException("Bad entry count: " + ecount + " expected: " + count, this);
	}


	@SuppressWarnings("unchecked")
	@Override
	public Index<K, V> empty() {
		return (Index<K, V>) EMPTY;
	}
	
	/**
	 * Return an empty Index (with no elements)
	 * @param <K> Type of keys
	 * @param <V> Type of Values
	 * @return Empty Index instance (singleton)
	 */
	@SuppressWarnings("unchecked")
	public static final <K extends ABlobLike<?>, V extends ACell> Index<K, V> none() {
		return (Index<K, V>) EMPTY;
	}

	@Override
	public MapEntry<K, V> entryAt(long ix) {
		Index<K,V> node=this;
		while (true) {
			if (node.entry != null) {
				if (ix == 0L) return node.entry;
				ix--;
			}
			Index<K,V> next=null;
			for (int i = 0; i < node.children.length; i++) {
				ACell cell = node.children[i].getValue();
				if (!(cell instanceof Index)) continue; // malformed child, treat as empty
				@SuppressWarnings("unchecked")
				Index<K,V> child=(Index<K,V>)cell;
				long cc=child.count();
				if (ix < cc) {
					next=child;
					break;
				}
				ix-=cc;
			}
			if (next==null) throw new IndexOutOfBoundsException((int)ix);
			node=next;
		}
	}

	/**
	 * Slices this Index, starting at the specified position
	 * 
	 * Removes n leading entries from this Index, in key order.
	 * 
	 * @param start Start position of entries to keep
	 * @return Updated Index with leading entries removed, or null if invalid slice
	 */
	@Override
	public Index<K, V> slice(long start) {
		return slice(start,count);
	}
	
	/**
	 * Returns a slice of this Index in key order. Whole subtrees are shared; only
	 * the two boundary paths are rebuilt. Work and allocation are bounded by tree
	 * depth (at most 16 children examined per node), not the number of entries
	 * retained or removed. No keys or values need to be inspected.
	 * Use {@code slice(seek(lower),seek(upper))} for the key range
	 * {@code [lower,upper)}, whether or not either bound is present.
	 * Recursive boundary traversal falls back to iteration on stack overflow.
	 * 
	 * @param start Start position of slice (inclusive)
	 * @param end End position of slice (exclusive)
	 * @return Slice of Index, or null if invalid slice
	 */
	@Override
	public Index<K, V> slice(long start, long end) {
		if ((start<0)||(end>count)) return null;
		if (end<start) return null;
		long n=end-start;
		if (n==0) return empty();
		if (n==count) return this;
		try {
			return sliceRecursive(start,end);
		} catch (StackOverflowError e) {
			// Fully unwound; no partial result has escaped, so restart iteratively.
			return sliceDeep(start,end);
		}
	}

	/** Retains a non-empty partial range, recursing only into boundary children. */
	@SuppressWarnings({"rawtypes","unchecked"})
	private Index<K,V> sliceRecursive(long start,long end) {
		long position=entry==null?0:1;
		int from=0, remaining=mask&0xffff;
		while (position<end && from<children.length) {
			long after=position+children[from].getValue().count;
			if (after>start) break;
			position=after;
			from++;
			remaining&=remaining-1;
		}
		int to=from, selected=remaining;
		long after=position, lastStart=position;
		while (to<children.length && after<end) {
			lastStart=after;
			after+=children[to++].getValue().count;
			remaining&=remaining-1;
		}
		if (after<end) throw new IllegalStateException("Inconsistent Index count");
		Ref<Index<K,V>>[] refs=Arrays.copyOfRange(children,from,to);
		// The selected interior children are complete. Only the first and last
		// can need trimming; when they coincide, recurse just once.
		if (refs.length>0) {
			Index<K,V> child=refs[0].getValue();
			long lo=Math.max(0,start-position), hi=Math.min(child.count,end-position);
			if (lo!=0 || hi!=child.count) {
				if (child.getDepth()<=getDepth()) throw new IllegalStateException("Non-increasing Index depth");
				refs[0]=child.sliceRecursive(lo,hi).getRef();
			}
			if (refs.length>1 && end<after) {
				child=refs[refs.length-1].getValue();
				if (child.getDepth()<=getDepth()) throw new IllegalStateException("Non-increasing Index depth");
				refs[refs.length-1]=child.sliceRecursive(0,end-lastStart).getRef();
			}
		}
		MapEntry<K,V> retained=start==0?entry:null;
		if (retained==null && refs.length==1) return refs[0].getValue();
		return new Index<>(getDepth(),retained,(Ref[])refs,(short)(selected&~remaining),end-start);
	}

	/** Iterative fallback for a non-empty partial range after recursive overflow. */
	private Index<K,V> sliceDeep(long start,long end) {
		SliceFrame<K,V> frame=new SliceFrame<>(this,start,end,null);
		while (true) {
			if (frame.next<frame.refs.length) {
				Index<K,V> child=frame.refs[frame.next++].getValue();
				long lo=Math.max(0,frame.start-frame.position);
				long hi=Math.min(child.count,frame.end-frame.position);
				frame.position+=child.count;
				if (lo==0 && hi==child.count) continue; // preserve the original Ref
				if (child.getDepth()<=frame.node.getDepth()) {
					throw new IllegalStateException("Non-increasing Index depth");
				}
				frame=new SliceFrame<>(child,lo,hi,frame);
			} else {
				Index<K,V> result=frame.build();
				frame=frame.parent;
				if (frame==null) return result;
				frame.refs[frame.next-1]=result.getRef();
			}
		}
	}

	/**
	 * Concatenates two strictly ordered key ranges. Every key in this Index must
	 * precede every key in {@code right}, using Index's effective 255-byte keys.
	 * Empty indexes are identities. Values, including nil, are preserved unchanged.
	 * For any valid cut, {@code slice(0,cut).concat(slice(cut))} equals this Index.
	 *
	 * <p>Checks only the last left and first right keys, then shares whole subtrees
	 * and rebuilds the joining boundary path. Work and allocation are bounded by
	 * tree depth, with an iterative fallback on stack overflow and no per-entry
	 * merge callbacks.</p>
	 *
	 * @param right Index to append in key order
	 * @return Concatenated Index
	 * @throws IllegalArgumentException If the non-empty ranges overlap or are reversed
	 * @throws NullPointerException If right is null
	 */
	public Index<K,V> concat(Index<K,V> right) {
		Objects.requireNonNull(right);
		if (count==0) return right;
		if (right.count==0) return this;

		// Follow the outer edges directly: sibling counts and values are irrelevant.
		Index<K,V> last=this;
		while (last.children.length>0) last=last.children[last.children.length-1].getValue();
		K leftKey=last.entry.getKey();
		K rightKey=right.entryAt(0).getKey();
		long leftLength=effectiveLength(leftKey), rightLength=effectiveLength(rightKey);
		long shared=leftKey.hexMatch(rightKey,0,Math.min(leftLength,rightLength));
		if (shared==rightLength || (shared<leftLength && leftKey.getHexDigit(shared)>=rightKey.getHexDigit(shared))) {
			throw new IllegalArgumentException("Index concat requires strictly increasing key ranges");
		}
		try {
			return concatRecursive(right,shared,leftKey,rightKey);
		} catch (StackOverflowError e) {
			// The ranges are already checked; restart the pure join after unwinding.
			return concatDeep(right,shared,leftKey,rightKey);
		}
	}

	/** Joins already ordered ranges, recursing only into an overlapping child pair. */
	@SuppressWarnings({"rawtypes","unchecked"})
	private Index<K,V> concatRecursive(Index<K,V> right,long shared,K leftKey,K rightKey) {
		long depth=Math.min(shared,Math.min(getDepth(),right.getDepth()));
		boolean alignedLeft=getDepth()==depth, alignedRight=right.getDepth()==depth;
		int lm=alignedLeft?(mask&0xffff):(1<<leftKey.getHexDigit(depth));
		int rm=alignedRight?(right.mask&0xffff):(1<<rightKey.getHexDigit(depth));
		int ln=alignedLeft?children.length:1, rn=alignedRight?right.children.length:1;
		boolean overlap=(lm&rm)!=0;
		Index<K,V> joined=null;
		if (overlap) {
			Index<K,V> a=alignedLeft?children[ln-1].getValue():this;
			Index<K,V> b=alignedRight?right.children[0].getValue():right;
			if (a.getDepth()<=depth || b.getDepth()<=depth) throw new IllegalStateException("Non-increasing Index depth");
			joined=a.concatRecursive(b,shared,leftKey,rightKey);
		}
		Ref<Index<K,V>>[] refs=new Ref[ln+rn-(overlap?1:0)];
		if (alignedLeft) System.arraycopy(children,0,refs,0,ln);
		else refs[0]=getRef();
		int offset=overlap?ln-1:ln;
		if (alignedRight) System.arraycopy(right.children,0,refs,offset,rn);
		else refs[offset]=right.getRef();
		if (overlap) refs[offset]=joined.getRef();
		// A prefix entry precedes its descendants, so it can only come from the left.
		return new Index<K,V>(depth,alignedLeft?entry:null,(Ref[])refs,(short)(lm|rm),count+right.count);
	}

	/** Iterative fallback for already ordered ranges after recursive overflow. */
	private Index<K,V> concatDeep(Index<K,V> right,long shared,K leftKey,K rightKey) {
		Index<K,V> left=this;
		ConcatFrame<K,V> frame=null;
		while (true) {
			// The boundary keys remain representatives of both ranges at every level.
			// Join where either root branches, or where the boundary keys diverge.
			long depth=Math.min(shared,Math.min(left.getDepth(),right.getDepth()));
			if (frame!=null && depth<=frame.depth) throw new IllegalStateException("Non-increasing Index depth");
			frame=new ConcatFrame<>(left,right,depth,leftKey,rightKey,frame);
			if (frame.leftBoundary==null) break;
			left=frame.leftBoundary.getValue();
			right=frame.refs[frame.boundary].getValue();
		}
		Index<K,V> result=frame.build();
		while ((frame=frame.parent)!=null) {
			frame.refs[frame.boundary]=result.getRef();
			result=frame.build();
		}
		return result;
	}

	/** Fallback join state at one radix depth; only the boundary child pair overlaps. */
	private static final class ConcatFrame<K extends ABlobLike<?>,V extends ACell> {
		final ConcatFrame<K,V> parent;
		final long depth,count;
		final MapEntry<K,V> entry;
		final short mask;
		final Ref<Index<K,V>>[] refs;
		final int boundary;
		final Ref<Index<K,V>> leftBoundary;

		@SuppressWarnings({"rawtypes","unchecked"})
		ConcatFrame(Index<K,V> left,Index<K,V> right,long depth,K leftKey,K rightKey,ConcatFrame<K,V> parent) {
			this.parent=parent;
			this.depth=depth;
			count=left.count+right.count;
			boolean alignedLeft=left.getDepth()==depth, alignedRight=right.getDepth()==depth;
			// A prefix entry precedes its descendants, so only the left range can
			// supply an entry at the join depth. A deeper root stays a whole child.
			entry=alignedLeft?left.entry:null;
			int lm=alignedLeft?(left.mask&0xffff):(1<<leftKey.getHexDigit(depth));
			int rm=alignedRight?(right.mask&0xffff):(1<<rightKey.getHexDigit(depth));
			mask=(short)(lm|rm);
			int ln=alignedLeft?left.children.length:1, rn=alignedRight?right.children.length:1;
			boolean overlap=(lm&rm)!=0;
			boundary=overlap?ln-1:-1;
			refs=new Ref[ln+rn-(overlap?1:0)];
			if (alignedLeft) System.arraycopy(left.children,0,refs,0,ln);
			else refs[0]=left.getRef();
			// Save the left overlap before the right copy occupies its slot. The
			// caller joins that pair and replaces the slot while unwinding.
			leftBoundary=overlap?refs[boundary]:null;
			int offset=overlap?boundary:ln;
			if (alignedRight) System.arraycopy(right.children,0,refs,offset,rn);
			else refs[offset]=right.getRef();
		}

		@SuppressWarnings({"rawtypes","unchecked"})
		Index<K,V> build() {
			return new Index<>(depth,entry,(Ref[])refs,mask,count);
		}
	}

	/** Fallback slice state for a partially retained node. Only boundaries need work. */
	private static final class SliceFrame<K extends ABlobLike<?>,V extends ACell> {
		final Index<K,V> node;
		final SliceFrame<K,V> parent;
		final long start,end;
		final Ref<Index<K,V>>[] refs;
		final short mask;
		long position;
		int next;

		SliceFrame(Index<K,V> node,long start,long end,SliceFrame<K,V> parent) {
			this.node=node;
			this.parent=parent;
			this.start=start;
			this.end=end;
			// All positions are relative to this node. Select the contiguous child
			// range first; the caller trims only its partially retained boundaries.
			position=node.entry==null?0:1;
			int from=0, remaining=node.mask&0xffff;
			while (position<end && from<node.children.length) {
				long after=position+node.children[from].getValue().count;
				if (after>start) break;
				position=after;
				from++;
				remaining&=remaining-1;
			}
			int to=from, selected=remaining;
			long after=position;
			while (to<node.children.length && after<end) {
				after+=node.children[to++].getValue().count;
				remaining&=remaining-1;
			}
			if (after<end) throw new IllegalStateException("Inconsistent Index count");
			mask=(short)(selected&~remaining);
			refs=Arrays.copyOfRange(node.children,from,to);
		}

		@SuppressWarnings({"rawtypes","unchecked"})
		Index<K,V> build() {
			MapEntry<K,V> entry=start==0?node.entry:null;
			if (entry==null && refs.length==1) return refs[0].getValue();
			return new Index<>(node.getDepth(),entry,(Ref[])refs,mask,end-start);
		}
	}
	
	@SuppressWarnings("unchecked")
	@Override
	public boolean equals(ACell a) {
		if (this == a) return true; // important optimisation for e.g. hashmap equality
		if (!(a instanceof Index)) return false;
		// Must be a Index
		return equals((Index<K,V>)a);
	}
	
	/**
	 * Checks this Index for equality with another Index 
	 * 
	 * @param a Index to compare with
	 * @return true if maps are equal, false otherwise.
	 */
	public boolean equals(Index<K, V> a) {
		if (this == a) return true;
		if (a==null) return false;
		long n=count;
		if (n != a.count) return false;
		if (mask!=a.mask) return false;
		if ((n>1)&&(getDepth()!=a.getDepth())) return false; // encoded only with more than one entry

		Hash h=cachedHash();
		if (h!=null) {
			Hash ha=a.cachedHash();
			if (ha!=null) return h.equals(ha);
		}

		// A branch node compares by hash, which any parent encoding or store needs
		// anyway, so the work is kept. An embedded node compares its entry and
		// children through their refs, since no encoding ever needs its hash.
		if (!compareAsEmbedded(a)) return getHash().equals(a.getHash());
		MapEntry<K, V> e=entry;
		MapEntry<K, V> ae=a.entry;
		if (e!=ae) {
			if ((e==null)||(ae==null)) return false;
			if (!e.equals(ae)) return false;
		}
		int cn=children.length;
		for (int i=0; i<cn; i++) {
			if (!children[i].equals(a.children[i])) return false;
		}
		return true;
	}

	@Override
	public byte getTag() {
		return Tag.INDEX;
	}

	@Override
	public ACell toCanonical() {
		return this;
	}

	@Override
	public boolean containsValue(ACell value) {
		// walk returns false only when the visitor stopped it, i.e. on a match
		return !walk(me -> !Cells.equals(value, me.getValue()), new Walk<Void>());
	}

	@SuppressWarnings("unchecked")
	public static <R extends AIndex<K, V>, K extends ABlobLike<?>, V extends ACell> R create(HashMap<K, V> map) {
		Index<K,V> result=(Index<K, V>) EMPTY;
		for (Map.Entry<K,V> me: map.entrySet()) {
			result=result.assoc(me.getKey(), me.getValue());
			if (result==null) return null;
		}
		return (R) result;
	}
	
	@SuppressWarnings("unchecked")
	public static <R extends AIndex<K, V>, K extends ABlobLike<?>, V extends ACell> R create(AHashMap<K, V> map) {
		Index<K,V> result=(Index<K, V>) EMPTY;
		long n=map.count();
		for (long i=0; i<n; i++) {
			MapEntry<K,V> me=map.entryAt(i);
			result=result.assoc(me.getKey(), me.getValue());
			if (result==null) return null;
		}
		return (R) result;
	}

	public HashMap<K, V> toHashMap() {
		int n=size();
		HashMap<K, V> hm=new HashMap<>(n);
		for (int i=0; i<n; i++) {
			MapEntry<K, V> entry=entryAt(i);
			K key=entry.getKey();
			hm.put(key, entry.getValue());
		}
		return hm;
	}

	/** Internal ordinary-merge mode: keep both single sides, replace whole matching entries. */
	private static final MergeFunction<ACell> OVERWRITE = (a, b) -> b;

	/**
	 * Ordinary right-biased merge. Index operands share unchanged radix branches;
	 * other maps retain the entry-insertion conversion path. Unlike callback
	 * merges, an incoming nil is a stored value, and the incoming key is retained.
	 */
	@SuppressWarnings("unchecked")
	@Override
	public Index<K, V> merge(AMap<K, V> b) {
		if (b == this || b.count() == 0) return this;
		if (!(b instanceof Index)) return (Index<K, V>) super.merge(b);
		Index<K, V> other = (Index<K, V>) b;
		if (count == 0) return other;
		if (other.count == 1) return assocEntry(other.entry);
		MergeFunction<V> mode = (MergeFunction<V>) OVERWRITE;
		try {
			return mergeNode(this, other, mode);
		} catch (StackOverflowError e) {
			return mergeIntoDeep(this, other, mode);
		}
	}

	@Override
	public void visitDifferences(AMap<K,V> after,AMap<?,?> selection,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		if (!(after instanceof Index<K,V> next) || (selection!=null && !(selection instanceof Index))) {
			throw new IllegalArgumentException("Expected indexes");
		}
		Objects.requireNonNull(visitor);
		if ((selection!=null && selection.isEmpty()) || sameRoot(next)) return;
		visitChanges(this,next,(Index<?,?>)selection,visitor,0,0);
	}

	/** Only needed below the recursive depth limit. Keep child refs lazy until their turn. */
	private record Pending<K extends ABlobLike<?>,V extends ACell>(Ref<Index<K,V>> before,Ref<Index<K,V>> after,
			Ref<? extends Index<?,?>> selection,long split,Pending<K,V> rest) {}

	private static <K extends ABlobLike<?>,V extends ACell> void visitChanges(Index<K,V> before,Index<K,V> after,
			Index<?,?> selection,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor,long prefix,int level) {
		Pending<K,V> pending=null;
		for (;;) {
			long split=Math.min(before.branchDepth(),after.branchDepth());
			if (selection!=null) split=Math.min(split,selection.branchDepth());
			if (split<prefix) throw new IllegalArgumentException("Non-increasing Index depth");
			// A compressed node need not store its prefix. Don't fetch a potentially
			// unselected first child just to determine an earlier routing digit.
			if (selection!=null && (selection.count==1 || before.lazyPrefix(split) || after.lazyPrefix(split))) {
				for (long i=0;i<selection.count;i++) visitKey(before,after,selection.entryAt(i).getKey(),visitor);
			} else {
				MapEntry<K,V> a=before.getDepth()==split?before.entry:null;
				MapEntry<K,V> b=after.getDepth()==split?after.entry:null;
				if (selection==null || (selection.getDepth()==split && selection.entry!=null)) {
					visitSlot(a,b,selection==null?null:selection.entry,visitor);
				}
				int am=before.maskAt(split),bm=after.maskAt(split);
				int sm=selection==null?0xffff:selection.maskAt(split);
				for (int bits=(am|bm)&sm;bits!=0;bits&=bits-1) {
					int digit=Integer.numberOfTrailingZeros(bits);
					var left=before.part(split,am,digit);
					var right=after.part(split,bm,digit);
					if (sameBranch(left,right)) continue;
					var keys=selection==null?null:selection.part(split,sm,digit);
					if (level<64) {
						visitChanges(left==null?none():left.getValue(),right==null?none():right.getValue(),
								keys==null?null:keys.getValue(),visitor,split+1,level+1);
					} else {
						pending=new Pending<>(left,right,keys,split,pending);
					}
				}
			}
			if (pending==null) return;
			before=pending.before==null?none():pending.before.getValue();
			after=pending.after==null?none():pending.after.getValue();
			selection=pending.selection==null?null:pending.selection.getValue();
			prefix=pending.split+1;
			pending=pending.rest;
		}
	}

	private boolean lazyPrefix(long split) {
		if (getDepth()<=split) return false;
		Index<?,?> node=this;
		while (node.entry==null && node.cachedPrefix==null && node.children.length>0) {
			var first=node.children[0];
			if (!first.isDirect()) return true;
			node=first.getValue();
		}
		return false;
	}

	/** Equal depths can hide different compressed prefixes. Check complete logical keys here. */
	private static <K extends ABlobLike<?>,V extends ACell> void visitSlot(MapEntry<K,V> a,MapEntry<K,V> b,
			MapEntry<?,?> selected,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		if (a==b) return;
		if (selected!=null) {
			ABlobLike<?> key=(ABlobLike<?>)selected.getKey();
			if (!entryKeyMatch(key,a)) a=null;
			if (!entryKeyMatch(key,b)) b=null;
		} else if (a!=null && b!=null && !a.keyEquals(b) && !keyMatch(a.getKey(),b.getKey())) {
			visitor.accept(a,null);
			visitor.accept(null,b);
			return;
		}
		if (!Utils.equals(a,b)) visitor.accept(a,b);
	}

	/** A single selected slot supplies every routing digit, even across a prefix split. */
	private static <K extends ABlobLike<?>,V extends ACell> void visitKey(Index<K,V> before,Index<K,V> after,
			ABlobLike<?> key,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		long length=effectiveLength(key);
		long prefix=0;
		while (!before.isEmpty() && !after.isEmpty()) {
			long split=Math.min(before.getDepth(),after.getDepth());
			if (split<prefix) throw new IllegalArgumentException("Non-increasing Index depth");
			if (split>=length) break;
			int digit=key.getHexDigit(split);
			Ref<Index<K,V>> a=before.getDepth()==split?before.getChildRef(digit):before.getRef();
			Ref<Index<K,V>> b=after.getDepth()==split?after.getChildRef(digit):after.getRef();
			if (sameBranch(a,b)) return;
			before=a==null?none():a.getValue();
			after=b==null?none():b.getValue();
			prefix=split+1;
		}
		var a=before.getEntry(key);
		var b=after.getEntry(key);
		if (!Utils.equals(a,b)) visitor.accept(a,b);
	}

	@Override
	public Index<K,V> mergeThreeWay(AMap<K,V> base,AMap<K,V> own,ThreeWayMerge<MapEntry<K,V>> merge) {
		if (!(base instanceof Index<K,V> b) || !(own instanceof Index<K,V> o)) {
			throw new IllegalArgumentException("Expected two indexes");
		}
		Objects.requireNonNull(merge);
		if (Cells.equals(b,o)) return this;
		if (Cells.equals(b,this)) return o;
		return mergeThree(b,o,this,merge,0,0);
	}

	/** Align the compressed prefixes. A node below the split contributes one whole child. */
	@SuppressWarnings({"unchecked","rawtypes"})
	private static <K extends ABlobLike<?>,V extends ACell> Index<K,V> mergeThree(Index<K,V> base,
			Index<K,V> own,Index<K,V> dest,ThreeWayMerge<MapEntry<K,V>> merge,long prefix,int level) {
		// Switch before exhausting the stack. Never replay completed callbacks or catch a callback's error.
		if (level==64) return mergeThreeDeep(base,own,dest,merge);
		long split=Math.min(base.branchDepth(),Math.min(own.branchDepth(),dest.branchDepth()));
		if (split<prefix) throw new IllegalArgumentException("Non-increasing Index depth");
		if (split>prefix && !sharedPrefix(base,own,dest)) {
			ABlob first=(base.isEmpty()?own:base).getPrefix();
			if (!own.isEmpty()) split=prefix+first.hexMatch(own.getPrefix(),prefix,split-prefix);
			if (!dest.isEmpty()) split=prefix+first.hexMatch(dest.getPrefix(),prefix,split-prefix);
		}
		MapEntry<K,V> prior=dest.getDepth()==split?dest.entry:null;
		MapEntry<K,V> entry=dest.mergeSlot(base.getDepth()==split?base.entry:null,
				own.getDepth()==split?own.entry:null,prior,merge);
		long size=dest.count+(entry==null?0:1)-(prior==null?0:1);
		int bm=base.maskAt(split),om=own.maskAt(split),dm=dest.maskAt(split);
		int mask=0;
		Ref<Index<K,V>>[] out=null;
		for (int bits=bm|om|dm;bits!=0;bits&=bits-1) {
			int digit=Integer.numberOfTrailingZeros(bits);
			Ref<Index<K,V>> b=base.part(split,bm,digit);
			Ref<Index<K,V>> o=own.part(split,om,digit);
			Ref<Index<K,V>> d=dest.part(split,dm,digit);
			Ref<Index<K,V>> kept=d;
			if (!Objects.equals(b,o)) {
				if (Objects.equals(b,d)) {
					kept=o;
				} else {
					Index<K,V> old=(d==null)?none():d.getValue();
					Index<K,V> next=mergeThree(b==null?none():b.getValue(),o==null?none():o.getValue(),
							old,merge,split+1,level+1);
					if (next!=old) kept=next.isEmpty()?null:next.getRef();
				}
			}
			if (kept!=d) {
				if (d!=null) size-=d.getValue().count;
				if (kept!=null) size+=kept.getValue().count;
				if (out==null) {
					out=new Ref[Integer.bitCount(bm|om|dm)];
					if (mask!=0) {
						if (dest.getDepth()==split) System.arraycopy(dest.children,0,out,0,Integer.bitCount(mask));
						else out[0]=dest.getRef();
					}
				}
			}
			if (kept!=null) {
				if (out!=null) out[Integer.bitCount(mask)]=kept;
				mask|=1<<digit;
			}
		}
		if (out==null && entry==prior) return dest;
		if (size==0) return none();
		if (out==null) {
			if (dest.isEmpty() || dest.getDepth()==split) out=dest.children;
			else out=new Ref[]{dest.getRef()};
		}
		int n=Integer.bitCount(mask);
		if (entry==null && n==1) return out[0].getValue();
		if (out.length!=n) out=Arrays.copyOf(out,n);
		return new Index<>(split,entry,(Ref[])out,(short)mask,size);
	}

	private long branchDepth() {
		return isEmpty()?MAX_DEPTH:getDepth();
	}

	private int maskAt(long split) {
		if (isEmpty()) return 0;
		return getDepth()==split?(mask&0xffff):1<<getPrefix().getHexDigit(split);
	}

	private Ref<Index<K,V>> part(long split,int digits,int digit) {
		if ((digits & (1<<digit))==0) return null;
		return getDepth()==split?getChildRef(digit):getRef();
	}

	/** Ordered walk of just the deep sub-trie, using stack-safe point operations. */
	private static <K extends ABlobLike<?>,V extends ACell> Index<K,V> mergeThreeDeep(Index<K,V> base,
			Index<K,V> own,Index<K,V> dest,ThreeWayMerge<MapEntry<K,V>> merge) {
		Index<K,V> result=dest;
		long bi=0,oi=0;
		while (bi<base.count || oi<own.count) {
			MapEntry<K,V> b=bi<base.count?base.entryAt(bi):null;
			MapEntry<K,V> o=oi<own.count?own.entryAt(oi):null;
			if (b!=null && o!=null && !keyMatch(b.getKey(),o.getKey())) {
				if (b.getKey().compareTo(o.getKey())<0) o=null; else b=null;
			}
			if (b!=null) bi++;
			if (o!=null) oi++;
			if (Utils.equals(b,o)) continue;
			K key=(b==null?o:b).getKey();
			MapEntry<K,V> d=dest.getEntry(key);
			MapEntry<K,V> kept=dest.mergeSlot(b,o,d,merge);
			if (kept!=d) result=kept==null?result.dissocDeep(key):result.assocEntryDeep(kept,0);
		}
		return result;
	}

	@Override
	public Index<K, V> mergeDifferences(AMap<K, V> b, MergeFunction<V> func) {
		if (b instanceof Index) {
			return mergeDifferences((Index<K, V>)b,func);
		} else {
			throw new UnsupportedOperationException("Cannot merge maps for different type");
		}
	}
	
	/**
	 * Merge two indexes with a merge function.
	 *
	 * For every key present in either index, applies {@code func} as for
	 * {@link AMap#mergeDifferences(AMap, MergeFunction)}: a key present on only one side is passed
	 * with a {@code null} counterpart; a key present in both with equal values is kept unchanged
	 * without calling {@code func}.
	 *
	 * <p>Identity contract (see {@link AMap#mergeDifferences}): returns {@code this} (the exact
	 * same object, no allocation) whenever the merged result equals {@code this}. The result is
	 * built bottom-up so that any unchanged sub-trie — and hence the whole node — is returned by
	 * reference identity, not rebuilt. This is verified by the {@code assertSame} cases in
	 * {@code IndexMergeTest}.</p>
	 *
	 * <p>This is a structural radix merge: identical (or value-equal, detected via {@code Ref}
	 * equality) sub-tries are skipped in O(1) and shared, so the cost and allocation are
	 * proportional to the divergence between the two indexes, not their total size.</p>
	 *
	 * @param b Other index to merge with
	 * @param func Merge function for Index values
	 * @return Merged Index, or {@code this} by reference identity if the result is unchanged
	 */
	public Index<K, V> mergeDifferences(Index<K, V> b, MergeFunction<V> func) {
		try {
			return mergeNode(this, b, func);
		} catch (StackOverflowError e) {
			// Fully unwound; both structures are immutable, so restart iteratively.
			// The merge function is re-applied to keys already merged.
			return mergeDeep(this, b, func);
		}
	}

	/**
	 * Merges another index into this one with a merge function, as {@link AMap#merge(AMap)}
	 * merges entries. For every key in {@code b}, the result holds {@code func} applied to
	 * this index's value (or {@code null}) and {@code b}'s value: a {@code null} result
	 * removes the key, and a key present in both with equal values is kept without calling
	 * {@code func}. Keys present only in this index are kept as they are and {@code func}
	 * is not called for them.
	 *
	 * <p>Sub-tries of this index off the paths to {@code b}'s keys are shared unchanged
	 * without being traversed: only nodes on those paths are rebuilt, reading their direct
	 * children. The cost is therefore proportional to {@code b} and the key depth, not to
	 * the size of this index. {@link #mergeDifferences(Index, MergeFunction)} instead
	 * applies {@code func} to every key present on only one side.</p>
	 *
	 * <p>Identity contract as for {@link #mergeDifferences(Index, MergeFunction)}: returns
	 * {@code this} by reference identity whenever the merged result equals {@code this}.</p>
	 *
	 * @param b Index whose entries are merged into this one
	 * @param func Merge function for Index values
	 * @return Merged Index, or {@code this} by reference identity if the result is unchanged
	 */
	public Index<K, V> merge(Index<K, V> b, MergeFunction<V> func) {
		try {
			return mergeNode(this, b, new KeepOwn<>(func));
		} catch (StackOverflowError e) {
			// Fully unwound, as for mergeDifferences
			return mergeIntoDeep(this, b, func);
		}
	}

	/**
	 * Marks a merge that keeps entries present only in its left (own) operand as they are,
	 * without calling the wrapped function. Only {@link #merge(Index, MergeFunction)}
	 * creates one; the structural merge recognises it in place of a flag.
	 */
	private static final class KeepOwn<V> implements MergeFunction<V> {
		private final MergeFunction<V> func;

		KeepOwn(MergeFunction<V> func) {
			this.func = func;
		}

		@Override
		public V merge(V a, V b) {
			return func.merge(a, b);
		}

		@Override
		public V merge(Object key, V a, V b) {
			return func.merge(key, a, b);
		}
	}

	/**
	 * Gets the child Ref for a specific digit, or null if not found.
	 */
	private Ref<Index<K, V>> getChildRef(int digit) {
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) return null;
		return children[i];
	}

	/** Corresponding ref in the held radix tree, for Maps.preferRepresentation. */
	Ref<?> matchingRef(Index<?,?> held,int i) {
		int child=(entry==null)?i:i-2;
		if (child>=0 && depth==held.depth && mask==held.mask) return held.children[child];
		if (child<0 && entry==held.entry) return entry.getRef(i);
		// An equal key identifies the entry even when its depth is still unresolved.
		if (child<0 && held.entry!=null && (entry.getKeyRef()==held.entry.getKeyRef()
				|| entry.getKeyRef().equals(held.entry.getKeyRef()))) {
			return held.entry.getRef(i);
		}
		long d=getDepth();
		while (held.getDepth()<d) {
			// The target was promoted past a split in the held tree.
			long at=held.getDepth();
			held=held.getChild(getPrefix().getHexDigit(at));
			if (held==null || held.getDepth()<=at) return null;
		}
		if (child<0) {
			if (held.entry==null || held.getDepth()!=d) return null;
			// A slot can keep its value while the exact key changes.
			if (i==0) return held.entry.getKeyRef();
			return entryKeyMatch(entry.getKey(),held.entry) ? held.entry.getValueRef() : null;
		}
		int digit=Integer.numberOfTrailingZeros(Integer.expand(1<<child,mask & 0xffff));
		if (held.getDepth()==d) return held.getChildRef(digit);
		return held.getPrefix().getHexDigit(d)==digit ? held.getRef() : null;
	}

	/**
	 * Structural recursive merge of two Index nodes. See {@link #mergeDifferences(Index, MergeFunction)}.
	 */
	static <K extends ABlobLike<?>, V extends ACell> Index<K, V> mergeNode(Index<K, V> a, Index<K, V> b, MergeFunction<V> func) {
		if (a == b) return a;                                // shared structure: O(1), no alloc, no hashing
		Hash ah=a.cachedHash();
		Hash bh=b.cachedHash();
		if (ah!=null&&bh!=null&&ah.equals(bh)) return a;      // equal known structure: no child resolution
		if (a.count == 0) return applySide(b, func, false);  // a empty: all of b is right-side
		if (b.count == 0) return applySide(a, func, true);   // b empty: all of a is left-side

		long da = a.getDepth(), db = b.getDepth();
		long pmin = Math.min(da, db);
		if (pmin > 0) {
			ABlob pa = a.getPrefix(), pb = b.getPrefix();
			// clamp digit reads to physical prefix lengths (untrusted encodings may
			// declare depths longer than the actual prefix)
			long pm = Math.min(pmin, Math.min(pa.hexLength(), pb.hexLength()));
			long m = pa.hexMatch(pb, 0, pm);
			if (m < pmin) {
				if (m >= pm) throw new IllegalArgumentException("Malformed Index: declared depth exceeds physical prefix");
				// prefixes diverge at digit m: disjoint keyspaces
				return branchDisjoint(m, pa.getHexDigit(m), a, pb.getHexDigit(m), b, func);
			}
		}
		// common prefix matches down to the shallower depth: aligned or nested
		if (da == db) return mergeAligned(a, b, func);
		return (da < db) ? mergeNested(a, b, func, true)
		                 : mergeNested(b, a, func, false);
	}

	/** Merge two nodes that share the same prefix and depth. */
	private static <K extends ABlobLike<?>, V extends ACell> Index<K, V> mergeAligned(Index<K, V> a, Index<K, V> b, MergeFunction<V> func) {
		MapEntry<K, V> ne = mergeEntries(a.entry, b.entry, func);
		Index<K, V>[] kids = null; // built lazily on first child change
		int um = (a.mask | b.mask) & 0xFFFF;
		for (int d = 0; d < 16; d++) {
			if (((um >> d) & 1) == 0) continue;
			Ref<Index<K, V>> aref = a.getChildRef(d);
			Ref<Index<K, V>> bref = b.getChildRef(d);
			Index<K, V> ac = null;
			Index<K, V> nc;
			if (aref == null) {
				nc = applySide(bref.getValue(), func, false);      // b-only child
			} else if (bref == null) {
				if (func == OVERWRITE || func instanceof KeepOwn) continue; // a-only child kept without traversal
				ac = aref.getValue();
				nc = applySide(ac, func, true);                    // a-only child
			} else if (aref.equals(bref)) {
				continue;                                           // identical sub-trie: skip without resolving
			} else {
				ac = aref.getValue();
				nc = mergeNode(ac, bref.getValue(), func);
			}
			if (nc != null && nc.count == 0) nc = null;            // empty child => absent
			if (nc != ac) {
				if (kids == null) kids = collectKids(a);
				kids[d] = nc;
			}
		}
		if (kids == null) {
			if (ne == a.entry) return a;                          // nothing changed
			kids = collectKids(a);
		}
		return rebuild(a.getDepth(), ne, kids);
	}

	/**
	 * Merge a shallower node with a deeper node whose keys nest entirely under one of the
	 * shallower node's child digits. {@code shallowIsLeft} preserves the (left,right) arg order
	 * into {@code func} when the deeper node is the left ('own') argument.
	 */
	private static <K extends ABlobLike<?>, V extends ACell> Index<K, V> mergeNested(Index<K, V> shallow, Index<K, V> deep, MergeFunction<V> func, boolean shallowIsLeft) {
		ABlob deepPrefix = deep.getPrefix();
		if (shallow.getDepth() >= deepPrefix.hexLength()) throw new IllegalArgumentException("Malformed Index: declared depth exceeds physical prefix");
		int dig = deepPrefix.getHexDigit(shallow.getDepth());
		MapEntry<K, V> ne = singleEntry(shallow.entry, func, shallowIsLeft); // shallow entry is single-side
		Index<K, V>[] kids = null; // built lazily on first change
		boolean changed = (ne != shallow.entry);
		// The shallow node's other children are single-side; an own side that is kept is not traversed
		int sm = (func == OVERWRITE || (shallowIsLeft && func instanceof KeepOwn)) ? 0 : shallow.mask & 0xFFFF;
		for (int d = 0; d < 16; d++) {
			if (d == dig) continue;
			if (((sm >> d) & 1) == 0) continue;
			Index<K, V> sc = shallow.getChild(d);
			Index<K, V> nc = applySide(sc, func, shallowIsLeft);
			if (nc.count == 0) nc = null;
			if (nc != sc) {
				if (kids == null) kids = collectKids(shallow);
				kids[d] = nc;
				changed = true;
			}
		}
		Index<K, V> scDig = shallow.getChild(dig); // may be null
		Index<K, V> merged;
		if (scDig == null) {
			merged = applySide(deep, func, !shallowIsLeft);
		} else {
			merged = shallowIsLeft ? mergeNode(scDig, deep, func) : mergeNode(deep, scDig, func);
		}
		if (merged != null && merged.count == 0) merged = null;
		if (merged != scDig) {
			if (kids == null) kids = collectKids(shallow);
			kids[dig] = merged;
			changed = true;
		}
		if (!changed) return shallow; // no-op: deep added nothing, result equals shallow (no allocation)
		if (kids == null) kids = collectKids(shallow);
		return rebuild(shallow.getDepth(), ne, kids);
	}

	/** Build a branch node at depth {@code m} for two disjoint sub-tries (digA != digB). */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static <K extends ABlobLike<?>, V extends ACell> Index<K, V> branchDisjoint(long m, int digA, Index<K, V> a, int digB, Index<K, V> b, MergeFunction<V> func) {
		Index<K, V> A = applySide(a, func, true);
		Index<K, V> B = applySide(b, func, false);
		if (A.count == 0) return B; // if both empty, B is the empty singleton
		if (B.count == 0) return A;
		int mask = (1 << digA) | (1 << digB);
		Ref[] refs = (digA < digB) ? new Ref[] { A.getRef(), B.getRef() }
		                           : new Ref[] { B.getRef(), A.getRef() };
		return new Index<K, V>(m, null, refs, (short) mask, A.count + B.count);
	}

	/**
	 * Apply {@code func} to every entry of a node as a single side (other side null). Returns the
	 * same node if unchanged, and at once for an own side that a {@link KeepOwn} merge keeps.
	 */
	private static <K extends ABlobLike<?>, V extends ACell> Index<K, V> applySide(Index<K, V> node, MergeFunction<V> func, boolean left) {
		if (func == OVERWRITE) return node;
		if (node.count == 0) return node;
		if (left && func instanceof KeepOwn) return node;
		MapEntry<K, V> ne = singleEntry(node.entry, func, left);
		Index<K, V>[] kids = null;
		int m = node.mask & 0xFFFF;
		for (int d = 0; d < 16; d++) {
			if (((m >> d) & 1) == 0) continue;
			Index<K, V> c = node.getChild(d);
			Index<K, V> nc = applySide(c, func, left);
			if (nc.count == 0) nc = null;
			if (nc != c) {
				if (kids == null) kids = collectKids(node);
				kids[d] = nc;
			}
		}
		if (kids == null) {
			if (ne == node.entry) return node;
			kids = collectKids(node);
		}
		return rebuild(node.getDepth(), ne, kids);
	}

	/**
	 * Ordered merge with no recursion, used once the structural {@link #mergeNode}
	 * has overflowed the thread stack. Walks both sides by index and applies each
	 * change with the explicit-stack primitives, so an adversarial trie does not
	 * pay a further overflow per entry. Preserves the identity contract of
	 * {@link #mergeDifferences(Index, MergeFunction)}. Package-private so tests
	 * can reach it directly.
	 */
	static <K extends ABlobLike<?>, V extends ACell> Index<K,V> mergeDeep(
			Index<K,V> a, Index<K,V> b, MergeFunction<V> func) {
		Index<K,V> result=a;
		long ai=0;
		long bi=0;
		while (ai<a.count||bi<b.count) {
			MapEntry<K,V> ae=(ai<a.count) ? a.entryAt(ai) : null;
			MapEntry<K,V> be=(bi<b.count) ? b.entryAt(bi) : null;
			if (ae!=null&&be!=null&&keyMatch(ae.getKey(),be.getKey())) {
				V av=ae.getValue();
				V bv=be.getValue();
				if (!Utils.equals(av,bv)) {
					V nv=func.merge(ae.getKey(),av,bv);
					if (nv==null) result=result.dissocDeep(ae.getKey());
					else if (!Utils.equals(av,nv)) result=result.assocEntryDeep(MapEntry.create(ae.getKey(),nv),0);
				}
				ai++;
				bi++;
				continue;
			}

			boolean takeA=(be==null)||(ae!=null&&ae.getKey().compareTo(be.getKey())<0);
			MapEntry<K,V> me=takeA ? ae : be;
			V oldValue=me.getValue();
			V nv=takeA ? func.merge(me.getKey(),oldValue,null)
					: func.merge(me.getKey(),null,oldValue);
			if (takeA) {
				if (nv==null) result=result.dissocDeep(me.getKey());
				else if (!Utils.equals(oldValue,nv)) result=result.assocEntryDeep(MapEntry.create(me.getKey(),nv),0);
				ai++;
			} else {
				if (nv!=null) result=result.assocEntryDeep(MapEntry.create(me.getKey(),nv),0);
				bi++;
			}
		}
		return result;
	}

	/**
	 * Merge of {@code b} into {@code a} with no recursion, as {@link #merge(Index, MergeFunction)},
	 * used once the structural merge has overflowed the thread stack. Walks {@code b} only,
	 * looking up each key in {@code a}, so entries only {@code a} holds are neither visited nor
	 * passed to {@code func}. Preserves the identity contract. Package-private so tests can
	 * reach it directly.
	 */
	static <K extends ABlobLike<?>, V extends ACell> Index<K,V> mergeIntoDeep(
			Index<K,V> a, Index<K,V> b, MergeFunction<V> func) {
		Index<K,V> result=a;
		long n=b.count;
		for (long i=0; i<n; i++) {
			MapEntry<K,V> be=b.entryAt(i);
			if (func == OVERWRITE) {
				result = result.assocEntryDeep(be, 0);
				continue;
			}
			MapEntry<K,V> ae=a.getEntry(be.getKey());
			K key=(ae==null) ? be.getKey() : ae.getKey();
			V av=(ae==null) ? null : ae.getValue();
			V bv=be.getValue();
			if (Utils.equals(av,bv)) continue;
			V nv=func.merge(key,av,bv);
			if (nv==null) {
				if (ae!=null) result=result.dissocDeep(key);
			} else if (!Utils.equals(av,nv)) {
				result=result.assocEntryDeep(MapEntry.create(key,nv),0);
			}
		}
		return result;
	}

	/** Snapshot a node's children into a digit-indexed array of size 16 (absent digits are null). */
	@SuppressWarnings("unchecked")
	private static <K extends ABlobLike<?>, V extends ACell> Index<K, V>[] collectKids(Index<K, V> node) {
		Index<K, V>[] kids = (Index<K, V>[]) new Index[16];
		int m = node.mask & 0xFFFF;
		for (int d = 0; d < 16; d++) {
			if (((m >> d) & 1) != 0) kids[d] = node.getChild(d);
		}
		return kids;
	}

	/**
	 * Construct a canonical Index node from a depth, optional entry and a digit-indexed child array.
	 * Handles the canonicalisation invariants (empty, single-entry, entry-less single-child promotion).
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static <K extends ABlobLike<?>, V extends ACell> Index<K, V> rebuild(long depth, MapEntry<K, V> entry, Index<K, V>[] kids) {
		int mask = 0, nk = 0, lastDigit = -1;
		long count = (entry == null) ? 0 : 1;
		for (int d = 0; d < 16; d++) {
			Index<K, V> c = kids[d];
			if (c == null || c.count == 0) continue;
			mask |= (1 << d);
			nk++;
			lastDigit = d;
			count += c.count;
		}
		if (nk == 0) {
			if (entry == null) return (Index<K, V>) EMPTY;
			return new Index<K, V>(depth, entry, EMPTY_CHILDREN, (short) 0, 1);
		}
		if (entry == null && nk == 1) return kids[lastDigit]; // promote single child (depth > this depth)
		Ref[] refs = new Ref[nk];
		int i = 0;
		for (int d = 0; d < 16; d++) {
			Index<K, V> c = kids[d];
			if (c == null || c.count == 0) continue;
			refs[i++] = c.getRef();
		}
		return new Index<K, V>(depth, entry, refs, (short) mask, count);
	}

	/** Merge two entries at the same key (either may be null). Returns the surviving entry, or null if removed. */
	private static <K extends ABlobLike<?>, V extends ACell> MapEntry<K, V> mergeEntries(MapEntry<K, V> ea, MapEntry<K, V> eb, MergeFunction<V> func) {
		if (eb == null) return singleEntry(ea, func, true);
		if (ea == null) return singleEntry(eb, func, false);
		// Ordinary assocEntry replaces the stored key as well as the value, even
		// when different key types (or bytes beyond the key limit) identify one slot.
		if (func == OVERWRITE) return ea.equals(eb) ? ea : eb;
		V va = ea.getValue(), vb = eb.getValue();
		if (Utils.equals(va, vb)) return ea;                  // equal values: keep a's, no func call
		V nv = func.merge(ea.getKey(), va, vb);
		if (nv == null) return null;
		if (Utils.equals(va, nv)) return ea;
		return ea.withValue(nv);
	}

	/** Apply {@code func} to a single-side entry (other side null). Returns the entry, or null if removed. */
	private static <K extends ABlobLike<?>, V extends ACell> MapEntry<K, V> singleEntry(MapEntry<K, V> e, MergeFunction<V> func, boolean left) {
		if (e == null) return null;
		if (func == OVERWRITE) return e;
		if (left && func instanceof KeepOwn) return e;
		V v = e.getValue();
		V nv = left ? func.merge(e.getKey(), v, null) : func.merge(e.getKey(), null, v);
		if (nv == null) return null;
		if (Utils.equals(v, nv)) return e;
		return e.withValue(nv);
	}

	@Override
	public <R extends ACell> ADataStructure<R> map(Function<MapEntry<K, V>, R> mapper) {
		// Index result=EMPTY;
		// return result;
		throw new TODOException();
	}

	/**
	 * Returns the first position whose key is greater than or equal to {@code key},
	 * or {@link #count()} if there is none. A prefix locates the start of its group.
	 * Keys use the same effective 255-byte limit and byte identity as {@link #get}.
	 *
	 * <p>Iterative radix descent: match each prefix range once and skip whole
	 * subtrees by count. No search objects are allocated; lazy references may load
	 * cells. Results on malformed trees are unspecified, but detected malformed
	 * prefixes/children terminate the search without unbounded descent.</p>
	 *
	 * @param key Non-null blob-like key or prefix
	 * @return Lower-bound position in {@code 0..count()}
	 */
	@SuppressWarnings("unchecked")
	@Override
	public long seek(ABlobLike<?> key) {
		Objects.requireNonNull(key);
		long length=effectiveLength(key), matched=0, rank=0;
		Index<K,V> node=this;
		while (node.count!=0) {
			if (length<=matched) return rank;
			long depth=node.getDepth();
			if (depth>matched) {
				ABlob prefix=node.getPrefix();
				long limit=Math.min(length,Math.min(depth,effectiveLength(prefix)));
				if (limit<matched) return rank; // malformed physical prefix
				long equal=matched+key.hexMatch(prefix,matched,limit-matched);
				if (equal<limit) {
					return key.getHexDigit(equal)<prefix.getHexDigit(equal)?rank:rank+node.count;
				}
				if (length<=depth || limit<depth) return rank;
			}

			int digit=key.getHexDigit(depth);
			int slot=Bits.positionForDigit(digit,node.mask);
			boolean present=(node.mask & (1<<digit))!=0;
			int after=slot+(present?1:0);
			if (after>node.children.length) return rank; // malformed mask
			Index<K,V> next=null;
			if (present) {
				ACell cell=node.children[slot].getValue();
				if (!(cell instanceof Index<?,?> child) || child.getDepth()<=depth) return rank;
				next=(Index<K,V>)child;
			}

			// Sum the cheaper side. Edge branches need no sibling loads; an interior
			// branch needs at most seven (eight for an absent branch's insertion point).
			if (slot<=node.children.length-after) {
				if (node.entry!=null) rank++;
				for (int i=0;i<slot;i++) {
					ACell cell=node.children[i].getValue();
					if (!(cell instanceof Index<?,?> child)) return rank;
					rank+=child.count;
				}
			} else {
				rank+=node.count-(next==null?0:next.count);
				for (int i=after;i<node.children.length;i++) {
					ACell cell=node.children[i].getValue();
					if (!(cell instanceof Index<?,?> child)) return rank;
					rank-=child.count;
				}
			}
			if (next==null) return rank;
			matched=depth+1; // the selected branch digit is already known to match
			node=next;
		}
		return rank;
	}

}
