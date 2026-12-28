package convex.lattice.fs;

import java.nio.file.FileSystemException;

/**
 * Thrown when a conditional DLFS write finds its condition false for the file's
 * current entry. The drive is left unchanged.
 */
@SuppressWarnings("serial")
public class ConditionFailedException extends FileSystemException {
	private final boolean absent;

	/** A failure without a recorded observation of absence. */
	public ConditionFailedException(String file) {
		this(file,false);
	}

	public ConditionFailedException(String file,boolean absent) {
		super(file,null,"Condition not met");
		this.absent=absent;
	}

	/** True if the failed check observed a missing entry, even if it has since been created. */
	public boolean wasAbsent() { return absent; }
}
