package convex.git;

import java.io.IOException;

/**
 * Per-operation limits, independent of cache hits. Charge logical paths, not
 * distinct object IDs. Do not store mutable counters on snapshots or drives.
 */
final class GitBudget {
	static final int DEPTH=128;
	static final int TREE_ENTRIES=16384;
	static final int TREE_BYTES=4<<20;
	static final int HEADER_BYTES=1<<20;
	static final int BLOB_BYTES=64<<20;
	static final int REFS=8192;
	static final int TAGS=16;
	static final int ENTRIES=65536;
	private int remaining=ENTRIES;
	private long paths=8<<20;
	private long data=BLOB_BYTES;

	static void depth(int depth) throws IOException {
		if (depth>DEPTH) throw new IOException("Git path depth limit exceeded");
	}

	static void blob(long bytes) throws IOException {
		if (bytes<0 || bytes>BLOB_BYTES) throw new IOException("Git file size limit exceeded");
	}

	void visit(int count) throws IOException {
		if (count<0 || count>remaining) throw new IOException("Git traversal limit exceeded");
		remaining-=count;
	}

	void path(int length) throws IOException {
		if ((paths-=length)<0) throw new IOException("Git path budget exceeded");
	}

	void data(long bytes) throws IOException {
		if (bytes<0 || bytes>data) throw new IOException("Git content budget exceeded");
		data-=bytes;
	}
}
