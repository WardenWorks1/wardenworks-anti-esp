package dev.wardenworks.antiesp.core;

import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import java.util.Arrays;

/**
 * Block changes in one section (a multi block change), written down as they go out. PacketEvents' own one keeps an object
 * per block, and here there can be tens of thousands of them.
 */
final class Blocks extends PacketWrapper<Blocks> {
	/** Under AntiEsp.LOCK. */
	private static final byte[] ROOM = new byte[4096 * 6];

	private final long section;
	private final int count;
	private final byte[] data;

	/** `where`: places in the section as Keys.rel gives them. `ids`: what's there. The first n of both. */
	Blocks(int sx, int sy, int sz, short[] where, int[] ids, int n) {
		super(PacketType.Play.Server.MULTI_BLOCK_CHANGE);
		section = Keys.section(sx, sy, sz);
		count = n;
		byte[] room = ROOM;
		int at = 0;
		for (int i = 0; i < n; i++) {
			long v = (long) ids[i] << 12 | where[i] & 4095;
			while ((v & -128L) != 0) {
				room[at++] = (byte) (v & 127 | 128);
				v >>>= 7;
			}
			room[at++] = (byte) v;
		}
		data = Arrays.copyOf(room, at);
	}

	@Override
	public void write() {
		writeLong(section);
		writeVarInt(count);
		writeBytes(data);
	}
}
