package dev.wardenworks.antiesp.los;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * Reads blocks straight from loaded chunks. Never loads a chunk: a chunk that isn't loaded counts as see-through
 * (fail-open, we'd rather show something than hide it by mistake).
 * Only full, solid, non-see-through blocks (stone, dirt, planks...) block sight. Glass, leaves, slabs, doors,
 * fences, water and so on never do.
 */
public final class WorldOccluder implements Raycast.Occluder {
	private static final int CACHE = 64; // power of two

	private final ServerLevel level;
	private final int minY, maxY, minSection;
	private final long[] keys = new long[CACHE];
	private final LevelChunk[] chunks = new LevelChunk[CACHE];
	private final boolean[] present = new boolean[CACHE];

	public WorldOccluder(ServerLevel level) {
		this.level = level;
		this.minY = level.getMinBuildHeight();
		this.maxY = (level.getMaxBuildHeight() - 1);
		this.minSection = level.getMinSection();
	}

	public ServerLevel level() {
		return level;
	}

	/** Forget cached chunks. Called every tick because chunks can unload. */
	public void reset() {
		java.util.Arrays.fill(present, false);
		java.util.Arrays.fill(chunks, null);
	}

	/** This chunk loaded or unloaded: don't go by what was read before. */
	public void forget(int cx, int cz) {
		int slot = (cx * 31 + cz) & (CACHE - 1);
		present[slot] = false;
		chunks[slot] = null;
	}

	public @Nullable LevelChunk chunk(int cx, int cz) {
		long key = ((long) cx << 32) ^ (cz & 0xffffffffL);
		int slot = (int) ((cx * 31 + cz) & (CACHE - 1));
		if (present[slot] && keys[slot] == key) return chunks[slot];
		LevelChunk c = level.getChunkSource().getChunkNow(cx, cz);
		keys[slot] = key;
		chunks[slot] = c;
		present[slot] = true;
		return c;
	}

	/** The block state, or null when the chunk isn't loaded or y is outside the world. */
	public @Nullable BlockState state(int x, int y, int z) {
		if (y < minY || y > maxY) return null;
		LevelChunk c = chunk(x >> 4, z >> 4);
		if (c == null) return null;
		LevelChunkSection s = c.getSections()[(y >> 4) - minSection];
		if (s.hasOnlyAir()) return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
		return s.getBlockState(x & 15, y & 15, z & 15);
	}

	@Override
	public boolean occludes(int x, int y, int z) {
		if (y < minY || y > maxY) return false;
		LevelChunk c = chunk(x >> 4, z >> 4);
		if (c == null) return false;
		LevelChunkSection s = c.getSections()[(y >> 4) - minSection];
		if (s.hasOnlyAir()) return false;
		return s.getBlockState(x & 15, y & 15, z & 15).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
	}
}
