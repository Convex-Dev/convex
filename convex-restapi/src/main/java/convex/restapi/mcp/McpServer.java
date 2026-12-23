package convex.restapi.mcp;

import static convex.restapi.mcp.McpProtocol.*;

import java.io.IOException;
import java.io.PrintWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.ContentTypes;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.StringShort;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.ParseException;
import convex.core.json.JSONReader;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.core.util.Utils;
import convex.restapi.handler.HttpConnector;
import convex.restapi.handler.RequestBody;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Standalone MCP (Model Context Protocol) server with pluggable tool and prompt
 * registries. Any module can register tools by calling {@link #registerTool}.
 *
 * <p>Handles the generic MCP protocol: JSON-RPC dispatch for {@code initialize},
 * {@code ping}, {@code tools/list}, {@code tools/call}, {@code prompts/list},
 * {@code prompts/get}, resources and skills where the server offers them, plus origin
 * validation and {@code .well-known/mcp}.</p>
 *
 * <p>Serves clients that open with {@code initialize}, up to revision 2025-11-25. After
 * {@link #setStatelessEnabled} it also serves revision 2026-07-28 at the same address,
 * where each request names its own version in {@code _meta} and there are no sessions.</p>
 *
 * <p>Does not depend on any Convex peer infrastructure. SSE session handling
 * and transport-specific extensions (e.g. state watches) are left to the caller
 * — typically by registering additional routes on the same routes configuration.</p>
 *
 * @see <a href="https://www.jsonrpc.org/specification">JSON-RPC 2.0</a>
 * @see <a href="https://modelcontextprotocol.io/specification/2025-11-25">MCP Specification</a>
 */
public class McpServer {

	private static final Logger log = LoggerFactory.getLogger(McpServer.class);

	/** Maximum entries in a batch JSON-RPC request. */
	public static final int MAX_BATCH_SIZE = 20;

	/**
	 * Latest MCP protocol version this server negotiates in {@code initialize}. Later
	 * versions have no {@code initialize}: see {@link #STATELESS_PROTOCOL_VERSIONS}.
	 */
	public static final String LATEST_PROTOCOL_VERSION = "2025-11-25";

	/**
	 * Protocol versions we can serve, newest first. If a client requests one of
	 * these in {@code initialize}, the server echoes it back; otherwise it
	 * responds with {@link #LATEST_PROTOCOL_VERSION} and lets the client decide.
	 */
	public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of(
		"2025-11-25",
		"2025-06-18",
		"2025-03-26"
	);

	/**
	 * Protocol versions served without {@code initialize}, newest first, once
	 * {@link #setStatelessEnabled} is on.
	 */
	public static final List<String> STATELESS_PROTOCOL_VERSIONS = List.of("2026-07-28");

	/** Default most {@code subscriptions/listen} streams open at once */
	public static final int DEFAULT_MAX_SUBSCRIPTIONS = 1000;

	/** Most entries in one page of a resource or skill list */
	private static final int PAGE_SIZE = 100;

	/** Most directories above a file that are searched for the skill it belongs to */
	private static final int MAX_SKILL_DEPTH = 32;

	/** Bound on how long {@link #closeSubscriptions} waits for the streams to end */
	private static final Duration SUBSCRIPTION_CLOSE_TIMEOUT = Duration.ofSeconds(5);

	private static final StringShort KEY_TOOLS = Strings.intern("tools");
	private static final StringShort KEY_PROMPTS = Strings.intern("prompts");
	private static final StringShort KEY_RESOURCES = Strings.intern("resources");
	private static final StringShort KEY_EXTENSIONS = Strings.intern("extensions");
	private static final StringShort KEY_RESOURCE_TEMPLATES = Strings.intern("resourceTemplates");
	private static final StringShort KEY_SKILLS = Strings.intern("skills");
	private static final StringShort KEY_NOTIFICATIONS = Strings.intern("notifications");
	private static final StringShort KEY_RESULT_TYPE = Strings.intern("resultType");
	private static final StringShort KEY_CURSOR = Strings.intern("cursor");
	private static final StringShort KEY_TTL = Strings.intern("ttlMs");
	private static final StringShort KEY_CACHE_SCOPE = Strings.intern("cacheScope");
	private static final StringShort KEY_INPUT_SCHEMA = Strings.intern("inputSchema");
	private static final StringShort COMPLETE = Strings.intern("complete");

	/** Methods whose results carry cache hints from revision 2026-07-28 */
	private static final Set<String> CACHEABLE_METHODS = Set.of(
		"server/discover", "tools/list", "prompts/list", "resources/list",
		"resources/templates/list", "resources/read", "skills/list", "skills/get");

	/** ThreadLocal to make the current Javalin Context available to tool handlers */
	static final ThreadLocal<Context> currentContext = new ThreadLocal<>();

	/** The stateless protocol version of the request being handled; unset for an older client */
	private static final ThreadLocal<String> currentVersion = new ThreadLocal<>();

	private AMap<AString, ACell> serverInfo;
	private final Map<String, McpTool> tools = new LinkedHashMap<>();
	private final Map<String, McpPrompt> prompts = new LinkedHashMap<>();
	private final Map<String, McpResource> resources = new LinkedHashMap<>();
	private final Map<String, McpSkill> skills = new LinkedHashMap<>();
	private final Map<String, AMap<AString, ACell>> extensions = new LinkedHashMap<>();

	private volatile boolean statelessEnabled;
	private volatile boolean resourcesEnabled;
	private volatile boolean skillsEnabled;

	/** Open subscriptions/listen streams; its monitor guards the two fields below */
	private final Set<SseConnection> subscriptions = new java.util.HashSet<>();
	private int maxSubscriptions = DEFAULT_MAX_SUBSCRIPTIONS;
	private boolean subscriptionsClosed;

	/** The route path for the MCP endpoint (default "/mcp") */
	private final String routePath;

	/** Default most bytes a POSTed message may have */
	public static final long DEFAULT_MAX_REQUEST_BYTES=1_000_000L;

	private volatile long maxRequestBytes=DEFAULT_MAX_REQUEST_BYTES;

	/**
	 * Creates a new McpServer with the given server info and default route "/mcp".
	 * @param serverInfo Server info map returned in initialize responses
	 */
	public McpServer(AMap<AString, ACell> serverInfo) {
		this(serverInfo, "/mcp");
	}

	/**
	 * Creates a new McpServer with the given server info and route path.
	 * @param serverInfo Server info map returned in initialize responses
	 * @param routePath The route path for the MCP endpoint (e.g. "/mcp")
	 */
	public McpServer(AMap<AString, ACell> serverInfo, String routePath) {
		this.serverInfo = serverInfo;
		this.routePath = routePath;
	}

	/**
	 * Gets the most bytes a POSTed message may have.
	 * @return Limit in bytes
	 */
	public long getMaxRequestBytes() {
		return maxRequestBytes;
	}

	/**
	 * Sets the most bytes a POSTed message may have; a longer one is refused with
	 * HTTP 413. Defaults to {@link #DEFAULT_MAX_REQUEST_BYTES}.
	 * @param bytes Limit in bytes
	 * @throws IllegalArgumentException if bytes is not positive
	 */
	public void setMaxRequestBytes(long bytes) {
		if (bytes<=0) throw new IllegalArgumentException("Maximum request size must be positive");
		this.maxRequestBytes=bytes;
	}

	// ==================== Protocol revisions ====================

	/**
	 * Sets whether to serve the {@link #STATELESS_PROTOCOL_VERSIONS} as well as the older
	 * versions, which keep working either way. Off by default: a client that speaks both
	 * then uses {@code initialize}, sessions and any GET stream, as before.
	 *
	 * @param enabled Whether to serve them
	 */
	public void setStatelessEnabled(boolean enabled) {
		this.statelessEnabled = enabled;
	}

	/**
	 * @return Whether this server serves the {@link #STATELESS_PROTOCOL_VERSIONS}
	 */
	public boolean isStatelessEnabled() {
		return statelessEnabled;
	}

	/**
	 * Gets the stateless protocol version of the request being handled on this thread, such
	 * as "2026-07-28".
	 *
	 * @return The version, or null for a client that opened with {@code initialize}
	 */
	public static String getCurrentProtocolVersion() {
		return currentVersion.get();
	}

	/**
	 * Tests whether a request is for a stateless revision, which it shows by naming its
	 * protocol version or client capabilities in {@code _meta}.
	 *
	 * @param request The request
	 * @return true if so; always false unless {@link #isStatelessEnabled()}
	 */
	protected boolean isStateless(AMap<?, ?> request) {
		if (!statelessEnabled) return false;
		AMap<AString, ACell> meta = getRequestMeta(request);
		return (meta != null)
			&& (meta.containsKey(META_PROTOCOL_VERSION) || meta.containsKey(META_CLIENT_CAPABILITIES));
	}

	/** Also recognises a request that names a stateless version only in its header, which is malformed. */
	private boolean isStateless(Context ctx, AMap<?, ?> request) {
		if (isStateless(request)) return true;
		return hasStatelessHeader(ctx) && !"initialize".equals(getMethodName(request));
	}

	private boolean hasStatelessHeader(Context ctx) {
		if (!statelessEnabled) return false;
		String version = ctx.header(McpHeaders.PROTOCOL_VERSION);
		return (version != null) && STATELESS_PROTOCOL_VERSIONS.contains(version.trim());
	}

	/**
	 * Checks what a stateless revision requires of a request before it is handled: its
	 * metadata, and the HTTP headers that mirror its body. {@link #handlePost} calls this
	 * before {@link #handleRequest}; an override of {@code handlePost} that answers requests
	 * itself must call it first, and send any error with {@link #sendError}.
	 *
	 * @param ctx Context of the POST
	 * @param request The request, which is not a notification
	 * @return An error response, or null if the request may proceed, as one from an older
	 *         client always may
	 */
	protected AMap<AString, ACell> checkRequest(Context ctx, AMap<?, ?> request) {
		if (!isStateless(ctx, request)) return null;
		AMap<AString, ACell> error = checkHeaders(ctx, request);
		if (error == null) error = checkMeta(request);
		return (error == null) ? null : maybeAttachId(error, validId(request));
	}

	/** The request's ID, or null if it is not one that an answer may repeat. */
	private static ACell validId(AMap<?, ?> request) {
		ACell id = request.get(FIELD_ID);
		return ((id instanceof AString) || (id instanceof AInteger)) ? id : null;
	}

	/** Checks the parts of a stateless request that do not depend on the transport. */
	private static AMap<AString, ACell> checkMeta(AMap<?, ?> request) {
		if (validId(request) == null) return protocolError(ERROR_INVALID_REQUEST, "Request id must be a string or integer");
		if (getMethodName(request) == null) return protocolError(ERROR_INVALID_REQUEST, "Missing method");
		AMap<AString, ACell> meta = getRequestMeta(request);
		AString version = (meta == null) ? null : RT.ensureString(meta.get(META_PROTOCOL_VERSION));
		if (version == null) return protocolError(ERROR_INVALID_PARAMS, "_meta requires " + META_PROTOCOL_VERSION);
		if (!STATELESS_PROTOCOL_VERSIONS.contains(version.toString())) {
			return protocolError(ERROR_UNSUPPORTED_VERSION, "Unsupported protocol version", Maps.of(
				"supported", statelessVersions(),
				"requested", version));
		}
		if (!(meta.get(META_CLIENT_CAPABILITIES) instanceof AMap)) {
			return protocolError(ERROR_INVALID_PARAMS, "_meta requires " + META_CLIENT_CAPABILITIES);
		}
		return null;
	}

	private static AVector<ACell> statelessVersions() {
		AVector<ACell> versions = Vectors.empty();
		for (String version : STATELESS_PROTOCOL_VERSIONS) versions = versions.conj(Strings.create(version));
		return versions;
	}

	private AMap<AString, ACell> checkHeaders(Context ctx, AMap<?, ?> request) {
		String method = getMethodName(request);
		AMap<AString, ACell> meta = getRequestMeta(request);
		AString version = (meta == null) ? null : RT.ensureString(meta.get(META_PROTOCOL_VERSION));
		if ((method == null) || (version == null)) return null; // checkMeta names the fault

		String problem = McpHeaders.checkPlain(ctx, McpHeaders.PROTOCOL_VERSION, version.toString());
		if (problem == null) problem = McpHeaders.checkPlain(ctx, McpHeaders.METHOD, method);
		if ((problem == null) && (request.get(FIELD_PARAMS) instanceof AMap<?, ?> params)) {
			problem = switch (method) {
				case "tools/call" -> {
					ACell name = params.get(FIELD_NAME);
					String nameProblem = McpHeaders.checkValue(ctx, McpHeaders.NAME, name);
					AMap<AString, ACell> schema = (name instanceof AString s) ? toolInputSchema(s.toString()) : null;
					if ((nameProblem != null) || (schema == null)) yield nameProblem;
					yield McpHeaders.checkToolParams(ctx, schema, params.get(FIELD_ARGUMENTS));
				}
				case "prompts/get" -> McpHeaders.checkValue(ctx, McpHeaders.NAME, params.get(FIELD_NAME));
				case "resources/read" -> McpHeaders.checkValue(ctx, McpHeaders.NAME, params.get(FIELD_URI));
				default -> null;
			};
		}
		return (problem == null) ? null : protocolError(ERROR_HEADER_MISMATCH, "Header mismatch: " + problem);
	}

	/**
	 * Gets a tool's input schema, whose {@code x-mcp-header} properties are checked against
	 * the request's headers. Override if {@link #listTools} lists tools that are not in the
	 * registry and use {@code x-mcp-header}.
	 *
	 * @param toolName Name of the tool
	 * @return The schema, or null if there is none
	 */
	protected AMap<AString, ACell> toolInputSchema(String toolName) {
		McpTool tool = tools.get(toolName);
		return (tool == null) ? null : RT.ensureMap(tool.getMetadata().get(KEY_INPUT_SCHEMA));
	}

	/**
	 * Completes a response for the protocol revision of its request. For a stateless
	 * revision, adds the result type, this server's name and version, and cache hints where
	 * the method needs them, keeping any the result already has. Returns the response
	 * unchanged for an older client.
	 *
	 * <p>{@link #createResponse} calls this. A subclass that sends a response itself, such as
	 * the last event of a stream, calls it first; it may be called on any thread.</p>
	 *
	 * @param request The request being answered
	 * @param response The JSON-RPC response, with a result or an error
	 * @return The response to send
	 */
	protected AMap<AString, ACell> completeResponse(AMap<?, ?> request, AMap<AString, ACell> response) {
		if (!isStateless(request)) return response;
		String method = getMethodName(request);
		AMap<AString, ACell> result = RT.ensureMap(response.get(FIELD_RESULT));
		if (result == null) return completeError(method, response);

		if (!result.containsKey(KEY_RESULT_TYPE)) result = result.assoc(KEY_RESULT_TYPE, COMPLETE);
		if ((method != null) && CACHEABLE_METHODS.contains(method) && COMPLETE.equals(result.get(KEY_RESULT_TYPE))) {
			AMap<AString, ACell> hints = cacheHints(method);
			if (!result.containsKey(KEY_TTL)) result = result.assoc(KEY_TTL, hints.get(KEY_TTL));
			if (!result.containsKey(KEY_CACHE_SCOPE)) result = result.assoc(KEY_CACHE_SCOPE, hints.get(KEY_CACHE_SCOPE));
		}
		AMap<AString, ACell> meta = RT.ensureMap(result.get(FIELD_META));
		if (meta == null) meta = EMPTY_MAP;
		if (!meta.containsKey(META_SERVER_INFO)) {
			result = result.assoc(FIELD_META, meta.assoc(META_SERVER_INFO, briefServerInfo()));
		}
		return response.assoc(FIELD_RESULT, result);
	}

	/**
	 * Gives an error the code its stateless revision uses. There, "method not found" is
	 * answered with HTTP 404 and tells a client the whole method is missing, so an unknown
	 * tool, prompt or resource needs "invalid params".
	 */
	private static AMap<AString, ACell> completeError(String method, AMap<AString, ACell> response) {
		AMap<AString, ACell> error = RT.ensureMap(response.get(FIELD_ERROR));
		if ((error == null) || (method == null)) return response;
		long code = errorCode(response);
		boolean unknownName = (code == ERROR_METHOD_NOT_FOUND) && (method.equals("tools/call") || method.equals("prompts/get"));
		if (!unknownName && (code != ERROR_RESOURCE_NOT_FOUND)) return response;
		return response.assoc(FIELD_ERROR, error.assoc(FIELD_CODE, CVMLong.create(ERROR_INVALID_PARAMS)));
	}

	private static long errorCode(AMap<AString, ACell> response) {
		AMap<AString, ACell> error = RT.ensureMap(response.get(FIELD_ERROR));
		CVMLong code = (error == null) ? null : RT.ensureLong(error.get(FIELD_CODE));
		return (code == null) ? 0 : code.longValue();
	}

	/** The server info fields that identify the software, without any others an embedder added. */
	private AMap<AString, ACell> briefServerInfo() {
		AMap<AString, ACell> brief = EMPTY_MAP;
		for (String field : List.of("name", "title", "version")) {
			AString key = Strings.create(field);
			ACell value = serverInfo.get(key);
			if (value != null) brief = brief.assoc(key, value);
		}
		return brief;
	}

	/**
	 * Gets the cache hints for a method's result, for stateless revisions. The default says
	 * not to reuse a result, nor share it between callers. Return a {@code cacheScope} of
	 * "public" only for results that are the same for every caller.
	 *
	 * @param method Method name, such as "tools/list"
	 * @return Map of {@code ttlMs}, in milliseconds, and {@code cacheScope}
	 */
	protected AMap<AString, ACell> cacheHints(String method) {
		return Maps.of(KEY_TTL, CVMLong.ZERO, KEY_CACHE_SCOPE, "private");
	}

	/**
	 * Sends an error response as JSON, with the HTTP status that a stateless revision gives
	 * its code.
	 *
	 * @param ctx Context of the POST
	 * @param response The error response
	 */
	protected void sendError(Context ctx, AMap<AString, ACell> response) {
		ctx.status(httpStatus(response));
		sendResponse(ctx, response, false);
	}

	private static int httpStatus(AMap<AString, ACell> response) {
		return switch ((int) errorCode(response)) {
			case ERROR_METHOD_NOT_FOUND -> 404;
			case ERROR_INVALID_REQUEST, ERROR_INVALID_PARAMS, ERROR_HEADER_MISMATCH,
				ERROR_MISSING_CLIENT_CAPABILITY, ERROR_UNSUPPORTED_VERSION -> 400;
			default -> 200;
		};
	}

	// ==================== Tool & Prompt Registration ====================

	/**
	 * Registers a tool. Tools are listed in tools/list and dispatched by tools/call.
	 * @param tool The tool to register
	 */
	public void registerTool(McpTool tool) {
		tools.put(tool.getName(), tool);
	}

	/**
	 * Registers a prompt. Prompts are listed in prompts/list and fetched by prompts/get.
	 * @param prompt The prompt to register
	 */
	public void registerPrompt(McpPrompt prompt) {
		prompts.put(prompt.getName(), prompt);
	}

	/**
	 * Registers a resource, and offers resources to clients. Resources are listed in
	 * resources/list and read by resources/read.
	 * @param resource The resource to register
	 */
	public void registerResource(McpResource resource) {
		resources.put(resource.getUri(), resource);
		resourcesEnabled = true;
	}

	/**
	 * Registers a skill, and offers skills to clients. Skills are listed in skills/list and
	 * fetched by skills/get, and their files are read by resources/read.
	 * @param skill The skill to register
	 */
	public void registerSkill(McpSkill skill) {
		skills.put(skill.getUri(), skill);
		skillsEnabled = true;
	}

	/**
	 * Sets whether to offer resources to clients. Needed only by a subclass that supplies
	 * them by overriding {@link #resources()} or {@link #findResource}.
	 * @param enabled Whether to offer resources
	 */
	public void setResourcesEnabled(boolean enabled) {
		this.resourcesEnabled = enabled;
	}

	/**
	 * Sets whether to offer skills, and with them resources, to clients. Needed only by a
	 * subclass that supplies them by overriding {@link #skills()} or {@link #findSkill}.
	 * @param enabled Whether to offer skills
	 */
	public void setSkillsEnabled(boolean enabled) {
		this.skillsEnabled = enabled;
	}

	/**
	 * Declares an MCP extension to clients of a stateless revision. Serve the extension's
	 * methods by overriding {@link #handleMethod}.
	 * @param id Extension identifier, such as "com.example/reports"
	 * @param settings The extension's settings, empty if it has none
	 */
	public void registerExtension(String id, AMap<AString, ACell> settings) {
		extensions.put(id, settings);
	}

	/**
	 * Gets a registered tool by name, or null if not found.
	 */
	public McpTool getTool(String name) {
		return tools.get(name);
	}

	/**
	 * Gets the tools as a vector of metadata maps (for tools/list).
	 */
	public AVector<AMap<AString, ACell>> getToolMetadata() {
		AVector<AMap<AString, ACell>> vec = Vectors.empty();
		for (McpTool tool : tools.values()) {
			vec = vec.conj(tool.getMetadata());
		}
		return vec;
	}

	/**
	 * Gets the server info map.
	 */
	public AMap<AString, ACell> getServerInfo() {
		return serverInfo;
	}

	/**
	 * Updates the server info map.
	 */
	public void setServerInfo(AMap<AString, ACell> serverInfo) {
		this.serverInfo = serverInfo;
	}

	/**
	 * Gets the Javalin context for the current request (available during tool handling).
	 */
	public static Context getCurrentContext() {
		return currentContext.get();
	}

	// ==================== Route Registration ====================

	/**
	 * Registers MCP routes on the given routes configuration.
	 * Registers POST and .well-known only. SSE (GET/DELETE) should be added
	 * by the caller if needed.
	 */
	public void addRoutes(RoutesConfig routes) {
		routes.before(routePath, this::validateOrigin);
		routes.post(routePath, this::handlePost);
		routes.get("/.well-known/mcp", this::handleWellKnown);
	}

	// ==================== POST /mcp — JSON-RPC dispatch ====================

	protected void handlePost(Context ctx) {
		currentContext.set(ctx);
		try {
			boolean useSSE = acceptsEventStream(ctx);
			ACell body = JSONReader.read(RequestBody.boundedInputStream(ctx, maxRequestBytes));

			if (body instanceof AMap<?, ?> map) {
				if (isNotification(map)) {
					handleNotification(ctx, map);
					ctx.status(202).contentType(ContentTypes.JSON);
					return;
				}
				AMap<AString, ACell> error = checkRequest(ctx, map);
				if (error != null) {
					sendError(ctx, error);
					return;
				}
				currentVersion.set(statelessVersion(map));
				handleRequest(ctx, map);
			} else if (body instanceof AVector<?> vector) {
				long n = vector.count();
				if (n == 0) {
					sendResponse(ctx, protocolError(-32600, "Invalid batch request (empty)"), useSSE);
					return;
				}
				if (n > MAX_BATCH_SIZE) {
					sendResponse(ctx, protocolError(-32600, "Batch too large (max " + MAX_BATCH_SIZE + ")"), useSSE);
					return;
				}
				if (isStatelessBatch(ctx, vector)) {
					sendError(ctx, protocolError(ERROR_INVALID_REQUEST, "This protocol version has no batch requests"));
					return;
				}
				AVector<AMap<AString, ACell>> responses = Vectors.empty();
				for (long i = 0; i < n; i++) {
					ACell entry = vector.get(i);
					if (entry instanceof AMap<?, ?> batchMap) {
						if (isNotification(batchMap)) {
							handleNotification(ctx, batchMap);
						} else {
							responses = responses.conj(createResponse(batchMap));
						}
					} else {
						responses = responses.conj(protocolError(-32600, "Invalid Request"));
					}
				}
				if (responses.isEmpty()) {
					ctx.status(202).contentType(ContentTypes.JSON);
				} else if (useSSE) {
					sendSseBatchResponse(ctx, responses);
				} else {
					ctx.contentType(ContentTypes.JSON);
					ctx.result(JSON.print(responses).toString());
				}
			} else {
				sendResponse(ctx, protocolError(-32600, "Request must be a JSON object or array"), useSSE);
			}
		} catch (ParseException | IOException e) {
			ctx.contentType(ContentTypes.JSON);
			ctx.result(JSON.print(protocolError(-32700, "Parse error")).toString());
		} catch (HttpResponseException e) {
			// Preserve transport-level responses such as the request-size 413.
			throw e;
		} catch (Exception e) {
			log.warn("Unexpected error handling MCP request", e);
			// An answer already begun, such as an override's SSE stream, cannot be followed by another
			if (ctx.res().isCommitted()) return;
			ctx.contentType(ContentTypes.JSON);
			ctx.result(JSON.print(protocolError(-32603, "Internal error")).toString());
		} finally {
			currentContext.remove();
			currentVersion.remove();
		}
	}

	private boolean isStatelessBatch(Context ctx, AVector<?> batch) {
		if (hasStatelessHeader(ctx)) return true;
		for (long i = 0; i < batch.count(); i++) {
			if ((batch.get(i) instanceof AMap<?, ?> entry) && isStateless(entry)) return true;
		}
		return false;
	}

	/** The stateless version that a checked request names, or null for an older client. */
	private String statelessVersion(AMap<?, ?> request) {
		return isStateless(request) ? RT.str(getRequestMeta(request).get(META_PROTOCOL_VERSION)).toString() : null;
	}

	// ==================== JSON-RPC dispatch ====================

	/**
	 * Answers one JSON-RPC request that arrived alone, not in a batch. The default
	 * sends the response from {@link #createResponse}, as an SSE event when the client
	 * accepts one. An override may answer the request itself, for example as an SSE
	 * stream, and leaves it unanswered only when the client has gone. Called with
	 * {@link #getCurrentContext()} set; an exception thrown before anything is sent
	 * is answered as an internal error.
	 *
	 * <p>A request for a stateless revision has already passed {@link #checkRequest}. An
	 * override that answers one itself passes its response through {@link #completeResponse}.</p>
	 *
	 * @param ctx Context of the POST
	 * @param request The request, which is not a notification
	 */
	protected void handleRequest(Context ctx, AMap<?, ?> request) {
		boolean stateless = isStateless(request);
		if (stateless && "subscriptions/listen".equals(getMethodName(request))) {
			handleSubscription(ctx, request);
			return;
		}
		AMap<AString, ACell> response = createResponse(request);
		if (stateless) {
			switch ((int) errorCode(response)) {
				// Faults that this revision gives an HTTP status; others are ordinary answers
				case ERROR_METHOD_NOT_FOUND, ERROR_MISSING_CLIENT_CAPABILITY -> {
					sendError(ctx, response);
					return;
				}
				default -> { }
			}
		}
		sendResponse(ctx, response, acceptsEventStream(ctx));
	}

	/**
	 * Creates the response to one JSON-RPC request, whatever transport it came by.
	 *
	 * @param request The request, which is not a notification
	 * @return The response, complete for the request's protocol revision
	 */
	protected AMap<AString, ACell> createResponse(AMap<?, ?> request) {
		ACell idCell = request.get(FIELD_ID);
		String method = getMethodName(request);

		if (method == null) {
			return maybeAttachId(protocolError(-32600, "Missing method"), idCell);
		}

		boolean stateless = isStateless(request);
		if (stateless) {
			// Already checked if it came by HTTP, but not on another transport
			AMap<AString, ACell> error = checkMeta(request);
			if (error != null) return maybeAttachId(error, validId(request));
		}

		String outerVersion = currentVersion.get();
		AMap<AString, ACell> result;
		try {
			currentVersion.set(statelessVersion(request));
			ACell params = request.get(FIELD_PARAMS);
			result = stateless ? statelessMethod(method, params) : initializedMethod(method, params);
			if (result == null) result = featureMethod(method, params);
			if (result == null) result = handleMethod(method, params);
			if (result == null) result = protocolError(-32601, "Method not found: " + method);
			result = completeResponse(request, result);
		} catch (Exception ex) {
			log.warn("Error handling MCP request for method {}", method, ex);
			result = protocolError(-32603, "Internal error");
		} finally {
			currentVersion.set(outerVersion);
		}

		return maybeAttachId(result, idCell);
	}

	/** Answers the methods that differ for a client that opened with initialize, or returns null. */
	private AMap<AString, ACell> initializedMethod(String method, ACell params) {
		return switch (method) {
			case "initialize" -> {
				Context reqCtx = currentContext.get();
				if (reqCtx != null) {
					reqCtx.res().setHeader(HEADER_SESSION_ID, UUID.randomUUID().toString());
				}
				yield protocolResult(buildInitializeResult(params));
			}
			case "ping" -> protocolResult(EMPTY_MAP);
			case "notifications/initialized" -> protocolResult(EMPTY_MAP);
			case "tools/call" -> toolCall(params);
			case "prompts/list" -> protocolResult(listPrompts());
			case "prompts/get" -> promptGet(params);
			default -> null;
		};
	}

	/** Answers the methods that differ in a stateless revision, or returns null. */
	private AMap<AString, ACell> statelessMethod(String method, ACell params) {
		return switch (method) {
			case "server/discover" -> protocolResult(buildDiscoverResult(params));
			case "tools/call" -> {
				// Here a call may leave out its arguments
				if ((params instanceof AMap<?, ?>) && !((AMap<?, ?>) params).containsKey(FIELD_ARGUMENTS)) {
					AMap<AString, ACell> call = RT.ensureMap(params);
					params = call.assoc(FIELD_ARGUMENTS, EMPTY_MAP);
				}
				yield toolCall(params);
			}
			// A server that does not declare a feature must not answer for it
			case "prompts/list" -> offers(KEY_PROMPTS) ? protocolResult(listPrompts()) : null;
			case "prompts/get" -> offers(KEY_PROMPTS) ? promptGet(params) : null;
			case "skills/list" -> offersSkills() ? listPage(KEY_SKILLS, skills(), McpSkill::toEntry, params) : null;
			case "skills/get" -> offersSkills() ? skillGet(params) : null;
			default -> null;
		};
	}

	/** Answers the methods that every revision shares, or returns null. */
	private AMap<AString, ACell> featureMethod(String method, ACell params) {
		return switch (method) {
			case "tools/list" -> protocolResult(listTools());
			case "resources/list" -> offers(KEY_RESOURCES)
				? listPage(KEY_RESOURCES, listedResources(), McpResource::getMetadata, params) : null;
			case "resources/templates/list" -> offers(KEY_RESOURCES)
				? listPage(KEY_RESOURCE_TEMPLATES, resourceTemplates(), Function.identity(), params) : null;
			case "resources/read" -> offers(KEY_RESOURCES) ? resourceRead(params) : null;
			default -> null;
		};
	}

	/**
	 * Answers a method that this class does not, for any protocol revision. Override to add
	 * methods, such as those of an extension declared with {@link #registerExtension}. The
	 * default has none.
	 *
	 * @param method Method name
	 * @param params The JSON-RPC params, which may be null
	 * @return JSON-RPC result or error, or null if the method is unknown
	 */
	protected AMap<AString, ACell> handleMethod(String method, ACell params) {
		return null;
	}

	/**
	 * Builds the capabilities to declare to the client being answered. A feature that is not
	 * declared is not served, so override this to declare prompts that {@link #listPrompts}
	 * supplies. Extensions are declared only to clients of a stateless revision: see
	 * {@link #getCurrentProtocolVersion}.
	 *
	 * @return Map of capabilities
	 */
	protected AMap<AString, ACell> buildCapabilities() {
		AMap<AString, ACell> capabilities = Maps.of(KEY_TOOLS, EMPTY_MAP);
		if (!prompts.isEmpty()) capabilities = capabilities.assoc(KEY_PROMPTS, EMPTY_MAP);
		if (resourcesEnabled || skillsEnabled) capabilities = capabilities.assoc(KEY_RESOURCES, EMPTY_MAP);
		if (getCurrentProtocolVersion() == null) return capabilities;

		AMap<AString, ACell> declared = EMPTY_MAP;
		for (Map.Entry<String, AMap<AString, ACell>> extension : extensions.entrySet()) {
			declared = declared.assoc(Strings.create(extension.getKey()), extension.getValue());
		}
		if (skillsEnabled) declared = declared.assoc(Strings.create(EXTENSION_SKILLS), EMPTY_MAP);
		return declared.isEmpty() ? capabilities : capabilities.assoc(KEY_EXTENSIONS, declared);
	}

	private boolean offers(AString capability) {
		return buildCapabilities().containsKey(capability);
	}

	private boolean offersSkills() {
		AMap<AString, ACell> declared = RT.ensureMap(buildCapabilities().get(KEY_EXTENSIONS));
		return (declared != null) && declared.containsKey(Strings.create(EXTENSION_SKILLS));
	}

	/**
	 * Builds the {@code server/discover} result, with which a stateless revision replaces
	 * {@code initialize}. Override to add fields such as {@code instructions}.
	 *
	 * @param params The JSON-RPC params
	 * @return The result
	 */
	protected AMap<AString, ACell> buildDiscoverResult(ACell params) {
		return Maps.of(
			"supportedVersions", statelessVersions(),
			"capabilities", buildCapabilities(),
			FIELD_META, Maps.of(META_SERVER_INFO, serverInfo)
		);
	}

	/**
	 * Builds the initialize result. Override to customise capabilities or
	 * protocol version negotiation.
	 *
	 * <p>Version negotiation: if the client's {@code protocolVersion} is one we
	 * support, echo it back; otherwise respond with our latest supported version
	 * and let the client decide whether to continue.</p>
	 *
	 * @see <a href="https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle#version-negotiation">MCP version negotiation</a>
	 */
	protected AMap<AString, ACell> buildInitializeResult(ACell params) {
		return Maps.of(
			"protocolVersion", negotiateProtocolVersion(params),
			"serverInfo", serverInfo,
			"capabilities", buildCapabilities()
		);
	}

	/**
	 * Negotiates a protocol version from the client's {@code initialize} params.
	 * Returns the client's requested version if supported, otherwise the latest
	 * version supported by this server.
	 */
	protected String negotiateProtocolVersion(ACell params) {
		if (params instanceof AMap<?, ?> map) {
			AString requested = RT.ensureString(map.get(Strings.create("protocolVersion")));
			if (requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested.toString())) {
				return requested.toString();
			}
		}
		return LATEST_PROTOCOL_VERSION;
	}

	/**
	 * Lists tools. Override to provide dynamic tool discovery (e.g. from adapters).
	 * Default implementation returns the static tool registry.
	 */
	protected AMap<AString, ACell> listTools() {
		return Maps.of("tools", getToolMetadata());
	}

	/**
	 * Handles a tools/call request. Override to provide custom dispatch
	 * (e.g. job-based execution with timeouts).
	 *
	 * <p>Called on a virtual thread — implementations may block.</p>
	 *
	 * @param paramsCell The JSON-RPC params (contains "name" and "arguments")
	 * @return JSON-RPC result (use {@link McpProtocol#toolSuccess} / {@link McpProtocol#toolError})
	 */
	protected AMap<AString, ACell> toolCall(ACell paramsCell) {
		if (!(paramsCell instanceof AMap<?, ?> params)) {
			return protocolError(-32602, "params must be an object");
		}

		AString toolNameCell = RT.ensureString(params.get(FIELD_NAME));
		if (toolNameCell == null) {
			return protocolError(-32602, "Tool name required");
		}
		String toolName = toolNameCell.toString();
		McpTool tool = tools.get(toolName);
		if (tool == null) {
			return protocolError(-32601, "Unknown tool: " + toolName);
		}

		AMap<AString, ACell> arguments = RT.castMap(params.get(FIELD_ARGUMENTS));
		if (arguments == null) {
			return protocolError(-32602, toolName + " requires arguments");
		}

		return tool.handle(arguments);
	}

	/**
	 * Lists prompts. The default lists the prompt registry.
	 */
	protected AMap<AString, ACell> listPrompts() {
		AVector<AMap<AString, ACell>> vec = Vectors.empty();
		for (McpPrompt prompt : prompts.values()) {
			vec = vec.conj(prompt.getMetadata());
		}
		return Maps.of("prompts", vec);
	}

	/**
	 * Handles a prompts/get request. The default renders a prompt from the registry.
	 *
	 * @param paramsCell The JSON-RPC params (contains "name" and optional "arguments")
	 * @return JSON-RPC result or error
	 */
	protected AMap<AString, ACell> promptGet(ACell paramsCell) {
		if (!(paramsCell instanceof AMap<?, ?> params)) {
			return protocolError(-32602, "params must be an object");
		}

		AString nameCell = RT.ensureString(params.get(FIELD_NAME));
		if (nameCell == null) return protocolError(-32602, "Prompt name required");

		McpPrompt prompt = prompts.get(nameCell.toString());
		if (prompt == null) return protocolError(-32601, "Unknown prompt: " + nameCell);

		AMap<AString, ACell> arguments = RT.castMap(params.get(FIELD_ARGUMENTS));
		if (arguments == null) arguments = Maps.empty();

		AVector<AMap<AString, ACell>> messages = prompt.render(arguments);
		return protocolResult(Maps.of(
			"description", prompt.getMetadata().get(Strings.create("description")),
			"messages", messages
		));
	}

	// ==================== Resources ====================

	/**
	 * Gets the resources to list, in a stable order. Override to supply them for each
	 * request; {@link #findResource} must find each one. The default gets the registry.
	 *
	 * @return Resources, not including the files of skills
	 */
	protected List<McpResource> resources() {
		return List.copyOf(resources.values());
	}

	/**
	 * Finds a resource to read, whether or not {@link #resources()} lists it. The default
	 * looks in the registry. Files of skills are found without this method.
	 *
	 * @param uri Resource URI, as the client gave it
	 * @return The resource, or null if there is none that the caller may read
	 */
	protected McpResource findResource(String uri) {
		return resources.get(uri);
	}

	/**
	 * Gets the resource templates to list. The default has none.
	 *
	 * @return Template definitions, each with {@code uriTemplate} and {@code name}
	 */
	protected List<AMap<AString, ACell>> resourceTemplates() {
		return List.of();
	}

	/** Resources, then the SKILL.md of each skill, which is also an ordinary resource. */
	private List<McpResource> listedResources() {
		List<McpResource> listed = new ArrayList<>(resources());
		if (skillsEnabled) {
			for (McpSkill skill : skills()) listed.add(skill.getSkillFile());
		}
		return listed;
	}

	private AMap<AString, ACell> resourceRead(ACell params) {
		AString uriCell = getUriParam(params);
		if (uriCell == null) return protocolError(ERROR_INVALID_PARAMS, "Resource uri required");
		String uri = uriCell.toString();
		McpResource resource = findResource(uri);
		if ((resource == null) && skillsEnabled) resource = findSkillFile(uri);
		if (resource == null) {
			return protocolError(ERROR_RESOURCE_NOT_FOUND, "Resource not found", Maps.of(FIELD_URI, uriCell));
		}
		return protocolResult(Maps.of("contents", Vectors.of(resource.toContents())));
	}

	private static AString getUriParam(ACell params) {
		return (params instanceof AMap<?, ?> map) ? RT.ensureString(map.get(FIELD_URI)) : null;
	}

	/** Answers with one page of a list. The cursor is the position of the page's first entry. */
	private static <T> AMap<AString, ACell> listPage(AString field, List<T> entries,
			Function<? super T, ? extends ACell> render, ACell params) {
		int start = 0;
		ACell cursor = (params instanceof AMap<?, ?> map) ? map.get(KEY_CURSOR) : null;
		if (cursor != null) {
			try {
				start = Integer.parseUnsignedInt(cursor.toString());
			} catch (NumberFormatException e) {
				start = -1;
			}
			if (start < 0) return protocolError(ERROR_INVALID_PARAMS, "Invalid cursor");
		}
		int end = (int) Math.min((long) start + PAGE_SIZE, entries.size());
		AVector<ACell> page = Vectors.empty();
		for (int i = start; i < end; i++) page = page.conj(render.apply(entries.get(i)));
		AMap<AString, ACell> result = Maps.of(field, page);
		if (end < entries.size()) result = result.assoc(Strings.create("nextCursor"), Strings.create(Integer.toString(end)));
		return protocolResult(result);
	}

	// ==================== Skills ====================

	/**
	 * Gets the skills to list, in a stable order. Override to supply them for each request.
	 * The default gets the registry.
	 *
	 * @return Skills
	 */
	protected List<McpSkill> skills() {
		return List.copyOf(skills.values());
	}

	/**
	 * Finds a skill, whether or not {@link #skills()} lists it. Also called to find the skill
	 * that a file being read belongs to. The default looks through {@link #skills()}.
	 *
	 * @param uri URI of the skill's {@code SKILL.md}, as the client gave it
	 * @return The skill, or null if there is none that the caller may use
	 */
	protected McpSkill findSkill(String uri) {
		for (McpSkill skill : skills()) {
			if (skill.getUri().equals(uri)) return skill;
		}
		return null;
	}

	private AMap<AString, ACell> skillGet(ACell params) {
		AString uri = getUriParam(params);
		if (uri == null) return protocolError(ERROR_INVALID_PARAMS, "Skill uri required");
		McpSkill skill = findSkill(uri.toString());
		if (skill == null) return protocolError(ERROR_INVALID_PARAMS, "Skill not found", Maps.of(FIELD_URI, uri));
		return protocolResult(Maps.of("skill", skill.toEntry()));
	}

	/** Finds a skill's file by looking for a skill in each directory above it, nearest first. */
	private McpResource findSkillFile(String uri) {
		int slash = uri.lastIndexOf('/');
		for (int depth = 0; (depth < MAX_SKILL_DEPTH) && (slash > 0); depth++) {
			McpSkill skill = findSkill(uri.substring(0, slash + 1) + McpSkill.SKILL_FILE);
			McpResource file = (skill == null) ? null : skill.getFile(uri);
			if (file != null) return file;
			slash = uri.lastIndexOf('/', slash - 1);
		}
		return null;
	}

	// ==================== Subscriptions ====================

	/**
	 * Sets the most {@code subscriptions/listen} streams that may be open at once, each of
	 * which holds a connection. Defaults to {@link #DEFAULT_MAX_SUBSCRIPTIONS}.
	 *
	 * @param max Limit; with 0 the server does not offer the method
	 */
	public void setMaxSubscriptions(int max) {
		if (max < 0) throw new IllegalArgumentException("Maximum subscriptions must not be negative");
		synchronized (subscriptions) {
			maxSubscriptions = max;
		}
	}

	/**
	 * Ends every {@code subscriptions/listen} stream, refuses new ones, and waits up to a few
	 * seconds for the streams to finish. Call before stopping the HTTP server, which would
	 * otherwise wait for them.
	 */
	public void closeSubscriptions() {
		List<SseConnection> open;
		synchronized (subscriptions) {
			subscriptionsClosed = true;
			open = List.copyOf(subscriptions);
		}
		// On threads of their own: closing one waits for a write to a slow client
		for (SseConnection connection : open) Thread.ofVirtual().start(connection::close);
		boolean interrupted = false;
		long deadline = System.nanoTime() + SUBSCRIPTION_CLOSE_TIMEOUT.toNanos();
		synchronized (subscriptions) {
			while (!subscriptions.isEmpty()) {
				long remaining = deadline - System.nanoTime();
				if (remaining <= 0) {
					log.warn("{} MCP subscription streams still open after close", subscriptions.size());
					break;
				}
				try {
					TimeUnit.NANOSECONDS.timedWait(subscriptions, remaining);
				} catch (InterruptedException e) {
					interrupted = true;
					break;
				}
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
	}

	/**
	 * Answers {@code subscriptions/listen}: acknowledges that no change notifications will be
	 * sent, since this server declares none, and holds the stream open until either side ends it.
	 */
	private void handleSubscription(Context ctx, AMap<?, ?> request) {
		ACell id = request.get(FIELD_ID);
		String accept = ctx.header("Accept");
		boolean offered;
		synchronized (subscriptions) {
			offered = maxSubscriptions > 0;
		}
		if (!offered || (accept == null) || !accept.contains("text/event-stream")) {
			// Nothing is lost without a stream, and this answer tells a client not to retry
			sendError(ctx, maybeAttachId(protocolError(ERROR_METHOD_NOT_FOUND,
				"subscriptions/listen is not available" + (offered ? " without text/event-stream" : "")), id));
			return;
		}
		if (!(((AMap<?, ?>) request.get(FIELD_PARAMS)).get(KEY_NOTIFICATIONS) instanceof AMap)) {
			sendError(ctx, maybeAttachId(protocolError(ERROR_INVALID_PARAMS, "notifications must be an object"), id));
			return;
		}

		try {
			HttpServletResponse res = ctx.res();
			PrintWriter writer = null;
			SseConnection connection = null;
			synchronized (subscriptions) {
				if (!subscriptionsClosed && (subscriptions.size() < maxSubscriptions)) {
					res.setContentType("text/event-stream");
					res.setCharacterEncoding("UTF-8");
					res.setHeader("Cache-Control", "no-cache");
					res.setHeader("X-Accel-Buffering", "no");
					writer = res.getWriter();
					connection = new SseConnection(writer);
					subscriptions.add(connection);
				}
			}
			if (connection == null) {
				ctx.status(503);
				sendResponse(ctx, maybeAttachId(protocolError(ERROR_INTERNAL, "Too many subscriptions, or shutting down"), id), false);
				return;
			}
			try {
				AMap<AString, ACell> meta = Maps.of(META_SUBSCRIPTION_ID, id);
				connection.sendEvent("message", JSON.print(Maps.of(
					"jsonrpc", "2.0",
					FIELD_METHOD, "notifications/subscriptions/acknowledged",
					FIELD_PARAMS, Maps.of(FIELD_META, meta, KEY_NOTIFICATIONS, EMPTY_MAP))).toString());
				while (!connection.awaitClosed(SSE_KEEPALIVE_MS, TimeUnit.MILLISECONDS)) {
					connection.sendComment("keepalive");
				}
				connection.close(); // Returns once nothing else is writing
				writer.write(formatSseEvent(completeResponse(request,
					maybeAttachId(protocolResult(Maps.of(FIELD_META, meta)), id))));
				writer.flush();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				connection.close();
				res.flushBuffer();
				synchronized (subscriptions) {
					subscriptions.remove(connection);
					subscriptions.notifyAll();
				}
			}
		} catch (IOException e) {
			log.debug("Subscription stream ended", e);
		}
	}

	// ==================== Notifications ====================

	/**
	 * Acts on one notification, alone or in a batch. It sends nothing: {@link #handlePost}
	 * answers the POST. The default acts on none. Called with
	 * {@link #getCurrentContext()} set.
	 *
	 * @param ctx Context of the POST
	 * @param notification The notification
	 */
	protected void handleNotification(Context ctx, AMap<?, ?> notification) {
		String method = getMethodName(notification);
		if (method == null) return;
		switch (method) {
			case "notifications/initialized", "notifications/cancelled" -> { /* acknowledged */ }
			default -> log.debug("Unrecognised MCP notification: {}", method);
		}
	}

	// ==================== Origin validation ====================

	/**
	 * Allowed Origins for MCP requests (#552), or null to allow all.
	 *
	 * <p>Public Convex peers allow all origins by design. Localhost-only and
	 * private deployments should restrict this set: the MCP spec requires
	 * Origin validation to prevent DNS-rebinding attacks, where a hostile web
	 * page resolves its own hostname to 127.0.0.1 and drives a local MCP
	 * server from the victim's browser.
	 */
	private volatile java.util.Set<String> allowedOrigins = null;

	/**
	 * Restricts MCP requests to the given Origins (#552). Requests carrying an
	 * Origin header not in this set are rejected with 403. Pass null to allow
	 * all origins (public peer default). Requests without an Origin header
	 * (non-browser clients) are always allowed.
	 *
	 * @param origins Exact Origin values to allow (e.g. "https://app.example.com"), or null for all
	 */
	public void setAllowedOrigins(java.util.Collection<String> origins) {
		this.allowedOrigins = (origins == null) ? null : java.util.Set.copyOf(origins);
	}

	/**
	 * @return The configured allowed Origins, or null if all origins are allowed
	 */
	public java.util.Set<String> getAllowedOrigins() {
		return allowedOrigins;
	}

	private void validateOrigin(Context ctx) {
		String origin = ctx.header("Origin");
		if (origin != null && !isOriginAllowed(origin)) {
			throw new io.javalin.http.ForbiddenResponse("Forbidden: invalid origin");
		}
	}

	/**
	 * Check if an Origin is allowed for MCP requests. Consults the configured
	 * allowed-origins set (#552); default (null set) allows all origins.
	 * Override for custom policies.
	 */
	protected boolean isOriginAllowed(String origin) {
		java.util.Set<String> allowed = allowedOrigins;
		return (allowed == null) || allowed.contains(origin);
	}

	// ==================== .well-known/mcp ====================

	void handleWellKnown(Context ctx) {
		String baseUrl = getExternalBaseUrl(ctx);
		AMap<AString, ACell> result = Maps.of(
			"mcp_version", "1.0",
			"server_url", baseUrl,
			"description", serverInfo.get(Strings.create("title")),
			"endpoint", Maps.of("path", routePath, "transport", "streamable-http")
		);
		ctx.contentType(ContentTypes.JSON);
		ctx.result(JSON.print(result).toString());
	}

	private String getExternalBaseUrl(Context ctx) {
		String proto = ctx.header("X-Forwarded-Proto");
		if (proto == null) proto = ctx.scheme();
		String host = HttpConnector.requestAuthority(ctx);
		return proto + "://" + host + routePath;
	}

	// ==================== Response helpers ====================

	/**
	 * Sends one response, as an SSE event when {@code useSSE}, otherwise as JSON.
	 *
	 * @param ctx Context of the POST
	 * @param response The response
	 * @param useSSE Whether to send it as an SSE event
	 */
	protected void sendResponse(Context ctx, ACell response, boolean useSSE) {
		if (useSSE) {
			McpProtocol.sendResponse(ctx, response, true);
		} else {
			ctx.contentType(ContentTypes.JSON);
			ctx.result(JSON.print(response).toString());
		}
	}
}
