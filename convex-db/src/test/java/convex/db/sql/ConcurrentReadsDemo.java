package convex.db.sql;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Phaser;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.BTreeTable;
import convex.db.lattice.BTreeTableProvider;
import convex.db.lattice.DatabaseComponent;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;

/**
 * Run manually with the test classpath. Each worker owns a JDBC connection and
 * reuses prepared statements. Readers check atomic visibility of two-row updates.
 * See the convex-db README for the command and optional PostgreSQL comparison.
 */
public final class ConcurrentReadsDemo {
	private static final int ROWS = 50_000;
	private static final int BUCKETS = 100;
	private static final int PAGE_SIZE = 10;
	private static final long SECOND = 1_000_000_000L;

	private final int readers = setting("readers", 16, 1, 256);
	private final int writers = setting("writers", 2, 1, 64);
	private final int readsPerSecond = setting("readRate", 0, 0, 1_000_000);
	private final int writesPerSecond = setting("writeRate", 200, 1, 1_000_000);
	private final int seconds = setting("seconds", 5, 1, 3600);
	private final int warmup = setting("warmup", 5, 1, 3600);
	private final boolean postgres = Boolean.getBoolean("demo.postgres");
	private final boolean pgLogged = Boolean.getBoolean("demo.pgLogged");
	private final DatabaseComponent db;
	// All PostgreSQL workers need the same table, so a session-local temporary
	// table won't do. Only drop a table we successfully created ourselves.
	private final String table = postgres ? "items_" + UUID.randomUUID().toString().replace("-", "") : "items";

	private final String point = "SELECT bucket, amount, label FROM " + table + " WHERE id = ?";
	private final String page = "SELECT id, amount, label FROM " + table
			+ " WHERE bucket = ? AND id >= ? ORDER BY id LIMIT " + PAGE_SIZE;
	private final String update = "UPDATE " + table + " SET amount = amount + 1 WHERE id >= ? AND id < ?";

	private ConcurrentReadsDemo(DatabaseComponent db) {
		if (pgLogged && !postgres) throw new IllegalArgumentException("demo.pgLogged requires demo.postgres=true");
		this.db = db;
	}

	public static void main(String[] args) throws Exception {
		int interval = setting("checkpointMillis", 0, 0, 3_600_000);
		if (interval == 0) {
			new ConcurrentReadsDemo(DatabaseComponent.create()).run(null);
			return;
		}
		if (Boolean.getBoolean("demo.postgres")) throw new IllegalArgumentException("Checkpoints require Convex DB");

		AHashMap<AString, AVector<ACell>> empty = Maps.empty();
		File file;
		long expected;
		Hash root;
		try (var store = EtchStore.createTemp("concurrent-reads"); var host = LatticeHost.open(empty, store)) {
			file = store.getFile();
			var demo = new ConcurrentReadsDemo(new DatabaseComponent(host.cursor()));
			expected = demo.run(new Checkpoints(host, store, interval));
			root = host.checkpoint().getHash();
			if (!root.equals(store.getRootHash())) throw new AssertionError("Final checkpoint was not retained");
		}
		// No live connection or cursor from the original store is used for this read.
		try (var store = EtchStore.create(file); var host = LatticeHost.open(empty, store)) {
			var reopened = new DatabaseComponent(host.cursor());
			try (var c = ConvexDriver.connectView("SHOP", reopened); var s = c.createStatement()) {
				if (!root.equals(store.getRootHash()) || sum(s, "items") != expected) {
					throw new AssertionError("Reopened catalogue differs from final checkpoint");
				}
			}
			verifyIndexes((BTreeTable.View) reopened.getTableView("ITEMS"));
			System.out.printf("Reopened Etch and verified the root, sum (%,d) and both secondary indexes.%n", expected);
		}
	}

	private static void verifyIndexes(BTreeTable.View items) {
		var bucket = items.secondary("ITEMS_BUCKET");
		var amount = items.secondary("ITEMS_AMOUNT");
		if (items.getRowCount() != ROWS || bucket.count() != ROWS || amount.count() != ROWS) {
			throw new AssertionError("Unexpected row or index count after reopening");
		}
		// Each secondary key ends with the primary key, even for (bucket, id).
		items.primary().forEach((id, row) -> {
			if (bucket.getEntry(Vectors.of(row.get(1), id, id)) == null
					|| amount.getEntry(Vectors.of(row.get(2), id)) == null) {
				throw new AssertionError("Missing index entry for item " + id);
			}
		});
	}

	private static int setting(String name, int fallback, int min, int max) {
		int value = Integer.parseInt(System.getProperty("demo." + name, Integer.toString(fallback)));
		if (value < min || value > max) throw new IllegalArgumentException("demo." + name + " must be in " + min + ".." + max);
		return value;
	}

	private Connection connect(boolean reader) throws SQLException {
		if (!postgres) return reader ? ConvexDriver.connectView("SHOP", db) : ConvexDriver.connect("SHOP", db);
		String url = System.getenv("CONVEX_DEMO_PG_URL");
		if (url == null || !url.startsWith("jdbc:postgresql:")) {
			throw new IllegalArgumentException("Set CONVEX_DEMO_PG_URL to a scratch PostgreSQL JDBC URL");
		}
		var properties = new Properties();
		if (System.getenv("PGUSER") != null) properties.setProperty("user", System.getenv("PGUSER"));
		if (System.getenv("PGPASSWORD") != null) properties.setProperty("password", System.getenv("PGPASSWORD"));
		if (reader) properties.setProperty("readOnly", "true");
		return DriverManager.getConnection(url, properties);
	}

	private long run(Checkpoints checkpoints) throws Exception {
		System.out.printf("%s, %,d rows, %d readers, %d writers, %d s warmup, 4 x %d s measured%n",
				postgres ? "PostgreSQL" : "Convex DB", ROWS, readers, writers, warmup, seconds);
		try (var setup = connect(false); var s = setup.createStatement()) {
			if (postgres) printPostgresSettings(s);
			s.execute("CREATE " + (postgres && !pgLogged ? "UNLOGGED " : "") + "TABLE " + table
					+ " (id INTEGER PRIMARY KEY, bucket INTEGER, amount INTEGER, label VARCHAR(32))");
			try {
				populate(s);
				long initial = sum(s, table);
				var totals = checkpoints == null ? exercise() : checkpoints.measure(this);
				long committed = totals.warmupWrites + totals.mixed.writes.count;
				long expected = initial + 2 * committed;
				if (sum(s, table) != expected) throw new AssertionError("Lost or duplicated updates");
				if (totals.mixed.writes.count == 0 || totals.mixed.pages.count == 0 || totals.baseline.pages.count == 0) {
					throw new IllegalStateException("No writes or pages measured. Increase the duration or rate.");
				}
				System.out.println("                         ops/s      p50      p95      p99    p99.9      max  (microseconds)");
				totals.baseline.print("Read-only", seconds * 2);
				totals.mixed.print("Mixed", seconds * 2);
				System.out.printf("%,d pair checks in mixed pages, %,d saw updates. Verified %,d writes including warmup.%n",
						totals.mixed.pages.count * (PAGE_SIZE / 2), totals.mixed.changed, committed);
				return expected;
			} finally {
				if (postgres) s.execute("DROP TABLE " + table);
			}
		}
	}

	private void printPostgresSettings(Statement s) throws SQLException {
		try (var settings = s.executeQuery("SELECT current_setting('server_version'), current_setting('fsync'), "
				+ "current_setting('synchronous_commit'), current_setting('wal_writer_delay')")) {
			settings.next();
			System.out.printf("PostgreSQL %s, %s table, fsync=%s, synchronous_commit=%s, wal_writer_delay=%s%n",
					settings.getString(1), pgLogged ? "logged" : "unlogged", settings.getString(2),
					settings.getString(3), settings.getString(4));
		}
	}

	// Adjacent IDs share a bucket and an amount. An indexed page starting at
	// an even ID contains five complete pairs, each 2 * BUCKETS IDs apart.
	private void populate(Statement s) throws SQLException {
		if (postgres) {
			s.executeUpdate("INSERT INTO " + table + " SELECT i, (i/2)%" + BUCKETS
					+ ", (i/2)%1000, 'item'||i FROM generate_series(0," + (ROWS - 1) + ") i");
		} else {
			db.edit("ITEMS", BTreeTableProvider.INSTANCE, items -> {
				for (int id = 0; id < ROWS; id++) {
					items.insert(Vectors.of(id, id / 2 % BUCKETS, id / 2 % 1000, "item" + id));
				}
			});
		}
		s.execute("CREATE INDEX " + table + "_bucket ON " + table + " (bucket, id)");
		s.execute("CREATE INDEX " + table + "_amount ON " + table + " (amount)");
		if (postgres) s.execute("ANALYZE " + table);
	}

	private static long sum(Statement s, String table) throws SQLException {
		try (var rows = s.executeQuery("SELECT SUM(amount) FROM " + table)) {
			if (!rows.next()) throw new AssertionError("Missing sum");
			return rows.getLong(1);
		}
	}

	// Only this worker publishes to the store. JDBC commits update the host's
	// working root immediately and never wait for the next durability barrier.
	private static final class Checkpoints {
		final LatticeHost<?> host;
		final EtchStore store;
		final int interval;
		int ticks, changed;
		long totalNanos, maxNanos;

		Checkpoints(LatticeHost<?> host, EtchStore store, int interval) {
			this.host = host;
			this.store = store;
			this.interval = interval;
		}

		Totals measure(ConcurrentReadsDemo demo) throws Exception {
			host.checkpoint(); // Exclude initial load from the periodic checkpoint costs.
			long initialBytes = store.getEtch().getDataLength();
			ScheduledFuture<?> task;
			Totals totals;
			try (var timer = Executors.newSingleThreadScheduledExecutor()) {
				task = timer.scheduleAtFixedRate(this::save, interval, interval, TimeUnit.MILLISECONDS);
				totals = demo.exercise();
			}
			// Closing the scheduler cancels the series unless a checkpoint failed.
			if (!task.isCancelled()) task.get();
			System.out.printf(Locale.ROOT, "Etch every %d ms: %d checkpoints, %d with changes, mean %.2f ms, max %.2f ms%n",
					interval, ticks, changed, totalNanos / 1e6 / Math.max(1, changed), maxNanos / 1e6);
			System.out.printf("Etch data: %,d bytes initially, %,d bytes added by periodic checkpoints.%n",
					initialBytes, store.getEtch().getDataLength() - initialBytes);
			return totals;
		}

		void save() {
			try {
				var previous = store.getRootHash();
				long start = System.nanoTime();
				var root = host.checkpoint();
				long nanos = System.nanoTime() - start;
				ticks++;
				if (!root.getHash().equals(previous)) {
					changed++;
					totalNanos += nanos;
					maxNanos = Math.max(maxNanos, nanos);
				}
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
	}

	// Four out of five requests target the first tenth of the data. Leave
	// enough room for the last pair of a page within the chosen region.
	private static int firstId(SplittableRandom random, boolean list) {
		int groups = (random.nextInt(5) == 0 ? ROWS : ROWS / 10) / (2 * BUCKETS);
		int group = random.nextInt(list ? groups - PAGE_SIZE / 2 + 1 : groups);
		return 2 * (group * BUCKETS + random.nextInt(BUCKETS));
	}

	private static void read(PreparedStatement detail, PreparedStatement list, SplittableRandom random,
			Sample sample) throws SQLException {
		boolean page = random.nextInt(5) == 0;
		int first = firstId(random, page);
		int bucket = first / 2 % BUCKETS;
		if (!page) {
			int id = first + random.nextInt(2);
			long start = System.nanoTime();
			detail.setInt(1, id);
			try (var row = detail.executeQuery()) {
				if (!row.next() || row.getInt(1) != bucket || row.getInt(2) < id / 2 % 1000
						|| row.getString(3) == null || row.next()) throw new AssertionError("Bad detail for " + id);
			}
			sample.details.record(System.nanoTime() - start);
			return;
		}

		long start = System.nanoTime();
		list.setInt(1, bucket);
		list.setInt(2, first);
		try (var rows = list.executeQuery()) {
			int previous = -1;
			for (int i = 0; i < PAGE_SIZE; i++) {
				int id = first + (i / 2) * 2 * BUCKETS + i % 2;
				if (!rows.next() || rows.getInt(1) != id || rows.getString(3) == null) {
					throw new AssertionError("Expected page row " + id);
				}
				int amount = rows.getInt(2);
				if (i % 2 == 0) previous = amount;
				else {
					if (amount != previous) throw new AssertionError("Partial update at IDs " + (id - 1) + " and " + id);
					if (amount > id / 2 % 1000) sample.changed++;
				}
			}
			if (rows.next()) throw new AssertionError("Page exceeded LIMIT");
		}
		sample.pages.record(System.nanoTime() - start);
	}

	private static void write(PreparedStatement change, SplittableRandom random, Sample sample) throws SQLException {
		int id = firstId(random, false);
		long start = System.nanoTime();
		change.setInt(1, id);
		change.setInt(2, id + 2);
		if (change.executeUpdate() != 2) throw new AssertionError("Expected two rows at " + id);
		sample.writes.record(System.nanoTime() - start);
	}

	// Synchronise only at phase boundaries. A slow connection or a failed
	// worker must not leave other workers measuring a different workload.
	private static final class StartLine extends Phaser {
		long start;

		StartLine(int parties) { super(parties); }

		@Override protected boolean onAdvance(int phase, int parties) {
			start = System.nanoTime();
			return false;
		}
	}

	private Totals exercise() throws Exception {
		var line = new StartLine(readers + writers);
		var totals = new Totals();
		try (var pool = Executors.newFixedThreadPool(readers + writers)) {
			var completed = new ExecutorCompletionService<Totals>(pool);
			try {
				for (int i = 0; i < readers + writers; i++) {
					int worker = i;
					completed.submit(() -> runWorker(worker, line));
				}
				for (int i = 0; i < readers + writers; i++) totals.merge(completed.take().get());
			} finally {
				line.forceTermination();
				pool.shutdownNow();
			}
		}
		return totals;
	}

	private Totals runWorker(int worker, StartLine line) throws Exception {
		var totals = new Totals();
		boolean reader = worker < readers;
		try (var c = connect(reader);
				var detail = reader ? c.prepareStatement(point) : null;
				var list = reader ? c.prepareStatement(page) : null;
				var change = reader ? null : c.prepareStatement(update)) {
			if (!c.getAutoCommit()) throw new IllegalStateException("Each statement must commit independently");
			// Warm up both paths, then put read-only phases on either side of the mixed phases.
			for (int phase = 0; phase < 5; phase++) {
				boolean baseline = phase == 1 || phase == 4;
				var sample = phase == 0 ? new Sample() : baseline ? totals.baseline : totals.mixed;
				var random = new SplittableRandom(741001L + worker + 1000L * phase);
				var jitter = new SplittableRandom(271828L + worker + 1000L * phase);
				if (line.arriveAndAwaitAdvance() < 0) throw new InterruptedException();
				if (!reader && baseline) continue;
				long start = line.start;
				int duration = phase == 0 ? warmup : seconds;
				long end = start + duration * SECOND;
				int rate = reader ? readsPerSecond : writesPerSecond;
				for (long request = 0; !line.isTerminated(); request++) {
					if (rate > 0) {
						if (request >= (long) rate * duration) break;
						double offset = reader ? jitter.nextDouble() : (worker - readers) / (double) writers;
						long due = start + (long) ((request + offset) * SECOND / rate);
						for (long left; (left = due - System.nanoTime()) > 0;) {
							LockSupport.parkNanos(left);
							if (Thread.interrupted()) throw new InterruptedException();
						}
					}
					if (System.nanoTime() - end >= 0) break;
					if (reader) read(detail, list, random, sample);
					else write(change, random, sample);
				}
				if (phase == 0) totals.warmupWrites = sample.writes.count;
			}
		}
		return totals;
	}

	private static final class Totals {
		final Sample baseline = new Sample();
		final Sample mixed = new Sample();
		long warmupWrites;

		void merge(Totals other) {
			baseline.merge(other.baseline);
			mixed.merge(other.mixed);
			warmupWrites += other.warmupWrites;
		}
	}

	private static final class Sample {
		final Latency details = new Latency();
		final Latency pages = new Latency();
		final Latency writes = new Latency();
		long changed;

		void merge(Sample other) {
			details.merge(other.details);
			pages.merge(other.pages);
			writes.merge(other.writes);
			changed += other.changed;
		}

		void print(String phase, int duration) {
			var reads = new Latency();
			reads.merge(details);
			reads.merge(pages);
			reads.print(phase + " reads", duration);
			details.print("  Details", duration);
			pages.print("  Pages", duration);
			if (writes.count > 0) writes.print(phase + " writes", duration);
		}
	}

	// Keep bounded, worker-local histograms. Combine counts before computing percentiles.
	private static final class Latency {
		final long[] micros = new long[10_001];
		long count, max;

		void record(long nanos) {
			count++;
			max = Math.max(max, nanos);
			micros[(int) Math.min(micros.length - 1, (nanos + 999) / 1000)]++;
		}

		void merge(Latency other) {
			count += other.count;
			max = Math.max(max, other.max);
			for (int i = 0; i < micros.length; i++) micros[i] += other.micros[i];
		}

		String percentile(double fraction) {
			long rank = (long) Math.ceil(count * fraction);
			for (int i = 0; i < micros.length - 1; i++) {
				rank -= micros[i];
				if (rank <= 0) return Integer.toString(i);
			}
			return ">=10000";
		}

		void print(String name, int duration) {
			if (count == 0) return;
			System.out.printf(Locale.ROOT, "%-18s %,10.0f %8s %8s %8s %8s %8d%n", name,
					count / (double) duration, percentile(.5), percentile(.95), percentile(.99), percentile(.999), (max + 999) / 1000);
		}
	}
}
