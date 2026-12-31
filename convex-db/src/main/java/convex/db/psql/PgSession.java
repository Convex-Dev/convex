package convex.db.psql;

import java.util.ArrayDeque;

import convex.db.psql.PgMessageDecoder.CancelRequest;
import convex.db.psql.PgMessageDecoder.GSSENCRequest;
import convex.db.psql.PgMessageDecoder.SSLRequest;
import convex.db.psql.PgMessageDecoder.StartupMessage;
import convex.db.psql.PgQueryControl.Stop;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * Runs one client connection's messages on the server's query pool, one at a time and in
 * order, so that the network thread is always free to notice a cancel request, a timeout or a
 * client that has gone.
 *
 * <p>The network thread calls the methods of this handler. They pass messages through a queue
 * to {@link #run}, which calls the protocol handler on a pool thread.
 */
final class PgSession extends ChannelInboundHandlerAdapter {

	/** Stop reading from a client with this many messages waiting. Until they are handled, its disconnection goes unnoticed too. */
	private static final int MAX_WAITING = 64;

	/** Messages handled before other connections get a turn */
	private static final int TURN = 32;

	/** Queued behind the last message, to close the database connection */
	private static final Object END = new Object();

	private final PgSessions sessions;
	private final PgQueryPool pool;
	private final PgQueryControl control;
	private final PgProtocolHandler protocol;
	private volatile ChannelHandlerContext ctx;
	/** Whether the server had room for this session. Used only on the network thread */
	private boolean admitted = false;

	// Guarded by this
	private final ArrayDeque<Object> waiting = new ArrayDeque<>();
	private boolean running = false;

	/**
	 * @param control Shared with the protocol handler
	 * @param protocol Handles the messages. It belongs to this session and not to the pipeline
	 */
	PgSession(PgSessions sessions, PgQueryPool pool, PgQueryControl control, PgProtocolHandler protocol) {
		this.sessions = sessions;
		this.pool = pool;
		this.control = control;
		this.protocol = protocol;
	}

	int processId() { return protocol.processId(); }

	/** Stops what the session is doing, if the client that asks knows its secret key. */
	void cancel(int secretKey) {
		if (secretKey == protocol.secretKey()) control.stop(Stop.CANCELLED);
	}

	/** Disconnects the client, which ends the session. */
	void close() { ctx.close(); }

	@Override
	public void handlerAdded(ChannelHandlerContext ctx) { this.ctx = ctx; }

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
		if (msg instanceof SSLRequest || msg instanceof GSSENCRequest) {
			// Here on the network thread, no message can arrive while the pipeline changes for TLS
			protocol.channelRead(ctx, msg);
		} else if (msg instanceof CancelRequest request) {
			sessions.cancel(request);
			protocol.channelRead(ctx, msg);
		} else {
			if (msg instanceof StartupMessage) {
				admitted = sessions.add(this);
				if (!admitted) protocol.refuse(ctx, "53300", "sorry, too many clients already");
			}
			if (admitted) handleLater(msg);
		}
	}

	@Override
	public void channelInactive(ChannelHandlerContext ctx) {
		if (!admitted) return;
		control.stop(Stop.DISCONNECTED);
		synchronized (this) {
			waiting.clear();
		}
		handleLater(END);
	}

	@Override
	public void channelWritabilityChanged(ChannelHandlerContext ctx) {
		control.clientChanged();
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
		PgProtocolHandler.report(cause);
		ctx.close();
	}

	private void handleLater(Object msg) {
		synchronized (this) {
			waiting.add(msg);
			if (waiting.size() == MAX_WAITING) ctx.channel().config().setAutoRead(false);
			if (running) return;
			running = true;
			control.busy();
		}
		pool.execute(this::run);
	}

	/** Handles waiting messages. Only one thread at a time is doing this. */
	private void run() {
		for (int i = 0; i < TURN; i++) {
			Object msg = next();
			if (msg == null) return;
			handle(msg);
		}
		pool.execute(this::run);
	}

	private synchronized Object next() {
		Object msg = waiting.poll();
		if (msg == null) {
			running = false;
			control.idle();
		} else if (waiting.size() == MAX_WAITING / 2) {
			ctx.channel().config().setAutoRead(true);
		}
		return msg;
	}

	private void handle(Object msg) {
		try {
			if (msg == END) protocol.channelInactive(ctx);
			else protocol.channelRead(ctx, msg);
		} catch (Throwable e) {
			fail(e);
		} finally {
			if (msg == END) sessions.remove(this);
		}
	}

	/** Ends this session, and only this one, after any failure of the server itself. */
	private void fail(Throwable cause) {
		try {
			protocol.exceptionCaught(ctx, cause);
		} catch (Throwable e) {
			// Contained here, so that the message which ends the session is still handled
			PgProtocolHandler.report(e);
		}
	}
}
