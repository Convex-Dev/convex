package convex.db.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.db.lattice.RowLWW;
import convex.db.lattice.SQLDatabase;

class CreateTableRaceTest {
	@Test void concurrentCreateReportsDuplicate() throws Exception { race(false); }
	@Test void conditionalCreateLeavesTheWinningTableAlone() throws Exception { race(true); }

	private void race(boolean conditional) throws Exception {
		var waiting = new CountDownLatch(1);
		var resume = new CountDownLatch(1);
		var pause = new AtomicBoolean();
		var kp = AKeyPair.generate();
		var db = SQLDatabase.create("SHOP", kp, kp.getAccountKey(), RowLWW::merge, () -> {
			// Stop one creator after name resolution but before storage publication.
			if (pause.compareAndSet(true, false)) {
				waiting.countDown();
				try {
					assertTrue(resume.await(15, TimeUnit.SECONDS));
				} catch (InterruptedException e) {
					throw new AssertionError(e);
				}
			}
			return CVMLong.ONE;
		});
		try (var pool = Executors.newVirtualThreadPerTaskExecutor();
				var c1 = ConvexDriver.connect(db); var first = c1.createStatement();
				var c2 = ConvexDriver.connect(db); var second = c2.createStatement()) {
			pause.set(true);
			var delayed = pool.submit(() -> {
				try {
					first.execute("CREATE TABLE " + (conditional ? "IF NOT EXISTS " : "") + "items (other INTEGER)");
					return null;
				} catch (SQLException e) {
					return e;
				}
			});
			try {
				assertTrue(waiting.await(15, TimeUnit.SECONDS));
				second.execute("CREATE TABLE items (id INTEGER, label VARCHAR)");
				assertEquals(1, second.executeUpdate("INSERT INTO items VALUES (1, 'winner')"));
			} finally {
				resume.countDown();
			}
			var error = delayed.get(15, TimeUnit.SECONDS);
			assertEquals(Vectors.of(1, "winner"), db.tables().selectByKey("ITEMS", CVMLong.ONE));
			assertArrayEquals(new String[]{"ID", "LABEL"}, db.tables().getColumnNames("ITEMS"));
			if (conditional) {
				assertNull(error);
			} else {
				assertNotNull(error);
				assertTrue(error.getMessage().contains("already exists"), error.getMessage());
			}
		}
	}
}
