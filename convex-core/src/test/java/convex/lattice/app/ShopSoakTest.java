package convex.lattice.app;

import static convex.lattice.app.ShopExample.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AVector;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.lattice.MergeConflictException;
import convex.lattice.app.ShopExample.Shop;
import convex.lattice.app.ShopExample.ShopApp;
import convex.lattice.cursor.Transactions;

/**
 * Long random runs of every kind of lattice transaction on the {@link ShopExample}. No
 * operation creates or destroys stock except by recording an order for it, so in every value
 * anyone can read, stock and orders add up to the opening stock. Each writer also records what
 * succeeded, and the shop must end with exactly that.
 *
 * <p>Runs with {@code -Dconvex.soak=true}. Each writer's choices follow from the seed, which
 * {@code -Dconvex.soak.seed} replaces; how writers interleave does not. {@link #forksMatchAModel}
 * uses one thread, so a failure there repeats exactly.</p>
 */
@EnabledIfSystemProperty(named="convex.soak", matches="true")
class ShopSoakTest {
	private static final long SEED=Long.getLong("convex.soak.seed",20261227L);

	private static final int ITEMS=8;
	/** The first items open with plenty; the rest are scarce, so writers compete for the last one */
	private static final int PLENTIFUL=5;
	private static final long PLENTY=1_000_000;
	private static final long SCARCE=3;
	private static final long SUPPLY=PLENTIFUL*PLENTY+(ITEMS-PLENTIFUL)*SCARCE;

	private static final int WRITERS=16;
	private static final int OPERATIONS=Integer.getInteger("convex.soak.operations",300);
	private static final int ROUNDS=4;

	private static final AVector<ACell> STOCK_PATH=Vectors.of(Keywords.APP,SHOP,STOCK);
	private static final AVector<ACell> ORDERS_PATH=Vectors.of(Keywords.APP,SHOP,ORDERS);

	private static Keyword item(int i) { return Keyword.intern("item"+i); }

	/** What happened to a shop: the change to each item's stock, and the orders taken. */
	private static final class Ledger {
		final long[] stock=new long[ITEMS];
		final Map<Long,Integer> orders=new TreeMap<>();

		void order(long id,int item) {
			stock[item]--;
			assertNull(orders.put(id,item));
		}

		void move(int from,int to) {
			stock[from]--;
			stock[to]++;
		}

		void add(Ledger other) {
			for (int i=0;i<ITEMS;i++) stock[i]+=other.stock[i];
			other.orders.forEach((id,item) -> assertNull(orders.put(id,item)));
		}

		Ledger copy() {
			var copy=new Ledger();
			copy.add(this);
			return copy;
		}

		static Ledger opening() {
			var opening=new Ledger();
			for (int i=0;i<ITEMS;i++) opening.stock[i]=(i<PLENTIFUL)?PLENTY:SCARCE;
			return opening;
		}

		/** Checks the shop holds exactly this, reading every order. */
		void check(Shop shop,String where) {
			for (int i=0;i<ITEMS;i++) assertEquals(stock[i],shop.stock().count(item(i)),"stock of "+i+" "+where);
			var held=new TreeMap<Long,Integer>();
			AHashMap<CVMLong,Keyword> recorded=shop.orders().get();
			if (recorded!=null) for (var e:recorded.entrySet()) {
				held.put(e.getKey().longValue(),Integer.parseInt(e.getValue().getName().toString().substring(4)));
			}
			assertEquals(orders,held,"orders "+where);
		}
	}

	private static void open(Shop shop) {
		var opening=Ledger.opening();
		for (int i=0;i<ITEMS;i++) shop.list(item(i),opening.stock[i]);
	}

	/** Moves one of an item to another, all or nothing. */
	private static void move(Shop shop,int from,int to) {
		shop.execute(s -> {
			s.stock().take(item(from));
			s.stock().restock(item(to),1);
		});
	}

	@SuppressWarnings("unchecked")
	private static void checkTotal(Index<Keyword,ACell> shop,String where) {
		long total=0;
		for (var e:((Index<Keyword,CVMLong>)shop.get(STOCK)).entrySet()) {
			long count=e.getValue().longValue();
			assertTrue(count>=0,() -> "negative stock of "+e.getKey()+" "+where);
			total+=count;
		}
		var orders=(AHashMap<CVMLong,Keyword>)shop.get(ORDERS);
		assertEquals(SUPPLY,total+((orders==null)?0:orders.count()),"stock and orders "+where);
	}

	/** Thrown to abandon a transaction part way. */
	private static final class Abandoned extends RuntimeException {
		private static final long serialVersionUID=1L;
	}

	/** One thread's random operations, and the record of those that succeeded. */
	private static final class Writer {
		final LatticeHost<Index<Keyword,ACell>> host;
		final ShopApp app;
		final Random random;
		final AtomicLong ids;
		final Ledger done=new Ledger();
		int conflicts;
		int refused;
		int soldOut;

		Writer(LatticeHost<Index<Keyword,ACell>> host,ShopApp app,long seed,AtomicLong ids) {
			this.host=host;
			this.app=app;
			this.random=new Random(seed);
			this.ids=ids;
		}

		int anyItem() { return random.nextInt(ITEMS); }
		int otherItem(int item) { return (item+1+random.nextInt(ITEMS-1))%ITEMS; }

		/**
		 * Runs one operation. Some writers go through the root, which a claim on the shop alone does
		 * not stop, so a transaction can meet a change that together oversells. It then commits
		 * nothing, and so records nothing.
		 */
		void stepOrRefuse() {
			try {
				step();
			} catch (MergeConflictException e) {
				refused++;
			}
		}

		void step() {
			int choice=random.nextInt(100);
			int item=anyItem();
			long id=ids.incrementAndGet();
			if (choice<30) attempt(() -> app.shop().order(id,item(item)),id,item);
			else if (choice<50) moveOne(app.shop(),done);
			else if (choice<60) exclusiveBatch();
			else if (choice<68) abandon();
			else if (choice<83) fork(app.shop());
			else if (choice<89) attempt(() -> app.shop().executeAsync(s -> s.order(id,item(item))).join(),id,item);
			else if (choice<95) attempt(() -> orderByPath(id,item),id,item);
			else attempt(() -> app.execute(a -> a.shop().order(id,item(item))),id,item);
		}

		/** Runs one order, recording it unless the item was sold out. */
		void attempt(Runnable order,long id,int item) {
			try {
				order.run();
			} catch (CompletionException e) {
				if (e.getCause() instanceof MergeConflictException conflict) throw conflict;
				if (!(e.getCause() instanceof IllegalStateException)) throw e;
				checkSoldOut((IllegalStateException)e.getCause());
				return;
			} catch (IllegalStateException e) {
				checkSoldOut(e);
				return;
			}
			done.order(id,item);
		}

		void checkSoldOut(IllegalStateException e) {
			if (!String.valueOf(e.getMessage()).startsWith("Out of stock")) throw e;
			soldOut++;
		}

		void moveOne(Shop shop,Ledger ledger) {
			int from=anyItem();
			int to=otherItem(from);
			try {
				move(shop,from,to);
			} catch (IllegalStateException e) {
				checkSoldOut(e);
				return;
			}
			ledger.move(from,to);
		}

		/** Several operations under a claim, all or nothing. */
		void exclusiveBatch() {
			var batch=new Ledger();
			int orders=1+random.nextInt(4);
			app.shop().exclusive().execute(s -> {
				for (int i=0;i<orders;i++) {
					int item=random.nextInt(PLENTIFUL);
					long id=ids.incrementAndGet();
					s.order(id,item(item));
					batch.order(id,item);
				}
				moveOne(s,batch);
			});
			done.add(batch);
		}

		/** A transaction that fails after changing every part must change nothing. */
		void abandon() {
			int item=random.nextInt(PLENTIFUL);
			long id=ids.incrementAndGet();
			assertThrows(Abandoned.class,() -> app.shop().execute(s -> {
				s.order(id,item(item));
				move(s,item,otherItem(item));
				throw new Abandoned();
			}));
		}

		/** Edits a fork, sometimes through a fork of its own, and publishes one or more times. */
		void fork(Shop shop) {
			var fork=shop.fork();
			int batches=1+random.nextInt(3);
			for (int b=0;b<batches;b++) {
				var batch=edit(fork);
				if (random.nextInt(3)==0) {
					var inner=fork.fork();
					var more=edit(inner);
					inner.sync();
					batch.add(more);
				}
				try {
					fork.sync();
				} catch (MergeConflictException e) {
					// Oversold against someone else's orders: nothing was published, so discard the fork
					conflicts++;
					return;
				}
				done.add(batch);
			}
		}

		Ledger edit(Shop shop) {
			var batch=new Ledger();
			int edits=1+random.nextInt(6);
			for (int i=0;i<edits;i++) {
				if (random.nextInt(3)==0) moveOne(shop,batch);
				else {
					int item=anyItem();
					long id=ids.incrementAndGet();
					try {
						shop.order(id,item(item));
					} catch (IllegalStateException e) {
						checkSoldOut(e);
						continue;
					}
					batch.order(id,item);
				}
			}
			return batch;
		}

		/** The same order as a transaction on two selected paths of the root. */
		void orderByPath(long id,int item) {
			var selected=host.cursor().paths(STOCK_PATH,ORDERS_PATH);
			Transactions.execute(selected,draft -> {
				new ShopExample.Stock(draft.path(STOCK_PATH)).take(item(item));
				new ShopExample.Orders(draft.path(ORDERS_PATH)).record(id,item(item));
			});
		}
	}

	/**
	 * Many writers on one shop held by an Etch-backed host, while one thread checks every value it
	 * reads and another checkpoints. Each round ends with an edit that is not saved, and the store must
	 * reopen at the checkpoint before it.
	 */
	@Test void everyTransactionSurvivesConcurrentWritersAndReopening() throws Exception {
		var expected=Ledger.opening();
		var ids=new AtomicLong();
		int conflicts=0,refused=0,soldOut=0;
		long checked=0,saves=0;
		EtchStore store=EtchStore.createTemp("shop-soak");
		File file=store.getFile();
		for (int round=0;round<ROUNDS;round++) {
			String where="in round "+round+" with seed "+SEED;
			if (round>0) store=EtchStore.create(file);
			try (var held=store) {
				var host=LatticeHost.open(held);
				var app=host.addApplication(new ShopApp(host.cursor()));
				if (round==0) {
					open(app.shop());
					app.shop().order(0,item(0)); // paths can select only parts that exist
					expected.order(0,0);
				}
				expected.check(app.shop(),"on opening "+where);

				var stop=new AtomicBoolean();
				var writers=new ArrayList<Writer>();
				for (int w=0;w<WRITERS;w++) writers.add(new Writer(host,app,SEED+1000L*round+w,ids));
				// Platform threads: on few processors the busy reader would hold a virtual thread carrier,
				// and the writers would then run one after another
				try (var pool=Executors.newCachedThreadPool()) {
					var reader=pool.submit(() -> {
						long n=0;
						do {
							checkTotal(app.shop().value(),"while writing "+where);
							n++;
						} while (!stop.get());
						return n;
					});
					var saver=pool.submit(() -> {
						long n=0;
						do {
							host.checkpoint();
							n++;
						} while (!stop.get());
						return n;
					});
					try {
						List<CompletableFuture<Void>> work=new ArrayList<>();
						for (var writer:writers) work.add(CompletableFuture.runAsync(() -> {
							for (int i=0;i<OPERATIONS;i++) writer.stepOrRefuse();
						},pool));
						CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).get(5,TimeUnit.MINUTES);
					} finally {
						stop.set(true);
					}
					checked+=reader.get(1,TimeUnit.MINUTES);
					saves+=saver.get(1,TimeUnit.MINUTES);
				}
				for (var writer:writers) {
					expected.add(writer.done);
					conflicts+=writer.conflicts;
					refused+=writer.refused;
					soldOut+=writer.soldOut;
				}
				expected.check(app.shop(),"after writing "+where);
				host.checkpoint();

				// An edit after the checkpoint, lost because the host is never closed: the process stopped
				app.shop().order(ids.incrementAndGet(),item(0));
			}
		}
		try (var held=EtchStore.create(file)) {
			var host=LatticeHost.open(held);
			expected.check(host.addApplication(new ShopApp(host.cursor())).shop(),"at the end with seed "+SEED);
		}
		file.deleteOnExit();
		System.out.println("Shop soak: "+expected.orders.size()+" orders, "+soldOut+" sold out, "+conflicts
			+" fork conflicts, "+refused+" transactions refused, "+checked+" values checked, "+saves+" checkpoints");
		assertTrue(conflicts>0,"the run never oversold a fork, so it did not test conflicts");
		assertTrue(soldOut>0,"the run never sold out");
	}

	/** A working copy as the model sees it: its value, and its value when it last met its source. */
	private static final class Copy {
		final Shop shop;
		final Copy source;
		Ledger value;
		Ledger base;

		Copy(Shop shop,Copy source,Ledger value) {
			this.shop=shop;
			this.source=source;
			this.value=value;
			this.base=value;
		}

		/** Returns this copy's changes applied to the source's value, or null if they oversell it. */
		Ledger merged() {
			var merged=source.value.copy();
			for (int i=0;i<ITEMS;i++) {
				long change=value.stock[i]-base.stock[i];
				merged.stock[i]+=change;
				if (change!=0&&merged.stock[i]<0) return null;
			}
			value.orders.forEach((id,item) -> {
				if (!base.orders.containsKey(id)) merged.orders.put(id,item);
			});
			return merged;
		}
	}

	/** A growing and shrinking tree of forks, edited and synced in random order on one thread. */
	@ParameterizedTest
	@ValueSource(ints= {0,1,2,3,4,5,6,7})
	void forksMatchAModel(int run) {
		long seed=SEED+run;
		var random=new Random(seed);
		var live=ShopExample.open().shop();
		open(live);
		var copies=new ArrayList<Copy>();
		copies.add(new Copy(live,null,Ledger.opening()));
		int conflicts=0;
		for (int step=0;step<4000;step++) {
			String where="at step "+step+" with seed "+seed;
			var copy=copies.get(random.nextInt(copies.size()));
			int choice=random.nextInt(100);
			if (choice<60) {
				var next=copy.value.copy();
				int item=random.nextInt(ITEMS);
				if (random.nextInt(4)==0) {
					int to=(item+1)%ITEMS;
					if (next.stock[item]<=0) assertThrows(IllegalStateException.class,() -> move(copy.shop,item,to),where);
					else {
						move(copy.shop,item,to);
						next.move(item,to);
					}
				} else {
					long id=step;
					if (next.stock[item]<=0) assertThrows(IllegalStateException.class,() -> copy.shop.order(id,item(item)),where);
					else {
						copy.shop.order(id,item(item));
						next.order(id,item);
					}
				}
				copy.value=next;
			} else if (choice<70) {
				if (copies.size()<12) copies.add(new Copy(copy.shop.fork(),copy,copy.value));
			} else if (copy.source==null) {
				continue;
			} else if (choice<96) {
				var merged=copy.merged();
				if (merged==null) {
					assertThrows(MergeConflictException.class,copy.shop::sync,where);
					conflicts++;
				} else {
					copy.shop.sync();
					copy.source.value=merged;
					copy.value=merged;
					copy.base=merged;
				}
				copy.source.value.check(copy.source.shop,"in the source "+where);
			} else {
				// Discard a copy nothing else was forked from, with whatever it held
				if (copies.stream().noneMatch(c -> c.source==copy)) copies.remove(copy);
				continue;
			}
			copy.value.check(copy.shop,where);
		}
		for (var copy:copies) copy.value.check(copy.shop,"at the end with seed "+seed);
		assertTrue(conflicts>0,"the run never oversold a fork, so it did not test conflicts");
	}
}
