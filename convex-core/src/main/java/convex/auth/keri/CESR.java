package convex.auth.keri;

import java.util.Arrays;
import java.util.Base64;

import org.bouncycastle.crypto.digests.Blake3Digest;

import convex.core.data.ABlob;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Strings;

/**
 * Text-domain CESR encoding of the fixed-size KERI primitives Convex uses: Ed25519 keys and
 * signatures and Blake3-256 digests.
 *
 * @see <a href="https://trustoverip.github.io/kswg-cesr-specification/">CESR specification</a>
 */
public final class CESR {

	/** Ed25519 public key whose identifier can rotate keys. */
	public static final String ED25519="D";
	/** Ed25519 public key whose identifier cannot rotate keys. */
	public static final String ED25519N="B";
	/** Blake3-256 digest. */
	public static final String BLAKE3_256="E";
	/** Ed25519 signature. */
	public static final String ED25519_SIG="0B";
	/** Indexed Ed25519 signature by the key at the same index in the current and prior next key lists. */
	public static final String ED25519_IDX_SIG="A";
	/** Indexed Ed25519 signature by a current key only. */
	public static final String ED25519_CRT_SIG="B";

	private static final Base64.Encoder ENCODER=Base64.getUrlEncoder().withoutPadding();
	private static final Base64.Decoder DECODER=Base64.getUrlDecoder();
	private static final String DIGITS="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

	private CESR() {}

	/**
	 * Encodes a primitive whose code is as long as its raw value's pad, as every code of
	 * this class is.
	 *
	 * @param code derivation code
	 * @param raw raw value
	 * @return qualified Base64 text
	 * @throws IllegalArgumentException if the code length does not match the raw size
	 */
	public static AString encode(String code, Blob raw) {
		int size=(int)raw.count();
		int pad=pad(size);
		if (code.length()!=pad) throw new IllegalArgumentException("Code "+code+" does not fit a "+size+" byte value");
		byte[] padded=new byte[pad+size];
		raw.getBytes(padded,pad);
		return Strings.create(code+ENCODER.encodeToString(padded).substring(pad));
	}

	/**
	 * Decodes a primitive whose code, of {@code codeLength} characters, is as long as its raw
	 * value's pad.
	 *
	 * @param qb64 qualified Base64 text, starting with the code
	 * @param codeLength length of the code
	 * @param rawSize size of the raw value
	 * @return raw value
	 * @throws IllegalArgumentException if the text is not a canonical encoding of that size
	 */
	public static Blob decode(AString qb64, int codeLength, int rawSize) {
		int pad=pad(rawSize);
		if (codeLength!=pad) throw new IllegalArgumentException("A "+codeLength+" character code does not fit a "+rawSize+" byte value");
		String text=(qb64==null)?null:qb64.toString();
		if (text==null || text.length()!=(pad+rawSize)/3*4) {
			throw new IllegalArgumentException("Not a "+rawSize+" byte CESR primitive: "+qb64);
		}
		byte[] padded;
		try {
			padded=DECODER.decode("AA".substring(0,pad)+text.substring(pad));
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Not Base64 URL text: "+qb64);
		}
		for (int i=0; i<pad; i++) {
			if (padded[i]!=0) throw new IllegalArgumentException("Non-zero pad bits: "+qb64);
		}
		return Blob.wrap(Arrays.copyOfRange(padded,pad,padded.length));
	}

	/**
	 * Encodes an Ed25519 public key.
	 *
	 * @param key public key
	 * @param transferable true for code {@link #ED25519}, false for {@link #ED25519N}
	 * @return qualified Base64 text
	 */
	public static AString encodeKey(AccountKey key, boolean transferable) {
		return encode(transferable?ED25519:ED25519N,key.toFlatBlob());
	}

	/**
	 * Decodes an Ed25519 public key of either code.
	 *
	 * @param qb64 qualified Base64 text
	 * @return public key
	 * @throws IllegalArgumentException if the text is not an Ed25519 key
	 */
	public static AccountKey decodeKey(AString qb64) {
		if (!hasCode(qb64,ED25519) && !hasCode(qb64,ED25519N)) {
			throw new IllegalArgumentException("Not an Ed25519 key: "+qb64);
		}
		return AccountKey.create(decode(qb64,1,AccountKey.LENGTH));
	}

	/**
	 * The Blake3-256 digest of some bytes.
	 *
	 * @param data bytes to digest
	 * @return qualified Base64 text with code {@link #BLAKE3_256}
	 */
	public static AString digest(ABlob data) {
		Blake3Digest blake3=new Blake3Digest(256);
		byte[] bytes=data.getBytes();
		blake3.update(bytes,0,bytes.length);
		byte[] out=new byte[32];
		blake3.doFinal(out,0);
		return encode(BLAKE3_256,Blob.wrap(out));
	}

	/**
	 * Tests whether a value is text starting with a code.
	 *
	 * @param qb64 value, possibly null
	 * @param code derivation code
	 * @return true if {@code qb64} starts with {@code code}
	 */
	public static boolean hasCode(AString qb64, String code) {
		return qb64!=null && qb64.toString().startsWith(code);
	}

	/**
	 * The value of a Base64 URL digit.
	 *
	 * @param c digit
	 * @return value, 0 to 63
	 * @throws IllegalArgumentException if {@code c} is not a digit
	 */
	public static int digit(char c) {
		int value=DIGITS.indexOf(c);
		if (value<0) throw new IllegalArgumentException("Not a Base64 URL digit: "+c);
		return value;
	}

	private static int pad(int rawSize) {
		return (3-rawSize%3)%3;
	}
}
