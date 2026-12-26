package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.netty.channel.ChannelHelper;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.sound.SoundCategory;
import com.github.retrooper.packetevents.protocol.sound.Sounds;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerAcknowledgeBlockChanges;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerAttachEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockBreakAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntitySoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateLight;
import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.los.LineOfSight;
import dev.wardenworks.antiesp.world.BlockTable;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.entity.Tameable;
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
	/** Flags at the start of a particle packet: 1, or 2 since 1.21.4. */
	static int particleFlags = 2;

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
		particleFlags = PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_21_4) ? 2 : 1;
		reload();
		started = true;
	}

	/** Returns false when the file couldn't be read (the settings stay as they were). */
	public static boolean reload() {
		synchronized (LOCK) {
			Config old = config, c;
			try {
				c = Config.load(configFile);
			} catch (Exception e) {
				log.severe("[Anti-ESP] Couldn't read " + configFile + ", " + (started ? "keeping the settings from before: " : "using defaults: ") + e);
				if (started) return false;
				c = new Config();
			}
			config = c;
			Rules.load(c, log);
			for (CaveMap m : MAPS.values()) m.clearAnswers(c.caveOpenDepth);
			// More blocks to hide than before: hide them in the chunks players already have, like when spectator ends.
			if ((c.hideBlocks && (!old.hideBlocks || !old.hiddenBlocks.containsAll(c.hiddenBlocks)))
					|| (c.hideCaves && (!old.hideCaves || !old.caveWorlds.containsAll(c.caveWorlds)))) {
				for (Viewer v : VIEWERS.values()) v.wasExempt = true;
			}
			return true;
		}
	}

	public static void stop() {
		started = false;
		synchronized (LOCK) {
			Plugin pl = plugin;
			boolean stopping = stopping();
			Map<World, LongOpenHashSet> resend = new HashMap<>();
			for (Viewer v : VIEWERS.values()) {
				Player p = v.player;
				if (p == null || pl == null) continue;
				if (!stopping) {
					// Turned off while they play: they get what was held, and the chunks something is hidden in again.
					try {
						v.exemptNow = true;
						drain(v, p);
						for (Viewer.Unknown u : v.unknown) release(v, u.id(), u.held());
						for (Viewer.Waiting w : v.waiting) release(v, w.request().id(), w.request().held());
						ship(v, p);
						if (v.world != null && v.world.equals(p.getWorld().getUID())) {
							LongOpenHashSet chunks = resend.computeIfAbsent(p.getWorld(), w -> new LongOpenHashSet());
							chunks.addAll(v.blocksByChunk.keySet());
							Caves.coveredChunks(v.caves, chunks);
						}
					} catch (Throwable t) {
						problem(t);
					}
				}
				if (!stopping) {
					for (Viewer.Pair pair : v.pairs.values()) {
						if (pair.visible || !(pair.entity instanceof Player t) || !t.isValid() || !p.canSee(t)) continue;
						try {
							p.hideEntity(pl, t);
							p.showEntity(pl, t);
						} catch (Throwable ignored) {
							// Folia: another region
						}
					}
				}
				if (!stopping) for (UUID u : new ArrayList<>(v.taken.keySet())) giveBack(v, p, pl, u);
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
			for (Map.Entry<World, LongOpenHashSet> en : resend.entrySet()) {
				for (long key : en.getValue()) refresh(en.getKey(), Keys.cx(key), Keys.cz(key));
			}
			VIEWERS.clear();
			MAX_HEALTH.clear();
			Teammates.clear();
			MAPS.clear();
			ONLINE.clear();
			Looks.stop();
		}
		// PacketEvents is gone in a moment: what's handed over has to be out before that.
		try {
			for (int i = 0; i < 200 && UNDERWAY.get() > 0; i++) Thread.sleep(10);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** The whole server is stopping (only Paper can tell). */
	private static boolean stopping() {
		try {
			return Bukkit.isStopping();
		} catch (Throwable t) {
			return false;
		}
	}

	/** A world was unloaded: forget what it looked like. */
	public static void worldUnloaded(World w) {
		synchronized (LOCK) {
			MAPS.remove(w.getUID());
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

	/** They cast a fishing rod. */
	public static void cast(Player p, Entity hook) {
		synchronized (LOCK) {
			Viewer v = VIEWERS.get(p.getUniqueId());
			if (v != null) v.hook = hook;
		}
	}

	// ---------------------------------------------------------------- every tick

	/** Everyone who's playing, this tick. */
	private static final List<Viewer> ONLINE = new ArrayList<>();

	/** Paper and Spigot: one task on the main thread does everyone. */
	public static void tickAll() {
		synchronized (LOCK) {
			tick++;
			if (!started) return;
			long start = System.nanoTime();
			List<Viewer> list = ONLINE;
			list.clear();
			for (Viewer v : VIEWERS.values()) {
				Player p = v.player;
				if (p == null) continue;
				if (!p.isOnline()) {
					quit(p);
					continue;
				}
				list.add(v);
				receive(v, p);
			}
			worldTick(start);
			// The looks first: other threads work them out while the rest goes on here.
			for (Viewer v : list) look(v, list.size());
			// Someone else goes first each tick, so the same players don't always get what's left of the time.
			int n = list.size();
			for (int i = 0; i < n; i++) {
				Viewer v = list.get((int) ((i + tick) % n));
				Player p = v.player;
				if (p != null) viewerTick(v, p, start);
			}
			for (int i = 0; i < n; i++) {
				Viewer v = list.get((int) ((i + tick) % n));
				Player p = v.player;
				if (p != null) cavesTick(v, p, start);
			}
			finish(start);
		}
	}

	/** Paper only, at the very end of the server's tick: looks that got done in the meantime go out now, not a tick later. */
	public static void tickEnd() {
		synchronized (LOCK) {
			if (!started) return;
			long start = System.nanoTime();
			boolean any = false;
			for (Viewer v : ONLINE) {
				Player p = v.player;
				if (p == null || v.world == null) continue;
				try {
					if (!Caves.collect(v)) continue;
					any = true;
					CaveMap m = MAPS.get(v.world);
					if (m != null) Caves.flush(v, p, m, Caves.SEND);
					ship(v, p);
				} catch (Throwable t) {
					problem(t);
				}
			}
			if (any) tickNanos[(int) Math.floorMod(tick, (long) tickNanos.length)] += System.nanoTime() - start;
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
			receive(v, p);
			if (worldTickDone != tick) {
				worldTickDone = tick;
				worldTick(start);
			}
			look(v, VIEWERS.size());
			viewerTick(v, p, start);
			cavesTick(v, p, start);
			finish(start);
		}
	}

	/** The start of a player's tick: where they are, what they can see (if a look is done), and the packets held for them. */
	private static void receive(Viewer v, Player p) {
		try {
			publishEye(v, p);
			Caves.collect(v);
			drain(v, p);
		} catch (Throwable t) {
			problem(t);
		}
	}

	private static void look(Viewer v, int players) {
		Player p = v.player;
		if (p == null || v.world == null) return;
		try {
			CaveMap m = MAPS.get(v.world);
			if (m != null && v.world.equals(p.getWorld().getUID())) Caves.ask(v, p, m, players);
		} catch (Throwable t) {
			problem(t);
		}
	}

	/** The last tick anyone was moved somewhere else (pearls, teleports). */
	private static long lastJump = Long.MIN_VALUE / 2;

	private static void publishEye(Viewer v, Player p) {
		Location eye = p.getEyeLocation();
		v.eyeX = eye.getX();
		v.eyeY = eye.getY();
		v.eyeZ = eye.getZ();
		v.eyeWorld = p.getWorld().getUID();
		Location at = p.getLocation();
		if (v.follow(at.getX(), at.getY(), at.getZ())) v.jumpedAt = lastJump = tick;
		v.exemptNow = exempt(p, v);
		v.hasCovered = !v.caves.covered.isEmpty();
		if (tick % 200 == 0) {
			v.hurt.values().removeIf(t -> tick - t > config.combatShowTicks);
			v.hurtBy.values().removeIf(t -> tick - t > config.combatShowTicks);
		}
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
			if (tick - lastJump <= 1) {
				// Someone who pearled in shows right away.
				for (Viewer o : VIEWERS.values()) if (o != v && tick - o.jumpedAt <= 1) v.checkNow(o.selfId, tick);
			}
			boolean outOfTime = false;
			CaveMap m = v.world == null ? null : MAPS.get(v.world);
			if (m != null && v.world.equals(p.getWorld().getUID())) {
				if (!v.waiting.isEmpty()) decideWaiting(v, p, m, ex);
				outOfTime = entitiesAndBlocks(v, p, m, ex, start, budget);
				flushShown(v, p);
			}
			if (outOfTime) budgetHits++;
		} catch (Throwable t) {
			problem(t);
		}
	}

	/** The end of a player's tick: their caves, and everything that's queued for them goes out. */
	private static void cavesTick(Viewer v, Player p, long start) {
		try {
			CaveMap m = v.world == null ? null : MAPS.get(v.world);
			if (m != null && v.world.equals(p.getWorld().getUID())) {
				boolean late = System.nanoTime() - start > (long) (config.tickBudgetMs * 1_000_000);
				Caves.collect(v);
				Caves.tickViewer(v, p, m, v.exemptNow, late);
				if (v.rehide != null) rehideSome(v, p, late ? 4 : REHIDE_PER_TICK);
			}
		} catch (Throwable t) {
			problem(t);
		}
		ship(v, p);
	}

	// ---------------------------------------------------------------- the held packets

	/** Handles this player's held packets, in order. */
	private static void drain(Viewer v, Player p) {
		for (int i = v.unknown.size() - 1; i >= 0; i--) {
			Viewer.Unknown u = v.unknown.get(i);
			if (tick < u.at()) continue;
			v.unknown.remove(i);
			release(v, u.id(), u.held());
		}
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
				// fail-open: send it as it came
				if (o instanceof Viewer.ChunkIn c) o = c.chunk();
				if (o instanceof PacketWrapper<?> pw) {
					pw.buffer = null; // the network thread's, long since used for something else
					send(v, p, pw);
				} else if (o instanceof Viewer.Request r && r.held() != null) {
					release(v, r.id(), r.held());
				}
			}
		}
	}

	private static void worldChanged(Viewer v, Player p) {
		CaveMap old = v.world == null ? null : MAPS.get(v.world);
		if (old != null) for (long key : v.sentChunks) old.unwatch(key);
		v.resetBlocks();
		// Entities hidden through Bukkit stay hidden across worlds: give them back, they're checked again when they come.
		Plugin pl = plugin;
		// (Not with show(): one still close by, after dying say, would be sent without being checked.)
		List<UUID> hidden = new ArrayList<>(v.hiddenUuids);
		v.hiddenUuids.clear();
		v.riders.clear();
		v.tags.clear();
		v.resetEntities();
		if (pl != null) for (UUID u : new ArrayList<>(v.taken.keySet())) giveBack(v, p, pl, u);
		for (UUID u : hidden) {
			Entity e = find(u);
			if (e == null || pl == null) continue;
			try {
				p.showEntity(pl, e);
			} catch (Throwable ignored) {
				// gone or in another region
			}
		}
	}

	private static void handle(Viewer v, Player p, CaveMap m, boolean ex, Object o) {
		if (o instanceof Viewer.Request r) {
			request(v, p, m, ex, r, false);
		} else if (o instanceof Viewer.Destroyed d) {
			for (int id : d.ids()) {
				Viewer.Pair pair = v.pairs.get(id);
				if (pair != null) forget(v, p, pair);
			}
		} else if (o instanceof Viewer.Particles w) {
			if (ex || (!Caves.covered(v.caves, m.minSection, w.x(), w.y(), w.z()) && !byHiddenPlayer(v, w.x() + 0.5, w.y() + 0.5, w.z() + 0.5))) {
				send(v, w.packet());
			}
		} else if (o instanceof Viewer.ChunkIn w) {
			chunk(v, p, m, ex, w);
		} else if (o instanceof WrapperPlayServerUnloadChunk w) {
			long key = Keys.chunk(w.getChunkX(), w.getChunkZ());
			if (v.sentChunks.remove(key)) m.unwatch(key);
			v.clearChunk(key);
			v.caves.covered.remove(key);
			v.caves.kept.remove(key);
			v.caves.pending.remove(key);
			v.caves.pendingCount.remove(key);
			send(v, p, new WrapperPlayServerUnloadChunk(w.getChunkX(), w.getChunkZ()));
		} else if (o instanceof WrapperPlayServerBlockChange w) {
			Vector3i at = w.getBlockPosition();
			int id = blockChange(v, p, m, ex, at.getX(), at.getY(), at.getZ(), w.getBlockId());
			if (id >= 0) send(v, p, new WrapperPlayServerBlockChange(at, id));
		} else if (o instanceof WrapperPlayServerMultiBlockChange w) {
			Vector3i sp = w.getChunkPosition();
			var blocks = w.getBlocks();
			short[] where = new short[blocks.length];
			int[] ids = new int[blocks.length];
			int n = 0;
			for (var b : blocks) {
				int x = (sp.getX() << 4) + (b.getX() & 15), y = (sp.getY() << 4) + (b.getY() & 15), z = (sp.getZ() << 4) + (b.getZ() & 15);
				int id = blockChange(v, p, m, ex, x, y, z, b.getBlockId());
				if (id < 0) continue;
				where[n] = Keys.rel(x, y, z);
				ids[n++] = id;
			}
			sendSection(v, p, sp.getX(), sp.getY(), sp.getZ(), where, ids, n);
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
			} else if (w.getType() == 2001) {
				breakSound(v, p, at, w.getData());
			}
		} else if (o instanceof Viewer.EntitySound es) {
			var w = es.sound();
			Viewer.Pair pair = v.pairs.get(w.getEntityId());
			if (pair == null || pair.entity == null) return;
			if (pair.visible) {
				send(v, p, new WrapperPlayServerEntitySoundEffect(w.getSound(), w.getSoundCategory(), w.getEntityId(), w.getVolume(), w.getPitch(), w.getSeed()));
				return;
			}
			Location l = pair.entity.getLocation();
			send(v, p, new WrapperPlayServerSoundEffect(w.getSound(), w.getSoundCategory(), blur(l.getX(), l.getY(), l.getZ()), w.getVolume(), w.getPitch(), w.getSeed()));
		} else if (o instanceof Viewer.Pickup w) {
			Viewer.Pair pair = v.pairs.get(w.collector());
			if (pair == null || pair.entity == null) return;
			Location l = pair.entity.getLocation();
			float r = RANDOM.nextFloat() - RANDOM.nextFloat();
			send(v, p, new WrapperPlayServerSoundEffect(w.orb() ? Sounds.ENTITY_EXPERIENCE_ORB_PICKUP : Sounds.ENTITY_ITEM_PICKUP, SoundCategory.PLAYER,
					blur(l.getX(), l.getY(), l.getZ()), w.orb() ? 0.1F : 0.2F, w.orb() ? r * 0.35F + 0.9F : r * 1.4F + 2.0F, RANDOM.nextLong()));
		} else if (o instanceof Viewer.Explosion w) {
			double x = w.at().getX(), y = w.at().getY(), z = w.at().getZ();
			if (ex || explosionSeen(v, p, m, x, y, z)) {
				send(v, w.packet());
			} else if (w.sound() != null) {
				// Still heard, but not where exactly. Same volume and pitch as the game gives it.
				send(v, p, new WrapperPlayServerSoundEffect(w.sound(), SoundCategory.BLOCK, blur(x, y, z), 4.0F,
						(1.0F + (RANDOM.nextFloat() - RANDOM.nextFloat()) * 0.2F) * 0.7F, RANDOM.nextLong()));
			}
		} else if (o instanceof WrapperPlayServerAcknowledgeBlockChanges w) {
			send(v, p, new WrapperPlayServerAcknowledgeBlockChanges(w.getSequence()));
		} else if (o instanceof WrapperPlayServerBlockBreakAnimation w) {
			Vector3i at = w.getBlockPosition();
			if (!v.isEntityHidden(w.getEntityId()) && !hiddenBlock(v, m, at.getX(), at.getY(), at.getZ())) {
				if (w.getDestroyStage() >= 0 && w.getDestroyStage() < 10) v.cracks.add(w.getEntityId());
				else v.cracks.remove(w.getEntityId());
				send(v, p, new WrapperPlayServerBlockBreakAnimation(w.getEntityId(), at, w.getDestroyStage()));
			} else {
				cracksOff(v, p, w.getEntityId());
			}
		}
	}

	/**
	 * Someone digging went out of sight: the cracks this player was sent are taken off, or they'd stay for 20 seconds.
	 * (The client goes by the id when it removes them, not the spot.)
	 */
	private static void cracksOff(Viewer v, Player p, int id) {
		if (v.cracks.remove(id)) send(v, p, new WrapperPlayServerBlockBreakAnimation(id, new Vector3i(0, 0, 0), (byte) -1));
	}

	private static final java.util.Random RANDOM = new java.util.Random();

	/** Blocks breaking out of sight are still heard (the packet itself would show the particles too). */
	private static void breakSound(Viewer v, Player p, Vector3i at, int blockId) {
		var data = SpigotConversionUtil.toBukkitBlockData(WrappedBlockState.getByGlobalId(blockId));
		if (data == null || data.getMaterial().isAir()) return;
		var g = data.getSoundGroup();
		Vector3d b = blur(at.getX() + 0.5, at.getY() + 0.5, at.getZ() + 0.5);
		p.playSound(new Location(p.getWorld(), b.getX(), b.getY(), b.getZ()), g.getBreakSound(), org.bukkit.SoundCategory.BLOCKS, (g.getVolume() + 1) / 2, g.getPitch() * 0.8F);
	}

	private static boolean explosionSeen(Viewer v, Player p, CaveMap m, double x, double y, double z) {
		if (hiddenBlock(v, m, Keys.floor(x), Keys.floor(y), Keys.floor(z))) return false;
		LineOfSight.Origins o = origins(v, p, m);
		double r = 0.5;
		return LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), x, y, z, x, y, z) <= config.alwaysVisibleDistance
				|| LineOfSight.canSeeBox(o, m, x - r, y - r, z - r, x + r, y + r, z + r, o.count, o.main);
	}

	/** Is this at a player who's hidden from them? */
	private static boolean byHiddenPlayer(Viewer v, double x, double y, double z) {
		if (v.hiddenEntityCount() == 0) return false;
		for (Viewer.Pair pair : v.pairs.values()) if (!pair.visible && pair.entity instanceof Player t && near(t, x, y, z)) return true;
		return false;
	}

	private static boolean near(Entity e, double x, double y, double z) {
		Location l = e.getLocation();
		return Math.abs(l.getX() - x) <= 1.5 && Math.abs(l.getZ() - z) <= 1.5 && l.getY() - y <= 1.5 && y - l.getY() <= 2.5;
	}

	/** Where something hidden is heard from: the middle of the grid square it's in. */
	private static Vector3d blur(double x, double y, double z) {
		if (!config.fuzzSounds) return new Vector3d(x, y, z);
		double g = config.soundGrid;
		return new Vector3d(Math.floor(x / g) * g + g / 2, Math.floor(y / g) * g + g / 2, Math.floor(z / g) * g + g / 2);
	}

	static void send(Viewer v, Player p, PacketWrapper<?> w) {
		send(v, w);
	}

	/** Queues something for this player: a packet, one as raw bytes, or a ChunkOut. It goes out with the next ship(). */
	private static void send(Viewer v, Object packet) {
		ownPackets++;
		v.ownPackets++;
		v.out.add(packet);
	}

	/** Handed to network threads and not written yet. */
	private static final AtomicInteger UNDERWAY = new AtomicInteger();

	/** Hands what's queued for this player to their network thread, which writes it down and sends it in one go. */
	static void ship(Viewer v, Player p) {
		if (v.out.isEmpty()) return;
		Object[] list = v.out.toArray();
		v.out.clear();
		v.outChunk = false;
		User known = v.user, u = known != null ? known : PacketEvents.getAPI().getPlayerManager().getUser(p);
		if (u == null || !inLoop(u, () -> write(u, list))) {
			// They just left.
			for (Object o : list) if (!(o instanceof PacketWrapper<?>) && !(o instanceof ChunkOut)) ByteBufHelper.release(o);
		}
	}

	/** Entities go out right away, not with the rest of the tick: the chunks they're in have to be on their way before that. */
	private static void chunksFirst(Viewer v) {
		Player p = v.player;
		if (v.outChunk && p != null) ship(v, p);
	}

	private static boolean inLoop(User u, Runnable r) {
		UNDERWAY.incrementAndGet();
		try {
			ChannelHelper.runInEventLoop(u.getChannel(), () -> {
				try {
					r.run();
				} finally {
					UNDERWAY.decrementAndGet();
				}
			});
			return true;
		} catch (Throwable t) {
			UNDERWAY.decrementAndGet();
			return false;
		}
	}

	/** On the player's network thread. */
	private static void write(User u, Object[] list) {
		for (Object o : list) {
			try {
				if (o instanceof ChunkOut c) {
					try {
						o = c.finish();
					} catch (Throwable t) {
						problem(t); // fail-open: as it came
						c.chunk().buffer = null;
						o = c.chunk();
					}
				}
				if (o instanceof PacketWrapper<?> w) u.writePacketSilently(w);
				else u.writePacketSilently(o);
			} catch (Throwable t) {
				problem(t);
			}
		}
		u.flushPackets();
	}

	/** Swapped-out chest etc., or a block in a hidden cave the player got as fill. */
	private static boolean hiddenBlock(Viewer v, CaveMap m, int x, int y, int z) {
		return v.isBlockHidden(Keys.pos(x, y, z)) || Caves.covered(v.caves, m.minSection, x, y, z);
	}

	// ---------------------------------------------------------------- entities

	/** Most blocks a player is looked for ahead of where they are. */
	private static final double MAX_AHEAD = 12;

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
			if (speed > 0.03) {
				int ticks = Math.max(2, Math.min(8, p.getPing() / 50 + 2));
				double len = Math.min(speed * ticks, MAX_AHEAD);
				// Fast (elytra, falling with a mace): halfway there too, or what they pass on the way comes late.
				if (len > 4) LineOfSight.addClipped(o, occ, ex, ey, ez, vx / speed, vy / speed, vz / speed, len / 2, 0.1);
				LineOfSight.addClipped(o, occ, ex, ey, ez, vx / speed, vy / speed, vz / speed, len, 0.1);
			}
		}
		o.main = o.count;
		if (config.thirdPersonCameras) {
			Vector look = eyeLoc.getDirection();
			LineOfSight.addClipped(o, occ, ex, ey, ez, -look.getX(), -look.getY(), -look.getZ(), 4.0, 0.5);
			LineOfSight.addClipped(o, occ, ex, ey, ez, look.getX(), look.getY(), look.getZ(), 4.0, 0.5);
		}
		return o;
	}

	private static Entity root(Entity e) {
		Entity r = e;
		for (int i = 0; i < 16 && r.getVehicle() != null; i++) r = r.getVehicle();
		return r;
	}

	/** The team they're in, if it's one that keeps together: on the same rank's team you can still hurt each other. */
	private static @Nullable Team team(Player viewer, Entity e) {
		String entry = e instanceof Player pl ? pl.getName() : e.getUniqueId().toString();
		Team t = viewer.getScoreboard().getEntryTeam(entry);
		return t == null || t.allowFriendlyFire() ? null : t;
	}

	/** Things a player is always allowed to see, walls or not. */
	static boolean alwaysShow(Viewer v, Player viewer, Entity target) {
		Entity root = root(target);
		if (root == root(viewer)) return true; // riding together
		if (config.showGlowing && (target.isGlowing() || root.isGlowing())) return true;
		if (target instanceof org.bukkit.entity.Projectile shot && shot.getShooter() == viewer) return true; // their own arrow or pearl
		if (config.showTeammates) {
			try {
				Team a = team(viewer, viewer);
				if (a != null && a.equals(team(viewer, target))) return true;
				if (target instanceof Tameable pet && pet.isTamed()) {
					AnimalTamer owner = pet.getOwner();
					if (owner != null && owner.getUniqueId().equals(viewer.getUniqueId())) return true;
					if (a != null && owner instanceof Player op && a.equals(team(viewer, op))) return true;
				}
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

	/** alwaysShow() for the target or anyone riding with it: they're shown together, and a rider without its mount is stuck. */
	private static boolean alwaysShowGroup(Viewer v, Player viewer, Entity target) {
		if (alwaysShow(v, viewer, target)) return true;
		Entity root = root(target);
		if (root == target && target.getPassengers().isEmpty()) return false;
		List<Entity> group = new ArrayList<>();
		riders(root, group);
		for (Entity m : group) if (m != target && alwaysShow(v, viewer, m)) return true;
		return false;
	}

	/** This entity and everyone riding on it. */
	private static void riders(Entity e, List<Entity> into) {
		into.add(e);
		for (Entity r : e.getPassengers()) riders(r, into);
	}

	/** The box we test: the entity with its riders, a bit of padding, stretched the way it's moving. */
	private static BoundingBox entityBox(Viewer.Pair pair, Entity target, CaveMap occ) {
		Entity root = root(target);
		BoundingBox box = root.getBoundingBox().clone();
		for (Entity rider : root.getPassengers()) {
			box.union(rider.getBoundingBox());
			for (Entity r2 : rider.getPassengers()) box.union(r2.getBoundingBox());
		}
		Location l = target.getLocation();
		if (target instanceof Player pl && (pl.getPose() == Pose.SWIMMING || pl.getPose() == Pose.FALL_FLYING)) {
			// Lying flat, their body is longer than the box the game uses for it. Not so far that it pokes through a wall.
			double yaw = Math.toRadians(l.getYaw()), dx = Math.abs(Math.sin(yaw)) * 0.6, dz = Math.abs(Math.cos(yaw)) * 0.6;
			box.expand(dx, 0, dz);
		}
		double mx = 0, my = 0, mz = 0;
		Viewer mover = target instanceof Player ? VIEWERS.get(target.getUniqueId()) : null;
		if (mover != null) {
			mx = mover.moveX;
			my = mover.moveY;
			mz = mover.moveZ;
			// Only as far as they can go: someone flying at a wall isn't on the other side of it.
			double len = Math.sqrt(mx * mx + my * my + mz * mz) * 2;
			if (len > 0.03) {
				double k = LineOfSight.free(occ, l.getX(), l.getY() + target.getHeight() / 2, l.getZ(), mx * 2 / len, my * 2 / len, mz * 2 / len, len) / len;
				mx *= k;
				my *= k;
				mz *= k;
			}
		} else if (pair.hasLast) {
			mx = l.getX() - pair.lastX;
			my = l.getY() - pair.lastY;
			mz = l.getZ() - pair.lastZ;
			if (mx * mx + my * my + mz * mz > 100) mx = my = mz = 0; // teleported, not moving
			double ticks = Math.max(1, tick - pair.lastTick); // far ones aren't checked every tick
			mx /= ticks;
			my /= ticks;
			mz /= ticks;
		}
		pair.lastX = l.getX();
		pair.lastY = l.getY();
		pair.lastZ = l.getZ();
		pair.lastTick = tick;
		pair.hasLast = true;
		box.expand(config.entityPadding);
		box.expand(mx * 2, my * 2, mz * 2, 1.0);
		return box;
	}

	/** Whether two players are in the same air, for both of them. */
	private static final class Air {
		long tick, from, to;
		boolean yes;
	}

	private static final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Air> AIR = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	/** Most blocks to look at for this in a tick, all players together (about a millisecond). */
	private static final int AIR_STEPS = 20000;
	private static long airTick;
	private static int airSteps;

	/**
	 * Players close by in the same open air stay in sight, also round a corner or behind a wall: without Anti-ESP you'd
	 * see their name tag there. Not while they sneak or are invisible, there's no tag to see then.
	 */
	private static boolean sameAir(Player viewer, Entity target, CaveMap occ) {
		if (config.sameAirDistance <= 0) return false;
		if (root(target) == target && target.getPassengers().isEmpty()) return target instanceof Player t && airBetween(viewer, t, occ);
		// Riding together: the same for each of them.
		List<Entity> group = new ArrayList<>();
		riders(root(target), group);
		for (Entity m : group) if (m instanceof Player t && airBetween(viewer, t, occ)) return true;
		return false;
	}

	private static boolean airBetween(Player viewer, Player p, CaveMap occ) {
		double max = config.sameAirDistance;
		if (p == viewer || p.isSneaking() || p.isInvisible() || viewer.getLocation().distanceSquared(p.getLocation()) > max * max) return false;
		Location va = viewer.getEyeLocation(), vb = p.getEyeLocation();
		long a = Keys.pos(va.getBlockX(), va.getBlockY(), va.getBlockZ()), b = Keys.pos(vb.getBlockX(), vb.getBlockY(), vb.getBlockZ());
		boolean swap = viewer.getEntityId() > p.getEntityId();
		long key = (long) (swap ? p : viewer).getEntityId() << 32 | (swap ? viewer : p).getEntityId() & 0xffffffffL;
		airTurn();
		long from = swap ? b : a, to = swap ? a : b;
		Air r = AIR.get(key);
		// No, but one of them moved since: asked again soon, their name tag may have to come back.
		if (r != null && tick - r.tick < (r.yes || (r.from == from && r.to == to) ? 10 : 2)) return r.yes;
		if (airSteps > AIR_STEPS) return r != null && r.yes;
		boolean yes = dev.wardenworks.antiesp.los.SameAir.connected(occ, va.getX(), va.getY(), va.getZ(), vb.getX(), vb.getY(), vb.getZ());
		airSteps += dev.wardenworks.antiesp.los.SameAir.steps();
		if (r == null) AIR.put(key, r = new Air());
		r.tick = tick;
		r.from = from;
		r.to = to;
		r.yes = yes;
		return yes;
	}

	/** Things on the ground close by in the same open air show too, not only the ones in sight. */
	private static boolean sameAirItem(Player p, Viewer.Pair pair, Entity item, CaveMap occ) {
		double max = config.sameAirDistance;
		if (max <= 0 || !(item instanceof org.bukkit.entity.Item)) return false;
		Location eye = p.getEyeLocation(), at = item.getLocation();
		if (eye.distanceSquared(at) > max * max) return false;
		long from = Keys.pos(eye.getBlockX(), eye.getBlockY(), eye.getBlockZ()), to = Keys.pos(at.getBlockX(), at.getBlockY(), at.getBlockZ());
		if (tick - pair.airAt < (pair.airFrom == from && pair.airTo == to ? 40 : pair.airYes ? 15 : 8)) return pair.airYes;
		airTurn();
		if (airSteps > AIR_STEPS / 2) return pair.airYes; // the rest is for players
		pair.airAt = tick;
		pair.airFrom = from;
		pair.airTo = to;
		pair.airYes = dev.wardenworks.antiesp.los.SameAir.touches(occ, eye.getX(), eye.getY(), eye.getZ(), at.getBlockX(), at.getBlockY(), at.getBlockZ(), 2000);
		airSteps += dev.wardenworks.antiesp.los.SameAir.steps();
		return pair.airYes;
	}

	/** Chests etc. close by that touch the air you're in show too, not only the ones in sight. */
	private static boolean sameAirBlock(Player p, CaveMap occ, int x, int y, int z, Viewer.Hidden h) {
		double max = config.sameAirDistance;
		if (max <= 0) return false;
		Location eye = p.getEyeLocation();
		double dx = eye.getX() - x - 0.5, dy = eye.getY() - y - 0.5, dz = eye.getZ() - z - 0.5;
		if (dx * dx + dy * dy + dz * dz > max * max) return false;
		long from = Keys.pos(eye.getBlockX(), eye.getBlockY(), eye.getBlockZ());
		// The same spot as last time: only asked again now and then (something may have been dug open).
		if (tick - h.airAt < (h.airFrom == from ? 40 : 8)) return false;
		airTurn();
		if (airSteps > AIR_STEPS / 2) return false; // the rest is for players
		h.airAt = tick;
		h.airFrom = from;
		boolean yes = dev.wardenworks.antiesp.los.SameAir.touches(occ, eye.getX(), eye.getY(), eye.getZ(), x, y, z, 2000);
		airSteps += dev.wardenworks.antiesp.los.SameAir.steps();
		return yes;
	}

	private static void airTurn() {
		if (airTick == tick) return;
		airTick = tick;
		airSteps = 0;
		if (tick % 200 == 0) AIR.values().removeIf(old -> tick - old.tick > 200);
	}

	/**
	 * Whether to look at every part of them (the fine look) or only the middle and the corners. The fine one costs far
	 * more and most of what's checked is behind solid walls, so not every check does it.
	 * 0 = no, 1 = from the eyes, 2 = from the F5 cameras too (players only).
	 */
	private static int fineTurn(Entity e, int looks, double distSq) {
		int turn = looks + e.getEntityId();
		if (!(e instanceof Player)) return turn % 3 == 0 ? 1 : 0;
		return turn % 3 == 0 || distSq <= 32 * 32 ? 2 : (turn & 1) == 0 ? 1 : 0;
	}

	private static long boxHash(BoundingBox b) {
		long h = Double.doubleToLongBits(b.getMinX());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMinY());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMinZ());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMaxX());
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.getMaxY());
		return h * 1_000_003L ^ Double.doubleToLongBits(b.getMaxZ());
	}

	/**
	 * Is all the air this is in still hidden from the player (stone on their side)? Then there's nothing of it to see, and
	 * no need to look. Most of what lives underground is in caves nobody nearby has seen.
	 */
	private static boolean inTheDark(Viewer v, CaveMap m, BoundingBox b) {
		if (v.caves.covered.isEmpty()) return false;
		int x0 = Keys.floor(b.getMinX()), y0 = Keys.floor(b.getMinY()), z0 = Keys.floor(b.getMinZ());
		int x1 = Keys.floor(b.getMaxX()), y1 = Keys.floor(b.getMaxY()), z1 = Keys.floor(b.getMaxZ());
		if ((x1 - x0 + 1L) * (y1 - y0 + 1L) * (z1 - z0 + 1L) > 1000) return false;
		boolean any = false;
		for (int y = y0; y <= y1; y++) {
			for (int z = z0; z <= z1; z++) {
				for (int x = x0; x <= x1; x++) {
					if (!m.open(x, y, z)) continue;
					if (!Caves.covered(v.caves, m.minSection, x, y, z)) return false;
					any = true;
				}
			}
		}
		return any;
	}

	private static boolean entityLos(Viewer v, LineOfSight.Origins o, CaveMap occ, BoundingBox b, Entity target, int fine) {
		checks++;
		double d = LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(), b.getMaxZ());
		if (d <= config.alwaysVisibleDistance) return true;
		// Players from every camera, also a bit further away. The rest close by, and finely only from the eyes.
		boolean player = target instanceof Player;
		Entity root = root(target);
		List<Entity> group = null;
		if (root != target || !target.getPassengers().isEmpty()) {
			group = new ArrayList<>();
			riders(root, group);
			for (Entity m : group) player |= m instanceof Player;
		}
		int all = d <= (player ? 48 : 32) ? o.count : o.main;
		if (!inTheDark(v, occ, b)
				&& LineOfSight.canSeeBox(o, occ, b.getMinX(), b.getMinY(), b.getMinZ(), b.getMaxX(), b.getMaxY(), b.getMaxZ(), all, fine == 0 ? 0 : fine == 2 && player ? all : o.main)) return true;
		if (group == null) return tagInSight(o, occ, target, d, all);
		// Riding together: the same look for each of them, or a player would be shown without what they ride.
		for (Entity m : group) if (tagInSight(o, occ, m, d, all)) return true;
		return false;
	}

	/**
	 * Name tags count too: vanilla draws them 0.5 above the head, a bit higher with a score under it, out to 64 blocks
	 * (32 sneaking). Players have one, and so has anything with a name that always shows (text made of armor stands,
	 * whose stand is often down in the floor).
	 */
	private static boolean tagInSight(LineOfSight.Origins o, CaveMap occ, Entity e, double d, int origins) {
		if (d >= (e instanceof Player pl && pl.isSneaking() ? 32 : 64)) return false;
		if (e instanceof Player pl ? pl.isInvisible()
				: !e.isCustomNameVisible() || e.getCustomName() == null || (e instanceof LivingEntity le && le.isInvisible() && !(e instanceof ArmorStand))) return false;
		double top = e.getBoundingBox().getMaxY();
		Location l = e.getLocation();
		return LineOfSight.canSeeTag(o, occ, l.getX(), l.getZ(), top + 0.5, top + 0.8, origins);
	}

	/** Can the player see this entity, reusing the last answer when neither side moved and no blocks changed. */
	private static boolean seen(Viewer v, Player p, Viewer.Pair pair, Entity target, CaveMap occ) {
		if (alwaysShowGroup(v, p, target)) return true;
		LineOfSight.Origins o = origins(v, p, occ);
		BoundingBox box = entityBox(pair, target, occ);
		long sig = o.signature() * 31 + boxHash(box);
		int fine = pair.visible ? 2 : fineTurn(target, ++pair.looks, target.getLocation().distanceSquared(p.getLocation()));
		if (pair.sig == sig && (pair.lastFine >= fine || pair.lastResult) && tick - pair.checkedAt < MAX_REUSE && !occ.changes.changedSince(pair.checkedAt,
				Math.min(o.min(0), box.getMinX()) - 1, Math.min(o.min(2), box.getMinZ()) - 1,
				Math.max(o.max(0), box.getMaxX()) + 1, Math.max(o.max(2), box.getMaxZ()) + 1)) {
			skips++;
			return pair.lastResult || sameAir(p, target, occ) || sameAirItem(p, pair, target, occ);
		}
		boolean r = entityLos(v, o, occ, box, target, fine);
		pair.sig = sig;
		pair.lastFine = fine;
		pair.checkedAt = tick;
		pair.lastResult = r;
		return r || sameAir(p, target, occ) || sameAirItem(p, pair, target, occ);
	}

	/**
	 * Ticks until the next check. Hidden: close by every tick, far ones less often, players sooner than the rest.
	 * In sight they only need checking for the hide delay; just out of sight, often enough to notice them coming back.
	 */
	private static int entityInterval(Entity e, double distSq, boolean visible, boolean seen) {
		boolean player = e instanceof Player;
		if (visible) return seen ? player ? 5 : 10 : player ? 2 : 5;
		if (player) return distSq <= 32 * 32 ? 1 : distSq <= 64 * 64 ? 2 : 4;
		if (e instanceof org.bukkit.entity.Projectile) return distSq <= 64 * 64 ? 1 : 2; // fast, and there are few
		if (e instanceof org.bukkit.entity.Item || e instanceof org.bukkit.entity.ExperienceOrb) return distSq <= 16 * 16 ? 2 : distSq <= 32 * 32 ? 4 : distSq <= 64 * 64 ? 10 : 20;
		return distSq <= 16 * 16 ? 1 : distSq <= 32 * 32 ? 2 : distSq <= 64 * 64 ? 4 : 8;
	}

	private static void hide(Viewer v, Player p, Entity e) {
		Plugin pl = plugin;
		if (pl == null) return;
		if (!e.isVisibleByDefault()) {
			// Another plugin decides who sees this one, and hideEntity does nothing on it: left alone.
			Viewer.Pair pair = v.pairs.get(e.getEntityId());
			if (pair != null) v.setVisible(pair, true);
			return;
		}
		PacketHandler.setState(v, e.getEntityId(), Viewer.HIDDEN);
		v.shownUuids.remove(e.getUniqueId());
		if (e instanceof Player) {
			hidePlayer(v, p, pl, e);
			return;
		}
		v.hiddenUuids.add(e.getUniqueId());
		try {
			p.hideEntity(pl, e);
			cracksOff(v, p, e.getEntityId());
			hideRiders(v, p, pl, e, e.getUniqueId());
		} catch (Throwable t) {
			// Folia: the entity is in another region. Fail-open: it stays shown.
			PacketHandler.setState(v, e.getEntityId(), Viewer.VISIBLE);
			v.hiddenUuids.remove(e.getUniqueId());
			v.shownUuids.add(e.getUniqueId());
			Viewer.Pair pair = v.pairs.get(e.getEntityId());
			if (pair != null) v.setVisible(pair, true);
		}
	}

	/**
	 * Players are only kept off the client, not hidden through Bukkit: that one also mutes them (footsteps, placing and
	 * breaking blocks), and to other plugins they'd be gone (/msg, /tpa, tab completion). Every packet about them is
	 * dropped by PacketHandler. Other plugins get the "remove" and the event they'd get from Bukkit, so things they put
	 * on a player (a name tag of their own) go too.
	 */
	private static void hidePlayer(Viewer v, Player p, Plugin pl, Entity e) {
		User u = v.user;
		if (u != null) {
			ownPackets++;
			v.ownPackets++;
			// Twice, so PacketHandler can tell it from the server's (and takes one off).
			u.sendPacket(new WrapperPlayServerDestroyEntities(e.getEntityId(), e.getEntityId()));
		}
		cracksOff(v, p, e.getEntityId());
		hideRiders(v, p, pl, e, e.getUniqueId());
		try {
			Platform.untracked(p, e);
		} catch (Throwable t) {
			problem(t);
		}
	}

	/**
	 * Fishing lines and leads of a player who was hidden: the client threw the line away when their player went, and
	 * the lead still hangs on the old one. Both are sent again.
	 */
	private static void relink(Viewer v, Player p, Plugin pl, Player shown) {
		try {
			Viewer t = VIEWERS.get(shown.getUniqueId());
			Entity hook = t == null ? null : t.hook;
			if (hook != null && !hook.isValid()) t.hook = hook = null;
			if (hook != null && hook.getWorld() == p.getWorld() && p.canSee(hook)) {
				if (Rules.hideableEntity(hook)) {
					if (!v.blocked.contains(hook.getEntityId())) resend(v, p, hook);
				} else {
					p.hideEntity(pl, hook);
					p.showEntity(pl, hook);
				}
			}
			for (Entity on : shown.getNearbyEntities(16, 16, 16)) {
				if (on instanceof LivingEntity le && le.isLeashed() && shown.equals(le.getLeashHolder()) && !v.isEntityHidden(on.getEntityId())) {
					send(v, p, new WrapperPlayServerAttachEntity(on.getEntityId(), shown.getEntityId(), true));
				}
			}
		} catch (Throwable ignored) {
			// Folia: another region
		}
	}

	private static void show(Viewer v, Player p, Entity e) {
		Plugin pl = plugin;
		if (pl == null) return;
		if (e instanceof Player t) {
			resend(v, p, e);
			relink(v, p, pl, t);
			return;
		}
		PacketHandler.setState(v, e.getEntityId(), Viewer.VISIBLE);
		v.shownUuids.add(e.getUniqueId());
		v.hiddenUuids.remove(e.getUniqueId());
		chunksFirst(v);
		try {
			p.showEntity(pl, e);
		} catch (Throwable t) {
			problem(t);
		}
		showRiders(v, p, pl, e.getUniqueId());
		if (!p.canSee(e)) hiddenByOthers(v, p, e);
	}

	/**
	 * We're done hiding it, but another plugin (vanish) hides it as well. When that one shows it again it's checked like
	 * anything new.
	 */
	private static void hiddenByOthers(Viewer v, Player p, Entity e) {
		int id = e.getEntityId();
		v.net.remove(id);
		v.blocked.remove(id);
		v.shownUuids.remove(e.getUniqueId());
		Viewer.Pair pair = v.pairs.get(id);
		if (pair != null) v.removePair(pair);
	}

	/**
	 * Riders we don't check on their own (a name tag made of a text display, say) go with what they ride. Left alone,
	 * the client drops them off when their mount goes and they float where it was hidden, and they'd give it away.
	 */
	private static void hideRiders(Viewer v, Player p, Plugin pl, Entity e, UUID root) {
		for (Entity r : e.getPassengers()) {
			if (r instanceof Player || Rules.hideableEntity(r)) continue; // checked on their own
			hideRider(v, p, pl, r, root);
			hideRiders(v, p, pl, r, root);
		}
		if (e instanceof Player t) {
			for (org.bukkit.entity.TextDisplay tag : tagsOf(t)) {
				hideRider(v, p, pl, tag, root);
				if (v.riders.containsKey(tag.getUniqueId())) v.tags.put(tag.getUniqueId(), tick);
			}
		}
	}

	private static void hideRider(Viewer v, Player p, Plugin pl, Entity r, UUID root) {
		if (!r.isVisibleByDefault()) {
			takeBack(v, p, r, root);
		} else if (!v.riders.containsKey(r.getUniqueId()) && v.hiddenUuids.add(r.getUniqueId())) {
			v.riders.put(r.getUniqueId(), root);
			try {
				p.hideEntity(pl, r);
			} catch (Throwable t) {
				v.riders.remove(r.getUniqueId());
				v.hiddenUuids.remove(r.getUniqueId());
			}
		}
	}

	/** A player's name tags that follow them, as of `at`. */
	private record Tags(long at, List<org.bukkit.entity.TextDisplay> list) {
	}

	private static final java.util.Map<UUID, Tags> TAGS = new java.util.HashMap<>();

	/**
	 * Name tags some plugins move along above a player's head instead of putting them on the player. They have a
	 * teleport duration, to move smoothly: text that just hangs somewhere doesn't, and is left alone.
	 */
	private static List<org.bukkit.entity.TextDisplay> tagsOf(Player t) {
		Tags last = TAGS.get(t.getUniqueId());
		if (last != null && tick - last.at < 5) return last.list;
		List<org.bukkit.entity.TextDisplay> out = new ArrayList<>(2);
		try {
			List<Entity> near = t.getNearbyEntities(3, 4, 3);
			for (Entity n : near) {
				if (!(n instanceof org.bukkit.entity.TextDisplay d) || d.getVehicle() != null || d.getTeleportDuration() <= 0) continue;
				double mine = fromHead(d, t);
				if (mine > 1.5 * 1.5) continue;
				boolean others = false;
				for (Entity o : near) if (o instanceof Player && fromHead(d, o) < mine) others = true;
				if (!others) out.add(d);
			}
		} catch (Throwable ignored) {
			// Folia: another region
		}
		if (tick % 200 == 0) TAGS.values().removeIf(old -> tick - old.at > 200);
		TAGS.put(t.getUniqueId(), new Tags(tick, out));
		return out;
	}

	/** How far (squared) this is from just above their head. */
	private static double fromHead(Entity tag, Entity of) {
		Location a = tag.getLocation(), b = of.getLocation();
		double dx = a.getX() - b.getX(), dy = a.getY() - b.getY() - of.getHeight() - 0.3, dz = a.getZ() - b.getZ();
		return dx * dx + dy * dy + dz * dz;
	}

	/**
	 * A rider another plugin only shows to some players (its own name tag for someone, say): left alone it would hang in
	 * the air where they were hidden. Hidden in that plugin's name, and given back the same way.
	 */
	private static void takeBack(Viewer v, Player p, Entity r, UUID root) {
		if (!p.canSee(r)) return;
		List<Plugin> by = Platform.shownBy(p, r);
		if (by.isEmpty()) return;
		v.riders.put(r.getUniqueId(), root);
		v.taken.put(r.getUniqueId(), by);
		for (Plugin o : by) {
			try {
				p.hideEntity(o, r);
			} catch (Throwable ignored) {
				// that plugin was turned off, or another region
			}
		}
	}

	/** Undoes hiding a rider. */
	private static void giveBack(Viewer v, Player p, Plugin pl, UUID id) {
		v.hiddenUuids.remove(id);
		v.tags.remove(id);
		List<Plugin> by = v.taken.remove(id);
		Entity r = find(id);
		if (r == null) return;
		try {
			if (by == null) p.showEntity(pl, r);
			else for (Plugin o : by) if (o.isEnabled()) p.showEntity(o, r);
		} catch (Throwable ignored) {
			// gone or in another region
		}
	}

	/** Riders that got off since they were hidden: shown again. */
	private static void freeRiders(Viewer v, Player p, Plugin pl, Entity root) {
		for (var it = v.riders.entrySet().iterator(); it.hasNext(); ) {
			var en = it.next();
			if (!en.getValue().equals(root.getUniqueId())) continue;
			Entity r = find(en.getKey());
			Entity on = r;
			for (int i = 0; i < 16 && on != null && on != root; i++) on = on.getVehicle();
			if (on == root) continue;
			Long followed = v.tags.get(en.getKey());
			if (r != null && followed != null && tick - followed < 20) continue; // follows them, doesn't ride
			it.remove();
			giveBack(v, p, pl, en.getKey());
		}
	}

	/** Gives back the riders hidden with root (after root itself, so they get on it again). */
	private static void showRiders(Viewer v, Player p, Plugin pl, UUID root) {
		if (v.riders.isEmpty()) return;
		for (var it = v.riders.entrySet().iterator(); it.hasNext(); ) {
			var en = it.next();
			if (!en.getValue().equals(root)) continue;
			it.remove();
			giveBack(v, p, pl, en.getKey());
		}
	}

	/** Sends an entity again (its first spawn was held back). */
	private static void resend(Viewer v, Player p, Entity e) {
		Plugin pl = plugin;
		if (pl == null) return;
		if (!p.canSee(e)) {
			// Another plugin hid it since: its spawn was taken back already.
			v.net.remove(e.getEntityId());
			v.blocked.remove(e.getEntityId());
			v.held.remove(e.getEntityId());
			Viewer.Pair pair = v.pairs.get(e.getEntityId());
			if (pair != null) v.removePair(pair);
			return;
		}
		long until = System.currentTimeMillis() + 5000;
		PacketHandler.setState(v, e.getEntityId(), Viewer.VISIBLE);
		v.shownUuids.add(e.getUniqueId());
		v.retrack.put(e.getEntityId(), until);
		if (e instanceof Player) v.retrackInfo.put(e.getUniqueId(), until);
		chunksFirst(v);
		try {
			p.hideEntity(pl, e);
			p.showEntity(pl, e);
		} catch (Throwable t) {
			problem(t);
		}
		showRiders(v, p, pl, e.getUniqueId());
	}

	/** Lets a held spawn (and what came after it) through as it was, unless it was taken back or decided since. */
	private static void release(Viewer v, int id, java.util.Queue<Object> held) {
		User u = v.user;
		if (u == null) return;
		chunksFirst(v);
		inLoop(u, () -> {
			try {
				if (v.held.get(id) != held) return;
				PacketHandler.setState(v, id, Viewer.VISIBLE);
				for (Object packet : held) u.sendPacket(packet);
			} catch (Throwable t) {
				problem(t);
			}
		});
	}

	private static @Nullable Entity find(@Nullable UUID uuid) {
		if (uuid == null) return null;
		try {
			return Bukkit.getEntity(uuid);
		} catch (Throwable t) {
			return null;
		}
	}

	/** Older versions send experience orbs without a UUID: looked up by where they are. */
	private static @Nullable Entity find(Player p, Viewer.Request r) {
		if (r.uuid() != null || r.at() == null) return find(r.uuid());
		try {
			for (Entity e : p.getWorld().getNearbyEntities(new Location(p.getWorld(), r.at().getX(), r.at().getY(), r.at().getZ()), 4, 4, 4)) {
				if (e.getEntityId() == r.id()) return e;
			}
		} catch (Throwable ignored) {
			// Folia: another region
		}
		return null;
	}

	/** The network thread held back a spawn (or saw one go out while exempt): decide. */
	private static void request(Viewer v, Player p, CaveMap occ, boolean ex, Viewer.Request r, boolean decide) {
		if (v.net.get(r.id()) == null) return; // taken back before we got here
		Entity e = find(p, r);
		if (e == null || e.getEntityId() != r.id()) {
			// Just removed (that packet is on its way), or never a real entity (another plugin's packet-only NPC): the
			// last kind can't be checked, so it's sent after all.
			if (r.held() != null) v.unknown.add(new Viewer.Unknown(r.id(), r.held(), tick + 2));
			else v.net.remove(r.id());
			return;
		}
		if (e.getWorld() != p.getWorld()) {
			v.held.remove(r.id());
			return; // left through a portal: the server takes it back
		}
		if (!e.isVisibleByDefault()) {
			// Another plugin decides who sees this one, and hide + show does nothing on it: passed on as it came.
			if (r.held() != null) release(v, r.id(), r.held());
			return;
		}
		if (!started) {
			if (r.held() != null) release(v, r.id(), r.held()); // turning off (see stop)
			return;
		}
		if (!r.shown() && !ex && !decide && Rules.hideableEntity(e) && !knownUpTo(p, e, occ) && !alwaysShowGroup(v, p, e)) {
			// After joining or dying, entities can come before the chunks around them: everything would look open.
			v.waiting.add(new Viewer.Waiting(r, tick));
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
		v.schedule(pair, tick + entityInterval(e, e.getLocation().distanceSquared(p.getLocation()), pair.visible, pair.visible));
	}

	/** Most ticks an entity waits for the chunks up to it. */
	private static final int MAX_WAIT = 100;

	/** Are the chunks between the player and this entity known (so it's clear what's in the way)? */
	private static boolean knownUpTo(Player p, Entity e, CaveMap occ) {
		Location a = p.getLocation(), b = e.getLocation();
		double dx = b.getX() - a.getX(), dz = b.getZ() - a.getZ();
		int n = Math.max(1, (int) Math.ceil(Math.max(Math.abs(dx), Math.abs(dz)) / 8));
		for (int i = 0; i <= n; i++) {
			double x = a.getX() + dx * i / n, z = a.getZ() + dz * i / n;
			double side = 6 - 4.0 * i / n; // the lines are this far apart: from the F5 cameras to the sides of its box
			int x0 = Keys.floor(x - side) >> 4, x1 = Keys.floor(x + side) >> 4, z0 = Keys.floor(z - side) >> 4, z1 = Keys.floor(z + side) >> 4;
			if (!occ.known(x0, z0) || !occ.known(x1, z0) || !occ.known(x0, z1) || !occ.known(x1, z1)) return false;
		}
		return true;
	}

	/** Decides about the entities that were waiting for chunks. */
	private static void decideWaiting(Viewer v, Player p, CaveMap occ, boolean ex) {
		List<Viewer.Waiting> list = new ArrayList<>(v.waiting);
		v.waiting.clear();
		for (Viewer.Waiting w : list) {
			Viewer.Request r = w.request();
			boolean undecided = v.pairs.get(r.id()) == null && Byte.valueOf(Viewer.HIDDEN).equals(v.net.get(r.id()));
			if (v.held.get(r.id()) != r.held() && !undecided) continue; // taken back since
			Entity e = find(p, r);
			if (e != null && e.getWorld() == p.getWorld() && !ex && tick - w.since() < MAX_WAIT && !knownUpTo(p, e, occ)) {
				v.waiting.add(w);
				continue;
			}
			try {
				request(v, p, occ, ex, r, true);
			} catch (Throwable t) {
				problem(t);
				release(v, r.id(), r.held());
			}
		}
	}

	/** Exempt now: everything hidden is shown. */
	private static void showAll(Viewer v, Player p) {
		for (Viewer.Pair pair : new ArrayList<>(v.pairs.values())) {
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
				// Players stay blocked until the server takes them off: it still sends the ones who just died, say.
				if (e instanceof Player t && t.isOnline()) v.schedule(pair, tick + 1);
				else dropPair(v, p, pair);
				continue;
			}
			Location el = e.getLocation();
			double dx = here.getX() - el.getX(), dz = here.getZ() - el.getZ();
			if (!(e instanceof Player) && dx * dx + dz * dz > (double) viewBlocks * viewBlocks) {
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
			} else if (!pair.visible && plugin != null) {
				if (e instanceof Player || !e.getPassengers().isEmpty()) hideRiders(v, p, plugin, e, e.getUniqueId()); // got on while it was hidden
				if (!v.riders.isEmpty()) freeRiders(v, p, plugin, e);
			}
			long next = entityInterval(e, el.distanceSquared(here), pair.visible, s);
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
			if (ex || !config.hideBlocks || !BlockTable.hideable(h.realId) || canSeeBlock(v, p, occ, x, y, z, h)
					|| sameAirBlock(p, occ, x, y, z, h)) {
				reveal(v, x, y, z, h.realId);
				continue;
			}
			h.nextCheck = tick + blockInterval(p, x, y, z);
			v.blockQueue.add(h);
		}
		return false;
	}

	private static void dropPair(Viewer v, Player p, Viewer.Pair pair) {
		v.net.remove(pair.id);
		v.blocked.remove(pair.id);
		v.held.remove(pair.id);
		forget(v, p, pair);
	}

	/** Stops following an entity, and leaves nothing of ours behind on it. */
	private static void forget(Viewer v, Player p, Viewer.Pair pair) {
		v.removePair(pair);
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
			if (plugin != null) showRiders(v, p, plugin, e.getUniqueId());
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

	/**
	 * On the edge of a chunk whose neighbor isn't sent yet: that side looks open. The client doesn't draw a chunk before it
	 * has the ones next to it either, so there's nothing to see until then.
	 */
	private static boolean edgeUnknown(CaveMap occ, int x, int z) {
		int cx = x >> 4, cz = z >> 4;
		return (x & 15) == 0 && !occ.known(cx - 1, cz) || (x & 15) == 15 && !occ.known(cx + 1, cz)
				|| (z & 15) == 0 && !occ.known(cx, cz - 1) || (z & 15) == 15 && !occ.known(cx, cz + 1);
	}

	private static boolean canSeeBlock(Viewer v, Player p, CaveMap occ, int x, int y, int z, Viewer.Hidden h) {
		if (edgeUnknown(occ, x, z)) return false; // asked again next time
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
		if (edgeUnknown(occ, x, z)) return false;
		LineOfSight.Origins o = origins(v, p, occ);
		double minX = x, minY = y, minZ = z, maxX = x + 1, maxY = y + 1, maxZ = z + 1;
		int[] other = BlockTable.chestOther(id);
		if (other != null) {
			minX = Math.min(minX, x + other[0]);
			minZ = Math.min(minZ, z + other[1]);
			maxX = Math.max(maxX, x + other[0] + 1);
			maxZ = Math.max(maxZ, z + other[1] + 1);
		}
		// Solid on every side: nobody can see it, from anywhere.
		if (!exposed(occ, x, y, z) && (other == null || !exposed(occ, x + other[0], y, z + other[1]))) return false;
		double d = LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), minX, minY, minZ, maxX, maxY, maxZ);
		if (d <= config.blockAlwaysVisibleDistance) return true;
		if (LineOfSight.canSeeBlockBox(o, occ, minX, minY, minZ, maxX, maxY, maxZ, 2, d <= 32 ? o.count : o.main)) return true;
		return BlockTable.material(id) == Material.BEACON && beamInSight(p, o, occ, x, y, z);
	}

	/** A beacon that's on has a beam you can see from far away, also when the beacon itself is behind something. */
	private static boolean beamInSight(Player p, LineOfSight.Origins o, CaveMap occ, int x, int y, int z) {
		try {
			if (!(p.getWorld().getBlockAt(x, y, z).getState() instanceof org.bukkit.block.Beacon b) || b.getTier() <= 0) return false;
		} catch (Throwable t) {
			return false; // Folia: another region
		}
		for (int up = 4; up <= 64; up *= 2) {
			if (LineOfSight.canSeeBlockBox(o, occ, x, y + up, z, x + 1, y + up + 3, z + 1, 2, o.main)) return true;
		}
		return false;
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
		send(v, new Blocks(sx, sy, sz, where, ids, n));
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
		if (BlockTable.seeThrough(id) && !v.hiddenBlocks.isEmpty()) {
			// Dug open: a hidden block right behind it is looked at this same tick, so it doesn't change in front of them.
			for (int[] d : DIRS) {
				Viewer.Hidden next = v.hiddenBlocks.get(Keys.pos(x + d[0], y + d[1], z + d[2]));
				if (next != null && next.nextCheck > tick) v.addBlock(next.pos, next.chunk, tick, next.realId);
			}
		}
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

	/** A chunk for this player: learn what it looks like, decide what they mustn't have of it, and send the rest. */
	private static void chunk(Viewer v, Player p, CaveMap m, boolean ex, Viewer.ChunkIn in) {
		Column col = in.chunk().getColumn();
		int cx = col.getX(), cz = col.getZ();
		long key = Keys.chunk(cx, cz);
		long[][] see = in.see();
		if (see.length != m.sectionCount) {
			see = java.util.Arrays.copyOf(see, m.sectionCount);
			for (int s = in.see().length; s < see.length; s++) see[s] = Bits.FULL;
		}
		if (v.sentChunks.add(key)) m.watch(key);
		m.chunkSent(key, see);
		v.clearChunk(key);

		long[][] covered = Caves.cover(v, m, key, ex);
		// Chests and the like the player can't see: swapped out (worked out on the real blocks, before the cover).
		LongArrayList swaps = null, hide = in.hide();
		if (config.hideBlocks && !ex) {
			for (int k = 0; k < hide.size(); k++) {
				long h = hide.getLong(k);
				int s = (int) (h >>> 44), i = (int) (h >>> 32) & 4095, id = (int) h, x = i & 15, y = i >> 8, z = i >> 4 & 15;
				if (s >= m.sectionCount || covered != null && Bits.get(covered[s], i)) continue;
				int wx = (cx << 4) + x, wy = ((m.minSection + s) << 4) + y, wz = (cz << 4) + z;
				if (canSeeBlock(v, p, m, wx, wy, wz, id)) continue;
				if (swaps == null) swaps = new LongArrayList();
				swaps.add((long) s << 44 | (long) i << 32 | fakeFor(col.getChunks(), x, s, y, z, id));
				v.addBlock(Keys.pos(wx, wy, wz), key, tick + blockInterval(p, wx, wy, wz), id);
			}
		}
		// Block entities of hidden blocks: kept back until they're shown.
		TileEntity[] tiles = col.getTileEntities(), left = null;
		if (tiles != null && tiles.length > 0 && (covered != null || swaps != null)) {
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
			if (keep.size() != tiles.length) left = keep.toArray(new TileEntity[0]);
		}
		send(v, new ChunkOut(in.chunk(), m, covered == null ? null : covered.clone(), swaps, left));
		v.outChunk = true;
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
				if (near(pair.entity, x, y, z)) {
					fuzz = true;
					break;
				}
			}
		}
		if (!fuzz) return at;
		return blur(x, y, z);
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
