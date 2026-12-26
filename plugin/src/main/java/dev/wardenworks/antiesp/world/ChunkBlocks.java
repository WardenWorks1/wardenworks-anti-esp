package dev.wardenworks.antiesp.world;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import org.bukkit.ChunkSnapshot;
import org.bukkit.World;
import org.jetbrains.annotations.Nullable;

/**
 * The blocks and light of one loaded chunk, by section and place in the section (y << 8 | z << 4 | x). On Paper they're
 * read right where the server keeps them. Everywhere else from a copy Bukkit makes of the chunk, which takes a lot longer.
 */
public final class ChunkBlocks {
	// All with plain Object types, so calls to them are as fast as the game's own.
	private static final MethodHandle LEVEL, CHUNK, SECTIONS, STATE, ID, LIGHT, LAYER, WHERE, BYTES;
	private static final Object BLOCK_LAYER, SKY_LAYER;
	/** False when this server doesn't have them, or when they give wrong answers. */
	private static boolean direct;
	private static boolean checked;
	private static int wrong;

	static {
		MethodHandle level = null, chunk = null, sections = null, state = null, id = null, light = null, layer = null, where = null, bytes = null;
		Object block = null, sky = null;
		boolean ok = false;
		try {
			MethodHandles.Lookup l = MethodHandles.publicLookup();
			Class<?> world = Class.forName(org.bukkit.Bukkit.getServer().getClass().getPackageName() + ".CraftWorld");
			Class<?> serverLevel = Class.forName("net.minecraft.server.level.ServerLevel");
			Class<?> levelChunk = Class.forName("net.minecraft.world.level.chunk.LevelChunk");
			Class<?> section = Class.forName("net.minecraft.world.level.chunk.LevelChunkSection");
			Class<?> blockState = Class.forName("net.minecraft.world.level.block.state.BlockState");
			Class<?> engine = Class.forName("net.minecraft.world.level.lighting.LevelLightEngine");
			Class<?> listener = Class.forName("net.minecraft.world.level.lighting.LayerLightEventListener");
			Class<?> lightLayer = Class.forName("net.minecraft.world.level.LightLayer");
			Class<?> sectionPos = Class.forName("net.minecraft.core.SectionPos");
			Class<?> dataLayer = Class.forName("net.minecraft.world.level.chunk.DataLayer");
			level = l.unreflect(world.getMethod("getHandle")).asType(MethodType.methodType(Object.class, Object.class));
			chunk = l.unreflect(serverLevel.getMethod("getChunkIfLoaded", int.class, int.class)).asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
			sections = l.unreflect(levelChunk.getMethod("getSections")).asType(MethodType.methodType(Object[].class, Object.class));
			state = l.unreflect(section.getMethod("getBlockState", int.class, int.class, int.class))
					.asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class));
			id = l.unreflect(Class.forName("net.minecraft.world.level.block.Block").getMethod("getId", blockState)).asType(MethodType.methodType(int.class, Object.class));
			light = l.unreflect(serverLevel.getMethod("getLightEngine")).asType(MethodType.methodType(Object.class, Object.class));
			layer = l.unreflect(engine.getMethod("getLayerListener", lightLayer)).asType(MethodType.methodType(Object.class, Object.class, Object.class));
			where = l.unreflect(sectionPos.getMethod("of", int.class, int.class, int.class)).asType(MethodType.methodType(Object.class, int.class, int.class, int.class));
			MethodHandle data = l.unreflect(listener.getMethod("getDataLayerData", sectionPos)).asType(MethodType.methodType(Object.class, Object.class, Object.class));
			MethodHandle array = l.unreflect(dataLayer.getMethod("getData")).asType(MethodType.methodType(byte[].class, Object.class));
			// null when the section has no light data
			MethodHandle none = MethodHandles.dropArguments(MethodHandles.constant(byte[].class, null), 0, Object.class);
			MethodHandle has = l.findStatic(java.util.Objects.class, "nonNull", MethodType.methodType(boolean.class, Object.class));
			bytes = MethodHandles.filterReturnValue(data, MethodHandles.guardWithTest(has, array, none));
			block = lightLayer.getField("BLOCK").get(null);
			sky = lightLayer.getField("SKY").get(null);
			ok = true;
		} catch (Throwable t) {
			// Spigot, or something moved: copies then.
		}
		LEVEL = level;
		CHUNK = chunk;
		SECTIONS = sections;
		STATE = state;
		ID = id;
		LIGHT = light;
		LAYER = layer;
		WHERE = where;
		BYTES = bytes;
		BLOCK_LAYER = block;
		SKY_LAYER = sky;
		direct = ok;
	}

	private final int cx, cz, minSection;
	private final boolean hasSky;
	private Object @Nullable [] sections;
	private @Nullable Object level;
	private @Nullable ChunkSnapshot copy;
	private @Nullable Object lastState;
	private int lastId;

	private ChunkBlocks(int cx, int cz, int minSection, boolean hasSky) {
		this.cx = cx;
		this.cz = cz;
		this.minSection = minSection;
		this.hasSky = hasSky;
	}

	/** Are blocks read right from the server's own chunks? */
	public static boolean direct() {
		return direct;
	}

	/** This chunk as it is now (only to be used right away). It has to be loaded, and this thread's to read. */
	public static ChunkBlocks of(World w, int cx, int cz) {
		ChunkBlocks b = new ChunkBlocks(cx, cz, w.getMinHeight() >> 4, w.getEnvironment() == World.Environment.NORMAL);
		if (direct) {
			try {
				b.level = (Object) LEVEL.invokeExact((Object) w);
				Object c = (Object) CHUNK.invokeExact(b.level, cx, cz);
				if (c != null) b.sections = (Object[]) SECTIONS.invokeExact(c);
				if (b.sections != null && !checked) check(b, w);
			} catch (Throwable t) {
				b.sections = null;
				direct = false;
			}
		}
		if (b.sections == null) b.copy = w.getChunkAt(cx, cz).getChunkSnapshot(false, false, false);
		return b;
	}

	/**
	 * Do both ways give the same blocks and light? Asked until they do once. Light can change in between (other threads
	 * work on it), so only five times wrong means the short way is no good here.
	 */
	private static void check(ChunkBlocks b, World w) {
		ChunkBlocks c = new ChunkBlocks(b.cx, b.cz, b.minSection, b.hasSky);
		c.copy = w.getChunkAt(b.cx, b.cz).getChunkSnapshot(false, false, false);
		if (same(b, c)) {
			checked = true;
			return;
		}
		if (++wrong >= 5) direct = false;
		b.sections = null;
	}

	private static boolean same(ChunkBlocks b, ChunkBlocks c) {
		for (int s = 0; s < b.sections.length; s++) {
			for (int i = 0; i < 4096; i += 7) if (b.id(s, i) != c.id(s, i)) return false;
			if (!Arrays.equals(b.light(s, false), c.light(s, false)) || b.hasSky && !Arrays.equals(b.light(s, true), c.light(s, true))) return false;
		}
		return true;
	}

	/** The id the client knows this block by. */
	public int id(int s, int i) {
		if (sections == null) return BlockTable.idOf(copy.getBlockData(i & 15, (minSection + s << 4) + (i >> 8), i >> 4 & 15));
		try {
			Object st = (Object) STATE.invokeExact(sections[s], i & 15, i >> 8, i >> 4 & 15);
			if (st == lastState) return lastId;
			lastState = st;
			return lastId = (int) ID.invokeExact(st);
		} catch (Throwable t) {
			throw new IllegalStateException("Can't read a block", t);
		}
	}

	/** The section's light as it's sent: half a byte per block. Null when it's all 0. Not to be changed. */
	public byte @Nullable [] light(int s, boolean sky) {
		if (sky && !hasSky) return null;
		byte[] out;
		if (sections != null) {
			try {
				Object engine = (Object) LIGHT.invokeExact(level);
				Object layer = (Object) LAYER.invokeExact(engine, sky ? SKY_LAYER : BLOCK_LAYER);
				out = (byte[]) BYTES.invokeExact(layer, (Object) WHERE.invokeExact(cx, minSection + s, cz));
			} catch (Throwable t) {
				throw new IllegalStateException("Can't read the light", t);
			}
			if (out == null && sky) return FULL;
		} else {
			out = new byte[2048];
			int y0 = minSection + s << 4;
			for (int i = 0; i < 4096; i++) {
				int x = i & 15, y = y0 + (i >> 8), z = i >> 4 & 15;
				int l = sky ? copy.getBlockSkyLight(x, y, z) : copy.getBlockEmittedLight(x, y, z);
				out[i >> 1] |= (byte) ((i & 1) == 0 ? l : l << 4);
			}
		}
		if (out != null) for (byte b : out) if (b != 0) return out;
		return null;
	}

	private static final byte[] FULL = new byte[2048];

	static {
		Arrays.fill(FULL, (byte) -1);
	}
}
