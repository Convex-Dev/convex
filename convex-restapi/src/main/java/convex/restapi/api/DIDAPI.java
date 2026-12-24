package convex.restapi.api;

import convex.auth.did.DIDConvex;
import convex.auth.did.DIDResolution;
import convex.core.data.Strings;
import convex.core.util.JSON;
import convex.restapi.RESTServer;
import convex.restapi.handler.HttpConnector;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.http.NotFoundResponse;

import java.util.HashMap;
import java.util.Map;

/**
 * DID API serving W3C DID documents for Convex accounts.
 *
 * Supports did:web resolution per the did:web method specification.
 * Three routes:
 * - /.well-known/did.json  — peer's own DID document
 * - /did/{id}/did.json     — account DID via prefix path (option A)
 * - /{id}/did.json         — account DID via suffix catch-all (option B)
 */
public class DIDAPI extends ABaseAPI {

	public DIDAPI(RESTServer restServer) {
		super(restServer);
	}

	@Override
	public void addRoutes(RoutesConfig routes) {
		routes.get("/.well-known/did.json", this::handlePeerDID);
		routes.get("/did/{identifier}/did.json", this::handleAccountDID);
		routes.get("/{identifier}/did.json", this::handleAccountDID);
	}

	/**
	 * Serve the peer's own DID document at /.well-known/did.json
	 */
	protected void handlePeerDID(Context ctx) {
		String did = getVenueDID(ctx);

		var doc = DIDConvex.peerDocument(Strings.create(did), server.getPeer().getPeerKey());

		ctx.contentType("application/json");
		ctx.result(JSON.toString(doc));
	}

	/**
	 * Serve a DID document for a specific account
	 */
	protected void handleAccountDID(Context ctx) {
		String identifier = ctx.pathParam("identifier");
		String did = getVenueDID(ctx) + ":" + identifier;
		DIDResolution resolution = DIDConvex.resolveWeb(server.getState(), identifier, Strings.create(did));
		if (resolution.isDeactivated()) {
			Map<String, Object> result = new HashMap<>();
			result.put("didResolutionMetadata", resolution.getResolutionMetadata());
			result.put("didDocument", null);
			result.put("didDocumentMetadata", resolution.getDocumentMetadata());
			ctx.status(HttpStatus.GONE);
			ctx.contentType("application/did-resolution");
			ctx.result(JSON.toString(result));
			return;
		}
		if (resolution.getDocument() == null) throw new NotFoundResponse("DID not found: " + identifier);
		ctx.contentType("application/json");
		ctx.result(JSON.toString(resolution.getDocument()));
	}

	/**
	 * Gets the host for did:web identifiers. Per the did:web method
	 * specification, a non-default port is percent-encoded (host%3Aport)
	 * since ":" is the path separator in did:web identifiers.
	 */
	static String getWebHost(Context ctx) {
		String host = HttpConnector.requestAuthority(ctx);
		int colon = host.indexOf(':');
		if (colon >= 0) {
			String port = host.substring(colon + 1);
			String name = host.substring(0, colon);
			host = ("80".equals(port) || "443".equals(port)) ? name : name + "%3A" + port;
		}
		return host;
	}

	/**
	 * Gets the venue identity. A configured base URL is the canonical source;
	 * request headers are retained only as a compatibility fallback for public
	 * DID discovery and are never used as an administrator-token audience.
	 */
	private String getVenueDID(Context ctx) {
		if (restServer.getVenueDID()!=null) return restServer.getVenueDID().toString();
		return "did:web:"+getWebHost(ctx);
	}
}
