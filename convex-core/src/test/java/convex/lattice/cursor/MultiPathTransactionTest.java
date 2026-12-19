package convex.lattice.cursor;

import static convex.lattice.cursor.Transactions.at;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.lattice.PathWriteException;

/** Both forms of multi-path transaction publish through the common ancestor. */
class MultiPathTransactionTest {
	private static final Keyword JOBS=Keyword.intern("jobs");
	private static final Keyword USERS=Keyword.intern("users");
	private static final Keyword ALICE=Keyword.intern("alice");
	private static final Keyword QUOTA=Keyword.intern("quota");
	private static final Keyword OTHER=Keyword.intern("other");
	private static final AVector<ACell> JOB=Vectors.of(JOBS);
	private static final AVector<ACell> USER=Vectors.of(USERS,ALICE);
	private static final AVector<ACell> LIMIT=Vectors.of(QUOTA);

	private static AHashMap<Keyword,ACell> initial() {
		return Maps.of(JOBS,CVMLong.ZERO,USERS,Maps.of(ALICE,CVMLong.ZERO,OTHER,CVMLong.ONE),QUOTA,CVMLong.ONE);
	}

	/** A competing edit just before the first CAS, with no timing dependencies. */
	private static final class Contested extends Root<AHashMap<Keyword,ACell>> {
		private final AHashMap<Keyword,ACell> rival;
		int attempts,installs,claims;
		boolean claimed;

		Contested(AHashMap<Keyword,ACell> rival) {
			super(initial());
			this.rival=rival;
		}

		@Override protected boolean install(AHashMap<Keyword,ACell> held,AHashMap<Keyword,ACell> value) {
			if (++attempts==1) super.set(rival);
			if (!super.install(held,value)) return false;
			installs++;
			return true;
		}

		@Override protected Claim claim() {
			var claim=super.claim();
			claims++;
			claimed=true;
			return () -> {
				claimed=false;
				claim.close();
			};
		}
	}

	@Test void wholeVectorsAreKeysAndAbsentPathsDifferFromNil() {
		var root=Root.create(initial().assoc(QUOTA,null));
		var missing=Vectors.of(USERS,JOBS);
		AVector<?>[] routes={JOB,USER,LIMIT,missing};
		AForkableCursor<AHashMap<AVector<ACell>,ACell>> view=root.paths(routes);
		routes[0]=LIMIT;
		assertEquals(3,view.get().count());
		assertSame(CVMLong.ZERO,view.get(JOB));
		assertNull(view.get(LIMIT));
		assertFalse(view.path(missing).exists());
		assertThrows(MissingValueException.class,() -> view.get(missing));
		var before=root.get();
		view.set(view.get());
		assertSame(before,root.get());
		view.path(USER).set(CVMLong.TWO);
		assertSame(CVMLong.TWO,root.get(USERS,ALICE));
		assertSame(CVMLong.ONE,root.get(USERS,OTHER));
	}

	@Test void invalidSelectionsAndInvalidWritesCannotPartiallyInstall() {
		var root=Root.create(initial());
		assertThrows(IllegalArgumentException.class,root::paths);
		assertThrows(IllegalArgumentException.class,() -> root.paths(Vectors.empty()));
		assertThrows(IllegalArgumentException.class,() -> root.paths(USER,USER));
		assertThrows(IllegalArgumentException.class,() -> root.paths(USER,Vectors.of(USERS)));
		assertThrows(IllegalArgumentException.class,() -> root.paths(Vectors.of(USERS),USER));
		var missing=Vectors.of(USERS,JOBS);
		var view=root.paths(JOB,USER,missing);
		var before=root.get();
		var changed=view.get().assoc(JOB,CVMLong.TWO);
		assertThrows(IllegalArgumentException.class,() -> view.set(changed.dissoc(USER)));
		assertThrows(IllegalArgumentException.class,() -> view.set(changed.assoc(LIMIT,CVMLong.ONE)));
		assertThrows(PathWriteException.class,() -> view.set(changed.assoc(missing,CVMLong.ONE)));
		assertThrows(ReadOnlyCursorException.class,() -> root.readOnly().paths(JOB).path(JOB).set(CVMLong.ONE));
		assertSame(before,root.get());
	}

	@Test void identicalKeyBytesCanSelectTwoMapEntriesButOnlyOneIndexSlot() {
		var alias=Strings.create("jobs");
		var other=Vectors.of(alias);
		Root<ACell> root=Root.create(Maps.of(JOBS,CVMLong.ZERO,alias,CVMLong.TWO));
		var view=root.paths(JOB,other);
		assertEquals(2,view.get().count());
		root.set(Index.of(JOBS,CVMLong.ZERO));
		var before=root.get();
		assertThrows(IllegalArgumentException.class,view::get);
		assertThrows(IllegalArgumentException.class,() -> Transactions.executeAll(root,
			at(JOB,a -> fail()),at(other,b -> fail())));
		assertSame(before,root.get());
	}


	@Test void aVectorSlotCanBeUpdatedButASetMembershipCannotDisappearFromTheView() {
		var first=Vectors.of(JOBS,0);
		var member=Vectors.of(USERS,ALICE);
		Root<ACell> root=Root.create(Maps.of(JOBS,Vectors.of(0,1),USERS,Sets.of(ALICE)));
		var view=root.paths(first,member);
		var before=root.get();
		assertThrows(IllegalArgumentException.class,() -> Transactions.execute(view,draft -> {
			draft.path(first).set(CVMLong.TWO);
			draft.path(member).set(CVMBool.FALSE);
		}));
		assertSame(before,root.get());
		view.path(first).set(CVMLong.TWO);
		assertEquals(Vectors.of(2,1),root.get(JOBS));
	}

	@Test void siblingRaceRetriesOnlyTheAncestorCas() {
		var rival=initial().assoc(USERS,Maps.of(ALICE,CVMLong.ZERO,OTHER,CVMLong.TWO));
		var root=new Contested(rival);
		var calls=new AtomicInteger();
		var result=Transactions.transact(root.paths(JOB,USER),draft -> {
			calls.incrementAndGet();
			draft.path(JOB).set(CVMLong.ONE);
			draft.path(USER).set(draft.get(JOB));
			return draft.get(USER);
		});
		assertSame(CVMLong.ONE,result);
		assertSame(CVMLong.ONE,root.get(JOBS));
		assertSame(CVMLong.ONE,root.get(USERS,ALICE));
		assertSame(CVMLong.TWO,root.get(USERS,OTHER));
		assertEquals(1,calls.get());
		assertEquals(2,root.attempts);
		assertEquals(1,root.installs);
		assertEquals(0,root.claims);
	}

	@Test void aReadOnlyDependencyCanChangeTheDecisionOnRetry() {
		var root=new Contested(initial().assoc(QUOTA,CVMLong.ZERO));
		var calls=new AtomicInteger();
		boolean accepted=Transactions.transact(root.paths(JOB,USER,LIMIT),draft -> {
			assertEquals(calls.getAndIncrement()>0,root.claimed);
			if (draft.get(LIMIT)==CVMLong.ZERO) return false;
			draft.path(JOB).set(CVMLong.ONE);
			draft.path(USER).set(CVMLong.ONE);
			return true;
		});
		assertFalse(accepted);
		assertEquals(2,calls.get());
		assertEquals(0,root.installs);
		assertEquals(1,root.claims);
		assertFalse(root.claimed);
		assertSame(root.rival,root.get());
	}

	@Test void independentEditsRetryOnlyTheChangedInputUnderOneClaim() {
		var root=new Contested(initial().assoc(JOBS,CVMLong.ONE));
		var jobs=new AtomicInteger();
		var users=new AtomicInteger();
		Transactions.executeAll(root,
			at(JOB,(AForkableCursor<CVMLong> job) -> {
				assertEquals(jobs.getAndIncrement()>0,root.claimed);
				job.set(CVMLong.create(job.get().longValue()+1));
			}),
			at(USER,user -> {
				users.incrementAndGet();
				user.set(CVMLong.TWO);
			}));
		assertEquals(2,jobs.get());
		assertEquals(1,users.get());
		assertEquals(1,root.claims);
		assertEquals(1,root.installs);
		assertFalse(root.claimed);
		assertSame(CVMLong.TWO,root.get(JOBS));
		assertSame(CVMLong.TWO,root.get(USERS,ALICE));
	}

	@Test void failureOnRetryDiscardsEvenTheReusedEdit() {
		var root=new Contested(initial().assoc(QUOTA,CVMLong.ZERO));
		var problem=new IllegalArgumentException();
		assertSame(problem,assertThrows(IllegalArgumentException.class,() -> Transactions.executeAll(root,
			at(JOB,job -> job.set(CVMLong.ONE)),
			at(LIMIT,limit -> {
				if (limit.get()==CVMLong.ZERO) throw problem;
			}))));
		assertSame(root.rival,root.get());
		assertFalse(root.claimed);
		assertEquals(0,root.installs);
	}

	@Test void missingIndependentInputPreventsAllCallbacks() {
		var root=Root.create(initial().dissoc(QUOTA));
		assertThrows(MissingValueException.class,() -> Transactions.executeAll(root,
			at(JOB,job -> fail()),at(LIMIT,limit -> fail())));
	}

	@Test void oneSignatureCoversBothEditsAndForkPublicationIsSeparate() {
		var key=AKeyPair.createSeeded(831);
		var root=Root.create(key.signData(initial()));
		var signatures=new AtomicInteger();
		var signed=SignedCursor.create(root,value -> {
			signatures.incrementAndGet();
			return key.signData(value);
		});
		Transactions.executeAll(signed,at(JOB,a -> a.set(CVMLong.ONE)),at(USER,b -> b.set(CVMLong.TWO)));
		assertEquals(1,signatures.get());
		assertSame(CVMLong.ONE,signed.get(JOBS));
		assertSame(CVMLong.TWO,signed.get(USERS,ALICE));

		var staged=signed.fork();
		Transactions.executeAll(staged,at(JOB,a -> a.set(CVMLong.TWO)),at(USER,b -> b.set(CVMLong.ONE)));
		assertEquals(1,signatures.get());
		assertSame(CVMLong.ONE,signed.get(JOBS));
		staged.reconcile((b,o,t) -> o);
		assertEquals(2,signatures.get());
		assertSame(CVMLong.TWO,signed.get(JOBS));
		assertSame(CVMLong.ONE,signed.get(USERS,ALICE));
		assertTrue(root.get().checkSignature());
	}
}
