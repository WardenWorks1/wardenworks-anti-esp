package dev.wardenworks.antiesp.core;

/**
 * Is this one block in sight of an eye, and could it be aimed at? A few lines from the eye to points of the block (the
 * closest one first), walked block by block. What of a whole cave is in sight is worked out by Beams.
 */
final class CaveSight {
	private CaveSight() {
	}

	/**
	 * Nothing solid strictly between a (the eye) and b (the blocks holding a and b don't count). Walked from both ends at
	 * once, a block at a time each: a blocked line is usually blocked close to one end (the walls of a shaft or tunnel
	 * around the eye, or the corner a block is around), so it's given up on after a few steps either way.
	 */
	static boolean clear(CaveMap m, double ax, double ay, double az, double bx, double by, double bz) {
		return clear(m, ax, ay, az, bx, by, bz, false);
	}

	/** `unknown`: do chunks that aren't known let light through? */
	static boolean clear(CaveMap m, double ax, double ay, double az, double bx, double by, double bz, boolean unknown) {
		int x = Keys.floor(ax), y = Keys.floor(ay), z = Keys.floor(az);
		int ux = Keys.floor(bx), uy = Keys.floor(by), uz = Keys.floor(bz);
		int left = Math.abs(ux - x) + Math.abs(uy - y) + Math.abs(uz - z) - 1; // blocks in between
		if (left <= 0) return true;
		double dx = bx - ax, dy = by - ay, dz = bz - az;
		int sx = dx > 0 ? 1 : dx < 0 ? -1 : 0, sy = dy > 0 ? 1 : dy < 0 ? -1 : 0, sz = dz > 0 ? 1 : dz < 0 ? -1 : 0;
		double inf = Double.POSITIVE_INFINITY;
		double tdx = sx != 0 ? 1.0 / Math.abs(dx) : inf, tdy = sy != 0 ? 1.0 / Math.abs(dy) : inf, tdz = sz != 0 ? 1.0 / Math.abs(dz) : inf;
		// From a towards b...
		double tmx = sx > 0 ? (x + 1 - ax) * tdx : sx < 0 ? (ax - x) * tdx : inf;
		double tmy = sy > 0 ? (y + 1 - ay) * tdy : sy < 0 ? (ay - y) * tdy : inf;
		double tmz = sz > 0 ? (z + 1 - az) * tdz : sz < 0 ? (az - z) * tdz : inf;
		// ...and from b back towards a.
		double umx = sx > 0 ? (bx - ux) * tdx : sx < 0 ? (ux + 1 - bx) * tdx : inf;
		double umy = sy > 0 ? (by - uy) * tdy : sy < 0 ? (uy + 1 - by) * tdy : inf;
		double umz = sz > 0 ? (bz - uz) * tdz : sz < 0 ? (uz + 1 - bz) * tdz : inf;
		// Each end keeps its current section's bits at hand (null: not known, so solid).
		int csx = Integer.MIN_VALUE, csy = 0, csz = 0, dsx = Integer.MIN_VALUE, dsy = 0, dsz = 0;
		long[] see = null, see2 = null;
		while (true) {
			if (tmx < tmy) {
				if (tmx < tmz) {
					x += sx;
					tmx += tdx;
				} else {
					z += sz;
					tmz += tdz;
				}
			} else if (tmy < tmz) {
				y += sy;
				tmy += tdy;
			} else {
				z += sz;
				tmz += tdz;
			}
			if (y >= m.minY && y <= m.maxY) {
				int qx = x >> 4, qy = y >> 4, qz = z >> 4;
				if (qx != csx || qy != csy || qz != csz) {
					csx = qx;
					csy = qy;
					csz = qz;
					see = m.section(qx, qy, qz);
				}
				int i = Bits.index(x, y, z);
				if (see == null ? !unknown : (see[i >> 6] & 1L << i) == 0) return false;
			}
			if (--left == 0) return true;
			if (umx < umy) {
				if (umx < umz) {
					ux -= sx;
					umx += tdx;
				} else {
					uz -= sz;
					umz += tdz;
				}
			} else if (umy < umz) {
				uy -= sy;
				umy += tdy;
			} else {
				uz -= sz;
				umz += tdz;
			}
			if (uy >= m.minY && uy <= m.maxY) {
				int qx = ux >> 4, qy = uy >> 4, qz = uz >> 4;
				if (qx != dsx || qy != dsy || qz != dsz) {
					dsx = qx;
					dsy = qy;
					dsz = qz;
					see2 = m.section(qx, qy, qz);
				}
				int i = Bits.index(ux, uy, uz);
				if (see2 == null ? !unknown : (see2[i >> 6] & 1L << i) == 0) return false;
			}
			if (--left == 0) return true;
		}
	}

	/** Grid used for the points of a block that get a line: the same 5 steps per side the tests check. */
	private static double snap(double t) {
		if (t <= 0.05) return 0.05;
		if (t >= 0.95) return 0.95;
		return 0.05 + 0.225 * Math.round((t - 0.05) / 0.225);
	}

	/** Can the eye see any part of this see-through block (air, water, glass...)? */
	static boolean seesOpen(CaveMap m, double ex, double ey, double ez, int x, int y, int z) {
		if (Keys.floor(ex) == x && Keys.floor(ey) == y && Keys.floor(ez) == z) return true;
		double px = x + snap(ex - x), py = y + snap(ey - y), pz = z + snap(ez - z);
		if (clear(m, ex, ey, ez, px, py, pz)) return true;
		if (clear(m, ex, ey, ez, x + 0.5, y + 0.5, z + 0.5)) return true;
		// The corners, nearest ones first (the far one can only be seen through the others' sides).
		double fx = ex < x + 0.5 ? 0.95 : 0.05, fy = ey < y + 0.5 ? 0.95 : 0.05, fz = ez < z + 0.5 ? 0.95 : 0.05;
		for (int c = 0; c < 7; c++) {
			double cx = (c & 1) != 0 ? fx : 1 - fx, cy = (c & 2) != 0 ? fy : 1 - fy, cz = (c & 4) != 0 ? fz : 1 - fz;
			if (clear(m, ex, ey, ez, x + cx, y + cy, z + cz)) return true;
		}
		return false;
	}

	/**
	 * Can the eye see a side of this solid block? Only sides facing the eye with something see-through in front count.
	 * Points are just outside the side (in the block in front), like the tests check.
	 */
	static boolean seesSolid(CaveMap m, double ex, double ey, double ez, int x, int y, int z) {
		if (Keys.floor(ex) == x && Keys.floor(ey) == y && Keys.floor(ez) == z) return true;
		for (int d = 0; d < 6; d++) {
			int ax = d >> 1; // 0 = x, 1 = y, 2 = z
			boolean pos = (d & 1) == 0;
			double plane = ax == 0 ? x : ax == 1 ? y : z;
			double e = ax == 0 ? ex : ax == 1 ? ey : ez;
			if (pos ? e <= plane + 1 : e >= plane) continue; // facing away
			int nx = x + (ax == 0 ? (pos ? 1 : -1) : 0), ny = y + (ax == 1 ? (pos ? 1 : -1) : 0), nz = z + (ax == 2 ? (pos ? 1 : -1) : 0);
			if (!m.open(nx, ny, nz)) continue; // covered on that side
			double w = pos ? plane + 1.05 : plane - 0.05;
			// The side's two other axes.
			double eu = ax == 0 ? ey : ex, ev = ax == 2 ? ey : ez;
			int bu = ax == 0 ? y : x, bv = ax == 2 ? y : z;
			double su = snap(eu - bu), sv = snap(ev - bv);
			if (side(m, ex, ey, ez, ax, w, bu + su, bv + sv)) return true;
			if ((su != 0.5 || sv != 0.5) && side(m, ex, ey, ez, ax, w, bu + 0.5, bv + 0.5)) return true;
			for (int c = 0; c < 4; c++) {
				double cu = (c & 1) != 0 ? 0.95 : 0.05, cv = (c & 2) != 0 ? 0.95 : 0.05;
				if (cu == su && cv == sv) continue;
				if (side(m, ex, ey, ez, ax, w, bu + cu, bv + cv)) return true;
			}
		}
		return false;
	}

	private static boolean side(CaveMap m, double ex, double ey, double ez, int axis, double w, double u, double v) {
		return switch (axis) {
			case 0 -> clear(m, ex, ey, ez, w, u, v);
			case 1 -> clear(m, ex, ey, ez, u, w, v);
			default -> clear(m, ex, ey, ez, u, v, w);
		};
	}

	/** Can the eye see this block at all (whatever it is now)? */
	static boolean sees(CaveMap m, Vec eye, int x, int y, int z) {
		return m.open(x, y, z) ? seesOpen(m, eye.x, eye.y, eye.z, x, y, z) : seesSolid(m, eye.x, eye.y, eye.z, x, y, z);
	}

	/** Is there lava at this block (read from the real world)? */
	interface Lava {
		boolean at(int x, int y, int z);
	}

	/**
	 * Could this player be aiming at this block? It has to have a side facing their eye (give or take the half block
	 * the server's idea of their eye can be behind) with air in front that they have for real. A real client can only
	 * aim at blocks like that, so this tells nothing about blocks further in.
	 */
	static boolean aimable(CaveView cv, CaveMap m, Vec eye, int x, int y, int z, Lava lava) {
		final double slack = 0.6;
		for (int d = 0; d < 6; d++) {
			int ax = d >> 1;
			boolean pos = (d & 1) == 0;
			double plane = ax == 0 ? x : ax == 1 ? y : z;
			double e = ax == 0 ? eye.x : ax == 1 ? eye.y : eye.z;
			if (pos ? e < plane + 1 - slack : e > plane + slack) continue;
			int nx = x + (ax == 0 ? (pos ? 1 : -1) : 0), ny = y + (ax == 1 ? (pos ? 1 : -1) : 0), nz = z + (ax == 2 ? (pos ? 1 : -1) : 0);
			if (ny < m.minY || ny > m.maxY) return true;
			// Lava doesn't stop the crosshair (you can mine through it), so lava they have for real counts too.
			if ((m.open(nx, ny, nz) || lava.at(nx, ny, nz)) && !Caves.covered(cv, m.minSection, nx, ny, nz)) return true;
		}
		return false;
	}
}
