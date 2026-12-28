/**
 * Local application use cases, written against small example hosts and domain
 * components. Tests can assemble complete applications in memory or persist and
 * reopen them with a store; no node runtime or network is required. Internal
 * component behaviour belongs in the corresponding class unit tests.
 * Applications use {@link convex.lattice.SingleRegion} or
 * {@link convex.lattice.Regions} to compose domain components with standard
 * routing and publication. Each makes its region with a factory, so the
 * application's sync publishes it; a shared region instance is published by the
 * application that made it.
 * Owned collections use {@link convex.lattice.OwnedIndex} with an application
 * verifier or {@link convex.lattice.KeyOwnedIndex} for public-key owners.
 *
 * <p>Start with {@link convex.lattice.app.FavouritesExample} for a complete small
 * domain model: an owner index, signed records, {@link convex.lattice.ATimestampedComponent}
 * ordering and an embedded {@link convex.lattice.SetComponent}. The root application
 * extends {@link convex.lattice.SingleRegion} over a standard owned index, hiding
 * region assembly behind its domain API. The tests supply the clock. Its application
 * tests cover shared edits, incoming verification, replay, ties and publication;
 * its persistence test adds Etch without changing the domain components.
 * Relay tests preserve unfamiliar signed payloads, while local operations interpret
 * only the fields they need and retain unknown set members and record fields.
 * Java convenience types do not impose a schema on every received value.</p>
 *
 * <p>The other examples each isolate a different application choice:</p>
 * <ul>
 *   <li>{@link convex.lattice.app.ApplicationPublicationTest}: a notebook batches
 *       unsigned edits and reconciles independent drafts at its signing boundary.</li>
 *   <li>{@link convex.lattice.app.OwnedScoresApplicationTest}: several authorised
 *       public keys act for one identity, with authority changes checked by existing views.</li>
 *   <li>{@link convex.lattice.app.TaskBoardApplicationTest}: transactions atomically
 *       change timestamped tasks with stable IDs before explicit publication;
 *       titles can change and completed tasks can reopen. The optional
 *       {@link convex.lattice.LatticeComponent} adapter handles standard index merging
 *       and path delivery; retries retain concurrent tasks without leaking draft edits.</li>
 *   <li>{@link convex.lattice.app.SharedRegionsTest}: separate staged regions share
 *       a host without publishing or overwriting one another's state.</li>
 *   <li>{@link convex.lattice.app.ShopExample}, tested by
 *       {@link convex.lattice.app.ShopApplicationTest}: an application in its
 *       {@code :app} region, making its parts on its own cursor when they are
 *       needed; its operations are transactions over them, and its merge keeps
 *       concurrent changes to a fork or under an exclusive transaction's claim,
 *       except those that together oversell.</li>
 * </ul>
 *
 * <p>Network delivery and propagation scenarios belong in {@code convex.node.app}
 * in convex-peer. Combinations requiring higher-level domain modules belong in
 * convex-integration.</p>
 */
package convex.lattice.app;
