package convex.db.calcite.pgcatalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.calcite.DataContext;

import convex.db.calcite.CatalogMetadata;
import convex.db.lattice.TableView;
import convex.db.lattice.TableView.Direction;
import convex.db.lattice.TableView.IndexInfo;

/** PostgreSQL object identities and display names within one catalogue snapshot. */
public final class PgCatalog {
	static final int BTREE = 403;
	static final int UNSPECIFIED = 16384;
	record Relation(int oid, int namespace, String schema, String name, TableView table) {
		boolean hasIndex() { return !table.indexes().isEmpty(); }
	}

	record Index(int oid, Relation owner, String name, IndexInfo info) {
		int accessMethod() {
			return info.columns().stream().allMatch(c -> c.direction() != Direction.UNSPECIFIED) ? BTREE : UNSPECIFIED;
		}

		List<Integer> keys() {
			return info.columns().stream().map(c -> c.ordinal() + 1).toList();
		}

		List<Integer> options() {
			return info.columns().stream().map(c -> c.direction() == Direction.DESC ? 1 : 0).toList();
		}

		String column(int position) {
			return owner.table().getBinding().columnNames()[info.columns().get(position - 1).ordinal()];
		}

		String definition() {
			String[] names = owner.table().getBinding().columnNames();
			String keys = info.columns().stream().map(c -> quote(names[c.ordinal()])
					+ (c.direction() == Direction.DESC ? " DESC" : "")).collect(Collectors.joining(", "));
			return "CREATE " + (info.unique() ? "UNIQUE " : "") + "INDEX " + quote(name)
					+ " ON " + quote(owner.schema()) + "." + quote(owner.name())
					+ (accessMethod() == BTREE ? " USING btree" : "") + " (" + keys + ")";
		}
	}

	private static String quote(String name) { return "\"" + name.replace("\"", "\"\"") + "\""; }

	private record Namespaces(Map<String, Integer> ids) {}

	/** Listing schemas does not need to open any tables. */
	static Map<String, Integer> namespaces(CatalogMetadata metadata) {
		return metadata.projection(Namespaces.class, source -> {
			var ids = new HashSet<Integer>();
			var names = new HashMap<String, Integer>();
			for (String name : source.schemaNames()) {
				int id = name.equalsIgnoreCase("public") && ids.add(PgNamespaceTable.OID_PUBLIC)
						? PgNamespaceTable.OID_PUBLIC : oid(ids, "schema", name);
				names.put(name, id);
			}
			return new Namespaces(Map.copyOf(names));
		}).ids();
	}

	final List<Relation> relations;
	final List<Index> indexes;
	private final Map<Integer, Index> byOid = new HashMap<>();
	private record Visible(Set<Integer> ids) {}

	static PgCatalog of(CatalogMetadata metadata) {
		return metadata.projection(PgCatalog.class, PgCatalog::new);
	}

	private PgCatalog(CatalogMetadata metadata) {
		var namespaces = namespaces(metadata);
		var ids = new HashSet<>(namespaces.values());
		var tables = new ArrayList<Relation>();
		var keys = new ArrayList<Index>();
		for (var t : metadata.relations(null, null)) {
			var table = new Relation(oid(ids, "table", t.schema(), t.name()), namespaces.get(t.schema()), t.schema(), t.name(), t.table());
			tables.add(table);
			var definitions = t.table().indexes().stream().sorted(Comparator.comparing(t::indexName)).toList();
			for (var info : definitions) {
				String name = t.indexName(info);
				var index = new Index(oid(ids, info.primary() ? "primary" : "index", t.schema(), t.name(), name), table, name, info);
				keys.add(index);
				byOid.put(index.oid(), index);
			}
		}
		relations = List.copyOf(tables);
		indexes = List.copyOf(keys);
	}

	// Use names rather than positions so unrelated DDL normally leaves OIDs alone.
	// Resolve collisions within this snapshot, without persistent or global allocation.
	private static int oid(Set<Integer> used, String... identity) {
		int id = 16385 + (java.util.Arrays.hashCode(identity) & 0x3fffffff);
		while (!used.add(id)) id++;
		return id;
	}

	/** Called from generated Calcite expressions. */
	public static String indexDefinition(DataContext context, int oid, int position, boolean pretty) {
		var index = of(CatalogMetadata.of(context)).byOid.get(oid);
		if (index == null || position < 0 || position > index.info().columns().size()) return null;
		return position == 0 ? index.definition() : index.column(position);
	}

	public static String indexDefinition(DataContext context, int oid) {
		return indexDefinition(context, oid, 0, false);
	}

	/** The virtual catalogue exposes expressions already rendered as SQL text. */
	public static String expression(DataContext context, String text, int relation) { return text; }

	public static boolean tableVisible(DataContext context, int oid) {
		return CatalogMetadata.of(context).projection(Visible.class, metadata -> {
			var catalog = of(metadata);
			var objects = new HashMap<String, Map<String, Integer>>();
			for (var table : catalog.relations) {
				objects.computeIfAbsent(table.schema(), k -> new HashMap<>()).put(table.name(), table.oid());
			}
			for (var index : catalog.indexes) {
				objects.get(index.owner().schema()).putIfAbsent(index.name(), index.oid());
			}
			var first = new HashMap<String, Integer>();
			for (String schema : metadata.searchPath()) {
				objects.getOrDefault(schema, Map.of()).forEach(first::putIfAbsent);
			}
			return new Visible(Set.copyOf(first.values()));
		}).ids().contains(oid);
	}

	/** Display owner used in the virtual tables. This grants no privileges. */
	public static String owner(DataContext context, int oid) { return oid == 10 ? "convex" : null; }
}
