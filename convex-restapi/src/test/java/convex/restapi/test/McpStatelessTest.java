package convex.restapi.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.restapi.mcp.McpPrompt;
import convex.restapi.mcp.McpProtocol;
import convex.restapi.mcp.McpResource;
import convex.restapi.mcp.McpServer;
import convex.restapi.mcp.McpSkill;
import convex.restapi.mcp.McpTool;
import io.javalin.Javalin;
import io.javalin.http.Context;

/**
 * MCP revision 2026-07-28, served beside the older ones: each request stands alone and
 * names its version in {@code _meta}.
 */
public class McpStatelessTest {

	private static final String VERSION = "2026-07-28";
	private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + VERSION
		+ "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";
	private static final String BOTH = "application/json, text/event-stream";

	/** An embedder that supplies a hidden skill, its own method and its own streamed answer. */
	private static class TestServer extends McpServer {
		volatile String versionInHook = "unset";

		TestServer() {
			super(Maps.of("name", "test", "version", "1", "networkId", "0x12"));
			registerTool(new McpTool(JSON.parse("""
				{"name":"echo","inputSchema":{"type":"object","properties":{
					"region":{"type":"string","x-mcp-header":"Region"},
					"nested":{"type":"object","properties":{"n":{"type":"integer","x-mcp-header":"N"}}}}}}""")) {
				@Override
				public AMap<AString, ACell> handle(AMap<AString, ACell> arguments) {
					return McpProtocol.toolSuccess(arguments);
				}
			});
			registerTool(new McpTool(Maps.of("name", "needy")) {
				@Override
				public AMap<AString, ACell> handle(AMap<AString, ACell> arguments) {
					return McpProtocol.protocolError(McpProtocol.ERROR_MISSING_CLIENT_CAPABILITY, "Needs sampling",
						Maps.of("requiredCapabilities", Maps.of("sampling", Maps.empty())));
				}
			});
			registerResource(McpResource.create("test://caf\u00e9", "cafe", "text/plain", "Coffee"));
			registerSkill(skill("listed"));
		}

		static McpSkill skill(String name) {
			return McpSkill.create("skill://acme/" + name + "/SKILL.md",
				Maps.of("name", name, "description", "The " + name + " skill"), "# Skill\n")
				.withFile("references/a.md", "text/markdown", Strings.create("A").toBlob());
		}

		@Override
		protected McpSkill findSkill(String uri) {
			McpSkill hidden = skill("hidden");
			return hidden.getUri().equals(uri) ? hidden : super.findSkill(uri);
		}

		@Override
		protected AMap<AString, ACell> handleMethod(String method, ACell params) {
			return method.equals("acme/hello") ? McpProtocol.protocolResult(Maps.of("hello", "world")) : null;
		}

		@Override
		protected AMap<AString, ACell> listTools() {
			versionInHook = getCurrentProtocolVersion();
			return super.listTools();
		}

		@Override
		protected AMap<AString, ACell> cacheHints(String method) {
			return method.equals("tools/list")
				? Maps.of("ttlMs", 5000, "cacheScope", "public")
				: super.cacheHints(method);
		}

		@Override
		protected void handleRequest(Context ctx, AMap<?, ?> request) {
			if (!"acme/stream".equals(McpProtocol.getMethodName(request))) {
				super.handleRequest(ctx, request);
				return;
			}
			versionInHook = getCurrentProtocolVersion();
			try {
				McpProtocol.writeSseToServletResponse(ctx, McpProtocol.formatSseEvent(completeResponse(request,
					McpProtocol.maybeAttachId(McpProtocol.protocolResult(Maps.of("streamed", true)), request.get(McpProtocol.FIELD_ID)))));
			} catch (IOException e) {
				throw new IllegalStateException(e);
			}
		}
	}

	private TestServer mcp;
	private Javalin app;
	private final HttpClient client = HttpClient.newHttpClient();

	@BeforeEach
	public void start() {
		mcp = new TestServer();
		mcp.setStatelessEnabled(true);
		app = Javalin.create(config -> mcp.addRoutes(config.routes)).start(0);
	}

	@AfterEach
	public void stop() {
		mcp.closeSubscriptions();
		app.stop();
		client.close();
	}

	// ==================== Both kinds of client on one server ====================

	@Test
	public void testOlderClientIsUnaffected() throws Exception {
		HttpResponse<String> init = post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
		assertEquals(200, init.statusCode());
		assertTrue(init.headers().firstValue(McpProtocol.HEADER_SESSION_ID).isPresent());
		AMap<AString, ACell> result = result(init);
		assertEquals("2025-06-18", str(result, "protocolVersion"));
		assertFalse(result.containsKey(Strings.create("resultType")));
		assertNull(RT.getIn(result, "capabilities", "extensions"), "extensions are for the new revision");

		// The version header alone does not make a request stateless, unless it names a stateless version
		AMap<AString, ACell> tools = result(post(older("tools/list", ""), "MCP-Protocol-Version", "2025-06-18"));
		assertEquals(1, tools.count(), "no fields are added: " + tools);
		assertNull(mcp.versionInHook);
		assertEquals(200, post(older("ping", "")).statusCode());

		HttpResponse<String> unknown = post(older("skills/list", ""));
		assertEquals(200, unknown.statusCode());
		assertEquals(-32601, code(unknown));
		assertEquals(-32601, code(post(older("server/discover", ""))));
		assertEquals(-32601, code(post(older("tools/call", "\"name\":\"none\",\"arguments\":{}"))));
		assertEquals(-32002, code(post(older("resources/read", "\"uri\":\"test://none\""))));
		assertEquals("Coffee", RT.getIn(result(post(older("resources/read", "\"uri\":\"test://caf\u00e9\""))), "contents", 0, "text").toString());
	}

	/** Off by default, so an embedder that upgrades keeps the behaviour its clients have. */
	@Test
	public void testOffByDefault() throws Exception {
		assertFalse(new McpServer(Maps.empty()).isStatelessEnabled());
		mcp.setStatelessEnabled(false);
		HttpResponse<String> discover = call("server/discover", "", null);
		assertEquals(200, discover.statusCode());
		assertEquals(-32601, code(discover));
		assertEquals(1, result(call("tools/list", "", null)).count());
	}

	@Test
	public void testDiscover() throws Exception {
		mcp.registerExtension("com.example/x", Maps.of("on", true));
		HttpResponse<String> response = call("server/discover", "", null, "Mcp-Session-Id", "ignored");
		assertEquals(200, response.statusCode());
		assertTrue(response.headers().firstValue(McpProtocol.HEADER_SESSION_ID).isEmpty());
		assertEquals(JSON.parse("""
			{"supportedVersions":["2026-07-28"],"resultType":"complete","ttlMs":0,"cacheScope":"private",
			 "capabilities":{"tools":{},"resources":{},"extensions":{
				"io.modelcontextprotocol/skills":{},"com.example/x":{"on":true}}},
			 "_meta":{"io.modelcontextprotocol/serverInfo":{"name":"test","version":"1","networkId":"0x12"}}}"""),
			result(response));
	}

	// ==================== Results ====================

	@Test
	public void testResultFields() throws Exception {
		AMap<AString, ACell> tools = result(call("tools/list", "", null));
		assertEquals(VERSION, mcp.versionInHook);
		assertEquals("complete", str(tools, "resultType"));
		assertEquals(CVMLong.create(5000), tools.get(Strings.create("ttlMs")));
		assertEquals("public", str(tools, "cacheScope"));
		assertEquals(Maps.of("name", "test", "version", "1"), RT.getIn(tools, "_meta", "io.modelcontextprotocol/serverInfo"));

		AMap<AString, ACell> called = result(call("tools/call", "\"name\":\"echo\"", "echo"));
		assertEquals("complete", str(called, "resultType"));
		assertFalse(called.containsKey(Strings.create("ttlMs")), "a tool's result is not cacheable");
	}

	@Test
	public void testEmbedderMethodAndStream() throws Exception {
		assertEquals("world", str(result(call("acme/hello", "", null)), "hello"));
		assertEquals("world", str(result(post(older("acme/hello", ""))), "hello"));

		HttpResponse<String> streamed = call("acme/stream", "", null);
		assertEquals(VERSION, mcp.versionInHook);
		AMap<AString, ACell> event = JSON.parse(streamed.body().substring(streamed.body().indexOf('{')));
		assertEquals("complete", str(RT.ensureMap(event.get(McpProtocol.FIELD_RESULT)), "resultType"));
		assertFalse(post(older("acme/stream", "")).body().contains("resultType"));
		assertEquals(400, call("acme/stream", "", null, "Mcp-Method", "other").statusCode(), "checked before the hook");
	}

	// ==================== Refusals ====================

	@Test
	public void testUnsupportedVersion() throws Exception {
		String body = request("tools/list", "").replace(VERSION, "2027-01-01");
		HttpResponse<String> response = post(body, "MCP-Protocol-Version", "2027-01-01", "Mcp-Method", "tools/list");
		assertError(400, -32022, response);
		assertEquals(JSON.parse("{\"supported\":[\"2026-07-28\"],\"requested\":\"2027-01-01\"}"),
			RT.getIn((ACell) JSON.parse(response.body()), "error", "data"));
	}

	@Test
	public void testMissingMeta() throws Exception {
		String[] headers = {"MCP-Protocol-Version", VERSION, "Mcp-Method", "tools/list"};
		assertError(400, -32602, post(older("tools/list", ""), headers));
		assertError(400, -32602, post(older("tools/list", "\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{}}"), headers));
		assertError(400, -32602, post(older("tools/list", "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + VERSION + "\"}"), headers));
		assertError(400, -32600, post(request("tools/list", "").replace("\"id\":7", "\"id\":null"), headers));
	}

	@Test
	public void testHeaders() throws Exception {
		String list = request("tools/list", "");
		assertError(400, -32020, post(list, "Mcp-Method", "tools/list"));
		assertError(400, -32020, post(list, "MCP-Protocol-Version", "2025-11-25", "Mcp-Method", "tools/list"));
		assertError(400, -32020, post(list, "MCP-Protocol-Version", VERSION));
		assertError(400, -32020, call("tools/list", "", null, "Mcp-Method", "TOOLS/LIST"));
		assertError(400, -32020, call("tools/list", "", null, "Mcp-Method", "tools/list", "Mcp-Method", "tools/call"));

		String echo = "\"name\":\"echo\",\"arguments\":{}";
		assertError(400, -32020, call("tools/call", echo, null));
		assertError(400, -32020, call("tools/call", echo, "other"));
		assertEquals(200, call("tools/call", echo, "=?base64?ZWNobw==?=").statusCode());
		assertError(400, -32020, call("tools/call", echo, "=?base64?ZWNobw?="));

		String cafe = "\"uri\":\"test://caf\u00e9\"";
		assertError(400, -32020, call("resources/read", cafe, null));
		assertEquals(200, call("resources/read", cafe, "=?base64?dGVzdDovL2NhZsOp?=").statusCode());
	}

	@Test
	public void testToolParameterHeaders() throws Exception {
		String args = "\"name\":\"echo\",\"arguments\":{\"region\":\"eu\",\"nested\":{\"n\":42}}";
		assertEquals(200, call("tools/call", args, "echo", "Mcp-Param-Region", "eu", "Mcp-Param-N", "42.0").statusCode());
		assertError(400, -32020, call("tools/call", args, "echo", "Mcp-Param-N", "42"));
		assertError(400, -32020, call("tools/call", args, "echo", "Mcp-Param-Region", "us", "Mcp-Param-N", "42"));
		assertError(400, -32020, call("tools/call", args, "echo", "Mcp-Param-Region", "eu", "Mcp-Param-N", "1e999999999"));
		assertError(400, -32020, call("tools/call", "\"name\":\"echo\",\"arguments\":{}", "echo", "Mcp-Param-Region", "eu"));
	}

	@Test
	public void testUnknownNames() throws Exception {
		for (String method : List.of("initialize", "ping", "logging/setLevel", "prompts/list", "acme/other")) {
			assertError(404, -32601, call(method, "", null));
		}
		// The method exists, so these are not 404
		assertError(200, -32602, call("tools/call", "\"name\":\"none\",\"arguments\":{}", "none"));
		assertError(200, -32602, call("resources/read", "\"uri\":\"test://none\"", "test://none"));
		assertError(200, -32602, call("skills/get", "\"uri\":\"skill://none/SKILL.md\"", null));
		assertError(400, -32021, call("tools/call", "\"name\":\"needy\"", "needy"));

		mcp.registerPrompt(new McpPrompt(McpPrompt.loadMetadata("convex/restapi/mcp/prompts/convex-guide.json")));
		assertEquals(200, call("prompts/list", "", null).statusCode());
		assertError(200, -32602, call("prompts/get", "\"name\":\"none\"", "none"));
	}

	@Test
	public void testNoBatches() throws Exception {
		assertEquals(400, post("[" + request("tools/list", "") + "]").statusCode());
		assertEquals(400, post("[" + older("tools/list", "") + "]", "MCP-Protocol-Version", VERSION).statusCode());
		assertEquals(200, post("[" + older("tools/list", "") + "]").statusCode());
	}

	// ==================== Resources and skills ====================

	@Test
	public void testSkills() throws Exception {
		AMap<AString, ACell> list = result(call("skills/list", "", null));
		assertEquals(1, RT.count(list.get(Strings.create("skills"))));
		assertEquals("private", str(list, "cacheScope"));
		ACell got = result(call("skills/get", "\"uri\":\"skill://acme/listed/SKILL.md\"", null)).get(Strings.create("skill"));
		assertEquals(RT.getIn(list, "skills", 0), got);

		// A skill that is not listed is still served, with its files
		ACell hidden = result(call("skills/get", "\"uri\":\"skill://acme/hidden/SKILL.md\"", null)).get(Strings.create("skill"));
		AVector<ACell> files = RT.ensureVector(RT.getIn(hidden, "resources"));
		assertEquals(2, files.count());
		for (long i = 0; i < files.count(); i++) {
			String uri = RT.getIn(files.get(i), "uri").toString();
			AMap<AString, ACell> read = result(call("resources/read", "\"uri\":\"" + uri + "\"", uri));
			String text = RT.getIn(read, "contents", 0, "text").toString();
			assertEquals(RT.getIn(files.get(i), "size"), CVMLong.create(text.getBytes(StandardCharsets.UTF_8).length));
		}
		String missing = "skill://acme/hidden/references/b.md";
		assertError(200, -32602, call("resources/read", "\"uri\":\"" + missing + "\"", missing));

		AMap<AString, ACell> resources = result(call("resources/list", "", null));
		assertEquals("skill://acme/listed/SKILL.md", RT.getIn(resources, "resources", 1, "uri").toString());
	}

	@Test
	public void testPages() throws Exception {
		for (int i = 0; i < 250; i++) mcp.registerSkill(TestServer.skill("s" + i));
		List<String> uris = new ArrayList<>();
		String params = "";
		for (int page = 0; page < 3; page++) {
			AMap<AString, ACell> result = result(call("skills/list", params, null));
			AVector<ACell> skills = RT.ensureVector(result.get(Strings.create("skills")));
			for (long i = 0; i < skills.count(); i++) uris.add(RT.getIn(skills.get(i), "uri").toString());
			ACell cursor = result.get(Strings.create("nextCursor"));
			assertEquals(page < 2, cursor != null);
			params = "\"cursor\":\"" + cursor + "\"";
		}
		assertEquals(251, uris.size());
		assertEquals(251, uris.stream().distinct().count());
		for (String cursor : List.of("", "x", "-1", "99999999999")) {
			assertError(200, -32602, call("skills/list", "\"cursor\":\"" + cursor + "\"", null));
		}
	}

	// ==================== Subscriptions ====================

	private static final String LISTEN = "\"notifications\":{\"toolsListChanged\":true}";

	@Test
	public void testSubscription() throws Exception {
		mcp.setMaxSubscriptions(1);
		HttpResponse<InputStream> stream = listen();
		assertEquals(200, stream.statusCode());
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
			AMap<AString, ACell> ack = nextEvent(reader);
			assertEquals("notifications/subscriptions/acknowledged", str(ack, "method"));
			assertEquals(CVMLong.create(7), RT.getIn(ack, "params", "_meta", "io.modelcontextprotocol/subscriptionId"));
			assertEquals(Maps.empty(), RT.getIn(ack, "params", "notifications"));

			assertEquals(503, call("subscriptions/listen", LISTEN, null).statusCode(), "over the limit");

			assertTimeoutPreemptively(Duration.ofSeconds(4), mcp::closeSubscriptions);
			AMap<AString, ACell> end = nextEvent(reader);
			assertEquals(CVMLong.create(7), end.get(McpProtocol.FIELD_ID));
			assertEquals("complete", RT.getIn(end, "result", "resultType").toString());
			assertEquals(CVMLong.create(7), RT.getIn(end, "result", "_meta", "io.modelcontextprotocol/subscriptionId"));
			while (true) {
				String line = reader.readLine();
				if (line == null) break;
				assertTrue(line.isEmpty(), "nothing follows the result: " + line);
			}
		}
		assertEquals(503, call("subscriptions/listen", LISTEN, null).statusCode(), "none after closing");
	}

	@Test
	public void testSubscriptionWithoutStream() throws Exception {
		assertError(404, -32601, call("subscriptions/listen", LISTEN, null, "Accept", "application/json"));
		assertError(400, -32602, call("subscriptions/listen", "", null));
		mcp.setMaxSubscriptions(0);
		assertError(404, -32601, call("subscriptions/listen", LISTEN, null));
	}

	private HttpResponse<InputStream> listen() throws Exception {
		return client.send(httpRequest(request("subscriptions/listen", LISTEN),
			"MCP-Protocol-Version", VERSION, "Mcp-Method", "subscriptions/listen"), HttpResponse.BodyHandlers.ofInputStream());
	}

	private static AMap<AString, ACell> nextEvent(BufferedReader reader) throws IOException {
		while (true) {
			String line = reader.readLine();
			assertNotNull(line, "stream ended");
			if (line.startsWith("data: ")) return JSON.parse(line.substring(6));
		}
	}

	// ==================== Requests ====================

	private static String older(String method, String params) {
		return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\",\"params\":{" + params + "}}";
	}

	private static String request(String method, String params) {
		return older(method, params.isEmpty() ? META : params + "," + META);
	}

	/** Sends a stateless request with its headers; any given replace those of the same name. */
	private HttpResponse<String> call(String method, String params, String name, String... headers) throws Exception {
		List<String> all = new ArrayList<>(List.of(headers));
		List<String> given = List.of(headers);
		if (!given.contains("MCP-Protocol-Version")) all.addAll(List.of("MCP-Protocol-Version", VERSION));
		if (!given.contains("Mcp-Method")) all.addAll(List.of("Mcp-Method", method));
		if (name != null) all.addAll(List.of("Mcp-Name", name));
		return post(request(method, params), all.toArray(String[]::new));
	}

	private HttpResponse<String> post(String json, String... headers) throws Exception {
		return client.send(httpRequest(json, headers), HttpResponse.BodyHandlers.ofString());
	}

	private HttpRequest httpRequest(String json, String... headers) {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/mcp"))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json));
		if (!List.of(headers).contains("Accept")) builder.header("Accept", BOTH);
		for (int i = 0; i < headers.length; i += 2) builder.header(headers[i], headers[i + 1]);
		return builder.build();
	}

	private static void assertError(int status, int code, HttpResponse<String> response) {
		assertEquals(code, code(response), response.body());
		assertEquals(status, response.statusCode(), response.body());
	}

	private static long code(HttpResponse<String> response) {
		return RT.ensureLong(RT.getIn((ACell) JSON.parse(response.body()), "error", "code")).longValue();
	}

	private static AMap<AString, ACell> result(HttpResponse<String> response) {
		AMap<AString, ACell> body = JSON.parse(response.body());
		AMap<AString, ACell> result = RT.ensureMap(body.get(McpProtocol.FIELD_RESULT));
		assertNotNull(result, response.body());
		return result;
	}

	private static String str(AMap<AString, ACell> map, String key) {
		return RT.str(map.get(Strings.create(key))).toString();
	}
}
