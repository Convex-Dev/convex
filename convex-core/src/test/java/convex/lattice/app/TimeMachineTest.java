package convex.lattice.app;

import static convex.lattice.app.TimeMachineExample.launch;
import static org.junit.jupiter.api.Assertions.*;

import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;

import convex.core.data.Strings;
import convex.lattice.cursor.ReadOnlyCursorException;

/** Each example starts with a fresh mission and uses only logical time. */
class TimeMachineTest {
	@Test void rewindRestoresTheWholeRootIncludingTheHistorySoFar() {
		var mission=launch();
		mission.fly(5,"Moon",10);
		var moon=mission.value();
		mission.fly(12,"Mars",25);

		var past=mission.asOf(7);
		assertEquals(5,past.day());
		assertEquals(90,past.fuel());
		assertEquals(Strings.create("Earth -> Moon").toBlob(),past.files().resolve("flight.txt").data());
		assertEquals(2,past.saves());
		assertEquals(moon.getHash(),past.value().getHash());
		assertTrue(past.files().isReadOnly());
		assertThrows(ReadOnlyCursorException.class,() -> past.fly(8,"Venus",20));
		assertEquals(moon,past.value());
	}

	@Test void twoRoutesShareTheirPastAndCanKeepFlyingIndependently() {
		var original=launch();
		original.fly(5,"Moon",10);
		original.fly(12,"Mars",25);
		var past=original.asOf(5);
		var branch=past.fork();
		branch.fly(9,"Venus",20);
		branch.fly(10,"Mercury",15);
		original.fly(20,"Ceres",30);

		assertEquals(past.value(),branch.asOf(5).value());
		assertEquals("Earth -> Moon -> Venus",branch.asOf(9).log());
		assertEquals("Earth -> Moon -> Mars",original.asOf(12).log());
		assertThrows(ReadOnlyCursorException.class,branch::sync);
		assertEquals("Earth -> Moon -> Venus -> Mercury",branch.log());
		assertEquals(55,branch.fuel());
		assertEquals("Earth -> Moon -> Mars -> Ceres",original.log());
		assertEquals(35,original.fuel());
		assertEquals("Earth -> Moon",past.log());
	}

	@Test void recoverADeletedFileWithoutRestoringItOnTheLiveMission() {
		var mission=launch();
		var message=Strings.create("Look for ice").toBlob();
		mission.checkpoint(1,draft -> draft.files().resolve("orders.txt").setData(message));
		mission.checkpoint(2,draft -> draft.files().resolve("orders.txt").delete());

		var yesterday=mission.asOf(1);
		assertEquals(message,yesterday.files().resolve("orders.txt").data());
		assertFalse(mission.files().resolve("orders.txt").exists());
		assertEquals(100,mission.fuel());
	}

	@Test void aRefusedCheckpointRollsBackBothTheFileAndTheFuel() {
		var mission=launch();
		mission.fly(5,"Moon",10);
		var saved=mission.value();

		// The history rejects day 4 after both edits have run on the draft.
		assertThrows(IllegalArgumentException.class,() -> mission.fly(4,"Mars",25));
		assertSame(saved,mission.value());
		assertEquals("Earth -> Moon",mission.log());
		assertEquals(90,mission.fuel());
		assertEquals(2,mission.saves());
	}

	@Test void aDayIncludesEveryLandingOnThatDay() {
		var mission=launch();
		assertThrows(NoSuchElementException.class,() -> mission.asOf(-1));
		mission.fly(5,"Moon",10);
		mission.fly(5,"Gateway",1);
		var endOfDay=mission.value();
		mission.fly(6,"Mars",25);

		assertEquals("Earth",mission.asOf(4).log());
		assertEquals(endOfDay,mission.asOf(5).value());
		assertEquals(mission.value(),mission.asOf(100).value());
	}
}
