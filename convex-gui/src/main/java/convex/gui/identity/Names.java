package convex.gui.identity;

import convex.auth.did.DID;
import convex.auth.did.DIDKey;
import convex.core.data.AString;
import convex.core.data.AccountKey;

/**
 * The names known for one identity, ready to show: the user's own local name
 * for it, and the name the identity claims for itself. Either may be absent.
 * Each belongs to that exact DID, so an identity hosted by a key never takes
 * the key's names.
 *
 * @param local Local name, or null if the user has given none
 * @param claimed Claimed name, or null if none is known
 */
public record Names(String local, String claimed) {

	/** No names known */
	public static final Names NONE=new Names(null, null);

	/** Longest name shown, in characters, so a name cannot push the identifier out of view */
	public static final int MAX_NAME=32;

	/** Longest identifier shown in full; a longer one has its middle left out */
	static final int MAX_IDENTIFIER=32;

	/** Hex digits of a public key shown for a key, and for the key hosting an identity */
	private static final int KEY_DIGITS=16;
	private static final int HOST_KEY_DIGITS=8;

	/**
	 * Creates the names for an identity from text as stored or received
	 * @param local Local name as stored, or null
	 * @param claimed Claimed name as received, or null
	 * @return Names cleaned for display
	 */
	public static Names of(Object local, Object claimed) {
		String l=clean(local);
		String c=clean(claimed);
		return ((l==null)&&(c==null))?NONE:new Names(l, c);
	}

	/**
	 * Cleans a name for display. Control, direction and invisible characters,
	 * which could disguise a name, become spaces; the name is trimmed and cut to
	 * {@link #MAX_NAME} characters.
	 * @param name Name as stored or received, or null
	 * @return Name to show, or null if nothing is left
	 */
	public static String clean(Object name) {
		if (name==null) return null;
		String text=name.toString().replaceAll("\\p{C}+"," ").strip();
		if (text.isEmpty()) return null;
		if (text.codePointCount(0, text.length())<=MAX_NAME) return text;
		return text.substring(0, text.offsetByCodePoints(0, MAX_NAME-1)).stripTrailing()+"…";
	}

	/**
	 * Gets the short identifier of a DID. A key's is the start of its public
	 * key, as keys are shown on the network. An identity hosted by a key has the
	 * start of that key followed by the hosted part. Any other DID is shown
	 * itself. A long hosted part or DID has its middle left out.
	 * @param did Canonical base DID
	 * @return Short identifier
	 */
	public static String shortIdentifier(AString did) {
		String text=did.toString();
		AccountKey key=DIDKey.controllerKey(did);
		if (key==null) return middleOut(text);
		String hex=key.toChecksumHex();
		int root=(int)DID.forKey(key).count();
		if (text.length()==root) return "0x"+hex.substring(0, KEY_DIGITS)+"...";
		return "0x"+hex.substring(0, HOST_KEY_DIGITS)+"..."+middleOut(text.substring(root));
	}

	/** Leaves out the middle of text longer than {@link #MAX_IDENTIFIER} */
	private static String middleOut(String text) {
		if (text.length()<=MAX_IDENTIFIER) return text;
		int tail=12;
		return text.substring(0, MAX_IDENTIFIER-tail-3)+"..."+text.substring(text.length()-tail);
	}
}
