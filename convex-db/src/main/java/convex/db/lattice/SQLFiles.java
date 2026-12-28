package convex.db.lattice;

import java.util.Map;
import java.util.stream.LongStream;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Strings;
import convex.core.data.prim.AInteger;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.fs.DLFS;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSSnapshot;

/** Filesystem projections of immutable table snapshots. No SQL execution or database writes. */
final class SQLFiles {
	private static final int MAX_HEX_BYTES=(DLFS.MAX_NAME_LENGTH-6)/2; // 0x and .cvx

	private SQLFiles() {}

	static DLFSSnapshot directory(Index<AString,AVector<ACell>> tables) {
		if (tables==null) return DLFSEntry.directory(Map.of());
		return new DLFSSnapshot() {
			@Override public Iterable<AString> names() {
				return () -> LongStream.range(0,tables.count()).mapToObj(tables::entryAt)
					.filter(e -> SQLTable.isLiveState(e.getValue())).map(e -> tableName(e.getKey())).iterator();
			}

			@Override public DLFSSnapshot child(AString name) {
				AString key=name;
				if (name.toString().startsWith("~")) {
					key=null;
					for (long i=0;i<tables.count();i++) {
						var candidate=tables.entryAt(i).getKey();
						if (name.equals(tableName(candidate))) { key=candidate; break; }
					}
				}
				if (key==null) return null;
				// Index compares only the first 255 bytes. Use the actual stored identifier.
				var entry=tables.getEntry(key);
				if (entry==null || !name.equals(tableName(entry.getKey()))) return null;
				var table=entry.getValue();
				if (!SQLTable.isLiveState(table)) return null;
				if (!SQLTable.isSupportedVersion(SQLTable.getVersion(table))) throw new IllegalStateException("Unsupported SQL table version");
				return rows(RT.ensureIndex(table.get(SQLTable.POS_ROWS)));
			}
		};
	}

	// A quoted SQL identifier can contain separators, dot segments or arbitrary text.
	private static AString tableName(AString name) {
		if (name.count()<=DLFS.MAX_NAME_LENGTH && !name.toString().startsWith("~")) {
			try {
				DLFSEntry.requireName(name);
				return name;
			} catch (IllegalArgumentException invalid) {
				// Use the same path-safe fallback as for oversized names.
			}
		}
		return Strings.create("~"+name.getHash().toHexString());
	}

	private static AString rowName(ABlob key,AVector<ACell> row) {
		var id=SQLRow.getValues(row).get(0);
		if (AInteger.isLong(id)) return Strings.create(((AInteger)id).longValue()+".cvx");
		String stem=key.count()<=MAX_HEX_BYTES?"0x"+key.toHexString():"~"+key.getHash().toHexString();
		return Strings.create(stem+".cvx");
	}

	private static DLFSSnapshot rows(Index<ABlob,AVector<ACell>> rows) {
		return new DLFSSnapshot() {
			@Override public Iterable<AString> names() {
				return () -> LongStream.range(0,rows.count()).mapToObj(rows::entryAt)
					.filter(e -> SQLRow.isLive(e.getValue())).map(e -> rowName(e.getKey(),e.getValue())).iterator();
			}

			@Override public DLFSSnapshot child(AString name) {
				String s=name.toString();
				if (!s.endsWith(".cvx")) return null;
				String stem=s.substring(0,s.length()-4);
				ABlob key;
				if (stem.startsWith("~")) {
					key=null;
					for (long i=0;i<rows.count();i++) {
						var candidate=rows.entryAt(i);
						if (candidate.getKey().count()>MAX_HEX_BYTES && SQLRow.isLive(candidate.getValue())
								&& name.equals(rowName(candidate.getKey(),candidate.getValue()))) {
							key=candidate.getKey();
							break;
						}
					}
				} else if (stem.startsWith("0x")) {
					key=Blob.fromHex(stem.substring(2));
				} else {
					try {
						key=SQLSchema.toKey(CVMLong.create(Long.parseLong(stem)));
					} catch (NumberFormatException invalid) {
						return null;
					}
				}
				if (key==null) return null;
				var row=rows.get(key);
				if (!SQLRow.isLive(row) || !name.equals(rowName(key,row))) return null;
				return new DLFSSnapshot() {
					@Override public boolean isDirectory() { return false; }
					@Override public CVMLong modified() { return RT.ensureLong(row.get(SQLRow.POS_UTIME)); }
					@Override public ABlob data() {
						return RT.print(SQLRow.getValues(row),Long.MAX_VALUE).toBlob();
					}
				};
			}
		};
	}
}
