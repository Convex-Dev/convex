package convex.auth.keri;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Strings;

/**
 * Builds KERI test data: signers derived as KERIpy's {@code Salter} derives them, and
 * version 1 JSON events with their SAIDs and signatures.
 */
public final class KERIFixture {

	private static final String DIGITS="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
	private static final String DUMMY="#".repeat(44);

	private KERIFixture() {}

	/**
	 * The signer KERIpy's {@code Salter(raw=salt).signer(path=path, temp=True)} gives:
	 * an Ed25519 seed stretched from the path by Argon2id with the minimum cost.
	 */
	public static AKeyPair signer(String salt, String path) {
		Argon2Parameters parameters=new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
			.withVersion(Argon2Parameters.ARGON2_VERSION_13)
			.withIterations(1)
			.withMemoryAsKB(8)
			.withParallelism(1)
			.withSalt(salt.getBytes(StandardCharsets.US_ASCII))
			.build();
		Argon2BytesGenerator generator=new Argon2BytesGenerator();
		generator.init(parameters);
		byte[] seed=new byte[32];
		generator.generateBytes(path.getBytes(StandardCharsets.US_ASCII),seed);
		return AKeyPair.create(Blob.wrap(seed));
	}

	/** The signers of {@code Salter(raw=salt).signers(count, path=path, temp=True)}. */
	public static AKeyPair[] signers(String salt, String path, int count) {
		AKeyPair[] result=new AKeyPair[count];
		for (int i=0; i<count; i++) result[i]=signer(salt,path+Integer.toHexString(i));
		return result;
	}

	/** A signer's transferable public key in CESR text. */
	public static AString key(AKeyPair signer) {
		return CESR.encodeKey(signer.getAccountKey(),true);
	}

	/** The next key digest committing to a signer's key. */
	public static AString digest(AKeyPair signer) {
		return CESR.digest(key(signer).toBlob());
	}

	/**
	 * A version 1 JSON event with fields in the given order after {@code v}. A null
	 * {@code d} is the event's SAID; a null {@code i} is too, for a self-addressing prefix.
	 * Values are strings or lists of strings.
	 */
	public static Blob event(Object... fields) {
		StringBuilder sb=new StringBuilder("{\"v\":\"KERI10JSON000000_\"");
		for (int i=0; i<fields.length; i+=2) {
			Object value=fields[i+1];
			if (value==null) value=DUMMY;
			sb.append(",\"").append(fields[i]).append("\":").append(json(value));
		}
		sb.append('}');
		String text=sb.toString();
		int size=text.getBytes(StandardCharsets.UTF_8).length;
		text=text.replace("KERI10JSON000000_","KERI10JSON"+String.format("%06x",size)+"_");
		if (text.contains(DUMMY)) {
			String said=CESR.digest(Blob.wrap(text.getBytes(StandardCharsets.UTF_8))).toString();
			text=text.replace(DUMMY,said);
		}
		return Blob.wrap(text.getBytes(StandardCharsets.UTF_8));
	}

	/** Controller signature attachments: {@code -A} with one indexed signature per signer, at the given indexes. */
	public static String signatures(Blob event, AKeyPair[] signers, int... indexes) {
		StringBuilder sb=new StringBuilder("-A").append(DIGITS.charAt(0)).append(DIGITS.charAt(indexes.length));
		for (int i=0; i<indexes.length; i++) sb.append(signature(event,signers[i],indexes[i],true));
		return sb.toString();
	}

	/** One indexed signature, code {@code A} if {@code both} (current and prior next index), else {@code B}. */
	public static String signature(Blob event, AKeyPair signer, int index, boolean both) {
		Blob sig=signer.sign(event).toFlatBlob();
		return CESR.encode((both?"A":"B")+DIGITS.charAt(index),sig).toString();
	}

	/** Concatenates events and attachments into a stream. */
	public static Blob stream(Object... parts) {
		StringBuilder sb=new StringBuilder();
		for (Object part:parts) {
			sb.append((part instanceof Blob b)?new String(b.getBytes(),StandardCharsets.UTF_8):part.toString());
		}
		return Blob.wrap(sb.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** Shorthand for a list of strings. */
	public static List<Object> list(Object... values) {
		return List.of(values);
	}

	private static String json(Object value) {
		if (value instanceof List<?> list) {
			StringBuilder sb=new StringBuilder("[");
			for (int i=0; i<list.size(); i++) {
				if (i>0) sb.append(',');
				sb.append(json(list.get(i)));
			}
			return sb.append(']').toString();
		}
		return "\""+value+"\"";
	}

	/** A string as a cell. */
	public static AString str(String s) {
		return Strings.create(s);
	}
}
