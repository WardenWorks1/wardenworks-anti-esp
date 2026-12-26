package dev.wardenworks.antiesp.los;

/**
 * Voxel walk (Amanatides & Woo) between two points. Pure Java so it can be unit tested without Minecraft.
 */
public final class Raycast {
	/** Something that says if the block at x, y, z blocks sight. */
	@FunctionalInterface
	public interface Occluder {
		boolean occludes(int x, int y, int z);

		/** See Raycast.clear. Here so a world that knows its blocks can do it faster. */
		default boolean clear(double ox, double oy, double oz, double tx, double ty, double tz) {
			return Raycast.clear(this, ox, oy, oz, tx, ty, tz);
		}
	}

	private Raycast() {
	}

	/**
	 * True when nothing blocks the line from the start to the end point.
	 * The start block and the end block are never checked: the caller makes sure the end point
	 * isn't inside a solid block, and an eye stuck in a block shouldn't blind the player.
	 */
	public static boolean clear(Occluder occ, double ox, double oy, double oz, double tx, double ty, double tz) {
		int x = floor(ox), y = floor(oy), z = floor(oz);
		final int ex = floor(tx), ey = floor(ty), ez = floor(tz);
		if (x == ex && y == ey && z == ez) return true;

		final double dx = tx - ox, dy = ty - oy, dz = tz - oz;
		final int sx = dx > 0 ? 1 : dx < 0 ? -1 : 0;
		final int sy = dy > 0 ? 1 : dy < 0 ? -1 : 0;
		final int sz = dz > 0 ? 1 : dz < 0 ? -1 : 0;
		final double tdx = sx != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
		final double tdy = sy != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
		final double tdz = sz != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
		double tmx = sx > 0 ? (x + 1 - ox) * tdx : sx < 0 ? (ox - x) * tdx : Double.POSITIVE_INFINITY;
		double tmy = sy > 0 ? (y + 1 - oy) * tdy : sy < 0 ? (oy - y) * tdy : Double.POSITIVE_INFINITY;
		double tmz = sz > 0 ? (z + 1 - oz) * tdz : sz < 0 ? (oz - z) * tdz : Double.POSITIVE_INFINITY;

		int steps = Math.abs(ex - x) + Math.abs(ey - y) + Math.abs(ez - z);
		while (steps-- > 0) {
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
			if (x == ex && y == ey && z == ez) return true;
			if (occ.occludes(x, y, z)) return false;
		}
		return true;
	}

	public static int floor(double v) {
		int i = (int) v;
		return v < i ? i - 1 : i;
	}
}
