package convex.lattice.fs;

import static java.nio.file.StandardWatchEventKinds.*;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import convex.core.data.AString;
import convex.lattice.Watch;

/** One queue per service, one bounded event buffer per registered directory.
 * The service monitor guards both so reset cannot lose a concurrent signal. */
final class DLWatchService implements WatchService {
	static final int MAX_EVENTS=512;
	private final DLFileSystem fs;
	private final HashMap<DLPath,Key> keys=new HashMap<>();
	private final ArrayDeque<Key> ready=new ArrayDeque<>();
	private boolean closed;

	DLWatchService(DLFileSystem fs) { this.fs=fs; }

	private void checkOpen() {
		if (closed) throw new ClosedWatchServiceException();
	}

	synchronized WatchKey register(DLPath path,WatchEvent.Kind<?>[] events,WatchEvent.Modifier[] modifiers) throws IOException {
		checkOpen();
		if (path.getFileSystem()!=fs) throw new ProviderMismatchException();
		var kinds=new HashSet<WatchEvent.Kind<?>>();
		for (var kind:events) {
			Objects.requireNonNull(kind);
			if (kind==OVERFLOW) continue;
			if (kind!=ENTRY_CREATE && kind!=ENTRY_DELETE && kind!=ENTRY_MODIFY) throw new UnsupportedOperationException();
			kinds.add(kind);
		}
		if (kinds.isEmpty()) throw new IllegalArgumentException("No entry events");
		for (var modifier:modifiers) Objects.requireNonNull(modifier);
		if (modifiers.length!=0) throw new UnsupportedOperationException("Watch modifiers are unsupported");
		var absolute=fs.lookupPath(path);
		var existing=keys.get(absolute);
		if (existing!=null) {
			existing.kinds=kinds;
			return existing;
		}

		var key=new Key(path,absolute,kinds);
		// Subscribe before checking existence so a concurrent removal cannot
		// strand a valid key. Delivery waits until registration is complete.
		key.watch=fs.drive.directory().watchDirectory(absolute,key::changed);
		try {
			if (!fs.requireEntry(absolute).isDirectory()) throw new NotDirectoryException(path.toString());
			keys.put(absolute,key);
			return key;
		} finally {
			if (!key.isValid()) key.watch.close();
		}
	}

	@Override public synchronized WatchKey poll() {
		checkOpen();
		Key key=ready.poll();
		if (key!=null) key.state=State.DELIVERED;
		return key;
	}

	@Override public synchronized WatchKey poll(long timeout,TimeUnit unit) throws InterruptedException {
		long remaining=unit.toNanos(timeout);
		long start=System.nanoTime();
		WatchKey key;
		while ((key=poll())==null && remaining>0) {
			TimeUnit.NANOSECONDS.timedWait(this,remaining);
			long now=System.nanoTime();
			remaining-=now-start;
			start=now;
		}
		return key;
	}

	@Override public synchronized WatchKey take() throws InterruptedException {
		WatchKey key;
		while ((key=poll())==null) wait();
		return key;
	}

	@Override public void close() {
		synchronized (this) {
			if (closed) return;
			closed=true;
			for (Key key:keys.values()) key.watch.close();
			keys.clear();
			ready.clear();
			notifyAll();
		}
		fs.removeWatcher(this);
	}

	private record Event<T>(Kind<T> kind,T context) implements WatchEvent<T> {
		@Override public int count() { return 1; }
	}

	private enum State { READY, QUEUED, DELIVERED }

	private final class Key implements WatchKey {
		private final DLPath path,absolute;
		private Set<WatchEvent.Kind<?>> kinds;
		private Watch watch;
		private State state=State.READY;
		private List<WatchEvent<?>> pending=new ArrayList<>();

		Key(DLPath path,DLPath absolute,Set<WatchEvent.Kind<?>> kinds) {
			this.path=path;
			this.absolute=absolute;
			this.kinds=kinds;
		}

		private void signal() {
			if (state!=State.READY) return;
			state=State.QUEUED;
			ready.add(this);
			DLWatchService.this.notifyAll();
		}

		private void changed(DLFSChange change) {
			synchronized (DLWatchService.this) {
				if (!isValid()) return;
				if (change.kind()==DLFSChange.Kind.INVALIDATED) {
					cancel();
					signal();
					return;
				}
				if (!pending.isEmpty() && pending.getFirst().kind()==OVERFLOW) return;
				WatchEvent.Kind<Path> kind=switch (change.kind()) {
					case CREATE -> ENTRY_CREATE;
					case MODIFY -> ENTRY_MODIFY;
					case DELETE -> ENTRY_DELETE;
					default -> null;
				};
				if (kind!=null && !kinds.contains(kind)) return;
				if (kind==null || pending.size()>=MAX_EVENTS) {
					pending.clear();
					pending.add(new Event<>(OVERFLOW,null));
				} else {
					var relative=new DLPath(fs,new AString[]{change.name()},false);
					pending.add(new Event<>(kind,relative));
				}
				signal();
			}
		}

		@Override public DLPath watchable() { return path; }

		@Override public boolean isValid() {
			synchronized (DLWatchService.this) { return keys.get(absolute)==this; }
		}

		@Override public void cancel() {
			synchronized (DLWatchService.this) {
				if (keys.remove(absolute,this)) watch.close();
			}
		}

		@Override public List<WatchEvent<?>> pollEvents() {
			synchronized (DLWatchService.this) {
				if (pending.isEmpty()) return List.of();
				var result=pending;
				pending=new ArrayList<>();
				return result;
			}
		}

		@Override public boolean reset() {
			synchronized (DLWatchService.this) {
				if (!isValid()) return false;
				if (state==State.DELIVERED) {
					state=State.READY;
					if (!pending.isEmpty()) signal();
				}
				return true;
			}
		}
	}
}
