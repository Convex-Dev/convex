package convex.core.data;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

import convex.core.exceptions.InvalidDataException;
import convex.core.exceptions.Panic;
import convex.core.exceptions.TODOException;
import convex.core.util.Bits;
import convex.core.util.MergeFunction;
import convex.core.util.ThreeWayMerge;
import convex.core.util.Utils;

/**
 * Persistent Map for large hash maps requiring tree structure.
 * 
 * Internally implemented as a radix tree, indexed by key hash. Uses an array of
 * child Maps, with a bitmap mask indicating which hex digits are present, i.e.
 * have non-empty children.
 *
 * @param <K> Type of map keys
 * @param <V> Type of map values
 */
public class MapTree<K extends ACell, V extends ACell> extends AHashMap<K, V> {
	/**
	 * Child maps, one for each present bit in the mask, max 16
	 */
	private final Ref<AHashMap<K, V>>[] children;
	
	private static final int FANOUT=16;

	/**
	 * Shift position of this treemap node in number of hex digits
	 */
	private final int shift;

	/**
	 * Mask indicating which hex digits are present in the child array e.g. 0x0001
	 * indicates all children are in the '0' digit. e.g. 0xFFFF indicates there are
	 * children for every digit.
	 */
	private final short mask;

	MapTree(Ref<AHashMap<K, V>>[] children, int shift, short mask, long count) {
		super(count);
		this.children = children;
		this.shift = shift;
		this.mask = mask;
	}

	/**
	 * Computes the total count from an array of Refs to maps Ignores null Refs in
	 * child array
	 * 
	 * @param children
	 * @return The total count of all child maps
	 */
	private static <K extends ACell, V extends ACell> long computeCount(Ref<AHashMap<K, V>>[] children) {
		long n = 0;
		for (Ref<AHashMap<K, V>> cref : children) {
			if (cref == null) continue;
			AMap<K, V> m = cref.getValue();
			n += m.count();
		}
		return n;
	}
	
	/**
	 * Create MapTree with specific children at specified shift level
	 * Children must branch at the given shift level
	 */
	@SafeVarargs
	static <K extends ACell, V extends ACell> MapTree<K, V> create(int shift, AHashMap<K,V> ... children) {
		int n=children.length;
		Arrays.sort(children,shiftComparator(shift));
		@SuppressWarnings("unchecked")
		Ref<AHashMap<K,V>>[] rs=new Ref[n];
		long count=0;
		short mask=0;
		for (int i=0; i<n; i++) {
			AHashMap<K,V> child=children[i];
			rs[i]=Ref.get(child);
			count+=child.count;
			int digit=child.getFirstHash().getHexDigit(shift);
			mask|=(1<<digit);
		}
		if (Integer.bitCount(mask&0xFFFF)!=n) {
			throw new IllegalArgumentException("Children do not differ at specified digit");
		}
		return new MapTree<>(rs,shift,mask,count);
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	static Comparator<AHashMap>[] COMPARATORS=new Comparator[64];
	
	@SuppressWarnings("rawtypes")
	private static Comparator<AHashMap> shiftComparator(int shift) {
		if (COMPARATORS[shift]==null) {
			COMPARATORS[shift]=new Comparator<AHashMap>() {
				@Override
				public int compare(AHashMap o1, AHashMap o2) {
					int d1= o1.getFirstHash().getHexDigit(shift);
					int d2= o2.getFirstHash().getHexDigit(shift);
					return d1-d2;
				}
			};
		};
		return COMPARATORS[shift];
	}

	// Used to promote a MapLeaf to a MapTree
	@SuppressWarnings("unchecked")
	static <K extends ACell, V extends ACell> MapTree<K, V> create(MapEntry<K, V>[] newEntries) {
		int n = newEntries.length;
		if (n <= MapLeaf.MAX_ENTRIES) {
			throw new IllegalArgumentException(
					"Insufficient distinct entries for TreeMap construction: " + newEntries.length);
		}

		int shift=computeShift(newEntries);
		// construct full child array
		Ref<AHashMap<K, V>>[] children = new Ref[FANOUT];
		for (int i = 0; i < n; i++) {
			MapEntry<K, V> e = newEntries[i];
			int ix = e.getKeyHash().getHexDigit(shift);
			Ref<AHashMap<K, V>> ref = children[ix];
			if (ref == null) {
				children[ix] = MapLeaf.create(e).getRef();
			} else {
				AHashMap<K, V> newChild=ref.getValue().assocEntry(e);
				children[ix] = newChild.getRef();
			}
		}
		return (MapTree<K, V>) createFull(children, shift);
	}
	
	/**
	 * Computes the common shift for a vector of entries.
	 * This is the shift at which the first split occurs, i.e length of common prefix
	 * @param es Entries
	 * @return
	 */
	protected static <K extends ACell, V extends ACell> int computeShift(MapEntry<K,V>[] es) {
		int shift=63; // max possible
		Hash h=es[0].getKeyHash();
		int n=es.length;
		for (int i=1; i<n; i++) {
			shift=Math.min(shift, h.commonHexPrefixLength(es[i].getKeyHash(),shift));
		}
		return shift;
	}

	/**
	 * Creates a Tree map given child refs for each digit
	 * 
	 * @param children An array of children, may refer to nulls or empty maps which
	 *                 will be filtered out
	 * @return
	 */
	private static <K extends ACell, V extends ACell> AHashMap<K, V> createFull(Ref<AHashMap<K, V>>[] children, int shift, long count) {
		if (children.length != FANOUT) throw new IllegalArgumentException("16 children required!");
		int mask=0;
		for (int i=0; i<FANOUT; i++) {
			Ref<AHashMap<K, V>> ch=children[i];
			if (ch!=null) {
				AMap<K, V> m = ch.getValue();
				if ((m!=null)&&(!m.isEmpty())) {
					mask|=(1<<i);
				}
			}
		}
		if (mask==0xFFFF) return create(children, shift, (short) 0xFFFF, count);
		Ref<AHashMap<K, V>>[] newChildren = Refs.filterSmallArray(children, mask);
		return create(newChildren, shift, (short)mask, count);
	}

	/**
	 * Create a MapTree with a full complement of children.
	 * @param <K>
	 * @param <V>
	 * @param newChildren
	 * @param shift
	 * @return
	 */
	private static <K extends ACell, V extends ACell> AHashMap<K, V> createFull(Ref<AHashMap<K, V>>[] newChildren, int shift) {
		return createFull(newChildren, shift, computeCount(newChildren));
	}

	/**
	 * Creates a Map with the specified child map Refs. Removes empty maps passed as
	 * children.
	 * 
	 * Returns a MapLeaf for small maps.
	 * 
	 * @param children Array of Refs to child maps for each bit in mask
	 * @param shift    Shift position (hex digit of key hashes for this map)
	 * @param mask     Mask specifying the hex digits included in the child array at
	 *                 this shift position
	 * @return A new map as specified @
	 */
	@SuppressWarnings("unchecked")
	private static <K extends ACell, V extends ACell> AHashMap<K, V> create(Ref<AHashMap<K, V>>[] children, int shift, short mask, long count) {
		int cLen = children.length;
		if (Integer.bitCount(mask & 0xFFFF) != cLen) {
			throw new IllegalArgumentException(
					"Invalid child array length " + cLen + " for bit mask " + Utils.toHexString(mask));
		}

		// compress small counts to ListMap
		if (count <= MapLeaf.MAX_ENTRIES) {
			MapEntry<K, V>[] entries = new MapEntry[Utils.checkedInt(count)];
			int ix = 0;
			for (Ref<AHashMap<K, V>> childRef : children) {
				AMap<K, V> child = childRef.getValue();
				long cc = child.count();
				for (long i = 0; i < cc; i++) {
					entries[ix++] = child.entryAt(i);
				}
			}
			assert (ix == count);
			return MapLeaf.create(entries);
		}
		int sel = (1 << cLen) - 1;
		short newMask = mask;
		for (int i = 0; i < cLen; i++) {
			AMap<K, V> child = children[i].getValue();
			if (child.isEmpty()) {
				newMask = (short) (newMask & ~(1 << digitForIndex(i, mask))); // remove from mask
				sel = sel & ~(1 << i); // remove from selection
			}
		}
		// A tree has at least two children: a lone child holds every entry, so it is the map
		if (Integer.bitCount(newMask & 0xFFFF) == 1) {
			return children[Integer.numberOfTrailingZeros(sel)].getValue();
		}
		if (mask != newMask) {
			return new MapTree<K, V>(Refs.filterSmallArray(children, sel), shift, newMask, count);
		}
		return new MapTree<K, V>(children, shift, mask, count);
	}

	@Override
	public MapEntry<K, V> getEntry(ACell k) {
		return getKeyRefEntry(Ref.get(k));
	}

	@Override
	public MapEntry<K, V> getKeyRefEntry(Ref<ACell> ref) {
		Hash h=ref.getHash();
		int digit = h.getHexDigit(shift);
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) return null; // -1 case indicates not found
		return children[i].getValue().getKeyRefEntry(ref);
	}

	@Override
	public boolean containsValue(ACell value) {
		for (Ref<AHashMap<K, V>> b : children) {
			if (b.getValue().containsValue(value)) return true;
		}
		return false;
	}

	@Override
	public V get(ACell key) {
		MapEntry<K, V> me = getKeyRefEntry(Ref.get(key));
		if (me == null) return null;
		return me.getValue();
	}

	@Override
	public MapEntry<K, V> entryAt(long i) {
		long pos = i;
		for (Ref<AHashMap<K, V>> c : children) {
			AHashMap<K, V> child = c.getValue();
			long cc = child.count();
			if (pos < cc) return child.entryAt(pos);
			pos -= cc;
		}
		throw new IndexOutOfBoundsException((int)i);
	}

	@Override
	protected MapEntry<K, V> getEntryByHash(Hash hash) {
		int digit = hash.getHexDigit(shift);
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) return null; // not present
		return children[i].getValue().getEntryByHash(hash);
	}

	@Override
	public AHashMap<K, V> dissoc(ACell key) {
		return dissocHash(Cells.getHash(key));
	}

	@Override
	@SuppressWarnings("unchecked")
	public AHashMap<K, V> dissocHash(Hash keyHash) {
		int digit = keyHash.getHexDigit(shift);
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) return this; // not present

		// dissoc entry from child
		AHashMap<K, V> child = children[i].getValue();
		AHashMap<K, V> newChild = child.dissocHash(keyHash);
		if (child == newChild) return this; // no removal, no change

		if (count - 1 == MapLeaf.MAX_ENTRIES) {
			// reduce to a ListMap
			ArrayList<Entry<K, V>> eset = new ArrayList<>();
			for (int j=0; j<children.length; j++) {
				AHashMap<K, V> c = (i==j)?newChild:children[j].getValue();
				c.accumulateEntries(eset);
			}
			if (!(eset.size()==MapLeaf.MAX_ENTRIES)) {
				throw new Panic("Expected to remove at least one entry!");
			}
			return MapLeaf.create(eset.toArray((MapEntry<K, V>[]) MapLeaf.EMPTY_ENTRIES));
		} else {
			// replace child
			if (newChild.isEmpty()) return dissocChild(i);
			return replaceChild(i, newChild.getRef());
		}
	}

	@SuppressWarnings("unchecked")
	private AHashMap<K, V> dissocChild(int i) {
		int bsize = children.length;
		if (bsize==2) {
			// just return other child!
			return children[1-i].getValue();
		}
		AHashMap<K, V> child = children[i].getValue();
		Ref<AHashMap<K, V>>[] newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[bsize - 1];
		System.arraycopy(children, 0, newChildren, 0, i);
		System.arraycopy(children, i + 1, newChildren, i, bsize - i - 1);
		short newMask = (short) (mask & (~(1 << digitForIndex(i, mask))));
		long newCount = count - child.count();
		return create(newChildren, shift, newMask, newCount);
	}

	@SuppressWarnings("unchecked")
	private MapTree<K, V> insertChild(int digit, Ref<AHashMap<K, V>> newChild) {
		int bsize = children.length;
		int i = Bits.positionForDigit(digit, mask);
		short newMask = (short) (mask | (1 << digit));
		if (mask == newMask) throw new Panic("Digit already present!");

		Ref<AHashMap<K, V>>[] newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[bsize + 1];
		System.arraycopy(children, 0, newChildren, 0, i);
		System.arraycopy(children, i, newChildren, i + 1, bsize - i);
		newChildren[i] = newChild;
		long newCount = count + newChild.getValue().count();
		return (MapTree<K, V>) create(newChildren, shift, newMask, newCount);
	}

	/**
	 * Replaces the child ref at a given index position. Will return the same
	 * TreeMap if no change
	 * 
	 * @param i
	 * @param newChild
	 * @return @
	 */
	private MapTree<K, V> replaceChild(int i, Ref<AHashMap<K, V>> newChild) {
		if (children[i] == newChild) return this;
		AHashMap<K, V> oldChild = children[i].getValue();
		Ref<AHashMap<K, V>>[] newChildren = children.clone();
		newChildren[i] = newChild;
		long newCount = count + newChild.getValue().count() - oldChild.count();
		return (MapTree<K, V>) create(newChildren, shift, mask, newCount);
	}

	public static int digitForIndex(int index, short mask) {
		// scan mask for specified index
		int found = 0;
		for (int i = 0; i < FANOUT; i++) {
			if ((mask & (1 << i)) != 0) {
				if (found++ == index) return i;
			}
		}
		throw new IllegalArgumentException("Index " + index + " not available in mask map: " + Utils.toHexString(mask));
	}

	@SuppressWarnings("unchecked")
	@Override
	public MapTree<K, V> assoc(ACell key, ACell value) {
		K k= (K)key;
		Ref<K> keyRef = Ref.get(k);
		return assocRef(keyRef, (V) value);
	}

	@Override
	public MapTree<K, V> assocRef(Ref<K> keyRef, V value) {
		Hash kh= keyRef.getHash();
		int shift= kh.commonHexPrefixLength(getFirstHash(), this.shift);
		if (shift<this.shift) {
			// branch at an earlier position
			MapLeaf<K,V> newLeaf=MapLeaf.create(MapEntry.fromRefs(keyRef, Ref.get(value)));
			return create(shift,newLeaf,this);
		}
		
		int digit=kh.getHexDigit(shift);
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) {
			// location not present, need to insert new child
			AHashMap<K, V> newChild = MapLeaf.create(MapEntry.fromRefs(keyRef, Ref.get(value)));
			return insertChild(digit, newChild.getRef());
		} else {
			// child exists, so assoc in new ref at lower shift level
			AHashMap<K, V> child = children[i].getValue();
			AHashMap<K, V> newChild = child.assocRef(keyRef, value);
			// Compared as objects: a loaded child's own reference is not the one this tree holds
			if (child == newChild) return this;
			return replaceChild(i, newChild.getRef());
		}
	}

	@Override
	public AHashMap<K, V> assocEntry(MapEntry<K, V> e) {
		Hash kh= e.getKeyHash();
		int shift= kh.commonHexPrefixLength(getFirstHash(), this.shift);
		if (shift<this.shift) {
			// branch at an earlier position
			MapLeaf<K,V> newLeaf=MapLeaf.create(e);
			return create(shift,newLeaf,this);
		}

		assert (this.shift == shift); // should always be correct shift
		Ref<K> keyRef = e.getKeyRef();
		int digit = keyRef.getHash().getHexDigit(shift);
		int i = Bits.indexForDigit(digit, mask);
		if (i < 0) {
			// location not present
			AHashMap<K, V> newChild = MapLeaf.create(e);
			return insertChild(digit, newChild.getRef());
		} else {
			// location needs update
			AHashMap<K, V> child = children[i].getValue();
			AHashMap<K, V> newChild = child.assocEntry(e);
			if (child == newChild) return this;
			return replaceChild(i, newChild.getRef());
		}
	}

	@Override
	public Set<K> keySet() {
		int len = size();
		HashSet<K> h = new HashSet<K>(len);
		accumulateKeySet(h);
		return h;
	}

	@Override
	protected void accumulateKeySet(Set<K> h) {
		for (Ref<AHashMap<K, V>> mr : children) {
			mr.getValue().accumulateKeySet(h);
		}
	}

	@Override
	protected void accumulateValues(java.util.List<V> al) {
		for (Ref<AHashMap<K, V>> mr : children) {
			mr.getValue().accumulateValues(al);
		}
	}

	@Override
	protected void accumulateEntries(Collection<Entry<K, V>> h) {
		for (Ref<AHashMap<K, V>> mr : children) {
			mr.getValue().accumulateEntries(h);
		}
	}

	@Override
	public int encode(byte[] bs, int pos) {
		bs[pos++]=Tag.MAP;
		return encodeRaw(bs,pos);
	}

	
	@Override
	public int encodeRaw(byte[] bs, int pos) {
		int ilength = children.length;
		pos = Format.writeVLQCount(bs,pos, count); 
		
		bs[pos++] = (byte) shift;
		pos = Utils.writeShort(bs, pos,mask);

		for (int i = 0; i < ilength; i++) {
			pos = children[i].encode(bs,pos);
		}
		return pos;
	}

	@Override
	public int calcHeaderLength() {
		// tag, VLQ count, shift byte and two-byte mask, then child refs
		return 1+Format.getVLQCountLength(count)+3;
	}
	
	/**
	 * Max length is tag, shift byte, 2 byte mask, max count plus embedded Refs
	 */
	public static int MAX_ENCODING_LENGTH = 4 + Format.MAX_EMBEDDED_LENGTH * FANOUT;

	@Override
	protected int copyKeys(ACell[] keys, int offset) {
		for (Ref<AHashMap<K,V>> child:children) offset=child.getValue().copyKeys(keys,offset);
		return offset;
	}

	@Override
	public void forEach(BiConsumer<? super K, ? super V> action) {
		for (Ref<AHashMap<K, V>> sub : children) {
			sub.getValue().forEach(action);
		}
	}

	@Override
	public boolean isCanonical() {
		if (count <= MapLeaf.MAX_ENTRIES) return false;
		return true;
	}

	@Override
	public int getRefCount() {
		return children.length;
	}

	@SuppressWarnings("unchecked")
	@Override
	public <R extends ACell> Ref<R> getRef(int i) {
		return (Ref<R>) children[i];
	}

	@SuppressWarnings("unchecked")
	@Override
	protected MapTree<K,V> rebuildRefs(IRefFunction func) {
		int n = children.length;
		if (n == 0) return this;
		Ref<AHashMap<K, V>>[] newChildren = children;
		for (int i = 0; i < n; i++) {
			Ref<AHashMap<K, V>> child = children[i];
			Ref<AHashMap<K, V>> newChild = (Ref<AHashMap<K, V>>) func.apply(child);
			if (child != newChild) {
				if (children == newChildren) {
					newChildren = children.clone();
				}
				newChildren[i] = newChild;
			}
		}
		if (newChildren == children) return this;
		// Note: we assume no key hashes have changed, so structure is the same
		return new MapTree<>(newChildren, shift, mask, count);
	}

	/** Corresponding branch of a map with possibly different splits, for Maps.preferRepresentation. */
	Ref<?> matchingChild(AHashMap<?,?> held,int i) {
		if (held instanceof MapTree<?,?> tree && tree.shift==shift && tree.mask==mask) return tree.children[i];
		// A deletion can promote a deeper split to this level.
		while (held instanceof MapTree<?,?> tree && tree.shift<shift) {
			int digit=getFirstHash().getHexDigit(tree.shift);
			held=tree.childForDigit(digit).getValue();
		}
		int bit=Integer.expand(1<<i,mask & 0xffff);
		if (held instanceof MapTree<?,?> tree) {
			int digit=Integer.numberOfTrailingZeros(bit);
			if (tree.shift==shift) return ((tree.mask & bit)==0) ? null : tree.childForDigit(digit);
			// A new split above the old tree puts the whole old prefix under one digit.
			return tree.getFirstHash().getHexDigit(shift)==digit ? tree.getRef() : null;
		}
		// A leaf may span several new children. Match their entries against
		// the original leaf to keep the original key and value refs.
		for (int j=0;j<held.count();j++) {
			if ((1<<held.entryAt(j).getKeyHash().getHexDigit(shift))==bit) return held.getRef();
		}
		return null;
	}

	@Override
	public AHashMap<K, V> merge(AHashMap<K, V> b) {
		if ((b == this) || b.isEmpty()) return this;
		if (b.count == 1) return assocEntry(b.entryAt(0));
		// A small right operand needs at most fifteen insertions, without scanning this tree.
		if (!(b instanceof MapTree<K, V> tree)) return super.merge(b);
		return mergeTree(tree);
	}

	@SuppressWarnings("unchecked")
	private AHashMap<K, V> mergeTree(MapTree<K, V> tree) {
		int common = getFirstHash().commonHexPrefixLength(tree.getFirstHash(), Math.min(shift, tree.shift));
		if (common < Math.min(shift, tree.shift)) return join(common, this, tree);
		if (shift < tree.shift) {
			int digit = tree.getFirstHash().getHexDigit(shift);
			int i = Bits.indexForDigit(digit, mask);
			if (i < 0) return insertChild(digit, tree.getRef());
			AHashMap<K, V> child = children[i].getValue();
			AHashMap<K, V> merged = child.merge(tree);
			return (merged == child) ? this : replaceChild(i, merged.getRef());
		}
		if (shift > tree.shift) {
			int digit = getFirstHash().getHexDigit(tree.shift);
			int i = Bits.indexForDigit(digit, tree.mask);
			if (i < 0) return tree.insertChild(digit, getRef());
			AHashMap<K, V> child = tree.children[i].getValue();
			AHashMap<K, V> merged = merge(child);
			return (merged == child) ? tree : tree.replaceChild(i, merged.getRef());
		}
		// Equal prefixes and shifts: retain whole branches unless both sides occupy them.
		Ref<AHashMap<K, V>>[] merged = null;
		int fullMask = mask | tree.mask;
		for (int digit = 0; digit < FANOUT; digit++) {
			if ((fullMask & (1 << digit)) == 0) continue;
			Ref<AHashMap<K, V>> aRef = childForDigit(digit);
			Ref<AHashMap<K, V>> bRef = tree.childForDigit(digit);
			AHashMap<K, V> aChild = aRef.getValue(), bChild = bRef.getValue();
			AHashMap<K, V> child = aChild.merge(bChild);
			if ((merged == null) && (child != aChild)) {
				merged = (Ref<AHashMap<K, V>>[]) new Ref<?>[FANOUT];
				for (int i = 0; i < digit; i++) merged[i] = childForDigit(i);
			}
			if (merged != null) merged[digit] = (child == aChild) ? aRef
					: ((child == bChild) ? bRef : child.getRef());
		}
		return (merged == null) ? this : createFull(merged, shift);
	}

	@Override
	public AHashMap<K, V> mergeWith(AHashMap<K, V> b, MergeFunction<V> func) {
		return mergeWith(b, func, 0);
	}

	@Override
	protected AHashMap<K, V> mergeWith(AHashMap<K, V> b, MergeFunction<V> func, int prefix) {
		if ((b instanceof MapTree)) {
			MapTree<K, V> bt = (MapTree<K, V>) b;
			// Usual case first: both branch at the digit after the known prefix, so share it
			if ((shift == bt.shift) && (shift == prefix)) return mergeWith(bt, func, shift);
			return mergeTrees(bt, func, false);
		}
		if ((b instanceof MapLeaf)) {
			MapLeaf<K, V> bl = (MapLeaf<K, V>) b;
			// Usual case first: every key of b is known to share this tree's prefix
			if ((shift == prefix) || bl.isEmpty()) return mergeWith(bl, func, shift);
			Hash h = getFirstHash();
			AHashMap<K, V> result = mergeWith(bl.filterPrefix(h, shift, true), func, shift);
			// Keys under another prefix lie outside this tree, like those under an absent digit
			return assocAlone(result, bl.filterPrefix(h, shift, false), func);
		}
		throw new Panic("Unrecognised map type: " + b.getClass());
	}

	/**
	 * Merges with a tree whose shift or prefix differs from this one's, or which is not known
	 * to share it, as mergeWith or, with differences, as mergeDifferences
	 */
	private AHashMap<K, V> mergeTrees(MapTree<K, V> b, MergeFunction<V> func, boolean differences) {
		int bshift = b.shift;
		int least = Math.min(shift, bshift);
		int common = getFirstHash().commonHexPrefixLength(b.getFirstHash(), least);
		if (common < least) {
			// No key in common: each is merged with nothing, then joined at the digit where they part
			AHashMap<K, V> empty = Maps.empty();
			AHashMap<K, V> ra = differences ? mergeDifferences(empty, func, shift) : mergeWith(empty, func, shift);
			AHashMap<K, V> rb = differences ? empty.mergeDifferences(b, func, bshift) : empty.mergeWith(b, func, bshift);
			return join(common, ra, rb);
		}
		if (shift == bshift) return differences ? mergeDifferences(b, func, shift) : mergeWith(b, func, shift);
		// One lies under a single digit of the other
		if (shift < bshift) return mergeUnder(this, b.getFirstHash().getHexDigit(shift), b, true, func, differences);
		return mergeUnder(b, getFirstHash().getHexDigit(bshift), this, false, func, differences);
	}

	/**
	 * Merges tree t with map x, all of whose keys lie under digit d of t: x with the child of t
	 * at d, and each other child of t with nothing.
	 *
	 * @param tFirst True if t is the receiver of the merge, false if x is
	 * @param differences True to merge as mergeDifferences, false as mergeWith
	 */
	@SuppressWarnings("unchecked")
	private static <K extends ACell, V extends ACell> AHashMap<K, V> mergeUnder(MapTree<K, V> t, int d, AHashMap<K, V> x, boolean tFirst, MergeFunction<V> func, boolean differences) {
		int s = t.shift;
		AHashMap<K, V> empty = Maps.empty();
		Ref<AHashMap<K, V>>[] newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[FANOUT];
		boolean changed = false;
		for (int digit = 0; digit < FANOUT; digit++) {
			Ref<AHashMap<K, V>> tref = t.childForDigit(digit);
			AHashMap<K, V> tc = tref.getValue();
			AHashMap<K, V> xc = (digit == d) ? x : empty;
			if (tc.isEmpty() && xc.isEmpty()) continue;
			AHashMap<K, V> first = tFirst ? tc : xc;
			AHashMap<K, V> second = tFirst ? xc : tc;
			AHashMap<K, V> rc = differences ? first.mergeDifferences(second, func, s + 1) : first.mergeWith(second, func, s + 1);
			if (rc != tc) changed = true;
			newChildren[digit] = (rc == tc) ? tref : rc.getRef();
		}
		if (tFirst && !changed) return t;
		// A lone child left is the result itself, so a receiver x left unchanged is returned as x
		return createFull(newChildren, s);
	}

	/**
	 * Joins two maps whose keys share their first c hex digits and part at the next
	 */
	@SuppressWarnings("unchecked")
	private static <K extends ACell, V extends ACell> AHashMap<K, V> join(int c, AHashMap<K, V> a, AHashMap<K, V> b) {
		if (b.isEmpty()) return a;
		if (a.isEmpty()) return b;
		Ref<AHashMap<K, V>>[] children = (Ref<AHashMap<K, V>>[]) new Ref<?>[FANOUT];
		children[a.getFirstHash().getHexDigit(c)] = a.getRef();
		children[b.getFirstHash().getHexDigit(c)] = b.getRef();
		return createFull(children, c);
	}

	/**
	 * Adds the entries of a leaf whose keys the result lacks, with the values the function gives
	 * each alone
	 */
	private static <K extends ACell, V extends ACell> AHashMap<K, V> assocAlone(AHashMap<K, V> result, MapLeaf<K, V> b, MergeFunction<V> func) {
		int n = b.size();
		for (int i = 0; i < n; i++) {
			MapEntry<K, V> e = b.entryAt(i);
			V value = func.merge(e.getKey(), null, e.getValue());
			if (value != null) result = result.assocEntry(e.withValue(value));
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private AHashMap<K, V> mergeWith(MapTree<K, V> b, MergeFunction<V> func, int shift) {
		// assume two TreeMaps with identical prefix and shift
		assert (b.shift == shift);
		int fullMask = mask | b.mask;
		// We are going to build full child list only if needed
		Ref<AHashMap<K, V>>[] newChildren = null;
		for (int digit = 0; digit < FANOUT; digit++) {
			int bitMask = 1 << digit;
			if ((fullMask & bitMask) == 0) continue; // nothing to merge at this index
			AHashMap<K, V> ac = childForDigit(digit).getValue();
			AHashMap<K, V> bc = b.childForDigit(digit).getValue();
			AHashMap<K, V> rc = ac.mergeWith(bc, func, shift + 1);
			if (ac != rc) {
				if (newChildren == null) {
					newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[FANOUT];
					for (int ii = 0; ii < digit; ii++) { // copy existing children up to this point
						int chi = Bits.indexForDigit(ii, mask);
						if (chi >= 0) newChildren[ii] = children[chi];
					}
				}
			}
			if (newChildren != null) newChildren[digit] = rc.getRef();
		}
		if (newChildren == null) return this;
		return createFull(newChildren, shift);
	}

	@SuppressWarnings("unchecked")
	private AHashMap<K, V> mergeWith(MapLeaf<K, V> b, MergeFunction<V> func, int shift) {
		Ref<AHashMap<K, V>>[] newChildren = null;
		int ix = 0;
		for (int i = 0; i < FANOUT; i++) {
			int imask = (1 << i); // mask for this digit
			if ((mask & imask) == 0) continue;
			Ref<AHashMap<K, V>> cref = children[ix++];
			AHashMap<K, V> child = cref.getValue();
			MapLeaf<K, V> bSubset = b.filterHexDigits(shift, imask); // filter only relevant elements in b
			AHashMap<K, V> newChild = child.mergeWith(bSubset, func, shift + 1);
			if (child != newChild) {
				if (newChildren == null) {
					newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[16];
					for (int ii = 0; ii < children.length; ii++) { // copy existing children
						int chi = digitForIndex(ii, mask);
						newChildren[chi] = children[ii];
					}
				}
			}
			if (newChildren != null) {
				newChildren[i] = newChild.getRef();
			}
		}
		assert (ix == children.length);
		// if any new children created, create a new Map, else use this
		AHashMap<K, V> result = (newChildren == null) ? this : createFull(newChildren, shift);

		MapLeaf<K, V> extras = b.filterHexDigits(shift, ~mask);
		int en = extras.size();
		for (int i = 0; i < en; i++) {
			MapEntry<K, V> e = extras.entryAt(i);
			V value = func.merge(e.getKey(), null, e.getValue());
			if (value != null) {
				// include only new keys where function result is not null. Re-use existing
				// entry if possible.
				result = result.assocEntry(e.withValue(value));
			}
		}
		return result;
	}
	
	/**
	 * Partition by a digit present in at least one tree. Skipped prefix digits
	 * need not agree because the leaf walk always compares full key hashes.
	 */
	static <K extends ACell,V extends ACell> void visitChanges(AHashMap<K,V> before,AHashMap<K,V> after,
			AHashMap<?,?> selection,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor,Prefixes prefixes) {
		if (prefixes!=null) {
			if (before instanceof MapLeaf && !before.isEmpty()) prefixes.before=before.getFirstHash();
			if (after instanceof MapLeaf && !after.isEmpty()) prefixes.after=after.getFirstHash();
		}
		if (before instanceof MapLeaf<K,V> a && after instanceof MapLeaf<K,V> b) {
			a.visitLeafChanges(b,selection,visitor);
			return;
		}
		if (selection instanceof MapLeaf<?,?> keys) {
			for (int i=0;i<keys.count;i++) visitKey(before,after,keys.entryAt(i).getKeyHash(),visitor,prefixes);
			return;
		}
		int split=Math.min(branchAt(before),branchAt(after));
		if (selection!=null) split=Math.min(split,branchAt(selection));
		int sm=selection==null?0xffff:digitsAt(selection,split,false);
		int am=digitsAt(before,split,selection!=null),bm=digitsAt(after,split,selection!=null);
		int bits=sm & (am|bm);
		boolean learn=(am|bm)<0 && Integer.bitCount(bits)>1;
		if (learn && prefixes==null) prefixes=new Prefixes();
		while (bits!=0) {
			int digit=Integer.numberOfTrailingZeros(bits);
			bits&=bits-1;
			var a=visitPart(before,split,am,digit);
			var b=visitPart(after,split,bm,digit);
			if (sameBranch(a,b)) continue;
			var keys=selection==null?null:part(selection,split,digit).getValue();
			if (learn) prefixes.before=prefixes.after=null;
			visitChanges(a.getValue(),b.getValue(),keys,visitor,prefixes);
			if (learn) {
				if (am<0 && prefixes.before!=null) am=1<<prefixes.before.getHexDigit(split);
				if (bm<0 && prefixes.after!=null) bm=1<<prefixes.after.getHexDigit(split);
				bits&=am|bm;
			}
		}
	}

	private static <K extends ACell,V extends ACell> Ref<AHashMap<K,V>> visitPart(AHashMap<K,V> map,int split,int mask,int digit) {
		if ((mask & (1<<digit))==0) return Maps.emptyRef();
		if (map instanceof MapTree<?,?> tree && tree.shift>split) return map.getRef();
		return part(map,split,digit);
	}

	private static int digitsAt(AHashMap<?,?> map,int split,boolean selected) {
		if (map instanceof MapTree<?,?> tree) {
			if (tree.shift==split) return tree.mask&0xffff;
			if (selected && tree.firstHash==null) return -1; // any selected digit until known
			return 1<<tree.getFirstHash().getHexDigit(split);
		}
		int bits=0;
		for (int i=0;i<map.count;i++) bits|=1<<map.entryAt(i).getKeyHash().getHexDigit(split);
		return bits;
	}

	/** Probe a sparse key on both sides, holding back a promoted subtree until its split. */
	private static <K extends ACell,V extends ACell> void visitKey(AHashMap<K,V> before,AHashMap<K,V> after,
			Hash key,BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor,Prefixes prefixes) {
		while (before instanceof MapTree<K,V> a && after instanceof MapTree<K,V> b) {
			int split=Math.min(a.shift,b.shift);
			int digit=key.getHexDigit(split);
			Ref<AHashMap<K,V>> left=a.shift==split?a.childForDigit(digit):a.getRef();
			Ref<AHashMap<K,V>> right=b.shift==split?b.childForDigit(digit):b.getRef();
			if (sameBranch(left,right)) return;
			before=left.getValue();
			after=right.getValue();
		}
		if (prefixes!=null) {
			// Even a miss in the selected leaf reveals the actual compressed prefix.
			while (before instanceof MapTree<K,V> a) before=a.childForDigit(key.getHexDigit(a.shift)).getValue();
			while (after instanceof MapTree<K,V> b) after=b.childForDigit(key.getHexDigit(b.shift)).getValue();
			if (!before.isEmpty()) prefixes.before=before.getFirstHash();
			if (!after.isEmpty()) prefixes.after=after.getFirstHash();
		}
		var old=before.getEntryByHash(key);
		var next=after.getEntryByHash(key);
		if (!Utils.equals(old,next)) visitor.accept(old,next);
	}

	/**
	 * Split at the first digit on which any of the three maps branches or their
	 * prefixes diverge. A deeper tree occupies one digit intact. Only a small
	 * leaf that straddles a split needs partitioning.
	 */
	@SuppressWarnings("unchecked")
	static <K extends ACell,V extends ACell> AHashMap<K,V> mergeThree(AHashMap<K,V> base,AHashMap<K,V> own,
			AHashMap<K,V> dest,ThreeWayMerge<MapEntry<K,V>> merge,int prefix) {
		if (base instanceof MapLeaf<K,V> b && own instanceof MapLeaf<K,V> o && dest instanceof MapLeaf<K,V> d) {
			return MapLeaf.mergeThree(b,o,d,merge);
		}
		int split=Math.min(branchAt(base),Math.min(branchAt(own),branchAt(dest)));
		if (split>prefix && !sharedPrefix(base,own,dest)) {
			Hash first=(base.isEmpty()?own:base).getFirstHash();
			split=common(first,base,split);
			split=common(first,own,split);
			split=common(first,dest,split);
		}

		Ref<AHashMap<K,V>> empty=Maps.emptyRef();
		Ref<AHashMap<K,V>>[] out=null;
		long size=dest.count;
		int mask=0;
		for (int digit=0;digit<FANOUT;digit++) {
			Ref<AHashMap<K,V>> b=part(base,split,digit);
			Ref<AHashMap<K,V>> o=part(own,split,digit);
			Ref<AHashMap<K,V>> d=part(dest,split,digit);
			Ref<AHashMap<K,V>> kept=d;
			if (b!=o && !b.equals(o)) {
				if (b==d || b.equals(d)) {
					kept=o;
				} else {
					AHashMap<K,V> prior=d.getValue();
					AHashMap<K,V> next=mergeThree(b.getValue(),o.getValue(),prior,merge,split+1);
					if (next!=prior) kept=next.isEmpty()?empty:next.getRef();
				}
			}
			if (kept!=d) {
				size+=kept.getValue().count-d.getValue().count;
				if (out==null) {
					out=new Ref[FANOUT];
					for (int i=0;i<digit;i++) if ((mask & (1<<i))!=0) {
						out[Bits.indexForDigit(i,(short)mask)]=part(dest,split,i);
					}
				}
			}
			if (kept!=empty) {
				if (out!=null) out[Integer.bitCount(mask)]=kept;
				mask|=1<<digit;
			}
		}
		if (out==null) return dest;
		if (size==0) return Maps.empty();
		int n=Integer.bitCount(mask);
		if (n==1) return out[0].getValue();
		if (n<FANOUT) out=Arrays.copyOf(out,n);
		if (size<=MapLeaf.MAX_ENTRIES) return create(out,split,(short)mask,size);
		return new MapTree<>(out,split,(short)mask,size);
	}

	private static int branchAt(AHashMap<?,?> map) {
		return (map instanceof MapTree<?,?> tree)?tree.shift:Hash.HEX_LENGTH;
	}

	private static int common(Hash first,AHashMap<?,?> map,int limit) {
		if (map.isEmpty() || limit==0) return limit;
		int n=first.commonHexPrefixLength(map.getFirstHash(),limit);
		if (map instanceof MapLeaf<?,?> && map.count>1) {
			n=first.commonHexPrefixLength(map.entryAt(map.count-1).getKeyHash(),n);
		}
		return n;
	}

	private static <K extends ACell,V extends ACell> Ref<AHashMap<K,V>> part(AHashMap<K,V> map,int split,int digit) {
		if (map instanceof MapTree<K,V> tree) {
			if (tree.shift==split) return tree.childForDigit(digit);
			return tree.getFirstHash().getHexDigit(split)==digit?tree.getRef():Maps.emptyRef();
		}
		MapLeaf<K,V> part=((MapLeaf<K,V>)map).filterHexDigits(split,1<<digit);
		return part.isEmpty()?Maps.emptyRef():part.getRef();
	}

	@Override
	protected AHashMap<K, V> mergeDifferences(AHashMap<K, V> b, MergeFunction<V> func, int prefix) {
		if ((b instanceof MapTree)) {
			MapTree<K, V> bt = (MapTree<K, V>) b;
			// Usual case first: both branch at the digit after the known prefix, so share it
			if ((shift == bt.shift) && (shift == prefix)) return mergeDifferences(bt, func, shift);
			return mergeTrees(bt, func, true);
		} else {
			// must be ListMap
			MapLeaf<K, V> bl = (MapLeaf<K, V>) b;
			// Usual case first: every key of b is known to share this tree's prefix
			if ((shift == prefix) || bl.isEmpty()) return mergeDifferences(bl, func, shift);
			Hash h = getFirstHash();
			AHashMap<K, V> result = mergeDifferences(bl.filterPrefix(h, shift, true), func, shift);
			// Keys under another prefix lie outside this tree, like those under an absent digit
			return assocAlone(result, bl.filterPrefix(h, shift, false), func);
		}
	}

	@SuppressWarnings("unchecked")
	private AHashMap<K, V> mergeDifferences(MapTree<K, V> b, MergeFunction<V> func, int shift) {
		// assume two MapTrees with identical prefix and shift
		if (this.equals(b)) return this; // no differences to merge
		int fullMask = mask | b.mask;
		Ref<AHashMap<K, V>>[] newChildren = null; // going to build new full child list if needed
		for (int i = 0; i < FANOUT; i++) {
			int bitMask = 1 << i;
			if ((fullMask & bitMask) == 0) continue; // nothing to merge at this index
			Ref<AHashMap<K, V>> aref = childForDigit(i);
			Ref<AHashMap<K, V>> bref = b.childForDigit(i);
			if (aref.equals(bref)) continue; // identical children, no differences
			AHashMap<K, V> ac = aref.getValue();
			AHashMap<K, V> bc = bref.getValue();
			AHashMap<K, V> newChild = ac.mergeDifferences(bc, func,shift+1);
			if (newChild != ac) {
				if (newChildren == null) {
					newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[16];
					for (int ii = 0; ii < 16; ii++) { // copy existing children
						int chi = Bits.indexForDigit(ii, mask);
						if (chi >= 0) newChildren[ii] = children[chi];
					}
				}
			}
			if (newChildren != null) newChildren[i] = (newChild == bc) ? bref : newChild.getRef();
		}
		if (newChildren == null) return this;
		return createFull(newChildren, shift);
	}

	@SuppressWarnings("unchecked")
	private AHashMap<K, V> mergeDifferences(MapLeaf<K, V> b, MergeFunction<V> func, int shift) {
		Ref<AHashMap<K, V>>[] newChildren = null;
		int ix = 0;
		for (int i = 0; i < FANOUT; i++) {
			int imask = (1 << i); // mask for this digit
			if ((mask & imask) == 0) continue;
			Ref<AHashMap<K, V>> cref = children[ix++];
			AHashMap<K, V> child = cref.getValue();
			MapLeaf<K, V> bSubset = b.filterHexDigits(shift, imask); // filter only relevant elements in b
			AHashMap<K, V> newChild = child.mergeDifferences(bSubset, func,shift+1);
			if (child != newChild) {
				if (newChildren == null) {
					newChildren = (Ref<AHashMap<K, V>>[]) new Ref<?>[16];
					for (int ii = 0; ii < children.length; ii++) { // copy existing children
						int chi = digitForIndex(ii, mask);
						newChildren[chi] = children[ii];
					}
				}
			}
			if (newChildren != null) newChildren[i] = newChild.getRef();
		}
		assert (ix == children.length);
		AHashMap<K, V> result = (newChildren == null) ? this : createFull(newChildren, shift);

		MapLeaf<K, V> extras = b.filterHexDigits(shift, ~mask);
		int en = extras.size();
		for (int i = 0; i < en; i++) {
			MapEntry<K, V> e = extras.entryAt(i);
			V value = func.merge(e.getKey(), null, e.getValue());
			if (value != null) {
				// include only new keys where function result is not null. Re-use existing
				// entry if possible.
				result = result.assocEntry(e.withValue(value));
			}
		}
		return result;
	}

	/**
	 * Gets the Ref for the child at the given digit, or an empty map if not found
	 * 
	 * @param digit The hex digit to query at this TreeMap's shift position
	 * @return The child map for this digit, or an empty map if the child does not
	 *         exist
	 */
	private Ref<AHashMap<K, V>> childForDigit(int digit) {
		int ix = Bits.indexForDigit(digit, mask);
		if (ix < 0) return Maps.emptyRef();
		return children[ix];
	}

	@Override
	public <R> R reduceValues(BiFunction<? super R, ? super V, ? extends R> func, R initial) {
		int n = children.length;
		R result = initial;
		for (int i = 0; i < n; i++) {
			result = children[i].getValue().reduceValues(func, result);
		}
		return result;
	}

	@Override
	public <R> R reduceEntries(BiFunction<? super R, MapEntry<K, V>, ? extends R> func, R initial) {
		int n = children.length;
		R result = initial;
		for (int i = 0; i < n; i++) {
			result = children[i].getValue().reduceEntries(func, result);
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	@Override
	public boolean equals(ACell a) {
		if (!(a instanceof MapTree)) return false;
		return equals((MapTree<K, V>) a);
	}

	boolean equals(MapTree<K, V> b) {
		if (this == b) return true;
		if (b==null) return false;
		if (count != b.count) return false;
		if (mask != b.mask) return false;
		if (shift != b.shift) return false;

		Hash h=cachedHash();
		if (h!=null) {
			Hash hb=b.cachedHash();
			if (hb!=null) return h.equals(hb);
		}

		// A branch node compares by hash, which any parent encoding or store needs
		// anyway, so the work is kept. An embedded node compares its children through
		// their refs, since no encoding ever needs its hash.
		if (!compareAsEmbedded(b)) return getHash().equals(b.getHash());
		int n=children.length;
		for (int i=0; i<n; i++) {
			if (!children[i].equals(b.children[i])) return false;
		}
		return true;
	}

	@Override
	public AHashMap<K, V> mapEntries(Function<MapEntry<K, V>, MapEntry<K, V>> func) {
		int n = children.length;
		if (n == 0) return this;
		Ref<AHashMap<K, V>>[] newChildren = children;
		for (int i = 0; i < n; i++) {
			AHashMap<K, V> child = children[i].getValue();
			AHashMap<K, V> newChild = child.mapEntries(func);
			if (child != newChild) {
				if (children == newChildren) {
					newChildren = children.clone();
				}
				newChildren[i] = newChild.getRef();
			}
		}
		if (newChildren == children) return this;

		// Note: creation should remove any empty children. Need to recompute count
		// since
		// entries may have been removed.
		return create(newChildren, shift, mask, computeCount(newChildren));
	}

	@SuppressWarnings("unchecked")
	@Override
	public void validateStructure() throws InvalidDataException {
		Hash firstHash=getFirstHash();
		long childCount=0;
		for (int i = 0; i < children.length; i++) {
			ACell o = children[i].getValue();
			if (!(o instanceof AHashMap)) throw new InvalidDataException("Child "+i+" is not a hash map",this);
			AHashMap<K, V> child=(AHashMap<K, V>) o;
			if (child.isEmpty()) throw new InvalidDataException("Empty child "+i,this);
			int d = digitForIndex(i, mask);
			if (child instanceof MapTree<K, V> tree) {
				if (tree.shift<=shift) throw new InvalidDataException("Child "+i+" shift not greater than "+shift,this);
				checkChildHash(tree.getFirstHash(),firstHash,d,i);
			} else {
				MapLeaf<K, V> leaf=(MapLeaf<K, V>) child;
				long n=leaf.count();
				for (long j=0; j<n; j++) {
					checkChildHash(leaf.entryAt(j).getKeyHash(),firstHash,d,i);
				}
			}
			childCount += child.count();
		}
		if (count != childCount) {
			throw new InvalidDataException("Bad child count, expected " + count + " but children had: " + childCount, this);
		}
	}

	/**
	 * Checks that a key hash in child i shares this tree's prefix and has the child's digit
	 */
	private void checkChildHash(Hash h, Hash firstHash, int digit, int i) throws InvalidDataException {
		if ((h.commonHexPrefixLength(firstHash, shift) < shift) || (h.getHexDigit(shift) != digit)) {
			throw new InvalidDataException("Child "+i+" holds a key outside its digit",this);
		}
	}

	/**
	 * Check for top level structural integrity. Does not traverse branch refs.
	 * @return true if valid, false otherwise
	 */
	boolean isValidStructure() {
		if ((shift<0)||(shift>=Hash.HEX_LENGTH)) return false;
		if (count <= MapLeaf.MAX_ENTRIES) return false;
		if (children.length<2) return false;
		if (children.length != Integer.bitCount(mask & 0xFFFF)) return false;
		for (int i = 0; i < children.length; i++) {
			Ref<AHashMap<K,V>> cref=children[i];
			if (cref == null) return false;
		}
		return true;
	}

	@Override
	public void validateCell() throws InvalidDataException {
		if (!isValidStructure()) throw new InvalidDataException("Bad structure", this);
	}

	@SuppressWarnings("unchecked")
	@Override
	public boolean containsAllKeys(AHashMap<K, V> map) {
		if (map instanceof MapTree) {
			return containsAllKeys((MapTree<K,V>)map, 0);
		}
		// must be a MapLeaf
		long n=map.count;
		for (long i=0; i<n; i++) {
			MapEntry<K,V> me=map.entryAt(i);
			if (!this.containsKeyRef((Ref<ACell>) me.getKeyRef())) return false;
		}
		return true;
	}
	
	/**
	 * Tests whether this tree holds every key of another, given a number of leading hex digits
	 * that every key hash of both is known to share
	 */
	protected boolean containsAllKeys(MapTree<K, V> map, int prefix) {
		// Usual case first: both branch at the digit after the known prefix, so share it
		if ((shift != map.shift) || (shift != prefix)) {
			int least = Math.min(shift, map.shift);
			// Trees that part before either branches have no key in common
			if (getFirstHash().commonHexPrefixLength(map.getFirstHash(), least) < least) return false;
			// A tree branching at an earlier digit has keys under digits this one lacks
			if (map.shift < shift) return false;
			// A tree branching at a later digit lies under one digit of this one
			if (map.shift > shift) return childContainsAllKeys(childForDigit(map.getFirstHash().getHexDigit(shift)).getValue(), map, shift + 1);
		}

		// fist check this mask contains all of target mask
		if ((this.mask|map.mask)!=this.mask) return false;

		for (int i=0; i<FANOUT; i++) {
			Ref<AHashMap<K,V>> child=this.childForDigit(i);
			if (child==null) continue;

			Ref<AHashMap<K,V>> mchild=map.childForDigit(i);
			if (mchild==null) continue;

			if (!childContainsAllKeys(child.getValue(), mchild.getValue(), shift + 1)) return false;
		}
		return true;
	}

	/**
	 * Tests whether a child map holds every key of another map, given a number of leading hex
	 * digits that every key hash of both is known to share
	 */
	private static <K extends ACell, V extends ACell> boolean childContainsAllKeys(AHashMap<K, V> child, AHashMap<K, V> map, int prefix) {
		if ((child instanceof MapTree<K, V> ct) && (map instanceof MapTree<K, V> mt)) return ct.containsAllKeys(mt, prefix);
		return child.containsAllKeys(map);
	}

	@Override
	public byte getTag() {
		return Tag.MAP;
	}

	@Override
	public AHashMap<K,V> toCanonical() {
		if (count > MapLeaf.MAX_ENTRIES) return this;
		// shouldn't be possible?
		throw new TODOException();
	}

	@Override
	public AHashMap<K, V> slice(long start, long end) {
		if ((start<0)||(end>count)||(end<start)) throw new IndexOutOfBoundsException();
		if (start==end) return Maps.empty();
		if ((start==0) && (end==count)) return this;
		if (end-start<=MapLeaf.MAX_ENTRIES) {
			return smallSlice(start,end);
		}
		
		long pos=0L;
		int cc=children.length;
		short m=0;
		int istart=0;
		int iend=0;
		Ref<AHashMap<K,V>>[] newChildren=children; 
		for (int i=0; i<cc; i++ ) {
			AHashMap<K,V> child=children[i].getValue();
			long csize=child.size();
			long cend=pos+csize;
			if (cend<=start) {
				// haven't reached range yet
				istart++; iend++;
				pos+=csize;
				continue;
			} else if (end<=cend) {
				// we reached the end of the range at this child
				if (i==istart) return child.slice(start-pos,end-pos); // slice within single child! important optimisation
				if (end<=pos) break; //nothing to include from this child, we are done
			} 
			// defensive copy if needed
			if (children==newChildren) newChildren=children.clone();
			AHashMap<K,V> newChild=child.slice(Math.max(0, start-pos), Math.min(csize, end-pos));
			newChildren[i]=newChild.getRef();
			
			// mark mash and and extent index range for new child
			m|=(short)(1<<digitForIndex(i,mask));
			iend++;
			pos+=csize; // advance position
		}
		
		newChildren= Arrays.copyOfRange(newChildren, istart, iend);
		return new MapTree<K,V>(newChildren,shift,m,end-start);
	}

	@SuppressWarnings({ "rawtypes", "unchecked" })
	private AHashMap<K, V> smallSlice(long start, long end) {
		int n=(int)(end-start);
		MapEntry[] items=new MapEntry[n];
		for (int i=0; i<n; i++) {
			items[i]=entryAt(start+i);
		}
		return MapLeaf.unsafeCreate(items);
	}

	@Override
	public boolean isCVMValue() {
		return true;
	}

	// Cache of first hash, we don't want to descend tree repeatedly to find this
	private Hash firstHash;
	
	@Override
	protected Hash getFirstHash() {
		if (firstHash==null) firstHash=children[0].getValue().getFirstHash();
		return firstHash;
	}

	@Override
	public long seek(ABlobLike<?> key) {
		throw new TODOException();
	}
}
