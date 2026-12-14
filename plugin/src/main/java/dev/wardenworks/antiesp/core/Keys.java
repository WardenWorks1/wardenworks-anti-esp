package dev.wardenworks.antiesp.core;

/** Packed block, section and chunk positions, packed the same way the game does. */
public final class Keys {
	private Keys() {
	}

	public static long pos(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFFL);
	}

	public static int x(long p) {
		return (int) (p >> 38);
	}

	public static int y(long p) {
		return (int) (p << 52 >> 52);
	}

	public static int z(long p) {
		return (int) (p << 26 >> 38);
	}

	public static long section(int x, int y, int z) {
		return ((long) (x & 0x3FFFFF) << 42) | (y & 0xFFFFFL) | ((long) (z & 0x3FFFFF) << 20);
	}

	public static long sectionOf(int bx, int by, int bz) {
		return section(bx >> 4, by >> 4, bz >> 4);
	}

	public static int sx(long k) {
		return (int) (k >> 42);
	}

	public static int sy(long k) {
		return (int) (k << 44 >> 44);
	}

	public static int sz(long k) {
		return (int) (k << 22 >> 42);
	}

	public static long chunk(int x, int z) {
		return (x & 0xFFFFFFFFL) | ((z & 0xFFFFFFFFL) << 32);
	}

	public static long chunkOfPos(long pos) {
		return chunk(x(pos) >> 4, z(pos) >> 4);
	}

	public static int cx(long k) {
		return (int) k;
	}

	public static int cz(long k) {
		return (int) (k >>> 32);
	}

	public static int floor(double v) {
		int i = (int) v;
		return v < i ? i - 1 : i;
	}

	/** Section-relative index in a multi block change: x << 8 | z << 4 | y. */
	public static short rel(int x, int y, int z) {
		return (short) ((x & 15) << 8 | (z & 15) << 4 | (y & 15));
	}
}
