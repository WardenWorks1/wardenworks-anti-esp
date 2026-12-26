package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** One look at the hidden caves from one spot: what was asked, and what came of it. */
final class Look {
	/**
	 * The margin (config caveSightMargin): within this many blocks of the eye, everything that touches air in sight is sent
	 * too, and so is the hidden air up to that many blocks past it. New cave is already there when it comes into view.
	 */
	static final int MARGIN_RANGE = 24;
	private static final int WAITING = 0, RUNNING = 1, DONE = 2, FAILED = 3;

	final CaveMap map;
	final double x, y, z, range;
	private final boolean fine;
	private final int margin, group;
	/** In sight whatever the lines say: the blocks they're in, and the ones they aimed at. */
	private final long[] own;
	/** What they have already. The server goes on adding to it meanwhile. */
	final ConcurrentHashMap<Long, long[]> shown;
	/** CaveView.taken when this was asked. */
	final int taken;
	private final AtomicInteger state = new AtomicInteger();

	/** The answer: per section, the blocks in sight they don't have yet. */
	long[] keys = new long[0];
	long[][] bits = new long[0][];
	int count;
	/** How many blocks that is. */
	int found;
	/** Chunks it ran into that aren't known. */
	final LongOpenHashSet blind = new LongOpenHashSet();
	/** There's something hidden in sight at all (new or not). */
	boolean cave;
	long nanos;

	Look(CaveMap map, double x, double y, double z, double range, boolean fine, int margin, int group, long[] own, ConcurrentHashMap<Long, long[]> shown, int taken) {
		this.map = map;
		this.x = x;
		this.y = y;
		this.z = z;
		this.range = range;
		this.fine = fine;
		this.margin = margin;
		this.group = group;
		this.own = own;
		this.shown = shown;
		this.taken = taken;
	}

	/** Works it out, on whatever thread this is. */
	void run(Beams b) {
		if (!state.compareAndSet(WAITING, RUNNING)) return; // nobody wants it any more
		boolean ok = false;
		try {
			long t = System.nanoTime();
			b.look(map, x, y, z, range, Math.max(group, margin) + 1, fine, shown, blind);
			for (long p : own) b.mark(Keys.x(p), Keys.y(p), Keys.z(p));
			cave = b.any();
			if (cave) {
				if (margin > 0) b.margin(margin, MARGIN_RANGE);
				if (group > 1) b.patches(group);
				keys = new long[b.count];
				bits = new long[b.count][];
				for (int n = Beams.FIRST; n < b.count; n++) {
					long[] f = b.fresh(n);
					if (f == null) continue;
					keys[count] = b.keys[n];
					bits[count++] = f;
					found += Bits.count(f);
				}
			}
			nanos = System.nanoTime() - t;
			ok = true;
		} finally {
			state.set(ok ? DONE : FAILED);
		}
	}

	boolean over() {
		return state.get() >= DONE;
	}

	boolean failed() {
		return state.get() == FAILED;
	}

	/** Not needed any more: skipped if it hasn't started. */
	void drop() {
		state.compareAndSet(WAITING, FAILED);
	}
}
