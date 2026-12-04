package convex.auth.keri;

import java.util.concurrent.CompletableFuture;

import convex.core.data.AString;
import convex.core.data.Blob;

/**
 * Where a resolver obtains the key event log of a KERI identifier. A source need not be
 * trusted for key state: the log is validated by {@link KEL#validate}.
 */
@FunctionalInterface
public interface KELSource {

	/**
	 * Fetches the key event log of an identifier.
	 *
	 * @param prefix identifier prefix in CESR text
	 * @return future completing with a CESR stream holding the log, or with null if the
	 *         source has no log for the identifier
	 */
	CompletableFuture<Blob> fetch(AString prefix);
}
