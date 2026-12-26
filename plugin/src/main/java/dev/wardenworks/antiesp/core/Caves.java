package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateLight;
import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.world.BlockTable;
import dev.wardenworks.antiesp.world.ChunkBlocks;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

/**
 * Anti-freecam and anti-x-ray for caves, tunnels and bases (the mod's Caves, on top of the world model).
 *
 * CaveMap works out, per world, which blocks are hidden. Each player gets hidden blocks as solid fill (stone, deepslate
 * below y=0), except the ones they can actually see. Once a block was sent for real it stays real for that player until
 * the chunk is sent again. Light is hidden too (covered blocks get light 0).
 *
 * What they can see is worked out on threads of its own (see Looks): the tick asks for a look when a player moved or
 * something opened up, and sends what it found when it's done. Everything in here runs under AntiEsp.LOCK.
 */
public final class Caves {
	public static long classified, classifyNanos, revealedBlocks, aimedAtBlocks;

	private Caves() {
	}

	static boolean on(CaveMap m) {
		return AntiEsp.config.hideCaves && AntiEsp.listed(AntiEsp.config.caveWorlds, m);
	}

	/** What hidden blocks are sent as. */
	static int fill(CaveMap m, int y) {
		if (m.environment == -1) return BlockTable.NETHERRACK;
		if (m.environment == 1) return BlockTable.END_STONE;
		return y < 0 ? BlockTable.DEEPSLATE : BlockTable.STONE;
	}

	private static Vec eye(Player p) {
		Location e = p.getEyeLocation();
		return new Vec(e.getX(), e.getY(), e.getZ());
	}

	private static double dist2(Vec a, double x, double y, double z) {
		double dx = a.x - x, dy = a.y - y, dz = a.z - z;
		return dx * dx + dy * dy + dz * dz;
	}

	private static @Nullable CaveMap mapFor(Viewer v, Player p) {
		CaveMap m = AntiEsp.MAPS.get(p.getWorld().getUID());
		return m != null && on(m) && m.world.equals(v.world) ? m : null;
	}

	// ---------------------------------------------------------------- hooks

	/**
	 * A player started breaking a block, or clicked on one. If they have fill there, they get the real block now:
	 * otherwise they'd mine stone that isn't there. What's behind it is digStarted's job.
	 */
	public static void aimedAt(Player p, int x, int y, int z) {
		synchronized (AntiEsp.LOCK) {
			if (!AntiEsp.active()) return;
			Viewer v = AntiEsp.existing(p.getUniqueId());
			if (v == null) return;
			CaveMap m = mapFor(v, p);
			if (m == null) return;
			CaveView cv = v.caves;
			if (!cv.started || !covered(cv, m.minSection, x, y, z) || v.exemptNow) return;
			Vec eye = eye(p);
			World w = p.getWorld();
			if (dist2(eye, x + 0.5, y + 0.5, z + 0.5) > 8 * 8
					|| !CaveSight.aimable(cv, m, eye, x, y, z, (lx, ly, lz) -> lava(w, lx, ly, lz))) return;
			aimedAtBlocks++;
			show(cv, m, x, y, z);
			if (m.open(x, y, z)) {
				cv.confirmed.add(Keys.pos(x, y, z));
				lookClose(p, cv, m, eye);
			}
			flush(v, p, m, SEND);
			AntiEsp.ship(v, p);
		}
	}

	/** A player broke a block: it's theirs, in their sight whatever the lines say. Looked at in their next tick. */
	public static void broke(Player p, int x, int y, int z) {
		synchronized (AntiEsp.LOCK) {
			if (!AntiEsp.active()) return;
			Viewer v = AntiEsp.existing(p.getUniqueId());
			if (v == null) return;
			CaveMap m = mapFor(v, p);
			if (m == null) return;
			CaveView cv = v.caves;
			long key = Keys.pos(x, y, z), now = AntiEsp.now();
			if (cv.digPos == key) cv.digPos = NONE;
			if (cv.aheadPos == key) { // what was sent ahead got used: the try comes back
				cv.aheadPos = NONE;
				cv.aheadTries = Math.min(AHEAD_TRIES, cv.aheadTries + 1);
			}
			if (!cv.started || cv.covered.isEmpty() || v.exemptNow) return;
			cv.broke.put(key, now);
			if ((cv.instantTick == now || p.getGameMode() == GameMode.CREATIVE) && cv.instantBroke.size() < 4) cv.instantBroke.put(key, now);
			if (covered(cv, m.minSection, x, y, z)) show(cv, m, x, y, z);
		}
	}

	// ---------------------------------------------------------------- one block ahead

	/**
	 * A client breaks a block on its own screen before the server hears about it, so what's behind used to show as stone
	 * for a moment and then change. So what the break will show (the solid blocks touching it) is sent just before:
	 * - a dig that takes a while: once it's about their ping away from done. A dig stopped after that uses up one of
	 *   AHEAD_TRIES tries (one comes back every AHEAD_REFILL ticks), so starting and stopping digs everywhere shows nothing.
	 * - a block that breaks at once (creative, or a tool that fast): the next one breaks the moment it's aimed at, so
	 *   right after each break, the blocks it opened up that are in reach in front of them get what's behind sent.
	 * Air behind isn't sent ahead (the cave is looked at once the block breaks, as before).
	 */
	public static final int AHEAD_TRIES = 8, AHEAD_REFILL = 40;
	static final long NONE = Long.MIN_VALUE;
	/** Blocks sent ahead of a break (stats). */
	public static long aheadBlocks;

	/** A player started digging a block. instant: it breaks right away. */
	public static void digStarted(Player p, int x, int y, int z, boolean instant) {
		synchronized (AntiEsp.LOCK) {
			if (!AntiEsp.active()) return;
			Viewer v = AntiEsp.existing(p.getUniqueId());
			if (v == null) return;
			CaveMap m = mapFor(v, p);
			if (m == null) return;
			CaveView cv = v.caves;
			cv.digPos = NONE;
			if (!cv.started || cv.covered.isEmpty() || v.exemptNow) return;
			long now = AntiEsp.now();
			if (instant || p.getGameMode() == GameMode.CREATIVE) {
				cv.instantTick = now; // breaks right now: broke() queues the look ahead
				return;
			}
			cv.digPos = Keys.pos(x, y, z);
			cv.digTick = now;
			if (!digAhead(v, p, m, now)) return; // a quick dig: right away
			flush(v, p, m, SEND);
			AntiEsp.ship(v, p);
		}
	}

	/** They stopped digging before it broke. */
	public static void digStopped(Player p, int x, int y, int z) {
		synchronized (AntiEsp.LOCK) {
			Viewer v = AntiEsp.existing(p.getUniqueId());
			if (v != null && v.caves.digPos == Keys.pos(x, y, z)) v.caves.digPos = NONE;
		}
	}

	/** The dig is about their ping from done: what's behind is queued. True when something was. */
	private static boolean digAhead(Viewer v, Player p, CaveMap m, long now) {
		CaveView cv = v.caves;
		if (cv.aheadPos != NONE && now - cv.aheadTick > 40) cv.aheadPos = NONE; // never broke: the try stays used
		if (cv.digPos == NONE) return false;
		int x = Keys.x(cv.digPos), y = Keys.y(cv.digPos), z = Keys.z(cv.digPos);
		World w = p.getWorld();
		org.bukkit.block.Block b = w.getBlockAt(x, y, z);
		float per = b.getType().isAir() ? 0 : b.getBreakSpeed(p);
		long done = now - cv.digTick;
		Vec eye = eye(p);
		if (per <= 0 || done > 1200 || dist2(eye, x + 0.5, y + 0.5, z + 0.5) > 7 * 7) {
			cv.digPos = NONE;
			return false;
		}
		// Ticks until their client breaks it: it adds `per` every tick, from the tick it started.
		long left = (long) Math.ceil(1.0 / per) - 1 - done;
		int lead = 2 + Math.min(8, (p.getPing() + 49) / 50);
		if (left > lead) return false;
		cv.digPos = NONE;
		cv.aheadTries = Math.min(AHEAD_TRIES, cv.aheadTries + (now - cv.aheadRefill) / (double) AHEAD_REFILL);
		cv.aheadRefill = now;
		if (cv.aheadTries < 1 || !CaveSight.aimable(cv, m, eye, x, y, z, (lx, ly, lz) -> lava(w, lx, ly, lz))) return false;
		int n = around(cv, m, x, y, z);
		if (n == 0) return false;
		cv.aheadTries--;
		cv.aheadPos = Keys.pos(x, y, z);
		cv.aheadTick = now;
		aheadBlocks += n;
		return true;
	}

	/**
	 * Blocks they broke at once: the blocks each opened up that they could break next (in reach, in front of them) get
	 * what's behind them sent. Waits (two ticks at most) for the break's block update, so the map has it open.
	 */
	private static void aheadOfInstant(Player p, CaveView cv, CaveMap m, Vec eye) {
		long now = AntiEsp.now();
		World w = p.getWorld();
		Vector look = p.getEyeLocation().getDirection();
		var it = cv.instantBroke.long2LongEntrySet().iterator();
		while (it.hasNext()) {
			var en = it.next();
			long pos = en.getLongKey();
			int bx = Keys.x(pos), by = Keys.y(pos), bz = Keys.z(pos);
			if (!m.open(bx, by, bz)) {
				if (now - en.getLongValue() > 2) it.remove();
				continue;
			}
			it.remove();
			for (int d = 0; d < 6; d++) {
				int x = bx + (d == 0 ? 1 : d == 1 ? -1 : 0), y = by + (d == 2 ? 1 : d == 3 ? -1 : 0), z = bz + (d == 4 ? 1 : d == 5 ? -1 : 0);
				if (m.open(x, y, z)) continue;
				double dx = x + 0.5 - eye.x, dy = y + 0.5 - eye.y, dz = z + 0.5 - eye.z;
				double len2 = dx * dx + dy * dy + dz * dz;
				if (len2 > 6 * 6) continue; // out of reach
				if (dx * look.getX() + dy * look.getY() + dz * look.getZ() < 0.5 * Math.sqrt(len2)) continue; // not in front of them
				if (!CaveSight.aimable(cv, m, eye, x, y, z, (lx, ly, lz) -> lava(w, lx, ly, lz))) continue;
				aheadBlocks += around(cv, m, x, y, z);
			}
		}
	}

	/**
	 * Sends the solid hidden blocks touching this one that they have as fill: what breaking it will show. Air isn't
	 * sent (the look does the cave once it's really open), so nothing past those blocks shows. Returns how many.
	 */
	private static int around(CaveView cv, CaveMap m, int x, int y, int z) {
		int n = 0;
		for (int d = 0; d < 6; d++) {
			int nx = x + (d == 0 ? 1 : d == 1 ? -1 : 0), ny = y + (d == 2 ? 1 : d == 3 ? -1 : 0), nz = z + (d == 4 ? 1 : d == 5 ? -1 : 0);
			if (m.open(nx, ny, nz) || !covered(cv, m.minSection, nx, ny, nz)) continue;
			show(cv, m, nx, ny, nz);
			n++;
		}
		return n;
	}

	// ---------------------------------------------------------------- chunk sending

	/**
	 * Which blocks of this chunk the player gets as fill (and remembers it). Null when none.
	 * Blocks the player already has for real (from an earlier send of this chunk) stay real.
	 */
	static long[] @Nullable [] cover(Viewer v, CaveMap m, long key, boolean exempt) {
		CaveView cv = v.caves;
		long[][] old = cv.covered.remove(key);
		cv.kept.remove(key);
		cv.pending.remove(key);
		cv.pendingCount.remove(key);
		if (exempt || !on(m)) return null;
		if (!m.world.equals(cv.world)) {
			cv.reset();
			cv.world = m.world;
		}
		CaveMap.ChunkCaves cc = m.get(key);
		int cx = Keys.cx(key), cz = Keys.cz(key);
		long[][] out = new long[m.sectionCount][];
		boolean any = false;
		for (int s = 0; s < m.sectionCount; s++) {
			long[] h = cc.hideable[s];
			if (h == null) continue;
			long[] cap = old == null ? Bits.FULL : old[s];
			if (cap == null) continue;
			long[] sh = cv.shown.get(Keys.section(cx, m.minSection + s, cz));
			long[] c;
			// Covered arrays are never changed in place, so most can be the map's own (or last send's) array: no copy.
			if (sh == null && cap == Bits.FULL) {
				c = h;
			} else if (sh == null && h == Bits.FULL) {
				c = cap;
			} else {
				c = new long[Bits.WORDS];
				for (int w = 0; w < Bits.WORDS; w++) c[w] = h[w] & cap[w] & (sh == null ? -1L : ~sh[w]);
				c = Bits.compact(c);
			}
			if (c != null) {
				out[s] = c;
				any = true;
			}
		}
		cv.covered.put(key, out); // kept even when empty: marks "sent", so a re-send never covers what's already real
		// The last look stopped at this chunk for want of it, or there's a way into a cave here it didn't know of.
		if (cv.blind.remove(key) || cc.entrances.length > 0) cv.lookAgain = true;
		return any ? out : null;
	}

	// ---------------------------------------------------------------- what a player has

	static boolean covered(CaveView cv, int minSection, int x, int y, int z) {
		if (cv.covered.isEmpty()) return false;
		long[][] c = cv.covered.get(Keys.chunk(x >> 4, z >> 4));
		if (c == null) return false;
		int s = (y >> 4) - minSection;
		return s >= 0 && s < c.length && Bits.get(c[s], Bits.index(x, y, z));
	}

	/** Adds the chunks this player has fill in. */
	static void coveredChunks(CaveView cv, LongOpenHashSet into) {
		for (Long2ObjectMap.Entry<long[][]> e : cv.covered.long2ObjectEntrySet()) {
			for (long[] b : e.getValue()) {
				if (b == null) continue;
				into.add(e.getLongKey());
				break;
			}
		}
	}

	/** Queues the covered ones of these blocks to be sent for real. */
	static void reveal(CaveView cv, long chunkKey, int s, long[] bits) {
		long[][] c = cv.covered.get(chunkKey);
		if (c == null || s < 0 || s >= c.length) return;
		long[] cur = c[s];
		if (cur == null) return;
		long[] hit = null;
		int n = 0;
		for (int w = 0; w < Bits.WORDS; w++) {
			long x = cur[w] & bits[w];
			if (x == 0) continue;
			if (hit == null) hit = new long[Bits.WORDS];
			hit[w] = x;
			n += Long.bitCount(x);
		}
		if (hit == null) return;
		long[] next = cur.clone(); // may be shared with the map or another send: never changed in place
		for (int w = 0; w < Bits.WORDS; w++) next[w] &= ~hit[w];
		c[s] = Bits.compact(next);
		addPending(cv, chunkKey, c.length, s, hit, n);
		revealedBlocks += n;
	}

	private static void addPending(CaveView cv, long chunkKey, int sections, int s, long[] hit, int n) {
		long[][] p = cv.pending.get(chunkKey);
		if (p == null) {
			p = new long[sections][];
			cv.pending.put(chunkKey, p);
		}
		if (p[s] == null) {
			p[s] = hit;
		} else {
			for (int w = 0; w < Bits.WORDS; w++) p[s][w] |= hit[w];
		}
		cv.pendingCount.addTo(chunkKey, n);
	}

	// ---------------------------------------------------------------- every tick

	/** Players in this map's world who have hidden caves. */
	private static List<Viewer> viewersIn(CaveMap m) {
		List<Viewer> here = new ArrayList<>();
		for (Viewer v : AntiEsp.VIEWERS.values()) {
			if (v.player != null && m.world.equals(v.world) && !v.caves.covered.isEmpty()) here.add(v);
		}
		return here;
	}

	/** World-wide work: re-check chunks where blocks changed, and handle blocks that turned see-through. */
	static void tick() {
		for (CaveMap m : AntiEsp.MAPS.values()) {
			m.laterTick();
			if (m.dirty.isEmpty() && m.flips.isEmpty()) continue;
			if (!on(m)) {
				m.dirty.clear();
				m.flips.clear();
				m.flipOpen.clear();
				continue;
			}
			List<Viewer> here = viewersIn(m);
			int budget = m.bySpace ? 12 : 48;
			while (!m.dirty.isEmpty() && budget-- > 0) {
				long key = m.dirty.firstLong();
				boolean used = false;
				for (Viewer v : here) {
					if (v.caves.covered.containsKey(key)) {
						used = true;
						break;
					}
				}
				if (!used || !m.known(key)) {
					m.drop(key); // nobody needs it now; worked out again when needed
					continue;
				}
				m.get(key); // re-checks and sends what became visible (see changed())
			}
			handleFlips(m, here);
		}
		for (CaveMap m : AntiEsp.MAPS.values()) m.nextTick();
	}

	/** Blocks that turned see-through since last time: each player who can see one looks again from there. */
	private static void handleFlips(CaveMap m, List<Viewer> here) {
		if (m.flips.isEmpty()) return;
		if (m.flips.size() > 4000) {
			for (Viewer v : here) v.caves.lookAgain = true;
		} else if (!here.isEmpty()) {
			for (int i = 0; i < m.flips.size(); i++) {
				if (!m.flipOpen.getBoolean(i)) continue;
				long pos = m.flips.getLong(i);
				int x = Keys.x(pos), y = Keys.y(pos), z = Keys.z(pos);
				for (Viewer v : here) opened(v, m, x, y, z);
			}
		}
		m.flips.clear();
		m.flipOpen.clear();
	}

	/** A block turned see-through. If this player can see it: what's right behind it is sent, and what's further on looked at. */
	private static void opened(Viewer v, CaveMap m, int x, int y, int z) {
		CaveView cv = v.caves;
		if (!nearCovered(cv, x, z)) return;
		long pos = Keys.pos(x, y, z);
		boolean own = !cv.broke.isEmpty() && cv.broke.containsKey(pos); // they broke it themselves
		if (!own) {
			if (covered(cv, m.minSection, x, y, z)) return; // they don't know about this block at all
			if (keepCovered(v, cv, m, x, y, z)) return; // it opened where they can't see: it stays as it was for them
		}
		double dx = x + 0.5 - v.eyeX, dy = y + 0.5 - v.eyeY, dz = z + 0.5 - v.eyeZ, r = Look.MARGIN_RANGE;
		boolean close = AntiEsp.config.caveSightMargin > 0 && dx * dx + dy * dy + dz * dz <= r * r;
		int ways = 0;
		boolean cave = false;
		for (int d = 0; d < 6; d++) {
			int nx = x + (d == 0 ? 1 : d == 1 ? -1 : 0), ny = y + (d == 2 ? 1 : d == 3 ? -1 : 0), nz = z + (d == 4 ? 1 : d == 5 ? -1 : 0);
			boolean cover = covered(cv, m.minSection, nx, ny, nz);
			if (m.open(nx, ny, nz)) {
				ways++;
				cave |= cover;
			} else if (cover && (close || CaveSight.seesSolid(m, v.eyeX, v.eyeY, v.eyeZ, nx, ny, nz))) {
				show(cv, m, nx, ny, nz);
			}
		}
		if (own) cv.confirmed.add(pos);
		if (own && cave) cv.lookNow = true;
		else if (cave || ways > 1) cv.lookAgain = true; // one way in is the one it's seen from
	}

	/**
	 * A block this player had for real just turned into hidden air. If they can't see it, they keep the old block (it's
	 * covered for them from now on). True when they shouldn't get the change.
	 */
	private static boolean keepCovered(Viewer v, CaveView cv, CaveMap m, int x, int y, int z) {
		if (!cv.broke.isEmpty() && cv.broke.containsKey(Keys.pos(x, y, z))) return false;
		long key = Keys.chunk(x >> 4, z >> 4);
		long[][] c = cv.covered.get(key);
		if (c == null) return true;
		if (!m.known(key)) return false;
		int si = (y >> 4) - m.minSection;
		if (si < 0 || si >= c.length) return false;
		int i = Bits.index(x, y, z);
		if (!Bits.get(m.get(key).hideable[si], i)) return false; // open to everyone now
		if (CaveSight.sees(m, new Vec(v.eyeX, v.eyeY, v.eyeZ), x, y, z)) return false; // in sight
		long[] sec = c[si];
		if (Bits.get(sec, i)) return true;
		sec = sec == null ? new long[Bits.WORDS] : sec.clone();
		Bits.set(sec, i);
		c[si] = Bits.compact(sec);
		cv.kept.add(key);
		v.removeBlock(Keys.pos(x, y, z)); // a hidden barrel that's gone: it's covered now instead
		long[] sh = cv.shown.get(Keys.section(x >> 4, y >> 4, z >> 4));
		if (sh != null && Bits.get(sh, i)) {
			Bits.clear(sh, i);
			cv.shownCount--;
			cv.taken++;
		}
		return true;
	}

	/** Should this block change be kept from the player? (They have fill there, or it opened into air they can't see.) */
	static boolean withhold(Viewer v, Player p, CaveMap m, boolean ex, int x, int y, int z) {
		CaveView cv = v.caves;
		if (cv.covered.isEmpty()) return false;
		if (covered(cv, m.minSection, x, y, z)) return true;
		if (!m.justOpened(Keys.pos(x, y, z)) || ex) return false;
		// Not hidden from them yet (just out of spectator): they have it for real, so they get the change.
		if (!cv.covered.containsKey(Keys.chunk(x >> 4, z >> 4))) return false;
		return keepCovered(v, cv, m, x, y, z);
	}

	private static boolean nearCovered(CaveView cv, int x, int z) {
		int cx = x >> 4, cz = z >> 4;
		return cv.covered.containsKey(Keys.chunk(cx, cz)) || cv.covered.containsKey(Keys.chunk(cx + 1, cz))
				|| cv.covered.containsKey(Keys.chunk(cx - 1, cz)) || cv.covered.containsKey(Keys.chunk(cx, cz + 1))
				|| cv.covered.containsKey(Keys.chunk(cx, cz - 1));
	}

	/** Called by CaveMap when a chunk's answer was worked out again: blocks that became always-real are sent. */
	static void changed(CaveMap m, long key, CaveMap.ChunkCaves old, CaveMap.ChunkCaves now) {
		long[][] newly = new long[m.sectionCount][];
		boolean any = false;
		for (int i = 0; i < m.sectionCount; i++) {
			long[] o = old.hideable[i];
			if (o == null) continue;
			long[] n = now.hideable[i];
			long[] d = null;
			for (int w = 0; w < Bits.WORDS; w++) {
				long x = o[w] & (n == null ? -1L : ~n[w]);
				if (x == 0) continue;
				if (d == null) d = new long[Bits.WORDS];
				d[w] = x;
			}
			if (d != null) {
				newly[i] = d;
				any = true;
			}
		}
		boolean ways = false;
		if (!Arrays.equals(old.entrances, now.entrances)) {
			LongOpenHashSet had = new LongOpenHashSet(old.entrances);
			for (long e : now.entrances) if (!had.contains(e)) ways = true;
		}
		if (!any && !ways) return;
		for (Viewer v : AntiEsp.VIEWERS.values()) {
			if (!m.world.equals(v.world)) continue;
			CaveView cv = v.caves;
			if (!cv.covered.containsKey(key)) continue;
			if (any) for (int i = 0; i < newly.length; i++) if (newly[i] != null) reveal(cv, key, i, newly[i]);
			if (ways) cv.lookAgain = true; // a new way into the caves
		}
	}

	// ---------------------------------------------------------------- looking

	/**
	 * A look is asked for when the eye moved this far (in blocks). It depends on what the last one came up with: something
	 * they didn't have yet (there's probably more), only what they had already, or nothing hidden at all.
	 */
	private static final double MOVE_NEW = 0.4, MOVE_SAME = 1, MOVE_NONE = 2;
	/** Fewer new blocks than this don't count as something new. */
	private static final int NEW = 24;
	/** Someone who stands still this many ticks gets one finer look, and another when they end up this far from there. */
	private static final int STILL = 3;
	private static final double MOVE_FINE = 0.02;
	/** Ticks of time for looks that can be saved up, for when a lot has to be looked at at once. */
	private static final int SAVED = 20;
	/** How far the quick look goes right after digging into a cave. */
	private static final double CLOSE = 24;
	/** `shown` starts over when they're this far from where it began. */
	private static final double REGION = 64;

	/** Asks for a look if it's time for one. `players`: how many share the look threads. */
	static void ask(Viewer v, Player p, CaveMap m, int players) {
		CaveView cv = v.caves;
		if (v.exemptNow || !on(m)) return;
		if (!m.world.equals(cv.world)) {
			cv.reset();
			cv.world = m.world;
		}
		Vec e = eye(p);
		boolean jumped = cv.started && dist2(e, cv.eyeX, cv.eyeY, cv.eyeZ) > 8 * 8;
		if (!cv.started || dist2(e, cv.originX, cv.originY, cv.originZ) > REGION * REGION) {
			cv.started = true;
			cv.originX = e.x;
			cv.originY = e.y;
			cv.originZ = e.z;
			cv.shown = new ConcurrentHashMap<>();
			cv.shownCount = 0;
			cv.lookAgain = true; // so what's in sight is in there again
		}
		cv.still = dist2(e, cv.eyeX, cv.eyeY, cv.eyeZ) < 1e-6 ? cv.still + 1 : 0;
		cv.eyeX = e.x;
		cv.eyeY = e.y;
		cv.eyeZ = e.z;
		long allowed = Looks.allowance(players);
		cv.credit = Math.min(cv.credit + allowed, SAVED * allowed);

		boolean first = !cv.looked || jumped, strict = AntiEsp.config.caveRevealGroup <= 1, fine = strict || cv.still >= STILL;
		// Not every tick, unless the last one found something new.
		if (!first && AntiEsp.now() - cv.lookTick < (cv.found >= NEW ? 1 : cv.lookAgain ? 2 : 4)) return;
		double moved = dist2(e, cv.lookX, cv.lookY, cv.lookZ), step = strict || cv.found >= NEW ? MOVE_NEW : cv.cave ? MOVE_SAME : MOVE_NONE;
		if (!first && !cv.lookAgain && moved <= step * step && !(cv.still >= STILL && (!cv.lookFine || moved > MOVE_FINE * MOVE_FINE))) return;
		if (cv.look != null) {
			if (!jumped) return; // one at a time
			cv.look.drop();
			cv.look = null;
		}
		if (!first && cv.credit <= 0) return;
		cv.looked = true;
		cv.lookX = e.x;
		cv.lookY = e.y;
		cv.lookZ = e.z;
		cv.lookTick = AntiEsp.now();
		cv.lookFine = fine;
		cv.lookAgain = false;
		cv.look = look(p, cv, m, e, Math.max(64, Math.min(512, AntiEsp.viewDistance(p) * 16)), fine);
		cv.confirmed.clear();
		Looks.ask(cv.look, first);
	}

	private static Look look(Player p, CaveView cv, CaveMap m, Vec eye, double range, boolean fine) {
		// The blocks they're in count as in sight.
		BoundingBox b = p.getBoundingBox();
		LongArrayList own = new LongArrayList(cv.confirmed);
		own.add(Keys.pos(Keys.floor(eye.x), Keys.floor(eye.y), Keys.floor(eye.z)));
		for (int x = Keys.floor(b.getMinX()); x <= Keys.floor(b.getMaxX() - 1e-6); x++) {
			for (int y = Keys.floor(b.getMinY()); y <= Keys.floor(Math.max(b.getMaxY(), eye.y) - 1e-6); y++) {
				for (int z = Keys.floor(b.getMinZ()); z <= Keys.floor(b.getMaxZ() - 1e-6); z++) own.add(Keys.pos(x, y, z));
			}
		}
		Config c = AntiEsp.config;
		return new Look(m, eye.x, eye.y, eye.z, range, fine, c.caveSightMargin, c.caveRevealGroup, own.toLongArray(), cv.shown, cv.taken);
	}

	/** They just got into a cave: a quick look around, right now. The full one follows. */
	private static void lookClose(Player p, CaveView cv, CaveMap m, Vec eye) {
		Look l = look(p, cv, m, eye, CLOSE, false);
		Looks.now(l);
		if (!l.failed()) merge(cv, m, l);
		cv.lookNow = false;
		cv.lookAgain = true;
	}

	/** Takes in the look they were waiting for, if it's done. True when it found something new. */
	static boolean collect(Viewer v) {
		CaveView cv = v.caves;
		Look l = cv.look;
		if (l == null || !l.over()) return false;
		cv.look = null;
		if (v.exemptNow || !l.map.world.equals(cv.world)) return false;
		if (l.failed()) {
			cv.credit -= 5_000_000;
			cv.lookAgain = true;
			return false;
		}
		Looks.took(l);
		cv.credit -= l.nanos;
		cv.cave = l.cave;
		cv.found = l.found;
		cv.blind = l.blind;
		if (l.taken != cv.taken) cv.lookAgain = true;
		int more = 16;
		for (long key : l.blind) {
			if (cv.covered.containsKey(key)) { // sent since
				cv.lookAgain = true;
			} else if (more > 0 && v.sentChunks.contains(key) && l.map.get(key) != null) {
				more--; // about to be hidden again (they just left spectator): worked out before that, so it's looked at first
				cv.lookAgain = true;
			}
		}
		merge(cv, l.map, l);
		return l.count > 0;
	}

	private static void merge(CaveView cv, CaveMap m, Look l) {
		for (int i = 0; i < l.count; i++) take(cv, m, l.keys[i], l.bits[i]);
	}

	/** These blocks of a section are theirs from now on: the ones they had as fill are queued. `bits` isn't the caller's any more. */
	private static void take(CaveView cv, CaveMap m, long key, long[] bits) {
		long[] sh = cv.shown.get(key);
		if (sh == null) {
			cv.shown.put(key, bits);
			cv.shownCount += Bits.count(bits);
		} else {
			// (A look thread may be reading it. If it misses one of these, it only finds it once more.)
			for (int w = 0; w < Bits.WORDS; w++) {
				long x = bits[w] & ~sh[w];
				if (x == 0) continue;
				sh[w] |= x;
				cv.shownCount += Long.bitCount(x);
			}
		}
		reveal(cv, Keys.chunk(Keys.sx(key), Keys.sz(key)), Keys.sy(key) - m.minSection, bits);
	}

	private static void show(CaveView cv, CaveMap m, int x, int y, int z) {
		long[] bits = new long[Bits.WORDS];
		Bits.set(bits, Bits.index(x, y, z));
		take(cv, m, Keys.sectionOf(x, y, z), bits);
	}

	/** Per player, every tick: what they need right now, whatever they see. Then sends what's queued. */
	static void tickViewer(Viewer v, Player p, CaveMap m, boolean exempt, boolean outOfTime) {
		CaveView cv = v.caves;
		if (exempt || !on(m)) {
			if (!cv.covered.isEmpty()) uncoverAll(v, p, outOfTime ? 4 : 16);
			if (cv.started) cv.resetRegion();
			flush(v, p, m, SEND);
			return;
		}
		if (!cv.started) return; // not in this world yet
		Vec e = eye(p);
		if (cv.lookNow) lookClose(p, cv, m, e);
		near(cv, m, e, inLava(p));
		fallAhead(p, cv, m);
		if (!cv.instantBroke.isEmpty()) aheadOfInstant(p, cv, m, e);
		if (cv.digPos != NONE || cv.aheadPos != NONE) digAhead(v, p, m, AntiEsp.now());
		if (!cv.broke.isEmpty()) {
			long now = AntiEsp.now();
			cv.broke.values().removeIf(t -> now - t > 3);
		}
		flush(v, p, m, outOfTime ? SEND_LATE : SEND);
	}

	/**
	 * In lava you can't see past it, but you can still mine all around you. So while they're in it, the blocks this
	 * close are real (otherwise the lava around them would be stone on their screen, and ores they mine wouldn't break).
	 */
	static final int LAVA_REVEAL = 6;

	static boolean inLava(Player p) {
		BoundingBox b = p.getBoundingBox();
		World w = p.getWorld();
		for (int x = Keys.floor(b.getMinX()); x <= Keys.floor(b.getMaxX() - 1e-6); x++) {
			for (int y = Keys.floor(b.getMinY()); y <= Keys.floor(b.getMaxY() - 1e-6); y++) {
				for (int z = Keys.floor(b.getMinZ()); z <= Keys.floor(b.getMaxZ() - 1e-6); z++) {
					if (w.getBlockAt(x, y, z).getType() == Material.LAVA) return true;
				}
			}
		}
		return false;
	}

	/** How far ahead a fall is worked out (ticks), and how far to the side of where they come down lava is sent. */
	private static final int FALL_TICKS = 40, FALL_WIDE = 3;

	/**
	 * Under its top layer lava is fill until they're in it. Someone falling fast is through that layer before the rest
	 * gets to them, and lands on blocks that aren't there. So the lava they're about to fall into is sent ahead, as deep
	 * as they sink before it slows them down. Only the lava: what's in it or next to it stays hidden.
	 */
	private static void fallAhead(Player p, CaveView cv, CaveMap m) {
		Location at = p.getLocation();
		double x = at.getX(), y = at.getY(), z = at.getZ();
		World w = p.getWorld();
		long now = AntiEsp.now(), dt = now - cv.fallTick;
		double vx = (x - cv.fallX) / dt, vy = (y - cv.fallY) / dt, vz = (z - cv.fallZ) / dt;
		cv.fallTick = now;
		cv.fallX = x;
		cv.fallY = y;
		cv.fallZ = z;
		// Not falling, or teleported.
		if (dt < 1 || dt > 3 || vy > -0.07 || vy < -10 || Math.abs(vx) > 10 || Math.abs(vz) > 10) return;
		boolean glides = p.isGliding();
		double x0 = x, z0 = z;
		for (int t = 0; t < FALL_TICKS; t++) {
			int steps = Math.max(1, (int) Math.ceil(Math.max(-vy, Math.max(Math.abs(vx), Math.abs(vz)))));
			double dx = vx / steps, dy = vy / steps, dz = vz / steps;
			for (int i = 0; i < steps; i++) {
				int nx = Keys.floor(x + dx), ny = Keys.floor(y), nz = Keys.floor(z + dz);
				if (!m.open(nx, ny, nz)) {
					if (lava(w, nx, ny, nz)) {
						sinkAhead(w, cv, m, nx, ny, nz, vx, vy, vz);
						return;
					}
					dx = dz = vx = vz = 0; // against a wall: down along it
				}
				x += dx;
				y += dy;
				z += dz;
				nx = Keys.floor(x);
				ny = Keys.floor(y);
				nz = Keys.floor(z);
				if (ny < m.minY || Math.abs(x - x0) > 48 || Math.abs(z - z0) > 48) return;
				if (m.open(nx, ny, nz)) continue;
				if (lava(w, nx, ny, nz)) sinkAhead(w, cv, m, nx, ny, nz, vx, vy, vz);
				return;
			}
			if (glides) continue;
			vx *= 0.91;
			vy = (vy - 0.08) * 0.98;
			vz *= 0.91;
		}
	}

	/** They come down in the lava at this block, this fast. Lava halves their speed every tick, so they sink twice that far. */
	private static void sinkAhead(World w, CaveView cv, CaveMap m, int x, int y, int z, double vx, double vy, double vz) {
		int deep = Math.min(10, 2 + (int) Math.ceil(-2 * vy));
		long now = AntiEsp.now();
		if (cv.sinkX == x && cv.sinkY == y && cv.sinkZ == z && deep <= cv.sinkDeep && now - cv.sinkTick < 10) return;
		cv.sinkX = x;
		cv.sinkY = y;
		cv.sinkZ = z;
		cv.sinkDeep = deep;
		cv.sinkTick = now;
		double ax = Math.max(-8, Math.min(8, 2 * vx)), az = Math.max(-8, Math.min(8, 2 * vz)), len = ax * ax + az * az;
		int x0 = Keys.floor(x + Math.min(0, ax)) - FALL_WIDE, x1 = Keys.floor(x + Math.max(0, ax)) + FALL_WIDE;
		int z0 = Keys.floor(z + Math.min(0, az)) - FALL_WIDE, z1 = Keys.floor(z + Math.max(0, az)) + FALL_WIDE;
		int y0 = Math.max(y - deep, m.minY), y1 = Math.min(y + 1, m.maxY);
		for (int sx = x0 >> 4; sx <= x1 >> 4; sx++) {
			for (int sz = z0 >> 4; sz <= z1 >> 4; sz++) {
				if (!w.isChunkLoaded(sx, sz)) continue;
				for (int sy = y0 >> 4; sy <= y1 >> 4; sy++) {
					long[] bits = new long[Bits.WORDS];
					boolean any = false;
					for (int bx = Math.max(x0, sx << 4); bx <= Math.min(x1, (sx << 4) + 15); bx++) {
						for (int bz = Math.max(z0, sz << 4); bz <= Math.min(z1, (sz << 4) + 15); bz++) {
							// How far this column is from the line they sink along.
							double px = bx - x, pz = bz - z, on = len < 1e-6 ? 0 : Math.max(0, Math.min(1, (px * ax + pz * az) / len));
							px -= on * ax;
							pz -= on * az;
							if (px * px + pz * pz > FALL_WIDE * FALL_WIDE + 1) continue;
							for (int by = Math.max(y0, sy << 4); by <= Math.min(y1, (sy << 4) + 15); by++) {
								if (!lava(w, bx, by, bz)) continue;
								Bits.set(bits, Bits.index(bx, by, bz));
								any = true;
							}
						}
					}
					if (any) take(cv, m, Keys.section(sx, sy, sz), bits);
				}
			}
		}
	}

	private static boolean lava(World w, int x, int y, int z) {
		return w.isChunkLoaded(x >> 4, z >> 4) && w.getBlockAt(x, y, z).getType() == Material.LAVA;
	}

	/** Blocks within caveRevealDistance of the eye are always real (LAVA_REVEAL while in lava). */
	private static void near(CaveView cv, CaveMap m, Vec eye, boolean inLava) {
		int r = AntiEsp.config.caveRevealDistance;
		if (inLava) r = Math.max(r, LAVA_REVEAL);
		if (r <= 0) {
			cv.nearDone = false; // out of lava: next time in, reveal again (what was shown may be hidden by then)
			return;
		}
		int ex = Keys.floor(eye.x), ey = Keys.floor(eye.y), ez = Keys.floor(eye.z);
		if (cv.nearDone && ex == cv.nearX && ey == cv.nearY && ez == cv.nearZ && r == cv.nearR) return;
		cv.nearDone = true;
		cv.nearR = r;
		cv.nearX = ex;
		cv.nearY = ey;
		cv.nearZ = ez;
		int r2 = r * r + r;
		for (int sx = (ex - r) >> 4; sx <= (ex + r) >> 4; sx++) {
			for (int sy = Math.max((ey - r) >> 4, m.minSection); sy <= Math.min((ey + r) >> 4, m.minSection + m.sectionCount - 1); sy++) {
				for (int sz = (ez - r) >> 4; sz <= (ez + r) >> 4; sz++) {
					long[] bits = new long[Bits.WORDS];
					boolean any = false;
					for (int x = Math.max(ex - r, sx << 4); x <= Math.min(ex + r, (sx << 4) + 15); x++) {
						for (int y = Math.max(ey - r, sy << 4); y <= Math.min(ey + r, (sy << 4) + 15); y++) {
							for (int z = Math.max(ez - r, sz << 4); z <= Math.min(ez + r, (sz << 4) + 15); z++) {
								int dx = x - ex, dy = y - ey, dz = z - ez;
								if (dx * dx + dy * dy + dz * dz > r2) continue;
								Bits.set(bits, Bits.index(x, y, z));
								any = true;
							}
						}
					}
					if (any) take(cv, m, Keys.section(sx, sy, sz), bits);
				}
			}
		}
	}

	/** Caves got turned off for this player (spectator, bypass, config): the covered chunks are sent again, nearest first. */
	private static void uncoverAll(Viewer v, Player p, int limit) {
		CaveView cv = v.caves;
		LongArrayList resend = new LongArrayList();
		LongArrayList drop = new LongArrayList();
		for (Long2ObjectMap.Entry<long[][]> e : cv.covered.long2ObjectEntrySet()) {
			boolean any = false;
			for (long[] b : e.getValue()) {
				if (b != null) {
					any = true;
					break;
				}
			}
			(any ? resend : drop).add(e.getLongKey());
		}
		for (int i = 0; i < drop.size(); i++) {
			cv.covered.remove(drop.getLong(i));
			cv.kept.remove(drop.getLong(i));
		}
		int pcx = p.getLocation().getBlockX() >> 4, pcz = p.getLocation().getBlockZ() >> 4;
		long[] arr = resend.toLongArray();
		if (arr.length > limit) {
			it.unimi.dsi.fastutil.longs.LongArrays.quickSort(arr, (a, b) -> Integer.compare(
					Math.max(Math.abs(Keys.cx(a) - pcx), Math.abs(Keys.cz(a) - pcz)),
					Math.max(Math.abs(Keys.cx(b) - pcx), Math.abs(Keys.cz(b) - pcz))));
		}
		World w = p.getWorld();
		for (int i = 0; i < arr.length && i < limit; i++) {
			cv.covered.remove(arr[i]);
			cv.kept.remove(arr[i]);
			AntiEsp.refresh(w, Keys.cx(arr[i]), Keys.cz(arr[i]));
		}
	}

	// ---------------------------------------------------------------- sending

	/**
	 * Most blocks a player gets in a tick, and when there's no time left. What's closest goes first. Blocks that turn out to
	 * be the same as the fill they got aren't sent, so those count for an eighth.
	 */
	static final int SEND = 32768;
	private static final int SEND_LATE = 4096;
	private static final short[] WHERE = new short[4096];
	private static final int[] IDS = new int[4096];

	/** Sends the queued reveals: block changes, their block entities, and light where it matters. */
	static void flush(Viewer v, Player p, CaveMap m, int most) {
		CaveView cv = v.caves;
		if (cv.pending.isEmpty()) return;
		World world = p.getWorld();
		if (!world.getUID().equals(m.world)) return;
		long[] keys = cv.pending.keySet().toLongArray();
		if (keys.length > 1) sortByNeed(keys, p);
		for (int k = 0; k < keys.length && most > 0; k++) {
			long key = keys[k];
			int cx = Keys.cx(key), cz = Keys.cz(key);
			boolean has = cv.covered.containsKey(key);
			// Can't read it right now (Folia: another region's chunk): next tick.
			if (has && (!world.isChunkLoaded(cx, cz) || !Platform.owned(world, cx, cz))) continue;
			long[][] bits = cv.pending.remove(key);
			int n = cv.pendingCount.remove(key);
			if (has) most -= send(v, p, m, world, key, bits) + n / 8;
		}
	}

	/** Nearest chunks first, and what's behind them counts as twice as far. */
	private static void sortByNeed(long[] keys, Player p) {
		Location at = p.getLocation();
		double yaw = Math.toRadians(at.getYaw()), lx = -Math.sin(yaw), lz = Math.cos(yaw);
		double[] far = new double[keys.length];
		for (int i = 0; i < keys.length; i++) {
			double dx = (Keys.cx(keys[i]) << 4) + 8 - at.getX(), dz = (Keys.cz(keys[i]) << 4) + 8 - at.getZ();
			far[i] = (dx * dx + dz * dz) * (dx * lx + dz * lz < -12 ? 4 : 1);
		}
		it.unimi.dsi.fastutil.Arrays.quickSort(0, keys.length, (a, b) -> Double.compare(far[a], far[b]), (a, b) -> {
			long k = keys[a];
			keys[a] = keys[b];
			keys[b] = k;
			double d = far[a];
			far[a] = far[b];
			far[b] = d;
		});
	}

	/** These blocks of a chunk, as they really are. Returns how many went out. */
	private static int send(Viewer v, Player p, CaveMap m, World world, long key, long[][] bits) {
		CaveView cv = v.caves;
		int cx = Keys.cx(key), cz = Keys.cz(key);
		boolean ex = v.exemptNow, kept = cv.kept.contains(key), tiles = v.heldTiles.containsKey(key);
		ChunkBlocks blocks = ChunkBlocks.of(world, cx, cz);
		BitSet light = null;
		int sent = 0;
		List<PacketWrapper<?>> extra = null;
		for (int s = 0; s < bits.length; s++) {
			long[] b = bits[s];
			if (b == null) continue;
			byte[] glow = blocks.light(s, false);
			boolean lit = false;
			int n = 0, y0 = (m.minSection + s) << 4, fill = fill(m, y0);
			for (int w = 0; w < Bits.WORDS; w++) {
				for (long word = b[w]; word != 0; word &= word - 1) {
					int i = w << 6 | Long.numberOfTrailingZeros(word), x = i & 15, y = i >> 8, z = i >> 4 & 15;
					int real = blocks.id(s, i), send = real;
					if (BlockTable.hideable(real)) send = AntiEsp.revealState(v, p, m, ex, (cx << 4) + x, y0 + y, (cz << 4) + z, real);
					PacketWrapper<?> te = tiles && send == real ? v.takeTile((cx << 4) + x, y0 + y, (cz << 4) + z) : null;
					if (te != null) {
						if (extra == null) extra = new ArrayList<>();
						extra.add(te);
					}
					// Plain rock that's the same as the fill they got: nothing to send.
					if (send == fill && te == null && !kept) continue;
					WHERE[n] = Keys.rel(x, y, z);
					IDS[n++] = send;
					lit |= glow != null && (glow[i >> 1] >> ((i & 1) << 2) & 15) != 0;
				}
			}
			// Light only where a light source lights it (it was left out of the light data they got).
			if (lit) {
				if (light == null) light = new BitSet();
				light.set(s, s + 3); // light sections are offset by one, plus the ones above and below
			}
			AntiEsp.sendSection(v, p, cx, m.minSection + s, cz, WHERE, IDS, n);
			sent += n;
		}
		if (extra != null) for (PacketWrapper<?> x : extra) AntiEsp.send(v, p, x);
		if (light != null) {
			LightData d = lightFrom(blocks, m, light, world.getEnvironment() == World.Environment.NORMAL);
			long[][] cov = cv.covered.get(key);
			if (cov != null) maskLight(d, cov);
			AntiEsp.send(v, p, new WrapperPlayServerUpdateLight(cx, cz, d));
		}
		return sent;
	}

	/** Light data for these light sections (light section i is chunk section i-1), read from the world. */
	private static LightData lightFrom(ChunkBlocks blocks, CaveMap m, BitSet sections, boolean sky) {
		BitSet mask = new BitSet();
		List<byte[]> blockArr = new ArrayList<>(), skyArr = new ArrayList<>();
		for (int li = sections.nextSetBit(0); li >= 0; li = sections.nextSetBit(li + 1)) {
			int s = li - 1;
			if (s < 0 || s >= m.sectionCount) continue;
			mask.set(li);
			byte[] bl = blocks.light(s, false), sl = sky ? blocks.light(s, true) : null;
			blockArr.add(bl == null ? new byte[2048] : bl.clone());
			skyArr.add(sl == null ? new byte[2048] : sl.clone());
		}
		LightData d = new LightData();
		d.setTrustEdges(false);
		d.setBlockLightMask(mask);
		d.setEmptyBlockLightMask(new BitSet());
		d.setBlockLightArray(blockArr.toArray(new byte[0][]));
		d.setBlockLightCount(blockArr.size());
		if (sky) {
			d.setSkyLightMask((BitSet) mask.clone());
			d.setSkyLightArray(skyArr.toArray(new byte[0][]));
			d.setSkyLightCount(skyArr.size());
		} else {
			d.setSkyLightMask(new BitSet());
			d.setSkyLightArray(new byte[0][]);
			d.setSkyLightCount(0);
		}
		d.setEmptySkyLightMask(new BitSet());
		return d;
	}

	// ---------------------------------------------------------------- light

	/** Light updates for this player: covered blocks get light 0. */
	static void maskLight(Viewer v, int cx, int cz, @Nullable LightData d) {
		if (d == null || v.caves.covered.isEmpty()) return;
		long[][] c = v.caves.covered.get(Keys.chunk(cx, cz));
		if (c != null) maskLight(d, c);
	}

	static void maskLight(LightData d, long[][] covered) {
		maskLayer(d.getSkyLightMask(), d.getSkyLightArray(), covered);
		maskLayer(d.getBlockLightMask(), d.getBlockLightArray(), covered);
	}

	/** Covered blocks get light 0 (what solid ground has). Light section i is chunk section i-1. */
	private static void maskLayer(@Nullable BitSet mask, byte[] @Nullable [] data, long[][] covered) {
		if (mask == null || data == null) return;
		int k = 0;
		for (int li = mask.nextSetBit(0); li >= 0; li = mask.nextSetBit(li + 1), k++) {
			int s = li - 1;
			if (s < 0 || s >= covered.length || covered[s] == null || k >= data.length || data[k] == null) continue;
			byte[] arr = data[k];
			long[] c = covered[s];
			if (c == Bits.FULL) {
				Arrays.fill(arr, (byte) 0);
				continue;
			}
			for (int w = 0; w < Bits.WORDS; w++) {
				long word = c[w];
				while (word != 0) {
					int i = w << 6 | Long.numberOfTrailingZeros(word);
					word &= word - 1;
					arr[i >> 1] &= (i & 1) == 0 ? (byte) 0xF0 : (byte) 0x0F;
				}
			}
		}
	}

	// ---------------------------------------------------------------- stats

	static String summary() {
		int known = 0, mapped = 0;
		for (CaveMap m : AntiEsp.MAPS.values()) {
			known += m.knownChunks();
			for (CaveMap.Known k : m.chunks()) if (k.caves != null) mapped++;
		}
		long seen = 0;
		for (Viewer v : AntiEsp.VIEWERS.values()) seen += v.caves.shownCount;
		return String.format(Locale.ROOT,
				"%d chunks known, %d mapped (%.3f ms each), %d hidden blocks seen by players now, %d blocks revealed, %d aimed at, %d sent ahead; "
						+ "sight: %d looks on %d thread%s (%.2f ms each, worst %.1f), %d in the tick itself (%.2f ms each)",
				known, mapped, classified == 0 ? 0 : classifyNanos / (double) classified / 1e6, seen, revealedBlocks, aimedAtBlocks, aheadBlocks,
				Looks.looks, Looks.THREADS, Looks.THREADS == 1 ? "" : "s", Looks.looks == 0 ? 0 : Looks.nanos / (double) Looks.looks / 1e6, Looks.worst / 1e6,
				Looks.ownLooks, Looks.ownLooks == 0 ? 0 : Looks.ownNanos / (double) Looks.ownLooks / 1e6);
	}
}
