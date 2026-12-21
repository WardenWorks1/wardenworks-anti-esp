package dev.wardenworks.antiesp.los;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LineOfSightTest {
	/** A tiny voxel world: a set of solid blocks. */
	static final class Grid implements Raycast.Occluder {
		final Set<Long> solid = new HashSet<>();

		static long key(int x, int y, int z) {
			return ((long) x & 0x1FFFFF) | (((long) y & 0x1FFFFF) << 21) | (((long) z & 0x1FFFFF) << 42);
		}

		Grid set(int x, int y, int z) {
			solid.add(key(x, y, z));
			return this;
		}

		Grid wall(int x, int y0, int y1, int z0, int z1) {
			for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) set(x, y, z);
			return this;
		}

		@Override
		public boolean occludes(int x, int y, int z) {
			return solid.contains(key(x, y, z));
		}

		/** Slow but obviously correct: sample the segment every 1/1000 block. */
		boolean bruteClear(double ox, double oy, double oz, double tx, double ty, double tz) {
			int sx = Raycast.floor(ox), sy = Raycast.floor(oy), sz = Raycast.floor(oz);
			int ex = Raycast.floor(tx), ey = Raycast.floor(ty), ez = Raycast.floor(tz);
			int n = 20000;
			for (int i = 1; i < n; i++) {
				double t = i / (double) n;
				int x = Raycast.floor(ox + (tx - ox) * t), y = Raycast.floor(oy + (ty - oy) * t), z = Raycast.floor(oz + (tz - oz) * t);
				if ((x == sx && y == sy && z == sz) || (x == ex && y == ey && z == ez)) continue;
				if (occludes(x, y, z)) return false;
			}
			return true;
		}
	}

	static LineOfSight.Origins eye(double x, double y, double z) {
		LineOfSight.Origins o = new LineOfSight.Origins();
		o.add(x, y, z);
		return o;
	}

	@Test
	void openFieldIsClear() {
		Grid g = new Grid();
		assertTrue(Raycast.clear(g, 0.5, 1.6, 0.5, 30.5, 1.6, 7.5));
	}

	@Test
	void wallBlocks() {
		Grid g = new Grid().wall(10, 0, 5, -5, 5);
		assertFalse(Raycast.clear(g, 0.5, 1.6, 0.5, 20.5, 1.0, 0.5));
	}

	@Test
	void startAndEndBlocksAreIgnored() {
		Grid g = new Grid().set(0, 1, 0).set(5, 1, 0);
		assertTrue(Raycast.clear(g, 0.5, 1.5, 0.5, 5.5, 1.5, 0.5));
	}

	@Test
	void negativeCoordinates() {
		Grid g = new Grid().wall(-10, -70, -60, -20, -10);
		assertFalse(Raycast.clear(g, -0.5, -64.4, -15.5, -20.5, -64.0, -15.2));
		assertTrue(Raycast.clear(g, -0.5, -64.4, -15.5, -20.5, -64.0, -30.2));
	}

	@Test
	void matchesBruteForceOnRandomWorlds() {
		Random r = new Random(42);
		for (int world = 0; world < 40; world++) {
			Grid g = new Grid();
			for (int i = 0; i < 400; i++) g.set(r.nextInt(24) - 12, r.nextInt(12) - 6, r.nextInt(24) - 12);
			for (int ray = 0; ray < 300; ray++) {
				double ox = r.nextDouble() * 24 - 12, oy = r.nextDouble() * 12 - 6, oz = r.nextDouble() * 24 - 12;
				double tx = r.nextDouble() * 24 - 12, ty = r.nextDouble() * 12 - 6, tz = r.nextDouble() * 24 - 12;
				boolean fast = Raycast.clear(g, ox, oy, oz, tx, ty, tz);
				boolean slow = g.bruteClear(ox, oy, oz, tx, ty, tz);
				if (fast != slow) {
					// The only allowed difference is a ray grazing exactly along a block edge.
					boolean nudged = g.bruteClear(ox + 1e-4, oy + 1e-4, oz + 1e-4, tx + 1e-4, ty + 1e-4, tz + 1e-4);
					boolean nudged2 = g.bruteClear(ox - 1e-4, oy - 1e-4, oz - 1e-4, tx - 1e-4, ty - 1e-4, tz - 1e-4);
					assertTrue(fast == nudged || fast == nudged2, "ray " + ox + "," + oy + "," + oz + " -> " + tx + "," + ty + "," + tz);
				}
			}
		}
	}

	@Test
	void playerBehindWallIsHidden() {
		Grid g = new Grid().wall(10, -1, 6, -6, 6);
		// target player box at x=20
		assertFalse(LineOfSight.canSeeEntityBox(eye(0.5, 1.62, 0.5), g, 19.7, 0, 0.2, 20.3, 1.8, 0.8, 2, true));
	}

	@Test
	void peekingAroundTheEdgeIsVisible() {
		Grid g = new Grid().wall(10, -1, 6, -6, 6);
		// target stands far enough past the end of the wall (wall ends at z = 7)
		assertTrue(LineOfSight.canSeeEntityBox(eye(0.5, 1.62, 0.5), g, 19.7, 0, 13.2, 20.3, 1.8, 13.8, 2, true));
		// one step closer to the wall's line and it's hidden again
		assertFalse(LineOfSight.canSeeEntityBox(eye(0.5, 1.62, 0.5), g, 19.7, 0, 9.2, 20.3, 1.8, 9.8, 2, true));
	}

	@Test
	void headOverTheWallIsVisible() {
		Grid g = new Grid().wall(10, -1, 0, -6, 6); // wall top at y=1, eyes at 1.62
		assertTrue(LineOfSight.canSeeEntityBox(eye(0.5, 1.62, 0.5), g, 11.7, 0, 0.2, 12.3, 1.8, 0.8, 2, true));
	}

	@Test
	void entityStuckInsideBlocksIsHidden() {
		Grid g = new Grid();
		for (int x = 19; x <= 21; x++) for (int y = -1; y <= 3; y++) for (int z = -1; z <= 1; z++) g.set(x, y, z);
		assertFalse(LineOfSight.canSeeEntityBox(eye(0.5, 1.62, 0.5), g, 19.7, 0, 0.2, 20.3, 1.8, 0.8, 2, true));
	}

	@Test
	void entityHalfInAWallWithHeadOutIsVisible() {
		Grid g = new Grid();
		// Feet block and its corners are solid, the head block is open.
		for (int x = 19; x <= 21; x++) for (int z = -1; z <= 1; z++) g.set(x, 0, z);
		assertTrue(LineOfSight.canSeeEntityBox(eye(0.5, 1.62, 0.5), g, 19.7, 0, 0.2, 20.3, 1.8, 0.8, 2, true));
	}

	@Test
	void chestInClosedRoomIsHidden() {
		Grid g = new Grid();
		// 5x5x5 hollow stone room from 10..14
		for (int x = 10; x <= 14; x++) for (int y = 0; y <= 4; y++) for (int z = 10; z <= 14; z++) {
			if (x == 10 || x == 14 || y == 0 || y == 4 || z == 10 || z == 14) g.set(x, y, z);
		}
		assertFalse(LineOfSight.canSeeBlockBox(eye(0.5, 2.62, 0.5), g, 12, 1, 12, 13, 2, 13, 2, true));
	}

	@Test
	void chestSeenThroughDoorway() {
		Grid g = new Grid();
		for (int x = 10; x <= 14; x++) for (int y = 0; y <= 4; y++) for (int z = 10; z <= 14; z++) {
			if (x == 10 || x == 14 || y == 0 || y == 4 || z == 10 || z == 14) g.set(x, y, z);
		}
		g.solid.remove(Grid.key(12, 1, 10));
		g.solid.remove(Grid.key(12, 2, 10));
		assertTrue(LineOfSight.canSeeBlockBox(eye(12.5, 2.62, 0.5), g, 12, 1, 12, 13, 2, 13, 2, true));
	}

	@Test
	void buriedBarrelIsHiddenEvenNextToPlayer() {
		Grid g = new Grid();
		for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
			if (dx != 0 || dy != 0 || dz != 0) g.set(5 + dx, 1 + dy, 5 + dz);
		}
		assertFalse(LineOfSight.canSeeBlockBox(eye(0.5, 1.62, 0.5), g, 5, 1, 5, 6, 2, 6, 2, true));
	}

	@Test
	void barrelOnTheFloorIsVisible() {
		Grid g = new Grid();
		for (int x = -5; x <= 15; x++) for (int z = -5; z <= 15; z++) g.set(x, 0, z);
		g.set(8, 1, 8); // the barrel itself is a full block
		assertTrue(LineOfSight.canSeeBlockBox(eye(0.5, 2.62, 0.5), g, 8, 1, 8, 9, 2, 9, 2, true));
	}

	@Test
	void f5CameraCanSeeOverWall() {
		Grid g = new Grid().wall(3, 0, 1, -6, 6); // wall top at y=2, just above the eyes' line to the target
		LineOfSight.Origins o = eye(0.5, 1.62, 0.5);
		// camera 4 blocks behind and looking down from above: put it above the wall height
		LineOfSight.addClipped(o, g, 0.5, 1.62, 0.5, -0.6, 0.8, 0, 4.0, 0.5);
		assertFalse(LineOfSight.canSeeEntityBox(o, g, 4.7, 0, 0.2, 5.3, 1.8, 0.8, 2, false));
		assertTrue(LineOfSight.canSeeEntityBox(o, g, 4.7, 0, 0.2, 5.3, 1.8, 0.8, 2, true));
	}
}
