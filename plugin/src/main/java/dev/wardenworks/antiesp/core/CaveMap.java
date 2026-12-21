package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.Arrays;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * One world as Anti-ESP knows it, and which of its blocks are hidden.
 *
 * The plugin can't hook every block change the way the mod does, so this is built from what the server sends players:
 * every chunk packet gives the see-through blocks of that chunk, and every block update keeps them current. A chunk
 * nobody has been sent counts as not loaded (same as an unloaded chunk in the mod).
 *
 * The rest is the mod's CaveMap: open blocks (near the sky), hidden blocks (everything else), cave entrances.
 * See-through means anything that isn't a full solid block, except lava. Sky is everything above the highest solid
 * block of a column, but a narrow hole only counts as sky near its top.
 *
 * Only touched under AntiEsp.LOCK.
 */
public final class CaveMap implements dev.wardenworks.antiesp.los.Raycast.Occluder {
	/** Result for one chunk. */
	static final class ChunkCaves {
		/** Per section: hidden blocks. null = none, Bits.FULL = all. */
		final long[][] hideable;
		/** Entrance blocks (packed positions). */
		final long[] entrances;

		ChunkCaves(long[][] hideable, long[] entrances) {
			this.hideable = hideable;
			this.entrances = entrances;
		}
	}

	private static final int NO_COLUMN = Integer.MAX_VALUE;
	private static final byte SOLID = (byte) 0xFF;
	private static final byte ENTRANCE = (byte) 0xFE;

	final UUID world;
	final String worldKey, worldName;
	final int environment; // 0 overworld, -1 nether, 1 end
	/** Goes up whenever a block turns solid or see-through, or a chunk loads, unloads or is worked out again. */
	int version;
	final int minY, maxY, minSection, sectionCount;
	int k;
	/** Highest y any chunk worked out so far has hidden blocks at (only goes up): nothing hidden is above it. */
	int topHidden = Integer.MIN_VALUE;
	final Long2ObjectOpenHashMap<ChunkCaves> chunks = new Long2ObjectOpenHashMap<>();
	/** Per chunk: y just above the highest solid block of each column (z << 4 | x). */
	private final Long2ObjectOpenHashMap<short[]> tops = new Long2ObjectOpenHashMap<>();
	/** Per known chunk, per section: see-through blocks. A chunk is "loaded" when it's in here. */
	private final Long2ObjectOpenHashMap<long[][]> see = new Long2ObjectOpenHashMap<>();
	/** How many players have each chunk. At 0 it's forgotten (changes to it can't be seen any more). */
	private final Long2IntOpenHashMap watchers = new Long2IntOpenHashMap();
	/** Chunks whose saved answer may be out of date. */
	final LongLinkedOpenHashSet dirty = new LongLinkedOpenHashSet();
	/** Blocks that turned see-through or solid since last time. */
	final LongArrayList flips = new LongArrayList();
	final it.unimi.dsi.fastutil.booleans.BooleanArrayList flipOpen = new it.unimi.dsi.fastutil.booleans.BooleanArrayList();
	/** Blocks that turned see-through this tick or last. */
	it.unimi.dsi.fastutil.longs.LongOpenHashSet opening = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(), openingLast = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	/** Block changes per chunk, for the sight caches (see Changes). */
	final Changes changes = new Changes();

	// Reused scratch space for classify() (only used under the lock).
	private int[] colTop = new int[0], realTop = new int[0];
	private byte[] depth = new byte[0];
	private int[] queue = new int[0];

	boolean lazy;

	CaveMap(UUID world, String worldKey, String worldName, int environment, int minY, int maxY, int k) {
		this.world = world;
		this.worldKey = worldKey;
		this.worldName = worldName;
		this.environment = environment;
		this.minY = minY;
		this.maxY = maxY;
		this.minSection = minY >> 4;
		this.sectionCount = (maxY >> 4) - minSection + 1;
		this.k = k;
		watchers.defaultReturnValue(0);
	}

	boolean justOpened(long pos) {
		return (!opening.isEmpty() && opening.contains(pos)) || (!openingLast.isEmpty() && openingLast.contains(pos));
	}

	void nextTick() {
		var t = openingLast;
		openingLast = opening;
		opening = t;
		opening.clear();
	}

	static final int HOLE_SKY = 2;
	static final int HOLE_REACH = 4;

	boolean known(int cx, int cz) {
		return see.containsKey(Keys.chunk(cx, cz));
	}

	boolean known(long key) {
		return see.containsKey(key);
	}

	// ---------------------------------------------------------------- what the world looks like

	/** See-through bits of one section, or null when the chunk isn't known. */
	long @Nullable [] see(int cx, int cz, int s) {
		long[][] a = see.get(Keys.chunk(cx, cz));
		return a == null || s < 0 || s >= a.length ? null : a[s];
	}

	/** True when the block lets light through (unknown chunks and outside the world count as see-through). */
	public boolean seeThroughAt(int x, int y, int z) {
		if (y < minY || y > maxY) return true;
		long[] b = see(x >> 4, z >> 4, (y >> 4) - minSection);
		return b == null || Bits.get(b, Bits.index(x, y, z));
	}

	/** For entity and chest sight lines: solid blocks of known chunks block sight. */
	@Override
	public boolean occludes(int x, int y, int z) {
		if (y < minY || y > maxY) return false;
		long[] b = see(x >> 4, z >> 4, (y >> 4) - minSection);
		return b != null && !Bits.get(b, Bits.index(x, y, z));
	}

	// ---------------------------------------------------------------- cached answers

	ChunkCaves get(long key) {
		ChunkCaves c = chunks.get(key);
		if (c == null || (!lazy && dirty.contains(key))) {
			ChunkCaves old = c;
			c = classify(key);
			if (old != null) version++;
			chunks.put(key, c);
			dirty.remove(key);
			if (old != null) Caves.changed(this, key, old, c);
		}
		return c;
	}

	/** The chunk's answer if it's known, else null. */
	@Nullable ChunkCaves get(int cx, int cz) {
		long key = Keys.chunk(cx, cz);
		return see.containsKey(key) ? get(key) : null;
	}

	long memoryBytes(java.util.Set<long[]> seen) {
		long b = 0;
		for (ChunkCaves c : chunks.values()) {
			b += 64 + 8L * c.hideable.length + 8L * c.entrances.length;
			for (long[] x : c.hideable) if (x != null && seen.add(x)) b += 16 + 8L * x.length;
		}
		b += (long) tops.size() * (48 + 16 + 2 * 256);
		for (long[][] secs : see.values()) {
			b += 48 + 8L * secs.length;
			for (long[] x : secs) if (x != null && seen.add(x)) b += 16 + 8L * x.length;
		}
		return b;
	}

	int knownChunks() {
		return see.size();
	}

	short[] tops(long key) {
		short[] t = tops.get(key);
		if (t == null) {
			long[][] secs = see.get(key);
			t = new short[256];
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) t[z << 4 | x] = (short) scanTop(secs, x, maxY, z);
			}
			tops.put(key, t);
		}
		return t;
	}

	/** Going down from y, the y just above the first solid block (minY if there's none). */
	private int scanTop(long[][] secs, int x, int y, int z) {
		y = Math.min(y, maxY);
		while (y >= minY) {
			long[] s = secs[(y >> 4) - minSection];
			if (s == Bits.FULL) {
				y = ((y >> 4) << 4) - 1;
				continue;
			}
			if (!Bits.get(s, Bits.index(x, y, z))) break;
			y--;
		}
		return Math.max(y + 1, minY);
	}

	// ---------------------------------------------------------------- changes

	/**
	 * A chunk packet went out: this is what the chunk looks like now. Returns true when it differs from what was known.
	 */
	boolean chunkSent(long key, long[][] newSee) {
		long[][] old = see.get(key);
		if (old != null && Arrays.deepEquals(old, newSee)) return false;
		version++;
		changes.mark(Keys.cx(key), Keys.cz(key), AntiEsp.now()); // sight answers from before don't count any more
		see.put(key, newSee);
		tops.remove(key);
		chunks.remove(key);
		dirty.remove(key);
		markAround(Keys.cx(key), Keys.cz(key));
		return true;
	}

	void watch(long key) {
		watchers.addTo(key, 1);
	}

	void unwatch(long key) {
		int n = watchers.addTo(key, -1) - 1;
		if (n > 0) return;
		watchers.remove(key);
		// Nobody gets this chunk now, so its changes can't be followed: forget it.
		version++;
		see.remove(key);
		tops.remove(key);
		chunks.remove(key);
		dirty.remove(key);
		markAround(Keys.cx(key), Keys.cz(key));
	}

	/** A block update went out. Returns true when the block turned see-through or solid. */
	boolean blockSent(int x, int y, int z, boolean open) {
		if (y < minY || y > maxY) return false;
		long key = Keys.chunk(x >> 4, z >> 4);
		long[][] arr = see.get(key);
		if (arr == null) return false;
		int s = (y >> 4) - minSection;
		long[] b = arr[s];
		int i = Bits.index(x, y, z);
		if (Bits.get(b, i) == open) return false;
		changes.mark(x >> 4, z >> 4, AntiEsp.now());
		flip(x, y, z, open);
		return true;
	}

	/** A block turned from solid to see-through or back. */
	private void flip(int x, int y, int z, boolean open) {
		int cx = x >> 4, cz = z >> 4;
		long key = Keys.chunk(cx, cz);
		int s = (y >> 4) - minSection;
		long[][] arr = see.get(key);
		if (arr != null && s >= 0 && s < arr.length && arr[s] != null) {
			long[] b = arr[s];
			int i = Bits.index(x, y, z);
			if (b == Bits.FULL || b == Bits.EMPTY) b = b.clone();
			if (open) Bits.set(b, i);
			else Bits.clear(b, i);
			arr[s] = b;
		}
		short[] t = tops.get(key);
		if (t != null) {
			int ci = (z & 15) << 4 | (x & 15);
			if (!open && y >= t[ci]) {
				t[ci] = (short) (y + 1);
			} else if (open && y == t[ci] - 1 && arr != null) {
				t[ci] = (short) scanTop(arr, x, y - 1, z);
			}
		}
		version++;
		long p = Keys.pos(x, y, z);
		flips.add(p);
		flipOpen.add(open);
		if (open) opening.add(p);
		markAround(cx, cz);
	}

	void markAround(int cx, int cz) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				long key = Keys.chunk(cx + dx, cz + dz);
				if (chunks.containsKey(key)) dirty.add(key);
			}
		}
	}

	/** Forget all cave answers (config changed). What the world looks like is kept. */
	void clearAnswers(int newK) {
		k = newK;
		chunks.clear();
		dirty.clear();
		version++;
	}

	// ---------------------------------------------------------------- the work

	/**
	 * Works out the hidden blocks of one chunk. Looks K+3 blocks into the chunks around it (unknown ones count as solid
	 * ground with no sky, so nothing is shown by mistake; they're re-checked when they're sent).
	 */
	ChunkCaves classify(long key) {
		long t0 = System.nanoTime();
		final int K = k;
		final int W = K + 3;
		final int size = 16 + 2 * W;
		final int cols = size * size;
		final int cx = Keys.cx(key), cz = Keys.cz(key);
		final int bx0 = (cx << 4) - W, bz0 = (cz << 4) - W;

		long[][][] near = new long[9][][];
		long[] nearKey = new long[9];
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				long nk = Keys.chunk(cx + dx, cz + dz);
				nearKey[(dz + 1) * 3 + dx + 1] = nk;
				near[(dz + 1) * 3 + dx + 1] = see.get(nk);
			}
		}
		if (colTop.length < cols) colTop = new int[cols];
		if (realTop.length < cols) realTop = new int[cols];
		int[] top = colTop, real = realTop;
		long[][][] colChunk = new long[cols][][];
		for (int lz = 0; lz < size; lz++) {
			int wz = bz0 + lz;
			for (int lx = 0; lx < size; lx++) {
				int wx = bx0 + lx;
				int ni = ((wz >> 4) - cz + 1) * 3 + (wx >> 4) - cx + 1;
				long[][] c = near[ni];
				int ci = lz * size + lx;
				colChunk[ci] = c;
				if (c == null) {
					top[ci] = NO_COLUMN;
					continue;
				}
				real[ci] = tops(nearKey[ni])[(wz & 15) << 4 | (wx & 15)];
			}
		}
		int minTop = Integer.MAX_VALUE, maxTop = Integer.MIN_VALUE;
		for (int lz = 0; lz < size; lz++) {
			for (int lx = 0; lx < size; lx++) {
				int ci = lz * size + lx;
				int t = real[ci];
				if (colChunk[ci] == null) {
					top[ci] = NO_COLUMN;
					continue;
				}
				int around = Integer.MAX_VALUE;
				boolean known = false;
				for (int d = 0; d < 4 && around > t + HOLE_SKY; d++) {
					int sx = d == 0 ? 1 : d == 1 ? -1 : 0, sz = d == 2 ? 1 : d == 3 ? -1 : 0;
					int best = Integer.MIN_VALUE;
					for (int j = 1; j <= HOLE_REACH; j++) {
						int nx = lx + sx * j, nz = lz + sz * j;
						if (nx < 0 || nz < 0 || nx >= size || nz >= size) break;
						int rn = real[nz * size + nx];
						if (colChunk[nz * size + nx] != null && rn > best) best = rn;
					}
					if (best == Integer.MIN_VALUE) continue;
					known = true;
					around = Math.min(around, best);
				}
				if (known && around - HOLE_SKY > t) t = around - HOLE_SKY;
				top[ci] = t;
				minTop = Math.min(minTop, t);
				maxTop = Math.max(maxTop, t);
			}
		}
		if (minTop == Integer.MAX_VALUE) {
			minTop = maxY;
			maxTop = maxY;
		}

		final int yLo = Math.max(minY, minTop - K - 3);
		final int yHi = Math.min(maxY, maxTop);
		final int height = Math.max(0, yHi - yLo + 1);
		final int cells = cols * height;
		if (depth.length < cells) depth = new byte[cells];
		Arrays.fill(depth, 0, cells, (byte) 0);
		if (queue.length < 4096) queue = new int[4096];
		int qn = 0;

		for (int lz = 0; lz < size; lz++) {
			for (int lx = 0; lx < size; lx++) {
				int ci = lz * size + lx;
				int t = top[ci];
				if (t == NO_COLUMN) continue;
				if (t > real[ci] && t - 1 >= yLo && t - 1 <= yHi) {
					int i = (t - 1 - yLo) * cols + ci;
					if (depth[i] == 0) {
						depth[i] = 2;
						if (qn == queue.length) queue = Arrays.copyOf(queue, qn * 2);
						queue[qn++] = i;
					}
				}
				for (int d = 0; d < 4; d++) {
					int nx = lx + (d == 0 ? 1 : d == 1 ? -1 : 0), nz = lz + (d == 2 ? 1 : d == 3 ? -1 : 0);
					if (nx < 0 || nz < 0 || nx >= size || nz >= size) continue;
					int tn = top[nz * size + nx];
					if (tn == NO_COLUMN || tn >= t - 1) continue;
					for (int y = Math.max(tn, yLo); y <= t - 2 && y <= yHi; y++) {
						int i = (y - yLo) * cols + ci;
						if (depth[i] != 0) continue;
						if (seeThrough(colChunk[ci], bx0 + lx, y, bz0 + lz)) {
							depth[i] = 2;
							if (qn == queue.length) queue = Arrays.copyOf(queue, qn * 2);
							queue[qn++] = i;
						} else {
							depth[i] = SOLID;
						}
					}
				}
			}
		}

		for (int head = 0; head < qn; head++) {
			int i = queue[head];
			int d = depth[i] - 1;
			if (d > K) continue;
			int y = i / cols + yLo, ci = i % cols, lz = ci / size, lx = ci % size;
			for (int dir = 0; dir < 6; dir++) {
				int nx = lx, ny = y, nz = lz;
				switch (dir) {
					case 0 -> nx++;
					case 1 -> nx--;
					case 2 -> nz++;
					case 3 -> nz--;
					case 4 -> ny++;
					default -> ny--;
				}
				if (nx < 0 || nz < 0 || nx >= size || nz >= size || ny < yLo || ny > yHi) continue;
				int nci = nz * size + nx;
				int tn = top[nci];
				if (tn == NO_COLUMN || ny >= tn) continue;
				int ni = (ny - yLo) * cols + nci;
				if (depth[ni] != 0) continue;
				if (!seeThrough(colChunk[nci], bx0 + nx, ny, bz0 + nz)) {
					depth[ni] = SOLID;
					continue;
				}
				depth[ni] = (byte) (d + 2);
				if (qn == queue.length) queue = Arrays.copyOf(queue, qn * 2);
				queue[qn++] = ni;
			}
		}

		long[][] self = near[4];
		int[] low = new int[256];
		int minLow = Integer.MAX_VALUE, maxLow = Integer.MIN_VALUE;
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int ci = (z + W) * size + x + W;
				int lo = top[ci] - 1;
				for (int d = 0; d < 4; d++) {
					int nci = ci + (d == 0 ? 1 : d == 1 ? -1 : d == 2 ? size : -size);
					int tn = top[nci];
					if (tn != NO_COLUMN && tn < lo) lo = tn;
				}
				lo = Math.max(lo, minY);
				low[z << 4 | x] = lo;
				minLow = Math.min(minLow, lo);
				maxLow = Math.max(maxLow, lo);
			}
		}
		long[][] marks = new long[sectionCount][];
		LongArrayList entrances = new LongArrayList();
		for (int head = 0; head < qn; head++) {
			int i = queue[head];
			int d = depth[i] - 1;
			int y = i / cols + yLo, ci = i % cols, lz = ci / size, lx = ci % size;
			markCore(marks, lx - W, y, lz - W);
			if (d > K) {
				for (int dir = 0; dir < 6; dir++) {
					int nx = lx + (dir == 0 ? 1 : dir == 1 ? -1 : 0), ny = y + (dir == 4 ? 1 : dir == 5 ? -1 : 0), nz = lz + (dir == 2 ? 1 : dir == 3 ? -1 : 0);
					if (nx < W || nz < W || nx >= W + 16 || nz >= W + 16 || ny < yLo || ny > yHi) continue;
					int nci = nz * size + nx;
					if (ny >= top[nci]) continue;
					int ni = (ny - yLo) * cols + nci;
					byte dn = depth[ni];
					if (dn == 0) {
						if (seeThrough(self, bx0 + nx, ny, bz0 + nz)) {
							depth[ni] = ENTRANCE;
							entrances.add(Keys.pos(bx0 + nx, ny, bz0 + nz));
							continue;
						}
						depth[ni] = dn = SOLID;
					}
					if (dn == SOLID) markCore(marks, nx - W, ny, nz - W);
				}
				continue;
			}
			markCore(marks, lx - W + 1, y, lz - W);
			markCore(marks, lx - W - 1, y, lz - W);
			markCore(marks, lx - W, y + 1, lz - W);
			markCore(marks, lx - W, y - 1, lz - W);
			markCore(marks, lx - W, y, lz - W + 1);
			markCore(marks, lx - W, y, lz - W - 1);
		}

		long[][] hideable = new long[sectionCount][];
		for (int s = 0; s < sectionCount; s++) {
			int y0 = (minSection + s) << 4;
			if (y0 >= maxLow) continue;
			if (y0 + 15 < minLow && marks[s] == null) {
				hideable[s] = Bits.FULL;
				continue;
			}
			long[] h = Bits.FULL.clone();
			if (y0 + 15 >= minLow) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						for (int y = Math.max(y0, low[z << 4 | x]); y <= y0 + 15; y++) Bits.clear(h, Bits.index(x, y, z));
					}
				}
			}
			if (marks[s] != null) for (int w = 0; w < Bits.WORDS; w++) h[w] &= ~marks[s][w];
			hideable[s] = Bits.compact(h);
		}
		for (int s = sectionCount - 1; s >= 0; s--) {
			if (hideable[s] == null) continue;
			topHidden = Math.max(topHidden, ((minSection + s) << 4) + 15);
			break;
		}
		Caves.classified++;
		Caves.classifyNanos += System.nanoTime() - t0;
		return new ChunkCaves(hideable, entrances.toLongArray());
	}

	private void markCore(long[][] marks, int x, int y, int z) {
		if (x < 0 || z < 0 || x > 15 || z > 15 || y < minY || y > maxY) return;
		int s = (y >> 4) - minSection;
		if (marks[s] == null) marks[s] = new long[Bits.WORDS];
		Bits.set(marks[s], Bits.index(x, y, z));
	}

	private boolean seeThrough(long[][] c, int x, int y, int z) {
		return Bits.get(c[(y >> 4) - minSection], Bits.index(x, y, z));
	}
}
