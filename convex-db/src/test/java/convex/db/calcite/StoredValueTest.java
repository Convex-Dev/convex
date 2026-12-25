package convex.db.calcite;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;

import org.junit.jupiter.api.Test;

import convex.core.data.Strings;
import convex.core.data.prim.CVMBigInteger;
import convex.core.data.prim.CVMLong;
import convex.db.ConvexDB;
import convex.db.jdbc.ConvexDriver;
import convex.db.lattice.RowLWW;

class StoredValueTest {
	@Test
	void jsonTextSurvivesAnUpdateOfAnotherColumn() throws Exception {
		var db = ConvexDB.create(RowLWW::merge).database("MAIN");
		var tables = db.tables();
		tables.createTable("ITEMS", new String[] {"ID", "DOC", "N"},
				new ConvexType[] {ConvexType.INTEGER, ConvexType.JSON, ConvexType.INTEGER});
		var json = Strings.create("{\"x\":1}");
		tables.insert("ITEMS", 1, json, 0);
		try (var c = ConvexDriver.connect(db); var s = c.createStatement()) {
			assertEquals(1, s.executeUpdate("UPDATE items SET n=1 WHERE id=1"));
		}
		assertEquals(json, tables.selectByKey("ITEMS", CVMLong.ONE).get(1));
		assertEquals(json.toString(), ConvexType.JSON.toJava(json));
	}

	@Test
	void checkIntegerValuesBeforeNarrowing() {
		var one = CVMBigInteger.wrap(BigInteger.ONE);
		assertEquals(1L, ConvexType.INTEGER.toJava(ConvexType.INTEGER.toCell(one)));
		assertEquals(new Timestamp(1), ConvexType.TIMESTAMP.toJava(ConvexType.TIMESTAMP.toCell(one)));
		var big = BigInteger.ONE.shiftLeft(64).add(BigInteger.ONE);
		var overflow = assertThrows(IllegalArgumentException.class, () -> ConvexType.INTEGER.toCell(big));
		assertEquals("22003", assertInstanceOf(java.sql.SQLException.class, overflow.getCause()).getSQLState());
		assertThrows(IllegalArgumentException.class, () -> ConvexType.TIMESTAMP.toCell(new BigDecimal(big)));
		assertThrows(IllegalArgumentException.class, () -> ConvexType.INTEGER.toCell(Double.NaN));
		assertThrows(IllegalArgumentException.class, () -> ConvexType.INTEGER.toCell(0x1p63));
		assertEquals(Long.MIN_VALUE, ConvexType.INTEGER.toJava(ConvexType.INTEGER.toCell(-0x1p63)));
		assertEquals(CVMLong.ZERO, ConvexType.INTEGER.toCell(new BigDecimal("1E-100000000")));
		assertEquals(CVMLong.ONE, ConvexType.INTEGER.toCell(new BigDecimal("1.9")));
		assertEquals(big, ConvexType.BIGINT.toJava(ConvexType.BIGINT.toCell(big)));
	}
}
