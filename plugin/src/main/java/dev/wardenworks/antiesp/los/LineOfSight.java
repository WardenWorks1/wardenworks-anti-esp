package dev.wardenworks.antiesp.los;

/**
 * "Could this player see that box?" Rays go from every camera the player might be using
 * (eyes, eyes a moment from now, and the two third-person F5 cameras) to points on the box.
 * One clear ray is enough to count as visible.
 */
public final class LineOfSight {
	private LineOfSight() {
	}

	/** Camera positions for one player for one tick. Index 0 is always the eyes. */
	public static final class Origins {
		public final double[] xyz = new double[12];
		public int count;
		public long tick = Long.MIN_VALUE;

		public double eyeX() {
			return xyz[0];
		}

		public double eyeY() {
			return xyz[1];
		}

		public double eyeZ() {
			return xyz[2];
		}

		public void clear() {
			count = 0;
		}

		/** Changes whenever any origin moves, so cached results know when they're stale. */
		public long signature() {
			long h = count;
			for (int i = 0; i < count * 3; i++) h = h * 1_000_003L ^ Double.doubleToLongBits(xyz[i]);
			return h;
		}

		public double min(int axis) {
			double m = xyz[axis];
			for (int i = 1; i < count; i++) m = Math.min(m, xyz[i * 3 + axis]);
			return m;
		}

		public double max(int axis) {
			double m = xyz[axis];
			for (int i = 1; i < count; i++) m = Math.max(m, xyz[i * 3 + axis]);
			return m;
		}

		public void add(double x, double y, double z) {
			if (count >= 4) return;
			xyz[count * 3] = x;
			xyz[count * 3 + 1] = y;
			xyz[count * 3 + 2] = z;
			count++;
		}
	}

	/**
	 * Moves from (x,y,z) along (dx,dy,dz) (a unit vector) up to `max` blocks, stopping just before
	 * the first block that blocks sight, like the F5 camera does. Adds the result as an origin.
	 */
	public static void addClipped(Origins o, Raycast.Occluder occ, double x, double y, double z,
			double dx, double dy, double dz, double max) {
		double step = 0.25, dist = 0;
		while (dist + step <= max) {
			double nx = x + dx * (dist + step), ny = y + dy * (dist + step), nz = z + dz * (dist + step);
			if (occ.occludes(Raycast.floor(nx), Raycast.floor(ny), Raycast.floor(nz))) break;
			dist += step;
		}
		dist = Math.max(0, dist - 0.2);
		if (dist < 0.5) return; // no different from the eyes
		o.add(x + dx * dist, y + dy * dist, z + dz * dist);
	}

	public static double distanceToBox(double x, double y, double z,
			double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		double dx = Math.max(0, Math.max(minX - x, x - maxX));
		double dy = Math.max(0, Math.max(minY - y, y - maxY));
		double dz = Math.max(0, Math.max(minZ - z, z - maxZ));
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	private static boolean inside(Raycast.Occluder occ, double x, double y, double z) {
		return occ.occludes(Raycast.floor(x), Raycast.floor(y), Raycast.floor(z));
	}

	private static boolean anyRay(Raycast.Occluder occ, Origins o, int origins, double[] pts, int n) {
		for (int k = 0; k < origins; k++) {
			double ox = o.xyz[k * 3], oy = o.xyz[k * 3 + 1], oz = o.xyz[k * 3 + 2];
			for (int i = 0; i < n; i++) {
				if (Raycast.clear(occ, ox, oy, oz, pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2])) return true;
			}
		}
		return false;
	}

	/**
	 * For entities. detail 2 = center + 8 corners, 1 = center + 4 corners, 0 = center, top and bottom.
	 * Points stuck inside solid blocks are skipped. If every point is inside blocks we show the entity
	 * (fail-open, something odd is going on).
	 */
	public static boolean canSeeEntityBox(Origins o, Raycast.Occluder occ,
			double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
			int detail, boolean allOrigins) {
		double[] pts = new double[27];
		int n = 0;
		double cx = (minX + maxX) / 2, cy = (minY + maxY) / 2, cz = (minZ + maxZ) / 2;
		double[] cand;
		if (detail >= 2) {
			cand = new double[] {cx, cy, cz,
					minX, minY, minZ, maxX, minY, minZ, minX, minY, maxZ, maxX, minY, maxZ,
					minX, maxY, minZ, maxX, maxY, minZ, minX, maxY, maxZ, maxX, maxY, maxZ};
		} else if (detail == 1) {
			cand = new double[] {cx, cy, cz,
					minX, maxY, minZ, maxX, maxY, maxZ, maxX, minY, minZ, minX, minY, maxZ};
		} else {
			cand = new double[] {cx, cy, cz, cx, maxY - 0.05, cz, cx, minY + 0.05, cz};
		}
		for (int i = 0; i < cand.length; i += 3) {
			if (inside(occ, cand[i], cand[i + 1], cand[i + 2])) continue;
			pts[n * 3] = cand[i];
			pts[n * 3 + 1] = cand[i + 1];
			pts[n * 3 + 2] = cand[i + 2];
			n++;
		}
		if (n == 0) {
			// Every test point is inside a solid block. Look harder before deciding it's fully buried.
			pts = new double[27 * 3];
			for (int i = 0; i < 3; i++) {
				for (int j = 0; j < 3; j++) {
					for (int k = 0; k < 3; k++) {
						double x = minX + (maxX - minX) * (0.1 + 0.4 * i), y = minY + (maxY - minY) * (0.1 + 0.4 * j), z = minZ + (maxZ - minZ) * (0.1 + 0.4 * k);
						if (inside(occ, x, y, z)) continue;
						pts[n * 3] = x;
						pts[n * 3 + 1] = y;
						pts[n * 3 + 2] = z;
						n++;
					}
				}
			}
			// Completely inside solid blocks (stuck in a wall, buried by sand): nobody can see it.
			if (n == 0) return false;
		}
		return anyRay(occ, o, allOrigins ? o.count : 1, pts, n);
	}

	/** Grid points on a player's box are at most this far apart, so a strip of them round a corner still gets a point. */
	private static final double PLAYER_GRID = 0.5;
	/** Half the width of a name tag we look for (a short name is about a block wide). */
	private static final double TAG_HALF_WIDTH = 0.5;

	/**
	 * For players. The quick look (center + corners) first, then a grid of points over every face of the box turned
	 * toward a camera, so a player only partly in sight (round a corner, over a block, through a gap) still counts.
	 * Then the name tag: a strip from tagBottom to tagTop over the middle, as wide as a short name, facing the camera.
	 * tagTop <= tagBottom means no name tag. Points inside solid blocks are skipped, so a player fully behind a wall
	 * is still hidden.
	 */
	public static boolean canSeePlayerBox(Origins o, Raycast.Occluder occ,
			double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
			double tagBottom, double tagTop, boolean allOrigins) {
		if (canSeeEntityBox(o, occ, minX, minY, minZ, maxX, maxY, maxZ, 2, allOrigins)) return true;
		double cx = (minX + maxX) / 2, cz = (minZ + maxZ) / 2;
		int nx = steps(maxX - minX), ny = steps(maxY - minY), nz = steps(maxZ - minZ);
		int origins = allOrigins ? o.count : 1;
		for (int k = 0; k < origins; k++) {
			double ox = o.xyz[k * 3], oy = o.xyz[k * 3 + 1], oz = o.xyz[k * 3 + 2];
			// Sides facing the camera (x and z), then the top or the bottom.
			if (ox < minX && gridFace(occ, ox, oy, oz, 0, minX, minY, maxY, ny, minZ, maxZ, nz)) return true;
			if (ox > maxX && gridFace(occ, ox, oy, oz, 0, maxX, minY, maxY, ny, minZ, maxZ, nz)) return true;
			if (oz < minZ && gridFace(occ, ox, oy, oz, 2, minZ, minY, maxY, ny, minX, maxX, nx)) return true;
			if (oz > maxZ && gridFace(occ, ox, oy, oz, 2, maxZ, minY, maxY, ny, minX, maxX, nx)) return true;
			if (oy > maxY && gridFace(occ, ox, oy, oz, 1, maxY, minX, maxX, nx, minZ, maxZ, nz)) return true;
			if (oy < minY && gridFace(occ, ox, oy, oz, 1, minY, minX, maxX, nx, minZ, maxZ, nz)) return true;
			if (tagTop > tagBottom) {
				double dx = cx - ox, dz = cz - oz, len = Math.sqrt(dx * dx + dz * dz);
				double px = len > 1e-6 ? -dz / len : 1, pz = len > 1e-6 ? dx / len : 0;
				for (int j = 0; j < 2; j++) {
					double y = j == 0 ? tagBottom : tagTop;
					for (int i = -1; i <= 1; i++) {
						double x = cx + px * TAG_HALF_WIDTH * i, z = cz + pz * TAG_HALF_WIDTH * i;
						if (inside(occ, x, y, z)) continue;
						if (Raycast.clear(occ, ox, oy, oz, x, y, z)) return true;
					}
				}
			}
		}
		return false;
	}

	private static int steps(double len) {
		return Math.max(1, (int) Math.ceil(len / PLAYER_GRID - 1e-9));
	}

	/** A grid on one face: `plane` on `axis`, (a0..a1 in na steps) x (b0..b1 in nb steps) along the face. */
	private static boolean gridFace(Raycast.Occluder occ, double ox, double oy, double oz, int axis, double plane,
			double a0, double a1, int na, double b0, double b1, int nb) {
		for (int i = 0; i <= na; i++) {
			double a = a0 + (a1 - a0) * i / na;
			for (int j = 0; j <= nb; j++) {
				double b = b0 + (b1 - b0) * j / nb;
				double x, y, z;
				if (axis == 0) {
					x = plane;
					y = a;
					z = b;
				} else if (axis == 1) {
					x = a;
					y = plane;
					z = b;
				} else {
					x = b;
					y = a;
					z = plane;
				}
				if (inside(occ, x, y, z)) continue;
				if (Raycast.clear(occ, ox, oy, oz, x, y, z)) return true;
			}
		}
		return false;
	}

	/**
	 * For blocks (chests, barrels...). Only faces turned toward the camera count, and points sit just
	 * outside the face so the block itself (a barrel is a full block) doesn't block its own rays.
	 * A face pressed against a solid block can't be seen. A fully buried block is never visible.
	 */
	public static boolean canSeeBlockBox(Origins o, Raycast.Occluder occ,
			double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
			int detail, boolean allOrigins) {
		final double out = 0.05;
		double[] pts = new double[6 * 5 * 3];
		int origins = allOrigins ? o.count : 1;
		for (int k = 0; k < origins; k++) {
			double ox = o.xyz[k * 3], oy = o.xyz[k * 3 + 1], oz = o.xyz[k * 3 + 2];
			int n = 0;
			for (int face = 0; face < 6; face++) {
				int axis = face >> 1;
				boolean positive = (face & 1) == 1;
				double plane;
				double eyeAlong;
				if (axis == 0) {
					plane = positive ? maxX : minX;
					eyeAlong = ox;
				} else if (axis == 1) {
					plane = positive ? maxY : minY;
					eyeAlong = oy;
				} else {
					plane = positive ? maxZ : minZ;
					eyeAlong = oz;
				}
				// Back faces can't be seen.
				if (positive ? eyeAlong <= plane : eyeAlong >= plane) continue;
				double p = plane + (positive ? out : -out);
				double[][] uv = faceSamples(axis, minX, minY, minZ, maxX, maxY, maxZ, detail);
				for (double[] s : uv) {
					double x, y, z;
					if (axis == 0) {
						x = p;
						y = s[0];
						z = s[1];
					} else if (axis == 1) {
						x = s[0];
						y = p;
						z = s[1];
					} else {
						x = s[0];
						y = s[1];
						z = p;
					}
					if (inside(occ, x, y, z)) continue;
					pts[n * 3] = x;
					pts[n * 3 + 1] = y;
					pts[n * 3 + 2] = z;
					n++;
				}
			}
			for (int i = 0; i < n; i++) {
				if (Raycast.clear(occ, ox, oy, oz, pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2])) return true;
			}
		}
		return false;
	}

	/** Sample points on a face, as the two coordinates that run along the face. */
	private static double[][] faceSamples(int axis, double minX, double minY, double minZ,
			double maxX, double maxY, double maxZ, int detail) {
		double a0, a1, b0, b1;
		if (axis == 0) {
			a0 = minY;
			a1 = maxY;
			b0 = minZ;
			b1 = maxZ;
		} else if (axis == 1) {
			a0 = minX;
			a1 = maxX;
			b0 = minZ;
			b1 = maxZ;
		} else {
			a0 = minX;
			a1 = maxX;
			b0 = minY;
			b1 = maxY;
		}
		double ac = (a0 + a1) / 2, bc = (b0 + b1) / 2;
		if (detail < 2) return new double[][] {{ac, bc}};
		double ai = (a1 - a0) * 0.15, bi = (b1 - b0) * 0.15;
		return new double[][] {{ac, bc}, {a0 + ai, b0 + bi}, {a1 - ai, b0 + bi}, {a0 + ai, b1 - bi}, {a1 - ai, b1 - bi}};
	}
}
