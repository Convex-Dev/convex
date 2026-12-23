package convex.db.calcite;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.apache.calcite.DataContext;
import org.apache.calcite.avatica.util.ByteString;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.schema.ProjectableFilterableTable;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.type.SqlTypeName;

import convex.core.data.ABlob;
import convex.core.data.AString;
import convex.lattice.fs.DLFSEntry;
import convex.lattice.fs.DLFSSnapshot;

/**
 * Read-only SQL table over the direct children of a directory. One immutable
 * directory is captured per scan. Calcite applies filters. Only requested
 * columns are computed, so a listing need not read file contents.
 */
public final class DirectoryTable extends AbstractTable implements ProjectableFilterableTable {
	private final Supplier<? extends DLFSEntry> directory;

	public DirectoryTable(Supplier<? extends DLFSEntry> directory) {
		this.directory=Objects.requireNonNull(directory);
	}

	@Override public RelDataType getRowType(RelDataTypeFactory types) {
		return types.builder()
			.add("NAME",SqlTypeName.VARCHAR)
			.add("IS_DIRECTORY",SqlTypeName.BOOLEAN)
			.add("MODIFIED_MS",SqlTypeName.BIGINT)
			.add("SIZE_BYTES",SqlTypeName.BIGINT).nullable(true)
			.add("CONTENT",SqlTypeName.VARBINARY).nullable(true)
			.build();
	}

	@Override public Enumerable<Object[]> scan(DataContext context,List<RexNode> filters,int[] projects) {
		var source=directory.get();
		var root=source==null?null:source.snapshot();
		if (root==null) return Linq4j.emptyEnumerable();
		if (!root.isDirectory()) throw new IllegalArgumentException("Expected a directory");
		int[] columns=projects==null?new int[]{0,1,2,3,4}:projects;
		boolean content=Arrays.stream(columns).anyMatch(column -> column==4);
		return Linq4j.asEnumerable(root.names()).select(name -> row(root,name,columns,content));
	}

	private static Object[] row(DLFSSnapshot root,AString name,int[] columns,boolean content) {
		var result=new Object[columns.length];
		DLFSSnapshot entry=null;
		ABlob bytes=null;
		for (int i=0;i<columns.length;i++) {
			int column=columns[i];
			if (column!=0 && entry==null) {
				entry=Objects.requireNonNull(root.child(name));
				if (content) bytes=entry.data();
			}
			result[i]=switch (column) {
				case 0 -> name.toString();
				case 1 -> content?bytes==null:entry.isDirectory();
				case 2 -> entry.modified().longValue();
				case 3 -> {
					if (content) yield bytes==null?null:bytes.count();
					yield entry.isDirectory()?null:entry.size();
				}
				case 4 -> bytes==null?null:new ByteString(bytes.getBytes());
				default -> throw new IllegalArgumentException("Unknown column "+column);
			};
		}
		return result;
	}
}
