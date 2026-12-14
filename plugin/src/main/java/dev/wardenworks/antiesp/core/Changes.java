package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

/**
 * Remembers when blocks last changed in each chunk of one world. Lets us skip a re-check when neither side moved
 * and nothing was built or broken between them.
 */
final class Changes {
	private final Long2LongOpenHashMap last = new Long2LongOpenHashMap();

	Changes() {
		last.defaultReturnValue(Long.MIN_VALUE);
	}

	void mark(int chunkX, int chunkZ, long now) {
		last.put(Keys.chunk(chunkX, chunkZ), now);
	}

	/** True if any block changed at or after tick `since` in the chunks covering this box (or the box is too big to say). */
	boolean changedSince(long since, double minX, double minZ, double maxX, double maxZ) {
		if (last.isEmpty()) return false;
		int x0 = Keys.floor(minX) >> 4, x1 = Keys.floor(maxX) >> 4;
		int z0 = Keys.floor(minZ) >> 4, z1 = Keys.floor(maxZ) >> 4;
		if ((long) (x1 - x0 + 1) * (z1 - z0 + 1) > 36) return true;
		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) {
				if (last.get(Keys.chunk(x, z)) >= since) return true;
			}
		}
		return false;
	}

	void prune(long olderThan) {
		last.values().removeIf(t -> t < olderThan);
	}
}
