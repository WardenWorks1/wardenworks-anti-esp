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
