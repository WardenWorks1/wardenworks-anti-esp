package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 * block of a column, but a narrow hole only counts as sky near its top. The Nether has a roof and the End has nothing
 * under its islands: in those, any big space is what the sky is elsewhere.
 *
 * Changed under AntiEsp.LOCK only. The look threads (see Looks) read the known chunks without it: what they get is at most
 * a moment old, and whatever changed since is looked at again anyway.
 */
public final class CaveMap implements dev.wardenworks.antiesp.los.Raycast.Occluder {
	/** Result for one chunk. Never changed once it's made. */
	static final class ChunkCaves {
		/** Per section: hidden blocks. null = none, Bits.FULL = all. */
		final long[][] hideable;
		/** Entrance blocks (packed positions). */
		final long[] entrances;
		/** Blocks below this y make no difference to the answer. */
		final int low;

		ChunkCaves(long[][] hideable, long[] entrances, int low) {
			this.hideable = hideable;
			this.entrances = entrances;
			this.low = low;
		}
	}

	/** One known chunk. */
	static final class Known {
		/** Per section: see-through blocks. Never null (Bits.FULL and Bits.EMPTY for the plain cases). */
		final long[][] see;
		/** Its hidden blocks as last worked out. null = not yet. */
		volatile @Nullable ChunkCaves caves;
		/** y just above the highest solid block of each column (z << 4 | x). null = not worked out yet. */
		short @Nullable [] tops;
		/** How many of the 8 chunks around it are known. */
		int around;
		final long key;

		Known(long key, long[][] see) {
			this.key = key;
			this.see = see;
		}
	}

	private static final int NO_COLUMN = Integer.MAX_VALUE;
	private static final byte SOLID = (byte) 0xFF;
	private static final byte ENTRANCE = (byte) 0xFE;

	final UUID world;
	final String worldKey, worldName;
	final int environment; // 0 overworld, -1 nether, 1 end
	/** Open is any big space here, not only what's near the sky (Nether and End). */
	final boolean bySpace;
	/** Goes up whenever a block turns solid or see-through, or a chunk loads, unloads or is worked out again. */
	int version;
	final int minY, maxY, minSection, sectionCount;
	int k;
	/** Highest y any chunk worked out so far has hidden blocks at (only goes up): nothing hidden is above it. */
	int topHidden = Integer.MIN_VALUE;
	/** Every known chunk (a chunk is known as long as someone has it), by its key times MIX. */
	private final ConcurrentHashMap<Long, Known> chunks = new ConcurrentHashMap<>();
	/** The plain keys of chunks around one spot nearly all end up in the same few places of a hash table. */
	private static final long MIX = 0x9E3779B97F4A7C15L;
	/** The ones the tick asked for last, by where they are: chunks within 64 of each other never share a place. */
	private final Known[] recent = new Known[64 * 64];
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

	CaveMap(UUID world, String worldKey, String worldName, int environment, int minY, int maxY, int k) {
		this.world = world;
		this.worldKey = worldKey;
		this.worldName = worldName;
		this.environment = environment;
		this.bySpace = environment != 0;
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
		return find(cx, cz) != null;
	}

	boolean known(long key) {
		return find(key) != null;
	}

	/** What's known of a chunk, for any thread. */
	@Nullable Known chunk(long key) {
		return chunks.get(key * MIX);
	}

	Iterable<Known> chunks() {
		return chunks.values();
	}

	private static int place(int cx, int cz) {
		return (cx & 63) << 6 | cz & 63;
	}

	/** The same, quicker, but only under AntiEsp.LOCK. */
	private @Nullable Known find(int cx, int cz) {
		int i = place(cx, cz);
		long key = Keys.chunk(cx, cz);
		Known k = recent[i];
		if (k != null && k.key == key) return k;
		k = chunk(key);
		if (k != null) recent[i] = k;
		return k;
	}

	private @Nullable Known find(long key) {
		return find(Keys.cx(key), Keys.cz(key));
	}

	// ---------------------------------------------------------------- what the world looks like

	/** See-through bits of one section, or null when the chunk isn't known. */
	long @Nullable [] see(int cx, int cz, int s) {
		Known k = find(cx, cz);
		return k == null || s < 0 || s >= k.see.length ? null : k.see[s];
	}

	/** The sections asked about last, by where they are: lines go through the same few over and over. Until something changes. */
	private final long[] atKeys = new long[16 * 16 * 4];
	private final long[][] at = new long[16 * 16 * 4][];
	private int atVersion = -1;

	/** The same as see(). Under AntiEsp.LOCK. */
	long @Nullable [] section(int sx, int sy, int sz) {
		if (atVersion != version) {
			atVersion = version;
			Arrays.fill(atKeys, Long.MIN_VALUE);
		}
		int i = (sx & 15) << 6 | (sz & 15) << 2 | sy & 3;
		long key = Keys.section(sx, sy, sz);
		if (atKeys[i] == key) return at[i];
		atKeys[i] = key;
		return at[i] = see(sx, sz, sy - minSection);
	}

	/** True when the block lets light through (unknown chunks and outside the world count as see-through). */
	public boolean seeThroughAt(int x, int y, int z) {
		return !occludes(x, y, z);
	}

	/** For entity and chest sight lines: solid blocks of known chunks block sight. */
	@Override
	public boolean occludes(int x, int y, int z) {
		if (y < minY || y > maxY) return false;
		long[] b = section(x >> 4, y >> 4, z >> 4);
		int i = Bits.index(x, y, z);
		return b != null && (b[i >> 6] & 1L << i) == 0;
	}

	@Override
	public boolean clear(double ox, double oy, double oz, double tx, double ty, double tz) {
		return CaveSight.clear(this, ox, oy, oz, tx, ty, tz, true);
	}

	/** Can light pass this block? Outside the world counts as open, chunks that aren't known as solid. */
	boolean open(int x, int y, int z) {
		return y < minY || y > maxY || Bits.get(section(x >> 4, y >> 4, z >> 4), Bits.index(x, y, z));
	}

	boolean hidden(int x, int y, int z) {
		if (y < minY || y > maxY) return false;
		ChunkCaves c = get(Keys.chunk(x >> 4, z >> 4));
		return c != null && Bits.get(c.hideable[(y >> 4) - minSection], Bits.index(x, y, z));
	}

	// ---------------------------------------------------------------- cached answers

	/** The hidden blocks of this chunk, worked out now if need be. null when the chunk isn't known. */
	@Nullable ChunkCaves get(long key) {
		Known k = find(key);
		if (k == null) return null;
		ChunkCaves c = k.caves;
		if (c == null || !dirty.isEmpty() && dirty.contains(key)) {
			ChunkCaves old = c;
			c = classify(key);
			if (old != null) version++;
			k.caves = c;
			dirty.remove(key);
			if (old != null) Caves.changed(this, key, old, c);
		}
		return c;
	}

	/** Nobody needs this chunk's answer any more: worked out again when someone does. */
	void drop(long key) {
		dirty.remove(key);
		Known k = find(key);
		if (k != null) k.caves = null;
	}

	int knownChunks() {
		return chunks.size();
	}

	private short[] tops(Known k) {
		short[] t = k.tops;
		if (t == null) {
			t = new short[256];
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) t[z << 4 | x] = (short) scanTop(k.see, x, maxY, z);
			}
			k.tops = t;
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
	 *
	 * The answer of a chunk depends on the ones around it, so it's worked out again when they come. Only once they're all
	 * there though: the client doesn't draw a chunk before that either (what's not known counts as solid ground until then,
	 * so nothing is shown by mistake).
	 */
	boolean chunkSent(long key, long[][] newSee) {
		Known old = find(key);
		if (old != null && Arrays.deepEquals(old.see, newSee)) return false;
		int cx = Keys.cx(key), cz = Keys.cz(key);
		version++;
		changes.mark(cx, cz, AntiEsp.now()); // sight answers from before don't count any more
		Known k = new Known(key, newSee);
		later.remove(key);
		if (old != null) {
			k.around = old.around;
			// Someone may have it already: worked out again, and what's open to everyone now is sent (see get).
			k.caves = old.caves;
			if (old.caves != null) dirty.add(key);
		}
		chunks.put(key * MIX, k);
		recent[place(cx, cz)] = k;
		for (int i = 0; i < 9; i++) {
			if (i == 4) continue;
			long nk = Keys.chunk(cx + i % 3 - 1, cz + i / 3 - 1);
			Known n = find(nk);
			if (n == null) continue;
			if (old == null) {
				n.around++;
				k.around++;
			}
			if (n.around == 8 && n.caves != null) {
				dirty.add(nk);
				later.remove(nk);
			}
		}
		return true;
	}

	void watch(long key) {
		watchers.addTo(key, 1);
	}

	void unwatch(long key) {
		int n = watchers.addTo(key, -1) - 1;
		if (n > 0) return;
		watchers.remove(key);
		// Nobody gets this chunk now, so its changes can't be followed: forget it. (The ones around it keep their answer.)
		version++;
		dirty.remove(key);
		later.remove(key);
		int at = place(Keys.cx(key), Keys.cz(key));
		if (recent[at] != null && recent[at].key == key) recent[at] = null;
		if (chunks.remove(key * MIX) == null) return;
		for (int i = 0; i < 9; i++) {
			Known k = i == 4 ? null : find(Keys.cx(key) + i % 3 - 1, Keys.cz(key) + i / 3 - 1);
			if (k != null) k.around--;
		}
	}

	/** A block update went out. Returns true when the block turned see-through or solid. */
	boolean blockSent(int x, int y, int z, boolean open) {
		if (y < minY || y > maxY) return false;
		Known k = find(x >> 4, z >> 4);
		if (k == null) return false;
		if (Bits.get(k.see[(y >> 4) - minSection], Bits.index(x, y, z)) == open) return false;
		changes.mark(x >> 4, z >> 4, AntiEsp.now());
		flip(k, x, y, z, open);
		return true;
	}

	/** A block turned from solid to see-through or back. */
	private void flip(Known k, int x, int y, int z, boolean open) {
		int s = (y >> 4) - minSection, i = Bits.index(x, y, z);
		long[] b = k.see[s];
		if (b == Bits.FULL || b == Bits.EMPTY) {
			b = b.clone();
			VarHandle.releaseFence(); // the look threads mustn't find an array that isn't filled in yet
			k.see[s] = b;
		}
		if (open) Bits.set(b, i);
		else Bits.clear(b, i);
		short[] t = k.tops;
		if (t != null) {
			int ci = (z & 15) << 4 | (x & 15);
			if (!open && y >= t[ci]) t[ci] = (short) (y + 1);
			else if (open && y == t[ci] - 1) t[ci] = (short) scanTop(k.see, x, y - 1, z);
		}
		version++;
		long p = Keys.pos(x, y, z);
		flips.add(p);
		flipOpen.add(open);
		if (open) opening.add(p);
		markAround(x, y, z);
	}

	/** A block changed: the chunks it can make a difference to have to be worked out again. */
	private void markAround(int x, int y, int z) {
		int reach = bySpace ? Math.min(16, k + WIDE) : k + 3, lx = x & 15, lz = z & 15;
		for (int dx = lx < reach ? -1 : 0; dx <= (lx > 15 - reach ? 1 : 0); dx++) {
			for (int dz = lz < reach ? -1 : 0; dz <= (lz > 15 - reach ? 1 : 0); dz++) {
				long key = Keys.chunk((x >> 4) + dx, (z >> 4) + dz);
				Known n = find(key);
				ChunkCaves c = n == null ? null : n.caves;
				if (c == null || y < c.low) continue;
				if (bySpace) later.putIfAbsent(key, AntiEsp.now() + LATER);
				else dirty.add(key);
			}
		}
	}

	/** Ticks that can wait, and how many chunks at most get their turn in a tick. */
	private static final int LATER = 10, LATER_PER_TICK = 4;
	/**
	 * Nether and End only: chunks to work out again a bit later, and from when. Lava flows all the time there, and this
	 * takes longer than it does elsewhere. What a player digs open or looks into doesn't wait for it.
	 */
	private final java.util.LinkedHashMap<Long, Long> later = new java.util.LinkedHashMap<>();

	void laterTick() {
		if (later.isEmpty()) return;
		int n = LATER_PER_TICK;
		for (var it = later.entrySet().iterator(); it.hasNext() && n > 0; n--) {
			var e = it.next();
			if (e.getValue() > AntiEsp.now()) break;
			it.remove();
			Known k = find(e.getKey());
			if (k != null && k.caves != null) dirty.add((long) e.getKey());
		}
	}

	/** Config changed: every answer is worked out again. What the world looks like is kept. */
	void clearAnswers(int newK) {
		k = newK;
		later.clear();
		for (Known c : chunks.values()) if (c.caves != null) dirty.add(c.key);
	}

	// ---------------------------------------------------------------- the work

	/**
	 * Works out the hidden blocks of one chunk. Looks K+3 blocks into the chunks around it (unknown ones count as solid
	 * ground with no sky, so nothing is shown by mistake; they're re-checked when they're sent).
	 */
	ChunkCaves classify(long key) {
		if (bySpace) return classifyBySpace(key);
		long t0 = System.nanoTime();
		final int K = k;
		final int W = K + 3;
		final int size = 16 + 2 * W;
		final int cols = size * size;
		final int cx = Keys.cx(key), cz = Keys.cz(key);
		final int bx0 = (cx << 4) - W, bz0 = (cz << 4) - W;

		long[][][] near = new long[9][][];
		short[][] nearTops = new short[9][];
		for (int i = 0; i < 9; i++) {
			Known c = find(cx + i % 3 - 1, cz + i / 3 - 1);
			if (c == null) continue;
			near[i] = c.see;
			nearTops[i] = tops(c);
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
				real[ci] = nearTops[ni][(wz & 15) << 4 | (wx & 15)];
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
		return new ChunkCaves(hideable, entrances.toLongArray(), yLo);
	}

	/** A space at least this wide and high (in blocks) is a cavern, not a tunnel or a room. */
	private static final int WIDE = 7, HIGH = 6;
	/** Scratch for classifyBySpace(): one long per row along x. */
	private long[] air = new long[0], open = new long[0], next = new long[0];

	/**
	 * The same for the Nether and the End. Open is every spot in a big space (WIDE x HIGH x WIDE without anything
	 * solid), and the see-through blocks up to K steps from one. Works on whole rows of blocks at once.
	 */
	private ChunkCaves classifyBySpace(long key) {
		long t0 = System.nanoTime();
		final int K = k, W = Math.min(16, K + WIDE), size = 16 + 2 * W, stride = size + 2;
		final int cx = Keys.cx(key), cz = Keys.cz(key);
		long[][][] near = new long[9][][];
		int secs = 0;
		for (int i = 0; i < 9; i++) {
			Known n = chunks.get(Keys.chunk(cx + i % 3 - 1, cz + i / 3 - 1));
			if (n == null) continue;
			long[][] c = near[i] = n.see;
			for (int s = sectionCount - 1; s >= secs; s--) if (c[s] != Bits.FULL) secs = s + 1;
		}
		// Nothing but air above this.
		final int height = Math.min(secs * 16 + HIGH + 2, sectionCount * 16), n = (height + 2) * stride;
		if (air.length < n) {
			air = new long[n];
			open = new long[n];
			next = new long[n];
		}
		long[] air = this.air, a = open, b = next;
		Arrays.fill(air, 0, n, 0);
		for (int lz = 0; lz < size; lz++) {
			int wz = lz - W + 16;
			for (int c = 0; c < 3; c++) {
				long[][] chunk = near[(wz >> 4) * 3 + c];
				if (chunk == null) continue; // not known: like solid ground
				int shift = c * 16 - 16 + W, z = wz & 15;
				for (int y = 0; y < height; y++) {
					long row = chunk[y >> 4][(y & 15) << 2 | z >> 2] >>> ((z & 3) << 4) & 0xFFFF;
					air[(y + 1) * stride + lz + 1] |= shift >= 0 ? row << shift : row >>> -shift;
				}
			}
		}
		long in = size == 64 ? -1L : (1L << size) - 1;
		for (int i = 0; i < n; i++) air[i] &= in;
		// Spots with nothing solid from here to WIDE - 1 further along x and z and HIGH - 1 up...
		for (int i = 0; i < n; i++) {
			long v = air[i];
			v &= v >>> 1;
			v &= v >>> 2;
			a[i] = v & v >>> 3;
		}
		for (int by : new int[] {1, 2, 3, stride, 2 * stride, 2 * stride}) {
			for (int i = 0; i < n - by; i++) a[i] &= a[i + by];
			Arrays.fill(a, n - by, n, 0);
		}
		// ...and all of that space.
		for (int by : new int[] {1, 2, 3, stride, 2 * stride, 2 * stride}) for (int i = n - 1; i >= by; i--) a[i] |= a[i - by];
		for (int i = 0; i < n; i++) {
			long v = a[i];
			v |= v << 1;
			v |= v << 2;
			a[i] = (v | v << 3) & air[i];
		}
		int from = stride + 1, to = n - stride - 1;
		b[0] = 0;
		for (int step = 0; step < K; step++) {
			long changed = 0;
			Arrays.fill(b, 0, from, 0);
			Arrays.fill(b, to, n, 0);
			for (int i = from; i < to; i++) {
				long v = a[i], w = (v | v << 1 | v >>> 1 | a[i - 1] | a[i + 1] | a[i - stride] | a[i + stride]) & air[i];
				b[i] = w;
				changed |= w ^ v;
			}
			long[] t = a;
			a = b;
			b = t;
			if (changed == 0) break;
		}
		long[][] hideable = new long[sectionCount][];
		LongArrayList entrances = new LongArrayList();
		for (int s = 0; s << 4 < height; s++) {
			long[] h = new long[Bits.WORDS];
			for (int y = s << 4; y < Math.min(height, (s + 1) << 4); y++) {
				for (int z = 0; z < 16; z++) {
					int i = (y + 1) * stride + z + W + 1;
					long v = a[i], round = v << 1 | v >>> 1 | a[i - 1] | a[i + 1] | a[i - stride] | a[i + stride];
					long shown = (v | round & ~air[i]) >>> W & 0xFFFF;
					h[(y & 15) << 2 | z >> 2] |= (~shown & 0xFFFF) << ((z & 3) << 4);
					for (long e = (round & air[i] & ~v) >>> W & 0xFFFF; e != 0; e &= e - 1) {
						entrances.add(Keys.pos((cx << 4) + Long.numberOfTrailingZeros(e), minY + y, (cz << 4) + z));
					}
				}
			}
			hideable[s] = Bits.isEmpty(h) ? null : Bits.compact(h);
			if (hideable[s] != null) topHidden = Math.max(topHidden, ((minSection + s) << 4) + 15);
		}
		Caves.classified++;
		Caves.classifyNanos += System.nanoTime() - t0;
		return new ChunkCaves(hideable, entrances.toLongArray(), Integer.MIN_VALUE);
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
