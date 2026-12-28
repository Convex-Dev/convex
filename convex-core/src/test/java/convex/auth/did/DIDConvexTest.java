package convex.auth.did;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.crypto.util.Multikey;
import convex.core.cvm.Context;
import convex.core.cvm.Migrations;
import convex.core.cvm.State;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.lang.Reader;
import convex.core.util.JSON;

class DIDConvexTest {

	private static final AKeyPair OWNER = AKeyPair.createSeeded(618);
	private static final State BASE_STATE = Migrations.applyAll(Init.createTestState(List.of(OWNER.getAccountKey())));
	private static final AString NAME = Strings.create("did:convex:id.1");

	@Test
	void onlyCanonicalDecimalIdentifiersSelectAnAccount() {
		var resolver = DIDKeyResolver.forState(BASE_STATE);
		assertEquals(OWNER.getAccountKey(), resolver.resolve(Strings.create("did:convex:11")));
		for (String id : List.of("011", "0x0b", "9223372036854775808", "id..one", "11#key")) {
			var did = Strings.create("did:convex:" + id);
			assertNull(resolver.resolve(did));
			assertNull(DIDConvex.resolve(BASE_STATE, did).getDocument());
			assertNull(resolveWeb(BASE_STATE, id, "did:web:example.com:" + id).getDocument());
		}
		// A hex-looking name follows CNS, including when its value differs from the hex address.
		Context c = eval(context(), "(*registry*/create (symbol \"0x0b\") #9 #6)");
		var doc = DIDConvex.resolve(c.getState(), Strings.create("did:convex:0x0b")).getDocument();
		assertTrue(DIDDocuments.authenticationKeys(doc).isEmpty());
		assertEquals(List.of("did:convex:9"), JSON.jsonMap(doc).get("alsoKnownAs"));
	}

	@Test
	void namedAccountFollowsCNSOnlyOnRefresh() {
		var name = Strings.create("did:convex:user.example");
		Context c = createName(context(), "user.example", "#11", "#6");
		var before = DIDKeyAuthorizer.forState(c.getState(), List.of(name));
		c = eval(c, "(*registry*/update 'user.example #9)");
		assertTrue(before.safeAuthorises(name, OWNER.getAccountKey()));
		assertFalse(DIDKeyAuthorizer.forState(c.getState(), List.of(name)).safeAuthorises(name, OWNER.getAccountKey()));
	}

	@Test
	void registryKeysHaveIndependentLifetimes() {
		AKeyPair device = AKeyPair.createSeeded(619);
		AKeyPair rotated = AKeyPair.createSeeded(620);
		String document = """
				{"verificationMethod":[{"id":"did:convex:id.1#device","type":"Multikey","controller":"did:convex:id.1",
				  "publicKeyMultibase":"%s"}],"authentication":["did:convex:id.1#device"],"alsoKnownAs":["%s"]}
				""".formatted(Multikey.encodePublicKey(device.getAccountKey()), DID.forKey(rotated.getAccountKey()));
		Context c = eval(context(), "(*registry*/create 'id nil *address* nil [@convex.did :ids])");
		assertEquals(DIDResolution.NOT_FOUND, DIDConvex.resolve(c.getState(), NAME).getErrorType());
		c = createRegistryRecord(c, document).context();
		c = eval(c, "(call @id.1 (authorise #{#11 #9}))");
		State first = c.getState();
		var web = resolveWeb(first, "id.1", "did:web:example.com:id.1");
		assertEquals(List.of(device.getAccountKey(), OWNER.getAccountKey()),
				DIDDocuments.authenticationKeys(web.getDocument()));
		assertFalse(DIDKeyAuthorizer.forState(first).safeAuthorises(NAME, OWNER.getAccountKey()));
		assertSigns(first, OWNER, true);
		assertSigns(first, device, true);
		assertSigns(first, rotated, false);
		var account = Init.GENESIS_ADDRESS;
		State next = first.putAccount(account, first.getAccount(account).withAccountKey(rotated.getAccountKey()));
		assertSigns(next, OWNER, false);
		assertSigns(next, rotated, true);
		assertSigns(next, device, true);

		// Removing a membership leaves an independent document grant for the same key intact.
		State both = first.putAccount(account, first.getAccount(account).withAccountKey(device.getAccountKey()));
		assertEquals(1, DIDDocuments.authenticationKeys(DIDConvex.resolve(both, NAME).getDocument()).count());
		c = eval(Context.create(both, Init.GOVERNANCE_ADDRESS), "(call @id.1 (authorise #{}))");
		assertSigns(c.getState(), device, true);
		assertSigns(c.getState(), OWNER, false);
		c = eval(c, "(call @id.1 (authorise #{#11}))");
		c = eval(c, "(call @id.1 (deactivate))");
		assertTrue(DIDConvex.resolve(c.getState(), NAME).isDeactivated());
		assertSigns(c.getState(), device, false);
	}

	@Test
	void accountGrantReusesAnExistingMultikeyWithoutExtendingItsLifetime() {
		String encoded = Multikey.encodePublicKey(OWNER.getAccountKey()).toString();
		String template = """
				{"verificationMethod":[{"id":"#%1$s","controller":"did:convex:id.1",
				  "type":"Multikey","publicKeyMultibase":"%2$s"}],"assertionMethod":["#%1$s"]}
				""";
		Context c = eval(context(), "(*registry*/create 'id nil *address* nil [@convex.did :ids])");
		c = createRegistryRecord(c, template.formatted(encoded, encoded)).context();
		assertSigns(c.getState(), OWNER, false);
		c = eval(c, "(call @id.1 (authorise #{#11}))");
		State state = c.getState();
		for (var result : List.of(DIDConvex.resolve(state, NAME), resolveWeb(state, "id.1", "did:web:example.com:id.1"))) {
			assertNull(result.getErrorType(), result::getErrorDetail);
			var doc = result.getDocument();
			assertEquals(1, RT.ensureVector(doc.get(DIDDocuments.VERIFICATION_METHOD)).count());
			assertEquals(List.of(OWNER.getAccountKey()), DIDDocuments.authenticationKeys(doc));
			assertEquals(List.of("#" + encoded), JSON.jsonMap(doc).get("assertionMethod"));
		}
		assertSigns(state, OWNER, true);
		c = eval(c, "(call @id.1 (authorise #{}))");
		assertSigns(c.getState(), OWNER, false);

		// A stored method with a different key must never receive the account's grant.
		var other = AKeyPair.createSeeded(619);
		String conflict = template.formatted(encoded, Multikey.encodePublicKey(other.getAccountKey()));
		c = eval(c, "(call @id.1 (update " + RT.print(Strings.create(conflict)) + "))");
		c = eval(c, "(call @id.1 (authorise #{#11}))");
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, DIDConvex.resolve(c.getState(), NAME).getErrorType());
		assertSigns(c.getState(), other, false);
	}

	@Test
	void webPresentationCannotHideDuplicateNativeServiceIds() {
		String stored = """
				{"service":[{"id":"#hub","type":"ConvexLatticeNode","serviceEndpoint":"tcp://localhost:19888"},
				            {"id":"did:convex:id.1#hub","type":"ConvexLatticeNode","serviceEndpoint":"tcp://localhost:19889"}]}
				""";
		Context c = eval(context(), "(*registry*/create 'id nil *address* nil [@convex.did :ids])");
		State state = createRegistryRecord(c, stored).context().getState();
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, DIDConvex.resolve(state, NAME).getErrorType());
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, resolveWeb(state, "id.1", "did:web:example.com:id.1").getErrorType());
	}

	@Test
	void duplicateMethodsAndUnrelatedControllersCannotAuthorise() {
		String method = """
				{"id":"#key","type":"Multikey","controller":"did:convex:other","publicKeyMultibase":"%s"}
				""".formatted(Multikey.encodePublicKey(OWNER.getAccountKey()));
		Context c = eval(context(), "(*registry*/create 'id nil *address* nil [@convex.did :ids])");
		c = createRegistryRecord(c, "{\"authentication\":[" + method + "]}").context();
		assertSigns(c.getState(), OWNER, false);
		String duplicate = "{\"authentication\":[" + method + "," + method + "]}";
		c = eval(c, "(call @id.1 (update " + RT.print(Strings.create(duplicate)) + "))");
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, DIDConvex.resolve(c.getState(), NAME).getErrorType());
		assertSigns(c.getState(), OWNER, false);
	}

	private static void assertSigns(State state, AKeyPair signer, boolean expected) {
		var names = List.of(NAME);
		Blob message = Blob.fromHex("aabbcc");
		var signature = Blob.wrap(signer.sign(message).getBytes());
		assertEquals(expected, DIDKeyAuthorizer.forState(state, names).safeAuthorises(NAME, signer.getAccountKey()));
		assertEquals(expected, DIDVerifier.forState(state, names).verifies(NAME, message, signature));
	}

	@Test
	void resolvesNumericAccountWithoutCNS() {
		String identifier = Long.toString(Init.GENESIS_ADDRESS.longValue());
		String did = "did:web:example.com:" + identifier;

		DIDResolution resolution = resolveWeb(BASE_STATE, identifier, did);

		assertNull(resolution.getErrorType());
		var document = JSON.jsonMap(resolution.getDocument());
		var metadata = JSON.jsonMap(resolution.getDocumentMetadata());
		assertEquals(did, document.get("id"));
		assertEquals(did, document.get("controller"));
		assertTrue(stringList(document.get("alsoKnownAs"))
				.contains("did:convex:" + Init.GENESIS_ADDRESS.longValue()));
		assertTrue(document.containsKey("verificationMethod"));
		assertTrue(document.containsKey("authentication"));
		assertTrue(metadata.isEmpty());
	}

	@Test
	void resolvesNamedAccountAndUsesCNSController() {
		Context context = context();
		context = createName(context, "convex.did-account-test",
				Init.GENESIS_ADDRESS.toString(), Init.ADMIN_ADDRESS.toString());
		String did = "did:web:example.com:convex.did-account-test";

		DIDResolution resolution = resolveWeb(
				context.getState(), "convex.did-account-test", did);

		assertNull(resolution.getErrorType());
		var document = JSON.jsonMap(resolution.getDocument());
		assertEquals(did, document.get("id"));
		assertEquals("did:convex:" + Init.ADMIN_ADDRESS.longValue(),
				document.get("controller"));

		// The account DID pins the account behind the name; the key is in the verification method only
		assertEquals(List.of("did:convex:" + Init.GENESIS_ADDRESS.longValue()),
				stringList(document.get("alsoKnownAs")));
		Map<?, ?> method = assertInstanceOf(Map.class,
				assertInstanceOf(List.class, document.get("verificationMethod")).get(0));
		assertEquals("Multikey", method.get("type"));
		AccountKey key = context.getState().getAccount(Init.GENESIS_ADDRESS).getAccountKey();
		assertEquals(Multikey.encodePublicKey(key).toString(), method.get("publicKeyMultibase"));
		assertEquals(did + "#" + method.get("publicKeyMultibase"), method.get("id"));
	}

	@Test
	void resolvesActorAccountWithoutInventingAKey() {
		Context context = context();
		context = createName(context, "convex.did-actor-test",
				Init.REGISTRY_ADDRESS.toString(), Init.ADMIN_ADDRESS.toString());

		DIDResolution resolution = resolveWeb(context.getState(),
				"convex.did-actor-test", "did:web:example.com:convex.did-actor-test");

		assertNull(resolution.getErrorType());
		var document = JSON.jsonMap(resolution.getDocument());
		assertFalse(document.containsKey("verificationMethod"));
		assertFalse(document.containsKey("authentication"));
		assertEquals(List.of("did:convex:" + Init.REGISTRY_ADDRESS.longValue()),
				document.get("alsoKnownAs"));
	}

	@Test
	void resolvesRegistryDocumentAndProtectsResolverOwnedFields() {
		String stored = """
				{
				  "@context": "https://example.com/custom-context",
				  "id": "did:example:wrong",
				  "controller": "did:example:wrong-controller",
				  "service": [{
				    "id": "#messages",
				    "type": "MessagingService",
				    "serviceEndpoint": "https://example.com/messages"
				  }]
				}
				""";
		RegistrySetup setup = createRegistryRecord(context(), stored);
		Context context = createName(setup.context(), "convex.did-registry-test",
				scopedDID(setup.id()), Init.ADMIN_ADDRESS.toString());
		String did = "did:web:example.com:convex.did-registry-test";

		DIDResolution resolution = resolveWeb(
				context.getState(), "convex.did-registry-test", did);

		assertNull(resolution.getErrorType());
		var document = JSON.jsonMap(resolution.getDocument());
		var metadata = JSON.jsonMap(resolution.getDocumentMetadata());
		assertEquals(did, document.get("id"));
		assertEquals("did:convex:" + Init.ADMIN_ADDRESS.longValue(),
				document.get("controller"));

		List<?> contexts = assertInstanceOf(List.class, document.get("@context"));
		assertEquals("https://www.w3.org/ns/did/v1", contexts.get(0));
		assertTrue(contexts.contains("https://example.com/custom-context"));

		List<?> services = assertInstanceOf(List.class, document.get("service"));
		Map<?, ?> service = assertInstanceOf(Map.class, services.get(0));
		assertEquals("https://example.com/messages", service.get("serviceEndpoint"));

		assertEquals(false, metadata.get("deactivated"));
		assertTrue(metadata.get("created").toString().endsWith("Z"));
		assertTrue(metadata.get("updated").toString().endsWith("Z"));
	}

	@Test
	void resolvesInitialEmptyRegistryDocument() {
		RegistrySetup setup = createRegistryRecord(context(), null);
		Context context = createName(setup.context(), "convex.did-empty-test",
				scopedDID(setup.id()), Init.ADMIN_ADDRESS.toString());
		String did = "did:web:example.com:convex.did-empty-test";

		DIDResolution resolution = resolveWeb(
				context.getState(), "convex.did-empty-test", did);

		assertNull(resolution.getErrorType());
		var document = JSON.jsonMap(resolution.getDocument());
		assertEquals("https://www.w3.org/ns/did/v1", document.get("@context"));
		assertEquals(did, document.get("id"));
		assertEquals("did:convex:" + Init.ADMIN_ADDRESS.longValue(),
				document.get("controller"));
	}

	@Test
	void reportsDeactivatedRegistryRecordWithMetadata() {
		RegistrySetup setup = createRegistryRecord(context(), "{}");
		Context context = eval(setup.context(),
				"(call @convex.did (deactivate " + setup.id() + "))");
		context = createName(context, "convex.did-deactivated-test",
				scopedDID(setup.id()), Init.ADMIN_ADDRESS.toString());

		DIDResolution resolution = resolveWeb(context.getState(),
				"convex.did-deactivated-test", "did:web:example.com:convex.did-deactivated-test");

		assertTrue(resolution.isDeactivated());
		var metadata = JSON.jsonMap(resolution.getDocumentMetadata());
		assertNull(resolution.getDocument());
		assertEquals(true, metadata.get("deactivated"));
		assertTrue(metadata.containsKey("created"));
		assertTrue(metadata.containsKey("updated"));
	}

	@Test
	void complexCNSControllerFallsBackToNamedDID() {
		RegistrySetup setup = createRegistryRecord(context(), "{}");
		String scoped = scopedDID(setup.id());
		Context context = createName(setup.context(), "convex.did-complex-controller-test",
				scoped, scoped);
		String did = "did:web:example.com:convex.did-complex-controller-test";

		DIDResolution resolution = resolveWeb(
				context.getState(), "convex.did-complex-controller-test", did);

		assertNull(resolution.getErrorType());
		var document = JSON.jsonMap(resolution.getDocument());
		assertEquals(did, document.get("controller"));
	}

	@Test
	void missingAndUnsupportedSubjectsFailClosed() {
		DIDResolution missing = resolveWeb(
				BASE_STATE, "convex.missing-did-test", "did:web:example.com:convex.missing-did-test");
		assertEquals(DIDResolution.NOT_FOUND, missing.getErrorType());

		Context context = createName(context(), "convex.did-invalid-value-test",
				RT.print(Strings.create("not a DID subject")).toString(), Init.ADMIN_ADDRESS.toString());
		DIDResolution invalidValue = resolveWeb(context.getState(),
				"convex.did-invalid-value-test", "did:web:example.com:convex.did-invalid-value-test");
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, invalidValue.getErrorType());

		context = createName(context, "convex.did-foreign-registry-test",
				"[" + Init.REGISTRY_ADDRESS + " 1]", Init.ADMIN_ADDRESS.toString());
		DIDResolution foreignRegistry = resolveWeb(context.getState(),
				"convex.did-foreign-registry-test", "did:web:example.com:convex.did-foreign-registry-test");
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, foreignRegistry.getErrorType());
	}

	@Test
	void malformedStoredDocumentFailsClosed() {
		RegistrySetup setup = createRegistryRecord(context(), "not JSON");
		Context context = createName(setup.context(), "convex.did-malformed-document-test",
				scopedDID(setup.id()), Init.ADMIN_ADDRESS.toString());

		DIDResolution resolution = resolveWeb(context.getState(),
				"convex.did-malformed-document-test",
				"did:web:example.com:convex.did-malformed-document-test");

		assertEquals(DIDResolution.INVALID_DID_DOCUMENT, resolution.getErrorType());
		assertNull(resolution.getDocument());
	}

	private static DIDResolution resolveWeb(State state, String identifier, String did) {
		return DIDConvex.resolveWeb(state, identifier, Strings.create(did));
	}

	private static Context context() {
		return Context.create(BASE_STATE, Init.GOVERNANCE_ADDRESS);
	}

	private static Context createName(Context context, String name, String value, String controller) {
		return eval(context, "(*registry*/create '" + name + " " + value + " " + controller + ")");
	}

	private static RegistrySetup createRegistryRecord(Context context, String storedDocument) {
		context = eval(context, "(call @convex.did (create))");
		CVMLong id = assertInstanceOf(CVMLong.class, context.getResult());

		if (storedDocument != null) {
			AString ddo = Strings.create(storedDocument);
			context = eval(context,
					"(call @convex.did (update " + id + " " + RT.print(ddo) + "))");
		}
		return new RegistrySetup(context, id);
	}

	private static String scopedDID(CVMLong id) {
		return "[@convex.did " + id + "]";
	}

	private static Context eval(Context context, String source) {
		Context result = context.eval(Reader.read(source));
		assertFalse(result.isExceptional(),
				() -> "Unexpected CVM error for " + source + ": " + result.getValue());
		return result;
	}

	@SuppressWarnings("unchecked")
	private static List<String> stringList(Object value) {
		return (List<String>) assertInstanceOf(List.class, value);
	}

	private record RegistrySetup(Context context, CVMLong id) {
	}
}
