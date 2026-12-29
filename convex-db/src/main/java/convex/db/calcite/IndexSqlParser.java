package convex.db.calcite;

import java.io.Reader;
import java.util.ArrayList;
import java.util.List;

import org.apache.calcite.sql.SqlDdl;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.ddl.SqlColumnDeclaration;
import org.apache.calcite.sql.ddl.SqlDdlNodes;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.parser.ddl.ParseException;
import org.apache.calcite.sql.parser.ddl.SqlDdlParserImpl;
import org.apache.calcite.util.SourceStringReader;

/** Adds index statements and inline primary keys to Calcite's server grammar.
 * Use its lexer and identifier productions for quoting, comments and casing. */
final class IndexSqlParser extends SqlDdlParserImpl {
	IndexSqlParser(Reader input) {
		super(input);
		if (input instanceof SourceStringReader source) setOriginalSql(source.getSourceString());
	}

	@Override public SqlNode parseSqlStmtEof() throws Exception {
		if (!indexStatement() && !tableWithColumns()) return super.parseSqlStmtEof();
		var statement = statement();
		take(SEMICOLON);
		expect(EOF);
		return statement;
	}

	@Override public SqlNodeList parseSqlStmtList() throws ParseException {
		var nodes = new ArrayList<SqlNode>();
		while (getToken(1).kind != EOF) {
			nodes.add(statement());
			if (!take(SEMICOLON)) break;
		}
		expect(EOF);
		return new SqlNodeList(nodes, nodes.isEmpty() ? SqlParserPos.ZERO : SqlParserPos.sum(nodes));
	}

	private SqlNode statement() throws ParseException {
		if (indexStatement()) return index();
		if (!tableWithColumns()) return SqlStmt();
		getNextToken(); // CREATE
		getNextToken(); // TABLE
		boolean conditional = IfNotExistsOpt();
		var name = CompoundIdentifier();
		expect(LPAREN);
		var elements = new ArrayList<SqlNode>();
		do {
			// Calcite parses types, nullability and table-level constraints.
			// Lower a column's PRIMARY KEY suffix to the same constraint node.
			TableElement(elements);
			if (elements.getLast() instanceof SqlColumnDeclaration column && take(PRIMARY)) {
				expect(KEY);
				var pos = column.name.getParserPosition();
				elements.add(SqlDdlNodes.primary(pos, null, new SqlNodeList(List.of(column.name), pos)));
			}
		} while (take(COMMA));
		expect(RPAREN);
		var query = take(AS) ? OrderedQueryOrExpr(ExprContext.ACCEPT_QUERY) : null;
		var pos = name.getParserPosition();
		return SqlDdlNodes.createTable(pos, false, conditional, name, new SqlNodeList(elements, pos), query);
	}

	// Leave LIKE, untyped CREATE TABLE AS and other DDL to Calcite.
	private boolean tableWithColumns() {
		if (getToken(1).kind != CREATE || getToken(2).kind != TABLE) return false;
		int i = getToken(3).kind == IF ? 7 : 4;
		while (getToken(i).kind == DOT) i += 2;
		return getToken(i).kind == LPAREN;
	}

	private boolean indexStatement() {
		int first = getToken(1).kind;
		if (first != CREATE && first != DROP) return false;
		int next = first == CREATE && getToken(2).kind == UNIQUE ? 3 : 2;
		return "INDEX".equalsIgnoreCase(getToken(next).image);
	}

	private boolean take(int kind) {
		if (getToken(1).kind != kind) return false;
		getNextToken();
		return true;
	}

	private void expect(int kind) throws ParseException {
		if (!take(kind)) throw new ParseException(getToken(0), new int[][] {{kind}}, tokenImage);
	}

	private Statement index() throws ParseException {
		boolean create = getNextToken().kind == CREATE;
		boolean unique = create && take(UNIQUE);
		getNextToken(); // INDEX
		if (!create) {
			boolean conditional = IfExistsOpt();
			return new Statement(CompoundIdentifier(), null, false, conditional, List.of());
		}
		boolean conditional = IfNotExistsOpt();
		var name = SimpleIdentifier();
		expect(ON);
		var table = CompoundIdentifier();
		expect(LPAREN);
		var columns = new ArrayList<IndexDdl.Column>();
		do {
			String column = SimpleIdentifier().getSimple();
			boolean descending = take(DESC);
			if (!descending) take(ASC);
			columns.add(new IndexDdl.Column(column, descending));
		} while (take(COMMA));
		expect(RPAREN);
		return new Statement(name, table, unique, conditional, List.copyOf(columns));
	}

	static final class Statement extends SqlDdl {
		private static final SqlSpecialOperator CREATE_OP = new SqlSpecialOperator("CREATE INDEX", SqlKind.CREATE_INDEX);
		private static final SqlSpecialOperator DROP_OP = new SqlSpecialOperator("DROP INDEX", SqlKind.DROP_INDEX);
		final SqlIdentifier name, table;
		final boolean unique, conditional;
		final List<IndexDdl.Column> columns;

		Statement(SqlIdentifier name, SqlIdentifier table, boolean unique, boolean conditional, List<IndexDdl.Column> columns) {
			super(table == null ? DROP_OP : CREATE_OP, name.getParserPosition());
			this.name = name;
			this.table = table;
			this.unique = unique;
			this.conditional = conditional;
			this.columns = columns;
		}

		@Override public List<SqlNode> getOperandList() {
			return table == null ? List.of(name) : List.of(name, table);
		}

		@Override public void unparse(SqlWriter writer, int leftPrec, int rightPrec) {
			writer.keyword(table == null ? "DROP INDEX" : unique ? "CREATE UNIQUE INDEX" : "CREATE INDEX");
			if (conditional) writer.keyword(table == null ? "IF EXISTS" : "IF NOT EXISTS");
			name.unparse(writer, 0, 0);
			if (table == null) return;
			writer.keyword("ON");
			table.unparse(writer, 0, 0);
			var frame = writer.startList("(", ")");
			for (var column : columns) {
				writer.sep(",");
				writer.identifier(column.name(), true);
				if (column.descending()) writer.keyword("DESC");
			}
			writer.endList(frame);
		}
	}
}
