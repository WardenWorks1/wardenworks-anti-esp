package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.Compat;
import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.los.LineOfSight;
import dev.wardenworks.antiesp.los.WorldOccluder;
import dev.wardenworks.antiesp.mixin.ChunkMapAccessor;
import dev.wardenworks.antiesp.mixin.TrackedEntityAccessor;
import dev.wardenworks.antiesp.net.PacketFilter;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The brain of the mod.
 *
 * Entities: vanilla only sends an entity to a player when Entity.broadcastToPlayer says yes. We add
 * "and the player can see it" to that check (see EntityMixin). Every tick we re-check what each player
 * can see and tell vanilla to start or stop sending entities whose answer changed.
 *
 * Blocks: chests and the like are swapped out of chunk data and block updates until the player can see them.
 */
public final class AntiEsp {
	public static final Logger LOG = LoggerFactory.getLogger("WardenWorks Anti-ESP");
	public static final Path CONFIG_FILE = FabricLoader.getInstance().getConfigDir().resolve("wardenworks-anti-esp.json");

	public static Config config = new Config();
	private static @Nullable MinecraftServer server;
	private static final Map<ServerLevel, WorldOccluder> OCCLUDERS = new IdentityHashMap<>();
	private static long tick;
	private static int rotation;
	private static boolean warned;

	// Stats for /antiesp status (rolling over the last 100 ticks).
	private static final long[] tickNanos = new long[100];
	private static long maxNanos;
	public static long checks, skips, flips, budgetHits, reveals, rehides, rehideSent, rehideSkipped, ownPackets;
	/** Anti-ESP's own packets by kind (for the stats and the self test). */
	public static final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<String> ownByKind = new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();

	public static void countOwn(ServerPlayer to, Packet<?> p) {
		ownPackets++;
		view(to).ownPackets++;
		ownByKind.addTo(p.getClass().getSimpleName().replace("Clientbound", "").replace("Packet", ""), 1);
	}
	/** How long the last tick took, in nanoseconds. */
	public static long lastTickNanos;
	/** A cached sight answer is trusted for at most this long, even if nothing seems to have changed. */
	private static final int MAX_REUSE = 100;

	private AntiEsp() {
	}

	// ---------------------------------------------------------------- setup

	/** Reads the config. False when it couldn't be read: the settings in use stay (defaults when the server is starting). */
	public static boolean reload() {
		Config old = config;
		boolean ok = true;
		try {
			config = Config.load(CONFIG_FILE);
		} catch (Exception e) {
			ok = false;
			if (server != null) {
				LOG.error("[Anti-ESP] Couldn't read {}, keeping the settings from before: {}", CONFIG_FILE, e.toString());
			} else {
				LOG.error("[Anti-ESP] Couldn't read {}, using defaults until it's fixed: {}", CONFIG_FILE, e.toString());
				config = new Config();
				config.stats = false; // they may have turned it off, we can't tell
			}
		}
		if (server != null && ok) {
			Rules.load(config, LOG); // (when starting: in start(), once every mod's blocks are there)
			if (!old.hiding().equals(config.hiding())) hidingChanged(old.enabled);
		}
		return ok;
	}

	/** What gets hidden changed while players are on: what they have is brought in line, like when spectator ends. */
	private static void hidingChanged(boolean wasOn) {
		boolean kept = wasOn || windingDown; // was what they have hidden kept track of until now?
		windingDown = !config.enabled && kept;
		Caves.clear();
		for (ServerPlayer p : server.getPlayerList().getPlayers()) {
			ViewerState v = view(p);
			if (kept) v.redoHiding();
			else v.reset();
			v.bypassCheckAt = Long.MIN_VALUE;
			v.wasExempt = true; // the next tick hides everything again
		}
	}

	/** Turned off in the config with things still hidden: true until players have been sent all of it. */
	private static boolean windingDown;

	private static void windDown(List<ServerPlayer> players) {
		for (ServerPlayer p : players) if (view(p).hidesAnything()) return;
		windingDown = false;
		for (ServerPlayer p : players) view(p).reset();
	}

	public static void start(MinecraftServer s) {
		server = s;
		paused = false;
		windingDown = false;
		Rules.load(config, LOG);
		OCCLUDERS.clear();
		Changes.clear();
		Caves.clear();
	}

	public static void stop() {
		Teammates.clear();
		server = null;
		windingDown = false;
		OCCLUDERS.clear();
		Changes.clear();
		Caves.clear();
	}

	/** A world is gone (some mods add and remove worlds while the server runs): let go of it. */
	public static void forgetWorld(ServerLevel level) {
		OCCLUDERS.remove(level);
		Changes.forget(level);
		Caves.forget(level);
	}

	/** A chunk loaded or unloaded: what was read there this tick is old. */
	public static void chunkChanged(ServerLevel level, ChunkPos pos) {
		WorldOccluder occ = OCCLUDERS.get(level);
		if (occ != null) occ.forget(pos.x, pos.z);
	}

	public static boolean active() {
		return (config.enabled || windingDown) && server != null;
	}

	public static @Nullable MinecraftServer server() {
		return server;
	}

	public static long now() {
		return tick;
	}

	static void problem(Throwable t) {
		if (!warned) {
			warned = true;
			LOG.error("[Anti-ESP] Something went wrong. Showing everything for this check (fail-open).", t);
		}
	}

	public static WorldOccluder occluder(ServerLevel level) {
		return OCCLUDERS.computeIfAbsent(level, WorldOccluder::new);
	}

	public static ViewerState view(ServerPlayer p) {
		return ((ViewerHolder) p).wardenworks$view();
	}

	public static void resetViewer(ServerPlayer p) {
		view(p).reset();
	}

	public static void forgetChunk(ServerPlayer p, ChunkPos pos) {
		ViewerState v = view(p);
		v.clearChunk(pos.toLong());
		v.redo.remove(pos.toLong());
		v.caves.kept.remove(pos.toLong());
		v.caves.covered.remove(pos.toLong());
		v.caves.pending.remove(pos.toLong());
		v.caves.pendingCount.remove(pos.toLong());
	}

	// ---------------------------------------------------------------- who sees what

	/** Players that see everything: spectators, staff with the bypass permission, disabled worlds. */
	/**
	 * Turned off with /antiesp off: everyone sees everything, the same way spectators do, so what was hidden is sent
	 * right away. /antiesp on hides it all again. Not saved: it's back on after a restart.
	 */
	public static boolean paused;

	public static boolean exempt(ServerPlayer viewer, ViewerState v) {
		if (paused || !config.enabled) return true;
		if (viewer.isSpectator()) return true;
		if (!config.disabledWorlds.isEmpty()
				&& config.disabledWorlds.contains(Compat.level(viewer).dimension().location().toString())) {
			return true;
		}
		if (tick >= v.bypassCheckAt) {
			v.bypassCheckAt = tick + 100;
			try {
				v.bypass = Permissions.check(viewer, config.bypassPermission, false);
			} catch (Throwable t) {
				v.bypass = false;
			}
		}
		return v.bypass;
	}

	/**
	 * Teammates and pets. A scoreboard team only counts when friendly fire is off for it: rank mods put everyone with the
	 * same rank in one team, and those can still hurt each other.
	 */
	private static boolean allied(ServerPlayer viewer, Entity target) {
		net.minecraft.world.scores.Team t = viewer.getTeam();
		if (t != null && t.isAlliedTo(target.getTeam())) return !t.isAllowFriendlyFire() || target instanceof net.minecraft.world.entity.OwnableEntity o && o.getOwner() == viewer;
		return viewer.isAlliedTo(target) || target.isAlliedTo(viewer);
	}

	/** Things a player is always allowed to see, walls or not. */
	static boolean alwaysShow(ServerPlayer viewer, Entity target) {
		Entity root = target.getRootVehicle();
		if (root == viewer.getRootVehicle()) return true; // riding together
		if (config.showGlowing && (target.isCurrentlyGlowing() || root.isCurrentlyGlowing())) return true;
		if (target instanceof net.minecraft.world.entity.projectile.Projectile shot && shot.getOwner() == viewer) return true; // their own arrow or pearl
		if (config.showTeammates && allied(viewer, target)) return true;
		if (Teammates.close(viewer, target)) return true; // played together: through walls, this close
		if (target instanceof Leashable l && l.getLeashHolder() == viewer) return true;
		if (config.combatShowTicks > 0 && target instanceof LivingEntity le) {
			if (viewer.getLastHurtByMob() == le && viewer.tickCount - viewer.getLastHurtByMobTimestamp() < config.combatShowTicks) {
				return true;
			}
			if (viewer.getLastHurtMob() == le && viewer.tickCount - viewer.getLastHurtMobTimestamp() < config.combatShowTicks) {
				return true;
			}
			// Crystals, TNT, potions: only the one who got hurt remembers who did it.
			if (le.getLastHurtByMob() == viewer && le.tickCount - le.getLastHurtByMobTimestamp() < config.combatShowTicks) {
				return true;
			}
		}
		return false;
	}

	/** alwaysShow() for the target or anyone riding with it: they're shown together, and a rider without its mount is stuck. */
	private static boolean alwaysShowGroup(ServerPlayer viewer, Entity target) {
		if (alwaysShow(viewer, target)) return true;
		Entity root = target.getRootVehicle();
		if (root == target && !target.isVehicle()) return false;
		for (Entity m : root.getSelfAndPassengers().toList()) if (m != target && alwaysShow(viewer, m)) return true;
		return false;
	}

	/** Most blocks a player is looked for ahead of where they are. */
	private static final double MAX_AHEAD = 12;

	static LineOfSight.Origins origins(ServerPlayer viewer, ViewerState v, WorldOccluder occ) {
		LineOfSight.Origins o = v.origins;
		if (o.tick == tick) return o;
		o.tick = tick;
		o.clear();
		Vec3 eye = viewer.getEyePosition();
		o.add(eye.x, eye.y, eye.z);
		if (config.predictMovement) {
			double vx = v.moveX, vy = v.moveY, vz = v.moveZ;
			double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
			if (speed > 0.03) {
				int ticks = Math.max(2, Math.min(8, viewer.connection.latency() / 50 + 2));
				double len = Math.min(speed * ticks, MAX_AHEAD);
				// Fast (elytra, falling with a mace): halfway there too, or what they pass on the way comes late.
				if (len > 4) LineOfSight.addClipped(o, occ, eye.x, eye.y, eye.z, vx / speed, vy / speed, vz / speed, len / 2, 0.1);
				LineOfSight.addClipped(o, occ, eye.x, eye.y, eye.z, vx / speed, vy / speed, vz / speed, len, 0.1);
			}
		}
		o.main = o.count;
		if (config.thirdPersonCameras) {
			Vec3 look = viewer.getViewVector(1.0F);
			LineOfSight.addClipped(o, occ, eye.x, eye.y, eye.z, -look.x, -look.y, -look.z, 4.0, 0.5);
			LineOfSight.addClipped(o, occ, eye.x, eye.y, eye.z, look.x, look.y, look.z, 4.0, 0.5);
		}
		return o;
	}

	/** Can the player see this entity right now (or is it one they always see)? */
	static boolean seen(ServerPlayer viewer, ViewerState v, Entity target, WorldOccluder occ) {
		if (alwaysShowGroup(viewer, target)) return true;
		return entityLos(origins(viewer, v, occ), occ, entityBox(target, occ), target, 2) || sameAir(viewer, target, occ);
	}

	/** Same as seen(), but reuses the last answer when neither side moved and no blocks changed in between. */
	private static boolean seenCached(ServerPlayer viewer, ViewerState v, ViewerState.Pair p, Entity target, WorldOccluder occ) {
		if (alwaysShowGroup(viewer, target)) return true;
		LineOfSight.Origins o = origins(viewer, v, occ);
		AABB box = entityBox(target, occ);
		long sig = o.signature() * 31 + boxHash(box);
		int fine = p.visible ? 2 : fineTurn(target, ++p.looks, viewer.distanceToSqr(target));
		if (p.sig == sig && (p.lastFine >= fine || p.lastResult) && tick - p.checkedAt < MAX_REUSE && !Changes.changedSince(Compat.level(viewer), p.checkedAt,
				Math.min(o.min(0), box.minX) - 1, Math.min(o.min(2), box.minZ) - 1, Math.max(o.max(0), box.maxX) + 1, Math.max(o.max(2), box.maxZ) + 1)) {
			skips++;
			return p.lastResult || sameAir(viewer, target, occ) || sameAirItem(viewer, p, target, occ);
		}
		boolean r = entityLos(o, occ, box, target, fine);
		p.sig = sig;
		p.lastFine = fine;
		p.checkedAt = tick;
		p.lastResult = r;
		return r || sameAir(viewer, target, occ) || sameAirItem(viewer, p, target, occ);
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
	private static boolean sameAir(ServerPlayer viewer, Entity target, WorldOccluder occ) {
		if (config.sameAirDistance <= 0) return false;
		if (target.getRootVehicle() == target && !target.isVehicle()) return target instanceof net.minecraft.world.entity.player.Player p && airBetween(viewer, p, occ);
		// Riding together: the same for each of them.
		for (Entity m : target.getRootVehicle().getSelfAndPassengers().toList()) if (m instanceof net.minecraft.world.entity.player.Player p && airBetween(viewer, p, occ)) return true;
		return false;
	}

	private static boolean airBetween(ServerPlayer viewer, net.minecraft.world.entity.player.Player p, WorldOccluder occ) {
		double max = config.sameAirDistance;
		if (p == viewer || p.isDiscrete() || p.isInvisible() || viewer.distanceToSqr(p) > max * max) return false;
		Vec3 va = viewer.getEyePosition(), vb = p.getEyePosition();
		long a = BlockPos.containing(va).asLong(), b = BlockPos.containing(vb).asLong();
		boolean swap = viewer.getId() > p.getId();
		long key = (long) (swap ? p : viewer).getId() << 32 | (swap ? viewer : p).getId() & 0xffffffffL;
		airTurn();
		long from = swap ? b : a, to = swap ? a : b;
		Air r = AIR.get(key);
		// No, but one of them moved since: asked again soon, their name tag may have to come back.
		if (r != null && tick - r.tick < (r.yes || (r.from == from && r.to == to) ? 10 : 2)) return r.yes;
		if (airSteps > AIR_STEPS) return r != null && r.yes;
		boolean yes = dev.wardenworks.antiesp.los.SameAir.connected(occ, va.x, va.y, va.z, vb.x, vb.y, vb.z);
		airSteps += dev.wardenworks.antiesp.los.SameAir.steps();
		if (r == null) AIR.put(key, r = new Air());
		r.tick = tick;
		r.from = from;
		r.to = to;
		r.yes = yes;
		return yes;
	}

	/** Things on the ground close by in the same open air show too, not only the ones in sight. */
	private static boolean sameAirItem(ServerPlayer viewer, ViewerState.Pair p, Entity item, WorldOccluder occ) {
		double max = config.sameAirDistance;
		if (max <= 0 || !(item instanceof net.minecraft.world.entity.item.ItemEntity)) return false;
		Vec3 eye = viewer.getEyePosition();
		if (eye.distanceToSqr(item.getX(), item.getY(), item.getZ()) > max * max) return false;
		BlockPos at = item.blockPosition();
		long from = BlockPos.containing(eye).asLong(), to = at.asLong();
		if (tick - p.airAt < (p.airFrom == from && p.airTo == to ? 40 : p.airYes ? 15 : 8)) return p.airYes;
		airTurn();
		if (airSteps > AIR_STEPS / 2) return p.airYes; // the rest is for players
		p.airAt = tick;
		p.airFrom = from;
		p.airTo = to;
		p.airYes = dev.wardenworks.antiesp.los.SameAir.touches(occ, eye.x, eye.y, eye.z, at.getX(), at.getY(), at.getZ(), 2000);
		airSteps += dev.wardenworks.antiesp.los.SameAir.steps();
		return p.airYes;
	}

	/** Chests etc. close by that touch the air you're in show too, not only the ones in sight. */
	private static boolean sameAirBlock(ServerPlayer viewer, WorldOccluder occ, BlockPos pos, ViewerState.Hidden h) {
		double max = config.sameAirDistance;
		if (max <= 0) return false;
		Vec3 eye = viewer.getEyePosition();
		if (eye.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > max * max) return false;
		long from = BlockPos.containing(eye).asLong();
		// The same spot as last time: only asked again now and then (something may have been dug open).
		if (tick - h.airAt < (h.airFrom == from ? 40 : 8)) return false;
		airTurn();
		if (airSteps > AIR_STEPS / 2) return false; // the rest is for players
		h.airAt = tick;
		h.airFrom = from;
		boolean yes = dev.wardenworks.antiesp.los.SameAir.touches(occ, eye.x, eye.y, eye.z, pos.getX(), pos.getY(), pos.getZ(), 2000);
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
		int turn = looks + e.getId();
		if (!(e instanceof net.minecraft.world.entity.player.Player)) return turn % 3 == 0 ? 1 : 0;
		return turn % 3 == 0 || distSq <= 32 * 32 ? 2 : (turn & 1) == 0 ? 1 : 0;
	}

	private static long boxHash(AABB b) {
		long h = Double.doubleToLongBits(b.minX);
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.minY);
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.minZ);
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.maxX);
		h = h * 1_000_003L ^ Double.doubleToLongBits(b.maxY);
		return h * 1_000_003L ^ Double.doubleToLongBits(b.maxZ);
	}

	/** The box we test: the entity with its riders, a bit of padding, stretched the way it's moving. */
	private static AABB entityBox(Entity target, WorldOccluder occ) {
		Entity root = target.getRootVehicle();
		AABB box = root.getBoundingBox();
		if (root != target || !root.getPassengers().isEmpty()) {
			for (Entity p : root.getIndirectPassengers()) box = box.minmax(p.getBoundingBox());
		}
		if (target instanceof net.minecraft.world.entity.player.Player pl && (pl.isVisuallySwimming() || pl.isFallFlying())) {
			// Lying flat, their body is longer than the box the game uses for it. Not so far that it pokes through a wall.
			Vec3 l = pl.getLookAngle();
			double n = Math.sqrt(l.x * l.x + l.z * l.z);
			if (n > 1e-4) box = box.expandTowards(l.x / n * 0.6, 0, l.z / n * 0.6).expandTowards(-l.x / n * 0.6, 0, -l.z / n * 0.6);
		}
		double mx, my, mz;
		ServerPlayer mover = target instanceof ServerPlayer sp ? sp : root.getControllingPassenger() instanceof ServerPlayer driver ? driver : null;
		if (mover != null) {
			// Players (and what they ride) move between ticks: the game's own "old position" is no use for them.
			ViewerState mv = view(mover);
			mx = mv.moveX;
			my = mv.moveY;
			mz = mv.moveZ;
			// Only as far as they can go: someone flying at a wall isn't on the other side of it.
			double len = Math.sqrt(mx * mx + my * my + mz * mz) * 2;
			if (len > 0.03) {
				double k = LineOfSight.free(occ, mover.getX(), mover.getY() + mover.getBbHeight() / 2, mover.getZ(), mx * 2 / len, my * 2 / len, mz * 2 / len, len) / len;
				mx *= k;
				my *= k;
				mz *= k;
			}
		} else {
			mx = target.getX() - target.xo;
			my = target.getY() - target.yo;
			mz = target.getZ() - target.zo;
			if (mx * mx + my * my + mz * mz > 100) mx = my = mz = 0; // teleported, not moving
		}
		return box.inflate(config.entityPadding).expandTowards(mx * 2, my * 2, mz * 2);
	}

	private static boolean entityLos(LineOfSight.Origins o, WorldOccluder occ, AABB box, Entity target, int fine) {
		checks++;
		double d = LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
		if (d <= config.alwaysVisibleDistance) return true;
		// Players from every camera, also a bit further away. The rest close by, and finely only from the eyes.
		boolean player = target instanceof net.minecraft.world.entity.player.Player;
		Entity root = target.getRootVehicle();
		boolean group = root != target || target.isVehicle();
		if (group && !player) for (Entity m : root.getSelfAndPassengers().toList()) player |= m instanceof net.minecraft.world.entity.player.Player;
		int all = d <= (player ? 48 : 32) ? o.count : o.main;
		if (LineOfSight.canSeeBox(o, occ, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, all, fine == 0 ? 0 : fine == 2 && player ? all : o.main)) return true;
		if (!group) return tagInSight(o, occ, target, d, all);
		// Riding together: the same look for each of them, or they'd keep showing and hiding each other.
		for (Entity m : root.getSelfAndPassengers().toList()) if (tagInSight(o, occ, m, d, all)) return true;
		return false;
	}

	/**
	 * Name tags count too: vanilla draws them 0.5 above the head, a bit higher with a score under it, out to 64 blocks
	 * (32 sneaking). Players have one, and so has anything with a name that always shows (text made of armor stands,
	 * whose stand is often down in the floor).
	 */
	private static boolean tagInSight(LineOfSight.Origins o, WorldOccluder occ, Entity e, double d, int origins) {
		if (d >= (e.isDiscrete() ? 32 : 64)) return false;
		if (e instanceof net.minecraft.world.entity.player.Player ? e.isInvisible()
				: !e.isCustomNameVisible() || !e.hasCustomName() || (e.isInvisible() && !(e instanceof net.minecraft.world.entity.decoration.ArmorStand))) return false;
		double top = e.getBoundingBox().maxY;
		return LineOfSight.canSeeTag(o, occ, e.getX(), e.getZ(), top + 0.5, top + 0.8, origins);
	}

	/**
	 * Ticks until the next check. Hidden: close by every tick, far ones less often, players sooner than the rest.
	 * In sight they only need checking for the hide delay; just out of sight, often enough to notice them coming back.
	 */
	private static int entityInterval(Entity e, double distSq, boolean visible, boolean seen) {
		boolean player = e instanceof net.minecraft.world.entity.player.Player;
		if (visible) return seen ? player ? 5 : 10 : player ? 2 : 5;
		if (player) return distSq <= 32 * 32 ? 1 : distSq <= 64 * 64 ? 2 : 4;
		if (e instanceof net.minecraft.world.entity.projectile.Projectile) return distSq <= 64 * 64 ? 1 : 2; // fast, and there are few
		if (e instanceof net.minecraft.world.entity.item.ItemEntity || e instanceof net.minecraft.world.entity.ExperienceOrb) return distSq <= 16 * 16 ? 2 : distSq <= 32 * 32 ? 4 : distSq <= 64 * 64 ? 10 : 20;
		return distSq <= 16 * 16 ? 1 : distSq <= 32 * 32 ? 2 : distSq <= 64 * 64 ? 4 : 8;
	}

	private static void apply(ViewerState v, ViewerState.Pair p, boolean seen) {
		if (seen) {
			p.lastSeen = tick;
			v.setVisible(p, true);
		} else if (tick - p.lastSeen >= config.hideDelayTicks) {
			v.setVisible(p, false);
		}
	}

	/** Called by vanilla (through EntityMixin) every time it decides whether to send an entity to a player. */
	public static boolean allowBroadcast(Entity target, ServerPlayer viewer) {
		if (!active()) return true;
		MinecraftServer s = server;
		if (s == null || !s.isSameThread()) return true;
		try {
			if (!Rules.hideableEntity(target, config)) return riderShown(target, viewer);
			ViewerState v = view(viewer);
			if (exempt(viewer, v)) return true;
			v.checkJump(viewer.getX(), viewer.getY(), viewer.getZ());
			ViewerState.Pair p = v.pairs.get(target.getId());
			if (p != null && p.of != target) {
				v.removePair(p); // a player who respawned: same id, but somewhere else now
				p = null;
			}
			if (p == null) {
				p = v.newPair(target);
				boolean seen = seen(viewer, v, target, occluder(Compat.level(viewer))) || sameAirItem(viewer, p, target, occluder(Compat.level(viewer)));
				p.lastSeen = seen ? tick : Long.MIN_VALUE / 4;
				v.setVisible(p, seen);
				p.epoch = v.epoch;
				v.schedule(p, tick + entityInterval(target, viewer.distanceToSqr(target), seen, seen));
			} else if (!p.visible && p.epoch != v.epoch) {
				apply(v, p, seen(viewer, v, target, occluder(Compat.level(viewer))) || sameAirItem(viewer, p, target, occluder(Compat.level(viewer))));
				p.epoch = v.epoch;
			}
			return p.visible;
		} catch (Throwable t) {
			problem(t);
			return true;
		}
	}

	/**
	 * Something we don't check on its own (a name tag made of a text display, say) riding something we hide goes with
	 * it. Left alone, the client drops it off when its mount goes and it floats where that was hidden, giving it away.
	 */
	private static boolean riderShown(Entity target, ServerPlayer viewer) {
		if (!target.isPassenger()) return true;
		Entity root = target.getRootVehicle();
		if (root == viewer || !Rules.hideableEntity(root, config)) return true;
		ViewerState v = view(viewer);
		if (exempt(viewer, v)) return true;
		ViewerState.Pair p = v.pairs.get(root.getId());
		// Vanilla can ask about the rider before its mount: the mount is looked at now then.
		boolean shown = p == null || p.of != root ? allowBroadcast(root, viewer) : p.visible;
		if (!shown) v.hiddenRiders.add(target.getId());
		return shown;
	}

	/** Riders hidden with their mount that got off (or whose mount died): vanilla only asks again when someone moves. */
	private static void checkHiddenRiders(ServerPlayer viewer, ViewerState v, ChunkMapAccessor cma) {
		for (int id : v.hiddenRiders.toIntArray()) {
			TrackedEntityAccessor t = (TrackedEntityAccessor) cma.wardenworks$entityMap().get(id);
			if (t != null && t.wardenworks$entity().isPassenger()) continue;
			v.hiddenRiders.remove(id);
			if (t != null) t.wardenworks$updatePlayer(viewer);
		}
	}

	/** For the locator bar: true unless we know the player can see this entity. */
	public static boolean hideWaypoint(LivingEntity source, ServerPlayer receiver) {
		if (!active() || !config.protectLocatorBar) return false;
		MinecraftServer s = server;
		if (s == null || !s.isSameThread()) return false;
		try {
			if (!Rules.hideableEntity(source, config)) return false;
			ViewerState v = view(receiver);
			if (exempt(receiver, v)) return false;
			if (config.showTeammates && allied(receiver, source)) return false;
			return !v.isEntityVisible(source.getId());
		} catch (Throwable t) {
			problem(t);
			return false;
		}
	}

	/** Hidden players' directions point at the middle of a square this wide: two of them from different spots don't give the exact place. */
	private static final double LOCATOR_GRID = 64;

	/** Where a locator bar direction points: roughly at a player we don't know to be in sight, exactly at the rest. */
	public static Vec3 waypointSpot(LivingEntity source, ServerPlayer receiver, Vec3 at) {
		if (!hideWaypoint(source, receiver)) return at;
		return new Vec3(Math.floor(at.x / LOCATOR_GRID) * LOCATOR_GRID + LOCATOR_GRID / 2, at.y, Math.floor(at.z / LOCATOR_GRID) * LOCATOR_GRID + LOCATOR_GRID / 2);
	}

	/** Does this player see something blow up here? */
	public static boolean explosionSeen(ServerPlayer viewer, double x, double y, double z) {
		ViewerState v = view(viewer);
		if (!config.hide.other || exempt(viewer, v)) return true;
		if (Caves.covered(viewer, BlockPos.containing(x, y, z))) return false;
		WorldOccluder occ = occluder(Compat.level(viewer));
		LineOfSight.Origins o = origins(viewer, v, occ);
		double r = 0.5;
		return LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), x, y, z, x, y, z) <= Math.max(6, config.alwaysVisibleDistance)
				|| LineOfSight.canSeeBox(o, occ, x - r, y - r, z - r, x + r, y + r, z + r, o.count, o.main);
	}

	// ---------------------------------------------------------------- every tick

	static long tickNumber() {
		return tick;
	}

	public static void tick(MinecraftServer s) {
		tick++;
		if (!active()) {
			tickNanos[(int) (tick % tickNanos.length)] = 0;
			lastTickNanos = 0;
			return;
		}
		long start = System.nanoTime();
		long budget = (long) (config.tickBudgetMs * 1_000_000);
		if (tick % 200 == 0) Changes.prune(tick - MAX_REUSE - 20);
		for (WorldOccluder occ : OCCLUDERS.values()) occ.reset();
		List<ServerPlayer> players = s.getPlayerList().getPlayers();
		JUMPED.clear();
		for (ServerPlayer p : players) if (view(p).follow(p.getX(), p.getY(), p.getZ())) JUMPED.add(p);
		try {
			Teammates.tick(players, tick);
			Caves.tick(players);
		} catch (Throwable t) {
			problem(t);
		}
		int n = players.size();
		boolean outOfTime = false;
		if (n > 0) {
			int first = Math.floorMod(rotation++, n);
			for (int i = 0; i < n; i++) {
				ServerPlayer viewer = players.get((first + i) % n);
				try {
					ViewerState v = view(viewer);
					boolean ex = exempt(viewer, v);
					if (ex != v.wasExempt) {
						v.wasExempt = ex;
						if (ex) v.rehide = null;
						else startRehide(viewer, v);
					}
					// Someone who pearled in shows right away.
					for (ServerPlayer p : JUMPED) if (p != viewer) v.checkNow(p.getId(), tick);
					if (!outOfTime) outOfTime = tickViewer(viewer, start, budget);
					if (!v.shownAgain.isEmpty()) relink(viewer, v);
					flushShown(viewer, v);
					boolean late = outOfTime || System.nanoTime() - start > budget;
					Caves.tickViewer(viewer, v, ex, late);
					if (v.rehide != null) rehideSome(viewer, v, late ? 4 : REHIDE_PER_TICK);
				} catch (Throwable t) {
					problem(t);
				}
			}
		}
		if (windingDown) windDown(players);
		if (outOfTime) budgetHits++;
		long took = System.nanoTime() - start;
		lastTickNanos = took;
		tickNanos[(int) (tick % tickNanos.length)] = took;
		if (took > maxNanos) maxNanos = took;
	}

	/** Players who were moved somewhere else this tick (pearls, teleports). */
	private static final List<ServerPlayer> JUMPED = new java.util.ArrayList<>();

	/**
	 * Fishing lines and leads of players who were hidden: the client threw the line away when their player went, and
	 * the lead still hangs on the old one. Both are sent again.
	 */
	private static void relink(ServerPlayer viewer, ViewerState v) {
		it.unimi.dsi.fastutil.ints.Int2ObjectMap<Object> map = ((ChunkMapAccessor) Compat.level(viewer).getChunkSource().chunkMap).wardenworks$entityMap();
		for (Entity e : v.shownAgain) {
			if (!(e instanceof net.minecraft.world.entity.player.Player pl) || e.isRemoved() || e.level() != Compat.level(viewer)) continue;
			if (pl.fishing != null && map.get(pl.fishing.getId()) instanceof TrackedEntityAccessor t && t.wardenworks$seenBy().contains(viewer.connection)) {
				t.wardenworks$removePlayer(viewer);
				t.wardenworks$updatePlayer(viewer);
			}
			for (Entity on : Compat.level(viewer).getEntities(e, e.getBoundingBox().inflate(16), x -> x instanceof Leashable l && l.getLeashHolder() == e)) {
				if (map.get(on.getId()) instanceof TrackedEntityAccessor t && t.wardenworks$seenBy().contains(viewer.connection)) {
					PacketFilter.sendUnfiltered(viewer, new net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket(on, e));
				}
			}
		}
		v.shownAgain.clear();
	}

	/** Chunks sent again per tick per player after spectator ends. */
	private static final int REHIDE_PER_TICK = 48;

	/**
	 * Spectator (or the bypass) just ended for this player: hide everything again, for them only.
	 * Players and mobs are re-checked right away with no hide delay; blocks by sending the chunks again.
	 */
	private static void startRehide(ServerPlayer viewer, ViewerState v) {
		v.pairQueue.clear();
		for (ViewerState.Pair p : v.pairs.values()) {
			p.lastSeen = Long.MIN_VALUE / 2;
			p.checkedAt = Long.MIN_VALUE / 2;
			p.nextCheck = tick;
			v.pairQueue.add(p);
		}
		// Mobs and players that came into range while they saw everything have no answer yet: ask vanilla to check them
		// now (it asks us), instead of when the player next moves.
		ChunkMapAccessor cma = (ChunkMapAccessor) Compat.level(viewer).getChunkSource().chunkMap;
		for (Object te : new java.util.ArrayList<>(cma.wardenworks$entityMap().values())) {
			TrackedEntityAccessor t = (TrackedEntityAccessor) te;
			Entity e = t.wardenworks$entity();
			if (e != viewer && !v.pairs.containsKey(e.getId())) t.wardenworks$updatePlayer(viewer);
		}
		int pcx = viewer.chunkPosition().x, pcz = viewer.chunkPosition().z;
		LongArrayList keys = new LongArrayList();
		viewer.getChunkTrackingView().forEach(cp -> keys.add(cp.toLong()));
		long[] arr = keys.toLongArray();
		it.unimi.dsi.fastutil.longs.LongArrays.quickSort(arr, (a, b) -> {
			int da = Math.max(Math.abs(ChunkPos.getX(a) - pcx), Math.abs(ChunkPos.getZ(a) - pcz));
			int db = Math.max(Math.abs(ChunkPos.getX(b) - pcx), Math.abs(ChunkPos.getZ(b) - pcz));
			return Integer.compare(da, db);
		});
		v.rehide = arr;
		v.rehideNext = 0;
		v.rehideFrom = tick + 3; // the cave look is done in a tick or two, then everything goes at once
		rehides++;
	}

	private static void rehideSome(ServerPlayer viewer, ViewerState v, int max) {
		// Let the player's own air fill in first (a tick or two), so it doesn't flash as stone.
		if (tick < v.rehideFrom && v.caves.busy()) return;
		long[] keys = v.rehide;
		ServerLevel level = Compat.level(viewer);
		net.minecraft.server.level.ChunkTrackingView view = viewer.getChunkTrackingView();
		int tries = max * 4;
		while (keys != null && v.rehideNext < keys.length && max > 0 && tries-- > 0) {
			long key = keys[v.rehideNext++];
			int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
			if (!view.contains(x, z)) continue;
			LevelChunk c = level.getChunkSource().getChunkNow(x, z);
			if (c == null) continue;
			// Only chunks with something to hide are sent again: the rest the player already has right.
			if (resendChunk(viewer, c, !v.redo.contains(key))) {
				rehideSent++;
				max--;
			} else {
				rehideSkipped++;
			}
		}
		if (keys == null || v.rehideNext >= keys.length) v.rehide = null;
	}

	/** Sends the chests etc. that came into view this tick: one packet per section, then their block entities. */
	private static void flushShown(ServerPlayer viewer, ViewerState v) {
		if (v.shownBlocks.isEmpty()) return;
		for (var e : v.shownBlocks.long2ObjectEntrySet()) {
			var blocks = e.getValue();
			SectionPos sp = SectionPos.of(e.getLongKey());
			if (blocks.size() == 1) {
				short where = blocks.firstShortKey();
				PacketFilter.sendUnfiltered(viewer, new ClientboundBlockUpdatePacket(sp.relativeToBlockPos(where), blocks.get(where)));
			} else {
				short[] where = blocks.keySet().toShortArray();
				BlockState[] states = blocks.values().toArray(new BlockState[0]);
				PacketFilter.sendUnfiltered(viewer, Caves.sectionPacket(sp, where, states, where.length));
			}
		}
		v.shownBlocks.clear();
		// Block entity data only after the blocks, or the client has nowhere to put it.
		for (Packet<?> p : v.shownExtras) PacketFilter.sendUnfiltered(viewer, p);
		v.shownExtras.clear();
	}

	/** Returns true when the tick budget ran out. */
	private static boolean tickViewer(ServerPlayer viewer, long start, long budget) {
		ViewerState v = view(viewer);
		ServerLevel level = Compat.level(viewer);
		WorldOccluder occ = occluder(level);
		ChunkMap cm = level.getChunkSource().chunkMap;
		ChunkMapAccessor cma = (ChunkMapAccessor) cm;
		boolean exempt = exempt(viewer, v);
		v.checkJump(viewer.getX(), viewer.getY(), viewer.getZ());
		int ops = 0;

		// After a teleport or a long move, check hidden blocks near the new spot right away.
		if (v.blockEpoch != v.epoch) {
			v.blockEpoch = v.epoch;
			if (!v.hiddenBlocks.isEmpty()) {
				for (ViewerState.Hidden h : new java.util.ArrayList<>(v.hiddenBlocks.values())) {
					BlockPos bp = BlockPos.of(h.pos);
					if (h.nextCheck > tick && viewer.distanceToSqr(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5) <= 48 * 48) {
						v.addBlock(h.pos, h.chunk, tick);
					}
				}
			}
		}

		// Entities.
		if (!v.hiddenRiders.isEmpty()) checkHiddenRiders(viewer, v, cma);
		while (!v.pairQueue.isEmpty()) {
			ViewerState.Pair p = v.pairQueue.peek();
			if (p.dead) {
				v.pairQueue.poll();
				continue;
			}
			if (p.nextCheck > tick) break;
			if ((++ops & 7) == 0 && System.nanoTime() - start > budget) return true;
			v.pairQueue.poll();
			Object te = cma.wardenworks$entityMap().get(p.id);
			if (te == null) {
				v.removePair(p);
				continue;
			}
			TrackedEntityAccessor tracked = (TrackedEntityAccessor) te;
			Entity e = tracked.wardenworks$entity();
			if (e != p.of || e.isRemoved() || e.level() != level) {
				v.removePair(p);
				continue;
			}
			double dx = viewer.getX() - e.getX(), dz = viewer.getZ() - e.getZ();
			double range = Math.min(tracked.wardenworks$effectiveRange(), cma.wardenworks$viewDistance(viewer) * 16) + 16;
			if (dx * dx + dz * dz > range * range) {
				v.removePair(p); // out of range, vanilla isn't sending it anyway
				continue;
			}
			boolean before = p.visible;
			boolean seen = exempt || !Rules.hideableEntity(e, config) || seenCached(viewer, v, p, e, occ);
			apply(v, p, seen);
			p.epoch = v.epoch;
			if (before != p.visible) {
				flips++;
				tracked.wardenworks$updatePlayer(viewer);
				syncGroup(viewer, v, e, p, cma, false);
			} else if (!p.visible && !e.getPassengers().isEmpty()) {
				syncGroup(viewer, v, e, p, cma, true); // got a rider while hidden
			}
			long next = entityInterval(e, viewer.distanceToSqr(e), p.visible, seen);
			// Out of sight but still shown: come back exactly when the hide delay runs out.
			if (p.visible && !seen) next = Math.max(1, Math.min(next, p.lastSeen + config.hideDelayTicks - tick));
			v.schedule(p, tick + next);
		}

		// Blocks.
		while (!v.blockQueue.isEmpty()) {
			ViewerState.Hidden h = v.blockQueue.peek();
			if (h.dead) {
				v.blockQueue.poll();
				continue;
			}
			if (h.nextCheck > tick && !exempt) break;
			if ((++ops & 7) == 0 && System.nanoTime() - start > budget) return true;
			v.blockQueue.poll();
			BlockPos pos = BlockPos.of(h.pos);
			BlockState state = occ.state(pos.getX(), pos.getY(), pos.getZ());
			if (state == null) {
				v.removeBlock(h.pos); // chunk gone
				continue;
			}
			if (exempt || !config.hideBlocks || !Rules.hideableBlock(state) || canSeeBlockCached(viewer, v, h, occ, pos, state)
					|| sameAirBlock(viewer, occ, pos, h)) {
				reveal(viewer, v, occ, pos, state);
				continue;
			}
			h.nextCheck = tick + blockInterval(viewer, pos);
			v.blockQueue.add(h);
		}
		return false;
	}

	/** Riders and their mount are shown or hidden together (ridersOnly: just the ones not checked on their own). */
	private static void syncGroup(ServerPlayer viewer, ViewerState v, Entity e, ViewerState.Pair p, ChunkMapAccessor cma, boolean ridersOnly) {
		Entity root = e.getRootVehicle();
		if (root == e && root.getPassengers().isEmpty()) return;
		for (Entity m : root.getSelfAndPassengers().toList()) {
			if (m == e) continue;
			ViewerState.Pair mp = v.pairs.get(m.getId());
			if (mp == null && m != root && !Rules.hideableEntity(m, config)) {
				// not checked on its own: vanilla asks again and riderShown follows the mount (after it, so it gets on again)
				Object te = cma.wardenworks$entityMap().get(m.getId());
				if (te != null) ((TrackedEntityAccessor) te).wardenworks$updatePlayer(viewer);
				continue;
			}
			if (ridersOnly || mp == null || mp.visible == p.visible) continue;
			mp.lastSeen = p.lastSeen;
			v.setVisible(mp, p.visible);
			Object te = cma.wardenworks$entityMap().get(m.getId());
			if (te != null) ((TrackedEntityAccessor) te).wardenworks$updatePlayer(viewer);
		}
	}

	// ---------------------------------------------------------------- blocks

	private static int blockInterval(ServerPlayer viewer, BlockPos pos) {
		double d = viewer.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
		return d <= 16 * 16 ? 2 : d <= 32 * 32 ? 4 : d <= 64 * 64 ? 8 : d <= 128 * 128 ? 16 : 32;
	}

	/** The other half of a double chest or a bed, or null. */
	private static @Nullable BlockPos otherHalf(BlockPos pos, BlockState state) {
		if (state.getBlock() instanceof ChestBlock && state.hasProperty(ChestBlock.TYPE)
				&& state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
			return pos.relative(ChestBlock.getConnectedDirection(state));
		}
		if (state.getBlock() instanceof net.minecraft.world.level.block.BedBlock) return pos.relative(net.minecraft.world.level.block.BedBlock.getConnectedDirection(state));
		return null;
	}

	private static boolean canSeeBlockCached(ServerPlayer viewer, ViewerState v, ViewerState.Hidden h, WorldOccluder occ, BlockPos pos, BlockState state) {
		LineOfSight.Origins o = origins(viewer, v, occ);
		long sig = o.signature();
		if (h.sig == sig && tick - h.checkedAt < MAX_REUSE && !Changes.changedSince(Compat.level(viewer), h.checkedAt,
				Math.min(o.min(0), pos.getX()) - 2, Math.min(o.min(2), pos.getZ()) - 2, Math.max(o.max(0), pos.getX() + 1) + 2, Math.max(o.max(2), pos.getZ() + 1) + 2)) {
			skips++;
			return false; // a hidden block's last answer was always "can't see it"
		}
		boolean r = canSeeBlock(viewer, v, occ, pos, state);
		h.sig = sig;
		h.checkedAt = tick;
		return r;
	}

	public static boolean canSeeBlock(ServerPlayer viewer, ViewerState v, WorldOccluder occ, BlockPos pos, BlockState state) {
		checks++;
		LineOfSight.Origins o = origins(viewer, v, occ);
		double minX = pos.getX(), minY = pos.getY(), minZ = pos.getZ();
		double maxX = minX + 1, maxY = minY + 1, maxZ = minZ + 1;
		BlockPos other = otherHalf(pos, state);
		if (other != null) {
			minX = Math.min(minX, other.getX());
			minZ = Math.min(minZ, other.getZ());
			maxX = Math.max(maxX, other.getX() + 1);
			maxZ = Math.max(maxZ, other.getZ() + 1);
		}
		// Solid on every side: nobody can see it, from anywhere (x-ray shouldn't find stashes in the walls next to you either).
		if (!exposed(occ, pos) && (other == null || !exposed(occ, other))) return false;
		double d = LineOfSight.distanceToBox(o.eyeX(), o.eyeY(), o.eyeZ(), minX, minY, minZ, maxX, maxY, maxZ);
		if (d <= config.blockAlwaysVisibleDistance) return true;
		if (LineOfSight.canSeeBlockBox(o, occ, minX, minY, minZ, maxX, maxY, maxZ, 2, d <= 32 ? o.count : o.main)) return true;
		return state.getBlock() instanceof net.minecraft.world.level.block.BeaconBlock && beamInSight(o, occ, pos);
	}

	/** A beacon that's on has a beam you can see from far away, also when the beacon itself is behind something. */
	private static boolean beamInSight(LineOfSight.Origins o, WorldOccluder occ, BlockPos pos) {
		LevelChunk c = occ.chunk(pos.getX() >> 4, pos.getZ() >> 4);
		if (c == null || !(c.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) instanceof net.minecraft.world.level.block.entity.BeaconBlockEntity b) || b.getBeamSections().isEmpty()) return false;
		int x = pos.getX(), y = pos.getY(), z = pos.getZ();
		for (int up = 4; up <= 64; up *= 2) {
			if (LineOfSight.canSeeBlockBox(o, occ, x, y + up, z, x + 1, y + up + 3, z + 1, 2, o.main)) return true;
		}
		return false;
	}

	/** True when at least one side of the block touches something you can see through. */
	private static boolean exposed(WorldOccluder occ, BlockPos pos) {
		for (Direction dir : Direction.values()) {
			if (!occ.occludes(pos.getX() + dir.getStepX(), pos.getY() + dir.getStepY(), pos.getZ() + dir.getStepZ())) return true;
		}
		return false;
	}

	/** What a hidden block is sent as: water if it's underwater, the block around it if it's buried, otherwise air. */
	public static BlockState fakeFor(WorldOccluder occ, BlockPos pos, BlockState real) {
		if (real.getFluidState().isSourceOfType(Fluids.WATER)) return Blocks.WATER.defaultBlockState();
		BlockState[] found = new BlockState[6];
		int[] counts = new int[6];
		int kinds = 0, solid = 0;
		for (Direction dir : Direction.values()) {
			BlockState n = occ.state(pos.getX() + dir.getStepX(), pos.getY() + dir.getStepY(), pos.getZ() + dir.getStepZ());
			if (n == null || !Compat.solid(n) || Rules.hideableBlock(n) || n.hasBlockEntity()) continue;
			solid++;
			int k = 0;
			while (k < kinds && found[k] != n) k++;
			if (k == kinds) found[kinds++] = n;
			counts[k]++;
		}
		if (solid < 4) return Blocks.AIR.defaultBlockState();
		int best = 0;
		for (int k = 1; k < kinds; k++) if (counts[k] > counts[best]) best = k;
		return found[best];
	}

	/** Sends the real block (and its block entity) to the player. */
	private static void reveal(ServerPlayer viewer, ViewerState v, WorldOccluder occ, BlockPos pos, BlockState state) {
		v.removeBlock(pos.asLong());
		reveals++;
		// Batched: sent at the end of this tick, one packet per section (see flushShown).
		v.shownBlocks.computeIfAbsent(SectionPos.asLong(pos), k -> new it.unimi.dsi.fastutil.shorts.Short2ObjectLinkedOpenHashMap<>())
				.put(SectionPos.sectionRelativePos(pos), state);
		LevelChunk chunk = occ.chunk(pos.getX() >> 4, pos.getZ() >> 4);
		if (chunk != null) {
			BlockEntity be = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
			if (be != null) {
				Packet<?> update = be.getUpdatePacket();
				if (update != null) v.shownExtras.add(update);
			}
		}
		BlockPos other = otherHalf(pos, state);
		if (other != null && v.isBlockHidden(other)) {
			BlockState os = occ.state(other.getX(), other.getY(), other.getZ());
			if (os != null) reveal(viewer, v, occ, other, os);
		}
	}

	/** A chunk is about to be sent: work out which blocks to swap. Null means send it as it is. */
	public static @Nullable ChunkMask prepareChunk(ServerPlayer viewer, ServerLevel level, LevelChunk chunk) {
		if (!active()) return null;
		MinecraftServer s = server;
		if (s == null || !s.isSameThread()) return null;
		ViewerState v = view(viewer);
		long chunkKey = chunk.getPos().toLong();
		try {
			v.clearChunk(chunkKey);
			boolean ex = exempt(viewer, v);
			long[][] covered = Caves.cover(viewer, v, level, chunk, ex);
			boolean hide = config.hideBlocks && !ex;
			if (covered == null && !hide) return null;
			LevelChunkSection[] sections = chunk.getSections();
			LevelChunkSection[] out = null;
			int minSection = Compat.minSection(level);
			// Hidden caves and ground: sent as fill.
			if (covered != null) {
				out = sections.clone();
				for (int i = 0; i < sections.length; i++) {
					if (covered[i] != null) out[i] = Caves.coverSection(level, sections[i], covered[i], Caves.fill(level, (minSection + i) << 4));
				}
			}
			// Chests and the like the player can't see: swapped out.
			LongArrayList hidden = null;
			if (hide) {
				WorldOccluder occ = occluder(level);
				ChunkPos cp = chunk.getPos();
				BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
				for (int i = 0; i < sections.length; i++) {
					LevelChunkSection sec = sections[i];
					if (sec.hasOnlyAir() || !sec.maybeHas(Rules::hideableBlock)) continue;
					if (covered != null && covered[i] == Bits.FULL) continue;
					int baseY = (minSection + i) << 4;
					for (int y = 0; y < 16; y++) {
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								BlockState st = sec.getBlockState(x, y, z);
								if (!Rules.hideableBlock(st)) continue;
								if (covered != null && Bits.get(covered[i], Bits.index(x, y, z))) continue;
								pos.set(cp.getMinBlockX() + x, baseY + y, cp.getMinBlockZ() + z);
								if (canSeeBlock(viewer, v, occ, pos, st)) continue;
								if (out == null) out = sections.clone();
								if (hidden == null) hidden = new LongArrayList();
								if (out[i] == sec) out[i] = Compat.copy(sec);
								out[i].setBlockState(x, y, z, fakeFor(occ, pos, st), false);
								hidden.add(pos.asLong());
							}
						}
					}
				}
			}
			if (out == null) return null;
			if (hidden != null) {
				for (int k = 0; k < hidden.size(); k++) {
					long p = hidden.getLong(k);
					v.addBlock(p, chunkKey, tick + blockInterval(viewer, BlockPos.of(p)));
				}
			}
			return new ChunkMask(chunk, out, hidden, covered, minSection);
		} catch (Throwable t) {
			problem(t);
			v.caves.covered.remove(chunkKey);
			return null;
		}
	}

	/** Sends a chunk again, built the same way as a normal send (used when a lot of it gets revealed at once). */
	static void resendChunk(ServerPlayer viewer, LevelChunk chunk) {
		resendChunk(viewer, chunk, false);
	}

	/** With onlyIfHiding, skips the send when nothing in the chunk needs hiding (returns false then). */
	static boolean resendChunk(ServerPlayer viewer, LevelChunk chunk, boolean onlyIfHiding) {
		ServerLevel level = Compat.level(viewer);
		ChunkMask mask = prepareChunk(viewer, level, chunk);
		if (mask == null && onlyIfHiding) return false;
		ChunkMask.begin(mask);
		try {
			ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
			viewer.connection.send(packet);
			countOwn(viewer, packet);
		} finally {
			ChunkMask.end();
		}
		return true;
	}

	/** What to send for a cave block being revealed: the real block, unless it's a chest etc. the player can't see yet. */
	static BlockState revealState(ServerPlayer viewer, ViewerState v, BlockPos pos, BlockState real) {
		if (!config.hideBlocks || !Rules.hideableBlock(real) || exempt(viewer, v)) return real;
		WorldOccluder occ = occluder(Compat.level(viewer));
		if (canSeeBlock(viewer, v, occ, pos, real)) return real;
		v.addBlock(pos.asLong(), ChunkPos.asLong(pos), tick + blockInterval(viewer, pos));
		return fakeFor(occ, pos, real);
	}

	/** A block was dug open: a hidden block right behind it is looked at this same tick, so it doesn't change in front of them. */
	public static void opened(ServerPlayer viewer, BlockPos pos, BlockState now) {
		ViewerState v = view(viewer);
		if (v.hiddenBlocks.isEmpty() || !CaveMap.seeThrough(now)) return;
		for (Direction d : Direction.values()) {
			ViewerState.Hidden h = v.hiddenBlocks.get(BlockPos.asLong(pos.getX() + d.getStepX(), pos.getY() + d.getStepY(), pos.getZ() + d.getStepZ()));
			if (h != null && h.nextCheck > tick) v.addBlock(h.pos, h.chunk, tick);
		}
	}

	/** Called for block updates. Returns the state to send instead, or null to send the real one. */
	public static @Nullable BlockState blockUpdate(ServerPlayer viewer, BlockPos pos, BlockState state) {
		if (!config.hideBlocks) return null;
		ViewerState v = view(viewer);
		long key = pos.asLong();
		WorldOccluder occ = occluder(Compat.level(viewer));
		if (v.isBlockHidden(key)) {
			if (Rules.hideableBlock(state)) return fakeFor(occ, pos, state);
			v.removeBlock(key);
			return null;
		}
		if (!Rules.hideableBlock(state) || exempt(viewer, v)) return null;
		if (canSeeBlock(viewer, v, occ, pos, state)) return null;
		v.addBlock(key, ChunkPos.asLong(pos), tick + blockInterval(viewer, pos));
		return fakeFor(occ, pos, state);
	}

	// ---------------------------------------------------------------- stats

	public static Map<String, String> stats() {
		Map<String, String> m = new java.util.LinkedHashMap<>();
		long sum = 0, worst = 0;
		for (long t : tickNanos) {
			sum += t;
			worst = Math.max(worst, t);
		}
		int hiddenE = 0, pairs = 0, hiddenB = 0, players = 0;
		MinecraftServer s = server;
		if (s != null) {
			for (ServerPlayer p : s.getPlayerList().getPlayers()) {
				ViewerState v = view(p);
				players++;
				hiddenE += v.hiddenEntities;
				pairs += v.pairs.size();
				hiddenB += v.hiddenBlocks.size();
			}
		}
		m.put("Enabled", !config.enabled ? "no (\"enabled\": false in the config)" : paused ? "off for now (/antiesp on turns it back on)" : "yes");
		m.put("Players", String.valueOf(players));
		m.put("Entities hidden", hiddenE + " of " + pairs + " checked pairs");
		m.put("Blocks hidden", String.valueOf(hiddenB));
		m.put("Time per tick", String.format(java.util.Locale.ROOT, "%.3f ms avg, %.3f ms worst (last 5 s)",
				sum / (double) tickNanos.length / 1e6, worst / 1e6));
		m.put("Worst tick ever", String.format(java.util.Locale.ROOT, "%.3f ms", maxNanos / 1e6));
		m.put("Checks / skipped / flips / reveals", checks + " / " + skips + " / " + flips + " / " + reveals);
		m.put("Ticks over budget", String.valueOf(budgetHits));
		m.put("Left spectator (hidden again)", rehides + " times, " + rehideSent + " chunks re-sent, " + rehideSkipped + " skipped (nothing to hide)");
		m.put("Teammates (played together)", Teammates.count() + " pairs");
		m.put("Packets sent by Anti-ESP itself", ownPackets + " " + ownByKind);
		if (s != null) m.put("Caves", Caves.summary(s.getPlayerList().getPlayers()));
		return m;
	}

	public static Map<String, String> debug(ServerPlayer p) {
		ViewerState v = view(p);
		Map<String, String> m = new java.util.LinkedHashMap<>();
		m.put("Bypass / exempt", v.bypass + " / " + exempt(p, v));
		m.put("Entities hidden", v.hiddenEntities + " of " + v.pairs.size());
		m.put("Blocks hidden", String.valueOf(v.hiddenBlocks.size()));
		StringBuilder names = new StringBuilder();
		Map<Double, String> near = new java.util.TreeMap<>();
		for (ViewerState.Pair pair : v.pairs.values()) {
			if (pair.visible) continue;
			Entity e = Compat.level(p).getEntity(pair.id);
			if (e != null) near.put(p.distanceTo(e) + pair.id * 1e-9, e.getName().getString());
		}
		int k = 0;
		for (Map.Entry<Double, String> en : near.entrySet()) {
			if (k++ == 5) break;
			if (!names.isEmpty()) names.append(", ");
			names.append(en.getValue()).append(String.format(java.util.Locale.ROOT, " (%.0fm)", en.getKey()));
		}
		m.put("Nearest hidden", names.isEmpty() ? "-" : names.toString());
		return m;
	}

	/** One line about why a player does or doesn't get an entity (for tests and debugging). */
	public static String explain(ServerPlayer viewer, Entity target) {
		ViewerState v = view(viewer);
		ViewerState.Pair p = v.pairs.get(target.getId());
		StringBuilder b = new StringBuilder();
		b.append(p == null ? "no-state" : (p.visible ? "visible" : "hidden") + " lastSeen=" + (tick - p.lastSeen) + "t-ago next=" + (p.nextCheck - tick)
				+ " epoch=" + p.epoch + "/" + v.epoch + (p.dead ? " DEAD" : ""));
		b.append(" exempt=").append(exempt(viewer, v)).append(" always=").append(alwaysShow(viewer, target));
		b.append(" seenNow=").append(seen(viewer, v, target, occluder(Compat.level(viewer))));
		ChunkMapAccessor cma = (ChunkMapAccessor) Compat.level(viewer).getChunkSource().chunkMap;
		Object te = cma.wardenworks$entityMap().get(target.getId());
		if (te != null) {
			TrackedEntityAccessor t = (TrackedEntityAccessor) te;
			b.append(" vanillaSends=").append(t.wardenworks$seenBy().contains(viewer.connection));
			b.append(" range=").append(Math.min(t.wardenworks$effectiveRange(), cma.wardenworks$viewDistance(viewer) * 16));
		} else {
			b.append(" not-tracked");
		}
		b.append(String.format(java.util.Locale.ROOT, " dist=%.1f queue=%d", viewer.distanceTo(target), v.pairQueue.size()));
		return b.toString();
	}

	/** Lets tests and /antiesp debug read the state without exposing internals. */
	public static Map<Integer, Boolean> pairsOf(ServerPlayer p) {
		Map<Integer, Boolean> m = new HashMap<>();
		for (ViewerState.Pair pair : view(p).pairs.values()) m.put(pair.id, pair.visible);
		return m;
	}
}
