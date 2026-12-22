package dev.wardenworks.antiesp.los;

/**
 * Are two spots in the same open air? Looks for a way from one to the other through blocks you can see through, from
 * both ends at once and straight at each other first: out in the open that's found right away, and a closed room is
 * filled up quickly. Gives up (so: no) after MAX_STEPS blocks, or when the way leaves the area around the two.
 * Reuses its memory, so only for one thread at a time (the main thread, or under Anti-ESP's lock).
 */
public final class SameAir {
	private static final int BITS = 6, SIZE = 1 << BITS;
	private static final int MAX_STEPS = 6000;
	private static final int[] MARK = new int[SIZE * SIZE * SIZE];
	private static final int[][] HEAP = new int[2][3 * MAX_STEPS + 8];
	private static final int[] COUNT = new int[2];
	private static int stamp;
	/** Blocks looked at last time. */
	private static int steps;

	private SameAir() {
	}

	public static int steps() {
		return steps;
	}

	/** The two can be about 48 blocks apart at most. */
	public static boolean connected(Raycast.Occluder occ, double ax, double ay, double az, double bx, double by, double bz) {
		return connected(occ, ax, ay, az, bx, by, bz, false, MAX_STEPS);
	}

	/** Does the block at b touch the air a is in? It can be a solid one itself. Gives up after maxSteps blocks. */
	public static boolean touches(Raycast.Occluder occ, double ax, double ay, double az, int bx, int by, int bz, int maxSteps) {
		return connected(occ, ax, ay, az, bx + 0.5, by + 0.5, bz + 0.5, true, Math.min(maxSteps, MAX_STEPS));
	}

	private static boolean connected(Raycast.Occluder occ, double ax, double ay, double az, double bx, double by, double bz, boolean block, int maxSteps) {
		steps = 0;
		int x0 = Raycast.floor((ax + bx) / 2) - SIZE / 2, y0 = Raycast.floor((ay + by) / 2) - SIZE / 2, z0 = Raycast.floor((az + bz) / 2) - SIZE / 2;
		int a = cell(Raycast.floor(ax) - x0, Raycast.floor(ay) - y0, Raycast.floor(az) - z0);
		int b = cell(Raycast.floor(bx) - x0, Raycast.floor(by) - y0, Raycast.floor(bz) - z0);
		if (a < 0 || b < 0 || solid(occ, a, x0, y0, z0) || !block && solid(occ, b, x0, y0, z0)) return false;
		if (a == b) return true;
		if (stamp > Integer.MAX_VALUE - 8) {
			java.util.Arrays.fill(MARK, 0);
			stamp = 0;
		}
		int wall = ++stamp;
		int[] mine = {++stamp, ++stamp};
		COUNT[0] = COUNT[1] = 0;
		MARK[a] = mine[0];
		MARK[b] = mine[1];
		push(0, a, b);
		push(1, b, a);
		while (steps < maxSteps) {
			int side = steps++ & 1;
			if (COUNT[side] == 0) return false; // that's all the air there is around this one
			int c = pop(side), goal = side == 0 ? b : a;
			int x = c & SIZE - 1, y = c >> BITS & SIZE - 1, z = c >> 2 * BITS;
			for (int d = 0; d < 6; d++) {
				int step = (d & 1) == 0 ? 1 : -1;
				int n = cell(d < 2 ? x + step : x, d >> 1 == 1 ? y + step : y, d > 3 ? z + step : z);
				if (n < 0 || MARK[n] == mine[side] || MARK[n] == wall) continue;
				if (MARK[n] == mine[1 - side]) return true;
				if (solid(occ, n, x0, y0, z0)) {
					MARK[n] = wall;
					continue;
				}
				MARK[n] = mine[side];
				push(side, n, goal);
			}
		}
		return false;
	}

	private static int cell(int x, int y, int z) {
		return ((x | y | z) & -SIZE) != 0 ? -1 : z << 2 * BITS | y << BITS | x;
	}

	private static boolean solid(Raycast.Occluder occ, int c, int x0, int y0, int z0) {
		return occ.occludes(x0 + (c & SIZE - 1), y0 + (c >> BITS & SIZE - 1), z0 + (c >> 2 * BITS));
	}

	// Closest to the other end first: a small heap of (distance, block).

	private static void push(int side, int c, int goal) {
		int far = Math.abs((c & SIZE - 1) - (goal & SIZE - 1)) + Math.abs((c >> BITS & SIZE - 1) - (goal >> BITS & SIZE - 1))
				+ Math.abs((c >> 2 * BITS) - (goal >> 2 * BITS));
		int v = far << 3 * BITS | c;
		int[] h = HEAP[side];
		int i = COUNT[side]++;
		while (i > 0) {
			int up = i - 1 >> 1;
			if (h[up] <= v) break;
			h[i] = h[up];
			i = up;
		}
		h[i] = v;
	}

	private static int pop(int side) {
		int[] h = HEAP[side];
		int top = h[0], n = --COUNT[side], v = h[n], i = 0;
		while (true) {
			int k = 2 * i + 1;
			if (k >= n) break;
			if (k + 1 < n && h[k + 1] < h[k]) k++;
			if (h[k] >= v) break;
			h[i] = h[k];
			i = k;
		}
		h[i] = v;
		return top & (1 << 3 * BITS) - 1;
	}
}
