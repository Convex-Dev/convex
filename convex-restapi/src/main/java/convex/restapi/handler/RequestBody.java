package convex.restapi.handler;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.Locale;

import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.ee10.servlet.ServletContextRequest;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.Request;

import io.javalin.config.JavalinConfig;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.ContentTooLargeResponse;
import io.javalin.http.Context;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Reads structured request bodies whole, within a limit the caller gives. A chunked
 * body declares no length, so it is bounded as it is read, the same as one that does.
 * Exceeding the limit is the client's error, answered 413 like any other.
 *
 * <p>For structured messages, which are materialised in memory anyway. A large-file
 * upload endpoint should instead stream to its destination through its own byte and
 * time limits.</p>
 *
 * <p>Also discards what a handler left unread, within a limit, so that its response can
 * be delivered.</p>
 */
public final class RequestBody {

	private static final int CHUNK_SIZE=8192;

	/** Default ceiling for draining an unread request body before responding (256 KB). */
	public static final long DEFAULT_DRAIN_BYTES=256L*1024;

	/** Request attribute flagging that unread bytes remain and need RFC 9112 §9.6 staged close. */
	private static final String STAGED_CLOSE_ATTR=RequestBody.class.getName()+".stagedClose";

	/** Maximum time to absorb late client bytes after half-closing the write side. */
	private static final long STAGED_CLOSE_TIMEOUT_MS=200;

	/** Maximum late client bytes to absorb after half-closing the write side. */
	private static final long STAGED_CLOSE_MAX_BYTES=1024L*1024;

	private RequestBody() {
	}

	/**
	 * Installs shared unread-body handling on a Javalin server configuration using
	 * {@link #DEFAULT_DRAIN_BYTES}. Small unread bodies are drained before the response is
	 * written (keeping HTTP/1.1 connections reusable); larger unread bodies trigger a
	 * staged RFC 9112 §9.6 teardown so the client still receives the error response instead
	 * of a TCP reset.
	 *
	 * @param config Javalin configuration being built
	 */
	public static void installDrain(JavalinConfig config) {
		installDrain(config,DEFAULT_DRAIN_BYTES);
	}

	/**
	 * Installs shared unread-body handling on a Javalin server configuration with a custom
	 * drain ceiling.
	 *
	 * @param config Javalin configuration being built
	 * @param maxDrainBytes Most unread bytes to discard before falling back to staged close
	 */
	public static void installDrain(JavalinConfig config, long maxDrainBytes) {
		if (maxDrainBytes<0) throw new IllegalArgumentException("maxDrainBytes must not be negative");
		installStagedClose(config);
		config.routes.after(ctx -> discardRest(ctx,maxDrainBytes));
	}

	/**
	 * Installs only the RFC 9112 §9.6 staged-close filter for servers that call
	 * {@link #discardRest(Context, long)} from their own {@code after} handler
	 * (for example, inside an admission-control permit).
	 *
	 * @param config Javalin configuration being built
	 */
	public static void installStagedClose(JavalinConfig config) {
		config.jetty.modifyServletContextHandler(handler ->
			handler.addFilter(new FilterHolder(new StagedCloseFilter()),"/*",
				EnumSet.of(DispatcherType.REQUEST)));
	}

	/**
	 * Reads a request body whole. A body an earlier handler has already read through the
	 * context, as {@link Context#body()} does, is taken from the context's copy of it.
	 *
	 * @param ctx Request context
	 * @param maxBytes Most bytes the body may have
	 * @return The body
	 * @throws ContentTooLargeResponse if the body has more than maxBytes bytes
	 * @throws BadRequestResponse if the body cannot be read
	 */
	public static byte[] readBytes(Context ctx, long maxBytes) {
		// Javalin's body() and bodyAsBytes() spend the stream and keep a copy, which only
		// bodyAsBytes() returns from then on
		if (contentBytesRead(ctx)>0) {
			byte[] read=ctx.bodyAsBytes();
			if (read.length>maxBytes) throw tooLarge(maxBytes);
			return read;
		}
		InputStream in=ctx.bodyInputStream();
		ByteArrayOutputStream out=new ByteArrayOutputStream();
		byte[] chunk=new byte[CHUNK_SIZE];
		long total=0;
		try {
			int n;
			while ((n=in.read(chunk))>=0) {
				total+=n;
				if (total>maxBytes) throw tooLarge(maxBytes);
				out.write(chunk,0,n);
			}
		} catch (IOException e) {
			throw new BadRequestResponse("Unable to read request body");
		}
		return out.toByteArray();
	}

	private static ContentTooLargeResponse tooLarge(long maxBytes) {
		return new ContentTooLargeResponse("Request body exceeds maximum size of "+maxBytes+" bytes");
	}

	/** Bytes of the request body read from the connection so far, by any reader. */
	private static long contentBytesRead(Context ctx) {
		return Request.getContentBytesRead(ServletContextRequest.getServletContextRequest(ctx.req()));
	}

	/**
	 * Reads a request body whole and gives a stream over it.
	 *
	 * @param ctx Request context
	 * @param maxBytes Most bytes the body may have
	 * @return Stream over the body
	 * @throws ContentTooLargeResponse if the body has more than maxBytes bytes
	 * @throws BadRequestResponse if the body cannot be read
	 */
	public static InputStream boundedInputStream(Context ctx, long maxBytes) {
		return new ByteArrayInputStream(readBytes(ctx,maxBytes));
	}

	/**
	 * Reads and discards the unread tail of a request body, up to {@code maxUnreadBytes}.
	 * If the body ends within the limit, the HTTP/1.1 connection stays reusable. If more
	 * unread bytes remain (or are declared via {@code Content-Length}), the response is
	 * marked {@code Connection: close} for RFC 9112 §9.6 staged teardown when
	 * {@link #installStagedClose(JavalinConfig)} or {@link #installDrain(JavalinConfig)}
	 * is installed. Does nothing for a request with no unread body, or an HTTP/1.1 request
	 * that offered {@code Expect: 100-continue}. An I/O failure ends the read and is not thrown.
	 *
	 * @param ctx Request context
	 * @param maxUnreadBytes Most unread bytes of the body to discard
	 */
	public static void discardRest(Context ctx, long maxUnreadBytes) {
		boolean http2="HTTP/2.0".equalsIgnoreCase(ctx.req().getProtocol());

		// Such a client sends its body only when invited, and reading would invite it. On
		// HTTP/2 the body is read anyway: Jetty cancels a stream whose body is unfinished
		// when the response completes, and a client may see the cancellation, not the response
		String expect=ctx.header("Expect");
		if (!http2&&(expect!=null)&&expect.toLowerCase(Locale.ROOT).contains("100-continue")) return;

		long contentLength=ctx.req().getContentLengthLong();
		if (contentLength==0) return;
		if ((contentLength<0)&&!http2&&(ctx.header("Transfer-Encoding")==null)) return;

		long alreadyRead=Math.max(0,contentBytesRead(ctx));
		if ((contentLength>0)&&(alreadyRead>=contentLength)) return;

		// Known oversized unread tail: skip draining before responding; on HTTP/1.1 use staged close
		// (HTTP/2 cancels only this stream via RST_STREAM without closing the multiplexed connection)
		if ((contentLength>0)&&((contentLength-alreadyRead)>maxUnreadBytes)) {
			if (!http2) markStagedClose(ctx);
			return;
		}

		try {
			ServletInputStream in=ctx.req().getInputStream();
			if (in.isFinished()) return;

			byte[] chunk=new byte[CHUNK_SIZE];
			long remaining=maxUnreadBytes;
			while (remaining>0) {
				int n=in.read(chunk,0,(int)Math.min(chunk.length,remaining));
				if (n<0) return;
				remaining-=n;
			}
			// Check whether EOF was reached right at the limit
			if (!http2&&!in.isFinished()&&(in.read()>=0)) {
				markStagedClose(ctx);
			}
		} catch (IOException e) {
			// The client has gone, so there is no response left to deliver
		}
	}

	private static void markStagedClose(Context ctx) {
		ctx.header("Connection","close");
		ctx.req().setAttribute(STAGED_CLOSE_ATTR,Boolean.TRUE);
	}

	/**
	 * Performs RFC 9112 §9.6 staged teardown after an error response is written on a
	 * connection with remaining unread request bytes: flushes the response, half-closes
	 * the server's write side, and briefly absorbs incoming bytes so the client reads
	 * the response before the socket closes.
	 */
	private static final class StagedCloseFilter implements Filter {
		@Override
		public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
				throws IOException, ServletException {
			chain.doFilter(request,response);
			if (request.getAttribute(STAGED_CLOSE_ATTR)==null) return;
			if (!(request instanceof HttpServletRequest httpReq)
					||!(response instanceof HttpServletResponse httpResp)) return;
			try {
				httpResp.flushBuffer();
				ServletContextRequest jettyReq=ServletContextRequest.getServletContextRequest(httpReq);
				EndPoint endPoint=jettyReq.getConnectionMetaData().getConnection().getEndPoint();
				endPoint.shutdownOutput();
				endPoint.setIdleTimeout(STAGED_CLOSE_TIMEOUT_MS);

				ServletInputStream in=httpReq.getInputStream();
				byte[] buf=new byte[CHUNK_SIZE];
				long deadline=System.nanoTime()+(STAGED_CLOSE_TIMEOUT_MS*1_000_000L);
				long absorbed=0;
				while ((absorbed<STAGED_CLOSE_MAX_BYTES)&&(System.nanoTime()<deadline)) {
					int n=in.read(buf);
					if (n<0) break;
					absorbed+=n;
				}
			} catch (Exception ignored) {
				// Client closed or timed out after receiving the response
			}
		}
	}
}
