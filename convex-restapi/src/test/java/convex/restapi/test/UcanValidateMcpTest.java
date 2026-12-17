package convex.restapi.test;

import static convex.restapi.test.McpAssertions.expectError;
import static convex.restapi.test.McpAssertions.expectResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Format;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;

/**
 * Tests for the read-only ucanValidate MCP tool (#553).
 */
public class UcanValidateMcpTest extends ARESTTest {

	private static final String MCP_PATH = HOST_PATH + "/mcp";

	private static final AKeyPair ROOT_KP = AKeyPair.createSeeded(8101);
	private static final AKeyPair DELEGATE_KP = AKeyPair.createSeeded(8102);
	private static final AKeyPair LEAF_KP = AKeyPair.createSeeded(8103);

	private static final long NOW = 1_800_000_000L;
	private static final long FUTURE = NOW + 3600;

	@Test
	public void testValidateValidJWTAndCapability() throws IOException, InterruptedException {
		AString resource = Strings.create(UCAN.toDIDKey(ROOT_KP.getAccountKey()) + "/w/notes");
		AVector<ACell> att = Vectors.of(Capability.create(resource, Strings.create("dlfs/write")));
		AString jwt = UCAN.createJWT(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, att, null);

		AMap<AString, ACell> result = expectResult(callUcanValidate(Maps.of(
			"token", jwt,
			"resource", resource,
			"ability", Strings.create("dlfs/write"),
			"now", CVMLong.create(NOW)
		)));

		assertEquals(CVMBool.TRUE, result.get(Strings.create("valid")));
		assertEquals(CVMBool.TRUE, result.get(Strings.create("authorized")));
		assertEquals(UCAN.toDIDKey(ROOT_KP.getAccountKey()), result.get(UCAN.ISS));
		assertEquals(UCAN.toDIDKey(DELEGATE_KP.getAccountKey()), result.get(UCAN.AUD));
		assertEquals(CVMLong.create(FUTURE), result.get(UCAN.EXP));
		assertEquals(CVMLong.create(0), result.get(Strings.create("proofs")));
	}

	@Test
	public void testValidateNativeMapAndCad3Hex() throws IOException, InterruptedException {
		AString resource = Strings.create(UCAN.toDIDKey(ROOT_KP.getAccountKey()) + "/w/docs");
		AVector<ACell> att = Vectors.of(Capability.create(resource, Strings.create("dlfs/read")));
		UCAN token = UCAN.create(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, null, att, null);
		AMap<AString, ACell> tokenMap = token.toMap();
		Blob cad3 = Format.encodeMultiCell(tokenMap, true);

		// Native token map (as returned by signingDelegate)
		AMap<AString, ACell> mapResult = expectResult(callUcanValidate(Maps.of(
			"token", tokenMap,
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.TRUE, mapResult.get(Strings.create("valid")));
		assertEquals(UCAN.toDIDKey(ROOT_KP.getAccountKey()), mapResult.get(UCAN.ISS));

		// CAD3 hex string (as returned by signingDelegate)
		AMap<AString, ACell> cad3Result = expectResult(callUcanValidate(Maps.of(
			"token", Strings.create(cad3.toString()),
			"resource", resource,
			"ability", Strings.create("dlfs/read"),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.TRUE, cad3Result.get(Strings.create("valid")));
		assertEquals(CVMBool.TRUE, cad3Result.get(Strings.create("authorized")));
	}

	@Test
	public void testValidateDelegationChainAttenuation() throws IOException, InterruptedException {
		AString rootDID = UCAN.toDIDKey(ROOT_KP.getAccountKey());
		AString broadResource = Strings.create(rootDID + "/w/shared");
		AString narrowResource = Strings.create(rootDID + "/w/shared/sub");

		// Root grants read on /w/shared to DELEGATE (JWT chain)
		AVector<ACell> rootAtt = Vectors.of(Capability.create(broadResource, Strings.create("dlfs/read")));
		AString rootJwt = UCAN.createJWT(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, rootAtt, null);

		// DELEGATE narrows to /w/shared/sub and also attempts to escalate to dlfs/write
		AVector<ACell> childAtt = Vectors.of(
			Capability.create(narrowResource, Strings.create("dlfs/read")),
			Capability.create(narrowResource, Strings.create("dlfs/write"))
		);
		AString childJwt = UCAN.createJWT(DELEGATE_KP, LEAF_KP.getAccountKey(), FUTURE - 60,
			childAtt, Vectors.of(rootJwt));

		// Narrowed read is authorised
		AMap<AString, ACell> readResult = expectResult(callUcanValidate(Maps.of(
			"token", childJwt,
			"resource", narrowResource,
			"ability", Strings.create("dlfs/read"),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.TRUE, readResult.get(Strings.create("valid")));
		assertEquals(CVMBool.TRUE, readResult.get(Strings.create("authorized")));
		assertEquals(CVMLong.create(1), readResult.get(Strings.create("proofs")));

		// Escalated write is valid at integrity layer, but NOT authorised
		AMap<AString, ACell> writeResult = expectResult(callUcanValidate(Maps.of(
			"token", childJwt,
			"resource", narrowResource,
			"ability", Strings.create("dlfs/write"),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.TRUE, writeResult.get(Strings.create("valid")));
		assertEquals(CVMBool.FALSE, writeResult.get(Strings.create("authorized")));
		assertNotNull(writeResult.get(Strings.create("reason")));

		// Also verify native CAD3 chain round-trip (preserves nested Blob signatures)
		UCAN rootToken = UCAN.create(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, null, rootAtt, null);
		UCAN childToken = UCAN.create(DELEGATE_KP, LEAF_KP.getAccountKey(), FUTURE - 60, null,
			childAtt, Vectors.of(rootToken.toMap()));
		AMap<AString, ACell> cad3Chain = expectResult(callUcanValidate(Maps.of(
			"token", Strings.create(Format.encodeMultiCell(childToken.toMap(), true).toString()),
			"resource", narrowResource,
			"ability", Strings.create("dlfs/read"),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.TRUE, cad3Chain.get(Strings.create("valid")));
		assertEquals(CVMBool.TRUE, cad3Chain.get(Strings.create("authorized")));
	}

	@Test
	public void authorizationRequiresOneCompletePathWithoutCaveats() throws Exception {
		AString resource=Strings.create(UCAN.toDIDKey(ROOT_KP.getAccountKey())+"/w/notes");
		AString read=Strings.create("dlfs/read");
		var grant=Capability.create(resource,read);
		var limited=grant.assoc(Capability.NB,Maps.of("max_items",1));
		var parent=UCAN.createJWT(ROOT_KP,DELEGATE_KP.getAccountKey(),FUTURE,Vectors.of(limited),null);
		var unrestricted=UCAN.createJWT(ROOT_KP,DELEGATE_KP.getAccountKey(),FUTURE,Vectors.of(grant),null);
		var inherited=UCAN.createJWT(DELEGATE_KP,LEAF_KP.getAccountKey(),FUTURE,Vectors.of(grant),Vectors.of(parent));
		var alternative=UCAN.createJWT(DELEGATE_KP,LEAF_KP.getAccountKey(),FUTURE,Vectors.of(grant),Vectors.of(parent,unrestricted));
		AMap<AString,ACell> request=Maps.of("resource",resource,"ability",read,"now",NOW);
		for (var token:java.util.List.of(parent,inherited)) {
			var result=expectResult(callUcanValidate(request.assoc(Strings.create("token"),token)));
			assertEquals(CVMBool.TRUE,result.get(Strings.create("valid")));
			assertEquals(CVMBool.FALSE,result.get(Strings.create("authorized")));
			assertTrue(result.get(Strings.create("reason")).toString().contains("caveat"));
		}
		var allowed=expectResult(callUcanValidate(request.assoc(Strings.create("token"),alternative)));
		assertEquals(CVMBool.TRUE,allowed.get(Strings.create("authorized")));
	}

	@Test
	public void testExpiredAndNotBeforeRejected() throws IOException, InterruptedException {
		UCAN token = UCAN.create(ROOT_KP, DELEGATE_KP.getAccountKey(), NOW + 100, NOW + 50, null, null);

		// Before nbf -> invalid
		AMap<AString, ACell> early = expectResult(callUcanValidate(Maps.of(
			"token", token.toMap(),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.FALSE, early.get(Strings.create("valid")));

		// Within [nbf, exp) -> valid
		AMap<AString, ACell> active = expectResult(callUcanValidate(Maps.of(
			"token", token.toMap(),
			"now", CVMLong.create(NOW + 60)
		)));
		assertEquals(CVMBool.TRUE, active.get(Strings.create("valid")));

		// At/after exp -> invalid
		AMap<AString, ACell> expired = expectResult(callUcanValidate(Maps.of(
			"token", token.toMap(),
			"now", CVMLong.create(NOW + 100)
		)));
		assertEquals(CVMBool.FALSE, expired.get(Strings.create("valid")));
	}

	@Test
	public void testTamperedSignatureAndBrokenChainRejected() throws IOException, InterruptedException {
		AString jwt = UCAN.createJWT(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, null, null);
		String raw = jwt.toString();
		String tampered = raw.substring(0, raw.length() - 2) + (raw.endsWith("AA") ? "BB" : "AA");

		AMap<AString, ACell> tamperedResult = expectResult(callUcanValidate(Maps.of(
			"token", Strings.create(tampered),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.FALSE, tamperedResult.get(Strings.create("valid")));

		// Broken chain: root audience is DELEGATE, but child issuer is LEAF (not DELEGATE)
		UCAN rootToken = UCAN.create(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, null, null, null);
		UCAN brokenChild = UCAN.create(LEAF_KP, ROOT_KP.getAccountKey(), FUTURE - 10, null,
			null, Vectors.of(rootToken.toMap()));

		AMap<AString, ACell> brokenResult = expectResult(callUcanValidate(Maps.of(
			"token", brokenChild.toMap(),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.FALSE, brokenResult.get(Strings.create("valid")));
	}

	@Test
	public void testAudienceCheckAndArgumentErrors() throws IOException, InterruptedException {
		UCAN token = UCAN.create(ROOT_KP, DELEGATE_KP.getAccountKey(), FUTURE, null, null, null);

		// Matching audience (hex key form)
		AMap<AString, ACell> match = expectResult(callUcanValidate(Maps.of(
			"token", token.toMap(),
			"audience", Strings.create(DELEGATE_KP.getAccountKey().toString()),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.TRUE, match.get(Strings.create("valid")));

		// Mismatched audience
		AMap<AString, ACell> mismatch = expectResult(callUcanValidate(Maps.of(
			"token", token.toMap(),
			"audience", UCAN.toDIDKey(LEAF_KP.getAccountKey()),
			"now", CVMLong.create(NOW)
		)));
		assertEquals(CVMBool.FALSE, mismatch.get(Strings.create("valid")));
		assertNotNull(mismatch.get(Strings.create("reason")));

		// Resource without ability -> tool error
		AMap<AString, ACell> errResult = expectError(callUcanValidate(Maps.of(
			"token", token.toMap(),
			"resource", Strings.create("did:key:z6Mk/w/a")
		)));
		assertTrue(errResult.toString().contains("ability"), "Expected error mentioning ability, got: " + errResult);

		// Garbage string -> valid: false (not an internal error)
		AMap<AString, ACell> garbage = expectResult(callUcanValidate(Maps.of(
			"token", Strings.create("not-a-valid-token")
		)));
		assertFalse(CVMBool.TRUE.equals(garbage.get(Strings.create("valid"))));
	}

	private AMap<AString, ACell> callUcanValidate(AMap<AString, ACell> args)
			throws IOException, InterruptedException {
		AMap<AString, ACell> body = Maps.of(
			"jsonrpc", "2.0",
			"id", CVMLong.create(1),
			"method", "tools/call",
			"params", Maps.of(
				"name", "ucanValidate",
				"arguments", args
			)
		);
		HttpRequest request = HttpRequest.newBuilder()
			.uri(URI.create(MCP_PATH))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(JSON.toString(body)))
			.build();
		HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, response.statusCode());
		return RT.castMap(JSON.parse(response.body()));
	}
}
