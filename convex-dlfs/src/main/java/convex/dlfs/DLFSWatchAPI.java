package convex.dlfs;

import static java.nio.file.StandardWatchEventKinds.*;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchService;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import convex.core.util.JSON;
import convex.lattice.fs.DLPath;
import io.javalin.http.Context;

/**
 * Experimental. Embeddable server-sent events for DLFS directories. Share one instance
 * across requests and close it before stopping the HTTP server. The host
 * supplies path resolution and authorisation.
 */
public final class DLFSWatchAPI implements AutoCloseable {
	private static final int MAX_STREAMS=128;
	private final Set<WatchService> active=new HashSet<>();
	private boolean closed;

	/**
	 * Serve one GET on the request thread. The access check runs before registration
	 * and before sending each batch or heartbeat. It must cover the supplied path
	 * for the lifetime of this request. A false result ends the stream.
	 */
	public void watch(Context ctx,DLPath path,BooleanSupplier authorised) throws IOException {
		Objects.requireNonNull(path);
		String accept=ctx.header("Accept");
		if (accept==null || !accept.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
			ctx.status(406);
			return;
		}
		if (!authorised.getAsBoolean()) { ctx.status(403); return; }
		try (var service=path.getFileSystem().newWatchService()) {
			synchronized (active) {
				if (closed) { ctx.status(503); return; }
				if (active.size()>=MAX_STREAMS) { ctx.status(429); return; }
				active.add(service);
			}
			try {
				path.register(service,ENTRY_CREATE,ENTRY_MODIFY,ENTRY_DELETE);
				stream(ctx,service,authorised);
			} finally {
				synchronized (active) { active.remove(service); }
			}
		} catch (NoSuchFileException | NotDirectoryException e) {
			ctx.status(404);
		} catch (UnsupportedOperationException e) {
			ctx.status(501);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (ClosedWatchServiceException | ClosedFileSystemException e) {
			// Closing the drive or server wakes a pending poll.
			if (!ctx.res().isCommitted()) ctx.status(503);
		}
	}

	private static void stream(Context ctx,WatchService service,BooleanSupplier authorised)
			throws IOException,InterruptedException {
		var response=ctx.res();
		response.setContentType("text/event-stream");
		response.setCharacterEncoding("UTF-8");
		response.setHeader("Cache-Control","no-store");
		response.setHeader("X-Accel-Buffering","no");
		PrintWriter out=response.getWriter();
		// Clients can take a baseline listing after this registration barrier.
		out.print(": ready\n\n");
		while (!out.checkError()) { // checkError flushes the preceding batch
			var key=service.poll(15,TimeUnit.SECONDS);
			if (!authorised.getAsBoolean()) return;
			if (key==null) {
				out.print(": keepalive\n\n");
				continue;
			}
			for (var event:key.pollEvents()) out.print("data: "+json(event)+"\n\n");
			if (!key.reset()) return;
		}
	}

	private static String json(WatchEvent<?> event) {
		if (event.kind()==OVERFLOW) return "{\"kind\":\"overflow\"}";
		String kind=event.kind()==ENTRY_CREATE?"create":event.kind()==ENTRY_DELETE?"delete":"modify";
		return JSON.toString(Map.of("kind",kind,"name",event.context().toString()));
	}

	@Override public void close() {
		synchronized (active) {
			closed=true;
			for (var service:active) {
				try { service.close(); }
				catch (IOException ignored) { /* DLFS services have no external resources. */ }
			}
		}
	}
}
