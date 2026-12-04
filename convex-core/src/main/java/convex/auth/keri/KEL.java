package convex.auth.keri;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import convex.core.crypto.ASignature;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Strings;
import convex.core.data.Vectors;

/**
 * Validation of a KERI key event log carried in a version 1 CESR text stream, as CAD043
 * specifies for {@code did:keri}.
 *
 * @see <a href="https://docs.convex.world/docs/cad/did">CAD043: Decentralised Identity</a>
 */
public final class KEL {

	private static final AString ICP=Strings.intern("icp");
	private static final AString ROT=Strings.intern("rot");
	private static final AString IXN=Strings.intern("ixn");
	private static final AString DIP=Strings.intern("dip");
	private static final AString DRT=Strings.intern("drt");

	private static final AString S=Strings.intern("s");
	private static final AString P=Strings.intern("p");
	private static final AString KT=Strings.intern("kt");
	private static final AString K=Strings.intern("k");
	private static final AString NT=Strings.intern("nt");
	private static final AString N=Strings.intern("n");
	private static final AString BT=Strings.intern("bt");
	private static final AString B=Strings.intern("b");
	private static final AString BR=Strings.intern("br");
	private static final AString BA=Strings.intern("ba");
	private static final AString C=Strings.intern("c");

	/** CESR version 1 genus-version counter, which may open a stream. */
	private static final byte[] GENUS_V1="-_AAABAA".getBytes(StandardCharsets.US_ASCII);

	/** Length of an indexed Ed25519 signature. */
	private static final int SIG_LENGTH=88;
	/** Lengths of the attachment group items that are skipped. */
	private static final int NON_TRANS_RECEIPT_LENGTH=44+88;
	private static final int FIRST_SEEN_LENGTH=24+36;
	private static final int SEAL_SOURCE_LENGTH=24+44;

	private KEL() {}

	/** A controller signature attached to an event. */
	private record Signature(int index, int priorIndex, Blob signature) {}

	/**
	 * Validates the key event log of an identifier. Messages of other types, and events
	 * of other identifiers, are skipped; an event repeated with the same SAID is ignored.
	 *
	 * @param prefix identifier prefix in CESR text
	 * @param stream CESR text stream holding the log
	 * @return key state after the last event
	 * @throws IllegalArgumentException if the stream holds no valid log for the identifier
	 */
	public static KeyState validate(AString prefix, Blob stream) {
		long offset=0;
		if (KERIMessage.matches(stream,0,GENUS_V1)) offset=GENUS_V1.length;
		KeyState state=null;
		List<AString> saids=new ArrayList<>();
		long end=stream.count();
		while (offset<end) {
			if (stream.byteAt(offset)!='{') throw new IllegalArgumentException("Expected a message at offset "+offset);
			KERIMessage message=KERIMessage.read(stream,offset);
			offset+=message.raw.count();
			List<Signature> signatures=new ArrayList<>();
			offset=readAttachments(stream,offset,end,signatures,false);

			AString ilk=message.ilk();
			boolean keyEvent=ICP.equals(ilk)||ROT.equals(ilk)||IXN.equals(ilk)||DIP.equals(ilk)||DRT.equals(ilk);
			if (!keyEvent || !prefix.equals(message.fields.get(KERIMessage.I))) continue;
			if (DIP.equals(ilk)||DRT.equals(ilk)) throw new IllegalArgumentException("Delegated identifiers are not supported");

			long sn=hex(message.fields,S);
			if (sn<saids.size()) {
				if (saids.get((int)sn).equals(message.fields.get(KERIMessage.D))) continue;
				throw new IllegalArgumentException("Two different events with sequence number "+sn);
			}
			if (state==null) {
				if (!ICP.equals(ilk) || sn!=0) throw new IllegalArgumentException("Key event log does not start with an inception event");
				state=incept(prefix,message,signatures);
			} else if (sn!=state.sequence()+1) {
				throw new IllegalArgumentException("Event "+sn+" out of order after "+state.sequence());
			} else if (ROT.equals(ilk)) {
				state=rotate(state,message,signatures);
			} else if (IXN.equals(ilk)) {
				state=interact(state,message,signatures);
			} else {
				throw new IllegalArgumentException("Inception event after the start of the key event log");
			}
			saids.add(state.digest());
		}
		if (state==null) throw new IllegalArgumentException("No inception event for "+prefix);
		return state;
	}

	private static KeyState incept(AString prefix, KERIMessage event, List<Signature> signatures) {
		boolean selfAddressing=CESR.hasCode(prefix,CESR.BLAKE3_256);
		AString said=checkSAID(event,selfAddressing);
		AVector<AString> keys=keys(event.fields);
		if (selfAddressing) {
			if (!prefix.equals(said)) throw new IllegalArgumentException("Self-addressing prefix is not the inception event's SAID");
		} else if (CESR.hasCode(prefix,CESR.ED25519)||CESR.hasCode(prefix,CESR.ED25519N)) {
			if (keys.count()!=1 || !prefix.equals(keys.get(0))) throw new IllegalArgumentException("Basic prefix is not the inception event's only key");
		} else {
			throw new IllegalArgumentException("Unsupported prefix code: "+prefix);
		}
		long threshold=threshold(event.fields,KT,keys.count(),1);
		AVector<AString> next=digests(event.fields);
		long nextThreshold=threshold(event.fields,NT,next.count(),next.isEmpty()?0:1);
		if (CESR.hasCode(prefix,CESR.ED25519N) && !next.isEmpty()) {
			throw new IllegalArgumentException("A non-transferable prefix cannot have next keys");
		}
		AVector<AString> witnesses=distinctStrings(event.fields,B);
		long witnessThreshold=threshold(event.fields,BT,witnesses.count(),0);
		AVector<AString> config=distinctStrings(event.fields,C);
		checkSigned(event,keys,threshold,signatures);
		return new KeyState(prefix,0,said,keys,threshold,next,nextThreshold,witnesses,witnessThreshold,config);
	}

	private static KeyState rotate(KeyState state, KERIMessage event, List<Signature> signatures) {
		if (!state.canRotate()) throw new IllegalArgumentException("Identifier cannot rotate keys");
		AString said=checkSAID(event,false);
		checkPrior(state,event);
		AVector<AString> keys=keys(event.fields);
		long threshold=threshold(event.fields,KT,keys.count(),1);
		AVector<AString> next=digests(event.fields);
		long nextThreshold=threshold(event.fields,NT,next.count(),next.isEmpty()?0:1);

		AVector<AString> cuts=distinctStrings(event.fields,BR);
		AVector<AString> adds=distinctStrings(event.fields,BA);
		AVector<AString> witnesses=Vectors.empty();
		for (AString witness:state.witnesses()) {
			if (!cuts.contains(witness)) witnesses=witnesses.conj(witness);
		}
		if (witnesses.count()+cuts.count()!=state.witnesses().count()) {
			throw new IllegalArgumentException("Rotation cuts a witness the identifier does not have");
		}
		for (AString witness:adds) {
			if (witnesses.contains(witness)) throw new IllegalArgumentException("Rotation adds a witness the identifier already has");
			witnesses=witnesses.conj(witness);
		}
		long witnessThreshold=threshold(event.fields,BT,witnesses.count(),0);

		Set<Integer> current=new HashSet<>();
		Set<Integer> prior=new HashSet<>();
		for (Signature signature:signatures) {
			if (current.contains(signature.index()) || !verifies(event,keys,signature)) continue;
			current.add(signature.index());
			int priorIndex=signature.priorIndex();
			if (priorIndex>=0 && priorIndex<state.nextDigests().count()
					&& state.nextDigests().get(priorIndex).equals(CESR.digest(keys.get(signature.index()).toBlob()))) {
				prior.add(priorIndex);
			}
		}
		if (current.size()<threshold) throw new IllegalArgumentException("Rotation has "+current.size()+" of "+threshold+" current signatures");
		if (prior.size()<state.nextThreshold()) {
			throw new IllegalArgumentException("Rotation reveals "+prior.size()+" of "+state.nextThreshold()+" committed next keys");
		}
		return new KeyState(state.prefix(),state.sequence()+1,said,keys,threshold,next,nextThreshold,
			witnesses,witnessThreshold,state.config());
	}

	private static KeyState interact(KeyState state, KERIMessage event, List<Signature> signatures) {
		if (state.isEstablishmentOnly()) throw new IllegalArgumentException("Establishment-only identifier has an interaction event");
		AString said=checkSAID(event,false);
		checkPrior(state,event);
		checkSigned(event,state.keys(),state.threshold(),signatures);
		return new KeyState(state.prefix(),state.sequence()+1,said,state.keys(),state.threshold(),
			state.nextDigests(),state.nextThreshold(),state.witnesses(),state.witnessThreshold(),state.config());
	}

	private static AString checkSAID(KERIMessage event, boolean selfAddressing) {
		AString said=event.said(selfAddressing);
		if (!said.equals(event.fields.get(KERIMessage.D))) throw new IllegalArgumentException("Event SAID does not match its digest");
		return said;
	}

	private static void checkPrior(KeyState state, KERIMessage event) {
		if (!state.digest().equals(event.fields.get(P))) throw new IllegalArgumentException("Event's prior digest is not the last event's SAID");
	}

	private static void checkSigned(KERIMessage event, AVector<AString> keys, long threshold, List<Signature> signatures) {
		Set<Integer> verified=new HashSet<>();
		for (Signature signature:signatures) {
			if (!verified.contains(signature.index()) && verifies(event,keys,signature)) verified.add(signature.index());
		}
		if (verified.size()<threshold) throw new IllegalArgumentException("Event has "+verified.size()+" of "+threshold+" signatures");
	}

	private static boolean verifies(KERIMessage event, AVector<AString> keys, Signature signature) {
		if (signature.index()>=keys.count()) return false;
		AccountKey key=CESR.decodeKey(keys.get(signature.index()));
		return ASignature.fromBlob(signature.signature()).verify(event.raw,key);
	}

	/**
	 * Reads attachments up to the next message or {@code end}, adding controller signatures.
	 * In an attachment group, material of an unsupported type ends the group.
	 */
	private static long readAttachments(Blob stream, long offset, long end, List<Signature> signatures, boolean inGroup) {
		while (offset<end && stream.byteAt(offset)!='{') {
			if (offset+4>end || stream.byteAt(offset)!='-') throw new IllegalArgumentException("Expected an attachment counter at offset "+offset);
			char code=(char)stream.byteAt(offset+1);
			int count;
			try {
				count=CESR.digit((char)stream.byteAt(offset+2))*64+CESR.digit((char)stream.byteAt(offset+3));
			} catch (IllegalArgumentException e) {
				if (inGroup) return end;
				throw new IllegalArgumentException("Unsupported attachment counter at offset "+offset);
			}
			offset+=4;
			switch (code) {
				case 'A' -> {
					for (int i=0; i<count; i++) {
						signatures.add(readSignature(stream,offset,end));
						offset+=SIG_LENGTH;
					}
				}
				case 'B' -> {
					for (int i=0; i<count; i++) {
						readSignature(stream,offset,end);
						offset+=SIG_LENGTH;
					}
				}
				case 'C' -> offset=skip(offset,end,count,NON_TRANS_RECEIPT_LENGTH);
				case 'E' -> offset=skip(offset,end,count,FIRST_SEEN_LENGTH);
				case 'G' -> offset=skip(offset,end,count,SEAL_SOURCE_LENGTH);
				case 'V' -> {
					long groupEnd=skip(offset,end,count,4);
					readAttachments(stream,offset,groupEnd,signatures,true);
					offset=groupEnd;
				}
				default -> {
					if (inGroup) return end;
					throw new IllegalArgumentException("Unsupported attachment -"+code+" at offset "+(offset-4));
				}
			}
		}
		if (offset>end) throw new IllegalArgumentException("Attachment overruns its group");
		return offset;
	}

	private static Signature readSignature(Blob stream, long offset, long end) {
		if (offset+SIG_LENGTH>end) throw new IllegalArgumentException("Truncated signature at offset "+offset);
		AString text=Strings.create(stream.slice(offset,offset+SIG_LENGTH));
		char code=(char)stream.byteAt(offset);
		int index=CESR.digit((char)stream.byteAt(offset+1));
		int priorIndex;
		if (code==CESR.ED25519_IDX_SIG.charAt(0)) {
			priorIndex=index;
		} else if (code==CESR.ED25519_CRT_SIG.charAt(0)) {
			priorIndex=-1;
		} else {
			throw new IllegalArgumentException("Unsupported signature code at offset "+offset);
		}
		return new Signature(index,priorIndex,CESR.decode(text,2,64));
	}

	private static long skip(long offset, long end, int count, int length) {
		long result=offset+(long)count*length;
		if (result>end) throw new IllegalArgumentException("Attachment overruns the stream at offset "+offset);
		return result;
	}

	private static AVector<AString> keys(AMap<AString,ACell> fields) {
		AVector<AString> keys=distinctStrings(fields,K);
		if (keys.isEmpty()) throw new IllegalArgumentException("Event has no signing keys");
		for (AString key:keys) CESR.decodeKey(key);
		return keys;
	}

	private static AVector<AString> digests(AMap<AString,ACell> fields) {
		AVector<AString> digests=distinctStrings(fields,N);
		for (AString digest:digests) {
			if (!CESR.hasCode(digest,CESR.BLAKE3_256)) throw new IllegalArgumentException("Unsupported next key digest: "+digest);
			CESR.decode(digest,1,32);
		}
		return digests;
	}

	private static AVector<AString> distinctStrings(AMap<AString,ACell> fields, AString name) {
		if (!(fields.get(name) instanceof AVector<?> values)) throw new IllegalArgumentException("Field "+name+" is not a list");
		AVector<AString> result=Vectors.empty();
		for (ACell value:values) {
			if (!(value instanceof AString s)) throw new IllegalArgumentException("Field "+name+" holds a value that is not a string");
			if (result.contains(s)) throw new IllegalArgumentException("Field "+name+" holds "+s+" twice");
			result=result.conj(s);
		}
		return result;
	}

	/** Reads a threshold of at least {@code min} and at most {@code max}. */
	private static long threshold(AMap<AString,ACell> fields, AString name, long max, long min) {
		if (fields.get(name) instanceof AVector) throw new IllegalArgumentException("Weighted thresholds are not supported");
		long value=hex(fields,name);
		if (value<min || value>max) throw new IllegalArgumentException("Field "+name+" is "+value+", outside "+min+" to "+max);
		return value;
	}

	/** Reads a canonical lower-case hex number. */
	private static long hex(AMap<AString,ACell> fields, AString name) {
		if (!(fields.get(name) instanceof AString s)) throw new IllegalArgumentException("Field "+name+" is not a string");
		String text=s.toString();
		if (text.isEmpty() || text.length()>15 || (text.length()>1 && text.charAt(0)=='0')) {
			throw new IllegalArgumentException("Field "+name+" is not a canonical hex number: "+text);
		}
		long value=0;
		for (int i=0; i<text.length(); i++) {
			char c=text.charAt(i);
			int digit=Character.digit(c,16);
			if (digit<0 || Character.isUpperCase(c)) throw new IllegalArgumentException("Field "+name+" is not a canonical hex number: "+text);
			value=value*16+digit;
		}
		return value;
	}
}
