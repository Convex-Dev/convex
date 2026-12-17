package convex.restapi.mcp;

import static convex.restapi.mcp.McpProtocol.*;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.api.ContentTypes;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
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

/**
 * Standalone MCP (Model Context Protocol) server with pluggable tool and prompt
 * registries. Any module can register tools by calling {@link #registerTool}.
 *
 * <p>Handles the generic MCP protocol: JSON-RPC dispatch for {@code initialize},
 * {@code ping}, {@code tools/list}, {@code tools/call}, {@code prompts/list},
 * {@code prompts/get}, plus origin validation and {@code .well-known/mcp}.</p>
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

	/** Latest MCP protocol version this server implements. */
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

	/** ThreadLocal to make the current Javalin Context available to tool handlers */
	static final ThreadLocal<Context> currentContext = new ThreadLocal<>();

	private AMap<AString, ACell> serverInfo;
	private final Map<String, McpTool> tools = new LinkedHashMap<>();
	private final Map<String, McpPrompt> prompts = new LinkedHashMap<>();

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
		}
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
	 * @param ctx Context of the POST
	 * @param request The request, which is not a notification
	 */
	protected void handleRequest(Context ctx, AMap<?, ?> request) {
		sendResponse(ctx, createResponse(request), acceptsEventStream(ctx));
	}

	protected AMap<AString, ACell> createResponse(AMap<?, ?> request) {
		ACell idCell = request.get(FIELD_ID);
		String method = getMethodName(request);

		if (method == null) {
			return maybeAttachId(protocolError(-32600, "Missing method"), idCell);
		}

		AMap<AString, ACell> result;
		try {
			result = switch (method) {
				case "initialize" -> {
					Context reqCtx = currentContext.get();
					if (reqCtx != null) {
						reqCtx.res().setHeader(HEADER_SESSION_ID, UUID.randomUUID().toString());
					}
					yield protocolResult(buildInitializeResult(request.get(FIELD_PARAMS)));
				}
				case "ping" -> protocolResult(EMPTY_MAP);
				case "notifications/initialized" -> protocolResult(EMPTY_MAP);
				case "tools/list" -> protocolResult(listTools());
				case "tools/call" -> toolCall(request.get(FIELD_PARAMS));
				case "prompts/list" -> protocolResult(listPrompts());
				case "prompts/get" -> promptGet(request.get(FIELD_PARAMS));
				default -> protocolError(-32601, "Method not found: " + method);
			};
		} catch (Exception ex) {
			log.warn("Error handling MCP request for method {}", method, ex);
			result = protocolError(-32603, "Internal error");
		}

		return maybeAttachId(result, idCell);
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
		AMap<AString, ACell> capabilities = Maps.of(
			"tools", EMPTY_MAP
		);
		if (!prompts.isEmpty()) {
			capabilities = capabilities.assoc(Strings.create("prompts"), EMPTY_MAP);
		}
		return Maps.of(
			"protocolVersion", negotiateProtocolVersion(params),
			"serverInfo", serverInfo,
			"capabilities", capabilities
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
