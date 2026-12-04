package convex.auth.keri;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.exceptions.ParseException;
import convex.core.json.JSONReader;

/**
 * A KERI version 1 JSON message read from a CESR stream: its exact bytes and its fields.
 */
final class KERIMessage {

	static final AString V=Strings.intern("v");
	static final AString T=Strings.intern("t");
	static final AString D=Strings.intern("d");
	static final AString I=Strings.intern("i");

	/** Every version 1 JSON message starts with this, followed by its size. */
	private static final byte[] HEAD="{\"v\":\"KERI10JSON".getBytes(StandardCharsets.US_ASCII);
	/** Offset of the end of the version string. */
	private static final int VERSION_END=HEAD.length+7;

	/*
	 * A key event's first fields are v, t, d and i, in that order: the SAID check works on
	 * the bytes at these offsets.
	 */
	private static final byte[] T_FIELD="\",\"t\":\"".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] D_FIELD="\",\"d\":\"".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] I_FIELD="\",\"i\":\"".getBytes(StandardCharsets.US_ASCII);
	private static final int T_START=VERSION_END+T_FIELD.length;
	private static final int D_START=T_START+3+D_FIELD.length;
	private static final int I_START=D_START+44+I_FIELD.length;
	private static final int I_END=I_START+44;

	/** Nesting allowed in a message: KERI's own fields nest a few levels, and the JSON parser recurses per level. */
	private static final int MAX_DEPTH=32;

	final Blob raw;
	final AMap<AString,ACell> fields;

	private KERIMessage(Blob raw, AMap<AString,ACell> fields) {
		this.raw=raw;
		this.fields=fields;
	}

	/**
	 * Reads the message starting at {@code offset}, whose size its version string gives.
	 *
	 * @throws IllegalArgumentException if there is no well-formed version 1 JSON message there
	 */
	static KERIMessage read(Blob stream, long offset) {
		long remaining=stream.count()-offset;
		if (remaining<VERSION_END || !matches(stream,offset,HEAD)) {
			throw new IllegalArgumentException("No KERI version 1 JSON message at offset "+offset);
		}
		long size=0;
		for (int i=HEAD.length; i<HEAD.length+6; i++) {
			int digit=Character.digit(stream.byteAt(offset+i),16);
			if (digit<0 || Character.isUpperCase(stream.byteAt(offset+i))) {
				throw new IllegalArgumentException("Bad version string size at offset "+offset);
			}
			size=size*16+digit;
		}
		if (stream.byteAt(offset+VERSION_END-1)!='_') throw new IllegalArgumentException("Bad version string at offset "+offset);
		if (size<=VERSION_END || size>remaining) throw new IllegalArgumentException("Message size "+size+" out of range at offset "+offset);

		Blob raw=stream.slice(offset,offset+size);
		String text;
		try {
			text=StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(raw.getBytes())).toString();
		} catch (CharacterCodingException e) {
			throw new IllegalArgumentException("Message at offset "+offset+" is not UTF-8");
		}
		if (depth(text)>MAX_DEPTH) throw new IllegalArgumentException("Message at offset "+offset+" nests deeper than "+MAX_DEPTH);
		AMap<AString,ACell> fields;
		try {
			fields=JSONReader.readObject(text);
		} catch (ParseException e) {
			throw new IllegalArgumentException("Message at offset "+offset+" is not a JSON object: "+e.getMessage());
		}
		if (!slice(raw,HEAD.length-10,VERSION_END).equals(fields.get(V))) {
			throw new IllegalArgumentException("Version field is not first in message at offset "+offset);
		}
		return new KERIMessage(raw,fields);
	}

	/** @return the message type, or null if it has none */
	AString ilk() {
		return (fields.get(T) instanceof AString t)?t:null;
	}

	/**
	 * Computes the SAID of a key event, checking that its first fields are {@code v},
	 * {@code t}, {@code d} and {@code i} and that {@code d} and {@code i} are 44 characters.
	 *
	 * @param dummyPrefix true if {@code i} is also filled with {@code #}, for a self-addressing prefix
	 * @return Blake3-256 SAID
	 * @throws IllegalArgumentException if the event is not laid out so
	 */
	AString said(boolean dummyPrefix) {
		if (raw.count()<=I_END
				|| !matches(raw,VERSION_END,T_FIELD)
				|| !matches(raw,T_START+3,D_FIELD)
				|| !matches(raw,D_START+44,I_FIELD)
				|| raw.byteAt(I_END)!='"'
				|| !slice(raw,T_START,T_START+3).equals(fields.get(T))
				|| !slice(raw,D_START,D_START+44).equals(fields.get(D))
				|| !slice(raw,I_START,I_END).equals(fields.get(I))) {
			throw new IllegalArgumentException("Key event fields are not v, t, d, i in order");
		}
		byte[] bytes=raw.getBytes();
		fill(bytes,D_START,D_START+44);
		if (dummyPrefix) fill(bytes,I_START,I_END);
		return CESR.digest(Blob.wrap(bytes));
	}

	/** The greatest nesting of JSON arrays and objects in a text, outside strings. */
	private static int depth(String text) {
		int depth=0;
		int max=0;
		boolean inString=false;
		for (int i=0; i<text.length(); i++) {
			char c=text.charAt(i);
			if (inString) {
				if (c=='\\') i++;
				else if (c=='"') inString=false;
			} else if (c=='"') {
				inString=true;
			} else if (c=='[' || c=='{') {
				max=Math.max(max,++depth);
			} else if (c==']' || c=='}') {
				depth--;
			}
		}
		return max;
	}

	private static void fill(byte[] bytes, int start, int end) {
		for (int i=start; i<end; i++) bytes[i]='#';
	}

	private static AString slice(Blob blob, long start, long end) {
		return Strings.create(blob.slice(start,end));
	}

	static boolean matches(Blob blob, long offset, byte[] expected) {
		if (offset+expected.length>blob.count()) return false;
		for (int i=0; i<expected.length; i++) {
			if (blob.byteAt(offset+i)!=expected[i]) return false;
		}
		return true;
	}
}
