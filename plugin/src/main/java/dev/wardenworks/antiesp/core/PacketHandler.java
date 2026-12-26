package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.Equipment;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.waypoint.AzimuthWaypointInfo;
import com.github.retrooper.packetevents.protocol.world.waypoint.ChunkWaypointInfo;
import com.github.retrooper.packetevents.protocol.world.waypoint.TrackedWaypoint;
import com.github.retrooper.packetevents.protocol.world.waypoint.Vec3iWaypointInfo;
import com.github.retrooper.packetevents.protocol.world.waypoint.WaypointInfo;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerAcknowledgeBlockChanges;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockBreakAnimation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCollectItem;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntitySoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerExplosion;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnExperienceOrb;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateLight;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWaypoint;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Projectile;

/**
 * The network side. Runs on Netty threads, never takes AntiEsp.LOCK.
 *
 * Block packets are held (cancelled and queued for the player's next tick, in order). The "block changes confirmed"
 * packet is held with them: if it got there first, the client would put back the block it just broke (its last word
 * from the server) until the held update came, so a broken block showed up again for a moment.
 *
 * Entity packets are dropped for entities the player mustn't have, and a hideable entity's first spawn is held until the tick has decided.
 */
public final class PacketHandler extends PacketListenerAbstract {
	private static final Set<PacketTypeCommon> HELD = Set.of(
			PacketType.Play.Server.CHUNK_DATA, PacketType.Play.Server.UNLOAD_CHUNK, PacketType.Play.Server.BLOCK_CHANGE,
			PacketType.Play.Server.MULTI_BLOCK_CHANGE, PacketType.Play.Server.BLOCK_ENTITY_DATA, PacketType.Play.Server.UPDATE_LIGHT,
			PacketType.Play.Server.SOUND_EFFECT, PacketType.Play.Server.BLOCK_ACTION, PacketType.Play.Server.EFFECT,
			PacketType.Play.Server.BLOCK_BREAK_ANIMATION, PacketType.Play.Server.ACKNOWLEDGE_BLOCK_CHANGES);

	/** Packets whose first field is the entity id (a VarInt). */
	private static final Set<PacketTypeCommon> BY_ID = Set.of(
			PacketType.Play.Server.ENTITY_RELATIVE_MOVE, PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION,
			PacketType.Play.Server.ENTITY_ROTATION, PacketType.Play.Server.ENTITY_TELEPORT, PacketType.Play.Server.ENTITY_POSITION_SYNC,
			PacketType.Play.Server.ENTITY_HEAD_LOOK, PacketType.Play.Server.ENTITY_VELOCITY, PacketType.Play.Server.ENTITY_METADATA,
			PacketType.Play.Server.ENTITY_EQUIPMENT, PacketType.Play.Server.ENTITY_EFFECT, PacketType.Play.Server.REMOVE_ENTITY_EFFECT,
			PacketType.Play.Server.UPDATE_ATTRIBUTES, PacketType.Play.Server.ENTITY_ANIMATION, PacketType.Play.Server.HURT_ANIMATION,
			PacketType.Play.Server.DAMAGE_EVENT, PacketType.Play.Server.SET_PASSENGERS, PacketType.Play.Server.COLLECT_ITEM,
			PacketType.Play.Server.MOVE_MINECART);

	public PacketHandler() {
		super(PacketListenerPriority.HIGH);
	}

	@Override
	public void onPacketSend(PacketSendEvent event) {
		if (event.isCancelled() || event.getConnectionState() != ConnectionState.PLAY || !AntiEsp.started) return;
		UUID id = event.getUser().getUUID();
		if (id == null) return;
		PacketTypeCommon type = event.getPacketType();
		try {
			if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN
					|| type == PacketType.Play.Server.CONFIGURATION_START) {
				Viewer v = AntiEsp.viewer(id);
				v.user = event.getUser();
				v.net.clear();
				v.blocked.clear();
				v.playerIds.clear();
				v.retrack.clear();
				v.orbs.clear();
				v.shownUuids.clear();
				v.held.clear();
				if (type == PacketType.Play.Server.JOIN_GAME) v.waypoints.clear();
				v.queue.add(Viewer.RESET);
				return;
			}
			Viewer v = AntiEsp.existing(id);
			if (v == null) return;
			if (HELD.contains(type)) {
				hold(event, v, type);
			} else if (type == PacketType.Play.Server.PARTICLE) {
				if ((v.hasCovered || !v.blocked.isEmpty()) && !v.exemptNow) particles(event, v);
			} else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
				spawn(event, v);
			} else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
				destroy(event, v);
			} else if (type == PacketType.Play.Server.PLAYER_INFO_REMOVE) {
				infoRemove(event, v);
			} else if (type == PacketType.Play.Server.WAYPOINT) {
				if (AntiEsp.locatorBar) waypoint(event, v);
			} else if (type == PacketType.Play.Server.ENTITY_SOUND_EFFECT) {
				if (!v.blocked.isEmpty()) entitySound(event, v);
			} else if (type == PacketType.Play.Server.SPAWN_EXPERIENCE_ORB) {
				orb(event, v);
			} else if (type == PacketType.Play.Server.EXPLOSION) {
				explosion(event, v);
			} else if (BY_ID.contains(type)) {
				byId(event, v, type);
				if (type == PacketType.Play.Server.COLLECT_ITEM && !event.isCancelled() && !v.blocked.isEmpty()) pickup(event, v);
			} else if (type == PacketType.Play.Server.ENTITY_STATUS || type == PacketType.Play.Server.ATTACH_ENTITY) {
				if (!v.blocked.isEmpty()) {
					int eid = peekInt(event);
					if (v.blocked.contains(eid)) event.setCancelled(true);
				}
			}
		} catch (Throwable t) {
			AntiEsp.problem(t); // fail-open: the packet goes out as it is
		}
	}

	private static void hold(PacketSendEvent event, Viewer v, PacketTypeCommon type) {
		Object w;
		if (type == PacketType.Play.Server.CHUNK_DATA) w = chunk(new WrapperPlayServerChunkData(event));
		else if (type == PacketType.Play.Server.UNLOAD_CHUNK) w = new WrapperPlayServerUnloadChunk(event);
		else if (type == PacketType.Play.Server.BLOCK_CHANGE) w = new WrapperPlayServerBlockChange(event);
		else if (type == PacketType.Play.Server.MULTI_BLOCK_CHANGE) w = new WrapperPlayServerMultiBlockChange(event);
		else if (type == PacketType.Play.Server.BLOCK_ENTITY_DATA) w = new WrapperPlayServerBlockEntityData(event);
		else if (type == PacketType.Play.Server.UPDATE_LIGHT) w = new WrapperPlayServerUpdateLight(event);
		else if (type == PacketType.Play.Server.SOUND_EFFECT) w = new WrapperPlayServerSoundEffect(event);
		else if (type == PacketType.Play.Server.BLOCK_ACTION) w = new WrapperPlayServerBlockAction(event);
		else if (type == PacketType.Play.Server.EFFECT) w = new WrapperPlayServerEffect(event);
		else if (type == PacketType.Play.Server.ACKNOWLEDGE_BLOCK_CHANGES) w = new WrapperPlayServerAcknowledgeBlockChanges(event);
		else w = new WrapperPlayServerBlockBreakAnimation(event);
		event.setCancelled(true);
		v.queue.add(w);
	}

	/** Looks through a chunk here already, so the tick doesn't have to. */
	private static Viewer.ChunkIn chunk(WrapperPlayServerChunkData w) {
		BaseChunk[] secs = w.getColumn().getChunks();
		long[][] see = new long[secs.length][];
		LongArrayList hide = new LongArrayList();
		for (int s = 0; s < secs.length; s++) {
			see[s] = Sections.seeThrough(secs[s]);
			Sections.toHide(secs[s], s, hide);
		}
		return new Viewer.ChunkIn(w, see, hide);
	}

	/** Particles are held too: ones inside a hidden cave would give it away. */
	private static void particles(PacketSendEvent event, Viewer v) {
		Object buf = event.getByteBuf();
		int at = ByteBufHelper.readerIndex(buf);
		double x, y, z;
		try {
			ByteBufHelper.readBoolean(buf);
			if (AntiEsp.particleFlags == 2) ByteBufHelper.readBoolean(buf);
			x = ByteBufHelper.readDouble(buf);
			y = ByteBufHelper.readDouble(buf);
			z = ByteBufHelper.readDouble(buf);
		} finally {
			ByteBufHelper.readerIndex(buf, at);
		}
		Object copy = event.getFullBufferClone();
		event.setCancelled(true);
		v.queue.add(new Viewer.Particles(Keys.floor(x), Keys.floor(y), Keys.floor(z), copy));
	}

	private static void spawn(PacketSendEvent event, Viewer v) {
		int start = ByteBufHelper.readerIndex(event.getByteBuf());
		WrapperPlayServerSpawnEntity w = new WrapperPlayServerSpawnEntity(event);
		int eid = w.getEntityId();
		EntityType bt;
		try {
			bt = SpigotConversionUtil.toBukkitEntityType(w.getEntityType());
		} catch (Throwable t) {
			bt = null;
		}
		if (bt == EntityType.PLAYER) v.playerIds.add(eid);
		else if (bt == EntityType.EXPERIENCE_ORB) v.orbs.add(eid);
		if (eid == v.selfId || !Rules.hideableType(bt)) return;
		hold(event, v, eid, w.getUUID().orElse(null), null, start, atOnce(v, bt, w));
	}

	/** Older versions have a packet of their own for experience orbs, without a UUID. */
	private static void orb(PacketSendEvent event, Viewer v) {
		int start = ByteBufHelper.readerIndex(event.getByteBuf());
		WrapperPlayServerSpawnExperienceOrb w = new WrapperPlayServerSpawnExperienceOrb(event);
		v.orbs.add(w.getEntityId());
		if (Rules.hideableType(EntityType.EXPERIENCE_ORB)) hold(event, v, w.getEntityId(), null, new Vector3d(w.getX(), w.getY(), w.getZ()), start, false);
		else ByteBufHelper.readerIndex(event.getByteBuf(), start);
	}

	/**
	 * Sent on without waiting a tick, for fighting: what they shot themselves or someone in sight shot, and a crystal or
	 * TNT right next to them. The tick still checks it after.
	 */
	private static boolean atOnce(Viewer v, EntityType type, WrapperPlayServerSpawnEntity w) {
		Class<?> k = type.getEntityClass();
		if (k != null && Projectile.class.isAssignableFrom(k)) {
			int by = w.getData();
			return by != 0 && (by == v.selfId || Byte.valueOf(Viewer.VISIBLE).equals(v.net.get(by)));
		}
		return (type == EntityType.END_CRYSTAL || type == EntityType.TNT) && near(v, w.getPosition(), 6);
	}

	private static boolean near(Viewer v, Vector3d at, double r) {
		double dx = at.getX() - v.eyeX, dy = at.getY() - v.eyeY, dz = at.getZ() - v.eyeZ;
		return dx * dx + dy * dy + dz * dz <= r * r;
	}

	/** Explosions tell exactly where they are. One that pushes them (or is right there) goes out at once, the rest is looked at. */
	private static void explosion(PacketSendEvent event, Viewer v) {
		if (v.exemptNow || !AntiEsp.config.enabled || AntiEsp.paused || !AntiEsp.config.hide.other) return;
		int start = ByteBufHelper.readerIndex(event.getByteBuf());
		WrapperPlayServerExplosion w = new WrapperPlayServerExplosion(event);
		ByteBufHelper.readerIndex(event.getByteBuf(), start);
		Vector3d push = w.getKnockback();
		if (push != null && push.getX() * push.getX() + push.getY() * push.getY() + push.getZ() * push.getZ() > 1e-6 || near(v, w.getPosition(), 6)) return;
		Object copy = event.getFullBufferClone();
		event.setCancelled(true);
		v.queue.add(new Viewer.Explosion(w.getPosition(), w.getExplosionSoundOrNull(), copy));
	}

	/** A hideable entity's spawn: kept back until the tick has decided, unless it's known they can have it. */
	private static void hold(PacketSendEvent event, Viewer v, int eid, UUID uuid, Vector3d at, int start, boolean atOnce) {
		v.user = event.getUser();
		if (atOnce && v.net.get(eid) == null || v.exemptNow || !AntiEsp.config.enabled || AntiEsp.paused) {
			setState(v, eid, Viewer.VISIBLE);
			v.queue.add(new Viewer.Request(eid, uuid, true, null, at));
			return;
		}
		Byte state = v.net.get(eid);
		if (state != null && state == Viewer.VISIBLE) {
			v.retrack.remove(eid); // our resend is through: the next "remove" is a real one
			return; // shown on purpose
		}
		Queue<Object> held = new ConcurrentLinkedQueue<>();
		ByteBufHelper.readerIndex(event.getByteBuf(), start); // reading it above moved this
		held.add(event.getFullBufferClone());
		event.setCancelled(true);
		setState(v, eid, Viewer.PENDING);
		v.held.put(eid, held);
		v.queue.add(new Viewer.Request(eid, uuid, false, held, at));
	}

	static void setState(Viewer v, int eid, byte state) {
		if (state != Viewer.PENDING) v.held.remove(eid);
		v.net.put(eid, state);
		if (state == Viewer.VISIBLE) v.blocked.remove(eid);
		else v.blocked.add(eid);
	}

	private static void destroy(PacketSendEvent event, Viewer v) {
		WrapperPlayServerDestroyEntities w = new WrapperPlayServerDestroyEntities(event);
		int[] ids = w.getEntityIds();
		if (ids.length == 2 && ids[0] == ids[1]) {
			// The same one twice: our own hide (AntiEsp.hidePlayer), the server never does that. The tick still follows it.
			w.setEntityIds(new int[] {ids[0]});
			event.markForReEncode(true);
			return;
		}
		long now = System.currentTimeMillis();
		int[] keep = new int[ids.length], gone = new int[ids.length];
		int k = 0, g = 0;
		for (int eid : ids) {
			Long until = v.retrack.get(eid);
			if (until != null) {
				v.retrack.remove(eid);
				if (until >= now) continue; // our own resend: the client never had it
			}
			Byte state = v.net.get(eid);
			keep[k++] = eid;
			// Everything but players is hidden through Bukkit, which sends this. For a player it's the server's.
			if (state != null && state == Viewer.HIDDEN && !v.playerIds.contains(eid)) continue;
			v.net.remove(eid);
			v.blocked.remove(eid);
			v.held.remove(eid);
			v.playerIds.remove(eid);
			v.orbs.remove(eid);
			gone[g++] = eid;
		}
		if (g > 0) v.queue.add(new Viewer.Destroyed(java.util.Arrays.copyOf(gone, g)));
		if (k == ids.length) return;
		if (k == 0) {
			event.setCancelled(true);
		} else {
			w.setEntityIds(java.util.Arrays.copyOf(keep, k));
			event.markForReEncode(true);
		}
	}

	/** Sending a player again (hide + show through Bukkit) also takes them off the tab list: that part is dropped. */
	private static void infoRemove(PacketSendEvent event, Viewer v) {
		if (v.retrackInfo.isEmpty()) return;
		WrapperPlayServerPlayerInfoRemove w = new WrapperPlayServerPlayerInfoRemove(event);
		long now = System.currentTimeMillis();
		List<UUID> keep = new ArrayList<>();
		boolean changed = false;
		for (UUID u : w.getProfileIds()) {
			Long until = v.retrackInfo.remove(u);
			if (until != null && until >= now) {
				changed = true;
				continue;
			}
			keep.add(u);
		}
		if (!changed) return;
		if (keep.isEmpty()) {
			event.setCancelled(true);
		} else {
			w.setProfileIds(keep);
			event.markForReEncode(true);
		}
	}

	/** Hidden players' directions point at the middle of a square this wide: two of them from different spots don't give the exact place. */
	private static final double LOCATOR_GRID = 64;

	/** Locator bar: a player we don't know to be in sight only shows as a rough direction. */
	private static void waypoint(PacketSendEvent event, Viewer v) {
		WrapperPlayServerWaypoint w = new WrapperPlayServerWaypoint(event);
		TrackedWaypoint wp = w.getWaypoint();
		if (wp == null || wp.getIdentifier() == null || !wp.getIdentifier().isLeft()) return;
		UUID target = wp.getIdentifier().getLeft();
		if (target == null) return;
		if (w.getOperation() == WrapperPlayServerWaypoint.Operation.UNTRACK) {
			v.waypoints.remove(target);
			return;
		}
		WaypointInfo info = wp.getInfo();
		boolean exact = !AntiEsp.config.protectLocatorBar || !AntiEsp.config.hide.players || v.exemptNow || AntiEsp.paused
				|| v.shownUuids.contains(target);
		int kind = info instanceof Vec3iWaypointInfo ? 1 : info instanceof ChunkWaypointInfo ? 2 : 3;
		Integer last = v.waypoints.put(target, exact ? kind : 3);
		// The client ignores an update of another kind than it has (it would keep the old spot): send it as a new one then.
		if (last != null && last != (exact ? kind : 3) && w.getOperation() == WrapperPlayServerWaypoint.Operation.UPDATE) {
			w.setOperation(WrapperPlayServerWaypoint.Operation.TRACK);
			event.markForReEncode(true);
		}
		if (exact) return;
		double tx, tz;
		if (info instanceof Vec3iWaypointInfo vi) {
			tx = vi.getPosition().getX() + 0.5;
			tz = vi.getPosition().getZ() + 0.5;
		} else if (info instanceof ChunkWaypointInfo ci) {
			tx = (ci.getChunkX() << 4) + 8;
			tz = (ci.getChunkZ() << 4) + 8;
		} else {
			// Direction only already (far away). That one is exact, and two of those cross right at them.
			Viewer t = AntiEsp.existing(target);
			if (!(info instanceof AzimuthWaypointInfo) || t == null || t.eyeWorld == null || !t.eyeWorld.equals(v.eyeWorld)) return;
			tx = t.eyeX;
			tz = t.eyeZ;
		}
		tx = Math.floor(tx / LOCATOR_GRID) * LOCATOR_GRID + LOCATOR_GRID / 2;
		tz = Math.floor(tz / LOCATOR_GRID) * LOCATOR_GRID + LOCATOR_GRID / 2;
		float angle = (float) Math.atan2(v.eyeX - tx, tz - v.eyeZ); // same as the game: a yaw, 0 = south
		w.setWaypoint(new TrackedWaypoint(wp.getIdentifier(), wp.getIcon(), new AzimuthWaypointInfo(angle)));
		event.markForReEncode(true);
	}

	private static void byId(PacketSendEvent event, Viewer v, PacketTypeCommon type) {
		if (!v.blocked.isEmpty()) {
			int eid = peekVarInt(event);
			if (v.blocked.contains(eid)) {
				Queue<Object> held = v.held.get(eid);
				if (held != null) held.add(event.getFullBufferClone());
				event.setCancelled(true);
				return;
			}
		}
		if (type == PacketType.Play.Server.ENTITY_METADATA) health(event, v);
		else if (type == PacketType.Play.Server.ENTITY_EQUIPMENT) equipment(event, v);
	}

	/** Goat horns and riptide are tied to the player: a client that doesn't have that player plays nothing. */
	private static void entitySound(PacketSendEvent event, Viewer v) {
		WrapperPlayServerEntitySoundEffect w = new WrapperPlayServerEntitySoundEffect(event);
		if (!v.blocked.contains(w.getEntityId())) return;
		event.setCancelled(true);
		v.queue.add(new Viewer.EntitySound(w));
	}

	/**
	 * Someone hidden picked something up. A client that doesn't have that player lets the item fly to its own player,
	 * as if they got it: only the sound is sent.
	 */
	private static void pickup(PacketSendEvent event, Viewer v) {
		WrapperPlayServerCollectItem w = new WrapperPlayServerCollectItem(event);
		if (!v.blocked.contains(w.getCollectorEntityId())) return;
		event.setCancelled(true);
		v.queue.add(new Viewer.Pickup(w.getCollectorEntityId(), v.orbs.contains(w.getCollectedEntityId())));
	}

	private static int peekVarInt(PacketSendEvent event) {
		Object buf = event.getByteBuf();
		int at = ByteBufHelper.readerIndex(buf);
		try {
			return ByteBufHelper.readVarInt(buf);
		} finally {
			ByteBufHelper.readerIndex(buf, at);
		}
	}

	private static int peekInt(PacketSendEvent event) {
		Object buf = event.getByteBuf();
		int at = ByteBufHelper.readerIndex(buf);
		try {
			return ByteBufHelper.readInt(buf);
		} finally {
			ByteBufHelper.readerIndex(buf, at);
		}
	}

	/** Other players' health is sent as full, and absorption as none. */
	private static void health(PacketSendEvent event, Viewer v) {
		if (!AntiEsp.config.spoofHealth || v.exemptNow || v.playerIds.isEmpty()) return;
		int eid = peekVarInt(event);
		if (eid == v.selfId || !v.playerIds.contains(eid)) return;
		WrapperPlayServerEntityMetadata w = new WrapperPlayServerEntityMetadata(event);
		boolean changed = false;
		for (EntityData<?> d : w.getEntityMetadata()) {
			if (d.getType() != EntityDataTypes.FLOAT || !(d.getValue() instanceof Float f)) continue;
			if (d.getIndex() == 9 && f > 0) {
				// Health. Index 9 on every 1.21 version.
				Float max = AntiEsp.MAX_HEALTH.get(eid);
				@SuppressWarnings("unchecked")
				EntityData<Float> fd = (EntityData<Float>) d;
				fd.setValue(max == null ? 20.0F : max);
				changed = true;
			} else if (d.getIndex() >= 15) {
				// Absorption: the only float a player has past the living entity part (its index moved in 1.21.9).
				@SuppressWarnings("unchecked")
				EntityData<Float> fd = (EntityData<Float>) d;
				fd.setValue(0.0F);
				changed = true;
			}
		}
		if (changed) event.markForReEncode(true);
	}

	/** Other entities' gear is sent without durability, enchantments (glint kept) or stack size. */
	private static void equipment(PacketSendEvent event, Viewer v) {
		if (!AntiEsp.config.stripEquipment || v.exemptNow) return;
		int eid = peekVarInt(event);
		if (eid == v.selfId) return;
		WrapperPlayServerEntityEquipment w = new WrapperPlayServerEntityEquipment(event);
		boolean changed = false;
		for (Equipment eq : w.getEquipment()) {
			ItemStack s = eq.getItem();
			if (s == null || s.isEmpty()) continue;
			ItemStack c = clean(s);
			if (c != s) {
				eq.setItem(c);
				changed = true;
			}
		}
		if (changed) event.markForReEncode(true);
	}

	static ItemStack clean(ItemStack s) {
		boolean stacked = s.getAmount() > 1;
		boolean damaged = s.hasComponent(ComponentTypes.DAMAGE) && s.getComponentOr(ComponentTypes.DAMAGE, 0) > 0;
		boolean enchanted = s.hasComponent(ComponentTypes.ENCHANTMENTS)
				&& s.getComponent(ComponentTypes.ENCHANTMENTS).map(e -> !e.isEmpty()).orElse(false);
		if (!stacked && !damaged && !enchanted) return s;
		ItemStack c = s.copy();
		if (stacked) c.setAmount(1);
		if (damaged) c.setDamageValue(0);
		if (enchanted) {
			c.unsetComponent(ComponentTypes.ENCHANTMENTS);
			if (!c.hasComponent(ComponentTypes.ENCHANTMENT_GLINT_OVERRIDE)) c.setComponent(ComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
		}
		return c;
	}
}
