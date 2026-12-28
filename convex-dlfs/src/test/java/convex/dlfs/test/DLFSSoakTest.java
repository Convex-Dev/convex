package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import convex.core.crypto.AKeyPair;
import convex.core.data.prim.CVMLong;
import convex.dlfs.DLFSRegion;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.lattice.fs.DLFileSystem;

/**
 * Long random runs of file operations on one signed, Etch-backed drive, compared with a plain
 * map of paths to bytes. Each writer works under a directory of its own, directly or through
 * forks of the drive, while the host checkpoints. The store then reopens and every byte is read.
 *
 * <p>Runs with {@code -Dconvex.soak=true}. Each writer's choices follow from the seed, which
 * {@code -Dconvex.soak.seed} replaces. With one writer the choices, and so the resulting files,
 * repeat exactly.</p>
 */
@EnabledIfSystemProperty(named="convex.soak", matches="true")
class DLFSSoakTest {
	private static final long SEED=Long.getLong("convex.soak.seed",20261227L);
	private static final AKeyPair OWNER=AKeyPair.createSeeded(20261227);
	private static final int ROUNDS=3;
	private static final int OPERATIONS=Integer.getInteger("convex.soak.operations",600);

	/** One writer's directory, and what it should hold: a directory is a null value. */
	private static final class Writer {
		final String home;
		final Random random;
		TreeMap<String,byte[]> model=new TreeMap<>();
		int next;

		Writer(int number,long seed) {
			home="/w"+number;
			random=new Random(seed);
		}

		List<String> paths(boolean files) {
			var paths=new ArrayList<String>();
			model.forEach((path,data) -> { if ((data!=null)==files) paths.add(path); });
			return paths;
		}

		String any(List<String> paths) { return paths.get(random.nextInt(paths.size())); }

		String newPath() { return any(paths(false))+"/n"+(next++); }

		byte[] bytes(int limit) {
			byte[] bytes=new byte[random.nextInt(limit)];
			random.nextBytes(bytes);
			return bytes;
		}

		/** Mostly small, sometimes spanning many blob chunks */
		byte[] content() { return bytes((random.nextInt(8)==0)?300_000:6_000); }

		void step(DLFileSystem fs) throws Exception {
			int choice=random.nextInt(100);
			var files=paths(true);
			if (choice<25||files.isEmpty()) {
				String path=newPath();
				byte[] data=content();
				Files.write(fs.getPath(path),data);
				model.put(path,data);
				return;
			}
			String path=any(files);
			byte[] old=model.get(path);
			Path file=fs.getPath(path);
			if (choice<35) {
				byte[] data=content();
				Files.write(file,data);
				model.put(path,data);
			} else if (choice<55) {
				// Overwrite inside the file or run past its end
				byte[] data=bytes(9_000);
				int position=random.nextInt(old.length+1);
				try (var channel=Files.newByteChannel(file,StandardOpenOption.WRITE)) {
					channel.position(position);
					var buffer=ByteBuffer.wrap(data);
					while (buffer.hasRemaining()) channel.write(buffer);
				}
				byte[] changed=Arrays.copyOf(old,Math.max(old.length,position+data.length));
				System.arraycopy(data,0,changed,position,data.length);
				model.put(path,changed);
			} else if (choice<62) {
				int size=random.nextInt(old.length+1);
				try (var channel=Files.newByteChannel(file,StandardOpenOption.WRITE)) {
					channel.truncate(size);
				}
				model.put(path,Arrays.copyOf(old,size));
			} else if (choice<70) {
				byte[] data=bytes(5_000);
				Files.write(file,data,StandardOpenOption.APPEND);
				byte[] changed=Arrays.copyOf(old,old.length+data.length);
				System.arraycopy(data,0,changed,old.length,data.length);
				model.put(path,changed);
			} else if (choice<78) {
				Files.delete(file);
				model.remove(path);
			} else if (choice<84) {
				String directory=newPath();
				Files.createDirectory(fs.getPath(directory));
				model.put(directory,null);
			} else if (choice<90) {
				String target=random.nextBoolean()?newPath():any(files);
				if (target.equals(path)) return;
				Files.copy(file,fs.getPath(target),StandardCopyOption.REPLACE_EXISTING);
				model.put(target,old);
			} else if (choice<95) {
				String target=random.nextBoolean()?newPath():any(files);
				if (target.equals(path)) return;
				Files.move(file,fs.getPath(target),StandardCopyOption.REPLACE_EXISTING);
				model.remove(path);
				model.put(target,old);
			} else {
				moveDirectory(fs);
			}
		}

		void moveDirectory(DLFileSystem fs) throws Exception {
			String source=any(paths(false));
			if (source.equals(home)) return;
			String target=home+"/n"+(next++);
			Files.move(fs.getPath(source),fs.getPath(target));
			var moved=new TreeMap<String,byte[]>();
			model.forEach((path,data) -> {
				boolean inside=path.equals(source)||path.startsWith(source+"/");
				moved.put(inside?target+path.substring(source.length()):path,data);
			});
			model=moved;
		}

		/** Checks this writer's whole directory, byte for byte. */
		void check(DLFileSystem fs,String where) throws Exception {
			var held=new ArrayList<String>();
			try (var walk=Files.walk(fs.getPath(home))) {
				walk.forEach(path -> held.add(path.toString()));
			}
			held.sort(null);
			assertEquals(new ArrayList<>(model.keySet()),held,() -> "paths "+where);
			for (var e:model.entrySet()) {
				Path path=fs.getPath(e.getKey());
				if (e.getValue()==null) assertTrue(Files.isDirectory(path),() -> path+" "+where);
				else assertArrayEquals(e.getValue(),Files.readAllBytes(path),() -> path+" "+where);
			}
		}
	}

	@Test void oneWriterMatchesAModel() throws Exception { filesMatchAModel(1); }

	@Test void eightWritersMatchTheirModels() throws Exception { filesMatchAModel(8); }

	private static void filesMatchAModel(int count) throws Exception {
		var time=new AtomicLong();
		var writers=new ArrayList<Writer>();
		for (int i=0;i<count;i++) writers.add(new Writer(i,SEED+i));
		EtchStore store=EtchStore.createTemp("dlfs-soak");
		File file=store.getFile();
		for (int round=0;round<=ROUNDS;round++) {
			String where="in round "+round+" with seed "+SEED;
			if (round>0) store=EtchStore.create(file);
			try (var held=store; var host=LatticeHost.open(DLFSRegion.LATTICE.zero(),held)) {
				var drives=DLFSRegion.connect(host.cursor(),held,OWNER::signData,
					() -> CVMLong.create(time.incrementAndGet())).drives(OWNER.getAccountKey());
				try (var drive=(round==0)?drives.createDrive("soak"):drives.drive("soak")) {
					var fs=drive.fileSystem();
					if (round==0) for (var writer:writers) {
						Files.createDirectory(fs.getPath(writer.home));
						writer.model.put(writer.home,null);
					}
					for (var writer:writers) writer.check(fs,"on opening "+where);
					if (round==ROUNDS) break;

					var stop=new AtomicBoolean();
					try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
						var saver=pool.submit(() -> {
							do host.checkpoint(); while (!stop.get());
							return null;
						});
						try {
							var work=new ArrayList<CompletableFuture<Void>>();
							for (var writer:writers) work.add(CompletableFuture.runAsync(() -> run(writer,drive,where),pool));
							CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).get(5,TimeUnit.MINUTES);
						} finally {
							stop.set(true);
						}
						saver.get(1,TimeUnit.MINUTES);
					}
					for (var writer:writers) writer.check(fs,"after writing "+where);
				}
			}
		}
		file.deleteOnExit();
	}

	private static void run(Writer writer,convex.dlfs.DLFSDrive drive,String where) {
		try {
			for (int done=0;done<OPERATIONS;) {
				int batch=1+writer.random.nextInt(20);
				if (writer.random.nextInt(3)>0) {
					for (int i=0;i<batch;i++) writer.step(drive.fileSystem());
				} else {
					// A batch in a fork stays private, then is published or thrown away
					var before=new TreeMap<>(writer.model);
					boolean publish=writer.random.nextInt(4)>0;
					try (var fork=drive.fork()) {
						for (int i=0;i<batch;i++) writer.step(fork.fileSystem());
						writer.check(fork.fileSystem(),"in a fork "+where);
						if (publish) fork.fileSystem().sync();
					}
					if (!publish) writer.model=before;
				}
				done+=batch;
				if (writer.random.nextInt(5)==0) writer.check(drive.fileSystem(),"after "+done+" operations "+where);
			}
		} catch (Exception e) {
			throw new AssertionError(writer.home+" "+where+": "+e,e);
		}
	}
}
