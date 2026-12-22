package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.net.PacketFilter;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Anti-freecam and anti-x-ray for caves, tunnels and bases.
 *
 * CaveMap works out, per world, which blocks are hidden (deep in the ground or in air you'd have to go into a cave to see).
 * Each player gets hidden blocks as solid fill (stone, deepslate below y=0), except the ones they can actually see:
 * CaveSight looks from their eye through the hidden air they're in (and in at cave entrances close by), up to
 * caveFloodRadius, and only blocks with a clear line from the eye are sent. Plus blocks within caveRevealDistance.
 * Once a block was sent for real it stays real for that player until the chunk is sent again.
 * Light is hidden too (covered blocks get light 0), so torch-lit bases don't show up in the light data.
 */
public final class Caves {
	private static final Map<ServerLevel, CaveMap> MAPS = new IdentityHashMap<>();
	/** A chunk with more blocks to reveal than this at once is sent again whole (cheaper for the client). */
	static final int RESEND_OVER = 512;
	public static long classified, classifyNanos, revealedBlocks, resentChunks;

	private Caves() {
	}

	static void clear() {
		MAPS.clear();
		CaveSight.newTick(); // it holds on to the last map
	}

	static void forget(ServerLevel level) {
		MAPS.remove(level);
		CaveSight.newTick();
	}

	static boolean on(ServerLevel level) {
		Config c = AntiEsp.config;
		return c.hideCaves && c.caveWorlds.contains(level.dimension().location().toString());
	}

	static @Nullable CaveMap map(ServerLevel level) {
		if (!on(level)) return null;
		CaveMap m = MAPS.get(level);
		if (m == null || m.k != AntiEsp.config.caveOpenDepth) {
			m = new CaveMap(level, AntiEsp.config.caveOpenDepth);
			MAPS.put(level, m);
		}
		return m;
	}

	/** What hidden blocks are sent as. */
	public static BlockState fill(ServerLevel level, int y) {
		if (level.dimension() == Level.NETHER) return Blocks.NETHERRACK.defaultBlockState();
		if (level.dimension() == Level.END) return Blocks.END_STONE.defaultBlockState();
		return y < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
	}

	// ---------------------------------------------------------------- hooks

	/** A block changed (called for every change, from LevelChunkMixin). */
	public static void blockChanged(Level level, BlockPos pos, BlockState old, BlockState now) {
		boolean open = CaveMap.seeThrough(now);
		if (CaveMap.seeThrough(old) == open || !(level instanceof ServerLevel sl)) return;
		CaveMap m = MAPS.get(sl);
		if (m == null) return;
		MinecraftServer s = AntiEsp.server();
		if (s == null || !s.isSameThread()) return;
		m.flip(pos.immutable(), open);
	}

	public static void chunkLoaded(ServerLevel level, LevelChunk chunk) {
		CaveMap m = MAPS.get(level);
		if (m != null) m.loaded(chunk);
	}

	public static void chunkUnloaded(ServerLevel level, LevelChunk chunk) {
		CaveMap m = MAPS.get(level);
		if (m != null) m.unloaded(chunk);
	}

	/**
	 * A player started breaking a block, or clicked on one. If they have fill there (a block the looks thought was out of
	 * sight, but they can see a bit of it), they get the real block now: otherwise they'd mine stone that isn't there,
	 * and their client would put it back every time. What's behind it is digStarted's job.
	 */
	public static void aimedAt(ServerPlayer p, BlockPos pos) {
		ServerLevel level = p.serverLevel();
		CaveMap m = MAPS.get(level);
		if (m == null) return;
		MinecraftServer s = AntiEsp.server();
		if (s == null || !s.isSameThread()) return;
		ViewerState v = AntiEsp.view(p);
		CaveView cv = v.caves;
		int x = pos.getX(), y = pos.getY(), z = pos.getZ();
		if (cv.level != level || !cv.started || cv.covered.isEmpty() || !covered(cv, m.minSection, x, y, z)) return;
		if (!p.canInteractWithBlock(pos, 1.5) || AntiEsp.exempt(p, v)) return;
		Vec3 eye = p.getEyePosition();
		CaveSight.newTick();
		m.lazy = true;
		try {
			if (!CaveSight.aimable(cv, m, eye, x, y, z)) return;
			aimedAtBlocks++;
			CaveSight.aimedAt(cv, m, x, y, z);
			long u0 = sightUnits();
			CaveSight.look(p, cv, m, eye, false);
			cv.units += sightUnits() - u0;
		} finally {
			m.lazy = false;
			CaveSight.newTick();
		}
		flush(p, v, cv);
		cv.urgent = false;
		cv.sinceFlush = 0;
	}

	/** Blocks players aimed at that they had as fill (stats). */
	public static long aimedAtBlocks;

	/**
	 * A player just broke a block. What it opened up for them is looked at and sent now, while their break is being
	 * handled, instead of at the end of the tick: the cave behind is there the moment the block is gone. (Everyone
	 * else, and anything else that opened, is handled at the end of the tick as usual.)
	 */
	public static void afterBreak(ServerPlayer p, BlockPos pos) {
		ServerLevel level = p.serverLevel();
		CaveMap m = MAPS.get(level);
		if (m == null) return;
		MinecraftServer s = AntiEsp.server();
		if (s == null || !s.isSameThread()) return;
		ViewerState v = AntiEsp.view(p);
		CaveView cv = v.caves;
		long key = pos.asLong();
		if (cv.digPos == key) cv.digPos = NONE;
		if (cv.aheadPos == key) { // what was sent ahead got used: the try comes back
			cv.aheadPos = NONE;
			cv.aheadTries = Math.min(AHEAD_TRIES, cv.aheadTries + 1);
		}
		if (cv.level != level || !cv.started || cv.covered.isEmpty() || AntiEsp.exempt(p, v)) return;
		long now = AntiEsp.tickNumber();
		// It's theirs: in their sight whatever the lines say (a block seen edge-on can miss every line), so it's never
		// kept from them (it would come back on their screen) and the look goes on from it.
		cv.broke.put(pos.asLong(), now);
		CaveSight.newTick(); // blocks changed since the looks last read them
		m.lazy = true; // chunks the break changed are worked out again at the end of the tick, not now
		try {
			if (covered(cv, m.minSection, pos.getX(), pos.getY(), pos.getZ())) CaveSight.aimedAt(cv, m, pos.getX(), pos.getY(), pos.getZ());
			if (cv.breakTick != now) {
				cv.breakTick = now;
				cv.breakLooks = 0;
			}
			if (++cv.breakLooks <= 4) { // mining very fast: the rest waits for the end of the tick
				handleFlips(m, playersIn(m, s.getPlayerList().getPlayers()));
				if (!cv.opened.isEmpty() || !cv.confirmed.isEmpty() || cv.lookAgain) {
					Vec3 eye = p.getEyePosition();
					long u0 = sightUnits();
					CaveSight.look(p, cv, m, eye, false);
					cv.units += sightUnits() - u0;
					near(p, cv, m, eye);
				}
				if (cv.instantTick == now) aheadOfInstant(p, cv, m, pos);
			}
		} finally {
			m.lazy = false;
			CaveSight.newTick(); // what the looks read was the old answer for those chunks
		}
		flush(p, v, cv);
		cv.urgent = false;
		cv.sinceFlush = 0;
	}

	// ---------------------------------------------------------------- one block ahead

	/**
	 * A client breaks a block on its own screen before the server hears about it, so what's behind used to show as stone
	 * for a moment and then change. So what the break will show (the solid blocks touching it) is sent just before:
	 * - a dig that takes a while: once it's about their ping away from done. A dig stopped after that uses up one of
	 *   AHEAD_TRIES tries (one comes back every AHEAD_REFILL ticks), so starting and stopping digs everywhere shows nothing.
	 * - a block that breaks at once (creative, or a tool that fast): the next one breaks the moment it's aimed at, so
	 *   right after each break, the blocks it opened up that are in reach in front of them get what's behind sent.
	 * Air behind isn't sent ahead (the cave is looked at the moment the block breaks, as before).
	 */
	public static final int AHEAD_TRIES = 8, AHEAD_REFILL = 40;
	static final long NONE = Long.MIN_VALUE;
	/** Blocks sent ahead of a break (stats). */
	public static long aheadBlocks;

	/** A player started digging a block. */
	public static void digStarted(ServerPlayer p, BlockPos pos) {
		ServerLevel level = p.serverLevel();
		CaveMap m = MAPS.get(level);
		if (m == null) return;
		MinecraftServer s = AntiEsp.server();
		if (s == null || !s.isSameThread()) return;
		ViewerState v = AntiEsp.view(p);
		CaveView cv = v.caves;
		cv.digPos = NONE;
		if (cv.level != level || !cv.started || cv.covered.isEmpty() || AntiEsp.exempt(p, v)) return;
		BlockState st = level.getBlockState(pos);
		if (st.isAir()) return;
		long now = AntiEsp.tickNumber();
		if (p.isCreative() || st.getDestroyProgress(p, level, pos) >= 1.0F) {
			cv.instantTick = now; // breaks right now: afterBreak looks ahead
			return;
		}
		cv.digPos = pos.asLong();
		cv.digTick = now;
		boolean sent;
		CaveSight.newTick();
		m.lazy = true;
		try {
			sent = digAhead(p, cv, m, now); // a quick dig: right away
		} finally {
			m.lazy = false;
			CaveSight.newTick();
		}
		if (sent) {
			flush(p, v, cv);
			cv.urgent = false;
			cv.sinceFlush = 0;
		}
	}

	/** They stopped digging: gave up, or finished (the break itself goes through afterBreak). */
	public static void digStopped(ServerPlayer p, BlockPos pos) {
		CaveView cv = AntiEsp.view(p).caves;
		if (cv.digPos == pos.asLong()) cv.digPos = NONE;
	}

	/** The dig is about their ping from done: what's behind is queued. True when something was. */
	private static boolean digAhead(ServerPlayer p, CaveView cv, CaveMap m, long now) {
		if (cv.aheadPos != NONE && now - cv.aheadTick > 40) cv.aheadPos = NONE; // never broke: the try stays used
		if (cv.digPos == NONE) return false;
		ServerLevel level = p.serverLevel();
		BlockPos pos = BlockPos.of(cv.digPos);
		BlockState st = level.getBlockState(pos);
		float per = st.isAir() ? 0 : st.getDestroyProgress(p, level, pos);
		long done = now - cv.digTick;
		if (per <= 0 || done > 1200 || !p.canInteractWithBlock(pos, 1.0)) {
			cv.digPos = NONE;
			return false;
		}
		// Ticks until their client breaks it: it adds `per` every tick, from the tick it started.
		long left = (long) Math.ceil(1.0 / per) - 1 - done;
		int lead = 2 + Math.min(8, (p.connection.latency() + 49) / 50);
		if (left > lead) return false;
		cv.digPos = NONE;
		cv.aheadTries = Math.min(AHEAD_TRIES, cv.aheadTries + (now - cv.aheadRefill) / (double) AHEAD_REFILL);
		cv.aheadRefill = now;
		int x = pos.getX(), y = pos.getY(), z = pos.getZ();
		if (cv.aheadTries < 1 || !CaveSight.aimable(cv, m, p.getEyePosition(), x, y, z)) return false;
		int n = CaveSight.around(cv, m, x, y, z);
		if (n == 0) return false;
		cv.aheadTries--;
		cv.aheadPos = pos.asLong();
		cv.aheadTick = now;
		aheadBlocks += n;
		return true;
	}

	/** After a block broke at once: the blocks it opened up that they could break next get what's behind them sent. */
	private static void aheadOfInstant(ServerPlayer p, CaveView cv, CaveMap m, BlockPos pos) {
		Vec3 eye = p.getEyePosition(), look = p.getLookAngle();
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
			BlockPos q = pos.relative(d);
			int x = q.getX(), y = q.getY(), z = q.getZ();
			if (CaveSight.open(m, x, y, z) || !p.canInteractWithBlock(q, 0.5)) continue;
			double dx = x + 0.5 - eye.x, dy = y + 0.5 - eye.y, dz = z + 0.5 - eye.z;
			double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
			if (dx * look.x + dy * look.y + dz * look.z < 0.5 * len) continue; // not in front of them
			if (!CaveSight.aimable(cv, m, eye, x, y, z)) continue;
			aheadBlocks += CaveSight.around(cv, m, x, y, z);
		}
	}

	// ---------------------------------------------------------------- chunk sending

	/**
	 * Which blocks of this chunk the player gets as fill (and remembers it). Null when none.
	 * Blocks the player already has for real (from an earlier send of this chunk) stay real.
	 */
	static long[] @Nullable [] cover(ServerPlayer viewer, ViewerState v, ServerLevel level, LevelChunk chunk, boolean exempt) {
		CaveView cv = v.caves;
		long key = chunk.getPos().toLong();
		long[][] old = cv.covered.remove(key);
		if (v.redo.remove(key)) old = null; // the config changed: hidden from scratch
		cv.kept.remove(key);
		cv.pending.remove(key);
		cv.pendingCount.remove(key);
		CaveMap m = exempt ? null : map(level);
		if (m == null) return null;
		if (cv.level != level) {
			cv.reset();
			cv.level = level;
		}
		CaveMap.ChunkCaves cc = m.get(chunk);
		int cx = chunk.getPos().x, cz = chunk.getPos().z;
		long[][] out = new long[m.sectionCount][];
		boolean any = false;
		for (int s = 0; s < m.sectionCount; s++) {
			long[] h = cc.hideable[s];
			if (h == null) continue;
			long[] cap = old == null ? Bits.FULL : old[s];
			if (cap == null) continue;
			long[] sh = cv.shown.get(SectionPos.asLong(cx, m.minSection + s, cz));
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
		// A chunk the last look ran into before it was loaded: look again, there may be a cave to see into now.
		if (cv.blind.remove(key)) cv.lookAgain = true;
		return any ? out : null;
	}

	static LevelChunkSection copySection(LevelChunkSection s) {
		// The copy that comes with 1.21.1 stays tied to the real section: the first block that's new to it is added there
		// instead, and the copy ends up broken. Written out and read back in, it stands on its own.
		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(s.getStates().getSerializedSize()));
		s.getStates().write(buf);
		PalettedContainer<BlockState> out = new PalettedContainer<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
		out.read(buf);
		return new LevelChunkSection(out, s.getBiomes());
	}

	/** A copy of the section with the covered blocks swapped for fill. */
	static LevelChunkSection coverSection(ServerLevel level, LevelChunkSection real, long[] bits, BlockState fill) {
				if (bits == Bits.FULL) return new LevelChunkSection(new PalettedContainer<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY, fill, PalettedContainer.Strategy.SECTION_STATES), real.getBiomes());
		LevelChunkSection out;
		if (Bits.count(bits) >= 2048) {
			out = new LevelChunkSection(new PalettedContainer<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY, fill, PalettedContainer.Strategy.SECTION_STATES), real.getBiomes());
			for (int i = 0; i < 4096; i++) {
				if (Bits.get(bits, i)) continue;
				int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
				BlockState st = real.getBlockState(x, y, z);
				if (st != fill) out.setBlockState(x, y, z, st, false);
			}
		} else {
			out = copySection(real);
			for (int w = 0; w < Bits.WORDS; w++) {
				long word = bits[w];
				while (word != 0) {
					int i = w << 6 | Long.numberOfTrailingZeros(word);
					word &= word - 1;
					int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
					if (real.getBlockState(x, y, z) != fill) out.setBlockState(x, y, z, fill, false);
				}
			}
		}
		return out;
	}

	// ---------------------------------------------------------------- what a player has

	/** How far the long-range look goes for this player (their view distance), in blocks. */
	public static double sightRange(ServerPlayer p) {
		return CaveSight.viewDistance(p);
	}

	/** Is this block hidden (sent as fill to players who can't see it)? For tests and debugging. */
	public static boolean hiddenAt(ServerLevel level, BlockPos pos) {
		CaveMap m = map(level);
		if (m == null || pos.getY() < m.minY || pos.getY() > m.maxY) return false;
		LevelChunk chunk = m.chunk(pos.getX() >> 4, pos.getZ() >> 4);
		return chunk != null && Bits.get(m.get(chunk).hideable[(pos.getY() >> 4) - m.minSection], Bits.index(pos.getX(), pos.getY(), pos.getZ()));
	}

	public static boolean covered(ServerPlayer viewer, BlockPos pos) {
		CaveView cv = AntiEsp.view(viewer).caves;
		return !cv.covered.isEmpty() && covered(cv, viewer.serverLevel().getMinSection(), pos.getX(), pos.getY(), pos.getZ());
	}

	static boolean covered(CaveView cv, int minSection, int x, int y, int z) {
		long[][] c = cv.covered.get(ChunkPos.asLong(x >> 4, z >> 4));
		if (c == null) return false;
		int s = (y >> 4) - minSection;
		return s >= 0 && s < c.length && Bits.get(c[s], Bits.index(x, y, z));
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
		long[][] p = cv.pending.get(chunkKey);
		if (p == null) {
			p = new long[c.length][];
			cv.pending.put(chunkKey, p);
		}
		if (p[s] == null) {
			p[s] = hit;
		} else {
			for (int w = 0; w < Bits.WORDS; w++) p[s][w] |= hit[w];
		}
		cv.pendingCount.addTo(chunkKey, n);
		revealedBlocks += n;
	}

	// ---------------------------------------------------------------- every tick

	/** World-wide work: re-check chunks where blocks changed, and handle blocks that turned see-through. */
	static void tick(List<ServerPlayer> players) {
		CaveSight.newTick();
		if (MAPS.isEmpty()) return;
		for (CaveMap m : MAPS.values()) {
			m.laterTick();
			if (m.dirty.isEmpty() && m.flips.isEmpty()) continue;
			List<ServerPlayer> here = playersIn(m, players);
			int budget = m.bySpace ? 12 : 48;
			while (!m.dirty.isEmpty() && budget-- > 0) {
				long key = m.dirty.firstLong();
				boolean used = false;
				for (ServerPlayer p : here) {
					if (AntiEsp.view(p).caves.covered.containsKey(key)) {
						used = true;
						break;
					}
				}
				LevelChunk c = used ? m.chunk(ChunkPos.getX(key), ChunkPos.getZ(key)) : null;
				if (c == null) {
					m.dirty.remove(key);
					m.chunks.remove(key); // nobody needs it now; worked out again when needed
					continue;
				}
				m.get(c); // re-checks and sends what became visible (see changed())
			}
			handleFlips(m, here);
		}
		for (CaveMap m : MAPS.values()) m.nextTick();
	}

	/** Players in this map's world who have hidden caves. */
	private static List<ServerPlayer> playersIn(CaveMap m, List<ServerPlayer> players) {
		List<ServerPlayer> here = new ArrayList<>();
		for (ServerPlayer p : players) {
			if (p.serverLevel() == m.level && !AntiEsp.view(p).caves.covered.isEmpty()) here.add(p);
		}
		return here;
	}

	/** Blocks that turned see-through since last time: each player who can see one looks again from there. */
	private static void handleFlips(CaveMap m, List<ServerPlayer> here) {
		if (m.flips.isEmpty()) return;
		if (m.flips.size() > 4000) {
			// Too many at once (big explosion, /fill): re-grow nearby players' air instead.
			for (ServerPlayer p : here) AntiEsp.view(p).caves.lookAgain = true;
		} else if (!here.isEmpty()) {
			for (int i = 0; i < m.flips.size(); i++) {
				if (!m.flipOpen.getBoolean(i)) continue; // something got built: nothing new to show
				long pos = m.flips.getLong(i);
				int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
				for (ServerPlayer p : here) opened(p, m, x, y, z);
			}
		}
		m.flips.clear();
		m.flipOpen.clear();
	}

	/** A block turned see-through. If this player can see it, look again from there (what's behind may be in view now). */
	private static void opened(ServerPlayer p, CaveMap m, int x, int y, int z) {
		CaveView cv = AntiEsp.view(p).caves;
		if (!nearCovered(cv, x, z)) return;
		long pos = BlockPos.asLong(x, y, z);
		if (!cv.broke.isEmpty() && cv.broke.containsKey(pos)) {
			cv.confirmed.add(pos); // they broke it themselves
			return;
		}
		if (covered(cv, m.minSection, x, y, z)) return; // they don't know about this block at all
		if (keepCovered(p, cv, m, x, y, z)) return; // it opened where they can't see: it stays as it was for them
		cv.opened.add(BlockPos.asLong(x, y, z));
	}

	/**
	 * A block this player had for real just turned into hidden air. If they can't see it, they keep the old block (it's
	 * covered for them from now on), so a tunnel being dug somewhere else never shows up block by block.
	 * True when they shouldn't get the change.
	 */
	private static boolean keepCovered(ServerPlayer p, CaveView cv, CaveMap m, int x, int y, int z) {
		if (!cv.broke.isEmpty() && cv.broke.containsKey(BlockPos.asLong(x, y, z))) return false; // they broke it
		long[][] c = cv.covered.get(ChunkPos.asLong(x >> 4, z >> 4));
		if (c == null) return true; // they don't have this chunk
		LevelChunk chunk = m.chunk(x >> 4, z >> 4);
		if (chunk == null) return false;
		int si = (y >> 4) - m.minSection;
		if (si < 0 || si >= c.length) return false;
		int i = Bits.index(x, y, z);
		if (!Bits.get(m.get(chunk).hideable[si], i)) return false; // open to everyone now
		if (CaveSight.sees(m, p.getEyePosition(), x, y, z)) return false; // in sight
		long[] sec = c[si];
		if (Bits.get(sec, i)) return true;
		sec = sec == null ? new long[Bits.WORDS] : sec.clone(); // may be shared: never changed in place
		Bits.set(sec, i);
		c[si] = Bits.compact(sec);
		cv.kept.add(ChunkPos.asLong(x >> 4, z >> 4));
		AntiEsp.view(p).removeBlock(BlockPos.asLong(x, y, z)); // a hidden barrel that's gone: it's covered now instead
		// They don't have it for real any more: when it comes into sight it has to be sent again.
		long[] sh = cv.shown.get(SectionPos.asLong(x >> 4, y >> 4, z >> 4));
		if (sh != null && Bits.get(sh, i)) {
			Bits.clear(sh, i);
			cv.shownCount--;
		}
		return true;
	}

	/** Should this block change be kept from the player? (They have fill there, or it opened into air they can't see.) */
	public static boolean withhold(ServerPlayer viewer, BlockPos pos) {
		CaveView cv = AntiEsp.view(viewer).caves;
		if (cv.covered.isEmpty()) return false;
		int minSection = viewer.serverLevel().getMinSection();
		if (covered(cv, minSection, pos.getX(), pos.getY(), pos.getZ())) return true;
		CaveMap m = MAPS.get(viewer.serverLevel());
		if (m == null || !m.justOpened(pos.asLong())) return false;
		// Not hidden from them yet (just out of spectator): they have it for real, so they get the change.
		if (!cv.covered.containsKey(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4))) return false;
		ViewerState v = AntiEsp.view(viewer);
		if (AntiEsp.exempt(viewer, v)) return false;
		return keepCovered(viewer, cv, m, pos.getX(), pos.getY(), pos.getZ());
	}

	private static boolean nearCovered(CaveView cv, int x, int z) {
		int cx = x >> 4, cz = z >> 4;
		return cv.covered.containsKey(ChunkPos.asLong(cx, cz)) || cv.covered.containsKey(ChunkPos.asLong(cx + 1, cz))
				|| cv.covered.containsKey(ChunkPos.asLong(cx - 1, cz)) || cv.covered.containsKey(ChunkPos.asLong(cx, cz + 1))
				|| cv.covered.containsKey(ChunkPos.asLong(cx, cz - 1));
	}

	/** Called by CaveMap when a chunk's answer was worked out again: blocks that became always-real are sent. */
	static void changed(CaveMap m, long key, CaveMap.ChunkCaves old, CaveMap.ChunkCaves now) {
		MinecraftServer s = AntiEsp.server();
		if (s == null) return;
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
		// Cave entrances that weren't there before: players close by look in at them (only those, not everything again).
		LongArrayList added = null;
		if (!Arrays.equals(old.entrances, now.entrances)) {
			it.unimi.dsi.fastutil.longs.LongOpenHashSet had = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(old.entrances);
			for (long e : now.entrances) {
				if (had.contains(e)) continue;
				if (added == null) added = new LongArrayList();
				added.add(e);
			}
		}
		if (!any && added == null) return;
		double ccx = (ChunkPos.getX(key) << 4) + 8, ccz = (ChunkPos.getZ(key) << 4) + 8;
		double near = Math.max(AntiEsp.config.caveEntranceDistance, AntiEsp.config.caveFloodRadius) + 12;
		for (ServerPlayer p : s.getPlayerList().getPlayers()) {
			if (p.serverLevel() != m.level) continue;
			CaveView cv = AntiEsp.view(p).caves;
			if (any && cv.covered.containsKey(key)) {
				for (int i = 0; i < newly.length; i++) if (newly[i] != null) reveal(cv, key, i, newly[i]);
			}
			if (added != null) {
				double dx = p.getX() - ccx, dz = p.getZ() - ccz;
				if (dx * dx + dz * dz <= near * near) cv.opened.addAll(added);
			}
		}
	}

	/** Per player: work out what they can see of the hidden caves, show what's close, send what's queued. */
	static void tickViewer(ServerPlayer p, ViewerState v, boolean exempt, boolean outOfTime) {
		CaveView cv = v.caves;
		ServerLevel level = p.serverLevel();
		CaveMap m = exempt ? null : map(level);
		if (m == null) {
			if (!cv.covered.isEmpty()) uncoverAll(p, cv, outOfTime ? 4 : 32);
			if (cv.started) cv.resetRegion();
			flush(p, v, cv);
			return;
		}
		if (cv.level != level) {
			cv.reset();
			cv.level = level;
		}
		Vec3 eye = p.getEyePosition();
		double R = AntiEsp.config.caveFloodRadius;
		// What they've seen is kept until they go far away (then it's dropped, to keep it small).
		if (!cv.started || eye.distanceToSqr(cv.originX, cv.originY, cv.originZ) > R * R) {
			cv.resetRegion();
			cv.started = true;
			cv.originX = eye.x;
			cv.originY = eye.y;
			cv.originZ = eye.z;
		}
		long u0 = sightUnits();
		CaveSight.look(p, cv, m, eye, outOfTime);
		cv.units += sightUnits() - u0;
		near(p, cv, m, eye);
		fallAhead(p, cv, m);
		if ((cv.digPos != NONE || cv.aheadPos != NONE) && digAhead(p, cv, m, AntiEsp.tickNumber())) cv.urgent = true;
		if (!cv.broke.isEmpty()) {
			long now = AntiEsp.tickNumber();
			cv.broke.values().removeIf(t -> now - t > 3); // their block updates are out by now
		}
		// Close-by finds go out at once; far ones are batched (fewer packets), they're not in your face.
		if (cv.urgent || !cv.busy() || ++cv.sinceFlush >= FLUSH_EVERY) {
			flush(p, v, cv);
			cv.urgent = false;
			cv.sinceFlush = 0;
		}
	}

	/** What the sight looks are doing for this player, and whether this block is a cave entrance (for tests). */
	public static String debugSight(ServerPlayer p, BlockPos probe) {
		CaveView cv = AntiEsp.view(p).caves;
		CaveMap m = map(p.serverLevel());
		StringBuilder b = new StringBuilder("lateTicks=" + CaveSight.lateTicks + " ");
		for (CaveSight.Pass x : new CaveSight.Pass[] {cv.near, cv.far}) {
			b.append(x.near ? "near" : "far").append("[started=").append(x.started).append(" active=").append(x.active)
					.append(" r=").append(x.radius).append(" entries=").append(x.entryAt).append('/').append(x.entries.size())
					.append(" visited=").append(x.visitedCount).append(" queue=").append(x.queue.size()).append("] ");
		}
		if (m != null) {
			CaveMap.ChunkCaves cc = m.get(probe.getX() >> 4, probe.getZ() >> 4);
			boolean ent = false;
			if (cc != null) for (long e : cc.entrances) if (e == probe.asLong()) ent = true;
			b.append("probe hidden=").append(hiddenAt(p.serverLevel(), probe)).append(" entrance=").append(ent)
					.append(" mapped=").append(cc != null).append(" entrancesInChunk=").append(cc == null ? -1 : cc.entrances.length);
		}
		return b.toString();
	}

	/** Why this block is or isn't shown to this player (for tests). */
	public static String why(ServerPlayer p, BlockPos q) {
		CaveMap m = map(p.serverLevel());
		if (m == null) return "no map";
		CaveSight.newTick();
		return CaveSight.why(AntiEsp.view(p).caves, m, p.getEyePosition(), q.getX(), q.getY(), q.getZ()) + " covered=" + covered(p, q);
	}

	/** Time spent working out what players can see, in all (for tests). */
	public static long sightNanos() {
		return CaveSight.nanos;
	}

	/** Work done working out what this player can see, in units (for tests). */
	public static long unitsOf(ServerPlayer p) {
		return AntiEsp.view(p).caves.units;
	}

	/** Work done working out what players can see, in units (a block walked by a line; a block looked at is 4). */
	/** Work done by the fine look (standing still), in units (for tests). */
	public static long fineUnits() {
		return CaveSight.fineUnits;
	}

	/** How close to the eye the margin (config caveSightMargin) is used, in blocks. */
	public static int marginRange() {
		return CaveSight.MARGIN_RANGE;
	}

	public static long sightUnits() {
		return CaveSight.steps + 4 * CaveSight.cells;
	}

	/** Bytes of memory the cave hiding holds, roughly: the world maps, and what each player was sent and has seen. */
	public static long memoryBytes(List<ServerPlayer> players) {
		java.util.Set<long[]> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
		seen.add(Bits.FULL);
		seen.add(Bits.EMPTY);
		long b = 0;
		for (CaveMap m : MAPS.values()) b += m.memoryBytes(seen);
		for (ServerPlayer p : players) {
			CaveView cv = AntiEsp.view(p).caves;
			b += 48L * cv.covered.size() + 32L * cv.shown.size();
			for (long[][] secs : cv.covered.values()) {
				b += 16 + 8L * secs.length;
				for (long[] x : secs) if (x != null && seen.add(x)) b += 16 + 8L * x.length;
			}
			for (long[] x : cv.shown.values()) if (seen.add(x)) b += 16 + 8L * x.length;
			b += cv.near.memoryBytes() + cv.far.memoryBytes() + cv.rays.memoryBytes() + cv.aim.memoryBytes();
		}
		return b;
	}

	/** Most ticks a far look may hold its finds before sending them. */
	static final int FLUSH_EVERY = 1;

	/** Remembers these blocks as shown for this player, and sends the ones they had as fill. */
	private static void markShown(CaveView cv, CaveMap m, long key, long[] bits) {
		long[] sh = cv.shown.get(key);
		if (sh == null) {
			sh = new long[Bits.WORDS];
			cv.shown.put(key, sh);
		}
		long[] fresh = null;
		for (int w = 0; w < Bits.WORDS; w++) {
			long x = bits[w] & ~sh[w];
			if (x == 0) continue;
			sh[w] |= x;
			if (fresh == null) fresh = new long[Bits.WORDS];
			fresh[w] = x;
		}
		if (fresh != null) {
			reveal(cv, ChunkPos.asLong(SectionPos.x(key), SectionPos.z(key)), SectionPos.y(key) - m.minSection, fresh);
			cv.urgent = true;
		}
	}

	/**
	 * In lava you can't see past it, but you can still mine all around you. So while they're in it, the blocks this
	 * close are real (otherwise the lava around them would be stone on their screen, and ores they mine wouldn't break).
	 */
	static final int LAVA_REVEAL = 6;

	public static boolean inLava(ServerPlayer p) {
		net.minecraft.world.phys.AABB box = p.getBoundingBox();
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int x = Mth.floor(box.minX); x <= Mth.floor(box.maxX - 1e-6); x++) {
			for (int y = Mth.floor(box.minY); y <= Mth.floor(box.maxY - 1e-6); y++) {
				for (int z = Mth.floor(box.minZ); z <= Mth.floor(box.maxZ - 1e-6); z++) {
					if (p.level().getFluidState(at.set(x, y, z)).is(net.minecraft.tags.FluidTags.LAVA)) return true;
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
	private static void fallAhead(ServerPlayer p, CaveView cv, CaveMap m) {
		double x = p.getX(), y = p.getY(), z = p.getZ();
		long now = AntiEsp.tickNumber(), dt = now - cv.fallTick;
		double vx = (x - cv.fallX) / dt, vy = (y - cv.fallY) / dt, vz = (z - cv.fallZ) / dt;
		cv.fallTick = now;
		cv.fallX = x;
		cv.fallY = y;
		cv.fallZ = z;
		// Not falling, or teleported.
		if (dt < 1 || dt > 3 || vy > -0.07 || vy < -10 || Math.abs(vx) > 10 || Math.abs(vz) > 10) return;
		boolean glides = p.isFallFlying();
		double x0 = x, z0 = z;
		for (int t = 0; t < FALL_TICKS; t++) {
			int steps = Math.max(1, (int) Math.ceil(Math.max(-vy, Math.max(Math.abs(vx), Math.abs(vz)))));
			double dx = vx / steps, dy = vy / steps, dz = vz / steps;
			for (int i = 0; i < steps; i++) {
				int nx = Mth.floor(x + dx), ny = Mth.floor(y), nz = Mth.floor(z + dz);
				if (!CaveSight.open(m, nx, ny, nz)) {
					if (CaveSight.lava(m, nx, ny, nz)) {
						sinkAhead(cv, m, nx, ny, nz, vx, vy, vz);
						return;
					}
					dx = dz = vx = vz = 0; // against a wall: down along it
				}
				x += dx;
				y += dy;
				z += dz;
				nx = Mth.floor(x);
				ny = Mth.floor(y);
				nz = Mth.floor(z);
				if (ny < m.minY || Math.abs(x - x0) > 48 || Math.abs(z - z0) > 48) return;
				if (CaveSight.open(m, nx, ny, nz)) continue;
				if (CaveSight.lava(m, nx, ny, nz)) sinkAhead(cv, m, nx, ny, nz, vx, vy, vz);
				return;
			}
			if (glides) continue;
			vx *= 0.91;
			vy = (vy - 0.08) * 0.98;
			vz *= 0.91;
		}
	}

	/** They come down in the lava at this block, this fast. Lava halves their speed every tick, so they sink twice that far. */
	private static void sinkAhead(CaveView cv, CaveMap m, int x, int y, int z, double vx, double vy, double vz) {
		int deep = Math.min(10, 2 + (int) Math.ceil(-2 * vy));
		long now = AntiEsp.tickNumber();
		if (cv.sinkX == x && cv.sinkY == y && cv.sinkZ == z && deep <= cv.sinkDeep && now - cv.sinkTick < 10) return;
		cv.sinkX = x;
		cv.sinkY = y;
		cv.sinkZ = z;
		cv.sinkDeep = deep;
		cv.sinkTick = now;
		double ax = Math.max(-8, Math.min(8, 2 * vx)), az = Math.max(-8, Math.min(8, 2 * vz)), len = ax * ax + az * az;
		int x0 = Mth.floor(x + Math.min(0, ax)) - FALL_WIDE, x1 = Mth.floor(x + Math.max(0, ax)) + FALL_WIDE;
		int z0 = Mth.floor(z + Math.min(0, az)) - FALL_WIDE, z1 = Mth.floor(z + Math.max(0, az)) + FALL_WIDE;
		int y0 = Math.max(y - deep, m.minY), y1 = Math.min(y + 1, m.maxY);
		for (int sx = x0 >> 4; sx <= x1 >> 4; sx++) {
			for (int sz = z0 >> 4; sz <= z1 >> 4; sz++) {
				if (m.chunk(sx, sz) == null) continue;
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
								if (!CaveSight.lava(m, bx, by, bz)) continue;
								Bits.set(bits, Bits.index(bx, by, bz));
								any = true;
							}
						}
					}
					if (any) markShown(cv, m, SectionPos.asLong(sx, sy, sz), bits);
				}
			}
		}
	}

	/** Blocks within caveRevealDistance of the eye are always real (LAVA_REVEAL while in lava). */
	private static void near(ServerPlayer p, CaveView cv, CaveMap m, Vec3 eye) {
		int r = AntiEsp.config.caveRevealDistance;
		if (inLava(p)) r = Math.max(r, LAVA_REVEAL);
		if (r <= 0) {
			cv.nearDone = false; // out of lava: next time in, reveal again (what was shown may be hidden by then)
			return;
		}
		int ex = Mth.floor(eye.x), ey = Mth.floor(eye.y), ez = Mth.floor(eye.z);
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
					if (any) markShown(cv, m, SectionPos.asLong(sx, sy, sz), bits);
				}
			}
		}
	}

	/** Caves got turned off for this player (spectator, bypass, config): send real chunks again. */
	/** Spectator: sends the covered chunks again for real, nearest first. */
	private static void uncoverAll(ServerPlayer p, CaveView cv, int limit) {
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
			if (!any) drop.add(e.getLongKey());
			else resend.add(e.getLongKey());
		}
		for (int i = 0; i < drop.size(); i++) cv.covered.remove(drop.getLong(i));
		if (resend.size() > limit) {
			int pcx = p.chunkPosition().x, pcz = p.chunkPosition().z;
			long[] arr = resend.toLongArray();
			it.unimi.dsi.fastutil.longs.LongArrays.quickSort(arr, (a, b) -> Integer.compare(
					Math.max(Math.abs(ChunkPos.getX(a) - pcx), Math.abs(ChunkPos.getZ(a) - pcz)),
					Math.max(Math.abs(ChunkPos.getX(b) - pcx), Math.abs(ChunkPos.getZ(b) - pcz))));
			resend = LongArrayList.wrap(arr, limit);
		}
		for (int i = 0; i < resend.size(); i++) {
			long key = resend.getLong(i);
			LevelChunk c = p.serverLevel().getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
			if (c == null) {
				cv.covered.remove(key);
				continue;
			}
			AntiEsp.resendChunk(p, c);
			resentChunks++;
			cv.covered.remove(key);
		}
	}

	// ---------------------------------------------------------------- sending

	/** Sends the queued reveals: block changes (plus light where it matters), or the whole chunk again if it's a lot. */
	static void flush(ServerPlayer p, ViewerState v, CaveView cv) {
		if (cv.pending.isEmpty()) return;
		ServerLevel level = p.serverLevel();
		int minSection = level.getMinSection();
		// Copy out first: fastutil map entries are views and go blank once the map is cleared.
		int size = cv.pending.size();
		long[] keys = new long[size];
		long[][][] values = new long[size][][];
		int[] counts = new int[size];
		int j = 0;
		for (Long2ObjectMap.Entry<long[][]> en : cv.pending.long2ObjectEntrySet()) {
			keys[j] = en.getLongKey();
			values[j] = en.getValue();
			counts[j] = cv.pendingCount.get(keys[j]);
			j++;
		}
		cv.pending.clear();
		cv.pendingCount.clear();
		for (int e = 0; e < size; e++) {
			long key = keys[e];
			long[][] bits = values[e];
			int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
			LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
			if (chunk == null || !cv.covered.containsKey(key)) continue;
			if (counts[e] > RESEND_OVER) {
				AntiEsp.resendChunk(p, chunk);
				resentChunks++;
				continue;
			}
			boolean kept = cv.kept.contains(key);
			LevelChunkSection[] sections = chunk.getSections();
			BitSet light = null;
			List<Packet<?>> extra = new ArrayList<>();
			for (int s = 0; s < bits.length; s++) {
				long[] b = bits[s];
				if (b == null) continue;
				int n = Bits.count(b);
				short[] where = new short[n];
				BlockState[] states = new BlockState[n];
				int k = 0;
				LevelChunkSection sec = sections[s];
				int y0 = (minSection + s) << 4;
				BlockState fill = fill(level, y0);
				for (int w = 0; w < Bits.WORDS; w++) {
					long word = b[w];
					while (word != 0) {
						int i = w << 6 | Long.numberOfTrailingZeros(word);
						word &= word - 1;
						int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
						BlockState real = sec.getBlockState(x, y, z);
						BlockPos pos = new BlockPos((cx << 4) + x, y0 + y, (cz << 4) + z);
						BlockState send = AntiEsp.revealState(p, v, pos, real);
						// Plain rock that's the same as the fill they got: nothing to send.
						if (send == fill && !real.hasBlockEntity() && !kept) continue;
						where[k] = (short) (x << 8 | z << 4 | y);
						states[k++] = send;
						if (send == real && real.hasBlockEntity()) {
							BlockEntity be = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
							if (be != null) {
								Packet<?> up = be.getUpdatePacket();
								if (up != null) extra.add(up);
							}
						}
						// Light only where a light source lights it (the base's glowstone was left out of the light data).
						// Plain dark caves and daylight the client works out itself when the block changes.
						if (real.getLightEmission() > 0
								|| (!real.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO) && level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos) > 0)) {
							if (light == null) light = new BitSet();
							light.set(s, s + 3); // light sections are offset by one, plus the ones above and below
						}
					}
				}
				if (k > 0) PacketFilter.sendUnfiltered(p, sectionPacket(SectionPos.of(cx, minSection + s, cz), where, states, k));
			}
			for (Packet<?> x : extra) PacketFilter.sendUnfiltered(p, x);
			if (light != null) {
				ClientboundLightUpdatePacket lp = new ClientboundLightUpdatePacket(chunk.getPos(), level.getLightEngine(), light, light);
				long[][] cov = cv.covered.get(key);
				if (cov != null) maskLight(lp.getLightData(), cov);
				PacketFilter.sendUnfiltered(p, lp);
			}
		}
	}

	/** A section block-change packet with exactly these states. */
	public static ClientboundSectionBlocksUpdatePacket sectionPacket(SectionPos section, short[] where, BlockState[] states, int n) {
		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(16 + n * 4));
		try {
			buf.writeLong(section.asLong());
			buf.writeVarInt(n);
			for (int i = 0; i < n; i++) buf.writeVarLong((long) Block.getId(states[i]) << 12 | where[i]);
			return ClientboundSectionBlocksUpdatePacket.STREAM_CODEC.decode(buf);
		} finally {
			buf.release();
		}
	}

	// ---------------------------------------------------------------- light

	/** Chunk packets are made per player, so they're edited in place. */
	public static void maskChunkLight(ServerPlayer viewer, ClientboundLevelChunkWithLightPacket p) {
		CaveView cv = AntiEsp.view(viewer).caves;
		if (cv.covered.isEmpty()) return;
		long[][] c = cv.covered.get(ChunkPos.asLong(p.getX(), p.getZ()));
		if (c != null) maskLight(p.getLightData(), c);
	}

	/** Light updates are shared between players: copied before editing. */
	public static Packet<?> maskLight(ServerPlayer viewer, ClientboundLightUpdatePacket p) {
		CaveView cv = AntiEsp.view(viewer).caves;
		if (cv.covered.isEmpty()) return p;
		long[][] c = cv.covered.get(ChunkPos.asLong(p.getX(), p.getZ()));
		if (c == null || !touches(p.getLightData(), c)) return p;
		FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
		ClientboundLightUpdatePacket copy;
		try {
			ClientboundLightUpdatePacket.STREAM_CODEC.encode(buf, p);
			copy = ClientboundLightUpdatePacket.STREAM_CODEC.decode(buf);
		} finally {
			buf.release();
		}
		maskLight(copy.getLightData(), c);
		return copy;
	}

	private static boolean touches(ClientboundLightUpdatePacketData d, long[][] covered) {
		return touches(d.getSkyYMask(), covered) || touches(d.getBlockYMask(), covered);
	}

	private static boolean touches(BitSet mask, long[][] covered) {
		for (int li = mask.nextSetBit(0); li >= 0; li = mask.nextSetBit(li + 1)) {
			int s = li - 1;
			if (s >= 0 && s < covered.length && covered[s] != null) return true;
		}
		return false;
	}

	static void maskLight(ClientboundLightUpdatePacketData d, long[][] covered) {
		maskLayer(d.getSkyYMask(), d.getSkyUpdates(), covered);
		maskLayer(d.getBlockYMask(), d.getBlockUpdates(), covered);
	}

	/** Covered blocks get light 0 (what solid ground has). Light section i is chunk section i-1. */
	private static void maskLayer(BitSet mask, List<byte[]> data, long[][] covered) {
		int k = 0;
		for (int li = mask.nextSetBit(0); li >= 0; li = mask.nextSetBit(li + 1), k++) {
			int s = li - 1;
			if (s < 0 || s >= covered.length || covered[s] == null || k >= data.size()) continue;
			byte[] arr = data.get(k);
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

	static String summary(List<ServerPlayer> players) {
		int chunks = 0;
		for (CaveMap m : MAPS.values()) chunks += m.chunks.size();
		long seen = 0;
		for (ServerPlayer p : players) seen += AntiEsp.view(p).caves.shownCount;
		return String.format(java.util.Locale.ROOT,
				"%d chunks mapped (%.3f ms each), %d hidden blocks seen by players now, %d blocks revealed, %d chunks re-sent; "
						+ "sight: %d looks (%d close, %d far), %d blocks checked, %d lines (%.1f blocks each), %.1fk units (close %.1fk, far full %.1fk, "
						+ "far onward %.1fk, entrances %.1fk, margin %.1fk, fine %.1fk in %d, long-range lines %.1fk in %d casts, %d found around where they landed, back %.1fk spread %.1fk, aim %.1fk, misses %.1fk), %d aimed at, %d sent ahead, %.1f ms total; memory %.0f KB",
				chunks, classified == 0 ? 0 : classifyNanos / (double) classified / 1e6, seen, revealedBlocks, resentChunks,
				CaveSight.looks, CaveSight.nearStarts, CaveSight.farStarts, CaveSight.cells, CaveSight.rays,
				CaveSight.rays == 0 ? 0 : CaveSight.steps / (double) CaveSight.rays, sightUnits() / 1e3, CaveSight.nearUnits / 1e3,
				CaveSight.farUnits / 1e3, CaveSight.onwardUnits / 1e3, CaveSight.entryUnits / 1e3, CaveSight.marginUnits / 1e3, CaveSight.fineUnits / 1e3, CaveSight.fineStarts, CaveSight.rayUnits / 1e3, CaveSight.rayCasts, CaveSight.spreadShown, CaveSight.backUnits / 1e3, CaveSight.spreadUnits / 1e3, CaveSight.aimUnits / 1e3, CaveSight.missUnits / 1e3, aimedAtBlocks, aheadBlocks, CaveSight.nanos / 1e6, memoryBytes(players) / 1024.0);
	}
}
