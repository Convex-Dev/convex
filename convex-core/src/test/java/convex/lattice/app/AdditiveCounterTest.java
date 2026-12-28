package convex.lattice.app;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.Constants;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Root;

/** A local counter whose only edits are unconditional additions to an existing integer. */
class AdditiveCounterTest {
	private static final class Counter extends ALatticeComponent<AInteger>
			implements TransactionalComponent<AInteger,Counter> {
		Counter(AForkableCursor<AInteger> cursor) { super(cursor); }
		@Override public Counter rebind(AForkableCursor<AInteger> cursor) { return new Counter(cursor); }

		void add(long amount) {
			cursor().updateAndGet(n -> checked(n.add(CVMLong.create(amount))));
		}

		@Override protected AInteger reconcile(AInteger base,AInteger own,AInteger other) {
			// The difference can be wider than either snapshot. Check only the final sum.
			BigInteger delta=own.big().subtract(base.big());
			return checked(AInteger.create(other.big().add(delta)));
		}

		private static AInteger checked(AInteger n) {
			if (n==null) throw new ArithmeticException("Counter exceeds the CVM integer range");
			return n;
		}
	}

	@Test void identicalDraftsEachContributeOnce() throws Exception {
		var live=new Counter(Root.create(CVMLong.create(10)));
		int writers=8;
		var ready=new CountDownLatch(writers);
		var runs=new AtomicInteger();
		try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
			var results=new ArrayList<Future<AInteger>>();
			for (int i=0;i<writers;i++) {
				results.add(pool.submit(() -> live.transact(draft -> {
					runs.incrementAndGet();
					draft.add(1);
					// All drafts must have read 10 before any of them commits.
					ready.countDown();
					try { assertTrue(ready.await(10,TimeUnit.SECONDS)); }
					catch (InterruptedException e) { throw new AssertionError(e); }
					return draft.value();
				})));
			}
			for (var result:results) assertSame(CVMLong.create(11),result.get(15,TimeUnit.SECONDS));
		}
		assertEquals(writers,runs.get());
		assertEquals(CVMLong.create(10+writers),live.value());
	}

	@Test void retryAppliesTheOriginalNetAdditionOnce() {
		var root=new Root<AInteger>(CVMLong.create(10)) {
			int attempts;
			@Override protected boolean install(AInteger held,AInteger next) {
				if (++attempts<=2) set(held.add(CVMLong.ONE));
				return super.install(held,next);
			}
		};
		var runs=new AtomicInteger();
		new Counter(root).execute(draft -> {
			runs.incrementAndGet();
			draft.add(7);
			draft.add(-4);
		});
		assertEquals(3,root.attempts);
		assertEquals(1,runs.get());
		assertEquals(CVMLong.create(15),root.get());
	}

	@Test void eitherForkCanPublishFirstAndSyncAgain() {
		for (long change:new long[]{7,-7}) {
			var root=Root.<AInteger>create(CVMLong.create(Long.MAX_VALUE));
			var first=new Counter(root.fork());
			var second=new Counter(root.fork());
			first.add(change);
			second.add(-change);
			assertEquals(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(change)),first.sync().big());
			var sum=second.sync();
			assertEquals(CVMLong.create(Long.MAX_VALUE),sum);
			assertSame(sum,first.sync());
			assertSame(sum,second.sync());
			assertSame(sum,root.get());
		}
	}

	@Test void overflowCannotPublishNil() {
		BigInteger limit=BigInteger.ONE.shiftLeft(8*Constants.MAX_BIG_INTEGER_LENGTH-1);
		var root=Root.create(AInteger.create(limit.subtract(BigInteger.TWO)));
		var fork=new Counter(root.fork());
		fork.add(1);
		new Counter(root).add(1);
		var max=root.get();
		assertEquals(limit.subtract(BigInteger.ONE),max.big());
		assertThrows(ArithmeticException.class,fork::sync);
		assertSame(max,root.get());
	}
}
