package convex.dlfs.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.dlfs.DLFSServer;

/**
 * Verifies that DLFS delivers early error responses (401, 403, 413) cleanly even when
 * the handler never reads the uploaded request body (#848).
 */
public class DLFSUnreadBodyTest {

	/** Bigger than Jetty 12's own completion drain (16 reads of at most 8 KB = 128 KB). */
	private static final int UNREAD_BODY_SIZE = 256 * 1024;

	@Test
	void testUnreadBodyOnUnauthorizedPutKeepsConnectionOpen() throws IOException {
		AKeyPair serverKey = AKeyPair.generate();
		try (DLFSServer server = DLFSServer.createEphemeralWithAudience(serverKey)) {
			server.start(0);
			byte[] body = filledBody(UNREAD_BODY_SIZE);
			try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
				socket.setSoTimeout(5000);
				OutputStream out = socket.getOutputStream();
				InputStream in = new BufferedInputStream(socket.getInputStream());

				out.write(("PUT /dlfs/drive/file.bin HTTP/1.1\r\nHost: localhost\r\n"
						+ "Content-Length: " + body.length + "\r\n\r\n")
						.getBytes(StandardCharsets.US_ASCII));
				out.write(body);
				out.flush();

				Map<String, String> headers = new HashMap<>();
				assertEquals(401, readResponse(in, headers));
				assertNull(headers.get("connection"), "Server should drain bounded unread body and keep connection open");

				out.write("OPTIONS /dlfs/ HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
				out.flush();
				assertEquals(200, readResponse(in, new HashMap<>()));
			}
		}
	}

	@Test
	void testUnreadBodyOnForbiddenPutKeepsConnectionOpen() throws IOException {
		try (DLFSServer server = DLFSServer.createEphemeral()) {
			server.start(0);
			byte[] body = filledBody(UNREAD_BODY_SIZE);
			try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
				socket.setSoTimeout(5000);
				OutputStream out = socket.getOutputStream();
				InputStream in = new BufferedInputStream(socket.getInputStream());

				// PUT to drive root is rejected 403 before reading body
				out.write(("PUT /dlfs/drive HTTP/1.1\r\nHost: localhost\r\n"
						+ "Content-Length: " + body.length + "\r\n\r\n")
						.getBytes(StandardCharsets.US_ASCII));
				out.write(body);
				out.flush();

				Map<String, String> headers = new HashMap<>();
				assertEquals(403, readResponse(in, headers));
				assertNull(headers.get("connection"), "Server should drain bounded unread body and keep connection open");

				out.write("OPTIONS /dlfs/ HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
				out.flush();
				assertEquals(200, readResponse(in, new HashMap<>()));
			}
		}
	}

	@Test
	void testLargeUnreadUploadDeliversErrorResponse() throws IOException {
		AKeyPair serverKey = AKeyPair.generate();
		try (DLFSServer server = DLFSServer.createEphemeralWithAudience(serverKey)) {
			server.start(0);
			// Much larger than RequestBody.DEFAULT_DRAIN_BYTES (256 KB), exercising RFC 9112 §9.6 staged close
			byte[] body = filledBody(2 * 1024 * 1024);
			try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
				socket.setSoTimeout(5000);
				OutputStream out = socket.getOutputStream();
				InputStream in = new BufferedInputStream(socket.getInputStream());

				out.write(("PUT /dlfs/drive/large.bin HTTP/1.1\r\nHost: localhost\r\n"
						+ "Content-Length: " + body.length + "\r\n\r\n")
						.getBytes(StandardCharsets.US_ASCII));
				// Stream upload asynchronously as a real client does, tolerating early close once server rejects
				Thread writer = new Thread(() -> {
					try {
						out.write(body);
						out.flush();
					} catch (IOException ignored) {
						// Expected once server finishes staged close
					}
				}, "dlfs-large-upload");
				writer.start();

				Map<String, String> headers = new HashMap<>();
				assertEquals(401, readResponse(in, headers));
				assertEquals("close", headers.get("connection"));
				writer.interrupt();
			}
		}
	}

	@Test
	void testHttp2UpgradeSupported() throws Exception {
		try (DLFSServer server = DLFSServer.createEphemeral()) {
			server.start(0);
			HttpClient h2Client = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				.build();
			HttpRequest req = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + server.getPort() + "/dlfs/"))
				.method("OPTIONS", HttpRequest.BodyPublishers.noBody())
				.build();
			HttpResponse<String> resp = h2Client.send(req, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, resp.statusCode());
			assertEquals(HttpClient.Version.HTTP_2, resp.version());
		}
	}

	@Test
	void testExpectContinueDoesNotWaitForBody() throws IOException {
		AKeyPair serverKey = AKeyPair.generate();
		try (DLFSServer server = DLFSServer.createEphemeralWithAudience(serverKey)) {
			server.start(0);
			try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
				socket.setSoTimeout(3000);
				OutputStream out = socket.getOutputStream();
				InputStream in = new BufferedInputStream(socket.getInputStream());

				// Client declares Expect: 100-continue and sends no body
				out.write(("PUT /dlfs/drive/file.bin HTTP/1.1\r\nHost: localhost\r\n"
						+ "Expect: 100-continue\r\n"
						+ "Content-Length: " + UNREAD_BODY_SIZE + "\r\n\r\n")
						.getBytes(StandardCharsets.US_ASCII));
				out.flush();

				Map<String, String> headers = new HashMap<>();
				assertEquals(401, readResponse(in, headers));
			}
		}
	}

	private static byte[] filledBody(int size) {
		byte[] body = new byte[size];
		Arrays.fill(body, (byte) 'a');
		return body;
	}

	private static int readResponse(InputStream in, Map<String, String> headers) throws IOException {
		String status = readLine(in);
		for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
			int colon = line.indexOf(':');
			headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
		}
		if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
			for (long size = Long.parseLong(readLine(in), 16); size > 0; size = Long.parseLong(readLine(in), 16)) {
				in.readNBytes((int) size);
				readLine(in);
			}
			while (!readLine(in).isEmpty()) {}
		} else if (headers.containsKey("content-length")) {
			in.readNBytes(Integer.parseInt(headers.get("content-length")));
		}
		return Integer.parseInt(status.split(" ")[1]);
	}

	private static String readLine(InputStream in) throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		for (int b = in.read(); b != '\n'; b = in.read()) {
			if (b < 0) throw new EOFException("Connection closed mid-line");
			if (b != '\r') line.write(b);
		}
		return line.toString(StandardCharsets.US_ASCII);
	}
}
