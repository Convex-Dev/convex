package convex.lattice.app;

import static convex.lattice.ATimestampedComponent.TIMESTAMP;

import java.util.NoSuchElementException;
import java.util.function.Consumer;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.ATimestampedComponent;
import convex.lattice.History;
import convex.lattice.TransactionalComponent;
import convex.lattice.ValueComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.impl.DLFSDirectory;

/**
 * Run main to rewind a space mission and fly somewhere else. Try arguments
 * {@code 14 Europa} to change the departure day and destination.
 *
 * <p>Everything lives in one local application value. Each checkpoint in
 * the vector is just the state on that day, including the DLFS directory.</p>
 * <pre>{@code
 * {:state   {:timestamp 5 :fuel 90 :files <directory>}
 *  :history [<Earth state> <Moon state>]}
 * }</pre>
 */
public final class TimeMachineExample {
	private static final Keyword STATE=Keyword.intern("state"), HISTORY=Keyword.intern("history");
	private static final Keyword FILES=Keyword.intern("files"), FUEL=Keyword.intern("fuel");

	private TimeMachineExample() {}

	public static void main(String[] args) {
		long day=args.length==0?7:Long.parseLong(args[0]);
		String destination=args.length<2?"Venus":args[1];
		if (day<0 || day>20) throw new IllegalArgumentException("Choose a day from 0 to 20");

		var mission=launch();
		System.out.println("               Day   Fuel   Saves   Root hash    /flight.txt");
		show("Launch",mission);
		mission.fly(5,"Moon",10);
		show("Landing",mission);
		mission.fly(12,"Mars",25);
		show("Landing",mission);
		mission.fly(20,"Ceres",30);
		show("Landing",mission);

		System.out.println("\nRewind to day "+day+" and take a different route.");
		var past=mission.asOf(day);
		show("Last save",past);
		var branch=past.fork();
		branch.fly(21,destination,20);
		show("New route",branch);
		show("Original",mission);
		System.out.println("\nTry another day and destination, e.g. 14 Europa");
	}

	private static void show(String label,Mission mission) {
		System.out.printf("%-14s %3d %6d %7d   %s   %s%n",label,mission.day(),mission.fuel(),
			mission.saves(),mission.value().getHash().toHexString(10),mission.log());
	}

	public static Mission launch() {
		var state=Maps.of(TIMESTAMP,0,FUEL,100,FILES,DLFSNode.createDirectory(CVMLong.ZERO));
		var mission=new Mission(Cursors.root(Maps.of(STATE,state,HISTORY,Vectors.empty())));
		mission.fly(0,"Earth",0);
		return mission;
	}

	public static final class Mission extends ALatticeComponent<AHashMap<Keyword,ACell>>
			implements TransactionalComponent<AHashMap<Keyword,ACell>,Mission> {
		private Mission(AForkableCursor<AHashMap<Keyword,ACell>> cursor) { super(cursor); }

		@Override public Mission rebind(AForkableCursor<AHashMap<Keyword,ACell>> cursor) {
			return new Mission(cursor);
		}

		@Override public Mission fork() { return rebind(storage.fork()); }

		private History<AHashMap<Keyword,ACell>> history() {
			return new History<>(cursor().path(HISTORY),ATimestampedComponent.mapOrder());
		}

		public long saves() { return history().size(); }
		public long day() { return cursor().<CVMLong>path(STATE,TIMESTAMP).get().longValue(); }
		public long fuel() { return cursor().<CVMLong>path(STATE,FUEL).get().longValue(); }

		// The file system shares this mission's cursor and logical clock.
		public DLFSDirectory files() {
			return new DLFSDirectory(cursor().path(STATE,FILES),null,() -> CVMLong.create(day()));
		}

		public String log() {
			var file=files().resolve("flight.txt").entry();
			return file==null?"":Strings.create(file.data()).toString();
		}

		/** Spend fuel, update the file and checkpoint the whole mission in one commit. */
		public void fly(long day,String destination,long cost) {
			checkpoint(day,draft -> {
				long fuel=draft.fuel();
				if (cost<0 || cost>fuel) throw new IllegalArgumentException("Invalid fuel cost");
				String route=draft.log();
				String next=route.isEmpty()?destination:route+" -> "+destination;
				draft.cursor().path(STATE,FUEL).set(CVMLong.create(fuel-cost));
				draft.files().resolve("flight.txt").setData(Strings.create(next).toBlob());
			});
		}

		/** Edit only the supplied draft. The transaction may retry the edit. */
		public void checkpoint(long day,Consumer<Mission> edit) {
			execute(draft -> {
				draft.cursor().path(STATE,TIMESTAMP).set(CVMLong.create(day));
				edit.accept(draft);
				// Capture the state alone. Capturing the mission would nest its history.
				draft.history().capture(new ValueComponent<>(draft.cursor().path(STATE)));
			});
		}

		/** Reconstruct the exact application root just after the selected checkpoint. */
		public Mission asOf(long day) {
			var past=history().prefixAsOf(day).value();
			if (past.isEmpty()) throw new NoSuchElementException("No flight by day "+day);
			var state=past.get(past.count()-1);
			return rebind(Cursors.immutable(Maps.of(STATE,state,HISTORY,past)));
		}
	}
}
