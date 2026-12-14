package dev.wardenworks.antiesp.core;

/**
 * A 4096-bit set: one bit per block of a 16x16x16 chunk section, in the game's own order
 * (index = y << 8 | z << 4 | x), packed into 64 longs.
 *
 * FULL and EMPTY are shared and must never be changed. Code that edits a set copies those first.
 */
public final class Bits {
	public static final int WORDS = 64;
	public static final long[] FULL = filled(-1L);
	public static final long[] EMPTY = new long[WORDS];

	// Bits where x == 0 / x == 15 inside each 64-bit word (four rows of 16).
	private static final long X0 = 0x0001_0001_0001_0001L;
	private static final long X15 = 0x8000_8000_8000_8000L;

	private Bits() {
	}

	private static long[] filled(long v) {
		long[] b = new long[WORDS];
		java.util.Arrays.fill(b, v);
		return b;
	}

	public static int index(int x, int y, int z) {
		return (y & 15) << 8 | (z & 15) << 4 | (x & 15);
	}

	public static boolean get(long[] b, int i) {
		return b != null && (b[i >>> 6] & 1L << i) != 0;
	}

	public static void set(long[] b, int i) {
		b[i >>> 6] |= 1L << i;
	}

	public static void clear(long[] b, int i) {
		b[i >>> 6] &= ~(1L << i);
	}

	public static boolean isEmpty(long[] b) {
		if (b == null) return true;
		for (long w : b) if (w != 0) return false;
		return true;
	}

	public static boolean isFull(long[] b) {
		if (b == null) return false;
		for (long w : b) if (w != -1L) return false;
		return true;
	}

	public static int count(long[] b) {
		if (b == null) return 0;
		int n = 0;
		for (long w : b) n += Long.bitCount(w);
		return n;
	}

	/** A copy that's safe to edit. */
	public static long[] copy(long[] b) {
		return b == null ? new long[WORDS] : b.clone();
	}

	/** Replaces all-zero with null and all-ones with FULL, so callers can share them. */
	public static long[] compact(long[] b) {
		if (isEmpty(b)) return null;
		if (b != FULL && isFull(b)) return FULL;
		return b;
	}

	/** out = b plus every block touching b on one of its six sides (inside this section only). */
	public static void dilate(long[] b, long[] out) {
		for (int w = 0; w < WORDS; w++) {
			long v = b[w];
			long r = v | (v << 1) & ~X0 | (v >>> 1) & ~X15;
			r |= v << 16 | v >>> 16;
			if ((w & 3) != 0) r |= b[w - 1] >>> 48;
			if ((w & 3) != 3) r |= b[w + 1] << 48;
			if (w >= 4) r |= b[w - 4];
			if (w < WORDS - 4) r |= b[w + 4];
			out[w] = r;
		}
	}

	// Faces of a section, moved to the touching face of the next section over. Results are ORed into `into`.

	/** Blocks at x=15 become x=0 of the section to the east. */
	public static boolean east(long[] b, long[] into) {
		boolean any = false;
		for (int w = 0; w < WORDS; w++) {
			long v = (b[w] & X15) >>> 15;
			if (v != 0) {
				into[w] |= v;
				any = true;
			}
		}
		return any;
	}

	/** Blocks at x=0 become x=15 of the section to the west. */
	public static boolean west(long[] b, long[] into) {
		boolean any = false;
		for (int w = 0; w < WORDS; w++) {
			long v = (b[w] & X0) << 15;
			if (v != 0) {
				into[w] |= v;
				any = true;
			}
		}
		return any;
	}

	/** Blocks at z=15 become z=0 of the section to the south. */
	public static boolean south(long[] b, long[] into) {
		boolean any = false;
		for (int w = 3; w < WORDS; w += 4) {
			long v = b[w] >>> 48;
			if (v != 0) {
				into[w - 3] |= v;
				any = true;
			}
		}
		return any;
	}

	/** Blocks at z=0 become z=15 of the section to the north. */
	public static boolean north(long[] b, long[] into) {
		boolean any = false;
		for (int w = 0; w < WORDS; w += 4) {
			long v = b[w] << 48;
			if (v != 0) {
				into[w + 3] |= v;
				any = true;
			}
		}
		return any;
	}

	/** Blocks at y=15 become y=0 of the section above. */
	public static boolean up(long[] b, long[] into) {
		boolean any = false;
		for (int w = 0; w < 4; w++) {
			long v = b[WORDS - 4 + w];
			if (v != 0) {
				into[w] |= v;
				any = true;
			}
		}
		return any;
	}

	/** Blocks at y=0 become y=15 of the section below. */
	public static boolean down(long[] b, long[] into) {
		boolean any = false;
		for (int w = 0; w < 4; w++) {
			long v = b[w];
			if (v != 0) {
				into[WORDS - 4 + w] |= v;
				any = true;
			}
		}
		return any;
	}

	/** Bits for the blocks of a section inside a box (section-local coordinates, inclusive, clamped to 0..15). */
	public static long[] box(int x0, int y0, int z0, int x1, int y1, int z1) {
		long[] b = new long[WORDS];
		x0 = Math.max(0, x0);
		y0 = Math.max(0, y0);
		z0 = Math.max(0, z0);
		x1 = Math.min(15, x1);
		y1 = Math.min(15, y1);
		z1 = Math.min(15, z1);
		if (x0 > x1 || y0 > y1 || z0 > z1) return b;
		long row = (x1 == 15 ? -1L >>> 48 : (1L << (x1 + 1)) - 1) & ~((1L << x0) - 1) & 0xFFFFL;
		for (int y = y0; y <= y1; y++) {
			for (int z = z0; z <= z1; z++) {
				int i = y << 8 | z << 4;
				b[i >>> 6] |= row << (i & 63);
			}
		}
		return b;
	}
}
