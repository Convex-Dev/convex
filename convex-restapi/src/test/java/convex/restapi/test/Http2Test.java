package convex.restapi.test;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;

import convex.restapi.handler.HttpConnector;

/**
 * Verifies HTTP/1.1 and cleartext HTTP/2 (h2c upgrade + prior knowledge) support
 * and public-server HTTP/2 limits on RESTServer (#847).
 */
public class Http2Test extends ARESTTest {

	/** RFC 9113 §3.4 client connection preface. */
	private static final byte[] H2_PREFACE =
		"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

	@Test
	public void testHttp11StillSupported() throws IOException, InterruptedException {
		HttpClient h1Client = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.build();
		HttpRequest req = HttpRequest.newBuilder()
			.uri(URI.create(HOST_PATH + "/api/v1/status"))
			.GET()
			.build();
		HttpResponse<String> resp = h1Client.send(req, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, resp.statusCode());
		assertEquals(HttpClient.Version.HTTP_1_1, resp.version());
	}

	@Test
	public void testHttp2UpgradeAndMultiplexing() throws Exception {
		HttpClient h2Client = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_2)
			.build();
		URI statusUri = URI.create(HOST_PATH + "/api/v1/status");

		// First request upgrades via Upgrade: h2c
		HttpResponse<String> first = h2Client.send(
			HttpRequest.newBuilder().uri(statusUri).GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(200, first.statusCode());
		assertEquals(HttpClient.Version.HTTP_2, first.version());

		// Concurrent multiplexed requests over the upgraded HTTP/2 connection
		List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			futures.add(h2Client.sendAsync(
				HttpRequest.newBuilder().uri(statusUri).GET().build(),
				HttpResponse.BodyHandlers.ofString()));
		}
		for (CompletableFuture<HttpResponse<String>> f : futures) {
			HttpResponse<String> r = f.join();
			assertEquals(200, r.statusCode());
			assertEquals(HttpClient.Version.HTTP_2, r.version());
		}
	}

	@Test
	public void testHttp2PriorKnowledge() throws IOException {
		try (Socket socket = new Socket("127.0.0.1", port)) {
			socket.setSoTimeout(5000);
			OutputStream out = socket.getOutputStream();
			DataInputStream in = new DataInputStream(socket.getInputStream());

			// Send HTTP/2 connection preface + empty client SETTINGS frame (9-byte header: len=0, type=4, flags=0, stream=0)
			out.write(H2_PREFACE);
			out.write(new byte[] { 0, 0, 0, 0x04, 0x00, 0, 0, 0, 0 });
			out.flush();

			// Server must answer with an HTTP/2 SETTINGS frame (type 0x04 on stream 0)
			byte[] frameHeader = new byte[9];
			in.readFully(frameHeader);
			int type = frameHeader[3] & 0xFF;
			int streamId = ((frameHeader[5] & 0x7F) << 24)
				| ((frameHeader[6] & 0xFF) << 16)
				| ((frameHeader[7] & 0xFF) << 8)
				| (frameHeader[8] & 0xFF);
			assertEquals(0x04, type, "Expected HTTP/2 SETTINGS frame for prior-knowledge h2c");
			assertEquals(0, streamId, "SETTINGS frame must be on stream 0");
		}
	}

	@Test
	public void testHttpConnectorConfiguresLimits() {
		Server jetty = new Server();
		ServerConnector connector = HttpConnector.create(jetty, null, "127.0.0.1", 0);
		assertEquals("127.0.0.1", connector.getHost());
		HTTP2CServerConnectionFactory h2c = connector.getConnectionFactory(HTTP2CServerConnectionFactory.class);
		assertNotNull(h2c, "Connector should register HTTP2CServerConnectionFactory");
		assertEquals(HttpConnector.DEFAULT_MAX_CONCURRENT_STREAMS, h2c.getMaxConcurrentStreams());
		assertEquals(HttpConnector.DEFAULT_MAX_HEADER_BLOCK_FRAGMENT, h2c.getMaxHeaderBlockFragment());
		assertNotNull(h2c.getRateControlFactory(), "Connector should configure HTTP/2 rate control");
		assertEquals(2, connector.getConnectionFactories().size(), "Should register HTTP/1.1 and h2c");
		for (Connector c : new Connector[] { connector }) {
			assertTrue(c.getProtocols().contains("http/1.1"));
			assertTrue(c.getProtocols().contains("h2c"));
		}
	}
}
