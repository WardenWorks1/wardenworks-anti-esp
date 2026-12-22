package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * For one world: which blocks are "open" (near the sky, where anyone can look) and which are hidden
 * (inside the ground, or air that's only reachable by going deep into a cave).
 *
 * See-through means anything that isn't a full solid block: air, water, glass, leaves, slabs, doors... (not lava: you
 * can't see through it, and lava lakes would join up every deep cave).
 * Sky: everything above the highest solid block of a column. A narrow hole (a dug shaft, a sinkhole) only counts as sky
 * near its top: looking down it from outside you see its walls, not the caves it passes on the way down.
 * The Nether has a roof and the End has nothing under its islands: in those, any big space is what the sky is elsewhere.
 * Open: see-through blocks you can reach from the sky in at most K steps through see-through blocks.
 * Always real: sky, open blocks, and every block touching them (the surface, cave mouths, walls you can see).
 * Hidden ("hideable"): everything else. A player gets hidden blocks as solid fill unless they're near them
 * or in the same air (see Caves).
 * An entrance is a hidden see-through block touching the always-real part: where a cave goes out of view.
 */
final class CaveMap {
	/** Result for one chunk. */
	static final class ChunkCaves {
		/** Per section: hidden blocks. null = none, Bits.FULL = all. */
		final long[][] hideable;
		/** Entrance blocks (packed BlockPos). */
		final long[] entrances;

		ChunkCaves(long[][] hideable, long[] entrances) {
			this.hideable = hideable;
			this.entrances = entrances;
		}
	}

	private static final int NO_COLUMN = Integer.MAX_VALUE;
	private static final byte SOLID = (byte) 0xFF;
	private static final byte ENTRANCE = (byte) 0xFE;

	final ServerLevel level;
	/** Open is any big space here, not only what's near the sky (Nether and End). */
	final boolean bySpace;
	/** Goes up whenever a block turns solid or see-through, or a chunk loads, unloads or is worked out again. */
	int version;
	final int minY, maxY, minSection, sectionCount;
	final int k;
	/** Highest y any chunk worked out so far has hidden blocks at (only goes up): nothing hidden is above it. */
	int topHidden = Integer.MIN_VALUE;
	final Long2ObjectOpenHashMap<ChunkCaves> chunks = new Long2ObjectOpenHashMap<>();
	/** Per chunk: y just above the highest solid block of each column (z << 4 | x). */
	private final Long2ObjectOpenHashMap<short[]> tops = new Long2ObjectOpenHashMap<>(); // y fits in a short: half the memory
	/** Per chunk, per section: see-through blocks (filled in when needed). */
	private final Long2ObjectOpenHashMap<long[][]> see = new Long2ObjectOpenHashMap<>();
	/** Chunks whose saved answer may be out of date. */
	final LongLinkedOpenHashSet dirty = new LongLinkedOpenHashSet();
	/** Blocks that turned see-through or solid this tick (packed BlockPos, see-through flag in `flipOpen`). */
	final LongArrayList flips = new LongArrayList();
	final it.unimi.dsi.fastutil.booleans.BooleanArrayList flipOpen = new it.unimi.dsi.fastutil.booleans.BooleanArrayList();
	/** Blocks that turned see-through this tick or last (their block updates may still be on the way). */
	it.unimi.dsi.fastutil.longs.LongOpenHashSet opening = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(), openingLast = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

	boolean justOpened(long pos) {
		return (!opening.isEmpty() && opening.contains(pos)) || (!openingLast.isEmpty() && openingLast.contains(pos));
	}

	void nextTick() {
		var t = openingLast;
		openingLast = opening;
		opening = t;
		opening.clear();
	}

	// Reused scratch space for classify().
	private int[] colTop = new int[0], realTop = new int[0];
	private byte[] depth = new byte[0];
	private int[] queue = new int[0];

	CaveMap(ServerLevel level, int k) {
		this.level = level;
		this.bySpace = level.dimensionType().hasCeiling() || level.dimension() == net.minecraft.world.level.Level.END;
		this.minY = level.getMinBuildHeight();
		this.maxY = (level.getMaxBuildHeight() - 1);
		this.minSection = level.getMinSection();
		this.sectionCount = level.getSectionsCount();
		this.k = k;
	}

	static boolean seeThrough(BlockState s) {
		return !s.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO) && !s.getFluidState().is(net.minecraft.tags.FluidTags.LAVA);
	}

	/** A narrow hole's sky ends this many blocks below the ground around it. */
	static final int HOLE_SKY = 2;
	/** How far around a column the ground is looked at to tell a narrow hole from open ground. */
	static final int HOLE_REACH = 4;

	@Nullable LevelChunk chunk(int cx, int cz) {
		return level.getChunkSource().getChunkNow(cx, cz);
	}

	// ---------------------------------------------------------------- cached answers

	/** The chunk's answer, worked out now if it's missing or out of date. */
	/**
	 * While set, a chunk whose answer may be out of date keeps its old one for now (it's worked out again at the end of
	 * the tick, and changed() sends what that opens up). Used while a block break is handled, to keep that quick.
	 */
	boolean lazy;

	ChunkCaves get(LevelChunk chunk) {
		long key = chunk.getPos().toLong();
		ChunkCaves c = chunks.get(key);
		if (c == null || (!lazy && dirty.contains(key))) {
			ChunkCaves old = c;
			c = classify(chunk);
			if (old != null) version++; // a new answer can't change what was cached for other chunks
			chunks.put(key, c);
			dirty.remove(key);
			if (old != null) Caves.changed(this, key, old, c);
		}
		return c;
	}

	/** The chunk's answer if it's loaded, else null. */
	@Nullable ChunkCaves get(int cx, int cz) {
		LevelChunk c = chunk(cx, cz);
		return c == null ? null : get(c);
	}

	/** Bytes held, roughly (arrays already in `seen` aren't counted again). */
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

	short[] tops(LevelChunk chunk) {
		long key = chunk.getPos().toLong();
		short[] t = tops.get(key);
		if (t == null) {
			t = new short[256];
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) t[z << 4 | x] = (short) scanTop(chunk, x, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z), z);
			}
			tops.put(key, t);
		}
		return t;
	}

	/** Going down from y, the y just above the first solid block (minY if there's none). */
	private int scanTop(LevelChunk chunk, int x, int y, int z) {
		LevelChunkSection[] secs = chunk.getSections();
		y = Math.min(y, maxY);
		while (y >= minY) {
			LevelChunkSection s = secs[(y >> 4) - minSection];
			if (s.hasOnlyAir()) {
				y = ((y >> 4) << 4) - 1;
				continue;
			}
			if (!seeThrough(s.getBlockState(x & 15, y & 15, z & 15))) break;
			y--;
		}
		return Math.max(y + 1, minY);
	}

	/** See-through blocks of one section. Shared FULL/EMPTY when the whole section is one or the other. */
	long[] see(LevelChunk chunk, int s) {
		long key = chunk.getPos().toLong();
		long[][] arr = see.get(key);
		if (arr == null) {
			arr = new long[sectionCount][];
			see.put(key, arr);
		}
		long[] b = arr[s];
		if (b != null) return b;
		LevelChunkSection sec = chunk.getSections()[s];
		if (sec.hasOnlyAir() || !sec.maybeHas(st -> !seeThrough(st))) {
			b = Bits.FULL;
		} else if (!sec.maybeHas(CaveMap::seeThrough)) {
			b = Bits.EMPTY;
		} else {
			b = new long[Bits.WORDS];
			BlockState last = null;
			boolean lastSee = false;
			for (int i = 0; i < 4096; i++) {
				BlockState st = sec.getBlockState(i & 15, i >> 8, (i >> 4) & 15);
				if (st != last) {
					// Runs of the same block are common: work the answer out once per run.
					last = st;
					lastSee = seeThrough(st);
				}
				if (lastSee) b[i >>> 6] |= 1L << i;
			}
			b = Bits.compact(b);
			if (b == null) b = Bits.EMPTY;
		}
		arr[s] = b;
		return b;
	}

	// ---------------------------------------------------------------- changes

	/** A block turned from solid to see-through or back. */
	void flip(BlockPos pos, boolean open) {
		int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
		long key = ChunkPos.asLong(cx, cz);
		int s = (pos.getY() >> 4) - minSection;
		long[][] arr = see.get(key);
		if (arr != null && s >= 0 && s < arr.length && arr[s] != null) {
			long[] b = arr[s];
			int i = Bits.index(pos.getX(), pos.getY(), pos.getZ());
			if (Bits.get(b, i) != open) {
				if (b == Bits.FULL || b == Bits.EMPTY) b = b.clone();
				if (open) Bits.set(b, i);
				else Bits.clear(b, i);
				arr[s] = b;
			}
		}
		short[] t = tops.get(key);
		if (t != null) {
			int ci = (pos.getZ() & 15) << 4 | (pos.getX() & 15);
			if (!open && pos.getY() >= t[ci]) {
				t[ci] = (short) (pos.getY() + 1);
			} else if (open && pos.getY() == t[ci] - 1) {
				LevelChunk c = chunk(cx, cz);
				if (c != null) t[ci] = (short) scanTop(c, pos.getX(), pos.getY() - 1, pos.getZ());
				else tops.remove(key);
			}
		}
		version++;
		flips.add(pos.asLong());
		flipOpen.add(open);
		if (open) opening.add(pos.asLong());
		markAround(cx, cz, true);
	}

	/** A block changed (or a chunk came or went): the chunks around it have to be worked out again. */
	private void markAround(int cx, int cz, boolean canWait) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				long key = ChunkPos.asLong(cx + dx, cz + dz);
				if (!chunks.containsKey(key)) continue;
				if (bySpace && (canWait || !allAround(cx + dx, cz + dz))) {
					later.putIfAbsent(key, AntiEsp.now() + LATER);
				} else {
					dirty.add(key);
					later.remove(key);
				}
			}
		}
	}

	/** Are all the chunks around this one loaded? Until then its edges aren't final. */
	private boolean allAround(int cx, int cz) {
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) if (chunk(cx + dx, cz + dz) == null) return false;
		return true;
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
			if (chunks.containsKey((long) e.getKey())) dirty.add((long) e.getKey());
		}
	}

	void loaded(LevelChunk chunk) {
		version++;
		long key = chunk.getPos().toLong();
		tops.remove(key);
		see.remove(key);
		chunks.remove(key);
		dirty.remove(key);
		later.remove(key);
		markAround(chunk.getPos().x, chunk.getPos().z, false);
	}

	void unloaded(LevelChunk chunk) {
		version++;
		long key = chunk.getPos().toLong();
		tops.remove(key);
		see.remove(key);
		chunks.remove(key);
		dirty.remove(key);
		later.remove(key);
		markAround(chunk.getPos().x, chunk.getPos().z, true);
	}

	// ---------------------------------------------------------------- the work

	/**
	 * Works out the hidden blocks of one chunk. Looks K+3 blocks into the chunks around it (unloaded ones count
	 * as solid ground with no sky, so nothing is shown by mistake; they're re-checked when they load).
	 */
	ChunkCaves classify(LevelChunk chunk) {
		if (bySpace) return classifyBySpace(chunk);
		long t0 = System.nanoTime();
		final int K = k;
		final int W = K + 3;
		final int size = 16 + 2 * W;
		final int cols = size * size;
		final int cx = chunk.getPos().x, cz = chunk.getPos().z;
		final int bx0 = (cx << 4) - W, bz0 = (cz << 4) - W;

		LevelChunk[] near = new LevelChunk[9];
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) near[(dz + 1) * 3 + dx + 1] = dx == 0 && dz == 0 ? chunk : chunk(cx + dx, cz + dz);
		}
		if (colTop.length < cols) colTop = new int[cols];
		if (realTop.length < cols) realTop = new int[cols];
		int[] top = colTop, real = realTop;
		LevelChunk[] colChunk = new LevelChunk[cols];
		int minTop = Integer.MAX_VALUE, maxTop = Integer.MIN_VALUE;
		for (int lz = 0; lz < size; lz++) {
			int wz = bz0 + lz;
			for (int lx = 0; lx < size; lx++) {
				int wx = bx0 + lx;
				LevelChunk c = near[((wz >> 4) - cz + 1) * 3 + (wx >> 4) - cx + 1];
				int ci = lz * size + lx;
				colChunk[ci] = c;
				if (c == null) {
					top[ci] = NO_COLUMN;
					continue;
				}
				real[ci] = tops(c)[(wz & 15) << 4 | (wx & 15)];
			}
		}
		// A column is a narrow hole when, in every direction, the ground within a few blocks is much higher.
		// Its sky then stops just below that ground, and the rest of the hole is treated like a cave.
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

		final int yLo = Math.max(minY, minTop - K - 3);
		final int yHi = Math.min(maxY, maxTop);
		final int height = Math.max(0, yHi - yLo + 1);
		final int cells = cols * height;
		if (depth.length < cells) depth = new byte[cells];
		Arrays.fill(depth, 0, cells, (byte) 0);
		if (queue.length < 4096) queue = new int[4096];
		int qn = 0;

		// Seeds: see-through blocks right next to a neighbouring column's sky (depth 1), and the top of a narrow hole.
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

		// Spread up to depth K+1 (the rim, still shown since it touches open air).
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

		// Always-real blocks of this chunk: each column from just under its own sky or a neighbour's sky
		// upwards, plus open blocks and everything touching them.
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
				// Rim: the last open air you can see from outside. Its walls show; see-through blocks past it
				// are entrances (hidden, sent as fill, so the cave looks like it ends there).
				for (int dir = 0; dir < 6; dir++) {
					int nx = lx + (dir == 0 ? 1 : dir == 1 ? -1 : 0), ny = y + (dir == 4 ? 1 : dir == 5 ? -1 : 0), nz = lz + (dir == 2 ? 1 : dir == 3 ? -1 : 0);
					if (nx < W || nz < W || nx >= W + 16 || nz >= W + 16 || ny < yLo || ny > yHi) continue;
					int nci = nz * size + nx;
					if (ny >= top[nci]) continue;
					int ni = (ny - yLo) * cols + nci;
					byte dn = depth[ni];
					if (dn == 0) {
						if (seeThrough(chunk, bx0 + nx, ny, bz0 + nz)) {
							depth[ni] = ENTRANCE;
							entrances.add(BlockPos.asLong(bx0 + nx, ny, bz0 + nz));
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
			if (y0 >= maxLow) continue; // all real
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

	/** A space at least this wide and high (in blocks) is a cavern, not a tunnel or a room. */
	private static final int WIDE = 7, HIGH = 6;
	/** Scratch for classifyBySpace(): one long per row along x. */
	private long[] air = new long[0], open = new long[0], next = new long[0];

	/**
	 * The same for the Nether and the End. Open is every spot in a big space (WIDE x HIGH x WIDE without anything
	 * solid), and the see-through blocks up to K steps from one. Works on whole rows of blocks at once.
	 */
	private ChunkCaves classifyBySpace(LevelChunk chunk) {
		long t0 = System.nanoTime();
		final int K = k, W = Math.min(16, K + WIDE), size = 16 + 2 * W, stride = size + 2;
		final int cx = chunk.getPos().x, cz = chunk.getPos().z;
		LevelChunk[] around = new LevelChunk[9];
		long[][][] near = new long[9][][];
		int secs = 0;
		for (int i = 0; i < 9; i++) {
			LevelChunk c = around[i] = i == 4 ? chunk : chunk(cx + i % 3 - 1, cz + i / 3 - 1);
			if (c == null) continue;
			for (int s = sectionCount - 1; s >= secs; s--) if (see(c, s) != Bits.FULL) secs = s + 1;
		}
		for (int i = 0; i < 9; i++) {
			if (around[i] == null) continue;
			for (int s = 0; s < secs; s++) see(around[i], s);
			near[i] = see.get(around[i].getPos().toLong());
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
				long[][] bits = near[(wz >> 4) * 3 + c];
				if (bits == null) continue; // not loaded: like solid ground
				int shift = c * 16 - 16 + W, z = wz & 15;
				for (int y = 0; y < height; y++) {
					long row = (y >> 4 < secs ? bits[y >> 4] : Bits.FULL)[(y & 15) << 2 | z >> 2] >>> ((z & 3) << 4) & 0xFFFF;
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
						entrances.add(BlockPos.asLong((cx << 4) + Long.numberOfTrailingZeros(e), minY + y, (cz << 4) + z));
					}
				}
			}
			hideable[s] = Bits.isEmpty(h) ? null : Bits.compact(h);
			if (hideable[s] != null) topHidden = Math.max(topHidden, ((minSection + s) << 4) + 15);
		}
		Caves.classified++;
		Caves.classifyNanos += System.nanoTime() - t0;
		return new ChunkCaves(hideable, entrances.toLongArray());
	}
	/** Marks a block of the chunk being classified (core coordinates 0..15) as always real. */
	private void markCore(long[][] marks, int x, int y, int z) {
		if (x < 0 || z < 0 || x > 15 || z > 15 || y < minY || y > maxY) return;
		int s = (y >> 4) - minSection;
		if (marks[s] == null) marks[s] = new long[Bits.WORDS];
		Bits.set(marks[s], Bits.index(x, y, z));
	}

	private boolean seeThrough(LevelChunk c, int x, int y, int z) {
		LevelChunkSection s = c.getSections()[(y >> 4) - minSection];
		return s.hasOnlyAir() || seeThrough(s.getBlockState(x & 15, y & 15, z & 15));
	}
}
