package convex.lattice.fs;

import java.nio.file.NotDirectoryException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.MapEntry;
import convex.core.data.Vectors;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.MergeFunction;
import convex.core.util.Utils;

/**
 * Static utility class for working with DLFS Node structures
 */
public class DLFSNode {
	
	// node structure contents
	/** Legacy prefix length. Later fields are optional; unknown trailing fields are preserved. */
	public static final long NODE_LENGTH = 4;
	public static final int POS_DIR = 0; // Directory entries as index of live child nodes
	public static final int POS_DATA = 1; // File data as a Blob
	public static final int POS_METADATA = 2; // opaque application-defined metadata
	public static final int POS_UTIME = 3;
	/**
	 * Optional directory tombstone index: maps deleted child name to deletion timestamp.
	 * Non-empty when populated. Absent in legacy nodes without deletions, or null
	 * padding when later extension fields are present.
	 */
	public static final int POS_TOMBS = 4;
	/** Optional content modification time in milliseconds, independent of merge ordering. */
	public static final int POS_MTIME = 5;

	static final Index<AString,AVector<ACell>> EMPTY_CONTENTS = Index.none();
	static final Index<AString,AVector<ACell>> NIL_CONTENTS = null;
	static final Blob NIL_DATA = null;
	static final Blob EMPTY_DATA = Blob.EMPTY;
	static final ACell EMPTY_METADATA = null;
	static final CVMLong EMPTY_TIME = CVMLong.ZERO;
	static final Index<AString,AInteger> EMPTY_TOMBS = Index.none();

	private static final AVector<ACell> EMPTY_DIRECTORY=Vectors.of(EMPTY_CONTENTS,NIL_DATA,EMPTY_METADATA,EMPTY_TIME);
	private static final AVector<ACell> EMPTY_FILE=Vectors.of(NIL_CONTENTS,EMPTY_DATA,EMPTY_METADATA,EMPTY_TIME);

	/**
	 * Recursive merge of two directory child nodes (live entries). A name present on only one
	 * side is kept unchanged; names present on both are merged recursively. No instrumentation —
	 * a purely-live change can never be a tombstone conflict, so the live merge needs none.
	 */
	private static final class ChildMerge implements MergeFunction<AVector<ACell>> {
		private final long maximumTimestamp;

		private ChildMerge(long maximumTimestamp) {
			this.maximumTimestamp=maximumTimestamp;
		}

		@Override
		public AVector<ACell> merge(AVector<ACell> ca, AVector<ACell> cb) {
			if (cb==null) return ca;
			if (!isValidNodeShallow(cb) || getUTime(cb).longValue()>maximumTimestamp) {
				throw new IllegalArgumentException("Malformed or future-dated foreign DLFS child");
			}
			if (ca==null) return cb;
			if (!isValidNodeShallow(ca)) throw new IllegalArgumentException("Malformed own DLFS child");
			return DLFSNode.merge(ca,cb,this);
		}
	}

	private static final ChildMerge UNBOUNDED_CHILD_MERGE=new ChildMerge(Long.MAX_VALUE);


	
	public static boolean isDirectory(AVector<ACell> node) {
		if (node==null) return false;
		return node.get(POS_DIR) instanceof Index;
	}
	
	public static boolean isRegularFile(AVector<ACell> node) {
		if (node==null) return false;
		return node.get(POS_DATA) instanceof ABlob;
	}

	/**
	 * Performs bounded, shallow validation of a node without walking its children.
	 * Child nodes are validated lazily as paths or merge differences reach them.
	 */
	public static boolean isValidNodeShallow(AVector<ACell> node) {
		if (node == null || node.count() < NODE_LENGTH) return false;
		ACell dirs = node.get(POS_DIR);
		ACell data = node.get(POS_DATA);
		boolean directory = dirs instanceof Index;
		boolean file = data instanceof ABlob;
		if (directory == file) return false; // exactly one node kind
		if (directory && data != null) return false;
		if (file && dirs != null) return false;
		if (!AInteger.isLong(node.get(POS_UTIME))) return false;
		if (node.count() > POS_TOMBS) {
			ACell tombs = node.get(POS_TOMBS);
			if (tombs==null) {
				if (node.count()==NODE_LENGTH+1) return false; // padding only before extensions
			} else if (!directory || !(tombs instanceof Index<?, ?> index) || index.isEmpty()) return false;
		}
		if (node.count()>POS_MTIME) {
			ACell time=node.get(POS_MTIME);
			if (time!=null && !AInteger.isLong(time)) return false;
		}
		return true;
	}

	/**
	 * Validates a complete DLFS subtree without recursive Java calls.
	 *
	 * <p>This is intended for novel foreign subtrees, not the ordinary filesystem
	 * access fast path. It validates child and tombstone entry types as well as
	 * every node shape.</p>
	 *
	 * @param root root of the subtree
	 * @return true if the complete subtree is valid
	 */
	public static boolean isValidTree(AVector<ACell> root) {
		if (!isValidNodeShallow(root)) return false;
		ACell rootContents=root.get(POS_DIR);
		if (!(rootContents instanceof Index<?,?> rootEntries)) return true; // regular file
		if (rootEntries.isEmpty() && root.count()==NODE_LENGTH) return true; // common empty directory
		Deque<AVector<ACell>> pending=new ArrayDeque<>();
		Set<AVector<ACell>> seen=Collections.newSetFromMap(new IdentityHashMap<>());
		pending.push(root);
		while (!pending.isEmpty()) {
			AVector<ACell> node=pending.pop();
			if (!seen.add(node)) continue;
			if (!isValidNodeShallow(node)) return false;
			ACell contents=node.get(POS_DIR);
			if (contents instanceof Index<?,?> entries) {
				long n=entries.count();
				for (long i=0;i<n;i++) {
					MapEntry<?,?> entry=entries.entryAt(i);
					if (!(entry.getKey() instanceof AString)) return false;
					if (!(entry.getValue() instanceof AVector<?> child)) return false;
					@SuppressWarnings("unchecked")
					AVector<ACell> childNode=(AVector<ACell>)child;
					pending.push(childNode);
				}
			}
			if (node.count()>POS_TOMBS && node.get(POS_TOMBS)!=null) {
				Index<?,?> tombs=(Index<?,?>)node.get(POS_TOMBS);
				long n=tombs.count();
				for (long i=0;i<n;i++) {
					MapEntry<?,?> entry=tombs.entryAt(i);
					if (!(entry.getKey() instanceof AString) || !AInteger.isLong(entry.getValue())) return false;
				}
			}
		}
		return true;
	}

	/**
	 * Resolves a path while using any readable directory indexes encountered.
	 * The returned value is deliberately raw so that operations such as delete
	 * can remove a malformed final entry. A malformed ancestor only fails when
	 * its directory index cannot be read.
	 *
	 * @param rootNode filesystem root
	 * @param path path to resolve
	 * @return raw stored value, or null for genuine absence
	 * @throws DLFSCorruptionException if navigation is blocked by malformed state
	 */
	public static ACell resolveRaw(ACell rootNode, DLPath path) throws DLFSCorruptionException {
		if (path==null || rootNode==null) return null;
		ACell current=rootNode;
		int n=path.getNameCount();
		for (int i=0;i<n;i++) {
			if (!(current instanceof AVector<?> vector)) {
				throw corruption(path,"Non-node value blocks path at component "+i);
			}
			@SuppressWarnings("unchecked")
			AVector<ACell> node=(AVector<ACell>)vector;
			ACell contents=(node.count()>POS_DIR)?node.get(POS_DIR):null;
			if (!(contents instanceof Index<?,?> rawEntries)) {
				if (isValidNodeShallow(node)) return null; // a regular file has no descendants
				throw corruption(path,"Unreadable directory blocks path at component "+i);
			}
			@SuppressWarnings("unchecked")
			Index<AString,ACell> entries=(Index<AString,ACell>)rawEntries;
			current=entries.get(path.getCVMName(i));
			if (current==null) return null;
		}
		return current;
	}

	/**
	 * Resolves a valid final node, allowing navigation through an otherwise
	 * malformed ancestor when its directory index is still readable.
	 *
	 * @return valid node, or null for genuine absence
	 */
	public static AVector<ACell> resolveNode(ACell rootNode, DLPath path) throws DLFSCorruptionException {
		return checkedNode(resolveRaw(rootNode,path),path);
	}

	/** Validates a raw lookup result, distinguishing a malformed entry from absence. */
	public static AVector<ACell> checkedNode(ACell value,DLPath path) throws DLFSCorruptionException {
		if (value==null) return null;
		if (!(value instanceof AVector<?> vector)) throw corruption(path,"Stored value is not a DLFS node");
		@SuppressWarnings("unchecked")
		AVector<ACell> node=(AVector<ACell>)vector;
		if (!isValidNodeShallow(node)) throw corruption(path,"Malformed DLFS node");
		return node;
	}

	/**
	 * Resolves the readable live-entry index for a directory operation. Other
	 * damaged fields do not prevent listing when the directory contents remain
	 * readable.
	 *
	 * @return raw directory Index, or null if the path is absent or a valid file
	 */
	public static Index<?,?> resolveDirectoryEntries(ACell rootNode, DLPath path) throws DLFSCorruptionException {
		return checkedDirectoryEntries(resolveRaw(rootNode,path),path);
	}

	/** Extracts a readable directory index from an already resolved raw value. */
	public static Index<?,?> checkedDirectoryEntries(ACell value,DLPath path) throws DLFSCorruptionException {
		if (value==null) return null;
		if (!(value instanceof AVector<?> vector)) throw corruption(path,"Stored value is not a DLFS node");
		if (vector.count()>POS_DIR) {
			ACell contents=vector.get(POS_DIR);
			if (contents instanceof Index<?,?> entries) return entries;
		}
		@SuppressWarnings("unchecked")
		AVector<ACell> node=(AVector<ACell>)vector;
		if (isValidNodeShallow(node)) return null;
		throw corruption(path,"Directory contents are unreadable");
	}

	/**
	 * Resolves a path for mutation. Every node on the path must be valid because
	 * rebuilding a malformed ancestor could silently discard corrupt state.
	 *
	 * @return valid node, or null for genuine absence
	 */
	public static AVector<ACell> resolveValidPath(ACell rootNode, DLPath path) throws DLFSCorruptionException {
		return path==null?null:resolveValidPath(rootNode,path,path.getNameCount());
	}

	/** Validates the first {@code end} names, so a parent lookup need not construct a subpath. */
	public static AVector<ACell> resolveValidPath(ACell rootNode,DLPath path,int end) throws DLFSCorruptionException {
		java.util.Objects.checkFromToIndex(0,end,path.getNameCount());
		if (rootNode==null) return null;
		try {
			return resolveEntry(rootNode,path,0,end);
		} catch (NotDirectoryException e) {
			return null;
		}
	}

	/** Strict traversal used by mounted entries. Keep the original path for error reporting. */
	static AVector<ACell> resolveEntry(ACell rootNode,DLPath path,int start,int end) throws DLFSCorruptionException,NotDirectoryException {
		ACell current=rootNode;
		for (int i=start;i<=end;i++) {
			if (!(current instanceof AVector<?> vector)) throw corruption(path,"Stored value is not a DLFS node");
			@SuppressWarnings("unchecked")
			AVector<ACell> node=(AVector<ACell>)vector;
			if (!isValidNodeShallow(node)) throw corruption(path,"Malformed node at position "+i);
			if (i==end) return node;
			Index<AString,AVector<ACell>> entries=getDirectoryEntries(node);
			if (entries==null) throw new NotDirectoryException(path.toString());
			current=getRawEntry(entries,path.getCVMName(i));
			if (current==null) return null;
		}
		throw new AssertionError();
	}

	/** Returns a raw directory entry without trusting the Index value type. */
	@SuppressWarnings("unchecked")
	public static ACell getRawEntry(Index<?,?> entries, AString name) {
		return ((Index<AString,ACell>)entries).get(name);
	}

	private static DLFSCorruptionException corruption(DLPath path, String reason) {
		return new DLFSCorruptionException(path.toString(),reason);
	}

	/**
	 * Navigate down a path relative to a DLFS Node.
	 * @param node Node from which to navigate
	 * @param path Path to navigate from (assumed to be relative)
	 * @return Found node, or null if doesn't exist
	 */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> navigate(AVector<ACell> node, DLPath path) {
		if (path==null) return null;
		if (!isValidNodeShallow(node)) return null;
		int n=path.getNameCount();
		for (int i=0; i<n; i++) {
			AString compName=path.getCVMName(i);
			Index<AString,AVector<ACell>> dir=getDirectoryEntries(node);
			if (dir==null) return null;
			ACell candidate=dir.get(compName);
			if (!(candidate instanceof AVector<?>)) return null;
			AVector<ACell> child=(AVector<ACell>) candidate;
			if (!isValidNodeShallow(child)) return null;
			node=child;
		}
		return node;
	}

	/**
	 * Gets the directory entries for a node
	 * @param dirNode Node which is assumed to be a directory
	 * @return Map of directory entries, or null if not a directory
	 */
	@SuppressWarnings("unchecked")
	public static Index<AString,AVector<ACell>> getDirectoryEntries(AVector<ACell> dirNode) {
		if ((dirNode==null)||(dirNode.count()<NODE_LENGTH)) return null;
		ACell value=dirNode.get(POS_DIR);
		if (!(value instanceof Index<?,?>)) return null;
		return (Index<AString, AVector<ACell>>) value;
	}

	/**
	 * Update a node at a path relative to a root node
	 * @param rootNode Root node of file system
	 * @param path Path relative to root
	 * @param newNode New node, or null to delete a node
	 * @param utime Timestamp to set on any directories changed
 	 * @return Updated root node, or null if update failed (parent(s) not a directory)
	 */
	public static AVector<ACell> updateNode(AVector<ACell> rootNode, DLPath path,AVector<ACell> newNode, CVMLong utime) {
		return updateNode(rootNode,path,0,newNode,utime,false);
	}

	/** Inserts or replaces a directory entry, updating its parent's modification time. */
	public static AVector<ACell> updateEntry(AVector<ACell> rootNode,DLPath path,AVector<ACell> newNode,CVMLong utime) {
		return updateNode(rootNode,path,0,newNode,utime,true);
	}

	private static AVector<ACell> updateNode(AVector<ACell> rootNode,DLPath path,int start,AVector<ACell> newNode,CVMLong utime,boolean replaceEntry) {
		int n=path.getNameCount()-start;
		if (n==0) return newNode;

		if (!isDirectory(rootNode)) return null;

		AString name=path.getCVMName(start);
		Index<AString, AVector<ACell>> entries = getDirectoryEntries(rootNode);
		if (n==1) {
			boolean membershipChanged=(entries.get(name)==null)!=(newNode==null);
			var tombs = getTombstones(rootNode);
			if (newNode==null) {
				// Internal removal of a live entry (no tombstone recorded)
				entries=entries.dissoc(name);
			} else {
				// Create or modify: name becomes live, clearing any tombstone for it
				entries=entries.assoc(name, newNode);
				tombs=tombs.dissoc(name);
			}
			AVector<ACell> updated=withDir(withMTime(rootNode,getMTime(rootNode)), entries, tombs, utime);
			return membershipChanged || replaceEntry ? withContentTime(updated,utime) : updated;
		}

		AVector<ACell> childNode=entries.get(name);
		childNode=updateNode(childNode,path,start+1,newNode,utime,replaceEntry);
		if (childNode==null) return null; // failed: an ancestor on the path was not a directory
		entries=entries.assoc(name, childNode);
		return withDir(withMTime(rootNode,getMTime(rootNode)), entries, getTombstones(rootNode), utime);
	}

	/**
	 * Delete the node at the given path, recording a tombstone (deleted child name to deletion
	 * timestamp) in its parent directory. The deleted child becomes absent from the live entries.
	 *
	 * @param rootNode Root node of the (sub)filesystem
	 * @param path Path of the node to delete, relative to rootNode
	 * @param utime Deletion timestamp
	 * @return Updated root node, or the original node unchanged if the path was not a live node
	 */
	public static AVector<ACell> deleteNode(AVector<ACell> rootNode, DLPath path, CVMLong utime) {
		return deleteNode(rootNode,path,0,utime);
	}

	private static AVector<ACell> deleteNode(AVector<ACell> rootNode, DLPath path,int start,CVMLong utime) {
		int n=path.getNameCount()-start;
		if (n==0) return rootNode; // cannot tombstone the root itself
		if (!isDirectory(rootNode)) return rootNode;
		AString name=path.getCVMName(start);
		Index<AString, AVector<ACell>> entries = getDirectoryEntries(rootNode);
		if (n==1) {
			if (entries.get(name)==null) return rootNode; // not a live child
			entries=entries.dissoc(name);
			var tombs = getTombstones(rootNode).assoc(name, utime);
			AVector<ACell> updated=withDir(rootNode, entries, tombs, utime);
			return withContentTime(updated,utime);
		}
		AVector<ACell> childNode=entries.get(name);
		if (childNode==null) return rootNode; // path does not exist
		AVector<ACell> newChild=deleteNode(childNode,path,start+1,utime);
		if (newChild==childNode) return rootNode; // nothing changed
		entries=entries.assoc(name, newChild);
		return withDir(withMTime(rootNode,getMTime(rootNode)), entries, getTombstones(rootNode), utime);
	}

	/**
	 * Returns the directory's tombstones, or an empty index when absent.
	 * Valid entries map strings to signed 64-bit integers. This view does not
	 * validate entries. Read untrusted entries as raw cells or use {@link #isValidTree}.
	 * @param node Directory node
	 * @return Tombstone index, never null
	 */
	@SuppressWarnings("unchecked")
	public static Index<AString,AInteger> getTombstones(AVector<ACell> node) {
		if (node==null || node.count()<=POS_TOMBS) return EMPTY_TOMBS;
		ACell value=node.get(POS_TOMBS);
		if (!(value instanceof Index<?,?>)) return EMPTY_TOMBS;
		return (Index<AString,AInteger>) value;
	}

	/**
	 * Rebuilds a directory node with the given live entries, tombstones and timestamp, maintaining
	 * extension fields. An empty tombstone slot is omitted unless needed as padding.
	 */
	static AVector<ACell> withDir(AVector<ACell> node, Index<AString, AVector<ACell>> entries, Index<AString,AInteger> tombs, CVMLong utime) {
		AVector<ACell> result=node.assoc(POS_DIR, entries);
		result=result.assoc(POS_UTIME, utime);
		if (tombs==null || tombs.isEmpty()) {
			if (result.count()>POS_MTIME) return result.assoc(POS_TOMBS,null);
			return result.count()>POS_TOMBS ? result.slice(0,NODE_LENGTH) : result;
		}
		return result.count()>POS_TOMBS ? result.assoc(POS_TOMBS,tombs) : result.conj(tombs);
	}

	/** Removes copied directory children/tombstones without dropping extension fields. */
	public static AVector<ACell> withoutChildren(AVector<ACell> node) {
		return withDir(node,EMPTY_CONTENTS,EMPTY_TOMBS,getUTime(node));
	}

	/** Returns the content modification time, using update time for an absent or nil field. */
	public static CVMLong getMTime(AVector<ACell> node) {
		ACell time=node.count()>POS_MTIME?node.get(POS_MTIME):null;
		return time==null?getUTime(node):timestamp(time);
	}

	/**
	 * Sets modification time without altering the merge clock or unknown trailing fields.
	 * A null value restores the fallback to update time. When both times are equal,
	 * callers may instead omit the mtime slot if no later fields exist, retaining any
	 * non-empty tombstone index and removing unused tombstone padding.
	 */
	public static AVector<ACell> withMTime(AVector<ACell> node,CVMLong modified) {
		AVector<ACell> result=node;
		while (result.count()<=POS_MTIME) result=result.conj(null);
		return result.assoc(POS_MTIME,modified);
	}

	/** Create or update a file, preserving metadata and opaque extension fields. */
	public static AVector<ACell> withData(AVector<ACell> file,ABlob data,CVMLong operationTime) {
		Objects.requireNonNull(operationTime);
		if (file==null) file=createEmptyFile(operationTime);
		else if (!isRegularFile(file)) throw new IllegalArgumentException("Expected a DLFS file");
		return withContentTime(file.assoc(POS_DATA,Objects.requireNonNull(data)),operationTime);
	}

	/** A content edit changes mtime and utime, preserving opaque fields. */
	public static AVector<ACell> withContentTime(AVector<ACell> node,CVMLong operationTime) {
		return withMTime(node,operationTime).assoc(POS_UTIME,operationTime);
	}
	
	/**
	 * Gets the data from a DLFS file node, or nil if not a regular File
	 */
	public static ABlob getData(AVector<ACell> node) {
		if (node==null || node.count()<NODE_LENGTH) return null;
		ACell value=node.get(POS_DATA);
		return (value instanceof ABlob blob) ? blob : null;
	}
	
	/**
	 * Gets the opaque application-defined metadata from a DLFS node.
	 *
	 * <p>DLFS does not interpret the value. {@code null} means that no metadata is present;
	 * any other {@link ACell} value is permitted. Applications are responsible for defining
	 * and validating their own metadata schema.</p>
	 *
	 * @param node DLFS node, or {@code null}
	 * @return metadata value, or {@code null} if absent
	 */
	public static ACell getMetadata(AVector<ACell> node) {
		if (node==null || node.count()<NODE_LENGTH) return null;
		return node.get(POS_METADATA);
	}

	/**
	 * Legacy spelling for {@link #getMetadata(AVector)}.
	 *
	 * @deprecated Use {@link #getMetadata(AVector)}.
	 */
	@Deprecated(since="0.8.9", forRemoval=false)
	public static ACell getMetaData(AVector<ACell> node) {
		return getMetadata(node);
	}

	/**
	 * Returns a node with new opaque metadata and modification timestamp.
	 *
	 * <p>The timestamp is part of the metadata contract: metadata is resolved with the
	 * containing node's normal last-write-wins ordering, rather than merged separately.
	 * Passing {@code null} as metadata clears it.</p>
	 *
	 * @param node DLFS node to update
	 * @param metadata application-defined metadata, or {@code null} to clear
	 * @param utime modification timestamp
	 * @return updated immutable DLFS node
	 */
	public static AVector<ACell> withMetadata(AVector<ACell> node, ACell metadata, CVMLong utime) {
		if (!isValidNodeShallow(node)) throw new IllegalArgumentException("Invalid DLFS node");
		if (utime==null) throw new IllegalArgumentException("DLFS metadata timestamp cannot be null");
		return withMTime(node,getMTime(node)).assoc(POS_METADATA, metadata).assoc(POS_UTIME, utime);
	}
	
	/**
	 * Returns the signed 64-bit update time used for merge ordering.
	 */
	public static CVMLong getUTime(AVector<ACell> node) {
		return timestamp(node.get(POS_UTIME));
	}

	private static CVMLong timestamp(ACell value) {
		CVMLong time=RT.ensureLong(value);
		if (time==null) throw new IllegalArgumentException("Invalid DLFS timestamp");
		return time;
	}

	/**
	 * 
	 * @param node Node to check for directory
	 * @param name Directory entry name
	 * @return Directory entry, return null if not found or node is not a directory
	 */
	public static MapEntry<AString, AVector<ACell>> getDirectoryEntry(AVector<ACell> node, AString name) {
		Index<AString, AVector<ACell>> entries = getDirectoryEntries(node);
		if (entries==null) return null;
		MapEntry<AString, AVector<ACell>> entry = entries.getEntry(name);
		return entry;
	}

	/**
	 * Returns true iff the directory node has no live entries.
	 *
	 * <p>Deleted children are recorded as tombstones in the separate {@link #POS_TOMBS}
	 * index rather than in the live entries, so emptiness is simply emptiness of the
	 * live entries.</p>
	 *
	 * @param dirNode Node assumed to be a directory
	 * @return true if {@code dirNode} is a directory with no live children (or not a directory)
	 */
	public static boolean isEmpty(AVector<ACell> dirNode) {
		Index<AString, AVector<ACell>> entries = getDirectoryEntries(dirNode);
		return entries == null || entries.isEmpty();
	}

	private static AVector<ACell> lastDirectory=EMPTY_DIRECTORY;
	public static AVector<ACell> createDirectory(CVMLong timestamp) {
		AVector<ACell> last=lastDirectory;
		last= EMPTY_DIRECTORY.assoc(POS_UTIME,timestamp);
		lastDirectory=last;
		return last;
	}
	
	private static AVector<ACell> lastEmptyFile=EMPTY_FILE;
	public static AVector<ACell> createEmptyFile(CVMLong timestamp) {
		AVector<ACell> last=lastEmptyFile;
		last= EMPTY_FILE.assoc(POS_UTIME,timestamp);
		lastEmptyFile=last;
		return last;
	}

	/**
	 * Merges two DLFS nodes recursively. Favours newer (utime) entries in case of conflicts.
	 *
	 * The merge is deterministic: the merged node's timestamp is the maximum of the input nodes' timestamps.
	 *
	 * @param a First node (non-null). Favoured in result if all else equal.
	 * @param b Second node (non-null)
	 * @return Merged node
	 */
	public static AVector<ACell> merge(AVector<ACell> a, AVector<ACell> b) {
		return merge(a,b,Long.MAX_VALUE);
	}

	/**
	 * Merges two nodes while refusing incoming updates beyond a host-supplied
	 * timestamp bound. Validation is deliberately limited to the merge frontier;
	 * conforming DLFS writers maintain descendant timestamps no later than their
	 * ancestors.
	 */
	public static AVector<ACell> merge(AVector<ACell> a, AVector<ACell> b, long maximumTimestamp) {
		ChildMerge childMerge=(maximumTimestamp==Long.MAX_VALUE)
			?UNBOUNDED_CHILD_MERGE:new ChildMerge(maximumTimestamp);
		return merge(a,b,childMerge);
	}

	/** Only an absent entry may lack a timestamp. Check both cells before using their types. */
	private static void checkDeletion(MapEntry<?,?> entry, long maximumTimestamp) {
		if (entry==null) return;
		AInteger time=RT.ensureInteger(entry.getValue());
		if (!(entry.getKey() instanceof AString) || time==null || !time.isLong()) {
			throw new IllegalArgumentException("Invalid DLFS tombstone");
		}
		if (time.longValue()>maximumTimestamp) {
			throw new IllegalArgumentException("Future-dated foreign DLFS tombstone");
		}
	}

	/** Only a changed tombstone can conflict with a live name. Track which input, if either,
	 * already has all the right tombstones while resolving those conflicts. */
	private static final class TombstoneMerge implements BiConsumer<MapEntry<AString,AInteger>,MapEntry<AString,AInteger>> {
		private Index<AString,AVector<ACell>> live;
		private boolean matchesLocal=true;
		private boolean matchesIncoming=true;
		private final long maximumTimestamp;

		TombstoneMerge(Index<AString,AVector<ACell>> live, long maximumTimestamp) {
			this.live=live;
			this.maximumTimestamp=maximumTimestamp;
		}

		@Override
		public void accept(MapEntry<AString,AInteger> local, MapEntry<AString,AInteger> incoming) {
			checkDeletion(local,Long.MAX_VALUE);
			checkDeletion(incoming,maximumTimestamp);
			var winner=laterDeletion(local,incoming);
			AString name=winner.getKey();
			var child=live.get(name);
			if (child!=null) {
				long written=getUTime(child).longValue();
				long deleted=winner.getValue().longValue();
				// On a tie keep the local operation.
				if (written>deleted || (written==deleted && local==null)) {
					winner=null;
				} else {
					live=live.dissoc(name);
				}
			}
			matchesLocal&=winner==local;
			matchesIncoming&=winner==incoming;
		}

		private static MapEntry<AString,AInteger> laterDeletion(MapEntry<AString,AInteger> local,
				MapEntry<AString,AInteger> incoming) {
			if (local==null) return incoming;
			if (incoming==null) return local;
			return local.getValue().longValue()>=incoming.getValue().longValue()?local:incoming;
		}

		Index<AString,AInteger> reconcile(Index<AString,AInteger> local, Index<AString,AInteger> incoming) {
			local.visitDifferences(incoming,this);
			if (matchesLocal) return local;
			if (matchesIncoming) return incoming;

			// Only mixed results need rebuilding. Using local as both edits resolves
			// every differing slot, preserving whole entries and skipping shared branches.
			// The live index is now final, so a surviving child rules out a tombstone.
			return local.mergeThreeWay(incoming,local,(b,a,ignored)->{
				var winner=laterDeletion(a,b);
				return live.get(winner.getKey())==null?winner:null;
			});
		}
	}

	private static AVector<ACell> merge(AVector<ACell> a, AVector<ACell> b, ChildMerge childMerge) {
		long maximumTimestamp=childMerge.maximumTimestamp;
		if (a.equals(b)) return a;
		CVMLong timeA=getUTime(a);
		CVMLong timeB=getUTime(b);
		if (timeB.longValue()>maximumTimestamp) {
			throw new IllegalArgumentException("Future-dated foreign DLFS node");
		}

		// Deterministic merge time: max of input node timestamps
		CVMLong mergeTime = timeA.longValue() >= timeB.longValue() ? timeA : timeB;

		Index<AString, AVector<ACell>> contA = getDirectoryEntries(a);
		Index<AString, AVector<ACell>> contB = getDirectoryEntries(b);

		if ((contA!=null)&&(contB!=null)) {
			// Two directories. Merge live entries; reconcile against tombstones only if any exist.
			var tombA = getTombstones(a);
			var tombB = getTombstones(b);

			// Fast path: identical content except timestamp, take the most recent value
			if (Utils.equals(contA, contB) && Utils.equals(tombA, tombB)) {
				return timeA.compareTo(timeB)>=0?a:b;
			}

			// Live-entry merge needs no instrumentation: a purely-live change is never a conflict.
			Index<AString, AVector<ACell>> mergedDir = contA.mergeDifferences(contB, childMerge);

			var mergedTomb=tombA;
			if (tombA!=tombB) {
				var changes=new TombstoneMerge(mergedDir,maximumTimestamp);
				mergedTomb=changes.reconcile(tombA,tombB);
				mergedDir=changes.live;
			}

			// Return a unchanged if it already subsumes b (no allocation)
			if ((mergedDir==contA)&&(mergedTomb==tombA)&&(timeA.longValue()>=timeB.longValue())) return a;
			AVector<ACell> metadataSource=timeA.longValue()>=timeB.longValue()?a:b;
			return buildDirectory(metadataSource, mergeTime, mergedDir, mergedTomb);
		}

		// At least one node is a file: equal content keeps the most recent; otherwise newer wins
		if (Utils.equals(contA, contB) && Utils.equals(getData(a), getData(b))) {
			return timeA.compareTo(timeB)>=0?a:b;
		}
		return timeA.longValue()>=timeB.longValue()?a:b;
	}

	/**
	 * Builds a canonical directory node from merged live entries and tombstones, with the
	 * empty tombstones omitted or represented by padding before extensions.
	 */
	static AVector<ACell> buildDirectory(AVector<ACell> metadataSource, CVMLong utime,
			Index<AString, AVector<ACell>> entries, Index<AString,AInteger> tombs) {
		return withDir(metadataSource, entries, tombs, utime);
	}

}
