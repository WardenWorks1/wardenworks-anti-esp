package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

/**
 * Remembers when blocks last changed in each chunk. Lets us skip a re-check when neither player moved
 * and nothing was built or broken between them.
 */
public final class Changes {
	private static final Map<Level, Long2LongOpenHashMap> LAST = new IdentityHashMap<>();

	private Changes() {
	}

	public static void mark(Level level, int chunkX, int chunkZ) {
		Long2LongOpenHashMap m = LAST.computeIfAbsent(level, k -> {
			Long2LongOpenHashMap n = new Long2LongOpenHashMap();
			n.defaultReturnValue(Long.MIN_VALUE);
			return n;
		});
		m.put(ChunkPos.asLong(chunkX, chunkZ), AntiEsp.now());
	}

	/**
	 * True if any block changed at or after tick `since` in the chunks covering this box (or the box is too big to say).
	 * "At" counts too: a block placed early in a tick is marked with the same number as the check at the end of the tick before.
	 */
	public static boolean changedSince(Level level, long since, double minX, double minZ, double maxX, double maxZ) {
		Long2LongOpenHashMap m = LAST.get(level);
		if (m == null || m.isEmpty()) return false;
		int x0 = (int) Math.floor(minX) >> 4, x1 = (int) Math.floor(maxX) >> 4;
		int z0 = (int) Math.floor(minZ) >> 4, z1 = (int) Math.floor(maxZ) >> 4;
		if ((long) (x1 - x0 + 1) * (z1 - z0 + 1) > 36) return true;
		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) {
				if (m.get(ChunkPos.asLong(x, z)) >= since) return true;
			}
		}
		return false;
	}

	/** Forget old entries now and then. */
	public static void prune(long olderThan) {
		for (Long2LongOpenHashMap m : LAST.values()) m.values().removeIf(t -> t < olderThan);
	}

	static void forget(Level level) {
		LAST.remove(level);
	}

	public static void clear() {
		LAST.clear();
	}
}
