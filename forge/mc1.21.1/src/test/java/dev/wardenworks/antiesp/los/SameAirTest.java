package dev.wardenworks.antiesp.los;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SameAirTest {
	/** A closed box around (x, y, z), its walls `r` blocks away. */
	private static LineOfSightTest.Grid box(LineOfSightTest.Grid g, int x, int y, int z, int r) {
		for (int i = -r; i <= r; i++) for (int j = -r; j <= r; j++) {
			g.set(x + i, y + j, z - r).set(x + i, y + j, z + r).set(x + i, y - r, z + j).set(x + i, y + r, z + j).set(x - r, y + i, z + j).set(x + r, y + i, z + j);
		}
		return g;
	}

	private static boolean both(LineOfSightTest.Grid g, double x, double y, double z) {
		boolean r = SameAir.connected(g, 0.5, 65.6, 0.5, x, y, z);
		assertTrue(r == SameAir.connected(g, x, y, z, 0.5, 65.6, 0.5), "the same both ways");
		return r;
	}

	@Test
	void openAir() {
		LineOfSightTest.Grid g = new LineOfSightTest.Grid();
		assertTrue(both(g, 29.5, 65.6, 0.5));
		assertTrue(SameAir.steps() < 100, "found right away: " + SameAir.steps());
		assertTrue(both(g, -20.5, 70.6, -20.5));
		assertTrue(both(g, 0.5, 65.6, 0.5));
	}

	@Test
	void roundAWall() {
		LineOfSightTest.Grid g = new LineOfSightTest.Grid().wall(10, 50, 72, -8, 8);
		assertTrue(both(g, 25.5, 65.6, 0.5));
	}

	@Test
	void closedRoom() {
		LineOfSightTest.Grid g = box(new LineOfSightTest.Grid(), 15, 65, 0, 3);
		assertFalse(both(g, 15.5, 65.6, 0.5));
		g.solid.remove(LineOfSightTest.Grid.key(18, 65, 0)); // a hole on the far side
		assertTrue(both(g, 15.5, 65.6, 0.5));
	}

	@Test
	void boxedInYourself() {
		LineOfSightTest.Grid g = box(new LineOfSightTest.Grid(), 0, 65, 0, 2);
		assertFalse(both(g, 12.5, 65.6, 0.5));
	}

	@Test
	void blocks() {
		LineOfSightTest.Grid g = box(new LineOfSightTest.Grid(), 15, 65, 0, 3).set(5, 64, 5).set(15, 65, 0);
		assertTrue(SameAir.touches(g, 0.5, 65.6, 0.5, 5, 64, 5, 2000), "out in the open");
		assertTrue(SameAir.touches(g, 0.5, 65.6, 0.5, 18, 65, 0, 2000), "the back of the closed room");
		assertFalse(SameAir.touches(g, 0.5, 65.6, 0.5, 15, 65, 0, 2000), "inside the closed room");
	}

	@Test
	void insideABlockOrTooFar() {
		LineOfSightTest.Grid g = new LineOfSightTest.Grid().set(12, 65, 0);
		assertFalse(both(g, 12.5, 65.6, 0.5));
		assertFalse(both(g, 90.5, 65.6, 0.5));
	}
}
