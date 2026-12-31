package convex.db.psql;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import convex.db.psql.PgQueryControl.Stop;
import io.netty.channel.embedded.EmbeddedChannel;

/** The pool that limits how many queries run at once, and the control that stops one. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PgQueryPoolTest {

	/** What the tasks did, in order. */
	private final BlockingQueue<String> events = new LinkedBlockingQueue<>();

	private Runnable task(String name, CountDownLatch until) {
		return () -> {
			events.add(name);
			awaitLatch(until);
		};
	}

	private static void awaitLatch(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			throw new AssertionError(e);
		}
	}

	@Test void tasksWaitTheirTurnForAPlace() throws Exception {
		var pool = new PgQueryPool(2);
		CountDownLatch first = new CountDownLatch(1), second = new CountDownLatch(1), rest = new CountDownLatch(0);
		pool.execute(task("a", first));
		assertEquals("a", events.take());
		pool.execute(task("b", second));
		assertEquals("b", events.take());
		pool.execute(task("c", rest));
		pool.execute(task("d", rest));
		assertNull(events.poll(), "both places are taken");
		first.countDown();
		assertEquals(List.of("c", "d"), List.of(events.take(), events.take()));
		second.countDown();
		pool.close();
	}

	@Test void aPausedTaskLetsOthersRunAndThenWaitsItsTurn() throws Exception {
		var pool = new PgQueryPool(1);
		CountDownLatch slow = new CountDownLatch(1), busy = new CountDownLatch(1), done = new CountDownLatch(1);
		pool.execute(() -> {
			events.add("paused");
			pool.pause(() -> {
				awaitLatch(slow);
				events.add("ready");
			});
			events.add("resumed");
			done.countDown();
		});
		assertEquals("paused", events.take());
		pool.execute(task("other", busy));
		assertEquals("other", events.take());
		slow.countDown();
		assertEquals("ready", events.take());
		assertNull(events.poll(), "the other task has the only place");
		busy.countDown();
		assertEquals("resumed", events.take());
		awaitLatch(done);
		pool.execute(task("last", done));
		assertEquals("last", events.take(), "the place was given back once");
		pool.close();
	}

	@Test void aFailureFreesItsPlace() throws Exception {
		var pool = new PgQueryPool(1);
		pool.execute(() -> { throw new StackOverflowError("test"); });
		pool.execute(() -> pool.pause(() -> { throw new IllegalStateException("test"); }));
		pool.execute(task("next", new CountDownLatch(0)));
		assertEquals("next", events.take());
		pool.close();
	}

	@Test void neverMoreThanTheLimitRun() throws Exception {
		var pool = new PgQueryPool(3);
		int tasks = 300;
		var running = new AtomicInteger();
		var done = new CountDownLatch(tasks);
		for (int i = 0; i < tasks; i++) {
			boolean pauses = i % 3 == 0;
			pool.execute(() -> {
				if (running.incrementAndGet() > 3) events.add("too many");
				running.decrementAndGet();
				if (pauses) pool.pause(Thread::yield);
				if (running.incrementAndGet() > 3) events.add("too many after a pause");
				running.decrementAndGet();
				done.countDown();
			});
		}
		awaitLatch(done);
		assertTrue(events.isEmpty(), events::toString);
		pool.close();
	}

	private static void assertStopped(PgQueryControl control, String message) {
		var stopped = assertThrows(SQLException.class, control::check);
		assertEquals("57014", stopped.getSQLState());
		assertTrue(stopped.getMessage().contains(message), stopped::getMessage);
		assertTrue(control.flag().get());
	}

	@Test void aCancelStopsOnlyWorkInProgress() throws Exception {
		var control = new PgQueryControl(null);
		var timers = new EmbeddedChannel().eventLoop();
		control.stop(Stop.CANCELLED);
		control.check(); // nothing to stop

		control.busy();
		control.stop(Stop.CANCELLED);
		assertThrows(SQLException.class, () -> control.begin(0, timers), "a query still waiting for a thread is cancelled too");
		control.end();
		assertStopped(control, "user request"); // the rest of its messages stop
		control.ready();
		control.begin(0, timers);
		control.end();

		control.stop(Stop.CANCELLED);
		control.idle();
		control.busy();
		control.begin(0, timers);
		assertFalse(control.flag().get(), "a later query is unaffected");
	}

	@Test void eachStatementHasItsOwnTime() throws Exception {
		var control = new PgQueryControl(null);
		var channel = new EmbeddedChannel();
		channel.freezeTime();
		control.busy();
		control.begin(60_000, channel.eventLoop());
		channel.advanceTimeBy(59, TimeUnit.SECONDS);
		channel.runScheduledPendingTasks();
		control.check();
		control.end();
		control.begin(60_000, channel.eventLoop());
		channel.advanceTimeBy(59, TimeUnit.SECONDS);
		channel.runScheduledPendingTasks();
		control.check();
		channel.advanceTimeBy(2, TimeUnit.SECONDS);
		channel.runScheduledPendingTasks();
		assertStopped(control, "statement timeout");
	}

	@Test void timeoutsReadAndShowPostgresUnits() throws Exception {
		var timeout = new PgStatementTimeout(null, 60_000);
		assertEquals("1min", timeout.show());
		for (String[] test : new String[][] {{"SET statement_timeout = 250", "250ms"}, {"SET SESSION statement_timeout TO '5000'", "5s"},
				{"set STATEMENT_TIMEOUT to '1.5 s';", "1500ms"}, {"SET statement_timeout = '48h'", "2d"},
				{"SET statement_timeout = 0", "0"}, {"RESET statement_timeout", "1min"},
				{"SET statement_timeout = 7", "7ms"}, {"SET statement_timeout TO DEFAULT", "1min"}}) {
			timeout.set(timeout.parse(test[0]), false);
			assertEquals(test[1], timeout.show(), test[0]);
		}
		assertNull(timeout.parse("SET lock_timeout = 5"));
		for (String value : List.of("-1", "'soon'", "'5 weeks'", "2147483648", "'25d'", "abc")) {
			var e = assertThrows(SQLException.class, () -> timeout.parse("SET statement_timeout = " + value), value);
			assertEquals("22023", e.getSQLState(), value);
		}
		assertEquals("42601", assertThrows(SQLException.class, () -> timeout.parse("SET statement_timeout 5")).getSQLState());
		assertEquals(5000, new PgStatementTimeout("5s", 60_000).current());
	}

	@Test void aTransactionEndsLocalAndRolledBackSettings() throws Exception {
		var timeout = new PgStatementTimeout(null, 0);
		timeout.set(timeout.parse("SET LOCAL statement_timeout = 5"), false);
		assertEquals("0", timeout.show(), "SET LOCAL does nothing outside a transaction");
		timeout.begin();
		timeout.set(timeout.parse("SET statement_timeout = 6"), true);
		timeout.set(timeout.parse("SET LOCAL statement_timeout = 5"), true);
		assertEquals("5ms", timeout.show());
		timeout.end(true);
		assertEquals("6ms", timeout.show());
		timeout.begin();
		timeout.set(timeout.parse("SET statement_timeout = 7"), true);
		timeout.end(false);
		assertEquals("6ms", timeout.show());
	}
}
