package convex.gui.utils;

import java.beans.PropertyChangeListener;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import javax.swing.ListModel;
import javax.swing.Timer;
import javax.swing.event.ListDataEvent;
import javax.swing.event.ListDataListener;

import convex.gui.models.StateModel;
import convex.lattice.ALatticeComponent;

/**
 * Signals that a view should read its source again. Subscription and the returned
 * unsubscribe action run on the EDT; signals may arrive on any thread. A signal
 * carries no state and may be coalesced. Each subscription has its own lifetime.
 */
@FunctionalInterface
public interface UpdateTrigger {

	/**
	 * Starts signalling and returns the action that stops this subscription.
	 * Use the supplied signal and keep the view out of the unsubscribe action
	 * so that a source can outlive an abandoned view.
	 */
	Runnable subscribe(Runnable refresh);

	/** Signal a fresh read after commits. Views without an observable root retain local polling. */
	static UpdateTrigger changes(ALatticeComponent<?> component) {
		Objects.requireNonNull(component);
		return refresh -> {
			try {
				return component.watch((before,after) -> refresh.run())::close;
			} catch (UnsupportedOperationException unsupported) {
				return polling(200).subscribe(refresh);
			}
		};
	}

	/** Adapts a Swing list model's events, without polling. */
	static UpdateTrigger changes(ListModel<?> model) {
		Objects.requireNonNull(model);
		return refresh -> {
			ListDataListener listener=new ListDataListener() {
				@Override public void intervalAdded(ListDataEvent e) { refresh.run(); }
				@Override public void intervalRemoved(ListDataEvent e) { refresh.run(); }
				@Override public void contentsChanged(ListDataEvent e) { refresh.run(); }
			};
			model.addListDataListener(listener);
			return () -> model.removeListDataListener(listener);
		};
	}

	/** Signals whenever any of these sources does. */
	static UpdateTrigger any(UpdateTrigger... sources) {
		return refresh -> {
			List<Runnable> stops=new ArrayList<>();
			for (UpdateTrigger source:sources) stops.add(source.subscribe(refresh));
			return () -> stops.forEach(Runnable::run);
		};
	}

	/** A local sampling trigger; the timer exists only for the subscription's lifetime. */
	static UpdateTrigger polling(int millis) {
		if (millis<=0) throw new IllegalArgumentException("Polling interval must be positive");
		return refresh -> {
			Timer timer=new Timer(millis,e -> refresh.run());
			timer.start();
			return timer::stop;
		};
	}

	/** Adapts an existing GUI model's events, without polling. */
	static UpdateTrigger changes(StateModel<?> model) {
		Objects.requireNonNull(model);
		return refresh -> {
			PropertyChangeListener listener=e -> refresh.run();
			model.addPropertyChangeListener(listener);
			return () -> model.removePropertyChangeListener(listener);
		};
	}
}
