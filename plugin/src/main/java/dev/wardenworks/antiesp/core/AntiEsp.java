package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.Palette;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerAcknowledgeBlockChanges;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockBreakAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateLight;
import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.los.LineOfSight;
import dev.wardenworks.antiesp.world.BlockTable;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

/**
 * The brain of the plugin.
 *
 * Entities: a hideable entity's spawn is held back on the network thread until we know whether the player can see it.
 * Hidden ones are taken away with Bukkit's hideEntity, and given back with showEntity when they come into sight.
 *
 * Blocks: chunk and block packets are held on the network thread and handled at the player's next tick, here.
 * Chests and the like are swapped out until the player can see them, hidden caves are sent as stone (see Caves).
 *
 * Everything in here runs under LOCK.
 */
public final class AntiEsp {
	public static final Object LOCK = new Object();
	public static Logger log = Logger.getLogger("WardenWorks Anti-ESP");
	public static volatile Config config = new Config();
	static @Nullable Plugin plugin;
	private static @Nullable Path configFile;
	/** Turned on once PacketEvents and the block table are ready. Read from the network thread. */
	static volatile boolean started;
	/** /antiesp off: everyone sees everything until /antiesp on or a restart. */
	public static volatile boolean paused;
	/** The locator bar (1.21.6 and up). Older servers never send it, so that part is skipped there. */
	public static boolean locatorBar;

	static long tick;
	private static long worldTickDone = Long.MIN_VALUE;
	private static boolean warned;

	/** Everyone the plugin knows of, by UUID. Made by the network thread when it first sees a player. */
	static final ConcurrentHashMap<UUID, Viewer> VIEWERS = new ConcurrentHashMap<>();
	/** Per world: what it looks like (built from what's sent) and its hidden caves. */
	static final Map<UUID, CaveMap> MAPS = new HashMap<>();
	/** Max health of players by entity id (read by the network thread for the health spoof). */
	public static final ConcurrentHashMap<Integer, Float> MAX_HEALTH = new ConcurrentHashMap<>();

	// Stats for /antiesp status.
	private static final long[] tickNanos = new long[100];
	private static long maxNanos;
	static long checks, skips, flips, reveals, rehides, ownPackets, budgetHits;
	/** A cached sight answer is trusted for at most this long, even if nothing seems to have changed. */
	private static final int MAX_REUSE = 100;
	private static final int REHIDE_PER_TICK = 16;

	private AntiEsp() {
	}

	// ---------------------------------------------------------------- setup

	public static void init(Plugin p, Path file) {
		plugin = p;
		log = p.getLogger();
		configFile = file;
		locatorBar = PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_21_6);
		reload();
		started = true;
	}

	public static void reload() {
		synchronized (LOCK) {
			Config c;
			try {
				c = Config.load(configFile);
			} catch (Exception e) {
				log.severe("[Anti-ESP] Couldn't read " + configFile + ", using defaults: " + e);
				c = new Config();
			}
			config = c;
			Rules.load(c, log);
			for (CaveMap m : MAPS.values()) m.clearAnswers(c.caveOpenDepth);
		}
	}

	public static void stop() {
		started = false;
		synchronized (LOCK) {
			Plugin pl = plugin;
			for (Viewer v : VIEWERS.values()) {
				Player p = v.player;
				if (p == null || pl == null) continue;
				for (UUID u : v.hiddenUuids) {
					Entity e = Bukkit.getEntity(u);
					if (e != null) {
						try {
							p.showEntity(pl, e);
						} catch (Throwable ignored) {
							// Folia: another region. It's gone with the plugin anyway after a restart.
						}
					}
				}
			}
			VIEWERS.clear();
			Teammates.clear();
			MAPS.clear();
		}
	}

	public static boolean active() {
		return started && config.enabled;
	}

	public static long now() {
		return tick;
	}

	static void problem(Throwable t) {
		if (!warned) {
			warned = true;
			log.log(Level.SEVERE, "[Anti-ESP] Something went wrong. Showing everything for this check (fail-open).", t);
		}
	}

	public static Viewer viewer(UUID id) {
		return VIEWERS.computeIfAbsent(id, Viewer::new);
	}

	public static @Nullable Viewer existing(UUID id) {
		return VIEWERS.get(id);
	}

	public static String worldKey(World w) {
		try {
			return w.getKey().toString();
		} catch (Throwable t) {
			return switch (w.getEnvironment()) {
				case NETHER -> "minecraft:the_nether";
				case THE_END -> "minecraft:the_end";
				default -> "minecraft:overworld";
			};
		}
	}

	static boolean listed(List<String> list, CaveMap m) {
		return list.contains(m.worldKey) || list.contains(m.worldName);
	}

	static CaveMap model(World w) {
		CaveMap m = MAPS.get(w.getUID());
		if (m == null) {
			int env = switch (w.getEnvironment()) {
				case NETHER -> -1;
				case THE_END -> 1;
				default -> 0;
			};
			m = new CaveMap(w.getUID(), worldKey(w), w.getName(), env, w.getMinHeight(), w.getMaxHeight() - 1, config.caveOpenDepth);
			MAPS.put(w.getUID(), m);
		}
		return m;
	}

	// ---------------------------------------------------------------- players

	public static void joined(Player p) {
		synchronized (LOCK) {
			Viewer v = viewer(p.getUniqueId());
			v.player = p;
			v.selfId = p.getEntityId();
			MAX_HEALTH.put(p.getEntityId(), maxHealth(p));
		}
	}

	public static void quit(Player p) {
		synchronized (LOCK) {
			Viewer v = VIEWERS.remove(p.getUniqueId());
			if (v != null) {
				CaveMap m = v.world == null ? null : MAPS.get(v.world);
				if (m != null) for (long key : v.sentChunks) m.unwatch(key);
				v.player = null;
			}
			MAX_HEALTH.remove(p.getEntityId());
			// Someone who leaves while hidden from others must be shown to them again, or they'd stay hidden after
			// they come back (Bukkit remembers it by UUID).
			Plugin pl = plugin;
			if (pl == null) return;
			UUID gone = p.getUniqueId();
			for (Viewer o : VIEWERS.values()) {
				if (!o.hiddenUuids.remove(gone)) continue;
				Player op = o.player;
				if (op != null) Platform.runFor(pl, op, () -> {
					try {
						op.showEntity(pl, p);
					} catch (Throwable ignored) {
						// they left too
					}
				});
			}
		}
	}

	static float maxHealth(Player p) {
		try {
			@SuppressWarnings("deprecation")
			double h = p.getMaxHealth();
			return (float) h;
		} catch (Throwable t) {
			return 20.0F;
		}
	}

	/** Spectators, staff with the bypass permission, disabled worlds, /antiesp off. */
	static boolean exempt(Player p, Viewer v) {
		if (paused || !config.enabled) return true;
		if (p.getGameMode() == GameMode.SPECTATOR) return true;
		if (!config.disabledWorlds.isEmpty()) {
			World w = p.getWorld();
			if (config.disabledWorlds.contains(worldKey(w)) || config.disabledWorlds.contains(w.getName())) return true;
		}
		if (tick >= v.bypassCheckAt) {
			v.bypassCheckAt = tick + 100;
			try {
				v.bypass = p.hasPermission(config.bypassPermission);
			} catch (Throwable t) {
				v.bypass = false;
			}
		}
		return v.bypass;
	}

	/** Combat, for "keep showing someone you're fighting". */
	public static void hit(@Nullable Player attacker, int attackerId, @Nullable Player victim, int victimId) {
		synchronized (LOCK) {
			if (victim != null) {
				Viewer v = VIEWERS.get(victim.getUniqueId());
				if (v != null) v.hurtBy.put(attackerId, tick);
			}
			if (attacker != null) {
				Viewer v = VIEWERS.get(attacker.getUniqueId());
				if (v != null) v.hurt.put(victimId, tick);
			}
			if (attacker != null && victim != null) Teammates.hurtEachOther(attacker.getUniqueId(), victim.getUniqueId(), tick);
		}
	}

	// ---------------------------------------------------------------- every tick

	/** Paper and Spigot: one task on the main thread does everyone. */
	public static void tickAll() {
		synchronized (LOCK) {
			tick++;
			if (!started) return;
			long start = System.nanoTime();
			List<Viewer> list = new ArrayList<>();
			for (Viewer v : VIEWERS.values()) {
				Player p = v.player;
				if (p == null) continue;
				if (!p.isOnline()) {
					VIEWERS.remove(v.uuid);
					continue;
				}
				list.add(v);
				publishEye(v, p);
				try {
					drain(v, p);
				} catch (Throwable t) {
					problem(t);
				}
			}
			worldTick(start);
			for (Viewer v : list) viewerTick(v, v.player, start);
			finish(start);
		}
	}

	/** Folia: each player's own task, on their region's thread. */
	public static void tickOne(Player p) {
		synchronized (LOCK) {
			long t = System.nanoTime() / 50_000_000L;
			if (t > tick) tick = t;
			if (!started) return;
			Viewer v = VIEWERS.get(p.getUniqueId());
			if (v == null || v.player == null) return;
			long start = System.nanoTime();
			publishEye(v, p);
			try {
				drain(v, p);
			} catch (Throwable e) {
				problem(e);
			}
			if (worldTickDone != tick) {
				worldTickDone = tick;
				worldTick(start);
			}
			viewerTick(v, p, start);
			finish(start);
		}
	}

	private static void publishEye(Viewer v, Player p) {
		Location eye = p.getEyeLocation();
		v.eyeX = eye.getX();
		v.eyeY = eye.getY();
		v.eyeZ = eye.getZ();
		v.eyeWorld = p.getWorld().getUID();
		v.exemptNow = exempt(p, v);
		if (tick % 20 == 0) MAX_HEALTH.put(p.getEntityId(), maxHealth(p));
	}

	private static void worldTick(long start) {
		if (tick % 200 == 0) for (CaveMap m : MAPS.values()) m.changes.prune(tick - MAX_REUSE - 20);
		if (tick % Teammates.EVERY == 0) {
			List<Viewer> online = new ArrayList<>();
			for (Viewer v : VIEWERS.values()) if (v.player != null && v.eyeWorld != null) online.add(v);
			Teammates.tick(online, tick);
		}
		try {
			Caves.tick();
		} catch (Throwable t) {
			problem(t);
		}
	}

	private static void finish(long start) {
		long took = System.nanoTime() - start;
		tickNanos[(int) Math.floorMod(tick, (long) tickNanos.length)] = took;
		if (took > maxNanos) maxNanos = took;
	}

	private static void viewerTick(Viewer v, Player p, long start) {
		try {
			long budget = (long) (config.tickBudgetMs * 1_000_000);
			boolean ex = v.exemptNow;
			if (ex != v.wasExempt) {
				v.wasExempt = ex;
				if (ex) {
					v.rehide = null;
					showAll(v, p);
				} else {
					startRehide(v, p);
				}
			}
			Location loc = p.getLocation();
			if (v.hasLast) {
				v.moveX = loc.getX() - v.lastX;
				v.moveY = loc.getY() - v.lastY;
				v.moveZ = loc.getZ() - v.lastZ;
			}
			v.lastX = loc.getX();
			v.lastY = loc.getY();
			v.lastZ = loc.getZ();
			v.hasLast = true;
			boolean outOfTime = false;
			CaveMap m = v.world == null ? null : MAPS.get(v.world);
			if (m != null && v.world.equals(p.getWorld().getUID())) {
				outOfTime = entitiesAndBlocks(v, p, m, ex, start, budget);
				flushShown(v, p);
				boolean late = outOfTime || System.nanoTime() - start > budget;
				Caves.tickViewer(v, p, m, ex, late);
				if (v.rehide != null) rehideSome(v, p, late ? 4 : REHIDE_PER_TICK);
			}
			if (outOfTime) budgetHits++;
		} catch (Throwable t) {
			problem(t);
		}
	}

	// ---------------------------------------------------------------- the held packets

	/** Handles this player's held packets, in order. */
	private static void drain(Viewer v, Player p) {
		Object o;
		while ((o = v.queue.poll()) != null) v.backlog.add(o);
		if (v.backlog.isEmpty()) return;
		// Everything before the last world change is for a world the client has left: dropped.
		int last = -1, i = 0;
		for (Object x : v.backlog) {
			if (x == Viewer.RESET) last = i;
			i++;
		}
		if (last >= 0) {
			for (int k = 0; k <= last; k++) {
				// confirmations aren't about a world: still sent, or the client keeps its guessed blocks
				if (v.backlog.poll() instanceof WrapperPlayServerAcknowledgeBlockChanges a) send(v, p, new WrapperPlayServerAcknowledgeBlockChanges(a.getSequence()));
			}
			worldChanged(v, p);
		}
		World w = p.getWorld();
		if (v.world == null) v.world = w.getUID();
		// The server already moved them to another world, but the client hasn't been told yet: wait for that.
		if (!v.world.equals(w.getUID())) return;
		CaveMap m = model(w);
		boolean ex = v.exemptNow;
		while ((o = v.backlog.poll()) != null) {
			try {
				handle(v, p, m, ex, o);
			} catch (Throwable t) {
				problem(t);
				if (o instanceof PacketWrapper<?> pw) send(v, p, pw); // fail-open: send it as it came
			}
		}
	}

	private static void worldChanged(Viewer v, Player p) {
		CaveMap old = v.world == null ? null : MAPS.get(v.world);
		if (old != null) for (long key : v.sentChunks) old.unwatch(key);
		v.resetBlocks();
		// Entities hidden through Bukkit stay hidden across worlds: give them back, they're checked again when they come.
		Plugin pl = plugin;
		for (Viewer.Pair pair : v.pairs.values()) {
			if (!pair.visible && pair.entity != null && pl != null) show(v, p, pair.entity);
		}
		v.resetEntities();
	}

	private static void handle(Viewer v, Player p, CaveMap m, boolean ex, Object o) {
		if (o instanceof Viewer.Request r) {
			request(v, p, m, ex, r);
		} else if (o instanceof Viewer.Destroyed d) {
			for (int id : d.ids()) {
				Viewer.Pair pair = v.pairs.get(id);
				if (pair != null) v.removePair(pair);
			}
		} else if (o instanceof WrapperPlayServerChunkData w) {
			chunk(v, p, m, ex, w);
		} else if (o instanceof WrapperPlayServerUnloadChunk w) {
			long key = Keys.chunk(w.getChunkX(), w.getChunkZ());
			if (v.sentChunks.remove(key)) m.unwatch(key);
			v.clearChunk(key);
			v.caves.covered.remove(key);
			v.caves.pending.remove(key);
			v.caves.pendingCount.remove(key);
			send(v, p, new WrapperPlayServerUnloadChunk(w.getChunkX(), w.getChunkZ()));
		} else if (o instanceof WrapperPlayServerBlockChange w) {
			Vector3i at = w.getBlockPosition();
			int id = blockChange(v, p, m, ex, at.getX(), at.getY(), at.getZ(), w.getBlockId());
			if (id >= 0) send(v, p, new WrapperPlayServerBlockChange(at, id));
		} else if (o instanceof WrapperPlayServerMultiBlockChange w) {
			Vector3i sp = w.getChunkPosition();
			List<WrapperPlayServerMultiBlockChange.EncodedBlock> out = new ArrayList<>();
			for (WrapperPlayServerMultiBlockChange.EncodedBlock b : w.getBlocks()) {
				int x = (sp.getX() << 4) + (b.getX() & 15), y = (sp.getY() << 4) + (b.getY() & 15), z = (sp.getZ() << 4) + (b.getZ() & 15);
				int id = blockChange(v, p, m, ex, x, y, z, b.getBlockId());
				if (id >= 0) out.add(new WrapperPlayServerMultiBlockChange.EncodedBlock(id, x & 15, y & 15, z & 15));
			}
			if (!out.isEmpty()) {
				send(v, p, new WrapperPlayServerMultiBlockChange(sp, w.getTrustEdges(),
						out.toArray(new WrapperPlayServerMultiBlockChange.EncodedBlock[0])));
			}
		} else if (o instanceof WrapperPlayServerBlockEntityData w) {
			Vector3i at = w.getPosition();
			WrapperPlayServerBlockEntityData copy = new WrapperPlayServerBlockEntityData(at, w.getType(), nbt(w.getNBT()));
			if (hiddenBlock(v, m, at.getX(), at.getY(), at.getZ())) v.holdTile(copy); // sent when it's shown
			else send(v, p, copy);
		} else if (o instanceof WrapperPlayServerUpdateLight w) {
			Caves.maskLight(v, w.getX(), w.getZ(), w.getLightData());
			send(v, p, new WrapperPlayServerUpdateLight(w.getX(), w.getZ(), w.getLightData()));
		} else if (o instanceof WrapperPlayServerSoundEffect w) {
			Vector3d pos = sound(v, p, m, ex, w.getPosition());
			send(v, p, new WrapperPlayServerSoundEffect(w.getSound(), w.getSoundCategory(), pos, w.getVolume(), w.getPitch(), w.getSeed()));
		} else if (o instanceof WrapperPlayServerBlockAction w) {
			Vector3i at = w.getBlockPosition();
			if (!hiddenBlock(v, m, at.getX(), at.getY(), at.getZ())) {
				send(v, p, new WrapperPlayServerBlockAction(at, w.getActionId(), w.getActionData(), w.getBlockTypeId()));
			}
		} else if (o instanceof WrapperPlayServerEffect w) {
			Vector3i at = w.getPosition();
			if (w.isGlobalEvent() || !hiddenBlock(v, m, at.getX(), at.getY(), at.getZ())) {
				send(v, p, new WrapperPlayServerEffect(w.getType(), at, w.getData(), w.isGlobalEvent()));
			}
		} else if (o instanceof WrapperPlayServerAcknowledgeBlockChanges w) {
			send(v, p, new WrapperPlayServerAcknowledgeBlockChanges(w.getSequence()));
		} else if (o instanceof WrapperPlayServerBlockBreakAnimation w) {
			Vector3i at = w.getBlockPosition();
			if (!v.isEntityHidden(w.getEntityId()) && !hiddenBlock(v, m, at.getX(), at.getY(), at.getZ())) {
				send(v, p, new WrapperPlayServerBlockBreakAnimation(w.getEntityId(), at, w.getDestroyStage()));
			}
		}
	}

	static void send(Viewer v, Player p, PacketWrapper<?> w) {
		ownPackets++;
		v.ownPackets++;
		PacketEvents.getAPI().getPlayerManager().sendPacketSilently(p, w);
	}

	/** Swapped-out chest etc., or a block in a hidden cave the player got as fill. */
	private static boolean hiddenBlock(Viewer v, CaveMap m, int x, int y, int z) {
		return v.isBlockHidden(Keys.pos(x, y, z)) || Caves.covered(v.caves, m.minSection, x, y, z);
	}

	// ---------------------------------------------------------------- entities

	static LineOfSight.Origins origins(Viewer v, Player p, CaveMap occ) {
		LineOfSight.Origins o = v.origins;
		if (o.tick == tick) return o;
		o.tick = tick;
		o.clear();
		Location eyeLoc = p.getEyeLocation();
		double ex = eyeLoc.getX(), ey = eyeLoc.getY(), ez = eyeLoc.getZ();
		o.add(ex, ey, ez);
		if (config.predictMovement) {
			double vx = v.moveX, vy = v.moveY, vz = v.moveZ;
			double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
			if (speed > 0.03 && speed < 10) {
				int ticks = Math.max(2, Math.min(8, p.getPing() / 50 + 2));
				double len = Math.min(speed * ticks, 6.0);
				LineOfSight.addClipped(o, occ, ex, ey, ez, vx / speed, vy / speed, vz / speed, len);
			}
		}
		if (config.thirdPersonCameras) {
			Vector look = eyeLoc.getDirection();
			LineOfSight.addClipped(o, occ, ex, ey, ez, -look.getX(), -look.getY(), -look.getZ(), 4.0);
			LineOfSight.addClipped(o, occ, ex, ey, ez, look.getX(), look.getY(), look.getZ(), 4.0);
		}
		return o;
	}

	private static Entity root(Entity e) {
		Entity r = e;
		for (int i = 0; i < 16 && r.getVehicle() != null; i++) r = r.getVehicle();
		return r;
	}

	private static @Nullable Team team(Player viewer, Entity e) {
		String entry = e instanceof Player pl ? pl.getName() : e.getUniqueId().toString();
		return viewer.getScoreboard().getEntryTeam(entry);
	}

	/** Things a player is always allowed to see, walls or not. */
	static boolean alwaysShow(Viewer v, Player viewer, Entity target) {
		Entity root = root(target);
		if (root == root(viewer)) return true; // riding together
		if (config.showGlowing && (target.isGlowing() || root.isGlowing())) return true;
		if (config.showTeammates) {
			try {
				Team a = team(viewer, viewer);
				if (a != null && a.equals(team(viewer, target))) return true;
			} catch (Throwable ignored) {
				// scoreboards off the main thread (Folia): skip the team check
			}
		}
		if (target instanceof Player tp && Teammates.close(v, tp.getUniqueId())) return true;
		if (target instanceof LivingEntity le) {
			try {
				if (le.isLeashed() && le.getLeashHolder() == viewer) return true;
			} catch (Throwable ignored) {
				// not leashed after all
			}
		}
		if (config.combatShowTicks > 0) {
			int id = target.getEntityId();
			if (v.hurtBy.containsKey(id) && tick - v.hurtBy.get(id) < config.combatShowTicks) return true;
			if (v.hurt.containsKey(id) && tick - v.hurt.get(id) < config.combatShowTicks) return true;
		}
		return false;
	}

	/** The box we test: the entity with its riders, a bit of padding, stretched the way it's moving. */
	private static BoundingBox entityBox(Viewer.Pair pair, Entity target) {
		Entity root = root(target);
		BoundingBox box = root.getBoundingBox().clone();
		for (Entity rider : root.getPassengers()) {
			box.union(rider.getBoundingBox());
			for (Entity r2 : rider.getPassengers()) box.union(r2.getBoundingBox());
		}
		Location l = target.getLocation();
		double mx = 0, my = 0, mz = 0;
		if (pair.hasLast) {
			mx = l.getX() - pair.lastX;
			my = l.getY() - pair.lastY;
			mz = l.getZ() - pair.lastZ;
			if (mx * mx + my * my + mz * mz > 100) mx = my = mz = 0; // teleported, not moving
		}
		pair.lastX = l.getX();
		pair.lastY = l.getY();
		pair.lastZ = l.getZ();
		pair.hasLast = true;
		box.expand(config.entityPadding);
		box.expand(mx * 2, my * 2, mz * 2, 1.0);
		return box;
	}

	private static long boxHash(BoundingBox b) {
		long h = Double.doubleToLongBits(b.getMinX());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMinY());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMinZ());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMaxX());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMaxY());
		return h * 1_000_003L ^ Double.doubleToLongBits(b.getMaxZ());
	}

	private static boolean entityLos(LineOfSight.Origins o, CaveMap occ, BoundingBox b) {
		checks++;
		double d = LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(), b.getMaxZ());
		if (d <= config.alwaysVisibleDistance) return true;
		int detail = d <= 16 ? 2 : d <= 48 ? 1 : 0;
		return LineOfSight.canSeeEntityBox(o, occ, b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(), b.getMaxZ(), detail, d <= 32);
	}

	/** Can the player see this entity, reusing the last answer when neither side moved and no blocks changed. */
	private static boolean seen(Viewer v, Player p, Viewer.Pair pair, Entity target, CaveMap occ) {
		if (alwaysShow(v, p, target)) return true;
		LineOfSight.Origins o = origins(v, p, occ);
		BoundingBox box = entityBox(pair, target);
		long sig = o.signature() * 31 + boxHash(box);
		if (pair.sig == sig && tick - pair.checkedAt < MAX_REUSE && !occ.changes.changedSince(pair.checkedAt,
				Math.min(o.min(0), box.getMinX()) - 1, Math.min(o.min(2), box.getMinZ()) - 1,
				Math.max(o.max(0), box.getMaxX()) + 1, Math.max(o.max(2), box.getMaxZ()) + 1)) {
			skips++;
			return pair.lastResult;
		}
		boolean r = entityLos(o, occ, box);
		pair.sig = sig;
		pair.checkedAt = tick;
		pair.lastResult = r;
		return r;
	}

	private static int entityInterval(double distSq, boolean visible) {
		int i = distSq <= 16 * 16 ? 1 : distSq <= 32 * 32 ? 2 : distSq <= 64 * 64 ? 4 : 8;
		return visible ? Math.max(i, 10) : i;
	}

	private static void hide(Viewer v, Player p, Entity e) {
		Plugin pl = plugin;
		if (pl == null) return;
		PacketHandler.setState(v, e.getEntityId(), Viewer.HIDDEN);
		v.shownUuids.remove(e.getUniqueId());
		if (e instanceof Player) v.retrackInfo.put(e.getUniqueId(), System.currentTimeMillis() + 5000);
		v.hiddenUuids.add(e.getUniqueId());
		try {
			p.hideEntity(pl, e);
		} catch (Throwable t) {
			// Folia: the entity is in another region. Fail-open: it stays shown.
			PacketHandler.setState(v, e.getEntityId(), Viewer.VISIBLE);
			v.hiddenUuids.remove(e.getUniqueId());
			v.shownUuids.add(e.getUniqueId());
			Viewer.Pair pair = v.pairs.get(e.getEntityId());
			if (pair != null) v.setVisible(pair, true);
		}
	}

	private static void show(Viewer v, Player p, Entity e) {
		Plugin pl = plugin;
		if (pl == null) return;
		PacketHandler.setState(v, e.getEntityId(), Viewer.VISIBLE);
		v.shownUuids.add(e.getUniqueId());
		v.hiddenUuids.remove(e.getUniqueId());
		try {
			p.showEntity(pl, e);
		} catch (Throwable t) {
			problem(t);
		}
	}

	/** Sends an entity again (its first spawn was held back). */
	private static void resend(Viewer v, Player p, Entity e) {
		Plugin pl = plugin;
		if (pl == null) return;
		long until = System.currentTimeMillis() + 5000;
		PacketHandler.setState(v, e.getEntityId(), Viewer.VISIBLE);
		v.shownUuids.add(e.getUniqueId());
		v.retrack.put(e.getEntityId(), until);
		if (e instanceof Player) v.retrackInfo.put(e.getUniqueId(), until);
		try {
			p.hideEntity(pl, e);
			p.showEntity(pl, e);
		} catch (Throwable t) {
			problem(t);
		}
	}

	private static @Nullable Entity find(@Nullable UUID uuid) {
		if (uuid == null) return null;
		try {
			return Bukkit.getEntity(uuid);
		} catch (Throwable t) {
			return null;
		}
	}

	/** The network thread held back a spawn (or saw one go out while exempt): decide. */
	private static void request(Viewer v, Player p, CaveMap occ, boolean ex, Viewer.Request r) {
		Entity e = find(r.uuid());
		if (e == null || e.getEntityId() != r.id()) {
			v.net.remove(r.id());
			v.blocked.remove(r.id());
			return;
		}
		Viewer.Pair pair = v.pairs.get(r.id());
		if (pair == null) pair = v.newPair(r.id());
		pair.entity = e;
		pair.epoch = v.epoch;
		if (r.shown()) {
			v.setVisible(pair, true);
			pair.lastSeen = tick;
			v.shownUuids.add(e.getUniqueId());
		} else {
			boolean s = ex || !Rules.hideableEntity(e) || seen(v, p, pair, e, occ);
			pair.lastSeen = s ? tick : Long.MIN_VALUE / 4;
			v.setVisible(pair, s);
			if (s) resend(v, p, e);
			else hide(v, p, e);
		}
		v.schedule(pair, tick + entityInterval(e.getLocation().distanceSquared(p.getLocation()), pair.visible));
	}

	/** Exempt now: everything hidden is shown. */
	private static void showAll(Viewer v, Player p) {
		for (Viewer.Pair pair : v.pairs.values()) {
			if (pair.visible) continue;
			v.setVisible(pair, true);
			pair.lastSeen = tick;
			if (pair.entity != null) show(v, p, pair.entity);
		}
	}

	/** Spectator or the bypass just ended: everything is checked again now, with no hide delay; blocks by resending. */
	private static void startRehide(Viewer v, Player p) {
		v.pairQueue.clear();
		for (Viewer.Pair pair : v.pairs.values()) {
			pair.lastSeen = Long.MIN_VALUE / 2;
			pair.checkedAt = Long.MIN_VALUE / 2;
			pair.nextCheck = tick;
			v.pairQueue.add(pair);
		}
		int pcx = p.getLocation().getBlockX() >> 4, pcz = p.getLocation().getBlockZ() >> 4;
		long[] arr = v.sentChunks.toLongArray();
		it.unimi.dsi.fastutil.longs.LongArrays.quickSort(arr, (a, b) -> Integer.compare(
				Math.max(Math.abs(Keys.cx(a) - pcx), Math.abs(Keys.cz(a) - pcz)),
				Math.max(Math.abs(Keys.cx(b) - pcx), Math.abs(Keys.cz(b) - pcz))));
		v.rehide = arr;
		v.rehideNext = 0;
		v.rehideFrom = tick + 3;
		rehides++;
	}

	private static void rehideSome(Viewer v, Player p, int max) {
		if (tick < v.rehideFrom && v.caves.busy()) return;
		long[] keys = v.rehide;
		World w = p.getWorld();
		while (keys != null && v.rehideNext < keys.length && max-- > 0) {
			long key = keys[v.rehideNext++];
			if (!v.sentChunks.contains(key)) continue;
			refresh(w, Keys.cx(key), Keys.cz(key));
		}
		if (keys == null || v.rehideNext >= keys.length) v.rehide = null;
	}

	/** Sends a chunk again (to everyone who has it: Bukkit has no way to send one to a single player). */
	@SuppressWarnings("deprecation")
	static void refresh(World w, int cx, int cz) {
		try {
			if (w.isChunkLoaded(cx, cz) && Platform.owned(w, cx, cz)) w.refreshChunk(cx, cz);
		} catch (Throwable t) {
			// Folia: not this region's chunk. It's sent right when the player gets there anyway.
		}
	}

	/** Returns true when the tick budget ran out. */
	private static boolean entitiesAndBlocks(Viewer v, Player p, CaveMap occ, boolean ex, long start, long budget) {
		Location here = p.getLocation();
		v.checkJump(here.getX(), here.getY(), here.getZ());
		int ops = 0;
		// After a teleport or a long move, check hidden blocks near the new spot right away.
		if (v.blockEpoch != v.epoch) {
			v.blockEpoch = v.epoch;
			for (Viewer.Hidden h : new ArrayList<>(v.hiddenBlocks.values())) {
				if (h.nextCheck > tick && dist2(here, h.pos) <= 48 * 48) v.addBlock(h.pos, h.chunk, tick, h.realId);
			}
		}
		int viewBlocks = viewDistance(p) * 16 + 16;
		while (!v.pairQueue.isEmpty()) {
			Viewer.Pair pair = v.pairQueue.peek();
			if (pair.dead) {
				v.pairQueue.poll();
				continue;
			}
			if (pair.nextCheck > tick) break;
			if ((++ops & 7) == 0 && System.nanoTime() - start > budget) return true;
			v.pairQueue.poll();
			Entity e = pair.entity;
			if (e == null || !e.isValid() || e.getWorld() != p.getWorld()) {
				dropPair(v, p, pair);
				continue;
			}
			Location el = e.getLocation();
			double dx = here.getX() - el.getX(), dz = here.getZ() - el.getZ();
			if (dx * dx + dz * dz > (double) viewBlocks * viewBlocks) {
				dropPair(v, p, pair); // out of range: the server isn't sending it anyway
				continue;
			}
			boolean before = pair.visible;
			boolean s = ex || !Rules.hideableEntity(e) || seen(v, p, pair, e, occ);
			if (s) {
				pair.lastSeen = tick;
				v.setVisible(pair, true);
			} else if (tick - pair.lastSeen >= config.hideDelayTicks) {
				v.setVisible(pair, false);
			}
			pair.epoch = v.epoch;
			if (before != pair.visible) {
				flips++;
				if (pair.visible) show(v, p, e);
				else hide(v, p, e);
			}
			long next = entityInterval(el.distanceSquared(here), pair.visible);
			if (pair.visible && !s) next = Math.max(1, Math.min(next, pair.lastSeen + config.hideDelayTicks - tick));
			v.schedule(pair, tick + next);
		}
		// Blocks.
		while (!v.blockQueue.isEmpty()) {
			Viewer.Hidden h = v.blockQueue.peek();
			if (h.dead) {
				v.blockQueue.poll();
				continue;
			}
			if (h.nextCheck > tick && !ex) break;
			if ((++ops & 7) == 0 && System.nanoTime() - start > budget) return true;
			v.blockQueue.poll();
			if (!v.sentChunks.contains(h.chunk)) {
				v.removeBlock(h.pos);
				continue;
			}
			int x = Keys.x(h.pos), y = Keys.y(h.pos), z = Keys.z(h.pos);
			if (ex || !config.hideBlocks || !BlockTable.hideable(h.realId) || canSeeBlock(v, p, occ, x, y, z, h)) {
				reveal(v, x, y, z, h.realId);
				continue;
			}
			h.nextCheck = tick + blockInterval(p, x, y, z);
			v.blockQueue.add(h);
		}
		return false;
	}

	private static void dropPair(Viewer v, Player p, Viewer.Pair pair) {
		v.removePair(pair);
		v.net.remove(pair.id);
		v.blocked.remove(pair.id);
		Entity e = pair.entity;
		if (e != null) {
			v.shownUuids.remove(e.getUniqueId());
			// Hidden through Bukkit: undo it, so it's sent (and checked again) when it comes back.
			if (v.hiddenUuids.remove(e.getUniqueId()) && plugin != null) {
				try {
					p.showEntity(plugin, e);
				} catch (Throwable ignored) {
					// gone
				}
			}
		}
	}

	static int viewDistance(Player p) {
		int d;
		try {
			d = Math.min(p.getClientViewDistance(), p.getWorld().getViewDistance());
		} catch (Throwable t) {
			d = Bukkit.getViewDistance();
		}
		return Math.max(2, d);
	}

	private static double dist2(Location l, long pos) {
		double dx = l.getX() - (Keys.x(pos) + 0.5), dy = l.getY() - (Keys.y(pos) + 0.5), dz = l.getZ() - (Keys.z(pos) + 0.5);
		return dx * dx + dy * dy + dz * dz;
	}

	// ---------------------------------------------------------------- blocks

	private static int blockInterval(Player p, int x, int y, int z) {
		double d = dist2(p.getLocation(), Keys.pos(x, y, z));
		return d <= 16 * 16 ? 2 : d <= 32 * 32 ? 4 : d <= 64 * 64 ? 8 : d <= 128 * 128 ? 16 : 32;
	}

	private static boolean canSeeBlock(Viewer v, Player p, CaveMap occ, int x, int y, int z, Viewer.Hidden h) {
		LineOfSight.Origins o = origins(v, p, occ);
		long sig = o.signature();
		if (h.sig == sig && tick - h.checkedAt < MAX_REUSE && !occ.changes.changedSince(h.checkedAt,
				Math.min(o.min(0), x) - 2, Math.min(o.min(2), z) - 2, Math.max(o.max(0), x + 1) + 2, Math.max(o.max(2), z + 1) + 2)) {
			skips++;
			return false; // a hidden block's last answer was always "can't see it"
		}
		boolean r = canSeeBlock(v, p, occ, x, y, z, h.realId);
		h.sig = sig;
		h.checkedAt = tick;
		return r;
	}

	static boolean canSeeBlock(Viewer v, Player p, CaveMap occ, int x, int y, int z, int id) {
		checks++;
		LineOfSight.Origins o = origins(v, p, occ);
		double minX = x, minY = y, minZ = z, maxX = x + 1, maxY = y + 1, maxZ = z + 1;
		int[] other = BlockTable.chestOther(id);
		if (other != null) {
			minX = Math.min(minX, x + other[0]);
			minZ = Math.min(minZ, z + other[1]);
			maxX = Math.max(maxX, x + other[0] + 1);
			maxZ = Math.max(maxZ, z + other[1] + 1);
		}
		double d = LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), minX, minY, minZ, maxX, maxY, maxZ);
		if (d <= config.blockAlwaysVisibleDistance
				&& (exposed(occ, x, y, z) || (other != null && exposed(occ, x + other[0], y, z + other[1])))) {
			return true;
		}
		return LineOfSight.canSeeBlockBox(o, occ, minX, minY, minZ, maxX, maxY, maxZ, d <= 16 ? 2 : 0, d <= 32);
	}

	private static final int[][] DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

	private static boolean exposed(CaveMap occ, int x, int y, int z) {
		for (int[] d : DIRS) if (!occ.occludes(x + d[0], y + d[1], z + d[2])) return true;
		return false;
	}

	/** What a hidden block is sent as, when only the world model is known: water, ground, or air. */
	static int fakeFor(CaveMap m, int x, int y, int z, int real) {
		if (BlockTable.wet(real)) return BlockTable.WATER;
		int solid = 0;
		for (int[] d : DIRS) if (m.occludes(x + d[0], y + d[1], z + d[2])) solid++;
		return solid >= 4 ? Caves.fill(m, y) : BlockTable.AIR;
	}

	/** Same, from the chunk being sent: the most common solid block around it (so a buried chest looks like the dirt it's in). */
	private static int fakeFor(BaseChunk[] secs, int lx, int s, int ly, int lz, int real) {
		if (BlockTable.wet(real)) return BlockTable.WATER;
		int[] found = new int[6], counts = new int[6];
		int kinds = 0, solid = 0;
		for (int[] d : DIRS) {
			int nx = lx + d[0], ny = ly + d[1], nz = lz + d[2], ns = s;
			if (nx < 0 || nx > 15 || nz < 0 || nz > 15) continue;
			if (ny < 0) {
				ns--;
				ny = 15;
			} else if (ny > 15) {
				ns++;
				ny = 0;
			}
			if (ns < 0 || ns >= secs.length || secs[ns] == null) continue;
			int n = secs[ns].getBlockId(nx, ny, nz);
			if (!BlockTable.solid(n) || BlockTable.hideable(n)) continue;
			solid++;
			int k = 0;
			while (k < kinds && found[k] != n) k++;
			if (k == kinds) found[kinds++] = n;
			counts[k]++;
		}
		if (solid < 4) return BlockTable.AIR;
		int best = 0;
		for (int k = 1; k < kinds; k++) if (counts[k] > counts[best]) best = k;
		return found[best];
	}

	/**
	 * Chunk data leaves out the NBT of block entities that have none (a plain chest), but the block entity data
	 * packet must carry a tag. Sending null there kicks the player ("Expected non-null compound tag").
	 * An empty tag does nothing on the client.
	 */
	private static NBTCompound nbt(@Nullable NBTCompound tag) {
		return tag != null ? tag : new NBTCompound();
	}

	/** Sends the real block (and its block entity) at the end of this tick. */
	private static void reveal(Viewer v, int x, int y, int z, int realId) {
		long pos = Keys.pos(x, y, z);
		v.removeBlock(pos);
		reveals++;
		v.shownBlocks.computeIfAbsent(Keys.sectionOf(x, y, z), k -> new it.unimi.dsi.fastutil.shorts.Short2IntLinkedOpenHashMap())
				.put(Keys.rel(x, y, z), realId);
		WrapperPlayServerBlockEntityData te = v.takeTile(x, y, z);
		if (te != null) v.shownExtras.add(te);
		int[] other = BlockTable.chestOther(realId);
		if (other != null) {
			long op = Keys.pos(x + other[0], y, z + other[1]);
			Viewer.Hidden oh = v.hiddenBlocks.get(op);
			if (oh != null) reveal(v, x + other[0], y, z + other[1], oh.realId);
		}
	}

	/** Sends the chests etc. that came into view this tick: one packet per section, then their block entities. */
	private static void flushShown(Viewer v, Player p) {
		if (v.shownBlocks.isEmpty()) return;
		for (var e : v.shownBlocks.long2ObjectEntrySet()) {
			long sk = e.getLongKey();
			var blocks = e.getValue();
			sendSection(v, p, Keys.sx(sk), Keys.sy(sk), Keys.sz(sk), blocks.keySet().toShortArray(), blocks.values().toIntArray(), blocks.size());
		}
		v.shownBlocks.clear();
		for (PacketWrapper<?> w : v.shownExtras) send(v, p, w);
		v.shownExtras.clear();
	}

	/** Block changes in one section: one block change, or one multi block change. */
	static void sendSection(Viewer v, Player p, int sx, int sy, int sz, short[] where, int[] ids, int n) {
		if (n <= 0) return;
		if (n == 1) {
			short r = where[0];
			send(v, p, new WrapperPlayServerBlockChange(new Vector3i((sx << 4) + (r >> 8 & 15), (sy << 4) + (r & 15), (sz << 4) + (r >> 4 & 15)), ids[0]));
			return;
		}
		WrapperPlayServerMultiBlockChange.EncodedBlock[] blocks = new WrapperPlayServerMultiBlockChange.EncodedBlock[n];
		for (int i = 0; i < n; i++) {
			short r = where[i];
			blocks[i] = new WrapperPlayServerMultiBlockChange.EncodedBlock(ids[i], r >> 8 & 15, r & 15, r >> 4 & 15);
		}
		send(v, p, new WrapperPlayServerMultiBlockChange(new Vector3i(sx, sy, sz), true, blocks));
	}

	/** What to send for a cave block being revealed: the real block, unless it's a chest etc. the player can't see yet. */
	static int revealState(Viewer v, Player p, CaveMap m, boolean ex, int x, int y, int z, int real) {
		if (!config.hideBlocks || !BlockTable.hideable(real) || ex) return real;
		if (canSeeBlock(v, p, m, x, y, z, real)) return real;
		v.addBlock(Keys.pos(x, y, z), Keys.chunk(x >> 4, z >> 4), tick + blockInterval(p, x, y, z), real);
		return fakeFor(m, x, y, z, real);
	}

	/** One block change for this player. Returns the id to send, or -1 to send nothing. */
	private static int blockChange(Viewer v, Player p, CaveMap m, boolean ex, int x, int y, int z, int id) {
		m.blockSent(x, y, z, BlockTable.seeThrough(id));
		if (Caves.withhold(v, p, m, ex, x, y, z)) return -1; // they have fill there (or can't see it) and keep it
		if (!config.hideBlocks) return id;
		long key = Keys.pos(x, y, z);
		Viewer.Hidden h = v.hiddenBlocks.get(key);
		if (h != null) {
			if (BlockTable.hideable(id)) {
				h.realId = id;
				return fakeFor(m, x, y, z, id);
			}
			v.removeBlock(key);
			return id;
		}
		if (!BlockTable.hideable(id) || ex) return id;
		if (canSeeBlock(v, p, m, x, y, z, id)) return id;
		v.addBlock(key, Keys.chunk(x >> 4, z >> 4), tick + blockInterval(p, x, y, z), id);
		return fakeFor(m, x, y, z, id);
	}

	// ---------------------------------------------------------------- chunks

	/** True when every id in the section's palette passes the test (false for the global palette: not known). */
	private static boolean paletteAll(BaseChunk sec, java.util.function.IntPredicate test) {
		if (!(sec instanceof Chunk_v1_18 c)) return false;
		DataPalette dp = c.getChunkData();
		Palette pal = dp == null ? null : dp.palette;
		if (pal == null || pal instanceof GlobalPalette) return false;
		for (int i = 0; i < pal.size(); i++) if (!test.test(pal.idToState(i))) return false;
		return true;
	}

	/** See-through blocks of a section. Never null (Bits.FULL / Bits.EMPTY for the plain cases). */
	private static long[] seeBits(@Nullable BaseChunk sec) {
		if (sec == null || sec.isEmpty()) return Bits.FULL;
		if (paletteAll(sec, BlockTable::seeThrough)) return Bits.FULL;
		if (paletteAll(sec, id -> !BlockTable.seeThrough(id))) return Bits.EMPTY;
		long[] b = new long[Bits.WORDS];
		boolean any = false, all = true;
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					if (BlockTable.seeThrough(sec.getBlockId(x, y, z))) {
						Bits.set(b, Bits.index(x, y, z));
						any = true;
					} else {
						all = false;
					}
				}
			}
		}
		return all ? Bits.FULL : any ? b : Bits.EMPTY;
	}

	/** A chunk for this player: learn what it looks like, then swap out what they mustn't have, and send it. */
	private static void chunk(Viewer v, Player p, CaveMap m, boolean ex, WrapperPlayServerChunkData w) {
		Column col = w.getColumn();
		int cx = col.getX(), cz = col.getZ();
		long key = Keys.chunk(cx, cz);
		BaseChunk[] secs = col.getChunks();
		long[][] see = new long[m.sectionCount][];
		for (int s = 0; s < m.sectionCount; s++) see[s] = seeBits(s < secs.length ? secs[s] : null);
		if (v.sentChunks.add(key)) m.watch(key);
		m.chunkSent(key, see);
		v.clearChunk(key);

		long[][] covered = Caves.cover(v, m, key, ex);
		boolean hide = config.hideBlocks && !ex;
		// Chests and the like the player can't see: swapped out (worked out on the real blocks, before the cover).
		LongArrayList fakes = null;
		if (hide) {
			for (int s = 0; s < secs.length && s < m.sectionCount; s++) {
				BaseChunk sec = secs[s];
				if (sec == null || sec.isEmpty() || paletteAll(sec, id -> !BlockTable.hideable(id))) continue;
				if (covered != null && covered[s] == Bits.FULL) continue;
				int baseY = (m.minSection + s) << 4;
				for (int y = 0; y < 16; y++) {
					for (int z = 0; z < 16; z++) {
						for (int x = 0; x < 16; x++) {
							int id = sec.getBlockId(x, y, z);
							if (!BlockTable.hideable(id)) continue;
							if (covered != null && Bits.get(covered[s], Bits.index(x, y, z))) continue;
							int wx = (cx << 4) + x, wy = baseY + y, wz = (cz << 4) + z;
							if (canSeeBlock(v, p, m, wx, wy, wz, id)) continue;
							int fake = fakeFor(secs, x, s, y, z, id);
							if (fakes == null) fakes = new LongArrayList();
							fakes.add((long) s << 40 | (long) Bits.index(x, y, z) << 24 | fake);
							v.addBlock(Keys.pos(wx, wy, wz), key, tick + blockInterval(p, wx, wy, wz), id);
						}
					}
				}
			}
		}
		// Hidden caves and ground: sent as fill.
		if (covered != null) {
			for (int s = 0; s < covered.length && s < secs.length; s++) {
				if (covered[s] != null && secs[s] != null) secs[s] = Caves.coverSection(secs[s], covered[s], Caves.fill(m, (m.minSection + s) << 4));
			}
		}
		if (fakes != null) {
			for (int k = 0; k < fakes.size(); k++) {
				long f = fakes.getLong(k);
				int s = (int) (f >>> 40), i = (int) (f >>> 24 & 0xFFFF), id = (int) (f & 0xFFFFFF);
				secs[s].set(i & 15, i >> 8, (i >> 4) & 15, id);
			}
		}
		// Block entities of hidden blocks: kept back until they're shown.
		TileEntity[] tiles = col.getTileEntities();
		Column out = col;
		if (tiles != null && tiles.length > 0 && (covered != null || fakes != null)) {
			List<TileEntity> keep = new ArrayList<>(tiles.length);
			for (TileEntity te : tiles) {
				int x = te.getX(), y = te.getY(), z = te.getZ();
				// Some versions give the position inside the chunk only.
				if ((x >> 4) != cx || (z >> 4) != cz) {
					x = (cx << 4) + (x & 15);
					z = (cz << 4) + (z & 15);
				}
				if (hiddenBlock(v, m, x, y, z)) {
					v.holdTile(new WrapperPlayServerBlockEntityData(new Vector3i(x, y, z), te.getType(), nbt(te.getNBT())));
				} else {
					keep.add(te);
				}
			}
			if (keep.size() != tiles.length) {
				TileEntity[] kept = keep.toArray(new TileEntity[0]);
				out = col.getHeightmaps() != null
						? new Column(cx, cz, col.isFullChunk(), secs, kept, col.getHeightmaps())
						: new Column(cx, cz, col.isFullChunk(), secs, kept, col.getHeightMaps());
			}
		}
		if (covered != null && w.getLightData() != null) Caves.maskLight(w.getLightData(), covered);
		send(v, p, new WrapperPlayServerChunkData(out, w.getLightData(), w.isIgnoreOldData()));
	}

	// ---------------------------------------------------------------- sounds

	/** Sounds from hidden things are snapped to the middle of a grid square. */
	private static Vector3d sound(Viewer v, Player p, CaveMap m, boolean ex, Vector3d at) {
		if (!config.fuzzSounds || ex) return at;
		double x = at.getX(), y = at.getY(), z = at.getZ();
		double near = config.alwaysVisibleDistance;
		if (p.getEyeLocation().distanceSquared(new Location(p.getWorld(), x, y, z)) <= near * near) return at;
		boolean fuzz = false;
		int bx = Keys.floor(x), by = Keys.floor(y), bz = Keys.floor(z);
		if (v.hiddenBlockCount() > 0) {
			for (double ox = -0.5; ox <= 0.5 && !fuzz; ox += 0.5) {
				for (double oz = -0.5; oz <= 0.5 && !fuzz; oz += 0.5) {
					if (v.isBlockHidden(Keys.pos(Keys.floor(x + ox), by, Keys.floor(z + oz)))) fuzz = true;
				}
			}
		}
		if (!fuzz && Caves.covered(v.caves, m.minSection, bx, by, bz)) fuzz = true; // from inside a hidden cave
		if (!fuzz && v.hiddenEntityCount() > 0) {
			for (Viewer.Pair pair : v.pairs.values()) {
				if (pair.visible || pair.entity == null) continue;
				Location l = pair.entity.getLocation();
				if (Math.abs(l.getX() - x) <= 1.5 && Math.abs(l.getZ() - z) <= 1.5 && l.getY() - y <= 1.5 && y - l.getY() <= 2.5) {
					fuzz = true;
					break;
				}
			}
		}
		if (!fuzz) return at;
		double g = config.soundGrid;
		return new Vector3d(Math.floor(x / g) * g + g / 2, Math.floor(y / g) * g + g / 2, Math.floor(z / g) * g + g / 2);
	}

	// ---------------------------------------------------------------- stats

	public static Map<String, String> stats() {
		synchronized (LOCK) {
			Map<String, String> m = new java.util.LinkedHashMap<>();
			long sum = 0, worst = 0;
			for (long t : tickNanos) {
				sum += t;
				worst = Math.max(worst, t);
			}
			int hiddenE = 0, pairs = 0, hiddenB = 0, players = 0;
			for (Viewer v : VIEWERS.values()) {
				if (v.player == null) continue;
				players++;
				hiddenE += v.hiddenEntities;
				pairs += v.pairs.size();
				hiddenB += v.hiddenBlocks.size();
			}
			m.put("Enabled", !config.enabled ? "no (\"enabled\": false in the config)" : paused ? "off for now (/antiesp on turns it back on)" : "yes");
			m.put("Server", Bukkit.getName() + " " + Bukkit.getBukkitVersion() + (Platform.FOLIA ? " (Folia)" : "")
					+ ", see-through check " + (BlockTable.exact ? "exact" : "approximate"));
			m.put("Players", String.valueOf(players));
			m.put("Entities hidden", hiddenE + " of " + pairs + " checked pairs");
			m.put("Blocks hidden", String.valueOf(hiddenB));
			m.put("Time per tick", String.format(Locale.ROOT, "%.3f ms avg, %.3f ms worst (last 100 ticks)", sum / (double) tickNanos.length / 1e6, worst / 1e6));
			m.put("Worst tick ever", String.format(Locale.ROOT, "%.3f ms", maxNanos / 1e6));
			m.put("Checks / skipped / flips / reveals", checks + " / " + skips + " / " + flips + " / " + reveals);
			m.put("Ticks over budget", String.valueOf(budgetHits));
			m.put("Left spectator (hidden again)", rehides + " times");
			m.put("Teammates (played together)", Teammates.count() + " pairs");
			m.put("Packets sent by Anti-ESP itself", String.valueOf(ownPackets));
			m.put("Caves", Caves.summary());
			return m;
		}
	}

	public static Map<String, String> debug(Player p) {
		synchronized (LOCK) {
			Viewer v = VIEWERS.get(p.getUniqueId());
			Map<String, String> m = new java.util.LinkedHashMap<>();
			if (v == null) {
				m.put("State", "not known yet");
				return m;
			}
			m.put("Bypass / exempt", v.bypass + " / " + v.exemptNow);
			m.put("Entities hidden", v.hiddenEntities + " of " + v.pairs.size());
			m.put("Blocks hidden", String.valueOf(v.hiddenBlocks.size()));
			m.put("Chunks known", String.valueOf(v.sentChunks.size()));
			StringBuilder names = new StringBuilder();
			Map<Double, String> near = new java.util.TreeMap<>();
			for (Viewer.Pair pair : v.pairs.values()) {
				if (pair.visible || pair.entity == null) continue;
				Entity e = pair.entity;
				if (e.getWorld() != p.getWorld()) continue;
				near.put(e.getLocation().distance(p.getLocation()) + pair.id * 1e-9, e.getName());
			}
			int k = 0;
			for (Map.Entry<Double, String> en : near.entrySet()) {
				if (k++ == 5) break;
				if (!names.isEmpty()) names.append(", ");
				names.append(en.getValue()).append(String.format(Locale.ROOT, " (%.0fm)", en.getKey()));
			}
			m.put("Nearest hidden", names.isEmpty() ? "-" : names.toString());
			return m;
		}
	}
}
