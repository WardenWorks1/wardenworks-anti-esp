package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.Nullable;

/** What one player was sent of the hidden caves, and what of them they've actually seen. */
final class CaveView {
	/**
	 * Per sent chunk, per section: blocks this player got as fill. null = none, Bits.FULL = all. A section's bits are never
	 * changed in place, a new array takes their place. (The anti-cheat reads this and `pending`.)
	 */
	final Long2ObjectOpenHashMap<long[][]> covered = new Long2ObjectOpenHashMap<>();
	/** Chunks where a covered block isn't fill for this player but what was there before it opened (see Caves.keepCovered). */
	final LongOpenHashSet kept = new LongOpenHashSet();
	/** Per chunk, per section: blocks to send for real, nearest chunks first (see Caves.flush). */
	final Long2ObjectOpenHashMap<long[][]> pending = new Long2ObjectOpenHashMap<>();
	final Long2IntOpenHashMap pendingCount = new Long2IntOpenHashMap();

	/** Hidden blocks this player has seen (so they get them for real), per section. The look threads read it. */
	ConcurrentHashMap<Long, long[]> shown = new ConcurrentHashMap<>();
	int shownCount;
	/** Goes up when something shown is taken back: a look that was asked before may have counted on it. */
	int taken;

	/** The look they're waiting for. */
	@Nullable Look look;
	/** Where and when the last one was asked, and whether it was a fine one. */
	double lookX, lookY, lookZ;
	long lookTick;
	boolean looked, lookFine;
	/** How many blocks the last one found that they didn't have yet. */
	int found;
	/** Time (ns) their looks may still take: some comes in every tick, looks take theirs out of it. */
	long credit;
	/** There was something hidden in sight at the last look. */
	boolean cave;
	/** Something changed that may bring more into sight: look again. */
	boolean lookAgain;
	/** They dug into a cave: a quick look this same tick. */
	boolean lookNow;
	/** Chunks the last look ran into that weren't known: when one of them is sent, look again. */
	LongOpenHashSet blind = new LongOpenHashSet();
	/** Where the eye was last tick, and for how many ticks it has hardly moved. */
	double eyeX, eyeY, eyeZ;
	int still;

	/** Blocks known to be in this player's sight (they aimed at them, or broke them): the next look counts them in. */
	final LongArrayList confirmed = new LongArrayList();
	/** Blocks this player broke in the last few ticks, and when: theirs, so in their sight whatever the lines say. */
	final Long2LongOpenHashMap broke = new Long2LongOpenHashMap();

	@Nullable UUID world;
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
	final Long2LongOpenHashMap instantBroke = new Long2LongOpenHashMap();

	/** Still working out what this player can see. */
	boolean busy() {
		return !looked || lookAgain || look != null;
	}

	void resetRegion() {
		shown = new ConcurrentHashMap<>();
		shownCount = 0;
		if (look != null) look.drop();
		look = null;
		looked = false;
		lookFine = false;
		lookAgain = false;
		lookNow = false;
		cave = false;
		still = 0;
		blind = new LongOpenHashSet();
		confirmed.clear();
		broke.clear();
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
