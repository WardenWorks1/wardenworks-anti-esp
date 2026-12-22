package dev.wardenworks.antiesp.selftest;

import dev.wardenworks.antiesp.Compat;
import com.mojang.authlib.GameProfile;
import dev.wardenworks.antiesp.selftest.mixin.ConnectionAccessor;
//#if MC >= 1.21.6
import io.netty.channel.ChannelFutureListener;
//#else
import net.minecraft.network.PacketSendListener;
//#endif
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
//#if MC >= 1.21.9
import net.minecraft.world.level.chunk.PalettedContainerFactory;
//#endif
import org.jspecify.annotations.Nullable;

/**
 * A fake player whose "network card" writes down every packet the server sends.
 * From those packets it rebuilds what a hacked client would know: every entity an ESP could draw
 * and every block a freecam/x-ray could look at. That's the ground truth the tests check.
 */
final class Spy {
	/** One packet, when it arrived. */
	record Seen(long tick, Packet<?> packet) {
	}

	/** Like a normal client: 10 chunk view distance (the default client info says 2). */
	static final ClientInformation CLIENT = new ClientInformation("en_us", 10, net.minecraft.world.entity.player.ChatVisiblity.FULL, true, 0,
			//#if MC >= 1.21.2
			net.minecraft.world.entity.player.Player.DEFAULT_MAIN_HAND, false, false, net.minecraft.server.level.ParticleStatus.ALL);
			//#else
			net.minecraft.world.entity.player.Player.DEFAULT_MAIN_HAND, false, false);
			//#endif

	/** Why each entity was first sent (tick + Anti-ESP's view at that moment). */
	final Map<Integer, String> addTrace = new HashMap<>();
	int sinceMove;

	final String name;
	final SpyConnection conn;
	ServerPlayer player;

	/** Entities the client knows about (what an ESP would show). */
	final IntOpenHashSet known = new IntOpenHashSet();
	/** Every chunk the client has, decoded like the client does (what freecam and x-ray would look at). */
	final Long2ObjectOpenHashMap<LevelChunkSection[]> clientChunks = new Long2ObjectOpenHashMap<>();
	final LongOpenHashSet clientBlockEntities = new LongOpenHashSet();
	/** Light the client got, per chunk and light section (only for chunks in lightChunks, it's big). */
	final Long2ObjectOpenHashMap<byte[][]> clientBlockLight = new Long2ObjectOpenHashMap<>();
	final LongOpenHashSet lightChunks = new LongOpenHashSet();
	/** False for load-test spies: skip decoding chunks. */
	boolean model = true;
	/** Called after every packet that changed blocks on the client (for tests that must catch a single-packet flash). */
	java.util.function.@Nullable Consumer<Spy> afterBlocks;
	/** Every packet that mentions an entity id, by id. */
	final Map<Integer, List<Seen>> mentions = new HashMap<>();
	final List<Seen> all = new ArrayList<>();
	boolean keepAll = true;
	/** Every packet received (bundles counted by what's inside). */
	long packets;
	/** Moves the spy a little every tick during random-walk tests. */
	Runnable walker;
	/** Every eye position the player had, in order (repeats left out): "could they have seen it" checks use these. */
	final List<net.minecraft.world.phys.Vec3> eyes = new ArrayList<>();
	/** The blocks their eyes were in while they touched lava: everything within 6 blocks is sent for real then. */
	final java.util.Set<net.minecraft.core.BlockPos> lavaEyes = new java.util.LinkedHashSet<>();
	/** When each chunk was last received (server tick). */
	final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap chunkTick = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();

	/** Puts an entity somewhere (no checks, no interpolation). */
	static void snap(net.minecraft.world.entity.Entity e, double x, double y, double z, float yaw, float pitch) {
		//#if MC >= 1.21.5
		e.snapTo(x, y, z, yaw, pitch);
		//#else
		e.moveTo(x, y, z, yaw, pitch);
		//#endif
	}

	void noteEye() {
		if (player == null || player.isRemoved()) return;
		net.minecraft.world.phys.Vec3 e = player.getEyePosition();
		if (eyes.isEmpty() || eyes.get(eyes.size() - 1).distanceToSqr(e) > 1e-6) eyes.add(e);
		if (dev.wardenworks.antiesp.core.Caves.inLava(player)) lavaEyes.add(net.minecraft.core.BlockPos.containing(e));
	}

	private final List<Runnable> pendingAcks = new ArrayList<>();
	private final MinecraftServer server;
	//#if MC >= 1.21.9
	private final PalettedContainerFactory containers;
	//#endif

	Spy(MinecraftServer server, String name) {
		this.server = server;
		this.name = name;
		this.conn = new SpyConnection();
		//#if MC >= 1.21.9
		this.containers = PalettedContainerFactory.create(server.registryAccess());
		//#endif
	}

	private static UUID profileId(String name) {
		return UUID.nameUUIDFromBytes(("spy:" + name).getBytes());
	}

	void join(ServerLevel level, double x, double y, double z, float yaw, float pitch) {
		GameProfile profile = new GameProfile(profileId(name), name);
		// The test world keeps players, and one that joins dead, hurt or in armor from an earlier run breaks the checks.
		try {
			java.nio.file.Path saved = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR);
			java.nio.file.Files.deleteIfExists(saved.resolve(profileId(name) + ".dat"));
			java.nio.file.Files.deleteIfExists(saved.resolve(profileId(name) + ".dat_old"));
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
		player = new ServerPlayer(server, level, profile, CLIENT);
		Spy.snap(player, x, y, z, yaw, pitch);
		server.getPlayerList().placeNewPlayer(conn, player, new CommonListenerCookie(profile, 0, CLIENT, false));
		//#if MC >= 1.21.9
		player = server.getPlayerList().getPlayer(profile.id());
		//#else
		player = server.getPlayerList().getPlayer(profile.getId());
		//#endif
		// Answer the join teleport right away, or it would snap the spy back here after the test moves it.
		runAcks();
		moveTo(x, y, z, yaw, pitch);
	}

	void leave() {
		server.getPlayerList().remove(player);
	}

	/** Dies, then presses "Respawn" like a client does (the server makes a new player object). */
	void die() {
		//#if MC >= 1.21.2
		player.kill(Compat.level(player));
		//#else
		player.kill();
		//#endif
	}

	void respawn() {
		player.connection.handleClientCommand(new net.minecraft.network.protocol.game.ServerboundClientCommandPacket(
				net.minecraft.network.protocol.game.ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
		player = server.getPlayerList().getPlayer(player.getUUID());
		runAcks();
	}

	/** Moves like a real client would: new position, then the server re-checks chunks and entities. */
	void moveTo(double x, double y, double z, float yaw, float pitch) {
		double ox = player.getX(), oy = player.getY(), oz = player.getZ();
		Spy.snap(player, x, y, z, yaw, pitch);
		player.setYHeadRot(yaw);
		player.xo = ox;
		player.yo = oy;
		player.zo = oz;
		Compat.level(player).getChunkSource().move(player);
		sinceMove = 0;
		noteEye();
	}

	/** Runs the replies a client would send (chunk batch acks, teleport acks). Called at tick start. */
	void tick() {
		// A real client makes the server run the player's tick (armor changes, first-tick flags, ...).
		noteEye();
		if (player != null && !player.isRemoved()) {
			player.doTick();
			// Real clients send their position at least once a second even when standing still.
			if (++sinceMove >= 20) {
				sinceMove = 0;
				Compat.level(player).getChunkSource().move(player);
			}
		}
		runAcks();
	}

	void runAcks() {
		List<Runnable> copy = new ArrayList<>(pendingAcks);
		pendingAcks.clear();
		for (Runnable r : copy) r.run();
	}

	/** Kept for older tests: the whole world is watched now. */
	void watch(BlockPos pos) {
	}

	/** What the client has at this spot, or null when it doesn't have the chunk. */
	@Nullable BlockState clientBlock(BlockPos pos) {
		LevelChunkSection[] secs = clientChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
		if (secs == null) return null;
		int i = Compat.level(player).getSectionIndex(pos.getY());
		if (i < 0 || i >= secs.length) return null;
		return secs[i].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
	}

	/** Block light the client got for this spot, or -1 when unknown. */
	int clientBlockLight(BlockPos pos) {
		byte[][] layers = clientBlockLight.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
		if (layers == null) return -1;
		int li = Compat.level(player).getSectionIndex(pos.getY()) + 1;
		if (li < 0 || li >= layers.length) return -1;
		byte[] d = layers[li];
		if (d == null) return 0;
		int i = (pos.getY() & 15) << 8 | (pos.getZ() & 15) << 4 | (pos.getX() & 15);
		return d[i >> 1] >> 4 * (i & 1) & 15;
	}

	/** What a real client does when it breaks a block: it shows air at once (the server's update comes at the end of the tick). */
	void predictBreak(BlockPos pos) {
		setClientBlock(pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
	}

	private void setClientBlock(BlockPos pos, BlockState state) {
		LevelChunkSection[] secs = clientChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
		if (secs == null) return;
		int i = Compat.level(player).getSectionIndex(pos.getY());
		if (i < 0 || i >= secs.length) return;
		secs[i].setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state, false);
		// The client makes its own block entity for blocks that have one (a chest needs no extra packet).
		if (state.hasBlockEntity()) clientBlockEntities.add(pos.asLong());
		else clientBlockEntities.remove(pos.asLong());
	}

	boolean clientHasBlockEntity(BlockPos pos) {
		return clientBlockEntities.contains(pos.asLong());
	}

	List<Seen> mentionsOf(int id) {
		return mentions.getOrDefault(id, List.of());
	}

	void clearLog() {
		all.clear();
		mentions.clear();
	}

	// ------------------------------------------------------------ packet handling

	private void receive(Packet<?> packet) {
		if (packet instanceof ClientboundBundlePacket b) {
			for (Packet<?> sub : b.subPackets()) receive(sub);
			return;
		}
		long tick = server.getTickCount();
		packets++;
		if (keepAll) all.add(new Seen(tick, packet));
		for (int id : EntityIds.of(packet)) mentions.computeIfAbsent(id, k -> new ArrayList<>()).add(new Seen(tick, packet));

		// Experience orbs had their own packet until 1.21.5.
		//#if MC < 1.21.5
		if (packet instanceof net.minecraft.network.protocol.game.ClientboundAddExperienceOrbPacket p) known.add(p.getId());
		//#endif
		if (packet instanceof ClientboundAddEntityPacket p) {
			known.add(p.getId());
			if (!addTrace.containsKey(p.getId()) && player != null) {
				try {
					net.minecraft.world.entity.Entity e = Compat.level(player).getEntity(p.getId());
					addTrace.put(p.getId(), "t=" + tick + (e == null ? " ?" : " " + dev.wardenworks.antiesp.core.AntiEsp.explain(player, e)));
				} catch (Throwable t) {
					addTrace.put(p.getId(), "t=" + tick + " " + t);
				}
			}
		} else if (packet instanceof ClientboundRemoveEntitiesPacket p) {
			for (int id : p.getEntityIds()) known.remove(id);
		} else if (packet instanceof ClientboundLevelChunkWithLightPacket p) {
			readChunk(p);
		} else if (packet instanceof ClientboundForgetLevelChunkPacket p) {
			forget(p.pos());
		} else if (packet instanceof ClientboundBlockUpdatePacket p) {
			if (model) setClientBlock(p.getPos(), p.getBlockState());
		} else if (packet instanceof ClientboundSectionBlocksUpdatePacket p) {
			if (model) p.runUpdates(this::setClientBlock);
		} else if (packet instanceof ClientboundLightUpdatePacket p) {
			readLight(p.getX(), p.getZ(), p.getLightData());
		} else if (packet instanceof ClientboundBlockEntityDataPacket p) {
			if (model && clientChunks.containsKey(ChunkPos.asLong(p.getPos().getX() >> 4, p.getPos().getZ() >> 4))) clientBlockEntities.add(p.getPos().asLong());
		}
		if (afterBlocks != null && (packet instanceof ClientboundLevelChunkWithLightPacket || packet instanceof ClientboundBlockUpdatePacket
				|| packet instanceof ClientboundSectionBlocksUpdatePacket || packet instanceof ClientboundBlockEntityDataPacket)) {
			afterBlocks.accept(this);
		}
		if (packet instanceof ClientboundChunkBatchFinishedPacket) {
			pendingAcks.add(() -> player.connection.chunkSender.onChunkBatchReceivedByClient(64.0F));
		} else if (packet instanceof ClientboundPlayerPositionPacket p) {
			//#if MC >= 1.21.2
			int id = p.id();
			//#else
			int id = p.getId();
			//#endif
			pendingAcks.add(() -> player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(id)));
		}
	}

	private void forget(ChunkPos cp) {
		clientChunks.remove(cp.toLong());
		clientBlockLight.remove(cp.toLong());
		clientBlockEntities.removeIf(pos -> BlockPos.getX(pos) >> 4 == cp.x && BlockPos.getZ(pos) >> 4 == cp.z);
	}

	private LevelChunkSection emptySection() {
		//#if MC >= 1.21.9
		return new LevelChunkSection(containers);
		//#elif MC >= 1.21.2
		return new LevelChunkSection(server.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME));
		//#else
		return new LevelChunkSection(server.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME));
		//#endif
	}

	/** Decodes the chunk exactly like the client does. */
	private void readChunk(ClientboundLevelChunkWithLightPacket p) {
		if (!model) return;
		int cx = p.getX(), cz = p.getZ();
		ServerLevel level = Compat.level(player);
		FriendlyByteBuf buf = p.getChunkData().getReadBuffer();
		int count = level.getSectionsCount();
		LevelChunkSection[] sections = new LevelChunkSection[count];
		for (int i = 0; i < count; i++) {
			sections[i] = emptySection();
			sections[i].read(buf);
		}
		clientChunks.put(ChunkPos.asLong(cx, cz), sections);
		chunkTick.put(ChunkPos.asLong(cx, cz), server.getTickCount());
		clientBlockEntities.removeIf(pos -> BlockPos.getX(pos) >> 4 == cx && BlockPos.getZ(pos) >> 4 == cz);
		p.getChunkData().getBlockEntitiesTagsConsumer(cx, cz).accept((pos, type, tag) -> clientBlockEntities.add(pos.asLong()));
		clientBlockLight.remove(ChunkPos.asLong(cx, cz));
		readLight(cx, cz, p.getLightData());
	}

	private void readLight(int cx, int cz, ClientboundLightUpdatePacketData d) {
		long key = ChunkPos.asLong(cx, cz);
		if (!lightChunks.contains(key)) return;
		byte[][] layers = clientBlockLight.computeIfAbsent(key, k -> new byte[Compat.level(player).getSectionsCount() + 2][]);
		int k = 0;
		for (int li = d.getBlockYMask().nextSetBit(0); li >= 0; li = d.getBlockYMask().nextSetBit(li + 1)) {
			if (li < layers.length) layers[li] = d.getBlockUpdates().get(k).clone();
			k++;
		}
		for (int li = d.getEmptyBlockYMask().nextSetBit(0); li >= 0; li = d.getEmptyBlockYMask().nextSetBit(li + 1)) {
			if (li < layers.length) layers[li] = new byte[2048];
		}
	}

	/** Pulls entity ids out of any packet (fields named id, entityId, ...Id, vehicle, passengers). */
	static final class EntityIds {
		private static final Map<Class<?>, List<Field>> CACHE = new HashMap<>();

		static int[] of(Packet<?> packet) {
			List<Field> fields = CACHE.computeIfAbsent(packet.getClass(), EntityIds::scan);
			if (fields.isEmpty()) return new int[0];
			IntOpenHashSet ids = new IntOpenHashSet();
			for (Field f : fields) {
				try {
					Object v = f.get(packet);
					if (v instanceof Integer i) ids.add(i.intValue());
					else if (v instanceof int[] arr) for (int i : arr) ids.add(i);
					else if (v instanceof it.unimi.dsi.fastutil.ints.IntList l) ids.addAll(l);
				} catch (IllegalAccessException ignored) {
				}
			}
			return ids.toIntArray();
		}

		private static List<Field> scan(Class<?> c) {
			List<Field> out = new ArrayList<>();
			String pkg = c.getPackageName();
			if (!pkg.startsWith("net.minecraft.network.protocol.game")) return out;
			String n = c.getSimpleName();
			// Packets that use ids for something other than entities.
			if (n.contains("Container") || n.contains("Ping") || n.contains("KeepAlive") || n.contains("PlayerPosition")
					|| n.contains("BlockChangedAck") || n.contains("Login") || n.contains("Respawn") || n.contains("Waypoint")
					|| n.contains("Recipe") || n.contains("Map") || n.contains("Chat") || n.contains("Command")) {
				return out;
			}
			for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
				for (Field f : k.getDeclaredFields()) {
					if (Modifier.isStatic(f.getModifiers())) continue;
					String fn = f.getName();
					boolean intLike = f.getType() == int.class || f.getType() == int[].class
							|| it.unimi.dsi.fastutil.ints.IntList.class.isAssignableFrom(f.getType());
					if (!intLike) continue;
					if (fn.equals("id") || fn.endsWith("Id") || fn.equals("entity") || fn.equals("vehicle") || fn.equals("passengers") || fn.equals("entityIds")) {
						if (fn.equals("sequence") || fn.equals("containerId") || fn.equals("stateId")) continue;
						f.setAccessible(true);
						out.add(f);
					}
				}
			}
			return out;
		}
	}

	/** A Connection with no real network: everything sent to it is handed to the spy. */
	final class SpyConnection extends Connection {
		SpyConnection() {
			super(PacketFlow.SERVERBOUND);
			((ConnectionAccessor) (Object) this).selftest$setChannel(new EmbeddedChannel());
		}

		@Override
		public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> info, T listener) {
			((ConnectionAccessor) (Object) this).selftest$setListener(listener);
		}

		@Override
		public void setupOutboundProtocol(ProtocolInfo<?> info) {
		}

		@Override
		//#if MC >= 1.21.6
		public void send(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush) {
		//#else
		public void send(Packet<?> packet, @Nullable PacketSendListener listener, boolean flush) {
		//#endif
			receive(packet);
		}

		@Override
		public void runOnceConnected(Consumer<Connection> consumer) {
			consumer.accept(this);
		}
	}
}
