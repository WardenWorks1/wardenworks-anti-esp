package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.los.LineOfSight;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.PriorityQueue;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

/** Everything Anti-ESP remembers about one player: what they can see and what is hidden from them. */
public final class ViewerState {
	/** What we decided about one entity for this player. */
	public static final class Pair {
		final int id;
		/** The entity itself: a player who respawns keeps their id, but it's a new one. */
		final net.minecraft.world.entity.Entity of;
		boolean visible;
		long lastSeen;
		long nextCheck;
		int epoch;
		boolean dead;
		// Last line-of-sight answer, reused while nothing moved and no blocks changed.
		long sig;
		long checkedAt = Long.MIN_VALUE / 2;
		boolean lastResult;
		int looks, lastFine;
		/** A dropped item: last asked if it's in the air they're in, from where to where, and the answer. */
		long airAt = Long.MIN_VALUE / 2, airFrom, airTo;
		boolean airYes;

		Pair(net.minecraft.world.entity.Entity of) {
			this.of = of;
			this.id = of.getId();
		}
	}

	/** A block (chest, spawner...) this player was sent as something else. */
	public static final class Hidden {
		final long pos;
		final long chunk;
		long nextCheck;
		boolean dead;
		long sig;
		long checkedAt = Long.MIN_VALUE / 2;
		/** Last asked if it touches the air they're in, and from which block. */
		long airAt = Long.MIN_VALUE / 2, airFrom;

		Hidden(long pos, long chunk) {
			this.pos = pos;
			this.chunk = chunk;
		}
	}

	final Int2ObjectOpenHashMap<Pair> pairs = new Int2ObjectOpenHashMap<>();
	final PriorityQueue<Pair> pairQueue = new PriorityQueue<>((a, b) -> Long.compare(a.nextCheck, b.nextCheck));
	int hiddenEntities;
	/** Things we don't check on their own that are hidden with what they ride. */
	final it.unimi.dsi.fastutil.ints.IntOpenHashSet hiddenRiders = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
	/** Entities whose block breaking cracks this player was sent (and not yet told to take off). */
	public final it.unimi.dsi.fastutil.ints.IntOpenHashSet cracks = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();

	final Long2ObjectOpenHashMap<Hidden> hiddenBlocks = new Long2ObjectOpenHashMap<>();
	final Long2ObjectOpenHashMap<LongOpenHashSet> blocksByChunk = new Long2ObjectOpenHashMap<>();
	final PriorityQueue<Hidden> blockQueue = new PriorityQueue<>((a, b) -> Long.compare(a.nextCheck, b.nextCheck));

	/** Goes up when the player jumps far (teleport, respawn), so hidden things get re-checked right away. */
	int epoch;
	int blockEpoch;
	double anchorX, anchorY, anchorZ;
	boolean anchored;

	boolean bypass;
	long bypassCheckAt = Long.MIN_VALUE;

	/** Chests etc. that came into view this tick, per section: sent together at the end of the tick. */
	final Long2ObjectOpenHashMap<it.unimi.dsi.fastutil.shorts.Short2ObjectLinkedOpenHashMap<net.minecraft.world.level.block.state.BlockState>> shownBlocks = new Long2ObjectOpenHashMap<>();
	/** Their block entity data, sent right after the blocks. */
	final java.util.ArrayList<net.minecraft.network.protocol.Packet<?>> shownExtras = new java.util.ArrayList<>();

	/** Packets Anti-ESP sent this player itself (reveals, light, chunks sent again). */
	public long ownPackets;

	/** Saw everything last tick (spectator or bypass). When that ends, everything gets hidden again. */
	boolean wasExempt;
	/** Chunks to send again (nearest first) after spectator ended, and how far along that is. */
	long @Nullable [] rehide;
	int rehideNext;
	long rehideFrom;
	/** Chunks sent with something hidden before the config changed: sent again even when nothing in them is hidden now. */
	final LongOpenHashSet redo = new LongOpenHashSet();

	final LineOfSight.Origins origins = new LineOfSight.Origins();

	/**
	 * How far this player moved in a tick, from where they were each tick: the game sets a player's "old position" to
	 * the new one before we get to look at it.
	 */
	double moveX, moveY, moveZ;
	private double lastX, lastY, lastZ;
	private boolean followed, still;
	/** Players and mobs that were hidden from this player and just got shown again. */
	final java.util.ArrayList<net.minecraft.world.entity.Entity> shownAgain = new java.util.ArrayList<>();

	/** Once a tick. Returns true when they were moved somewhere else (pearl, teleport), not just moving. */
	boolean follow(double x, double y, double z) {
		double dx = x - lastX, dy = y - lastY, dz = z - lastZ, d2 = dx * dx + dy * dy + dz * dz;
		boolean first = !followed, jumped = false;
		followed = true;
		lastX = x;
		lastY = y;
		lastZ = z;
		if (first || d2 > 5 * 5) {
			// Nothing moves this fast. Unless they were fast already: then it's two ticks at once, after a gap.
			jumped = !first;
			if (first || moveX * moveX + moveY * moveY + moveZ * moveZ < 1.5 * 1.5) moveX = moveY = moveZ = 0;
			return jumped;
		}
		boolean none = d2 < 1e-6;
		if (none && !still) {
			still = true; // one tick without news from them isn't standing still yet
			return false;
		}
		still = none;
		moveX = dx;
		moveY = dy;
		moveZ = dz;
		return false;
	}

	/** Checks a hidden one now, not when its turn comes. */
	void checkNow(int id, long tick) {
		Pair p = pairs.get(id);
		if (p == null || p.visible || p.nextCheck <= tick) return;
		pairQueue.remove(p);
		schedule(p, tick);
	}

	/** Hidden caves: what this player got as fill, and the air they're in. */
	final CaveView caves = new CaveView();

	public int hiddenEntityCount() {
		return hiddenEntities;
	}

	public int trackedEntityCount() {
		return pairs.size();
	}

	public int hiddenBlockCount() {
		return hiddenBlocks.size();
	}

	public boolean bypass() {
		return bypass;
	}

	public boolean isEntityHidden(int id) {
		if (hiddenEntities == 0) return false;
		Pair p = pairs.get(id);
		return p != null && !p.visible;
	}

	/** True only when we know the entity is visible right now. */
	public boolean isEntityVisible(int id) {
		Pair p = pairs.get(id);
		return p != null && p.visible;
	}

	public boolean isBlockHidden(long pos) {
		return !hiddenBlocks.isEmpty() && hiddenBlocks.containsKey(pos);
	}

	public boolean isBlockHidden(BlockPos pos) {
		return isBlockHidden(pos.asLong());
	}

	Pair newPair(net.minecraft.world.entity.Entity of) {
		Pair p = new Pair(of);
		p.visible = true;
		pairs.put(p.id, p);
		return p;
	}

	void setVisible(Pair p, boolean visible) {
		if (p.visible == visible) return;
		p.visible = visible;
		hiddenEntities += visible ? -1 : 1;
		if (visible) shownAgain.add(p.of);
	}

	void removePair(Pair p) {
		if (pairs.remove(p.id) != null && !p.visible) hiddenEntities--;
		p.dead = true;
	}

	void schedule(Pair p, long at) {
		p.nextCheck = at;
		pairQueue.add(p);
	}

	void addBlock(long pos, long chunk, long nextCheck) {
		Hidden old = hiddenBlocks.get(pos);
		if (old != null) old.dead = true;
		Hidden h = new Hidden(pos, chunk);
		h.nextCheck = nextCheck;
		hiddenBlocks.put(pos, h);
		blocksByChunk.computeIfAbsent(chunk, k -> new LongOpenHashSet()).add(pos);
		blockQueue.add(h);
	}

	void removeBlock(long pos) {
		Hidden h = hiddenBlocks.remove(pos);
		if (h == null) return;
		h.dead = true;
		LongOpenHashSet set = blocksByChunk.get(h.chunk);
		if (set != null) {
			set.remove(pos);
			if (set.isEmpty()) blocksByChunk.remove(h.chunk);
		}
	}

	void clearChunk(long chunk) {
		LongOpenHashSet set = blocksByChunk.remove(chunk);
		if (set == null) return;
		for (long pos : set) {
			Hidden h = hiddenBlocks.remove(pos);
			if (h != null) h.dead = true;
		}
	}

	/** What gets hidden changed: every chunk with something hidden in it is worked out and sent again. */
	void redoHiding() {
		redo.addAll(blocksByChunk.keySet());
		for (var e : caves.covered.long2ObjectEntrySet()) {
			for (long[] b : e.getValue()) {
				if (b == null) continue;
				redo.add(e.getLongKey());
				break;
			}
		}
	}

	boolean hidesAnything() {
		return hiddenEntities > 0 || !hiddenBlocks.isEmpty() || !caves.covered.isEmpty();
	}

	/** Forget everything (respawn, new world, login). */
	void reset() {
		for (Pair p : pairs.values()) p.dead = true;
		pairs.clear();
		pairQueue.clear();
		hiddenEntities = 0;
		hiddenRiders.clear();
		cracks.clear();
		redo.clear();
		hiddenBlocks.clear();
		blocksByChunk.clear();
		blockQueue.clear();
		anchored = false;
		rehide = null;
		shownBlocks.clear();
		shownExtras.clear();
		caves.reset();
		shownAgain.clear();
		followed = false;
		moveX = moveY = moveZ = 0;
		epoch++;
		origins.tick = Long.MIN_VALUE;
	}

	/** Bumps the epoch when the player moved far since last time. */
	void checkJump(double x, double y, double z) {
		double dx = x - anchorX, dy = y - anchorY, dz = z - anchorZ;
		if (!anchored || dx * dx + dy * dy + dz * dz > 16.0) {
			anchorX = x;
			anchorY = y;
			anchorZ = z;
			if (anchored) epoch++;
			anchored = true;
		}
	}
}
