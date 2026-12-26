package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.ListPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.MapPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.Palette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.PaletteType;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.SingletonPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.storage.BitStorage;
import dev.wardenworks.antiesp.world.BlockTable;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Arrays;
import java.util.function.IntPredicate;
import org.jetbrains.annotations.Nullable;

/**
 * Chunk sections as they come in a packet: a palette (the kinds of blocks in it) and per block its place in the palette.
 * Read and rebuilt here in one go each. All of it is done by the network threads.
 */
final class Sections {
	private Sections() {
	}

	/** See-through blocks of a section. Never null (Bits.FULL and Bits.EMPTY for the plain cases). */
	static long[] seeThrough(@Nullable BaseChunk sec) {
		return sec == null || sec.isEmpty() ? Bits.FULL : bits(((Chunk_v1_18) sec).getChunkData(), BlockTable::seeThrough);
	}

	/** Adds the blocks of a section that players have to see before they get them (chests and the like): s << 44 | place << 32 | id. */
	static void toHide(@Nullable BaseChunk sec, int s, LongArrayList into) {
		if (sec == null || sec.isEmpty()) return;
		DataPalette d = ((Chunk_v1_18) sec).getChunkData();
		long[] b = bits(d, BlockTable::hideable);
		if (b == Bits.EMPTY) return;
		for (int w = 0; w < Bits.WORDS; w++) {
			for (long word = b[w]; word != 0; word &= word - 1) {
				int i = w << 6 | Long.numberOfTrailingZeros(word);
				into.add((long) s << 44 | (long) i << 32 | d.get(i & 15, i >> 8, i >> 4 & 15));
			}
		}
	}

	/** The blocks of a section that pass the test. */
	private static long[] bits(DataPalette d, IntPredicate test) {
		Palette pal = d.palette;
		if (d.storage == null) return test.test(pal.idToState(0)) ? Bits.FULL : Bits.EMPTY;
		int size = d.storage.getBitsPerEntry(), per = 64 / size;
		boolean[] ok = null; // null: a section with too many kinds of blocks for a palette
		if (!(pal instanceof GlobalPalette)) {
			ok = new boolean[1 << size];
			int n = 0;
			for (int k = 0; k < pal.size(); k++) if (ok[k] = test.test(pal.idToState(k))) n++;
			if (n == 0) return Bits.EMPTY;
			if (n == pal.size()) return Bits.FULL;
		}
		long[] out = new long[Bits.WORDS];
		long mask = (1L << size) - 1;
		int i = 0;
		for (long word : d.storage.getData()) {
			for (int k = 0; k < per && i < 4096; k++, i++, word >>>= size) {
				int at = (int) (word & mask);
				if (ok != null ? ok[at] : test.test(at)) out[i >> 6] |= 1L << i;
			}
		}
		return Bits.isEmpty(out) ? Bits.EMPTY : Bits.isFull(out) ? Bits.FULL : out;
	}

	/** Reused per network thread. `place`: per block state, its place in the new palette + 1. */
	private static final class Room {
		final int[] at = new int[4096];
		int[] place = new int[0], kinds = new int[4097], counts = new int[4097];
	}

	private static final ThreadLocal<Room> ROOM = ThreadLocal.withInitial(Room::new);

	/**
	 * The section with the `covered` blocks turned into `fill`, and the ones in `swaps` (place << 32 | id) into what those
	 * say. The one it's made from stays as it is. Its palette only has what's still in it: what was taken out isn't listed.
	 */
	static BaseChunk change(BaseChunk section, long @Nullable [] covered, int fill, @Nullable LongArrayList swaps) {
		Chunk_v1_18 sec = (Chunk_v1_18) section;
		if (covered != null && Bits.isFull(covered)) {
			return new Chunk_v1_18(4096, 0, new DataPalette(new SingletonPalette(fill), null, PaletteType.CHUNK), sec.getBiomeData());
		}
		try {
			return change(ROOM.get(), sec, covered, fill, swaps);
		} catch (RuntimeException e) {
			ROOM.remove(); // left halfway
			throw e;
		}
	}

	private static BaseChunk change(Room r, Chunk_v1_18 sec, long @Nullable [] covered, int fill, @Nullable LongArrayList swaps) {
		if (r.place.length < BlockTable.size()) r.place = new int[BlockTable.size()];
		int[] at = r.at, place = r.place, kinds = r.kinds, counts = r.counts;
		read(sec.getChunkData(), at);
		if (covered != null) {
			for (int w = 0; w < Bits.WORDS; w++) {
				for (long word = covered[w]; word != 0; word &= word - 1) at[w << 6 | Long.numberOfTrailingZeros(word)] = fill;
			}
		}
		if (swaps != null) for (int k = 0; k < swaps.size(); k++) at[(int) (swaps.getLong(k) >>> 32) & 4095] = (int) swaps.getLong(k);

		int n = 0;
		for (int i = 0; i < 4096; i++) {
			int id = at[i], k = place[id];
			if (k == 0) {
				kinds[n] = id;
				counts[n] = 0;
				place[id] = k = ++n;
			}
			counts[k - 1]++;
		}
		int blocks = 0;
		for (int k = 0; k < n; k++) if (!BlockTable.air(kinds[k])) blocks += counts[k];

		DataPalette data;
		if (n == 1) {
			data = new DataPalette(new SingletonPalette(kinds[0]), null, PaletteType.CHUNK);
		} else {
			int size = n <= 16 ? 4 : 32 - Integer.numberOfLeadingZeros(n - 1);
			Palette pal;
			if (n <= 16) {
				pal = new ListPalette(4, Arrays.copyOf(kinds, n));
			} else if (n <= 256) {
				pal = new MapPalette(size);
				for (int k = 0; k < n; k++) pal.stateToId(kinds[k]);
			} else {
				pal = GlobalPalette.INSTANCE;
				size = 32 - Integer.numberOfLeadingZeros(BlockTable.size() - 1); // what the client reads it with
			}
			int per = 64 / size;
			long[] words = new long[(4096 + per - 1) / per];
			for (int w = 0, i = 0; w < words.length; w++) {
				long word = 0;
				for (int k = 0; k < per && i < 4096; k++, i++) word |= (long) (n <= 256 ? place[at[i]] - 1 : at[i]) << k * size;
				words[w] = word;
			}
			data = new DataPalette(pal, new BitStorage(size, 4096, words), PaletteType.CHUNK);
		}
		for (int k = 0; k < n; k++) place[kinds[k]] = 0;
		return new Chunk_v1_18(blocks, sec.getFluidCount(), data, sec.getBiomeData());
	}

	/** Every block of a section, by its id. */
	private static void read(DataPalette d, int[] into) {
		Palette pal = d.palette;
		if (d.storage == null) {
			Arrays.fill(into, pal.idToState(0));
			return;
		}
		int size = d.storage.getBitsPerEntry(), per = 64 / size, i = 0;
		int[] ids = null;
		if (!(pal instanceof GlobalPalette)) {
			ids = new int[1 << size];
			for (int k = 0; k < pal.size(); k++) ids[k] = pal.idToState(k);
		}
		long mask = (1L << size) - 1;
		for (long word : d.storage.getData()) {
			for (int k = 0; k < per && i < 4096; k++, i++, word >>>= size) {
				int at = (int) (word & mask);
				into[i] = ids != null ? ids[at] : at;
			}
		}
	}
}
