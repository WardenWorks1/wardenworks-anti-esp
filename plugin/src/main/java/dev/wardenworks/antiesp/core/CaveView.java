package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import org.jetbrains.annotations.Nullable;

/** What one player was sent of the hidden caves, and what of them they've actually seen. */
final class CaveView {
	/** Per sent chunk, per section: blocks this player got as fill. null = none, Bits.FULL = all. */
	final Long2ObjectOpenHashMap<long[][]> covered = new Long2ObjectOpenHashMap<>();
	/** Chunks where a covered block isn't fill for this player but what was there before it opened (see Caves.keepCovered). */
	final it.unimi.dsi.fastutil.longs.LongOpenHashSet kept = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	/** Hidden blocks this player has seen (so they get them for real), per section. */
	Long2ObjectOpenHashMap<long[]> shown = new Long2ObjectOpenHashMap<>();
	int shownCount;

	/** Close by: looked at again every time the eye moves to another block. */
	final CaveSight.Pass near = new CaveSight.Pass(true);
	/** Further out: looked at in the background, a bit every tick. */
	final CaveSight.Pass far = new CaveSight.Pass(false);
	/** Standing still: a finer look close by, for blocks only a sliver of is in sight (done once per spot). */
	final CaveSight.Pass fine = new CaveSight.Pass(false);
	/** Long range: lines from the eye out to their view distance. */
	final CaveSight.Rays rays = new CaveSight.Rays(false);
	/** Every tick: a few lines where they're looking right now (see CaveSight.aim()), and the look they were cast for. */
	final CaveSight.Rays aim = new CaveSight.Rays(true);
	double aimLx, aimLy, aimLz;
	/** Ticks since the close look was last started (how long the player has been standing still). */
	int stillTicks;
	/** Where the eye was last tick. */
	double eyeX, eyeY, eyeZ;
	/** Blocks that just opened up where this player can see (dug out, exploded): looked at from next tick on. */
	final LongArrayList opened = new LongArrayList();
	/** Blocks known to be in this player's sight (they aimed at them): the next look goes on from them. */
	final LongArrayList confirmed = new LongArrayList();
	/** Blocks this player broke in the last few ticks, and when: theirs, so in their sight whatever the lines say. */
	final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap broke = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	/** Something nearby changed (cave entrances, lots of blocks): look again from scratch. */
	boolean lookAgain;
	/** Something changed while the far look was running: do a full one once it's done. */
	boolean farStale;
	/** Where the last full far look started. */
	double fullX, fullY, fullZ;
	/** Chunks a look ran into before they were loaded: when one gets sent, look again. */
	final it.unimi.dsi.fastutil.longs.LongOpenHashSet blind = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

	/** Per chunk, per section: blocks to send for real at the end of the tick. */
	final Long2ObjectOpenHashMap<long[][]> pending = new Long2ObjectOpenHashMap<>();
	final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap pendingCount = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();

	@Nullable java.util.UUID world;
	/** Where `shown` was started from (it's dropped when the player goes far away, to keep it small). */
	double originX, originY, originZ;
	boolean started;
	int nearX, nearY, nearZ, nearR;
	boolean nearDone;
	/** Where they were last tick (how fast they fall), and the lava that was sent ahead of a fall (see Caves.fallAhead). */
	double fallX, fallY, fallZ;
	long fallTick;
	int sinkX, sinkY, sinkZ, sinkDeep;
	long sinkTick;
	/** Something close by was found this tick: send it now. Otherwise reveals wait for the far look (or FLUSH_EVERY). */
	boolean urgent;
	int sinceFlush;
	/** Breaks looked at right away this tick (a few at most: very fast mining waits for the end of the tick). */
	long breakTick = -1;
	int breakLooks;
	/** Sight work done for this player (stats). */
	long units;

	/** The block they're digging (one that takes a while) and the tick they started. Caves.NONE = none. */
	long digPos = Caves.NONE, digTick;
	/** The block whose surroundings were sent ahead of its break, and when. Caves.NONE = none waiting. */
	long aheadPos = Caves.NONE, aheadTick;
	/** Sends ahead left (see Caves.digStarted). One is used per send and comes back when the block breaks. */
	double aheadTries = Caves.AHEAD_TRIES;
	long aheadRefill;
	/** The tick they last started breaking a block that breaks at once (a tool that fast). */
	long instantTick = -1;
	/** Blocks they broke at once, and when: what's behind the blocks they opened up is sent next tick. */
	final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap instantBroke = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();

	/** Still working out what this player can see. */
	boolean busy() {
		return near.active || far.active;
	}

	/** Hardly moved since last tick. */
	boolean resting(Vec eye) {
		double dx = eye.x - eyeX, dy = eye.y - eyeY, dz = eye.z - eyeZ;
		return dx * dx + dy * dy + dz * dz < 0.01 * 0.01;
	}

	void resetRegion() {
		shown = new Long2ObjectOpenHashMap<>();
		shownCount = 0;
		near.stop();
		far.stop();
		fine.stop();
		rays.stop();
		aim.stop();
		stillTicks = 0;
		opened.clear();
		confirmed.clear();
		broke.clear();
		lookAgain = false;
		farStale = false;
		blind.clear();
		started = false;
		nearDone = false;
	}

	void reset() {
		resetRegion();
		covered.clear();
		kept.clear();
		pending.clear();
		pendingCount.clear();
		world = null;
		digPos = Caves.NONE;
		aheadPos = Caves.NONE;
		instantBroke.clear();
	}
}
