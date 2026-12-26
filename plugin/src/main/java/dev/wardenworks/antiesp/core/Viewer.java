package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import dev.wardenworks.antiesp.los.LineOfSight;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/**
 * Everything Anti-ESP remembers about one player.
 *
 * Two threads touch it. The network thread (PacketEvents) reads `net` to drop packets about entities the player
 * mustn't have, and puts block packets on `queue`. Everything else belongs to the player's tick, which runs under
 * AntiEsp.LOCK (the main thread on Paper and Spigot, the player's region thread on Folia).
 */
public final class Viewer {
	static final byte VISIBLE = 1, HIDDEN = 2, PENDING = 3;

	/** Marks the point in `queue` where the client switched worlds (everything before it is for the old one). */
	static final Object RESET = new Object();

	/** The network thread saw a hideable entity it has no answer for: decide, and resend it if it's in sight. */
	record Request(int id, @Nullable UUID uuid, boolean shown, @Nullable Queue<Object> held, com.github.retrooper.packetevents.util.@Nullable Vector3d at) {
	}

	/** Something blew up here: the packet it came in, and the sound it makes. */
	record Explosion(com.github.retrooper.packetevents.util.Vector3d at, com.github.retrooper.packetevents.protocol.sound.@Nullable Sound sound, Object packet) {
	}

	/** Particles from this spot, as the packet they came in. */
	record Particles(int x, int y, int z, Object packet) {
	}

	/** A held spawn of something the server has no entity for: sent on after `at`, unless it's gone by then. */
	record Unknown(int id, Queue<Object> held, long at) {
	}

	/** A sound tied to an entity the client doesn't have (goat horn, riptide). */
	record EntitySound(com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntitySoundEffect sound) {
	}

	/** Someone hidden picked something up. */
	record Pickup(int collector, boolean orb) {
	}

	/**
	 * A chunk, and what the network thread worked out about it: the see-through blocks per section, and the blocks we hide
	 * (chests and the like: s << 44 | place << 32 | id).
	 */
	record ChunkIn(com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData chunk, long[][] see, it.unimi.dsi.fastutil.longs.LongArrayList hide) {
	}

	/** Entities the client was told to forget. */
	record Destroyed(int[] ids) {
	}

	final UUID uuid;
	volatile @Nullable User user;
	volatile @Nullable Player player;

	// ---------------------------------------------------------------- shared with the network thread

	/** Block packets (and markers) waiting for the player's tick, in the order the server sent them. */
	final ConcurrentLinkedQueue<Object> queue = new ConcurrentLinkedQueue<>();
	/** Per entity id: VISIBLE, HIDDEN or PENDING. Missing = not hideable or not known: sent as is. */
	final ConcurrentHashMap<Integer, Byte> net = new ConcurrentHashMap<>();
	/** The HIDDEN and PENDING ones of `net`: every packet about them is dropped. */
	final Set<Integer> blocked = ConcurrentHashMap.newKeySet();
	/** The packets of PENDING entities (spawn first), in case they have to go out after all. */
	final ConcurrentHashMap<Integer, Queue<Object>> held = new ConcurrentHashMap<>();
	/** Locator bar: what kind of position the client last got per player (see PacketHandler.waypoint). */
	final ConcurrentHashMap<UUID, Integer> waypoints = new ConcurrentHashMap<>();
	/** They have hidden caves, so particles have to be checked. */
	volatile boolean hasCovered;
	/** Player entities this client knows of (for health and the locator bar). */
	final Set<Integer> playerIds = ConcurrentHashMap.newKeySet();
	final ConcurrentHashMap<UUID, Integer> idOfUuid = new ConcurrentHashMap<>();
	/** Entities being sent again on purpose (hide + show): the "remove" that comes with it is dropped. Value: until when. */
	final ConcurrentHashMap<Integer, Long> retrack = new ConcurrentHashMap<>();
	final ConcurrentHashMap<UUID, Long> retrackInfo = new ConcurrentHashMap<>();
	/** Experience orbs this client knows of (they sound different when picked up). */
	final Set<Integer> orbs = ConcurrentHashMap.newKeySet();
	volatile boolean exemptNow;
	volatile int selfId = -1;
	volatile double eyeX, eyeY, eyeZ;
	volatile @Nullable UUID eyeWorld;
	/** Entities that may get the exact locator bar position (known to be in sight). */
	final Set<UUID> shownUuids = ConcurrentHashMap.newKeySet();

	/** Blocks packets taken off `queue` but not handled yet (the player is between worlds). Tick only. */
	final java.util.ArrayDeque<Object> backlog = new java.util.ArrayDeque<>();
	/** Held spawns with no entity behind them (another plugin's packet-only NPC, say). Tick only. */
	final ArrayList<Unknown> unknown = new ArrayList<>();
	/** An entity whose surroundings aren't known yet, and since when it's waiting. */
	record Waiting(Request request, long since) {
	}

	/** Spawns held until the chunks up to them are known (just after joining, dying, a teleport). Tick only. */
	final ArrayList<Waiting> waiting = new ArrayList<>();
	/** Entities whose block breaking cracks this player was sent (and not yet told to take off). Tick only. */
	final it.unimi.dsi.fastutil.ints.IntOpenHashSet cracks = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
	/** Entities this player was told to forget through Bukkit's hideEntity (shown again when they're done with). */
	final Set<UUID> hiddenUuids = new java.util.HashSet<>();
	/** Riders another plugin showed this player, hidden for now: which plugins (see AntiEsp.takeBack). */
	final java.util.Map<UUID, java.util.List<org.bukkit.plugin.Plugin>> taken = new java.util.HashMap<>();
	/** Of the riders: name tags that follow a player instead of riding them, and when they were last seen doing that. */
	final java.util.Map<UUID, Long> tags = new java.util.HashMap<>();
	/** Riders hidden along with the entity they ride (name tag displays and the like), and that entity. Also in hiddenUuids. */
	final java.util.HashMap<UUID, UUID> riders = new java.util.HashMap<>();

	// ---------------------------------------------------------------- the player's tick only

	/** What we decided about one entity for this player. */
	static final class Pair {
		final int id;
		@Nullable Entity entity;
		boolean visible;
		long lastSeen;
		long nextCheck;
		int epoch;
		boolean dead;
		long sig;
		long checkedAt = Long.MIN_VALUE / 2;
		boolean lastResult;
		int looks, lastFine;
		double lastX, lastY, lastZ;
		long lastTick;
		boolean hasLast;
		/** A dropped item: last asked if it's in the air they're in, from where to where, and the answer. */
		long airAt = Long.MIN_VALUE / 2, airFrom, airTo;
		boolean airYes;

		Pair(int id) {
			this.id = id;
		}
	}

	/** A block (chest, spawner...) this player was sent as something else. */
	static final class Hidden {
		final long pos;
		final long chunk;
		/** What the block really is. */
		int realId;
		long nextCheck;
		boolean dead;
		long sig;
		long checkedAt = Long.MIN_VALUE / 2;
		/** Last asked if it touches the air they're in, and from which block. */
		long airAt = Long.MIN_VALUE / 2, airFrom;

		Hidden(long pos, long chunk, int realId) {
			this.pos = pos;
			this.chunk = chunk;
			this.realId = realId;
		}
	}

	final Int2ObjectOpenHashMap<Pair> pairs = new Int2ObjectOpenHashMap<>();
	final PriorityQueue<Pair> pairQueue = new PriorityQueue<>((a, b) -> Long.compare(a.nextCheck, b.nextCheck));
	int hiddenEntities;

	final Long2ObjectOpenHashMap<Hidden> hiddenBlocks = new Long2ObjectOpenHashMap<>();
	final Long2ObjectOpenHashMap<LongOpenHashSet> blocksByChunk = new Long2ObjectOpenHashMap<>();
	final PriorityQueue<Hidden> blockQueue = new PriorityQueue<>((a, b) -> Long.compare(a.nextCheck, b.nextCheck));

	/** Block entity data held back (hidden chests, covered caves), per chunk, per block: sent when it's shown. */
	final Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<WrapperPlayServerBlockEntityData>> heldTiles = new Long2ObjectOpenHashMap<>();

	/** Chunks this client has, in its current world. */
	final LongOpenHashSet sentChunks = new LongOpenHashSet();
	@Nullable UUID world;

	int epoch;
	int blockEpoch;
	double anchorX, anchorY, anchorZ;
	boolean anchored;

	boolean bypass;
	long bypassCheckAt = Long.MIN_VALUE;

	/** Chests etc. that came into view this tick, per section (section-relative index -> block id). */
	final Long2ObjectOpenHashMap<it.unimi.dsi.fastutil.shorts.Short2IntLinkedOpenHashMap> shownBlocks = new Long2ObjectOpenHashMap<>();
	final ArrayList<PacketWrapper<?>> shownExtras = new ArrayList<>();

	public long ownPackets;
	/** What this player gets, in order, until it's handed to the network thread (see AntiEsp.ship). */
	final ArrayList<Object> out = new ArrayList<>();
	/** There's a chunk in there. */
	boolean outChunk;

	boolean wasExempt;
	long @Nullable [] rehide;
	int rehideNext;
	long rehideFrom;

	final LineOfSight.Origins origins = new LineOfSight.Origins();
	/** How far this player moved in a tick. */
	double moveX, moveY, moveZ;
	private double lastX, lastY, lastZ;
	private boolean followed, still;
	/** The tick they were moved somewhere else (pearl, teleport). */
	long jumpedAt = Long.MIN_VALUE / 2;
	/** Their fishing hook, while there is one. */
	@Nullable Entity hook;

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

	/** Combat: entity id -> tick, for "keep showing someone you're fighting". */
	final Int2LongOpenHashMap hurtBy = new Int2LongOpenHashMap(), hurt = new Int2LongOpenHashMap();

	final CaveView caves = new CaveView();

	Viewer(UUID uuid) {
		this.uuid = uuid;
	}

	public int hiddenEntityCount() {
		return hiddenEntities;
	}

	public int hiddenBlockCount() {
		return hiddenBlocks.size();
	}

	boolean isEntityHidden(int id) {
		if (hiddenEntities == 0) return false;
		Pair p = pairs.get(id);
		return p != null && !p.visible;
	}

	boolean isBlockHidden(long pos) {
		return !hiddenBlocks.isEmpty() && hiddenBlocks.containsKey(pos);
	}

	Pair newPair(int id) {
		Pair p = new Pair(id);
		p.visible = true;
		pairs.put(id, p);
		return p;
	}

	void setVisible(Pair p, boolean visible) {
		if (p.visible == visible) return;
		p.visible = visible;
		hiddenEntities += visible ? -1 : 1;
	}

	void removePair(Pair p) {
		if (pairs.remove(p.id) != null && !p.visible) hiddenEntities--;
		p.dead = true;
	}

	void schedule(Pair p, long at) {
		p.nextCheck = at;
		pairQueue.add(p);
	}

	void addBlock(long pos, long chunk, long nextCheck, int realId) {
		Hidden old = hiddenBlocks.get(pos);
		if (old != null) old.dead = true;
		Hidden h = new Hidden(pos, chunk, realId);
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
		if (set != null) {
			for (long pos : set) {
				Hidden h = hiddenBlocks.remove(pos);
				if (h != null) h.dead = true;
			}
		}
		heldTiles.remove(chunk);
	}

	void holdTile(WrapperPlayServerBlockEntityData te) {
		int x = te.getPosition().getX(), y = te.getPosition().getY(), z = te.getPosition().getZ();
		heldTiles.computeIfAbsent(Keys.chunk(x >> 4, z >> 4), k -> new Long2ObjectOpenHashMap<>()).put(Keys.pos(x, y, z), te);
	}

	@Nullable WrapperPlayServerBlockEntityData takeTile(int x, int y, int z) {
		Long2ObjectOpenHashMap<WrapperPlayServerBlockEntityData> m = heldTiles.get(Keys.chunk(x >> 4, z >> 4));
		return m == null ? null : m.remove(Keys.pos(x, y, z));
	}

	/** Forget the blocks side (new world, respawn, login). Entities are handled on their own. */
	void resetBlocks() {
		hiddenBlocks.clear();
		blocksByChunk.clear();
		blockQueue.clear();
		heldTiles.clear();
		shownBlocks.clear();
		shownExtras.clear();
		rehide = null;
		caves.reset();
		sentChunks.clear();
		world = null;
	}

	void resetEntities() {
		for (Pair p : pairs.values()) p.dead = true;
		pairs.clear();
		pairQueue.clear();
		unknown.clear();
		waiting.clear();
		cracks.clear();
		hiddenEntities = 0;
		anchored = false;
		epoch++;
		origins.tick = Long.MIN_VALUE;
	}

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
