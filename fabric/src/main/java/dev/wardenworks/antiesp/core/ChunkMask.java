package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * The edited copy of a chunk for one player, used while its chunk packet is built.
 * The real chunk is never touched.
 */
public final class ChunkMask {
	private static final ThreadLocal<ChunkMask> CURRENT = new ThreadLocal<>();

	final LevelChunk chunk;
	final LevelChunkSection[] sections;
	/** Chests etc. swapped out because the player can't see them. */
	final LongOpenHashSet hidden;
	/** Hidden cave blocks sent as fill (per section, may be null). */
	final long[] @Nullable [] covered;
	final int minSection;

	ChunkMask(LevelChunk chunk, LevelChunkSection[] sections, @Nullable LongArrayList hidden, long[] @Nullable [] covered, int minSection) {
		this.chunk = chunk;
		this.sections = sections;
		this.hidden = hidden == null ? new LongOpenHashSet() : new LongOpenHashSet(hidden);
		this.covered = covered;
		this.minSection = minSection;
	}

	public static void begin(@Nullable ChunkMask mask) {
		if (mask == null) CURRENT.remove();
		else CURRENT.set(mask);
	}

	public static void end() {
		CURRENT.remove();
	}

	/** Sections to write for this chunk (edited copies when something is hidden). */
	public static LevelChunkSection[] sections(LevelChunk chunk, LevelChunkSection[] real) {
		ChunkMask m = CURRENT.get();
		return m != null && m.chunk == chunk ? m.sections : real;
	}

	private boolean isCovered(BlockPos pos) {
		if (covered == null) return false;
		int s = (pos.getY() >> 4) - minSection;
		return s >= 0 && s < covered.length && Bits.get(covered[s], Bits.index(pos.getX(), pos.getY(), pos.getZ()));
	}

	/** The height maps sent with this chunk: a chest that was swapped for air doesn't count in them. */
	public static java.util.Collection<Map.Entry<net.minecraft.world.level.levelgen.Heightmap.Types, net.minecraft.world.level.levelgen.Heightmap>> heightmaps(
			LevelChunk chunk, java.util.Collection<Map.Entry<net.minecraft.world.level.levelgen.Heightmap.Types, net.minecraft.world.level.levelgen.Heightmap>> real) {
		ChunkMask m = CURRENT.get();
		if (m == null || m.chunk != chunk || m.hidden.isEmpty()) return real;
		var out = new java.util.ArrayList<Map.Entry<net.minecraft.world.level.levelgen.Heightmap.Types, net.minecraft.world.level.levelgen.Heightmap>>(real.size());
		for (var e : real) out.add(e.getKey().sendToClient() ? Map.entry(e.getKey(), m.lowered(e.getKey(), e.getValue())) : e);
		return out;
	}

	/** This height map, brought down to what's sent. The real one isn't touched. */
	private net.minecraft.world.level.levelgen.Heightmap lowered(net.minecraft.world.level.levelgen.Heightmap.Types type, net.minecraft.world.level.levelgen.Heightmap real) {
		int bottom = minSection << 4;
		net.minecraft.util.SimpleBitStorage data = null;
		for (long p : hidden) {
			int x = BlockPos.getX(p) & 15, z = BlockPos.getZ(p) & 15, was = data == null ? real.getFirstAvailable(x, z) : data.get(z << 4 | x) + bottom, h = was;
			while (h > bottom && !type.isOpaque().test(sections[(h - 1 >> 4) - minSection].getBlockState(x, h - 1 & 15, z))) h--;
			if (h == was) continue;
			if (data == null) data = new net.minecraft.util.SimpleBitStorage(net.minecraft.util.Mth.ceillog2(chunk.getHeight() + 1), 256, real.getRawData().clone());
			data.set(z << 4 | x, h - bottom);
		}
		if (data == null) return real;
		var out = new net.minecraft.world.level.levelgen.Heightmap(chunk, type);
		out.setRawData(chunk, type, data.getRaw());
		return out;
	}

	/** Block entities to send for this chunk (hidden ones left out). */
	public static Map<BlockPos, BlockEntity> blockEntities(LevelChunk chunk, Map<BlockPos, BlockEntity> real) {
		ChunkMask m = CURRENT.get();
		if (m == null || m.chunk != chunk) return real;
		Map<BlockPos, BlockEntity> out = new HashMap<>(real.size());
		for (Map.Entry<BlockPos, BlockEntity> e : real.entrySet()) {
			if (!m.hidden.contains(e.getKey().asLong()) && !m.isCovered(e.getKey())) out.put(e.getKey(), e.getValue());
		}
		return out;
	}
}
