package convex.p2p;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.prim.CVMLong;
import convex.core.message.AConnection;
import convex.lattice.ValueComponent;
import convex.lattice.cursor.Root;

/**
 * The nodes that have asked to connect to this node and been refused, because it serves
 * only the nodes it allows: {@link P2PNode#requests()}. Each has proved its key, so a
 * key someone merely claims is never listed.
 *
 * <pre>
 * {&lt;node key&gt; {:first-tried t, :last-tried t, :address "192.0.2.7"}}
 * </pre>
 *
 * <p>Requests are kept in memory only and are bounded, since anyone who can reach this
 * node can make them. At most {@link #MAX_REQUESTS} are kept, a new one replacing the
 * one last tried longest ago. One IP address has at most one, the latest, so a single
 * host making keys cannot push out the others.</p>
 */
public final class ConnectionRequests {

	/** Most requests kept at once. */
	public static final int MAX_REQUESTS=32;

	/** When this node first refused the node, since the request was last removed. */
	public static final Keyword FIRST_TRIED=Keyword.intern("first-tried");
	/** When this node last refused the node. */
	public static final Keyword LAST_TRIED=Keyword.intern("last-tried");
	/** The IP address the node last connected from; absent if the transport has none. */
	public static final Keyword ADDRESS=Keyword.intern("address");

	private final Supplier<CVMLong> clock;
	private final Root<AHashMap<AccountKey,AHashMap<Keyword,ACell>>> requests=Root.create(Maps.empty());
	/** Refused connections still open, so a node whose standing changes can be made to connect again. */
	private final Set<AConnection> refused=ConcurrentHashMap.newKeySet();

	ConnectionRequests(Supplier<CVMLong> clock) {
		this.clock=clock;
	}

	/** A read-only live view of the requests. */
	ValueComponent<AHashMap<AccountKey,AHashMap<Keyword,ACell>>> view() {
		return new ValueComponent<>(requests.readOnly());
	}

	/** Records a node refused over a connection on which it proved its key. */
	void record(AConnection connection,AccountKey node) {
		refused.removeIf(AConnection::isClosed);
		refused.add(connection);
		CVMLong now=clock.get();
		AString address=Blocklist.ip(connection.getRemoteAddress());
		requests.update(all -> {
			AHashMap<Keyword,ACell> known=all.get(node);
			AHashMap<AccountKey,AHashMap<Keyword,ACell>> kept=(address==null)?all
				:without(all,(key,request) -> address.equals(request.get(ADDRESS)));
			if (!kept.containsKey(node) && kept.count()>=MAX_REQUESTS) kept=kept.dissoc(oldest(kept));
			AHashMap<Keyword,ACell> request=Maps.of(
				FIRST_TRIED,(known==null)?now:known.get(FIRST_TRIED),LAST_TRIED,now);
			return kept.assoc(node,(address==null)?request:request.assoc(ADDRESS,address));
		});
	}

	/**
	 * Removes a node's request, closing any connection it was refused on. The node
	 * connects again and is judged afresh.
	 */
	void remove(AccountKey node) {
		removeIf((key,address) -> node.equals(key));
	}

	/** Removes every request, as {@link #remove} does. */
	void clear() {
		removeIf((key,address) -> true);
	}

	/** Removes the requests of nodes by key and IP address, which is null if unknown, as {@link #remove} does. */
	void removeIf(BiPredicate<AccountKey,AString> test) {
		requests.update(all -> without(all,(key,request) -> test.test(key,(AString)request.get(ADDRESS))));
		for (AConnection connection:refused) {
			if (!test.test(connection.getTrustedKey(),Blocklist.ip(connection.getRemoteAddress()))) continue;
			refused.remove(connection);
			connection.close();
		}
	}

	private static AHashMap<AccountKey,AHashMap<Keyword,ACell>> without(
			AHashMap<AccountKey,AHashMap<Keyword,ACell>> all,BiPredicate<AccountKey,AHashMap<Keyword,ACell>> test) {
		AHashMap<AccountKey,AHashMap<Keyword,ACell>> kept=all;
		for (Map.Entry<AccountKey,AHashMap<Keyword,ACell>> entry:all.entrySet()) {
			if (test.test(entry.getKey(),entry.getValue())) kept=kept.dissoc(entry.getKey());
		}
		return kept;
	}

	private static AccountKey oldest(AHashMap<AccountKey,AHashMap<Keyword,ACell>> all) {
		AccountKey oldest=null;
		long time=Long.MAX_VALUE;
		for (Map.Entry<AccountKey,AHashMap<Keyword,ACell>> entry:all.entrySet()) {
			long tried=((CVMLong)entry.getValue().get(LAST_TRIED)).longValue();
			if (oldest==null || tried<time) {
				oldest=entry.getKey();
				time=tried;
			}
		}
		return oldest;
	}
}
