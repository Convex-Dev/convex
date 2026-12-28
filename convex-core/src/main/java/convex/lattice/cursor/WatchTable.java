package convex.lattice.cursor;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import convex.core.data.ABlobLike;
import convex.core.data.ACell;
import convex.core.data.ADataStructure;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.ASet;
import convex.core.data.Index;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.MissingDataException;
import convex.core.util.Utils;
import convex.lattice.cursor.WatchRoute.Delivery;
import convex.lattice.cursor.WatchRoute.Reader;

/**
 * Immutable registrations at one cursor prefix. Only registration and close copy
 * the affected prefix. Empty branches disappear, including the last root table.
 */
final class WatchTable {
	private static final System.Logger log=System.getLogger(WatchTable.class.getName());
	private final List<WatchRoute.Listener> listeners;
	private final List<View> projections;
	private final Keys keys;

	private WatchTable(List<WatchRoute.Listener> listeners,List<View> projections,Keys keys) {
		this.listeners=listeners;
		this.projections=projections;
		this.keys=keys;
	}

	/** Supply the live delivery to register, or null to remove the same route. */
	static WatchTable update(WatchTable table,WatchRoute route,Delivery delivery) {
		List<WatchRoute.Listener> listeners=table==null?List.of():table.listeners;
		List<View> projections=table==null?List.of():table.projections;
		Keys keys=table==null?null:table.keys;
		if (route instanceof WatchRoute.Listener listener) {
			var copy=new ArrayList<>(listeners);
			if (delivery!=null) copy.add(listener);
			else copy.remove(listener);
			listeners=List.copyOf(copy);
		} else {
			var step=(WatchRoute.Step)route;
			if (!step.keyed()) projections=View.update(projections,step,delivery);
			else keys=(keys==null?Keys.EMPTY:keys).update(step.key(),step,delivery);
		}
		if (keys==null && listeners.isEmpty() && projections.isEmpty()) return null;
		return new WatchTable(listeners,projections,keys);
	}

	void dispatch(Object before,Object after) {
		if (before==after) return;
		for (int i=0;i<listeners.size();i++) {
			try {
				listeners.get(i).callback().accept(before,after);
			} catch (Throwable e) {
				failed(e);
			}
		}
		View.dispatch(projections,null,before,after,null);
		if (keys!=null) keys.dispatch(before,after);
	}

	private static void failed(Throwable failure) {
		Utils.checkRequestFailure(failure);
		log.log(System.Logger.Level.WARNING,"Watch delivery failed",failure);
	}

	/**
	 * Strong and weak subscribers share the same read by binding identity.
	 * Only a live delivery keeps the reader alive. Its token still identifies
	 * this branch for cleanup after the last subscriber becomes unreachable.
	 */
	private record View(WeakReference<Reader> token,WatchTable child) {
		static List<View> update(List<View> views,WatchRoute.Step step,Delivery delivery) {
			var projection=step.projection();
			int i=0;
			for (;i<views.size();i++) {
				var token=views.get(i).token;
				if (projection==null?token==null:projection.matches(token,delivery)) break;
			}
			var existing=i<views.size()?views.get(i):null;
			var child=WatchTable.update(existing==null?null:existing.child,step.next(),delivery);
			var copy=new ArrayList<>(views);
			if (child==null) copy.remove(i);
			else {
				var token=projection==null?null:projection.token(delivery);
				var updated=new View(token,child);
				if (existing==null) copy.add(updated);
				else copy.set(i,updated);
			}
			return List.copyOf(copy);
		}

		private static Object read(Object parent,ACell key) {
			return parent instanceof ADataStructure<?> data?CursorValues.child(data,key):ACursor.MISSING;
		}

		private static Object value(MapEntry<?,?> entry) {
			return entry==null?ACursor.MISSING:entry.getValue();
		}

		static void dispatch(List<View> views,ACell key,Object before,Object after,Change change) {
			for (int i=0;i<views.size();i++) {
				var view=views.get(i);
				try {
					if (view.token!=null) {
						var reader=view.token.get();
						if (reader==null) continue;
						var cursor=reader.cursor();
						view.child.dispatch(cursor.fromSource(before),cursor.fromSource(after));
					} else if (change!=null) {
						view.child.dispatch(value(change.before),value(change.after));
					} else {
						view.child.dispatch(read(before,key),read(after,key));
					}
				} catch (Throwable e) {
					failed(e);
				}
			}
		}
	}

	private record Group(ACell key,List<View> views) {
		void dispatch(Object before,Object after,Change change) {
			View.dispatch(views,key,before,after,change);
		}
	}

	private record Change(Group group,MapEntry<?,?> before,MapEntry<?,?> after) {}

	/**
	 * The container can change kind between commits. Hash maps distinguish exact
	 * keys, while several of those keys may name the same Index slot. Keep Java
	 * callbacks out of the CVM selections and never retain either snapshot here.
	 */
	private record Keys(Group[] groups,AHashMap<ACell,CVMLong> slots,Index<ABlobLike<?>,ASet<ACell>> aliases) {
		static final Keys EMPTY=new Keys(new Group[0],Maps.empty(),Index.none());

		// No key hashing or selection maps until a prefix actually branches.
		private static Keys single(Group group) {
			return new Keys(new Group[]{group},null,null);
		}

		Keys update(ACell key,WatchRoute.Step step,Delivery delivery) {
			CVMLong slot;
			if (groups.length==1) slot=Utils.equals(groups[0].key,key)?CVMLong.ZERO:null;
			else slot=slots.get(key);
			if (slot==null) {
				var group=new Group(key,View.update(List.of(),step,delivery));
				return switch (groups.length) {
					case 0 -> single(group);
					case 1 -> EMPTY.append(groups[0]).append(group);
					default -> append(group);
				};
			}
			int i=(int)slot.longValue();
			var views=View.update(groups[i].views,step,delivery);
			if (!views.isEmpty()) {
				var copy=groups.clone();
				copy[i]=new Group(key,views);
				return new Keys(copy,slots,aliases);
			}
			if (groups.length==1) return null;
			if (groups.length==2) return single(groups[1-i]);
			// Move the last group into the gap. Only its slot number changes.
			var copy=Arrays.copyOf(groups,groups.length-1);
			var remaining=slots.dissoc(key);
			if (i<copy.length) {
				copy[i]=groups[copy.length];
				remaining=remaining.assoc(copy[i].key,slot);
			}
			return new Keys(copy,remaining,aliases(key,false));
		}

		private Keys append(Group group) {
			var copy=Arrays.copyOf(groups,groups.length+1);
			copy[groups.length]=group;
			return new Keys(copy,slots.assoc(group.key,CVMLong.create(groups.length)),aliases(group.key,true));
		}

		private Index<ABlobLike<?>,ASet<ACell>> aliases(ACell key,boolean add) {
			if (!(key instanceof ABlobLike<?> blob)) return aliases;
			ASet<ACell> keys=aliases.get(blob);
			if (keys==null) keys=Sets.empty();
			keys=add?keys.include(key):keys.exclude(key);
			return keys.isEmpty()?aliases.dissoc(blob):aliases.assoc(blob,keys);
		}

		void dispatch(Object before,Object after) {
			// A single step costs only a point lookup. Other container types and
			// changes of kind must use each cursor's own navigation rules.
			if (groups.length>1) {
				Object a=before,b=after;
				if (a==null || a==ACursor.MISSING) a=emptyLike(b);
				if (b==null || b==ACursor.MISSING) b=emptyLike(a);
				List<Change> changes=null;
				if (a instanceof AHashMap<?,?> x && b instanceof AHashMap<?,?> y) changes=select(x,y,slots);
				if (a instanceof Index<?,?> x && b instanceof Index<?,?> y) changes=select(x,y,aliases);
				if (changes!=null) {
					for (int i=0;i<changes.size();i++) {
						var change=changes.get(i);
						change.group.dispatch(before,after,change);
					}
					return;
				}
			}
			for (var group:groups) group.dispatch(before,after,null);
		}

		private static AMap<?,?> emptyLike(Object other) {
			if (other instanceof AHashMap<?,?>) return Maps.empty();
			if (other instanceof Index<?,?>) return Index.none();
			return null;
		}

		private Group group(ACell key) {
			return groups[(int)slots.get(key).longValue()];
		}

		// Resolve candidates before calling user code. If a subtree is unavailable,
		// retry by point lookup so other watches still fire, once each.
		@SuppressWarnings("unchecked")
		private <K extends ACell,V extends ACell> List<Change> select(AMap<K,V> before,AMap<?,?> after,AMap<?,?> selection) {
			var changed=new ArrayList<Change>();
			try {
				before.visitDifferences((AMap<K,V>)after,selection,(old,next) -> {
					ACell key=(next==null?old:next).getKey();
					if (selection==slots) {
						changed.add(new Change(group(key),old,next));
					} else {
						aliases.get(key).forEach(k -> changed.add(new Change(group(k),old,next)));
					}
				});
				return changed;
			} catch (MissingDataException e) {
				// Point reads will report any missing values they actually need.
				return null;
			} catch (Throwable e) {
				failed(e);
				return null;
			}
		}
	}
}
