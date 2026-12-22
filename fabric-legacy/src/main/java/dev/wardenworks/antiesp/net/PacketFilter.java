package dev.wardenworks.antiesp.net;

import dev.wardenworks.antiesp.Compat;
import com.mojang.datafixers.util.Pair;
import dev.wardenworks.antiesp.core.AntiEsp;
import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.Rules;
import dev.wardenworks.antiesp.core.ViewerState;
import dev.wardenworks.antiesp.mixin.LivingEntityAccessor;
import dev.wardenworks.antiesp.mixin.PlayerAccessor;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Looks at every packet right before it goes to a player, and edits or drops the ones that would
 * give away something the player can't see.
 */
public final class PacketFilter {
	/** Set while we send our own packets, so they skip the filter. */
	private static volatile @Nullable Thread bypass;
	/** Who made the sound being sent right now (set by ServerLevelMixin). */
	public static @Nullable Entity soundSource;

	private PacketFilter() {
	}

	public static void sendUnfiltered(ServerPlayer player, Packet<?> packet) {
		dev.wardenworks.antiesp.core.AntiEsp.countOwn(player, packet);
		sendUnfiltered(player.connection, packet, null);
	}

	/** listener is the send callback (a ChannelFutureListener from 1.21.6 on, a PacketSendListener before). */
	private static void sendUnfiltered(ServerGamePacketListenerImpl conn, Packet<?> packet, @Nullable Object listener) {
		Thread me = Thread.currentThread();
		Thread prev = bypass;
		bypass = me;
		try {
			//#if MC >= 1.21.6
			conn.send(packet, (io.netty.channel.ChannelFutureListener) listener);
			//#else
			conn.send(packet, (net.minecraft.network.PacketSendListener) listener);
			//#endif
		} finally {
			bypass = prev;
		}
	}

	/** Returns true when we took care of the packet (sent something else or nothing). */
	public static boolean handle(ServerGamePacketListenerImpl conn, Packet<?> packet, @Nullable Object listener) {
		if (bypass == Thread.currentThread() || !AntiEsp.active()) return false;
		ServerPlayer viewer = conn.player;
		MinecraftServer server = AntiEsp.server();
		if (viewer == null || server == null || !server.isSameThread()) return false;
		Object out;
		try {
			out = transform(viewer, packet);
		} catch (Throwable t) {
			AntiEsp.LOG.error("[Anti-ESP] Packet filter failed for {}, sending it unchanged.", packet.getClass().getSimpleName(), t);
			return false;
		}
		if (out == packet) return false;
		if (out instanceof Packet<?> p) {
			sendUnfiltered(conn, p, listener);
		} else if (out instanceof List<?> list) {
			for (int i = 0; i < list.size(); i++) {
				sendUnfiltered(conn, (Packet<?>) list.get(i), i == list.size() - 1 ? listener : null);
			}
		}
		return true;
	}

	/** Returns the same packet, a new packet, a list of packets, or null to drop it. */
	@SuppressWarnings("unchecked")
	static @Nullable Object transform(ServerPlayer viewer, Packet<?> packet) {
		if (packet instanceof ClientboundBundlePacket bundle) {
			List<Packet<? super ClientGamePacketListener>> list = null;
			int i = 0;
			for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
				Object t = transform(viewer, sub);
				if (t != sub && list == null) {
					list = new ArrayList<>();
					int j = 0;
					for (Packet<? super ClientGamePacketListener> prev : bundle.subPackets()) {
						if (j++ >= i) break;
						list.add(prev);
					}
				}
				if (list != null) {
					if (t instanceof ClientboundBundlePacket inner) for (Packet<? super ClientGamePacketListener> q : inner.subPackets()) list.add(q);
					else if (t instanceof Packet<?> p) list.add((Packet<? super ClientGamePacketListener>) p);
					else if (t instanceof List<?> many) for (Object o : many) list.add((Packet<? super ClientGamePacketListener>) o);
				}
				i++;
			}
			return list == null ? packet : new ClientboundBundlePacket(list);
		}
		if (packet instanceof ClientboundBlockUpdatePacket p) return blockUpdate(viewer, p);
		if (packet instanceof ClientboundSectionBlocksUpdatePacket p) return sectionUpdate(viewer, p);
		if (packet instanceof ClientboundSoundPacket p) return sound(viewer, p);
		if (packet instanceof ClientboundSetEntityDataPacket p) return entityData(viewer, p);
		if (packet instanceof ClientboundSetEquipmentPacket p) return equipment(viewer, p);
		if (packet instanceof ClientboundLevelChunkWithLightPacket p) {
			Caves.maskChunkLight(viewer, p); // made for this player only, so edited in place
			return packet;
		}
		if (packet instanceof ClientboundLightUpdatePacket p) return Caves.maskLight(viewer, p);
		if (packet instanceof ClientboundBlockEntityDataPacket p) return hiddenBlock(viewer, p.getPos()) ? null : packet;
		if (packet instanceof ClientboundBlockEventPacket p) return hiddenBlock(viewer, p.getPos()) ? null : packet;
		if (packet instanceof ClientboundLevelEventPacket p) return !p.isGlobalEvent() && hiddenBlock(viewer, p.getPos()) ? breakSound(viewer, p) : packet;
		if (packet instanceof ClientboundTakeItemEntityPacket p) return pickup(viewer, p);
		if (packet instanceof ClientboundExplodePacket p) return explosion(viewer, p);
		if (packet instanceof ClientboundSoundEntityPacket p) return entitySound(viewer, p);
		if (packet instanceof ClientboundLevelParticlesPacket p) {
			return Caves.covered(viewer, BlockPos.containing(p.getX(), p.getY(), p.getZ())) || atHiddenPlayer(viewer, p.getX(), p.getY(), p.getZ()) ? null : packet;
		}
		if (packet instanceof ClientboundBlockDestructionPacket p) {
			ViewerState v = AntiEsp.view(viewer);
			if (!v.isEntityHidden(p.getId()) && !hiddenBlock(viewer, p.getPos())) {
				if (p.getProgress() >= 0 && p.getProgress() < 10) v.cracks.add(p.getId());
				else v.cracks.remove(p.getId());
				return packet;
			}
			// Went out of sight while digging: the cracks they were sent are taken off (the client goes by the id, not the
			// spot, when it removes them), or they'd stay for 20 seconds.
			return v.cracks.remove(p.getId()) ? new ClientboundBlockDestructionPacket(p.getId(), BlockPos.ZERO, -1) : null;
		}
		if (packet instanceof ClientboundForgetLevelChunkPacket p) {
			AntiEsp.forgetChunk(viewer, p.pos());
			return packet;
		}
		if (packet instanceof ClientboundRespawnPacket || packet instanceof ClientboundLoginPacket) {
			AntiEsp.resetViewer(viewer);
			return packet;
		}
		return packet;
	}

	/** Swapped-out chest etc., or a block in a hidden cave the player got as fill. */
	private static boolean hiddenBlock(ServerPlayer viewer, BlockPos pos) {
		return AntiEsp.view(viewer).isBlockHidden(pos) || Caves.covered(viewer, pos);
	}

	// ---------------------------------------------------------------- blocks

	private static @Nullable Object blockUpdate(ServerPlayer viewer, ClientboundBlockUpdatePacket p) {
		AntiEsp.opened(viewer, p.getPos(), p.getBlockState());
		if (Caves.withhold(viewer, p.getPos())) return null; // the player has fill there (or can't see it) and keeps it
		BlockState fake = AntiEsp.blockUpdate(viewer, p.getPos(), p.getBlockState());
		return fake == null ? p : new ClientboundBlockUpdatePacket(p.getPos(), fake);
	}

	/** Many block changes in one section. Only rebuilt when a hidden, hideable or covered block is involved. */
	private static @Nullable Object sectionUpdate(ServerPlayer viewer, ClientboundSectionBlocksUpdatePacket p) {
		ViewerState v = AntiEsp.view(viewer);
		int[] count = {0};
		boolean[] touched = {false};
		p.runUpdates((pos, state) -> {
			count[0]++;
			AntiEsp.opened(viewer, pos, state);
			if (!touched[0] && (Rules.hideableBlock(state) || v.isBlockHidden(pos) || Caves.withhold(viewer, pos))) touched[0] = true;
		});
		if (!touched[0]) return p;
		short[] where = new short[count[0]];
		BlockState[] states = new BlockState[count[0]];
		int[] n = {0};
		SectionPos[] section = {null};
		p.runUpdates((pos, state) -> {
			if (section[0] == null) section[0] = SectionPos.of(pos);
			if (Caves.withhold(viewer, pos)) return;
			BlockPos at = pos.immutable();
			BlockState fake = AntiEsp.blockUpdate(viewer, at, state);
			where[n[0]] = SectionPos.sectionRelativePos(at);
			states[n[0]++] = fake == null ? state : fake;
		});
		if (n[0] == 0) return null;
		return Caves.sectionPacket(section[0], where, states, n[0]);
	}

	// ---------------------------------------------------------------- extras

	/** Sounds from hidden things are snapped to the middle of a grid square. */
	private static Object sound(ServerPlayer viewer, ClientboundSoundPacket p) {
		if (!AntiEsp.config.fuzzSounds) return p;
		ViewerState v = AntiEsp.view(viewer);
		if (AntiEsp.exempt(viewer, v)) return p;
		double x = p.getX(), y = p.getY(), z = p.getZ();
		double near = AntiEsp.config.alwaysVisibleDistance;
		if (viewer.distanceToSqr(x, y, z) <= near * near) return p;
		boolean fuzz = false;
		Entity src = soundSource;
		if (src != null && src != viewer && v.isEntityHidden(src.getId())) {
			fuzz = true;
		} else if (v.hiddenBlockCount() > 0 && nearHiddenBlock(v, x, y, z)) {
			fuzz = true;
		} else if (Caves.covered(viewer, BlockPos.containing(x, y, z))) {
			fuzz = true; // comes from inside a hidden cave
		} else if (v.hiddenEntityCount() > 0) {
			AABB box = new AABB(x - 1.5, y - 2.5, z - 1.5, x + 1.5, y + 1.5, z + 1.5);
			fuzz = !Compat.level(viewer).getEntities((Entity) null, box, e -> v.isEntityHidden(e.getId())).isEmpty();
		}
		return fuzz ? soundAt(p.getSound(), p.getSource(), x, y, z, p.getVolume(), p.getPitch(), p.getSeed()) : p;
	}

	/** The sound of something hidden: from the middle of the grid square it's in. */
	private static ClientboundSoundPacket soundAt(Holder<SoundEvent> sound, SoundSource source, double x, double y, double z, float volume, float pitch, long seed) {
		double g = AntiEsp.config.soundGrid;
		if (AntiEsp.config.fuzzSounds) {
			x = Math.floor(x / g) * g + g / 2;
			y = Math.floor(y / g) * g + g / 2;
			z = Math.floor(z / g) * g + g / 2;
		}
		return new ClientboundSoundPacket(sound, source, x, y, z, volume, pitch, seed);
	}

	/** Explosions tell exactly where they are. One that pushes them (or is in sight) goes out as it is, others are only heard. */
	private static Object explosion(ServerPlayer viewer, ClientboundExplodePacket p) {
		//#if MC >= 1.21.2
		Vec3 at = p.center(), push = p.playerKnockback().orElse(Vec3.ZERO);
		Holder<SoundEvent> sound = p.explosionSound();
		//#else
		Vec3 at = new Vec3(p.getX(), p.getY(), p.getZ()), push = new Vec3(p.getKnockbackX(), p.getKnockbackY(), p.getKnockbackZ());
		Holder<SoundEvent> sound = p.getExplosionSound();
		//#endif
		if (push.lengthSqr() > 1e-6 || AntiEsp.explosionSeen(viewer, at.x, at.y, at.z)) return p;
		net.minecraft.util.RandomSource r = viewer.getRandom();
		return soundAt(sound, SoundSource.BLOCKS, at.x, at.y, at.z, 4.0F, (1.0F + (r.nextFloat() - r.nextFloat()) * 0.2F) * 0.7F, r.nextLong()); // as the game plays it
	}

	/** Goat horns and riptide are tied to the player: a client that doesn't have that player plays nothing. */
	private static Object entitySound(ServerPlayer viewer, ClientboundSoundEntityPacket p) {
		if (!AntiEsp.view(viewer).isEntityHidden(p.getId())) return p;
		Entity e = Compat.level(viewer).getEntity(p.getId());
		return e == null ? p : soundAt(p.getSound(), p.getSource(), e.getX(), e.getY(), e.getZ(), p.getVolume(), p.getPitch(), p.getSeed());
	}

	/**
	 * Someone hidden picked something up. A client that doesn't have that player lets the item fly to its own player,
	 * as if they got it: only the sound is sent.
	 */
	private static Object pickup(ServerPlayer viewer, ClientboundTakeItemEntityPacket p) {
		if (!AntiEsp.view(viewer).isEntityHidden(p.getPlayerId())) return p;
		Entity e = Compat.level(viewer).getEntity(p.getItemId());
		if (e == null) return p;
		boolean orb = e instanceof net.minecraft.world.entity.ExperienceOrb;
		net.minecraft.util.RandomSource r = viewer.getRandom();
		float a = r.nextFloat() - r.nextFloat();
		return soundAt(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(orb ? SoundEvents.EXPERIENCE_ORB_PICKUP : SoundEvents.ITEM_PICKUP), SoundSource.PLAYERS,
				e.getX(), e.getY(), e.getZ(), orb ? 0.1F : 0.2F, orb ? a * 0.35F + 0.9F : a * 1.4F + 2.0F, r.nextLong());
	}

	/** Blocks breaking out of sight are still heard (the packet itself would show the particles too). Other effects are dropped. */
	private static @Nullable Object breakSound(ServerPlayer viewer, ClientboundLevelEventPacket p) {
		if (p.getType() != net.minecraft.world.level.block.LevelEvent.PARTICLES_DESTROY_BLOCK) return null;
		BlockState state = net.minecraft.world.level.block.Block.stateById(p.getData());
		if (state.isAir()) return null;
		net.minecraft.world.level.block.SoundType s = state.getSoundType();
		return soundAt(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(s.getBreakSound()), SoundSource.BLOCKS, p.getPos().getX() + 0.5, p.getPos().getY() + 0.5,
				p.getPos().getZ() + 0.5, (s.getVolume() + 1) / 2, s.getPitch() * 0.8F, viewer.getRandom().nextLong());
	}

	/** Particles of someone landing, a sweep hit, hearts: they're sent at the exact spot, also when that player is hidden. */
	private static boolean atHiddenPlayer(ServerPlayer viewer, double x, double y, double z) {
		ViewerState v = AntiEsp.view(viewer);
		if (v.hiddenEntityCount() == 0) return false;
		AABB box = new AABB(x - 1.5, y - 2.5, z - 1.5, x + 1.5, y + 1.5, z + 1.5);
		return !Compat.level(viewer).getEntities((Entity) null, box, e -> e instanceof Player && v.isEntityHidden(e.getId())).isEmpty();
	}

	private static boolean nearHiddenBlock(ViewerState v, double x, double y, double z) {
		int by = (int) Math.floor(y);
		for (double ox = -0.5; ox <= 0.5; ox += 0.5) {
			for (double oz = -0.5; oz <= 0.5; oz += 0.5) {
				if (v.isBlockHidden(BlockPos.asLong((int) Math.floor(x + ox), by, (int) Math.floor(z + oz)))) return true;
			}
		}
		return false;
	}

	/** Other players' health is sent as full, and absorption as none. */
	private static Object entityData(ServerPlayer viewer, ClientboundSetEntityDataPacket p) {
		if (!AntiEsp.config.spoofHealth || p.id() == viewer.getId()) return p;
		int healthId = LivingEntityAccessor.wardenworks$healthData().id();
		int absorptionId = PlayerAccessor.wardenworks$absorptionData().id();
		boolean has = false;
		for (SynchedEntityData.DataValue<?> dv : p.packedItems()) {
			if (dv.id() == healthId || dv.id() == absorptionId) {
				has = true;
				break;
			}
		}
		if (!has) return p;
		Entity e = Compat.level(viewer).getEntity(p.id());
		if (!(e instanceof Player target)) return p;
		if (AntiEsp.exempt(viewer, AntiEsp.view(viewer))) return p;
		List<SynchedEntityData.DataValue<?>> out = new ArrayList<>(p.packedItems().size());
		for (SynchedEntityData.DataValue<?> dv : p.packedItems()) {
			if (dv.id() == healthId && dv.value() instanceof Float f) {
				float shown = f > 0 ? target.getMaxHealth() : f;
				out.add(new SynchedEntityData.DataValue<>(healthId, EntityDataSerializers.FLOAT, shown));
			} else if (dv.id() == absorptionId) {
				out.add(new SynchedEntityData.DataValue<>(absorptionId, EntityDataSerializers.FLOAT, 0.0F));
			} else {
				out.add(dv);
			}
		}
		return new ClientboundSetEntityDataPacket(p.id(), out);
	}

	/** Other entities' gear is sent without durability, enchantments (glint kept) or stack size. */
	private static Object equipment(ServerPlayer viewer, ClientboundSetEquipmentPacket p) {
		if (!AntiEsp.config.stripEquipment || p.getEntity() == viewer.getId()) return p;
		boolean changed = false;
		List<Pair<EquipmentSlot, ItemStack>> out = new ArrayList<>(p.getSlots().size());
		for (Pair<EquipmentSlot, ItemStack> slot : p.getSlots()) {
			ItemStack clean = clean(slot.getSecond());
			if (clean != slot.getSecond()) changed = true;
			out.add(Pair.of(slot.getFirst(), clean));
		}
		if (!changed || AntiEsp.exempt(viewer, AntiEsp.view(viewer))) return p;
		return new ClientboundSetEquipmentPacket(p.getEntity(), out);
	}

	public static ItemStack clean(ItemStack s) {
		if (s.isEmpty()) return s;
		boolean damaged = s.isDamaged();
		ItemEnchantments ench = s.get(DataComponents.ENCHANTMENTS);
		boolean enchanted = ench != null && !ench.isEmpty();
		boolean stacked = s.getCount() > 1;
		if (!damaged && !enchanted && !stacked) return s;
		ItemStack c = s.copy();
		if (stacked) c.setCount(1);
		if (damaged) c.setDamageValue(0);
		if (enchanted) {
			c.set(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
			if (!c.has(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)) c.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
		}
		return c;
	}
}
