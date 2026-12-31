# Swing views of lattice components

A `LatticePanel<V>` binds one lattice domain component to a whole Swing view.
The caller constructs the view with its component; the view builds ordinary Swing
widgets and implements one `render(snapshot)` method. There are no field bindings
or setter registrations.

```java
class CounterPanel extends LatticePanel<AInteger> {
    private final JLabel value = new JLabel();
    private final JLabel next = new JLabel();

    CounterPanel(Counter counter) {
        super(counter);
        add(value);
        add(next);
    }

    @Override protected void render(AInteger snapshot) {
        value.setText(snapshot.toString());
        next.setText("Next: " + snapshot.inc());
    }
}
```

The render operation may transform the snapshot into text, a table, a chart or a
different arrangement of child components. Every derived value in that operation
comes from the same immutable snapshot. User actions call domain methods normally;
the base class does not edit, sign, publish or persist state.

## Update triggers

The trigger only signals that the view should read its source again. It carries
no state. The view reads in the background and renders on Swing's event dispatch
thread (EDT) when the snapshot differs by value from the last successful render.
Construct views on the EDT and keep rendering short. Rendering is deferred until
the view is showing, after its constructor has completed.

The default constructor uses `UpdateTrigger.changes(component)`. It registers a
[local watch](../../convex-core/docs/LATTICE_APPLICATIONS.md#watching-local-changes)
and requests a fresh read after each change to the visible value or presence.
If the source rejects watches with `UnsupportedOperationException`, as a
computed cursor can, it falls back to polling every 200 ms. A view can instead
call `super(component, trigger)`. `UpdateTrigger` has one operation:

```java
Runnable subscribe(Runnable refresh);
```

Subscription and the returned unsubscribe action run on the EDT. The callback may
be invoked from any thread; bursts coalesce. A view subscribes before requesting
its initial read, unsubscribes when hidden, and catches up when shown again.
`refresh()` also requests a read while showing, for example after a local command.
The view always reads current state, so concurrent notifications arriving out of
order cannot make it render an older notification's value.

## Incremental migration

An existing model can supply both the snapshot and the trigger:

```java
super(() -> model.getValue().getAccount(address), UpdateTrigger.changes(model));
```

`AccountInfoPanel` uses this constructor with its existing `StateModel<State>`.
It also accepts an `ALatticeComponent<AccountStatus>` directly. Both routes use
the same render method. Neighbouring panels and existing domain APIs can remain
unchanged while views migrate individually.

The supplier must return a consistent immutable snapshot, support background
reads and avoid Swing access. A changed snapshot rerenders the whole view; widget
diffing, selection preservation and any expensive preparation belong to the view.

## Domain and lifecycle boundaries

Binding to a fork displays its private working state; binding to its destination
displays published state. Publication remains explicit under
[CAD035](https://docs.convex.world/docs/cad/cursors) and
[CAD045](https://docs.convex.world/docs/cad/lattice_apps).

Stored nil is delivered to `render(null)`. An absent location calls
`renderAbsent()`, which defaults to `render(null)` and can be overridden to display
absence differently. Reads create no state. Read and render failures call
`onFailure` on the EDT; by default it logs a warning. A later signal retries.

Hiding discards pending delivery and stops the trigger. `close()` permanently stops
the view and is safe from any thread; it does not interrupt a read already running.
`AbstractGUI` already closes child components implementing `AutoCloseable`, so
these panels require no separate binding scope or teardown registration.

The panel owns the subscription. A live component can outlast the panel without
keeping it alive. If an abandoned panel is collected while subscribed, cleanup
queues unsubscription on the EDT even if the source never changes again. GC timing
is unspecified, so hide or close a view for prompt release. Custom triggers
should use the supplied refresh action and avoid capturing the panel in either
their listener or their unsubscribe action. Ordinary component watches outside
the panel still require an explicit `close()`.

## Runnable example

Run `convex.gui.examples.LatticeViewDemo.main` from an IDE, or with an assembled
jar containing this change:

```sh
java -cp convex.jar convex.gui.examples.LatticeViewDemo
```

Two instances of the same `CounterPanel` display a published component and its
fork. **Increment draft** edits only the draft; **Apply** reconciles it into the
published value. **Advance published value** edits the destination independently.
All three commands rely on watches to refresh the views. Each panel derives both its
current and next values in one render operation. The component uses max merge,
which keeps the greater value rather than adding concurrent increments. The
example uses no network or persistent store.

The desktop app's [Social](../README.md#social) window, in `convex.gui.social`, is a
larger example: several views of the application's P2P node, `convex.gui.node.AppNode`,
updated as other people's posts arrive. Closing a view leaves the node running. Its
**Network** tab, `convex.gui.node.NetworkPanel`, builds one snapshot from several sources
and is also a window of its own.
