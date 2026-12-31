package convex.core.data;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.InvalidDataException;

/**
 * Experimental persistent B+ tree of ordinary CAD3 cells. The comparator
 * belongs to the owner and must remain stable across updates and reopens.
 * Equal contents may have different tree shapes after different edits.
 *
 * <p>Leaves are vectors of [key value] pairs. Branches are
 * [minimum-keys exclusive-ends children height]. The integer height (one
 * directly above leaves) distinguishes branches from vectors of pairs even
 * at the root, where a leaf can contain just three or four entries.
 * Branch columns have the same length, 8..16 except at the root. Separators
 * are the actual first keys of the children. Ends are cumulative row counts
 * local to this branch, so routing by rank never reads sibling subtrees.
 *
 * @param <K> Type of keys
 * @param <V> Type of values
 */
public final class BTree<K extends ACell,V extends ACell> extends AOrderedTree<K,V> {
	private static final int MAX=16, MIN=8;
	// 2 * 8^21 would exceed Long.MAX_VALUE.
	private static final int MAX_HEIGHT=20;
	private static final AVector<ACell> EMPTY=Vectors.empty();
	private final AVector<ACell> root;

	private BTree(AVector<ACell> root,Comparator<? super K> comparator) {
		super(comparator);
		this.root=root;
	}

	/** Empty tree with the supplied order. */
	public static <K extends ACell,V extends ACell> BTree<K,V> empty(Comparator<? super K> comparator) {
		return new BTree<>(EMPTY,comparator);
	}

	/** Builds a tree, rejecting source keys that compare equal. */
	public static <K extends ACell,V extends ACell> BTree<K,V> create(
			Map<? extends K,? extends V> source, Comparator<? super K> comparator) {
		var entries=new ArrayList<>(source.entrySet());
		entries.sort((a,b)->comparator.compare(a.getKey(),b.getKey()));
		return fromSorted(entries,comparator);
	}

	/**
	 * Pack a single traversal of strictly increasing entries in linear time.
	 * Only the right edge is buffered. Reject duplicate or out-of-order keys.
	 */
	public static <K extends ACell,V extends ACell> BTree<K,V> fromSorted(
			Iterable<? extends Map.Entry<? extends K,? extends V>> entries,Comparator<? super K> comparator) {
		return fromSorted(entries.iterator(),comparator);
	}

	/**
	 * Pack the remaining entries from the iterator's current position in one pass.
	 * Keys must be strictly increasing under the supplied comparator.
	 */
	public static <K extends ACell,V extends ACell> BTree<K,V> fromSorted(
			Iterator<? extends Map.Entry<? extends K,? extends V>> entries,Comparator<? super K> comparator) {
		var builder=new Builder<K,V>(comparator);
		while (entries.hasNext()) builder.add(entries.next());
		return builder.build();
	}

	/** Single-use receiver for sorted entries, including entries from a difference visitor. */
	public static final class Builder<K extends ACell,V extends ACell> {
		private final Comparator<? super K> order;
		private Level leaves=new Level(0);
		private K previous;

		public Builder(Comparator<? super K> comparator) {
			order=Objects.requireNonNull(comparator);
		}

		/** Add an entry strictly after the previous key. Preserve native references. */
		public void add(Map.Entry<? extends K,? extends V> entry) {
			if (leaves==null) throw new IllegalStateException("Builder already finished");
			K key=entry.getKey();
			if (leaves.size==0 ? order.compare(key,key)!=0 : order.compare(previous,key)>=0) {
				throw new IllegalArgumentException("Expected strictly increasing keys");
			}
			leaves.add(entry instanceof MapEntry<?,?> pair ? pair : MapEntry.create(key,entry.getValue()));
			previous=key;
		}

		/** Finish the last nodes and release the builder's references. */
		public BTree<K,V> build() {
			if (leaves==null) throw new IllegalStateException("Builder already finished");
			var result=leaves.finish();
			leaves=null;
			previous=null;
			return new BTree<>(result,order);
		}
	}

	// Delay flushing a full node until a valid sibling is guaranteed. The
	// final two nodes can then share a short tail without revisiting a child.
	private static final class Level {
		private final int height;
		@SuppressWarnings("unchecked")
		private final AVector<ACell>[] items=(AVector<ACell>[])new AVector<?>[MAX+MIN];
		private int size;
		private Level parent;

		Level(int height) { this.height=height; }

		void add(AVector<ACell> item) {
			items[size++]=item;
			if (size==items.length) flush(MAX);
		}

		private AVector<ACell> pack(int n) {
			var children=column(n,i->items[i].getRef());
			if (height==0) return children;
			var keys=column(n,i->part(items[i],0).getElementRef(0));
			long total=0;
			ACell[] ends=new ACell[n];
			for (int i=0;i<n;i++) {
				total=Math.addExact(total,count(items[i]));
				ends[i]=CVMLong.create(total);
			}
			return Vectors.create(keys,Vectors.create(ends),children,CVMLong.create(height));
		}

		private void flush(int n) {
			if (parent==null) parent=new Level(height+1);
			parent.add(pack(n));
			size-=n;
			System.arraycopy(items,n,items,0,size);
		}

		AVector<ACell> finish() {
			if (size>MAX) flush(size/2);
			var node=pack(size);
			if (parent==null) return node;
			parent.add(node);
			return parent.finish();
		}
	}

	/**
	 * Reopens a trusted root without walking it. Use the original comparator.
	 * Call {@link #validate()} before using data from an untrusted source.
	 * @throws IllegalArgumentException if the root is null or exceeds the maximum node size
	 */
	@SuppressWarnings("unchecked")
	public static <K extends ACell,V extends ACell> BTree<K,V> wrap(AVector<?> root,Comparator<? super K> comparator) {
		if (root==null || root.count()>MAX) throw new IllegalArgumentException("Invalid tree root");
		return new BTree<>((AVector<ACell>)root,comparator);
	}

	@Override public AVector<ACell> getData() { return root; }
	@Override public long count() { return count(root); }

	@SuppressWarnings("unchecked")
	private static AVector<ACell> part(AVector<ACell> node,int i) {
		return (AVector<ACell>)node.get(i);
	}

	private static boolean leaf(AVector<ACell> node) {
		return node.count()!=4 || !AInteger.isLong(node.get(3));
	}

	private static int height(AVector<ACell> node) {
		return leaf(node) ? 0 : (int)((AInteger)node.get(3)).longValue();
	}

	private static int width(AVector<ACell> node) { return leaf(node) ? node.size() : part(node,0).size(); }
	private static AVector<ACell> child(AVector<ACell> node,int i) { return part(part(node,2),i); }

	// Position of the gap before child i (including the gap after the last child).
	private static long offset(AVector<ACell> node,int i) {
		return i==0 ? 0 : ((AInteger)part(node,1).get(i-1)).longValue();
	}

	private static long count(AVector<ACell> node) {
		if (leaf(node)) return node.count();
		return offset(node,part(node,1).size());
	}

	@SuppressWarnings("unchecked")
	private static <T extends ACell> T item(AVector<ACell> v,int i) {
		return (T)v.get(i);
	}

	// CAD3 decodes a MapEntry as an ordinary two-element vector.
	private static AVector<ACell> pair(AVector<ACell> entries,int i) {
		var p=part(entries,i);
		if (p.count()!=2) throw new IllegalArgumentException("Expected a key/value pair");
		return p;
	}

	// Lower bound at a leaf, predecessor (clamped to the leftmost child) at a branch.
	private int slot(AVector<ACell> node,K key) {
		boolean isLeaf=leaf(node);
		var keys=isLeaf ? node : part(node,0);
		int lo=0, hi=keys.size();
		while (lo<hi) {
			int mid=(lo+hi)>>>1;
			K candidate=isLeaf ? item(pair(keys,mid),0) : item(keys,mid);
			int cmp=comparator().compare(candidate,key);
			if (cmp==0) return mid;
			if (cmp<0) lo=mid+1;
			else hi=mid;
		}
		return isLeaf ? lo : Math.max(0,lo-1);
	}

	private static int slotAt(AVector<ACell> node,long position) {
		var ends=part(node,1);
		int lo=0, hi=ends.size();
		while (lo<hi) {
			int mid=(lo+hi)>>>1;
			if (((AInteger)ends.get(mid)).longValue()<=position) lo=mid+1;
			else hi=mid;
		}
		return lo;
	}

	@Override
	public long seek(K key) {
		var node=root;
		long rank=0;
		while (!leaf(node)) {
			int i=slot(node,key);
			rank+=offset(node,i);
			node=child(node,i);
		}
		return rank+slot(node,key);
	}

	private int partitionSlot(AVector<ACell> keys,boolean isLeaf,Predicate<? super K> before) {
		int lo=0, hi=keys.size();
		while (lo<hi) {
			int mid=(lo+hi)>>>1;
			K key=isLeaf ? item(pair(keys,mid),0) : item(keys,mid);
			if (before.test(key)) lo=mid+1;
			else hi=mid;
		}
		return lo;
	}

	@Override
	protected long partitionPoint(Predicate<? super K> before) {
		var node=root;
		long rank=0;
		while (true) {
			boolean isLeaf=leaf(node);
			var keys=isLeaf ? node : part(node,0);
			int lo=partitionSlot(keys,isLeaf,before);
			if (isLeaf || lo==0) return rank+lo;
			// The last child whose minimum passes may only partly pass.
			rank+=offset(node,lo-1);
			node=child(node,lo-1);
		}
	}

	@Override
	protected MapEntry<K,V> firstMatch(ToIntFunction<? super K> comparison) {
		Predicate<K> before=key->comparison.applyAsInt(key)<0;
		var node=root;
		AVector<ACell> nextParent=null;
		int nextSlot=0;
		while (!leaf(node)) {
			var keys=part(node,0);
			int i=partitionSlot(keys,false,before);
			// A run can start in the preceding child. Remember the nearest
			// successor without loading it or walking from the root again.
			if (i<keys.count()) {
				nextParent=node;
				nextSlot=i;
			}
			if (i==0) break;
			node=child(node,i-1);
		}
		if (leaf(node)) {
			int i=partitionSlot(node,true,before);
			if (i<node.count()) {
				var candidate=entry(node,i);
				return comparison.applyAsInt(candidate.getKey())==0 ? candidate : null;
			}
		}
		if (nextParent==null || comparison.applyAsInt(item(part(nextParent,0),nextSlot))!=0) return null;
		node=child(nextParent,nextSlot);
		while (!leaf(node)) node=child(node,0);
		return entry(node,0);
	}

	@SuppressWarnings("unchecked")
	private MapEntry<K,V> entry(AVector<ACell> node,int i) {
		var p=pair(node,i);
		if (p instanceof MapEntry<?,?> entry) return (MapEntry<K,V>)entry;
		return MapEntry.fromRefs((Ref<K>)p.getElementRef(0),(Ref<V>)p.getElementRef(1));
	}

	@Override
	public MapEntry<K,V> entryAt(long position) {
		if (position<0 || position>=count()) throw new IndexOutOfBoundsException(position);
		var node=root;
		while (!leaf(node)) {
			int i=slotAt(node,position);
			position-=offset(node,i);
			node=child(node,i);
		}
		return entry(node,(int)position);
	}

	/**
	 * Descends to the starting position on first use. A scan of m consecutive
	 * entries in either direction costs O(log n + m) and retains one path.
	 */
	@Override
	public ListIterator<MapEntry<K,V>> listIterator(long start) {
		return leaf(root) ? super.listIterator(start) : new TreeIterator(start);
	}

	// One pending child (or leaf pair) per level. Inspect the minimum and
	// reference in the parent before deciding whether to fetch the child.
	private final class Frontier {
		final AVector<ACell>[] path;
		final int[] slots;
		int depth;

		@SuppressWarnings("unchecked")
		Frontier() {
			int h=height(root);
			if (h<0 || h>MAX_HEIGHT) throw new IllegalStateException("Invalid tree height");
			path=(AVector<ACell>[])new AVector<?>[h+1];
			slots=new int[h+1];
			path[0]=root;
			if (root.isEmpty()) depth=-1;
		}

		int level() { return path.length-1-depth; }
		Ref<?> ref() {
			var node=path[depth];
			return (level()==0 ? node : part(node,2)).getElementRef(slots[depth]);
		}
		K minimum() {
			var node=path[depth];
			int i=slots[depth];
			return level()==0 ? item(pair(node,i),0) : item(part(node,0),i);
		}
		MapEntry<K,V> current() { return entry(path[depth],slots[depth]); }
		void advance() {
			while (depth>=0 && ++slots[depth]==width(path[depth])) depth--;
		}
		void descend() {
			path[depth+1]=child(path[depth],slots[depth]);
			slots[++depth]=0;
		}

		// The nearest following separator bounds this child's key interval.
		boolean excluded(AOrderedTree<K,?> selection) {
			if (level()==0) return selection.getEntry(minimum())==null;
			long i=selection.seek(minimum());
			if (i==selection.count()) return true;
			for (int d=depth;d>=0;d--) {
				int next=slots[d]+1;
				if (next<width(path[d])) {
					K upper=item(part(path[d],0),next);
					return comparator().compare(selection.entryAt(i).getKey(),upper)>=0;
				}
			}
			return false;
		}
	}

	@Override
	public void visitDifferences(AOrderedTree<K,V> after,AOrderedTree<K,?> selection,
			BiConsumer<MapEntry<K,V>,MapEntry<K,V>> visitor) {
		if (!(after instanceof BTree<K,V> other)) {
			super.visitDifferences(after,selection,visitor);
			return;
		}
		if (root==other.root || AMap.sameBranch(root.getRef(),other.root.getRef())
				|| (selection!=null && selection.count()==0)) return;
		var a=new Frontier();
		var b=other.new Frontier();
		while (a.depth>=0 || b.depth>=0) {
			if (a.depth>=0 && b.depth>=0 && a.level()==b.level() && AMap.sameBranch(a.ref(),b.ref())) {
				a.advance();
				b.advance();
				continue;
			}
			if (selection!=null) {
				if (a.depth>=0 && a.excluded(selection)) { a.advance(); continue; }
				if (b.depth>=0 && b.excluded(selection)) { b.advance(); continue; }
			}
			// Splits can shift slots and change heights. Expand only the
			// earlier side, or the taller side when their minima coincide.
			int cmp=a.depth<0 ? 1 : b.depth<0 ? -1 : comparator().compare(a.minimum(),b.minimum());
			if (cmp==0) cmp=Integer.compare(b.level(),a.level());
			if (cmp<0) {
				if (a.level()>0) a.descend();
				else { visitor.accept(a.current(),null); a.advance(); }
			} else if (cmp>0) {
				if (b.level()>0) b.descend();
				else { visitor.accept(null,b.current()); b.advance(); }
			} else if (a.level()>0) {
				a.descend();
				b.descend();
			} else {
				var before=a.current();
				var next=b.current();
				if (!before.equals(next)) visitor.accept(before,next);
				a.advance();
				b.advance();
			}
		}
	}

	private final class TreeIterator extends EntryIterator {
		private final AVector<ACell>[] path;
		private final long[] starts;
		private int depth;

		@SuppressWarnings("unchecked")
		TreeIterator(long start) {
			super(start);
			int height=height(root);
			if (height<1 || height>MAX_HEIGHT) throw new IllegalStateException("Invalid tree height");
			path=(AVector<ACell>[])new AVector<?>[height+1];
			starts=new long[height+1];
			path[0]=root;
		}

		@Override protected MapEntry<K,V> read(long index) {
			// Each start is the absolute rank of a node's first entry. Climb
			// only as far as the shared ancestor, then reuse the path slots.
			while (index<starts[depth] || index-starts[depth]>=count(path[depth])) depth--;
			while (depth<path.length-1) {
				var node=path[depth];
				long local=index-starts[depth];
				int i=local==0 ? 0 : slotAt(node,local);
				starts[depth+1]=starts[depth]+offset(node,i);
				path[depth+1]=child(node,i);
				depth++;
			}
			return entry(path[depth],(int)(index-starts[depth]));
		}
	}

	@Override
	public MapEntry<K,V> getEntry(K key) {
		var node=root;
		while (!leaf(node)) node=child(node,slot(node,key));
		int i=slot(node,key);
		return matches(node,i,key) ? entry(node,i) : null;
	}

	private boolean matches(AVector<ACell> node,int i,K key) {
		return i<node.count() && comparator().compare(item(pair(node,i),0),key)==0;
	}

	@Override
	protected void visit(long start,long end,BiConsumer<? super K,? super V> visitor) {
		if (start<end) visit(root,start,end,visitor);
	}

	private void visit(AVector<ACell> node,long start,long end,BiConsumer<? super K,? super V> visitor) {
		if (leaf(node)) {
			for (int i=(int)start;i<end;i++) {
				var p=pair(node,i);
				visitor.accept(item(p,0),item(p,1));
			}
			return;
		}
		int i=slotAt(node,start);
		long base=offset(node,i);
		while (base<end) {
			long next=offset(node,i+1);
			visit(child(node,i),Math.max(0,start-base),Math.min(end,next)-base,visitor);
			i++;
			base=next;
		}
	}

	// Copy references, never load the unaffected children or values. A temporary
	// column can span two chunks during a split or a redistribution.
	@SuppressWarnings({"unchecked","rawtypes"})
	private static AVector<ACell> column(int size,IntFunction<Ref<ACell>> source) {
		if (size==0) return Vectors.empty();
		Ref<ACell>[] items=new Ref[size];
		for (int i=0;i<size;i++) items[i]=source.apply(i);
		if (size<=MAX) return new VectorLeaf<>(items);
		AVector<ACell> prefix=new VectorLeaf<>(Arrays.copyOf(items,MAX));
		var tail=Arrays.copyOfRange(items,MAX,size);
		if (size==2*MAX) return prefix.appendChunk(new VectorLeaf<>(tail));
		return new VectorLeaf<>(tail,prefix.getRef(),size);
	}

	private static AVector<ACell> insert(AVector<ACell> v,int index,ACell value) {
		if (index==v.count()) return v.append(value);
		return column(v.size()+1,i->i==index ? Ref.get(value) : v.getElementRef(i<index ? i : i-1));
	}

	private static AVector<ACell> joinColumns(AVector<ACell> a,AVector<ACell> b) {
		int n=a.size();
		return column(n+b.size(),i->i<n ? a.getElementRef(i) : b.getElementRef(i-n));
	}

	/** Combine siblings at the same level, rebasing the right child's offsets. */
	private static AVector<ACell> join(AVector<ACell> a,AVector<ACell> b) {
		if (leaf(a)) return joinColumns(a,b);
		var keys=joinColumns(part(a,0),part(b,0));
		int n=width(a);
		long base=count(a);
		var ends=column(keys.size(),i->i<n ? part(a,1).getElementRef(i)
				: Ref.get(CVMLong.create(base+offset(b,i-n+1))));
		return Vectors.create(keys,ends,joinColumns(part(a,2),part(b,2)),a.get(3));
	}

	// Slicing across a vector chunk boundary via concat can force lazy refs.
	private static AVector<ACell> window(AVector<ACell> v,int lo,int hi) {
		if (hi<=MAX) return v.slice(lo,hi);
		return column(hi-lo,i->v.getElementRef(lo+i));
	}

	private static AVector<ACell> span(AVector<ACell> node,int lo,int hi) {
		if (lo==0 && hi==width(node)) return node;
		if (leaf(node)) return window(node,lo,hi);
		var keys=window(part(node,0),lo,hi);
		long base=offset(node,lo);
		var ends=column(hi-lo,i->Ref.get(CVMLong.create(offset(node,lo+i+1)-base)));
		return Vectors.create(keys,ends,window(part(node,2),lo,hi),node.get(3));
	}

	private static AVector<ACell> parent(AVector<ACell> left,AVector<ACell> right) {
		return Vectors.create(Vectors.create(part(left,0).get(0),part(right,0).get(0)),
				Vectors.create(CVMLong.create(count(left)),CVMLong.create(Math.addExact(count(left),count(right)))),
				Vectors.create(left,right),CVMLong.create(height(left)+1));
	}

	// Replace one or two adjacent children. Derive the suffix counts from the
	// old ends, so even a split never needs to read the other children.
	private static AVector<ACell> replace(AVector<ACell> node,int at,int removed,
			AVector<ACell> left,AVector<ACell> right) {
		int added=right==null ? 1 : 2;
		int shift=added-removed;
		int size=width(node)+shift;
		long end=Math.addExact(offset(node,at),count(left));
		long delta=(right==null ? end : Math.addExact(end,count(right)))-offset(node,at+removed);
		var oldKeys=part(node,0);
		var oldChildren=part(node,2);
		var keys=(added==1 && removed==1) ? oldKeys.assoc(at,part(left,0).get(0))
				: column(size,i->{
					if (i==at) return part(left,0).getElementRef(0);
					if (i==at+1 && right!=null) return part(right,0).getElementRef(0);
					return oldKeys.getElementRef(i<at ? i : i-shift);
				});
		var ends=column(size,i->{
			if (i<at) return part(node,1).getElementRef(i);
			return Ref.get(CVMLong.create(i==at ? end : Math.addExact(offset(node,i-shift+1),delta)));
		});
		var children=column(size,i->{
			if (i==at) return left.getRef();
			if (i==at+1 && right!=null) return right.getRef();
			return oldChildren.getElementRef(i<at ? i : i-shift);
		});
		return Vectors.create(keys,ends,children,node.get(3));
	}

	private static AVector<ACell> redistribute(AVector<ACell> node,int at,int removed,
			AVector<ACell> combined,int split) {
		if (width(combined)<=MAX) return replace(node,at,removed,combined,null);
		return replace(node,at,removed,span(combined,0,split),span(combined,split,width(combined)));
	}

	@Override
	public BTree<K,V> assoc(K key,V value) {
		if (count()==0) comparator().compare(key,key); // Check domain even on the first insert.
		var next=edit(root,key,value,false,true);
		if (next==root) return this;
		if (width(next)>MAX) next=parent(span(next,0,MIN+1),span(next,MIN+1,MAX+1));
		return new BTree<>(next,comparator());
	}

	@Override
	public BTree<K,V> dissoc(K key) {
		var next=edit(root,key,null,true,true);
		if (next==root) return this;
		if (!leaf(next) && width(next)==1) next=child(next,0);
		return new BTree<>(next,comparator());
	}

	private AVector<ACell> edit(AVector<ACell> node,K key,V value,boolean remove,boolean rightmost) {
		int i=slot(node,key);
		if (leaf(node)) {
			if (!matches(node,i,key)) {
				if (remove) return node;
				return insert(node,i,MapEntry.create(key,value));
			}
			if (remove) return node.dissocAt(i);
			var old=entry(node,i);
			var changed=old.withValue(value);
			return changed==old ? node : node.assoc(i,changed);
		}

		boolean last=rightmost && i==width(node)-1;
		var before=child(node,i);
		var after=edit(before,key,value,remove,last);
		if (before==after) return node;
		if (count(before)==count(after)) return node.assoc(2,part(node,2).assoc(i,after));
		int n=width(after);
		if (n>MAX) {
			// For a growing right edge, use spare room in the preceding leaf.
			// Its occupancy is known from the ends alone. Leave two free slots
			// on the left for out-of-order inserts, keeping both leaves >= MIN.
			if (last && leaf(after) && i>0 && offset(node,i)-offset(node,i-1)<=12) {
				return redistribute(node,i-1,2,join(child(node,i-1),after),MAX-2);
			}
			return redistribute(node,i,1,after,last ? MIN+1 : MIN);
		}
		if (n<MIN) {
			int at=i==0 ? 0 : i-1;
			var pair=i==0 ? join(after,child(node,1)) : join(child(node,i-1),after);
			return redistribute(node,at,2,pair,width(pair)/2);
		}
		return replace(node,i,1,after,null);
	}

	/**
	 * Join disjoint, already ordered runs by rebuilding only their boundary.
	 * Both trees must use the same ordering. The second run must start after
	 * every key in this one.
	 */
	public BTree<K,V> concat(BTree<K,V> next) {
		if (next.root.isEmpty()) return this;
		if (root.isEmpty()) return new BTree<>(next.root,comparator());
		if (comparator().compare(entryAt(count()-1).getKey(),next.entryAt(0).getKey())>=0) {
			throw new IllegalArgumentException("Overlapping or unordered runs");
		}
		return new BTree<>(concatenate(root,next.root),comparator());
	}

	@Override
	public BTree<K,V> slice(long start,long end) {
		long n=count();
		if (start<0 || end<start || end>n) return null;
		if (start==0 && end==n) return this;
		if (start==end) return empty(comparator());
		return new BTree<>(slice(root,start,end),comparator());
	}

	private static AVector<ACell> slice(AVector<ACell> node,long start,long end) {
		if (start==0 && end==count(node)) return node;
		if (leaf(node)) return span(node,(int)start,(int)end);
		int first=slotAt(node,start), last=slotAt(node,end-1);
		long base=offset(node,first);
		if (first==last) return slice(child(node,first),start-base,end-base);
		AVector<ACell> left=null,right=null;
		if (start>base) {
			left=slice(child(node,first),start-base,offset(node,first+1)-base);
			first++;
		}
		if (end<offset(node,last+1)) {
			right=slice(child(node,last),0,end-offset(node,last));
			last--;
		}
		AVector<ACell> middle=null;
		if (first<last) middle=span(node,first,last+1);
		else if (first==last) middle=child(node,first);
		return concatenate(concatenate(left,middle),right);
	}

	private static AVector<ACell> concatenate(AVector<ACell> a,AVector<ACell> b) {
		if (a==null) return b;
		if (b==null) return a;
		var result=attach(a,b,height(a)-height(b));
		int n=width(result);
		if (n<=MAX) return result;
		return parent(span(result,0,n/2),span(result,n/2,n));
	}

	// Descend the taller boundary to join equal-height nodes. A short root
	// folds into its neighbour before becoming a non-root child.
	private static AVector<ACell> attach(AVector<ACell> a,AVector<ACell> b,int difference) {
		if (difference==0) return join(a,b);
		if (difference>0) {
			int last=width(a)-1;
			var pair=attach(child(a,last),b,difference-1);
			return redistribute(a,last,1,pair,width(pair)/2);
		}
		var pair=attach(a,child(b,0),difference+1);
		return redistribute(b,0,1,pair,width(pair)/2);
	}

	/**
	 * {@inheritDoc}
	 * Checks node occupancy, pair layout, child ranges, separators, cumulative
	 * counts and heights in one linear pass. For full cell validation call
	 * {@code getData().validate()} separately.
	 */
	@Override
	public void validate() throws InvalidDataException {
		try {
			validate(root,0,null);
		} catch (IllegalArgumentException | ClassCastException | ArithmeticException | NullPointerException e) {
			throw new InvalidDataException("Invalid ordered tree",root,e);
		}
	}

	// The next separator is an exclusive upper bound, even if its key is nil.
	private int validate(AVector<ACell> node,int depth,Ref<ACell> upper) throws InvalidDataException {
		if (depth>MAX_HEIGHT) throw new InvalidDataException("Invalid tree depth",node);
		boolean isLeaf=leaf(node);
		var keys=isLeaf ? node : part(node,0);
		long n=keys.count();
		int min=depth==0 ? (isLeaf ? 0 : 2) : MIN;
		if (n<min || n>MAX || (!isLeaf && (part(node,1).count()!=n || part(node,2).count()!=n))) {
			throw new InvalidDataException("Invalid node width",node);
		}
		K previous=null;
		for (int i=0;i<n;i++) {
			K key=isLeaf ? item(pair(node,i),0) : item(keys,i);
			if (comparator().compare(key,key)!=0 || (i>0 && comparator().compare(previous,key)>=0)) {
				throw new InvalidDataException("Unordered keys",node);
			}
			previous=key;
		}
		if (isLeaf) {
			if (upper!=null && comparator().compare(previous,asKey(upper.getValue()))>=0) {
				throw new InvalidDataException("Overlapping leaves",node);
			}
			return depth;
		}
		long total=0;
		int height=-1;
		for (int i=0;i<n;i++) {
			var subtree=child(node,i);
			int h=validate(subtree,depth+1,i+1<n ? keys.getElementRef(i+1) : upper);
			if (i>0 && h!=height) throw new InvalidDataException("Unequal leaf depths",node);
			height=h;
			if (!keys.getElementRef(i).equals(part(subtree,0).getElementRef(0))) {
				throw new InvalidDataException("Incorrect separator",node);
			}
			total=Math.addExact(total,count(subtree));
			if (!AInteger.isLong(part(node,1).get(i)) || offset(node,i+1)!=total) {
				throw new InvalidDataException("Incorrect end position",node);
			}
		}
		if (((AInteger)node.get(3)).longValue()!=height-depth) throw new InvalidDataException("Incorrect branch height",node);
		return height;
	}

	@SuppressWarnings("unchecked")
	private K asKey(ACell key) { return (K)key; }
}
