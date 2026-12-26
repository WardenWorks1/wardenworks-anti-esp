package dev.wardenworks.antiesp.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;
import org.jetbrains.annotations.Nullable;

/**
 * Works out what players can see on threads of its own, so the server doesn't wait for it. The tick asks (one look per
 * player at a time) and picks up the answer when it's there, mostly still in the same tick.
 */
final class Looks {
	/** A quarter of the processor at most, and never more than three. */
	static final int THREADS = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 4));
	/** Time per tick (ns) one player's looks may take on average, and all players' looks together per thread. */
	private static final long PER_PLAYER = 1_000_000, PER_THREAD = 8_000_000;

	private static final LinkedBlockingDeque<Look> QUEUE = new LinkedBlockingDeque<>();
	private static final List<Thread> RUNNING = new ArrayList<>();
	/** The one for looks that can't wait (see now). Under AntiEsp.LOCK. */
	private static @Nullable Beams own;

	/** Stats, under AntiEsp.LOCK: looks taken in, their time, the slowest, and the ones the tick did itself. */
	static long looks, nanos, worst, ownLooks, ownNanos;

	private Looks() {
	}

	/** Time (ns) per tick each player's looks may take with this many players. */
	static long allowance(int players) {
		return Math.min(PER_PLAYER, THREADS * PER_THREAD / Math.max(1, players));
	}

	static void ask(Look l, boolean first) {
		if (RUNNING.isEmpty()) {
			for (int i = 1; i <= THREADS; i++) {
				Thread t = new Thread(Looks::work, "WardenWorks Anti-ESP look " + i);
				t.setDaemon(true);
				t.setPriority(Thread.NORM_PRIORITY - 1);
				RUNNING.add(t);
				t.start();
			}
		}
		if (first) QUEUE.addFirst(l);
		else QUEUE.addLast(l);
	}

	private static void work() {
		Beams b = null;
		while (AntiEsp.started) {
			try {
				Look l = QUEUE.take();
				if (b == null) b = new Beams();
				l.run(b);
			} catch (InterruptedException e) {
				return; // turned off
			} catch (Throwable t) {
				b = null; // it was in the middle of something
				AntiEsp.problem(t);
			}
		}
	}

	/** Right here, for a short look that has to go out with this tick. */
	static void now(Look l) {
		try {
			if (own == null) own = new Beams();
			l.run(own);
			ownLooks++;
			ownNanos += l.nanos;
		} catch (Throwable t) {
			own = null;
			AntiEsp.problem(t);
		}
	}

	/** An answer was picked up. */
	static void took(Look l) {
		looks++;
		nanos += l.nanos;
		if (l.nanos > worst) worst = l.nanos;
	}

	static void stop() {
		for (Thread t : RUNNING) t.interrupt();
		RUNNING.clear();
		QUEUE.clear();
		own = null;
	}
}
