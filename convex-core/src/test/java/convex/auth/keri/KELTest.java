package convex.auth.keri;

import static convex.auth.keri.KERIFixture.digest;
import static convex.auth.keri.KERIFixture.event;
import static convex.auth.keri.KERIFixture.key;
import static convex.auth.keri.KERIFixture.list;
import static convex.auth.keri.KERIFixture.signature;
import static convex.auth.keri.KERIFixture.signatures;
import static convex.auth.keri.KERIFixture.str;
import static convex.auth.keri.KERIFixture.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Vectors;

public class KELTest {

	/** Signers of KERIpy's {@code test_parser_v1_basic}. */
	static final AKeyPair[] S=KERIFixture.signers("ABCDEFGH01234567","psr",4);

	/** The inception event KERIpy's {@code test_parser_v1_basic} builds from signers 0 and 1. */
	static final String KERIPY_ICP="{\"v\":\"KERI10JSON00012b_\",\"t\":\"icp\",\"d\":\"EIcca2-uqsicYK7-q5gxlZXu"
		+"zOkqrNSL3JIaLflSOOgF\",\"i\":\"DNG2arBDtHK_JyHRAq-emRdC6UM-yIpCAeJIW"
		+"DiXp4Hx\",\"s\":\"0\",\"kt\":\"1\",\"k\":[\"DNG2arBDtHK_JyHRAq-emRdC6UM-yIpC"
		+"AeJIWDiXp4Hx\"],\"nt\":\"1\",\"n\":[\"EFXIx7URwmw7AVQTBcMxPXfOOJ2YYA1SJA"
		+"am69DXV8D2\"],\"bt\":\"0\",\"b\":[],\"c\":[],\"a\":[]}";
	static final Blob ICP=Blob.wrap(KERIPY_ICP.getBytes(StandardCharsets.US_ASCII));
	static final AString BASIC=str("DNG2arBDtHK_JyHRAq-emRdC6UM-yIpCAeJIWDiXp4Hx");

	/** A rotation of the basic identifier to signer 1, committing to signer 2. */
	static final Blob ROT=event("t","rot","d",null,"i",BASIC,"s","1","p","EIcca2-uqsicYK7-q5gxlZXuzOkqrNSL3JIaLflSOOgF",
		"kt","1","k",list(key(S[1])),"nt","1","n",list(digest(S[2])),"bt","0","br",list(),"ba",list(),"a",list());
	static final Blob IXN=event("t","ixn","d",null,"i",BASIC,"s","2","p",said(ROT),"a",list());

	static AString said(Blob event) {
		return (AString)KERIMessage.read(event,0).fields.get(KERIMessage.D);
	}

	/** A self-addressing inception event. */
	static Blob inception(String kt, AKeyPair[] keys, AKeyPair[] next, Object config) {
		Object[] k=new Object[keys.length];
		for (int i=0; i<keys.length; i++) k[i]=key(keys[i]);
		Object[] n=new Object[next.length];
		for (int i=0; i<next.length; i++) n[i]=digest(next[i]);
		return event("t","icp","d",null,"i",null,"s","0","kt",kt,"k",list(k),"nt",(next.length==0)?"0":"1","n",list(n),
			"bt","0","b",list(),"c",config,"a",list());
	}

	static AString prefix(Blob inception) {
		return said(inception);
	}

	@Test
	void signersMatchKERIpy() {
		AKeyPair signer=KERIFixture.signer("0123456789abcdef","01");
		assertEquals("AMPsqBZxWdtYpBhrWnKYitwFa77s902Q-nX3sPTzqs0R",CESR.encode("A",signer.getSeed()).toString());
		assertEquals("DFYFwZJOMNy3FknECL8tUaQZRBUyQ9xCv6F8ckG-UCrC",key(signer).toString());
		assertEquals(signer.getAccountKey(),CESR.decodeKey(key(signer)));
	}

	@Test
	void inceptionMatchesKERIpy() {
		assertEquals(0x12b,ICP.count());
		KERIMessage message=KERIMessage.read(ICP,0);
		assertEquals("EIcca2-uqsicYK7-q5gxlZXuzOkqrNSL3JIaLflSOOgF",message.said(false).toString());
		assertEquals(BASIC,key(S[0]));
		assertEquals("EFXIx7URwmw7AVQTBcMxPXfOOJ2YYA1SJAam69DXV8D2",digest(S[1]).toString());
	}

	/**
	 * KERIpy 1.1.44 {@code test_keyeventfuncs}: the self-addressing inception from the
	 * asserted key, next key digest and SAID, with the signature its receipt test attaches.
	 */
	@Test
	void validatesKERIpySelfAddressingInception() {
		AString prefix=str("EAKCxMOuoRzREVHsHCkLilBrUXTvyenBiuM2QtV8BB0C");
		Blob icp=event("t","icp","d",prefix,"i",prefix,"s","0","kt","1","k",list("DFs8BBx86uytIM0D2BhsE5rrqVIT8ef8mflpNceHo4XH"),
			"nt","1","n",list("EIf-ENw7PrM52w4H-S7NGU2qVIfraXVIlV9hEAaMHg7W"),"bt","0","b",list(),"c",list(),"a",list());
		assertEquals(0x12b,icp.count());
		String signature="-AABAAAPitVKfl6dG9dY4-7Ppg5tAANHsqEUptTfR05wLb0fbmKFt4DbZdBNjJaCDrEc7kAIqbLsCMCKf26-Onxz-DoP";
		KeyState state=KEL.validate(prefix,stream(icp,signature));
		assertEquals(prefix,state.digest());
		assertEquals(Vectors.of(str("EIf-ENw7PrM52w4H-S7NGU2qVIfraXVIlV9hEAaMHg7W")),state.nextDigests());
	}

	@Test
	void decodeRefusesNonCanonicalText() {
		AString key=key(S[0]);
		assertThrows(IllegalArgumentException.class,()->CESR.decodeKey(str("E"+key.toString().substring(1))));
		assertThrows(IllegalArgumentException.class,()->CESR.decodeKey(str(key.toString().substring(1))));
		// Non-zero pad bits: the second character carries two bits of the pad byte
		assertThrows(IllegalArgumentException.class,()->CESR.decodeKey(str("D_"+key.toString().substring(2))));
		assertThrows(IllegalArgumentException.class,()->CESR.decodeKey(str("D+"+key.toString().substring(2))));
	}

	@Test
	void validatesKERIpyInceptionThenRotationAndInteraction() {
		KeyState inception=KEL.validate(BASIC,stream(ICP,signatures(ICP,new AKeyPair[] {S[0]},0)));
		assertEquals(0,inception.sequence());
		assertEquals(Vectors.of(BASIC),inception.keys());
		assertEquals(Vectors.of(digest(S[1])),inception.nextDigests());
		assertTrue(inception.canRotate());

		KeyState state=KEL.validate(BASIC,stream(
			ICP,signatures(ICP,new AKeyPair[] {S[0]},0),
			ROT,signatures(ROT,new AKeyPair[] {S[1]},0),
			IXN,signatures(IXN,new AKeyPair[] {S[1]},0)));
		assertEquals(2,state.sequence());
		assertEquals(said(IXN),state.digest());
		assertEquals(Vectors.of(key(S[1])),state.keys());
		assertEquals(Vectors.of(S[1].getAccountKey()),state.signingKeys());
		assertEquals(Vectors.of(digest(S[2])),state.nextDigests());
		assertEquals(str("2"),state.toMap().get(str("s")));
	}

	@Test
	void refusesMissingOrWrongSignatures() {
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,ICP));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,signatures(ICP,new AKeyPair[] {S[1]},0))));
		// A signature by a key at an index the event does not have
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,signatures(ICP,new AKeyPair[] {S[0]},1))));
	}

	@Test
	void refusesAnEventWhoseSAIDDoesNotMatch() {
		Blob tampered=Blob.wrap(KERIPY_ICP.replace("EFXIx7","EFXIx8").getBytes(StandardCharsets.US_ASCII));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(tampered,signatures(tampered,new AKeyPair[] {S[0]},0))));
	}

	@Test
	void rotationMustRevealCommittedKeys() {
		String icp=signatures(ICP,new AKeyPair[] {S[0]},0);
		Blob uncommitted=event("t","rot","d",null,"i",BASIC,"s","1","p",said(ICP),
			"kt","1","k",list(key(S[3])),"nt","1","n",list(digest(S[2])),"bt","0","br",list(),"ba",list(),"a",list());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,icp,uncommitted,signatures(uncommitted,new AKeyPair[] {S[3]},0))));
		// A current-only signature reveals no committed key
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,icp,ROT,"-AAB"+signature(ROT,S[1],0,false))));
	}

	@Test
	void refusesEventsOutOfOrderOrDuplicitous() {
		String icp=signatures(ICP,new AKeyPair[] {S[0]},0);
		Blob late=event("t","ixn","d",null,"i",BASIC,"s","2","p",said(ICP),"a",list());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,icp,late,signatures(late,new AKeyPair[] {S[0]},0))));

		Blob first=event("t","ixn","d",null,"i",BASIC,"s","1","p",said(ICP),"a",list());
		Blob second=event("t","ixn","d",null,"i",BASIC,"s","1","p",said(ICP),"a",list("x"));
		String sigs1=signatures(first,new AKeyPair[] {S[0]},0);
		assertEquals(1,KEL.validate(BASIC,stream(ICP,icp,first,sigs1,ICP,icp,first,sigs1)).sequence());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,icp,first,sigs1,second,signatures(second,new AKeyPair[] {S[0]},0))));
	}

	@Test
	void selfAddressingInceptionWithThresholds() {
		Blob single=inception("1",new AKeyPair[] {S[0]},new AKeyPair[] {S[1]},list());
		AString prefix=prefix(single);
		assertTrue(CESR.hasCode(prefix,CESR.BLAKE3_256));
		assertEquals(prefix,KEL.validate(prefix,stream(single,signatures(single,new AKeyPair[] {S[0]},0))).prefix());

		Blob pair=inception("2",new AKeyPair[] {S[0],S[1]},new AKeyPair[] {S[2]},list());
		AString pairPrefix=prefix(pair);
		KeyState state=KEL.validate(pairPrefix,stream(pair,signatures(pair,new AKeyPair[] {S[0],S[1]},0,1)));
		assertEquals(2,state.threshold());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(pairPrefix,stream(pair,signatures(pair,new AKeyPair[] {S[0]},0))));
		// The same signature twice counts once
		assertThrows(IllegalArgumentException.class,()->KEL.validate(pairPrefix,stream(pair,signatures(pair,new AKeyPair[] {S[0],S[0]},0,0))));
	}

	@Test
	void establishmentOnlyRefusesInteraction() {
		Blob icp=inception("1",new AKeyPair[] {S[0]},new AKeyPair[] {S[1]},list("EO"));
		AString prefix=prefix(icp);
		KeyState state=KEL.validate(prefix,stream(icp,signatures(icp,new AKeyPair[] {S[0]},0)));
		assertTrue(state.isEstablishmentOnly());
		Blob ixn=event("t","ixn","d",null,"i",prefix,"s","1","p",prefix,"a",list());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(prefix,stream(icp,signatures(icp,new AKeyPair[] {S[0]},0),ixn,signatures(ixn,new AKeyPair[] {S[0]},0))));
	}

	@Test
	void nonTransferableIdentifiersCannotRotate() {
		AString nonTransferable=CESR.encodeKey(S[0].getAccountKey(),false);
		Blob icp=event("t","icp","d",null,"i",nonTransferable,"s","0","kt","1","k",list(nonTransferable),"nt","0","n",list(),
			"bt","0","b",list(),"c",list(),"a",list());
		KeyState state=KEL.validate(nonTransferable,stream(icp,signatures(icp,new AKeyPair[] {S[0]},0)));
		assertFalse(state.canRotate());

		Blob committed=event("t","icp","d",null,"i",nonTransferable,"s","0","kt","1","k",list(nonTransferable),"nt","1","n",list(digest(S[1])),
			"bt","0","b",list(),"c",list(),"a",list());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(nonTransferable,stream(committed,signatures(committed,new AKeyPair[] {S[0]},0))));
	}

	@Test
	void refusesUnsupportedFeatures() {
		Blob weighted=event("t","icp","d",null,"i",null,"s","0","kt",list("1/2","1/2"),"k",list(key(S[0]),key(S[1])),"nt","1","n",list(digest(S[2])),
			"bt","0","b",list(),"c",list(),"a",list());
		assertThrows(IllegalArgumentException.class,()->KEL.validate(prefix(weighted),stream(weighted,signatures(weighted,new AKeyPair[] {S[0],S[1]},0,1))));

		Blob delegated=event("t","dip","d",null,"i",null,"s","0","kt","1","k",list(key(S[0])),"nt","1","n",list(digest(S[1])),
			"bt","0","b",list(),"c",list(),"a",list(),"di",BASIC);
		assertThrows(IllegalArgumentException.class,()->KEL.validate(prefix(delegated),stream(delegated,signatures(delegated,new AKeyPair[] {S[0]},0))));
	}

	@Test
	void skipsOtherIdentifiersAndAttachmentsThatAreNotSignatures() {
		Blob ours=inception("1",new AKeyPair[] {S[2]},new AKeyPair[] {S[3]},list());
		AString prefix=prefix(ours);
		String sigs=signatures(ours,new AKeyPair[] {S[2]},0);
		String firstSeen="-EAB"+"0A"+"A".repeat(22)+"1AAG"+"A".repeat(32);
		String group=sigs+firstSeen;
		String counter="-V"+"A"+"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".charAt(group.length()/4);
		KeyState state=KEL.validate(prefix,stream("-_AAABAA",ICP,signatures(ICP,new AKeyPair[] {S[0]},0),ours,counter,group));
		assertEquals(prefix,state.prefix());

		assertThrows(IllegalArgumentException.class,()->KEL.validate(prefix,stream(ICP,signatures(ICP,new AKeyPair[] {S[0]},0))));
	}

	@Test
	void refusesMalformedStreams() {
		String sigs=signatures(ICP,new AKeyPair[] {S[0]},0);
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,sigs,"junk")));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,sigs.substring(0,50))));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(KERIPY_ICP.substring(0,200))));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(KERIPY_ICP.replace("00012b","00012c"),sigs)));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,stream(ICP,"-ZAB",sigs)));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,Blob.EMPTY));
	}

	@Test
	void refusesDeepNestingBeforeParsing() {
		int depth=200000;
		Blob deep=event("t","icp","d",null,"i",BASIC,"s","0","a",List.of());
		String text=new String(deep.getBytes(),StandardCharsets.US_ASCII);
		String nested=text.replace("\"a\":[]","\"a\":"+"[".repeat(depth)+"]".repeat(depth));
		nested=nested.replaceFirst("KERI10JSON[0-9a-f]{6}_","KERI10JSON"+String.format("%06x",nested.length())+"_");
		Blob kel=Blob.wrap(nested.getBytes(StandardCharsets.US_ASCII));
		assertThrows(IllegalArgumentException.class,()->KEL.validate(BASIC,kel));
	}
}
