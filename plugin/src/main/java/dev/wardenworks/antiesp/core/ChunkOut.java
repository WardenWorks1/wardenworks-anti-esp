package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.protocol.nbt.NBTLongArray;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import dev.wardenworks.antiesp.world.BlockTable;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.HashMap;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * A chunk on its way to a player. The tick has decided what they mustn't have of it, taking that out is left to the
 * network thread.
 *
 * @param covered hidden caves and ground, per section (see CaveView.covered). Null when there's nothing.
 * @param swaps   chests and the like they can't see: s << 44 | place << 32 | what they get instead. Null when there are none.
 * @param tiles   the block entities that stay in. Null when that's all of them.
 */
record ChunkOut(WrapperPlayServerChunkData chunk, CaveMap map, long[] @Nullable [] covered, @Nullable LongArrayList swaps, TileEntity @Nullable [] tiles) {
	PacketWrapper<?> finish() {
		Column col = chunk.getColumn();
		if (covered != null || swaps != null) {
			BaseChunk[] secs = col.getChunks().clone();
			int at = 0;
			for (int s = 0; s < secs.length; s++) {
				LongArrayList mine = null;
				while (swaps != null && at < swaps.size() && (int) (swaps.getLong(at) >>> 44) == s) {
					if (mine == null) mine = new LongArrayList();
					mine.add(swaps.getLong(at++) & 0xFFF_FFFFFFFFL);
				}
				long[] c = covered == null || s >= covered.length ? null : covered[s];
				if (secs[s] != null && (c != null || mine != null)) secs[s] = Sections.change(secs[s], c, Caves.fill(map, (map.minSection + s) << 4), mine);
			}
			if (swaps != null) lowerHeights(col, secs, swaps);
			TileEntity[] left = tiles == null ? col.getTileEntities() : tiles;
			col = col.getHeightmaps() != null
					? new Column(col.getX(), col.getZ(), col.isFullChunk(), secs, left, col.getHeightmaps())
					: new Column(col.getX(), col.getZ(), col.isFullChunk(), secs, left, col.getHeightMaps());
			if (covered != null && chunk.getLightData() != null) Caves.maskLight(chunk.getLightData(), covered);
		}
		return new WrapperPlayServerChunkData(col, chunk.getLightData(), chunk.isIgnoreOldData());
	}

	/** The height maps that come with a chunk still count a chest that was swapped for air: brought down to what's sent. */
	private static void lowerHeights(Column col, BaseChunk[] secs, LongArrayList swaps) {
		Map<String, long[]> maps = new HashMap<>();
		if (col.getHeightmaps() != null) {
			for (var e : col.getHeightmaps().entrySet()) maps.put(e.getKey().getSerializationKey(), e.getValue());
		} else if (col.getHeightMaps() != null) {
			for (var e : col.getHeightMaps().getTags().entrySet()) if (e.getValue() instanceof NBTLongArray a) maps.put(e.getKey(), a.getValue());
		}
		int bits = 32 - Integer.numberOfLeadingZeros(secs.length * 16), per = 64 / bits;
		long mask = (1L << bits) - 1;
		for (var e : maps.entrySet()) {
			long[] data = e.getValue();
			if (data == null || data.length != (256 + per - 1) / per) continue;
			boolean surface = e.getKey().startsWith("WORLD_SURFACE"), leaves = !e.getKey().endsWith("NO_LEAVES");
			for (int k = 0; k < swaps.size(); k++) {
				int i = (int) (swaps.getLong(k) >>> 32) & 4095, x = i & 15, z = i >> 4 & 15, cell = z << 4 | x, shift = cell % per * bits;
				int h = (int) (data[cell / per] >>> shift & mask), was = h;
				while (h > 0 && !BlockTable.counts(secs[h - 1 >> 4] == null ? BlockTable.AIR : secs[h - 1 >> 4].getBlockId(x, h - 1 & 15, z), surface, leaves)) h--;
				if (h != was) data[cell / per] = data[cell / per] & ~(mask << shift) | (long) h << shift;
			}
		}
	}
}
