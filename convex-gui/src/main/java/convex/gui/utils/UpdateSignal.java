package convex.gui.utils;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** An {@link UpdateTrigger} that a model fires itself when it may have changed. */
public final class UpdateSignal implements UpdateTrigger {
	private final List<Runnable> subscribers=new CopyOnWriteArrayList<>();

	@Override public Runnable subscribe(Runnable refresh) {
		subscribers.add(refresh);
		return () -> subscribers.remove(refresh);
	}

	/** Signals every subscriber, on the calling thread. */
	public void fire() { for (Runnable subscriber:subscribers) subscriber.run(); }
}
