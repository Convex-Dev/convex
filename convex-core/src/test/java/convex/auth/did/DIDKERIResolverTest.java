package convex.auth.did;

import static convex.auth.keri.KERIFixture.digest;
import static convex.auth.keri.KERIFixture.event;
import static convex.auth.keri.KERIFixture.key;
import static convex.auth.keri.KERIFixture.list;
import static convex.auth.keri.KERIFixture.signatures;
import static convex.auth.keri.KERIFixture.str;
import static convex.auth.keri.KERIFixture.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import convex.auth.keri.KELSource;
import convex.auth.keri.KERIFixture;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Vectors;
import convex.core.lang.RT;

public class DIDKERIResolverTest {

	static final AKeyPair[] S=KERIFixture.signers("ABCDEFGH01234567","psr",3);

	static final Blob SINGLE=inception("1",S[0]);
	static final Blob PAIR=inception("2",S[0],S[1]);

	static Blob inception(String kt, AKeyPair... keys) {
		Object[] k=new Object[keys.length];
		for (int i=0; i<keys.length; i++) k[i]=key(keys[i]);
		return event("t","icp","d",null,"i",null,"s","0","kt",kt,"k",list(k),"nt","1","n",list(digest(S[2])),
			"bt","0","b",list(),"c",list(),"a",list());
	}

	static AString prefix(Blob event) {
		String text=new String(event.getBytes(),StandardCharsets.US_ASCII);
		int start=text.indexOf("\"d\":\"")+5;
		return str(text.substring(start,start+44));
	}

	static AString did(Blob event) {
		return str("did:keri:"+prefix(event));
	}

	static final Blob SINGLE_KEL=stream(SINGLE,signatures(SINGLE,new AKeyPair[] {S[0]},0));
	static final Blob PAIR_KEL=stream(PAIR,signatures(PAIR,new AKeyPair[] {S[0],S[1]},0,1));

	/** A source holding the two logs above. */
	static final KELSource SOURCE=prefix -> CompletableFuture.completedFuture(
		prefix.equals(prefix(SINGLE))?SINGLE_KEL:prefix.equals(prefix(PAIR))?PAIR_KEL:null);

	@Test
	void resolvesASingleKeyIdentifier() {
		AString did=did(SINGLE);
		DIDResolution resolution=new DIDKERIResolver(SOURCE).resolve(did).join();
		assertNull(resolution.getErrorType(),resolution.getErrorDetail());
		AMap<AString,ACell> document=resolution.getDocument();
		assertEquals(did,document.get(DIDDocuments.ID));
		assertNull(DIDDocuments.problem(document));
		assertEquals(Vectors.of(S[0].getAccountKey()),DIDDocuments.authenticationKeys(document));
		AMap<AString,ACell> keyState=RT.ensureMap(resolution.getDocumentMetadata().get(str("keyState")));
		assertEquals(prefix(SINGLE),keyState.get(str("i")));
		assertEquals(str("0"),keyState.get(str("s")));
	}

	@Test
	void thresholdAboveOneGivesNoVerificationRelationships() {
		DIDResolution resolution=new DIDKERIResolver(SOURCE).resolve(did(PAIR)).join();
		assertNull(resolution.getErrorType(),resolution.getErrorDetail());
		AMap<AString,ACell> document=resolution.getDocument();
		assertNull(DIDDocuments.problem(document));
		assertEquals(2,RT.count(document.get(DIDDocuments.VERIFICATION_METHOD)));
		assertTrue(DIDDocuments.authenticationKeys(document).isEmpty());
		assertNull(document.get(DIDDocuments.AUTHENTICATION));
	}

	@Test
	void reportsResolutionErrors() {
		DIDKERIResolver resolver=new DIDKERIResolver(SOURCE);
		assertEquals(DIDResolution.INVALID_DID,resolver.resolve(str("did:keri:notaprefix")).join().getErrorType());
		assertEquals(DIDResolution.INVALID_DID,resolver.resolve(DID.forKey(S[0].getAccountKey())).join().getErrorType());
		assertEquals(DIDResolution.NOT_FOUND,resolver.resolve(str("did:keri:"+key(S[2]))).join().getErrorType());

		DIDKERIResolver wrong=new DIDKERIResolver(prefix -> CompletableFuture.completedFuture(PAIR_KEL));
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT,wrong.resolve(did(SINGLE)).join().getErrorType());

		DIDKERIResolver failing=new DIDKERIResolver(prefix -> CompletableFuture.failedFuture(new RuntimeException("down")));
		assertEquals(DIDResolution.INTERNAL_ERROR,failing.resolve(did(SINGLE)).join().getErrorType());
		DIDKERIResolver throwing=new DIDKERIResolver(prefix -> {throw new IllegalStateException("broken");});
		assertEquals(DIDResolution.INTERNAL_ERROR,throwing.resolve(did(SINGLE)).join().getErrorType());
	}

	@Test
	void deeplyNestedEventIsInvalid() {
		int depth=200000;
		String body="\",\"t\":\"icp\",\"a\":"+"[".repeat(depth)+"]".repeat(depth)+"}";
		int size="{\"v\":\"KERI10JSON000000_".length()+body.length();
		String text="{\"v\":\"KERI10JSON"+String.format("%06x",size)+"_"+body;
		Blob kel=Blob.wrap(text.getBytes(StandardCharsets.US_ASCII));
		DIDKERIResolver resolver=new DIDKERIResolver(prefix -> CompletableFuture.completedFuture(kel));
		assertEquals(DIDResolution.INVALID_DID_DOCUMENT,resolver.resolve(did(SINGLE)).join().getErrorType());
	}

	@Test
	void composesByMethod() {
		DIDResolver resolver=DIDResolver.byMethod(Map.of("key",DIDResolver.KEY,"keri",new DIDKERIResolver(SOURCE)));
		assertNull(resolver.resolve(did(SINGLE)).join().getErrorType());
		assertNull(resolver.resolve(DID.forKey(S[0].getAccountKey())).join().getErrorType());
	}
}
