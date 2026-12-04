package convex.auth.keri;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;

/**
 * The key state of a KERI identifier after the last event of its validated key event log.
 * Keys, digests and witnesses are in CESR text.
 *
 * @param prefix identifier prefix
 * @param sequence sequence number of the last event
 * @param digest SAID of the last event
 * @param keys current signing keys
 * @param threshold number of current keys that must sign
 * @param nextDigests digests of the next signing keys; empty if the keys cannot rotate
 * @param nextThreshold number of next keys that must sign a rotation
 * @param witnesses current witness prefixes
 * @param witnessThreshold number of witnesses that must receipt an event
 * @param config configuration traits, such as {@code EO}
 */
public record KeyState(AString prefix, long sequence, AString digest,
		AVector<AString> keys, long threshold,
		AVector<AString> nextDigests, long nextThreshold,
		AVector<AString> witnesses, long witnessThreshold,
		AVector<AString> config) {

	private static final AString ESTABLISHMENT_ONLY=Strings.intern("EO");

	private static final AString I=Strings.intern("i");
	private static final AString S=Strings.intern("s");
	private static final AString D=Strings.intern("d");
	private static final AString KT=Strings.intern("kt");
	private static final AString K=Strings.intern("k");
	private static final AString NT=Strings.intern("nt");
	private static final AString N=Strings.intern("n");
	private static final AString BT=Strings.intern("bt");
	private static final AString B=Strings.intern("b");
	private static final AString C=Strings.intern("c");

	/** @return true if the identifier accepts only establishment events */
	public boolean isEstablishmentOnly() {
		return config.contains(ESTABLISHMENT_ONLY);
	}

	/** @return true if the identifier's keys can rotate */
	public boolean canRotate() {
		return nextDigests.count()>0;
	}

	/** @return the current signing keys as Ed25519 public keys */
	public AVector<AccountKey> signingKeys() {
		AVector<AccountKey> result=Vectors.empty();
		for (AString key:keys) result=result.conj(CESR.decodeKey(key));
		return result;
	}

	/**
	 * The key state in KERI's field names, with numbers as lower-case hex: {@code i},
	 * {@code s}, {@code d}, {@code kt}, {@code k}, {@code nt}, {@code n}, {@code bt},
	 * {@code b} and {@code c}.
	 *
	 * @return key state map
	 */
	public AMap<AString,ACell> toMap() {
		return Maps.of(
			I,prefix,
			S,hex(sequence),
			D,digest,
			KT,hex(threshold),
			K,keys,
			NT,hex(nextThreshold),
			N,nextDigests,
			BT,hex(witnessThreshold),
			B,witnesses,
			C,config);
	}

	private static AString hex(long value) {
		return Strings.create(Long.toHexString(value));
	}
}
