package convex.lattice;

import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.function.Function;

import convex.core.crypto.ASignature;
import convex.core.data.ACell;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Ref;
import convex.core.data.SignedData;
import convex.core.util.Utils;
import convex.lattice.cursor.ACursor;
import convex.lattice.generic.SignedLattice;

/** One signing boundary shared by unsigned snapshots and their publication. */
final class LazySignature<V extends ACell> implements Function<V,SignedData<V>> {
	final SignedLattice<V> lattice;
	final Function<V,SignedData<V>> signer;

	// Concurrent misses may sign independently. Never lock around a caller's signer.
	private volatile Snapshot<V> last;

	LazySignature(SignedLattice<V> lattice,Function<V,SignedData<V>> signer) {
		this.lattice=Objects.requireNonNull(lattice);
		this.signer=Objects.requireNonNull(signer);
	}

	/** Reuse a published envelope only while it is still valid for this owner. */
	SignedData<V> snapshot(V value,ACursor<SignedData<V>> source) {
		if (value==null) return null;
		if (source!=null) {
			var held=source.getOrDefault(null);
			if (held!=null && Utils.equals(value,held.getValue()) && lattice.merge(null,held)!=null) return held;
		}
		var signed=apply(value);
		if (signed==null) throw new IllegalStateException("No authorised signer available");
		return signed;
	}

	@Override public SignedData<V> apply(V value) {
		var previous=last;
		if (previous!=null) {
			var cached=previous.forValue(value);
			// The signature stays valid, but the owner's choice of keys may change.
			if (cached!=null && lattice.sign(value,ignored -> cached)!=null) {
				if (previous.get()!=cached) last=new Snapshot<>(cached);
				return cached;
			}
		}
		var signed=lattice.sign(value,signer);
		if (signed!=null) last=new Snapshot<>(signed);
		return signed;
	}

	/** Keep the signed message and signature without keeping a previous tree alive. */
	private static final class Snapshot<T extends ACell> extends WeakReference<SignedData<T>> {
		private final Blob message;
		private final AccountKey key;
		private final ASignature signature;

		Snapshot(SignedData<T> signed) {
			super(signed);
			message=SignedData.getMessageForRef(signed.getValueRef());
			key=signed.getAccountKey();
			signature=signed.getSignature();
		}

		SignedData<T> forValue(T value) {
			var signed=get();
			Ref<T> ref=Ref.get(value);
			if (signed!=null && signed.getValueRef()==ref) return signed;
			if (!message.equals(SignedData.getMessageForRef(ref))) return null;
			// Equal persisted cells can replace the ones we originally signed.
			return signed==null?SignedData.create(key,signature,ref):signed.updateRefs(old -> ref);
		}
	}
}
