package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.Compat;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import java.util.ArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What of the hidden caves a player can actually see: only blocks with a clear line from their eye.
 *
 * A look starts in the hidden air the player is in (and at cave entrances close by) and spreads to the blocks next to it,
 * but only to blocks with a clear line from the eye to some point of them. Air in sight carries the look on; a solid
 * block in sight is shown and stops it. Each block gets a few lines (closest point first), walked block by block.
 * The answer is kept: once seen, a block stays real for that player.
 *
 * Two looks per player: a close one (16 blocks) redone each time the eye moves a little, and a far one (64 blocks) that
 * gets whatever time the close one leaves. Both share one budget per tick, so a big new cave is done in a tick or two.
 * Lines are walked from both ends at once: a blocked line is given up on after a few steps.
 * Standing still costs nothing. What the close look finds is sent that tick, the far one's finds within two ticks.
 */
final class CaveSight {
	static final int NEAR_RADIUS = 16;
	/**
	 * Work units (about one block walked by a line) per player per tick, for both looks together. Only used when there's
	 * something new to look at. LATE: when the server's Anti-ESP time for this tick is already used up.
	 */
	static final int BUDGET = 160_000, FAR_MIN = 20_000, LATE_BUDGET = 6_000;
	/** The close look is redone when the eye moved this far. */
	static final double NEAR_MOVE = 0.4;
	/**
	 * The far look is done in full when something changed or the eye moved FAR_MOVE since the last full one. In between,
	 * when the close look finds something new, the far look only goes on outwards from those new blocks (through blocks
	 * not seen before): new cave coming into view loads right away, and walking around what you've seen costs little.
	 * A running far look is only dropped (for a new one) when the eye moved FAR_RESTART: what it finds from a few blocks
	 * back is still in sight.
	 */
	static final double FAR_MOVE = 4, FAR_RESTART = 16;
	/** Bitsets kept for reuse per look (the rest are let go when a look is done). */
	private static final int POOL = 16;
	/**
	 * The margin (config caveSightMargin): within this many blocks of the eye, blocks touching air in sight are sent
	 * without more lines, and so is hidden air up to `margin` blocks past it (with its walls). Blocks you only see a
	 * sliver of show at once, and new cave is already there when it comes into view: no loading block by block.
	 */
	static final int MARGIN_RANGE = 24;
	private static int margin;

	public static long looks, cells, rays, steps, nanos, lateTicks, nearStarts, farStarts, nearUnits, farUnits, onwardUnits, entryUnits, marginUnits,
			fineStarts, fineUnits;

	private CaveSight() {
	}

	/** One look from one eye position. */
	static final class Pass {
		final boolean near;
		boolean active, started;
		/** Only goes on from blocks just seen, through blocks not seen before (cheap; see look()). */
		boolean onward;
		double ex, ey, ez;
		int radius, cellCap, visitedCount;
		final LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
		/** Cave entrances in range, closest first: each is checked (and looked in from) once the queue runs dry. */
		final it.unimi.dsi.fastutil.longs.LongArrayList entries = new it.unimi.dsi.fastutil.longs.LongArrayList();
		int entryAt;
		final Long2ObjectOpenHashMap<long[]> visited = new Long2ObjectOpenHashMap<>();
		private final ArrayList<long[]> pool = new ArrayList<>();
		private long lastKey = Long.MIN_VALUE;
		private long[] last;

		Pass(boolean near) {
			this.near = near;
		}

		void stop() {
			active = false;
			started = false;
			clear();
		}

		void clear() {
			boolean big = visited.size() > 64 || entries.size() > 1024;
			queue.clear();
			entries.clear();
			entryAt = 0;
			for (long[] b : visited.values()) {
				if (pool.size() >= POOL) break;
				java.util.Arrays.fill(b, 0L);
				pool.add(b);
			}
			visited.clear();
			if (big) {
				// A big look grew these: give the memory back.
				visited.trim();
				entries.trim();
				queue.trim();
			}
			lastKey = Long.MIN_VALUE;
			last = null;
			visitedCount = 0;
		}

		/** Marks the block as looked at. False if it already was. */
		boolean visit(int x, int y, int z) {
			long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
			long[] b;
			if (key == lastKey) {
				b = last;
			} else {
				b = visited.get(key);
				if (b == null) {
					b = pool.isEmpty() ? new long[Bits.WORDS] : pool.remove(pool.size() - 1);
					visited.put(key, b);
				}
				lastKey = key;
				last = b;
			}
			int i = Bits.index(x, y, z);
			if (Bits.get(b, i)) return false;
			Bits.set(b, i);
			visitedCount++;
			return true;
		}

		long memoryBytes() {
			return 64L + (visited.size() + pool.size()) * (16L + 8 * Bits.WORDS + 32) + 8L * entries.size() + 8L * queue.size();
		}

		boolean moved(Vec3 eye, double d) {
			double dx = eye.x - ex, dy = eye.y - ey, dz = eye.z - ez;
			return dx * dx + dy * dy + dz * dz > d * d;
		}
	}

	// ---------------------------------------------------------------- the world, as the looks see it

	/**
	 * Per section: hidden blocks and see-through blocks, looked up at most once a tick, kept in a small fixed table
	 * (a slot per section, by hash: no map, nothing made per lookup). A new tick, or a change in the world, empties it.
	 */
	private static final int SLOTS = 1 << 12, MASK = SLOTS - 1;
	private static final long[] slotKey = new long[SLOTS];
	private static final int[] slotGen = new int[SLOTS];
	private static final long[][] slotHidden = new long[SLOTS][], slotSee = new long[SLOTS][];
	private static final boolean[] slotLoaded = new boolean[SLOTS];
	private static int gen = 1;
	private static @org.jspecify.annotations.Nullable CaveMap sectionsOf;
	private static int sectionsVersion;
	/** The player being looked for: chunks their look ran into before they were loaded (looked at again when they come). */
	private static it.unimi.dsi.fastutil.longs.@org.jspecify.annotations.Nullable LongOpenHashSet blind;

	/** Called once a tick (blocks may have changed since). */
	static void newTick() {
		blind = null;
		gen++;
		sectionsOf = null;
	}

	/** The slot holding this section's bits. */
	private static int section(CaveMap m, int sx, int sy, int sz) {
		if (sectionsOf != m || sectionsVersion != m.version) {
			gen++;
			sectionsOf = m;
			sectionsVersion = m.version;
		}
		long key = SectionPos.asLong(sx, sy, sz);
		int i = (int) it.unimi.dsi.fastutil.HashCommon.mix(key) & MASK;
		if (slotGen[i] != gen || slotKey[i] != key) {
			LevelChunk chunk = m.chunk(sx, sz);
			long[] hid = null, see = null;
			if (chunk != null) {
				int si = sy - m.minSection;
				hid = m.get(chunk).hideable[si];
				see = m.see(chunk, si);
				if (sectionsVersion != m.version) {
					// Working this chunk out again changed the map: everything else in the table is old now.
					gen++;
					sectionsVersion = m.version;
				}
			}
			slotGen[i] = gen;
			slotKey[i] = key;
			slotLoaded[i] = chunk != null;
			slotHidden[i] = hid;
			slotSee[i] = see;
		}
		if (!slotLoaded[i] && blind != null) blind.add(ChunkPos.asLong(sx, sz));
		return i;
	}

	/** Can light pass this block? Outside the world counts as open; chunks that aren't loaded as solid. */
	static boolean open(CaveMap m, int x, int y, int z) {
		if (y < m.minY || y > m.maxY) return true;
		int i = section(m, x >> 4, y >> 4, z >> 4);
		return slotLoaded[i] && Bits.get(slotSee[i], Bits.index(x, y, z));
	}

	static boolean hidden(CaveMap m, int x, int y, int z) {
		if (y < m.minY || y > m.maxY) return false;
		int i = section(m, x >> 4, y >> 4, z >> 4);
		return slotLoaded[i] && Bits.get(slotHidden[i], Bits.index(x, y, z));
	}

	// ---------------------------------------------------------------- lines of sight

	/**
	 * Nothing solid strictly between a (the eye) and b (the blocks holding a and b don't count). Walked from both ends at
	 * once, a block at a time each: a blocked line is usually blocked close to one end (the walls of a shaft or tunnel
	 * around the eye, or the corner a block is around), so it's given up on after a few steps either way.
	 */
	static boolean clear(CaveMap m, double ax, double ay, double az, double bx, double by, double bz) {
		rays++;
		int x = Mth.floor(ax), y = Mth.floor(ay), z = Mth.floor(az);
		int ux = Mth.floor(bx), uy = Mth.floor(by), uz = Mth.floor(bz);
		int left = Math.abs(ux - x) + Math.abs(uy - y) + Math.abs(uz - z) - 1; // blocks in between
		if (left <= 0) return true;
		final int ex = x, ey = y, ez = z, tx = ux, ty = uy, tz = uz;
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
		// Each end keeps its current section's bits at hand.
		int csx = Integer.MIN_VALUE, csy = 0, csz = 0, dsx = Integer.MIN_VALUE, dsy = 0, dsz = 0;
		long[] see = null, see2 = null;
		boolean loaded = true, loaded2 = true;
		int st = 0;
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
			st++;
			if (x == tx && y == ty && z == tz) {
				steps += st;
				return true;
			}
			if (y >= m.minY && y <= m.maxY) {
				int qx = x >> 4, qy = y >> 4, qz = z >> 4;
				if (qx != csx || qy != csy || qz != csz) {
					csx = qx;
					csy = qy;
					csz = qz;
					int si = section(m, qx, qy, qz);
					loaded = slotLoaded[si];
					see = slotSee[si];
				}
				if (!loaded || !Bits.get(see, Bits.index(x, y, z))) {
					steps += st;
					return false;
				}
			}
			if (--left == 0) {
				steps += st;
				return true;
			}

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
			st++;
			if (ux == ex && uy == ey && uz == ez) {
				steps += st;
				return true;
			}
			if (uy >= m.minY && uy <= m.maxY) {
				int qx = ux >> 4, qy = uy >> 4, qz = uz >> 4;
				if (qx != dsx || qy != dsy || qz != dsz) {
					dsx = qx;
					dsy = qy;
					dsz = qz;
					int si = section(m, qx, qy, qz);
					loaded2 = slotLoaded[si];
					see2 = slotSee[si];
				}
				if (!loaded2 || !Bits.get(see2, Bits.index(ux, uy, uz))) {
					steps += st;
					return false;
				}
			}
			if (--left == 0) {
				steps += st;
				return true;
			}
		}
	}

	/** Grid used for the points of a block that get a line: the same 5 steps per side the tests check. */
	private static double snap(double t) {
		if (t <= 0.05) return 0.05;
		if (t >= 0.95) return 0.95;
		return 0.05 + 0.225 * Math.round((t - 0.05) / 0.225);
	}

	/** Can the eye see any part of this see-through block (air, water, glass...)? */
	static boolean seesOpen(CaveMap m, double ex, double ey, double ez, int x, int y, int z, boolean quick) {
		if (Mth.floor(ex) == x && Mth.floor(ey) == y && Mth.floor(ez) == z) return true;
		double px = x + snap(ex - x), py = y + snap(ey - y), pz = z + snap(ez - z);
		if (clear(m, ex, ey, ez, px, py, pz)) return true;
		if (clear(m, ex, ey, ez, x + 0.5, y + 0.5, z + 0.5)) return true;
		if (quick) return false;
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
		if (Mth.floor(ex) == x && Mth.floor(ey) == y && Mth.floor(ez) == z) return true;
		for (int d = 0; d < 6; d++) {
			int ax = d >> 1; // 0 = x, 1 = y, 2 = z
			boolean pos = (d & 1) == 0;
			double plane = ax == 0 ? x : ax == 1 ? y : z;
			double e = ax == 0 ? ex : ax == 1 ? ey : ez;
			if (pos ? e <= plane + 1 : e >= plane) continue; // facing away
			int nx = x + (ax == 0 ? (pos ? 1 : -1) : 0), ny = y + (ax == 1 ? (pos ? 1 : -1) : 0), nz = z + (ax == 2 ? (pos ? 1 : -1) : 0);
			if (!open(m, nx, ny, nz)) continue; // covered on that side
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
	static boolean sees(CaveMap m, Vec3 eye, int x, int y, int z) {
		return open(m, x, y, z) ? seesOpen(m, eye.x, eye.y, eye.z, x, y, z, false) : seesSolid(m, eye.x, eye.y, eye.z, x, y, z);
	}

	// ---------------------------------------------------------------- looking

	/** Per player, once a tick: start looks that are due, then carry them on within the budget. */
	static void look(ServerPlayer p, CaveView cv, CaveMap m, Vec3 eye, boolean late) {
		long t0 = System.nanoTime();
		if (late) lateTicks++;
		blind = cv.blind;
		shownOf = null; // others may have changed it since
		margin = AntiEsp.config.caveSightMargin;
		NEW_SEEN.clear();
		boolean again = cv.lookAgain || !cv.opened.isEmpty() || !cv.confirmed.isEmpty();
		boolean changed = cv.lookAgain;
		Pass n = cv.near, f = cv.far;
		boolean nearStart = again || !n.started || n.moved(eye, NEAR_MOVE);
		if (nearStart) {
			start(p, cv, m, n, eye);
			cv.fine.stop(); // a new spot (or something changed): the fine look is done again once they stand still
			cv.stillTicks = 0;
		}
		int used = run(cv, m, n, late ? LATE_BUDGET : BUDGET);
		if (!TO_SHOW.isEmpty()) cv.urgent = true;
		boolean nearNew = !NEW_SEEN.isEmpty(); // new air in sight: the far look goes on from there
		if (cv.lookAgain) cv.farStale = true;
		double fdx = eye.x - cv.fullX, fdy = eye.y - cv.fullY, fdz = eye.z - cv.fullZ;
		boolean fullDue = !f.started || cv.farStale || fdx * fdx + fdy * fdy + fdz * fdz >= FAR_MOVE * FAR_MOVE;
		if (f.active && !f.moved(eye, FAR_RESTART)) {
			// Keep it going, with what opened up and what the close look just found added.
			for (int i = 0; i < cv.opened.size(); i++) {
				long q = cv.opened.getLong(i);
				seed(cv, m, f, BlockPos.getX(q), BlockPos.getY(q), BlockPos.getZ(q), true);
			}
			for (int i = 0; i < cv.confirmed.size(); i++) {
				long q = cv.confirmed.getLong(i);
				seed(cv, m, f, BlockPos.getX(q), BlockPos.getY(q), BlockPos.getZ(q), false);
			}
			if (nearNew) onwardFrom(m, f);
		} else if (fullDue) {
			cv.farStale = false;
			cv.fullX = eye.x;
			cv.fullY = eye.y;
			cv.fullZ = eye.z;
			start(p, cv, m, f, eye);
		} else if (nearNew || !cv.opened.isEmpty()) {
			startOnward(cv, m, f, eye);
			onwardFrom(m, f);
		}
		cv.lookAgain = false;
		cv.opened.clear();
		cv.confirmed.clear();
		// The far look gets what's left (and always a little, so it gets done even on busy ticks). In a cave the lines
		// from the eye (below) do far away for much less: then they get most of it.
		boolean cave = cv.rays.active;
		int farUsed = run(cv, m, f, late ? LATE_BUDGET : cave ? FAR_MIN : Math.max(FAR_MIN, BUDGET - used));
		int spare = late || !cave ? 0 : Math.max(0, BUDGET - used - farUsed);
		// Long range, out to their view distance: lines from the eye, where they're looking first. What they find goes
		// out this tick.
		int shownBefore = cv.shownCount;
		aim(p, cv, m, eye, changed, late);
		rays(p, cv, m, eye, changed, late, spare);
		if (cv.shownCount != shownBefore) cv.urgent = true;
		// Came to rest a little off from where the fine look was done (too little for a new close look): do it again there.
		if (cv.fine.started && !cv.fine.active && cv.fine.moved(eye, FINE_MOVE) && cv.resting(eye)) cv.fine.stop();
		cv.eyeX = eye.x;
		cv.eyeY = eye.y;
		cv.eyeZ = eye.z;
		// Standing still with nothing else to do: the fine look, for slivers the quick lines missed.
		if (!nearStart && !late && !n.active && !f.active && ++cv.stillTicks >= FINE_WAIT) {
			int shown0 = cv.shownCount;
			fine(cv, m, eye);
			if (cv.shownCount != shown0) cv.urgent = true;
		}
		margin(cv, m);
		group(cv, m, late);
		if (!cv.urgent && closeBy(eye)) cv.urgent = true; // whichever look found them: close by goes out now
		flushShow(cv, m);
		blind = null;
		nanos += System.nanoTime() - t0;
	}

	private static void start(ServerPlayer p, CaveView cv, CaveMap m, Pass pass, Vec3 eye) {
		looks++;
		if (pass.near) nearStarts++;
		else farStarts++;
		pass.clear();
		pass.started = true;
		pass.active = true;
		pass.onward = false;
		pass.ex = eye.x;
		pass.ey = eye.y;
		pass.ez = eye.z;
		pass.radius = pass.near ? NEAR_RADIUS : AntiEsp.config.caveFloodRadius;
		pass.cellCap = pass.near ? Integer.MAX_VALUE : AntiEsp.config.caveFloodMaxBlocks;
		// The blocks the player is in.
		AABB box = p.getBoundingBox();
		for (int x = Mth.floor(box.minX); x <= Mth.floor(box.maxX - 1e-6); x++) {
			for (int y = Mth.floor(box.minY); y <= Mth.floor(Math.max(box.maxY, eye.y) - 1e-6); y++) {
				for (int z = Mth.floor(box.minZ); z <= Mth.floor(box.maxZ - 1e-6); z++) seed(cv, m, pass, x, y, z, false);
			}
		}
		seed(cv, m, pass, Mth.floor(eye.x), Mth.floor(eye.y), Mth.floor(eye.z), false);
		// Blocks that just opened up in view.
		for (int i = 0; i < cv.opened.size(); i++) {
			long q = cv.opened.getLong(i);
			seed(cv, m, pass, BlockPos.getX(q), BlockPos.getY(q), BlockPos.getZ(q), true);
		}
		// Blocks they aimed at (so in sight): no need to check.
		for (int i = 0; i < cv.confirmed.size(); i++) {
			long q = cv.confirmed.getLong(i);
			seed(cv, m, pass, BlockPos.getX(q), BlockPos.getY(q), BlockPos.getZ(q), false);
		}
		// Cave entrances in range: the look goes in from the ones in sight (checked a few at a time, closest first).
		int M = AntiEsp.config.caveEntranceDistance;
		if (M <= 0) return;
		int R = pass.near ? Math.min(M, pass.radius) : Math.max(M, pass.radius);
		double ex = eye.x, ey = eye.y, ez = eye.z;
		int bx = Mth.floor(ex), bz = Mth.floor(ez);
		for (int cx = (bx - R) >> 4; cx <= (bx + R) >> 4; cx++) {
			for (int cz = (bz - R) >> 4; cz <= (bz + R) >> 4; cz++) {
				CaveMap.ChunkCaves cc = m.get(cx, cz);
				if (cc == null) {
					cv.blind.add(ChunkPos.asLong(cx, cz));
					continue;
				}
				for (long e : cc.entrances) {
					if (dist2(e, ex, ey, ez) <= (double) R * R) pass.entries.add(e);
				}
			}
		}
		if (pass.entries.size() > 1) {
			it.unimi.dsi.fastutil.longs.LongArrays.quickSort(pass.entries.elements(), 0, pass.entries.size(),
					(a, b) -> Double.compare(dist2(a, ex, ey, ez), dist2(b, ex, ey, ez)));
		}
	}

	/** A far look that only goes on from blocks just seen (added with onwardFrom) and what opened up. */
	private static void startOnward(CaveView cv, CaveMap m, Pass pass, Vec3 eye) {
		looks++;
		farStarts++;
		pass.clear();
		pass.started = true;
		pass.active = true;
		pass.onward = true;
		pass.ex = eye.x;
		pass.ey = eye.y;
		pass.ez = eye.z;
		pass.radius = AntiEsp.config.caveFloodRadius;
		pass.cellCap = AntiEsp.config.caveFloodMaxBlocks;
		for (int i = 0; i < cv.opened.size(); i++) {
			long q = cv.opened.getLong(i);
			seed(cv, m, pass, BlockPos.getX(q), BlockPos.getY(q), BlockPos.getZ(q), true);
		}
	}

	/** Adds the see-through blocks the close look found this tick (in sight from the eye) to this far look. */
	private static void onwardFrom(CaveMap m, Pass pass) {
		for (int i = 0; i < NEW_SEEN.size(); i++) {
			long q = NEW_SEEN.getLong(i);
			if (pass.visit(BlockPos.getX(q), BlockPos.getY(q), BlockPos.getZ(q))) pass.queue.enqueue(q);
		}
	}

	private static double dist2(long pos, double ex, double ey, double ez) {
		double dx = BlockPos.getX(pos) + 0.5 - ex, dy = BlockPos.getY(pos) + 0.5 - ey, dz = BlockPos.getZ(pos) + 0.5 - ez;
		return dx * dx + dy * dy + dz * dz;
	}

	/** Starts the look from this block if it's hidden (and in sight, when asked). */
	private static void seed(CaveView cv, CaveMap m, Pass pass, int x, int y, int z, boolean check) {
		if (y < m.minY || y > m.maxY || !hidden(m, x, y, z)) return;
		if (!pass.visit(x, y, z)) return;
		boolean see = open(m, x, y, z);
		if (!check && isShown(cv, x, y, z)) {
			if (see) pass.queue.enqueue(BlockPos.asLong(x, y, z));
			return;
		}
		if (check) {
			if (isShown(cv, x, y, z)) {
				if (see && seesOpen(m, pass.ex, pass.ey, pass.ez, x, y, z, true)) pass.queue.enqueue(BlockPos.asLong(x, y, z));
				return;
			}
			if (!(see ? seesOpen(m, pass.ex, pass.ey, pass.ez, x, y, z, false) : seesSolid(m, pass.ex, pass.ey, pass.ez, x, y, z))) return;
		}
		show(cv, x, y, z);
		if (see) {
			long q = BlockPos.asLong(x, y, z);
			pass.queue.enqueue(q);
			NEW_SEEN.add(q);
		}
	}

	/** Why this block is or isn't shown (for tests). */
	static String why(CaveView cv, CaveMap m, Vec3 eye, int x, int y, int z) {
		Pass n = cv.near;
		long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
		long[] vb = n.visited.get(key);
		boolean vis = vb != null && Bits.get(vb, Bits.index(x, y, z));
		return String.format(java.util.Locale.ROOT, "hidden=%s open=%s shown=%s visitedNear=%s solidSeen=%s miss=%s seesNow=%s seesFromNear=%s nearEye=(%.2f,%.2f,%.2f)",
				hidden(m, x, y, z), open(m, x, y, z), isShown(cv, x, y, z), vis, seesSolid(m, eye.x, eye.y, eye.z, x, y, z), cv.rays.misses.contains(BlockPos.asLong(x, y, z)),
				seesOpen(m, eye.x, eye.y, eye.z, x, y, z, false), seesOpen(m, n.ex, n.ey, n.ez, x, y, z, false), n.ex, n.ey, n.ez);
	}

	private static final int[] DX = {1, -1, 0, 0, 0, 0}, DY = {0, 0, 1, -1, 0, 0}, DZ = {0, 0, 0, 0, 1, -1};

	/** Carries the look on for about `budget` units. Returns the units used. */
	private static int run(CaveView cv, CaveMap m, Pass pass, int budget) {
		if (!pass.active) return 0;
		long start = steps;
		int vis0 = pass.visitedCount;
		double r2 = (double) pass.radius * pass.radius;
		double m2 = margin > 0 ? (double) MARGIN_RANGE * MARGIN_RANGE : -1;
		double ex = pass.ex, ey = pass.ey, ez = pass.ez;
		while (true) {
			long used = steps - start + (pass.visitedCount - vis0) * 4L;
			if (used > budget) {
				if (pass.near) nearUnits += used;
				else if (pass.onward) onwardUnits += used;
				else farUnits += used;
				return (int) used;
			}
			if (pass.visitedCount > pass.cellCap) break;
			if (pass.queue.isEmpty()) {
				if (pass.entryAt >= pass.entries.size()) break;
				long e = pass.entries.getLong(pass.entryAt++);
				long u0 = steps + 4 * cells;
				seed(cv, m, pass, BlockPos.getX(e), BlockPos.getY(e), BlockPos.getZ(e), true);
				entryUnits += steps + 4 * cells - u0;
				continue;
			}
			long a = pass.queue.dequeueLong();
			int ax = BlockPos.getX(a), ay = BlockPos.getY(a), az = BlockPos.getZ(a);
			for (int d = 0; d < 6; d++) {
				int x = ax + DX[d], y = ay + DY[d], z = az + DZ[d];
				if (y < m.minY || y > m.maxY) continue;
				double dx = x + 0.5 - ex, dy = y + 0.5 - ey, dz = z + 0.5 - ez;
				if (dx * dx + dy * dy + dz * dz > r2) continue;
				if (!pass.visit(x, y, z)) continue;
				cells++;
				if (!hidden(m, x, y, z)) continue; // everyone has it for real anyway
				boolean see = open(m, x, y, z);
				if (isShown(cv, x, y, z)) {
					// Already theirs: a wall needs nothing; air carries the look on if it's still in sight from here
					// (an onward look stops there: the full looks go through what's been seen).
					if (see && !pass.onward && seesOpen(m, ex, ey, ez, x, y, z, true)) pass.queue.enqueue(BlockPos.asLong(x, y, z));
					continue;
				}
				// Everything in the queue is air in sight. Close by, what touches it is sent without more lines (the
				// margin): a wall you see a sliver of shows at once, and so does the air just round the corner.
				boolean close = dx * dx + dy * dy + dz * dz <= m2;
				if (!see) {
					if (close || seesSolid(m, ex, ey, ez, x, y, z)) show(cv, x, y, z);
					continue;
				}
				long q = BlockPos.asLong(x, y, z);
				if (seesOpen(m, ex, ey, ez, x, y, z, false)) {
					show(cv, x, y, z);
					pass.queue.enqueue(q);
					NEW_SEEN.add(q);
				} else if (close) {
					show(cv, x, y, z);
					MARGIN_SEEDS.add(q);
				}
			}
		}
		int used = (int) (steps - start + (pass.visitedCount - vis0) * 4L);
		if (pass.near) nearUnits += used;
		else if (pass.onward) onwardUnits += used;
		else farUnits += used;
		pass.active = false;
		pass.clear(); // done: let go of what it looked at (only a few bitsets are kept for the next look)
		return used;
	}

	// ---------------------------------------------------------------- standing still: the fine look

	/** Ticks of standing still (no new close look) before the fine look starts, and its work per tick. */
	static final int FINE_WAIT = 2, FINE_BUDGET = 60_000;
	/** The fine look is done again when they come to rest this far from where it was done. */
	static final double FINE_MOVE = 0.02;
	/** Points per side the fine look tries (the same grid the tests use). */
	private static final double[] GRID = {0.05, 0.275, 0.5, 0.725, 0.95};

	/** Can the eye see any of 5x5x5 points inside this see-through block? */
	static boolean seesOpenFine(CaveMap m, double ex, double ey, double ez, int x, int y, int z) {
		if (Mth.floor(ex) == x && Mth.floor(ey) == y && Mth.floor(ez) == z) return true;
		if (!facingOpen(m, ex, ey, ez, x, y, z)) return false;
		for (double u : GRID) {
			for (double v : GRID) {
				for (double w : GRID) {
					if (clear(m, ex, ey, ez, x + u, y + v, z + w)) return true;
				}
			}
		}
		return false;
	}

	/** Can the eye see any of 5x5 points on any side of this solid block (sides facing the eye, open in front)? */
	static boolean seesSolidFine(CaveMap m, double ex, double ey, double ez, int x, int y, int z) {
		if (Mth.floor(ex) == x && Mth.floor(ey) == y && Mth.floor(ez) == z) return true;
		for (int d = 0; d < 6; d++) {
			int ax = d >> 1;
			boolean pos = (d & 1) == 0;
			double plane = ax == 0 ? x : ax == 1 ? y : z;
			double e = ax == 0 ? ex : ax == 1 ? ey : ez;
			if (pos ? e <= plane + 1 : e >= plane) continue;
			if (!open(m, x + (ax == 0 ? (pos ? 1 : -1) : 0), y + (ax == 1 ? (pos ? 1 : -1) : 0), z + (ax == 2 ? (pos ? 1 : -1) : 0))) continue;
			double w = pos ? plane + 1.05 : plane - 0.05;
			int bu = ax == 0 ? y : x, bv = ax == 2 ? y : z;
			for (double u : GRID) {
				for (double v : GRID) {
					if (side(m, ex, ey, ez, ax, w, bu + u, bv + v)) return true;
				}
			}
		}
		return false;
	}

	/** Is any side of this block that faces the eye open in front? (Without that, no line can reach it.) */
	private static boolean facingOpen(CaveMap m, double ex, double ey, double ez, int x, int y, int z) {
		return (ex > x + 1 && open(m, x + 1, y, z)) || (ex < x && open(m, x - 1, y, z))
				|| (ey > y + 1 && open(m, x, y + 1, z)) || (ey < y && open(m, x, y - 1, z))
				|| (ez > z + 1 && open(m, x, y, z + 1)) || (ez < z && open(m, x, y, z - 1));
	}

	/**
	 * The fine look: hidden blocks next to what this player already has, close by, each checked with many lines. What's
	 * in sight is sent (with the margin round it) and checked on from. Done once per spot, when they stand still.
	 */
	private static void fine(CaveView cv, CaveMap m, Vec3 eye) {
		Pass q = cv.fine;
		if (q.started && !q.active) return; // done for this spot
		long u0 = steps + 4 * cells;
		if (!q.started) startFine(cv, m, q, eye);
		double r2 = (double) MARGIN_RANGE * MARGIN_RANGE;
		double ex = q.ex, ey = q.ey, ez = q.ez;
		while (!q.queue.isEmpty()) {
			if (steps + 4 * cells - u0 > FINE_BUDGET) {
				fineUnits += steps + 4 * cells - u0;
				return;
			}
			long a = q.queue.dequeueLong();
			int ax = BlockPos.getX(a), ay = BlockPos.getY(a), az = BlockPos.getZ(a);
			cells++;
			boolean see = open(m, ax, ay, az);
			if (!(see ? seesOpenFine(m, ex, ey, ez, ax, ay, az) : seesSolidFine(m, ex, ey, ez, ax, ay, az))) continue;
			show(cv, ax, ay, az);
			if (!see) continue;
			// Air in sight: what touches it is next (and close by it's sent anyway, as the margin).
			for (int d = 0; d < 6; d++) {
				int x = ax + DX[d], y = ay + DY[d], z = az + DZ[d];
				if (y < m.minY || y > m.maxY) continue;
				double dx = x + 0.5 - ex, dy = y + 0.5 - ey, dz = z + 0.5 - ez;
				if (dx * dx + dy * dy + dz * dz > r2) continue;
				if (!hidden(m, x, y, z) || isShown(cv, x, y, z) || !q.visit(x, y, z)) continue;
				q.queue.enqueue(BlockPos.asLong(x, y, z));
				if (margin > 0) {
					show(cv, x, y, z);
					if (open(m, x, y, z)) MARGIN_SEEDS.add(BlockPos.asLong(x, y, z));
				}
			}
		}
		fineUnits += steps + 4 * cells - u0;
		q.active = false;
		q.queue.clear();
		q.visited.clear();
	}

	/** Starts the fine look: every hidden block close by that touches air this player has. */
	private static void startFine(CaveView cv, CaveMap m, Pass q, Vec3 eye) {
		fineStarts++;
		q.clear();
		q.started = true;
		q.active = true;
		q.ex = eye.x;
		q.ey = eye.y;
		q.ez = eye.z;
		int R = MARGIN_RANGE;
		double r2 = (double) R * R;
		int ex = Mth.floor(eye.x), ey = Mth.floor(eye.y), ez = Mth.floor(eye.z);
		for (Long2ObjectMap.Entry<long[]> e : cv.shown.long2ObjectEntrySet()) {
			long key = e.getLongKey();
			int bx = SectionPos.x(key) << 4, by = SectionPos.y(key) << 4, bz = SectionPos.z(key) << 4;
			if (bx > ex + R || bx + 16 < ex - R || by > ey + R || by + 16 < ey - R || bz > ez + R || bz + 16 < ez - R) continue;
			long[] b = e.getValue();
			for (int w = 0; w < Bits.WORDS; w++) {
				long word = b[w];
				while (word != 0) {
					int i = w << 6 | Long.numberOfTrailingZeros(word);
					word &= word - 1;
					int x = bx + (i & 15), y = by + (i >> 8), z = bz + ((i >> 4) & 15);
					double dx = x + 0.5 - eye.x, dy = y + 0.5 - eye.y, dz = z + 0.5 - eye.z;
					if (dx * dx + dy * dy + dz * dz > r2) continue;
					cells++;
					if (!open(m, x, y, z)) continue;
					for (int d = 0; d < 6; d++) {
						int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
						if (ny < m.minY || ny > m.maxY) continue;
						if (!hidden(m, nx, ny, nz) || isShown(cv, nx, ny, nz) || !q.visit(nx, ny, nz)) continue;
						q.queue.enqueue(BlockPos.asLong(nx, ny, nz));
					}
				}
			}
		}
		// Cave entrances close by (where hidden air touches air everyone has).
		for (int cx = (ex - R) >> 4; cx <= (ex + R) >> 4; cx++) {
			for (int cz = (ez - R) >> 4; cz <= (ez + R) >> 4; cz++) {
				CaveMap.ChunkCaves cc = m.get(cx, cz);
				if (cc == null) continue;
				for (long en : cc.entrances) {
					if (dist2(en, eye.x, eye.y, eye.z) > r2) continue;
					int x = BlockPos.getX(en), y = BlockPos.getY(en), z = BlockPos.getZ(en);
					if (!isShown(cv, x, y, z) && q.visit(x, y, z)) q.queue.enqueue(en);
				}
			}
		}
	}

	// ---------------------------------------------------------------- long range: lines from the eye

	/**
	 * Out to the player's view distance, lines are cast from the eye in every direction. Each goes on through see-through
	 * blocks and stops at the first solid one: the hidden blocks it passes and the one it stops at are in sight, and sent.
	 * A line splits in four once lines are more than RAY_GAP blocks apart, so every block in sight out there gets one,
	 * and a big open cave costs about a step per block of it (the close and far looks give each block its own lines,
	 * which is far more work per block far away).
	 *
	 * Lines that land on a floor or wall at a low angle (a lava lake seen from its shore) are far apart where they land:
	 * the blocks around where a line lands are checked too (each with its own lines from the eye, see spread()).
	 * The way the player is looking goes first, picked again every tick: what's on their screen turns real first.
	 * Only cast from hidden air (a cave): above ground most lines would be sky.
	 */
	static final double RAY_GAP = 0.8;
	/** A new cast once the eye moved this far since the last one started; a running one is dropped past RAY_RESTART. */
	static final double RAY_MOVE = 3, RAY_RESTART = 12;
	/** Steps per player per tick (and when Anti-ESP is out of time this tick). */
	static final int RAY_BUDGET = 200_000, RAY_LATE_BUDGET = 6_000;
	/**
	 * A line gives up after this many see-through blocks in a row that aren't hidden (it's left the caves): enough to
	 * cross a ravine or a big open cave to the cave mouths on the other side. Lines round the crosshair go further.
	 */
	static final int RAY_OPEN_RUN = 64, AIM_OPEN_RUN = 160, NEAR_OPEN_RUN = 24;
	/** Most blocks kept per player as just out of sight (see Rays.misses). */
	static final int MISS_MAX = 4096;
	/** Most blocks around where a line lands that are looked at (in each direction, along the floor or wall). */
	static final int SPREAD_MAX = 12;
	/** Cells per side of a cube face the lines start in: each cell is done on its own, the one looked at first. */
	private static final int CELLS = 4, STACKS = 6 * CELLS * CELLS;
	/** Middle of each start cell, as a direction from the eye. */
	private static final double[][] CELL_DIR = new double[STACKS][];

	static {
		for (int f = 0; f < 6; f++) {
			for (int i = 0; i < CELLS; i++) {
				for (int j = 0; j < CELLS; j++) {
					double u = -1 + (i + 0.5) * 2.0 / CELLS, v = -1 + (j + 0.5) * 2.0 / CELLS, s = (f & 1) == 0 ? 1 : -1;
					int axis = f >> 1;
					double dx = axis == 0 ? s : axis == 1 ? v : u, dy = axis == 0 ? u : axis == 1 ? s : v, dz = axis == 0 ? v : axis == 1 ? u : s;
					double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
					CELL_DIR[(f * CELLS + i) * CELLS + j] = new double[] {dx / len, dy / len, dz / len};
				}
			}
		}
	}

	public static long rayCasts, rayUnits, spreadShown, backUnits, spreadUnits, aimUnits, missUnits;

	/** One cast of lines, per player. */
	static final class Rays {
		boolean active, done, pending;
		double ex, ey, ez, maxDist;
		/** The cube face the aim cone's lines start on (see aim()). */
		int face;
		/** This is the aim cone. */
		final boolean aim;
		/**
		 * Blocks that were looked at around where lines landed but weren't in sight (just behind something): the edge of
		 * what's hidden behind a bump or a pillar. Looked at again at each new cast, so what comes out from behind as
		 * they move shows (and what's next to it, see spread()). Oldest dropped past MISS_MAX.
		 */
		final it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet misses = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();
		/** At most one go a tick (a break looks again at once, and fast mining could stack them). */
		long tick = -1;
		/** Lines still to walk, per start cell, four numbers each: u, v, size (on the face), distance to start from. */
		final it.unimi.dsi.fastutil.doubles.DoubleArrayList[] stacks = new it.unimi.dsi.fastutil.doubles.DoubleArrayList[STACKS];
		/** Blocks around where lines landed, still to look at (see spread()), and how far on from each they may go. */
		final Pass spread = new Pass(false);
		final it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue spreadLeft = new it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue();

		Rays(boolean aim) {
			this.aim = aim;
			for (int k = 0; k < STACKS; k++) stacks[k] = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
		}

		boolean empty() {
			for (var st : stacks) if (!st.isEmpty()) return false;
			return spread.queue.isEmpty();
		}

		void clearWork() {
			for (var st : stacks) {
				st.clear();
				if (st.elements().length > 4096) st.trim();
			}
			boolean big = spread.visitedCount > 4096;
			spread.clear();
			spreadLeft.clear();
			if (big) spreadLeft.trim();
		}

		void stop() {
			active = false;
			done = false;
			pending = false;
			clearWork();
			misses.clear();
			misses.trim();
		}

		long memoryBytes() {
			long b = 64 + spread.memoryBytes() + 4L * spreadLeft.size() + 24L * misses.size();
			for (var st : stacks) b += 24 + 8L * st.elements().length;
			return b;
		}
	}

	/** Start cells in the order they're done this tick (the ones nearest the look first). */
	private static final int[] ORDER = new int[STACKS];
	private static final double[] ORDER_DOT = new double[STACKS];

	/** Half the width of the aim cone (see aim()), on a cube face (about 12 degrees), and its work per tick. */
	static final double AIM_HALF = 0.21;
	static final int AIM_BUDGET = 40_000, AIM_LATE_BUDGET = 10_000;

	static double viewDistance(ServerPlayer p) {
		int vd = ((dev.wardenworks.antiesp.mixin.ChunkMapAccessor) Compat.level(p).getChunkSource().chunkMap).wardenworks$viewDistance(p);
		return Mth.clamp(vd * 16, 64, 512);
	}

	/**
	 * Where they're looking, now: a small cone of lines (about 24 degrees wide) round their crosshair, from where they are
	 * this tick. Cast again each time they turn or move, so the block they look at is real the same tick, wherever the
	 * full cast (which starts from where they were) has got to.
	 */
	private static void aim(ServerPlayer p, CaveView cv, CaveMap m, Vec3 eye, boolean changed, boolean late) {
		Rays r = cv.aim;
		long now = AntiEsp.tickNumber();
		if (r.tick == now) return;
		r.tick = now;
		Vec3 look = p.getLookAngle();
		double lx = look.x - cv.aimLx, ly = look.y - cv.aimLy, lz = look.z - cv.aimLz;
		double ex = eye.x - r.ex, ey = eye.y - r.ey, ez = eye.z - r.ez;
		boolean moved = ex * ex + ey * ey + ez * ez > 0.5 * 0.5;
		boolean again = changed || !r.done || moved || lx * lx + ly * ly + lz * lz > 0.03 * 0.03;
		// The full cast just started from about here and is done: the cone would find nothing new.
		Rays full = cv.rays;
		double fx = eye.x - full.ex, fy = eye.y - full.ey, fz = eye.z - full.ez;
		boolean cone = !(!full.active && full.done && fx * fx + fy * fy + fz * fz < 1);
		if (again && !cone && !moved && !changed) again = false;
		if (again) {
			r.clearWork();
			r.active = false;
			r.done = true;
			r.ex = eye.x;
			r.ey = eye.y;
			r.ez = eye.z;
			cv.aimLx = look.x;
			cv.aimLy = look.y;
			cv.aimLz = look.z;
			int bx = Mth.floor(eye.x), by = Mth.floor(eye.y), bz = Mth.floor(eye.z);
			if (!open(m, bx, by, bz)) return; // eye inside a block
			r.active = true;
			r.maxDist = viewDistance(p);
			// Moved: what came out from behind something since (shadows move as you walk) is looked around from first.
			if (moved || changed) misses(cv, m, r, steps + (late ? AIM_LATE_BUDGET : MISS_BUDGET));
			if (cone) {
				double ax = Math.abs(look.x), ay = Math.abs(look.y), az = Math.abs(look.z);
				int axis = ax >= ay && ax >= az ? 0 : ay >= az ? 1 : 2;
				double a = axis == 0 ? look.x : axis == 1 ? look.y : look.z;
				r.face = axis * 2 + (a > 0 ? 0 : 1);
				double inv = 1 / Math.abs(a);
				double uc = (axis == 0 ? look.y : axis == 1 ? look.z : look.x) * inv, vc = (axis == 0 ? look.z : axis == 1 ? look.x : look.y) * inv;
				// 4 x 4 lines to start (a little past the face's edge is fine: the line just points that way). The middle
				// ones are done first.
				double size = AIM_HALF / 2;
				for (int ring = 1; ring >= 0; ring--) {
					for (int i = 0; i < 4; i++) {
						for (int j = 0; j < 4; j++) {
							boolean inner = (i == 1 || i == 2) && (j == 1 || j == 2);
							if (inner == (ring == 0)) push(r.stacks[0], uc - AIM_HALF + size * i, vc - AIM_HALF + size * j, size, 0);
						}
					}
				}
			}
		}
		if (!r.active) return;
		// Even when Anti-ESP is out of time this tick, a little: what they're looking at matters most.
		long s0 = steps, limit = s0 + (late ? AIM_LATE_BUDGET : AIM_BUDGET);
		it.unimi.dsi.fastutil.doubles.DoubleArrayList st = r.stacks[0];
		spread(cv, m, r, limit);
		while (!st.isEmpty() && steps < limit) {
			int sz = st.size();
			double t0 = st.getDouble(sz - 1), size = st.getDouble(sz - 2), v0 = st.getDouble(sz - 3), u0 = st.getDouble(sz - 4);
			st.size(sz - 4);
			ray(cv, m, r, st, r.face, u0, v0, size, t0);
			spread(cv, m, r, limit);
		}
		aimUnits += steps - s0;
		if (r.empty()) {
			r.active = false;
			r.clearWork();
		}
	}

	/** Work per look at the blocks just out of sight (see Rays.misses). */
	static final int MISS_BUDGET = 30_000;
	private static final it.unimi.dsi.fastutil.longs.LongArrayList STILL_MISSED = new it.unimi.dsi.fastutil.longs.LongArrayList();

	/**
	 * Looks again at the blocks that were just out of sight (from `into`'s eye): what's in sight now is sent and looked
	 * around from (in `into`). The ones looked at go to the back, so the next go starts with the others.
	 */
	private static void misses(CaveView cv, CaveMap m, Rays into, long limit) {
		var set = cv.rays.misses;
		if (set.isEmpty()) return;
		long m0 = steps;
		STILL_MISSED.clear();
		var it = set.iterator();
		while (it.hasNext() && steps < limit) {
			long q = it.nextLong();
			it.remove();
			int x = BlockPos.getX(q), y = BlockPos.getY(q), z = BlockPos.getZ(q);
			if (!hidden(m, x, y, z) || open(m, x, y, z) || isShown(cv, x, y, z)) continue;
			if (!seesSolid(m, into.ex, into.ey, into.ez, x, y, z)) {
				STILL_MISSED.add(q);
				continue;
			}
			show(cv, x, y, z);
			spreadShown++;
			if (into.spread.visit(x, y, z)) {
				into.spread.queue.enqueue(q);
				into.spreadLeft.enqueue(SPREAD_MAX << 8 | SPREAD_MAX);
			}
		}
		for (int i = 0; i < STILL_MISSED.size(); i++) set.add(STILL_MISSED.getLong(i));
		missUnits += steps - m0;
	}

	private static void rays(ServerPlayer p, CaveView cv, CaveMap m, Vec3 eye, boolean changed, boolean late, int spare) {
		Rays r = cv.rays;
		if (changed) r.pending = true;
		long now = AntiEsp.tickNumber();
		if (r.tick == now) return;
		r.tick = now;
		double dx = eye.x - r.ex, dy = eye.y - r.ey, dz = eye.z - r.ez, d2 = dx * dx + dy * dy + dz * dz;
		if (r.active && d2 > RAY_RESTART * RAY_RESTART) r.active = false;
		if (!r.active) {
			if (r.done && !r.pending && d2 < RAY_MOVE * RAY_MOVE) return;
			int bx = Mth.floor(eye.x), by = Mth.floor(eye.y), bz = Mth.floor(eye.z);
			if (!hidden(m, bx, by, bz) || !open(m, bx, by, bz)) return; // not in a cave
			rayCasts++;
			r.active = true;
			r.done = true;
			r.pending = false;
			r.ex = eye.x;
			r.ey = eye.y;
			r.ez = eye.z;
			r.maxDist = viewDistance(p);
			r.clearWork();
			// What was just out of sight last time: what's come out from behind something is looked around from first.
			misses(cv, m, r, steps + MISS_BUDGET);
			double cell = 2.0 / CELLS;
			for (int f = 0; f < 6; f++) {
				for (int i = 0; i < CELLS; i++) {
					for (int j = 0; j < CELLS; j++) push(r.stacks[(f * CELLS + i) * CELLS + j], -1 + cell * i, -1 + cell * j, cell, 0);
				}
			}
		}
		long s0 = steps;
		long limit = s0 + (late ? RAY_LATE_BUDGET : RAY_BUDGET + spare);
		// What's left of the cast, the cells nearest where they're looking now first.
		Vec3 look = p.getLookAngle();
		int n = 0;
		for (int k = 0; k < STACKS; k++) {
			if (r.stacks[k].isEmpty()) continue;
			double[] c = CELL_DIR[k];
			double d = c[0] * look.x + c[1] * look.y + c[2] * look.z;
			int at = n++;
			while (at > 0 && ORDER_DOT[at - 1] < d) {
				ORDER[at] = ORDER[at - 1];
				ORDER_DOT[at] = ORDER_DOT[at - 1];
				at--;
			}
			ORDER[at] = k;
			ORDER_DOT[at] = d;
		}
		spread(cv, m, r, limit); // left from last tick
		for (int o = 0; o < n && steps < limit; o++) {
			int k = ORDER[o];
			it.unimi.dsi.fastutil.doubles.DoubleArrayList st = r.stacks[k];
			int f = k / (CELLS * CELLS);
			while (!st.isEmpty() && steps < limit) {
				int sz = st.size();
				double t0 = st.getDouble(sz - 1), size = st.getDouble(sz - 2), v0 = st.getDouble(sz - 3), u0 = st.getDouble(sz - 4);
				st.size(sz - 4);
				ray(cv, m, r, st, f, u0, v0, size, t0);
				spread(cv, m, r, limit);
			}
		}
		rayUnits += steps - s0;
		if (r.empty()) {
			r.active = false;
			r.clearWork();
		}
	}

	private static void push(it.unimi.dsi.fastutil.doubles.DoubleArrayList s, double u0, double v0, double size, double t) {
		s.add(u0);
		s.add(v0);
		s.add(size);
		s.add(t);
	}

	/** Walks one line (through the middle of its square of the face) from distance t0 until it's blocked or splits. */
	private static void ray(CaveView cv, CaveMap m, Rays r, it.unimi.dsi.fastutil.doubles.DoubleArrayList stack, int f, double u0, double v0, double size, double t0) {
		double u = u0 + size / 2, v = v0 + size / 2, s = (f & 1) == 0 ? 1 : -1;
		int axis = f >> 1;
		double dx = axis == 0 ? s : axis == 1 ? v : u;
		double dy = axis == 0 ? u : axis == 1 ? s : v;
		double dz = axis == 0 ? v : axis == 1 ? u : s;
		double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
		dx /= len;
		dy /= len;
		dz /= len;
		double px = r.ex + dx * t0, py = r.ey + dy * t0, pz = r.ez + dz * t0;
		// A finer line from a split is a little off its parent's (less than half a block where it split), so it could
		// slip past the edge of something the parent only just got by: its own way from the eye is checked. Walked from
		// both ends at once, a blocked one stops after a few blocks (most are blocked right by the eye or the split).
		if (t0 > 0) {
			long b0 = steps;
			boolean ok = clear(m, r.ex, r.ey, r.ez, px, py, pz);
			backUnits += steps - b0;
			if (!ok) return;
		}
		int x = Mth.floor(px), y = Mth.floor(py), z = Mth.floor(pz);
		int sx = dx > 0 ? 1 : -1, sy = dy > 0 ? 1 : -1, sz = dz > 0 ? 1 : -1;
		double inf = Double.POSITIVE_INFINITY;
		double tdx = dx != 0 ? Math.abs(1 / dx) : inf, tdy = dy != 0 ? Math.abs(1 / dy) : inf, tdz = dz != 0 ? Math.abs(1 / dz) : inf;
		double tmx = dx > 0 ? t0 + (x + 1 - px) / dx : dx < 0 ? t0 + (x - px) / dx : inf;
		double tmy = dy > 0 ? t0 + (y + 1 - py) / dy : dy < 0 ? t0 + (y - py) / dy : inf;
		double tmz = dz > 0 ? t0 + (z + 1 - pz) / dz : dz < 0 ? t0 + (z - pz) / dz : inf;
		double t = t0, max = r.maxDist;
		int csx = Integer.MIN_VALUE, csy = 0, csz = 0;
		long[] see = null, hid = null;
		boolean loaded = true;
		int openRun = 0, st = 0, lastAxis = -1;
		while (t <= max) {
			if (t > t0 && size * t > RAY_GAP) {
				// Lines this far apart could miss a block: four finer ones go on from here.
				double h = size / 2;
				push(stack, u0, v0, h, t);
				push(stack, u0 + h, v0, h, t);
				push(stack, u0, v0 + h, h, t);
				push(stack, u0 + h, v0 + h, h, t);
				break;
			}
			if (y < m.minY || y > m.maxY) break; // out of the world: nothing hidden there
			int qx = x >> 4, qy = y >> 4, qz = z >> 4;
			if (qx != csx || qy != csy || qz != csz) {
				csx = qx;
				csy = qy;
				csz = qz;
				int si = section(m, qx, qy, qz);
				loaded = slotLoaded[si];
				see = slotSee[si];
				hid = slotHidden[si];
			}
			if (!loaded) break;
			int i = Bits.index(x, y, z);
			boolean through = Bits.get(see, i);
			boolean fresh = false;
			if (Bits.get(hid, i)) {
				openRun = 0;
				if (!isShown(cv, x, y, z)) {
					show(cv, x, y, z);
					fresh = true;
				}
			} else if (through && (++openRun > (r.aim ? AIM_OPEN_RUN : RAY_OPEN_RUN) || (dy >= 0 && y > m.topHidden))) {
				break; // left the caves for good, or going up into the sky above everything hidden
			}
			if (!through) {
				// Landed on a floor or wall. The lower the angle, the further apart lines land on it: look around there.
				// On a block they already had, only right next to it (what's around was looked at when it was sent), except
				// where they're looking.
				double c = lastAxis == 0 ? Math.abs(dx) : lastAxis == 1 ? Math.abs(dy) : lastAxis == 2 ? Math.abs(dz) : 1;
				double gap = Math.min(RAY_GAP, size * Math.max(t, 1));
				int left = Math.min(SPREAD_MAX, (int) Math.ceil(0.5 * gap / Math.max(c, 0.04)) + 1);
				// Lines that came a long way over open ground (past where 0.1.5 stopped them) only look right round where they
				// land on it, or far terrain would cost a lot; on lava and near ground they look round fully.
				boolean hiddenHere = Bits.get(hid, i);
				if (hiddenHere ? !fresh && !r.aim : openRun > NEAR_OPEN_RUN && !r.aim) left = Math.min(left, 2);
				if (r.spread.visit(x, y, z)) {
					r.spread.queue.enqueue(BlockPos.asLong(x, y, z));
					r.spreadLeft.enqueue(left << 8 | left);
				}
				break;
			}
			st++;
			if (tmx < tmy) {
				if (tmx < tmz) {
					x += sx;
					t = tmx;
					tmx += tdx;
					lastAxis = 0;
				} else {
					z += sz;
					t = tmz;
					tmz += tdz;
					lastAxis = 2;
				}
			} else if (tmy < tmz) {
				y += sy;
				t = tmy;
				tmy += tdy;
				lastAxis = 1;
			} else {
				z += sz;
				t = tmz;
				tmz += tdz;
				lastAxis = 2;
			}
		}
		steps += st + 1;
	}

	/**
	 * Looks around where lines landed: solid blocks touching see-through ones (the floor or wall the line landed on)
	 * within a few blocks of it, going from block to block by sides and edges. Each that's hidden and not sent yet gets lines from the eye like the far look gives it,
	 * and is sent if in sight (and looked around from in turn, so a big floor nobody's seen yet is done in one go).
	 * Blocks they already have are only walked over. How far: about how far apart lines land there (more at low angles).
	 */
	private static void spread(CaveView cv, CaveMap m, Rays r, long limit) {
		long sp0 = steps;
		try {
			spread0(cv, m, r, limit);
		} finally {
			spreadUnits += steps - sp0;
		}
	}

	private static void spread0(CaveView cv, CaveMap m, Rays r, long limit) {
		Pass sp = r.spread;
		double ex = r.ex, ey = r.ey, ez = r.ez, max2 = r.maxDist * r.maxDist;
		while (!sp.queue.isEmpty() && steps < limit) {
			long a = sp.queue.dequeueLong();
			int packed = r.spreadLeft.dequeueInt();
			int left = packed & 0xFF, full = packed >>> 8;
			if (left <= 0) continue;
			int ax = BlockPos.getX(a), ay = BlockPos.getY(a), az = BlockPos.getZ(a);
			steps += 18;
			// The 18 blocks sharing a side or an edge with it (a floor, a step up or down, round a corner).
			for (int ox = -1; ox <= 1; ox++) {
				for (int oy = -1; oy <= 1; oy++) {
					for (int oz = -1; oz <= 1; oz++) {
						int k = (ox & 1) + (oy & 1) + (oz & 1);
						if (k == 0 || k == 3) continue;
						int x = ax + ox, y = ay + oy, z = az + oz;
						if (y < m.minY || y > m.maxY || open(m, x, y, z)) continue;
						double qx = x + 0.5 - ex, qy = y + 0.5 - ey, qz = z + 0.5 - ez;
						if (qx * qx + qy * qy + qz * qz > max2 || !sp.visit(x, y, z) || !surface(m, x, y, z)) continue;
						long q = BlockPos.asLong(x, y, z);
						if (hidden(m, x, y, z) && !isShown(cv, x, y, z)) {
							if (!seesSolid(m, ex, ey, ez, x, y, z)) {
								Rays keep = r.aim ? cv.rays : r;
								if (keep.misses.add(q) && keep.misses.size() > MISS_MAX) keep.misses.removeFirstLong();
								// Past a shadow (behind a bump) the floor may be in sight again: a few blocks on.
								if (left > 2) {
									sp.queue.enqueue(q);
									r.spreadLeft.enqueue(full << 8 | (left - 2));
								}
								continue;
							}
							show(cv, x, y, z);
							spreadShown++;
							sp.queue.enqueue(q);
							r.spreadLeft.enqueue(full << 8 | full);
						} else if (left > 1) {
							sp.queue.enqueue(q);
							r.spreadLeft.enqueue(full << 8 | (left - 1));
						}
					}
				}
			}
		}
	}

	/** A solid block with something see-through next to it. */
	private static boolean surface(CaveMap m, int x, int y, int z) {
		return open(m, x + 1, y, z) || open(m, x - 1, y, z) || open(m, x, y + 1, z) || open(m, x, y - 1, z) || open(m, x, y, z + 1) || open(m, x, y, z - 1);
	}

	// ---------------------------------------------------------------- aimed at

	/**
	 * Could this player be aiming at this block? It has to have a side facing their eye (give or take the half block
	 * the server's idea of their eye can be behind) with air in front that they have for real. A real client can only
	 * aim at blocks like that, so this tells nothing about blocks further in.
	 */
	static boolean aimable(CaveView cv, CaveMap m, Vec3 eye, int x, int y, int z) {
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
			if ((open(m, nx, ny, nz) || lava(m, nx, ny, nz)) && !Caves.covered(cv, m.minSection, nx, ny, nz)) return true;
		}
		return false;
	}

	static boolean lava(CaveMap m, int x, int y, int z) {
		LevelChunk c = m.chunk(x >> 4, z >> 4);
		return c != null && c.getFluidState(x, y, z).is(net.minecraft.tags.FluidTags.LAVA);
	}

	/** They aimed at this block (it's in sight): it's sent, and so is what's in sight past it (see look()). */
	static void aimedAt(CaveView cv, CaveMap m, int x, int y, int z) {
		shownOf = null;
		show(cv, x, y, z);
		if (open(m, x, y, z)) cv.confirmed.add(BlockPos.asLong(x, y, z));
		flushShow(cv, m);
	}

	/**
	 * Sends the solid hidden blocks touching this one that they have as fill: what breaking it will show. Air isn't
	 * sent (the look does the cave once it's really open), so nothing past those blocks shows. Returns how many.
	 */
	static int around(CaveView cv, CaveMap m, int x, int y, int z) {
		shownOf = null;
		int n = 0;
		for (int d = 0; d < 6; d++) {
			int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
			if (ny < m.minY || ny > m.maxY || !hidden(m, nx, ny, nz) || open(m, nx, ny, nz)) continue;
			if (!Caves.covered(cv, m.minSection, nx, ny, nz)) continue;
			show(cv, nx, ny, nz);
			n++;
		}
		flushShow(cv, m);
		return n;
	}

	// ---------------------------------------------------------------- the margin

	/** Air in sight found this look (the far look goes on from it). */
	private static final it.unimi.dsi.fastutil.longs.LongArrayList NEW_SEEN = new it.unimi.dsi.fastutil.longs.LongArrayList();
	/** Air next to air in sight that isn't in sight itself (sent as the margin's first step). */
	private static final it.unimi.dsi.fastutil.longs.LongArrayList MARGIN_SEEDS = new it.unimi.dsi.fastutil.longs.LongArrayList();
	private static final LongArrayFIFOQueue MARGIN_QUEUE = new LongArrayFIFOQueue();
	private static final it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue MARGIN_STEP = new it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue();
	private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet MARGIN_SEEN = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

	/** Sends the hidden air up to `margin` blocks on from the margin's first step, and the blocks around it. */
	private static void margin(CaveView cv, CaveMap m) {
		if (MARGIN_SEEDS.isEmpty()) return;
		long c0 = cells;
		for (int i = 0; i < MARGIN_SEEDS.size(); i++) {
			long q = MARGIN_SEEDS.getLong(i);
			if (MARGIN_SEEN.add(q)) {
				MARGIN_QUEUE.enqueue(q);
				MARGIN_STEP.enqueue(1);
			}
		}
		MARGIN_SEEDS.clear();
		while (!MARGIN_QUEUE.isEmpty()) {
			long a = MARGIN_QUEUE.dequeueLong();
			int step = MARGIN_STEP.dequeueInt();
			int ax = BlockPos.getX(a), ay = BlockPos.getY(a), az = BlockPos.getZ(a);
			for (int d = 0; d < 6; d++) {
				int x = ax + DX[d], y = ay + DY[d], z = az + DZ[d];
				if (y < m.minY || y > m.maxY) continue;
				cells++;
				if (!hidden(m, x, y, z)) continue;
				if (!open(m, x, y, z)) {
					show(cv, x, y, z); // a wall of it
					continue;
				}
				if (step >= margin) continue;
				long q = BlockPos.asLong(x, y, z);
				if (!MARGIN_SEEN.add(q)) continue;
				show(cv, x, y, z);
				MARGIN_QUEUE.enqueue(q);
				MARGIN_STEP.enqueue(step + 1);
			}
		}
		boolean big = MARGIN_SEEN.size() > 4096;
		MARGIN_SEEN.clear();
		if (big) {
			MARGIN_SEEN.trim();
			MARGIN_QUEUE.trim();
			MARGIN_STEP.trim();
		}
		marginUnits += 4 * (cells - c0);
	}

	// ---------------------------------------------------------------- showing

	/** The last section asked about (most asks are next to the one before). */
	private static @org.jspecify.annotations.Nullable Long2ObjectOpenHashMap<long[]> shownOf;
	private static long shownKey;
	private static long @org.jspecify.annotations.Nullable [] shownBits;

	/** Someone else changed `shown` maps: don't trust the last section asked about. */
	static void forgetShown() {
		shownOf = null;
	}

	private static boolean isShown(CaveView cv, int x, int y, int z) {
		long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
		if (cv.shown != shownOf || key != shownKey) {
			shownOf = cv.shown;
			shownKey = key;
			shownBits = cv.shown.get(key);
		}
		return Bits.get(shownBits, Bits.index(x, y, z));
	}

	/** Blocks seen this tick, per section, sent at the end of it. */
	private static final Long2ObjectOpenHashMap<long[]> TO_SHOW = new Long2ObjectOpenHashMap<>();

	private static void show(CaveView cv, int x, int y, int z) {
		long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
		long[] sh = cv.shown.get(key);
		if (sh == null) {
			sh = new long[Bits.WORDS];
			cv.shown.put(key, sh);
			if (cv.shown == shownOf && key == shownKey) shownBits = sh;
		}
		int i = Bits.index(x, y, z);
		if (Bits.get(sh, i)) return;
		Bits.set(sh, i);
		cv.shownCount++;
		long[] t = TO_SHOW.get(key);
		if (t == null) {
			t = new long[Bits.WORDS];
			TO_SHOW.put(key, t);
		}
		Bits.set(t, i);
	}

	/** Is anything about to be sent within 20 blocks of the eye? (By section: a section that close counts.) */
	private static boolean closeBy(Vec3 eye) {
		for (long key : TO_SHOW.keySet()) {
			double dx = Math.max(0, Math.abs((SectionPos.x(key) << 4) + 8 - eye.x) - 8);
			double dy = Math.max(0, Math.abs((SectionPos.y(key) << 4) + 8 - eye.y) - 8);
			double dz = Math.max(0, Math.abs((SectionPos.z(key) << 4) + 8 - eye.z) - 8);
			if (dx * dx + dy * dy + dz * dz <= 20 * 20) return true;
		}
		return false;
	}

	public static long groupUnits, groupShown;
	private static final it.unimi.dsi.fastutil.longs.LongArrayList GROUP_SEEDS = new it.unimi.dsi.fastutil.longs.LongArrayList();
	private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet GROUP_SEEN = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	private static final LongArrayFIFOQueue GROUP_QUEUE = new LongArrayFIFOQueue();

	/**
	 * Caves load in patches (config caveRevealGroup, a grid of cubes that size): once part of a cave is seen, the rest
	 * of that same air inside the cube, with its walls, goes out with it, so it doesn't fill in block by block. Only air
	 * joined to what was seen: another cave in the cube behind rock stays hidden.
	 */
	private static void group(CaveView cv, CaveMap m, boolean late) {
		int g = AntiEsp.config.caveRevealGroup;
		if (g <= 1 || TO_SHOW.isEmpty()) return;
		long s0 = steps, limit = s0 + (late ? 20_000 : 200_000);
		GROUP_SEEDS.clear();
		for (Long2ObjectMap.Entry<long[]> e : TO_SHOW.long2ObjectEntrySet()) {
			long key = e.getLongKey();
			int x0 = SectionPos.x(key) << 4, y0 = SectionPos.y(key) << 4, z0 = SectionPos.z(key) << 4;
			long[] b = e.getValue();
			for (int w = 0; w < Bits.WORDS; w++) {
				long word = b[w];
				while (word != 0) {
					int i = w << 6 | Long.numberOfTrailingZeros(word);
					word &= word - 1;
					int x = x0 + (i & 15), y = y0 + (i >> 8), z = z0 + ((i >> 4) & 15);
					if (open(m, x, y, z)) {
						GROUP_SEEDS.add(BlockPos.asLong(x, y, z));
						continue;
					}
					// A wall or floor: the air in front of it.
					for (int d = 0; d < 6; d++) {
						int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
						if (ny >= m.minY && ny <= m.maxY && open(m, nx, ny, nz) && hidden(m, nx, ny, nz) && !isShown(cv, nx, ny, nz)) GROUP_SEEDS.add(BlockPos.asLong(nx, ny, nz));
					}
				}
			}
		}
		GROUP_SEEN.clear();
		for (int k = 0; k < GROUP_SEEDS.size() && steps < limit; k++) {
			long seed = GROUP_SEEDS.getLong(k);
			if (!GROUP_SEEN.add(seed)) continue;
			int sx = BlockPos.getX(seed), sy = BlockPos.getY(seed), sz = BlockPos.getZ(seed);
			int cx = Math.floorDiv(sx, g), cy = Math.floorDiv(sy, g), cz = Math.floorDiv(sz, g);
			GROUP_QUEUE.clear();
			GROUP_QUEUE.enqueue(seed);
			while (!GROUP_QUEUE.isEmpty() && steps < limit) {
				long a = GROUP_QUEUE.dequeueLong();
				int x = BlockPos.getX(a), y = BlockPos.getY(a), z = BlockPos.getZ(a);
				steps += 6;
				if (hidden(m, x, y, z) && !isShown(cv, x, y, z)) {
					show(cv, x, y, z);
					groupShown++;
				}
				for (int d = 0; d < 6; d++) {
					int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
					if (ny < m.minY || ny > m.maxY) continue;
					if (!open(m, nx, ny, nz)) {
						if (hidden(m, nx, ny, nz) && !isShown(cv, nx, ny, nz)) {
							show(cv, nx, ny, nz);
							groupShown++;
						}
						continue;
					}
					if (Math.floorDiv(nx, g) != cx || Math.floorDiv(ny, g) != cy || Math.floorDiv(nz, g) != cz) continue;
					long q = BlockPos.asLong(nx, ny, nz);
					if (GROUP_SEEN.add(q)) GROUP_QUEUE.enqueue(q);
				}
			}
		}
		groupUnits += steps - s0;
	}

	private static void flushShow(CaveView cv, CaveMap m) {
		if (TO_SHOW.isEmpty()) return;
		for (Long2ObjectMap.Entry<long[]> e : TO_SHOW.long2ObjectEntrySet()) {
			long key = e.getLongKey();
			Caves.reveal(cv, ChunkPos.asLong(SectionPos.x(key), SectionPos.z(key)), SectionPos.y(key) - m.minSection, e.getValue());
		}
		TO_SHOW.clear();
	}
}
