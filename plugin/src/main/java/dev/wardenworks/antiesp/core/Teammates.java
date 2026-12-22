package dev.wardenworks.antiesp.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Who plays together. Players who've spent teammateMinutes near each other (within TOGETHER blocks and in plain sight of
 * each other, added up) without hurting each other count as teammates. Teammates see each other through
 * walls up to teammateDistance blocks: boxing yourself in doesn't make your friend's name tag vanish.
 *
 * Hurting each other (a hit, an arrow) ends it, and time together doesn't count again for COOLDOWN. Lurking behind a
 * wall doesn't count, and it wears off KEEP after they last saw each other: standing next to someone at spawn once
 * isn't worth much. By UUID: leaving and coming back keeps it. Called with AntiEsp.LOCK held.
 */
public final class Teammates {
	/** Close enough to count as playing together, in blocks. */
	static final double TOGETHER = 16;
	/** After they hurt each other, ticks before time together counts again. */
	static final int COOLDOWN = 10 * 60 * 20;
	/** Time together is added up this often (ticks). */
	static final int EVERY = 20;
	/** Pairs that aren't teammates are forgotten after this long without being near each other (ticks). */
	private static final int FORGET = 30 * 60 * 20;

	/** Teammates stay that this long after they last saw each other (ticks). */
	static final int KEEP = 15 * 60 * 20;

	private static final class Bond {
		int ticks;
		boolean mates;
		long blockedUntil, last;
	}

	private record Key(UUID a, UUID b) {
		static Key of(UUID x, UUID y) {
			return x.compareTo(y) < 0 ? new Key(x, y) : new Key(y, x);
		}
	}

	private static final Map<Key, Bond> BONDS = new HashMap<>();

	private Teammates() {
	}

	/** Every tick, with everyone online (their eyes and worlds as last published). */
	static void tick(List<Viewer> viewers, long now) {
		if (now % EVERY != 0 || AntiEsp.config.teammateDistance <= 0 || AntiEsp.config.teammateMinutes <= 0) return;
		int need = (int) Math.ceil(AntiEsp.config.teammateMinutes * 60 * 20);
		int n = viewers.size();
		for (int i = 0; i < n; i++) {
			Viewer a = viewers.get(i);
			if (a.eyeWorld == null || !counts(a)) continue;
			CaveMap occ = AntiEsp.MAPS.get(a.eyeWorld);
			if (occ == null) continue;
			for (int j = i + 1; j < n; j++) {
				Viewer b = viewers.get(j);
				if (!a.eyeWorld.equals(b.eyeWorld) || dist2(a, b) > TOGETHER * TOGETHER || !counts(b) || !inSight(occ, a, b)) continue;
				Bond bond = BONDS.computeIfAbsent(Key.of(a.uuid, b.uuid), x -> new Bond());
				if (now - bond.last > (bond.mates ? KEEP : FORGET)) {
					bond.mates = false;
					bond.ticks = 0;
				}
				bond.last = now;
				if (!bond.mates && now >= bond.blockedUntil && (bond.ticks += EVERY) >= need) bond.mates = true;
			}
		}
		if (now % (EVERY * 300) == 0) BONDS.values().removeIf(b -> now - b.last > FORGET);
	}

	/** Spectators and invisible players don't: the other one can't see them. */
	private static boolean counts(Viewer v) {
		org.bukkit.entity.Player p = v.player;
		return p != null && !v.exemptNow && !p.isInvisible();
	}

	/** Nothing in the way between their eyes. */
	private static boolean inSight(CaveMap occ, Viewer a, Viewer b) {
		double dx = b.eyeX - a.eyeX, dy = b.eyeY - a.eyeY, dz = b.eyeZ - a.eyeZ, d = Math.sqrt(dx * dx + dy * dy + dz * dz);
		return d < 0.5 || dev.wardenworks.antiesp.los.LineOfSight.free(occ, a.eyeX, a.eyeY, a.eyeZ, dx / d, dy / d, dz / d, d) >= d;
	}

	private static double dist2(Viewer a, Viewer b) {
		double dx = a.eyeX - b.eyeX, dy = a.eyeY - b.eyeY, dz = a.eyeZ - b.eyeZ;
		return dx * dx + dy * dy + dz * dz;
	}

	/** They hurt each other (a hit, or an arrow and the like): not teammates, and not for a while. */
	static void hurtEachOther(UUID a, UUID b, long now) {
		if (a.equals(b) || AntiEsp.config.teammateDistance <= 0 || AntiEsp.config.teammateMinutes <= 0) return;
		Bond bond = BONDS.computeIfAbsent(Key.of(a, b), x -> new Bond());
		bond.ticks = 0;
		bond.mates = false;
		bond.blockedUntil = now + COOLDOWN;
		bond.last = now;
	}

	/** A teammate (played together) close enough to see through walls. */
	static boolean close(Viewer viewer, UUID target) {
		if (BONDS.isEmpty() || viewer.uuid.equals(target)) return false;
		double d = AntiEsp.config.teammateDistance;
		Viewer t = AntiEsp.VIEWERS.get(target);
		if (d <= 0 || AntiEsp.config.teammateMinutes <= 0 || t == null || viewer.eyeWorld == null || !viewer.eyeWorld.equals(t.eyeWorld) || dist2(viewer, t) > d * d) return false;
		Bond b = BONDS.get(Key.of(viewer.uuid, target));
		return b != null && b.mates && AntiEsp.tick - b.last <= KEEP;
	}

	/** Are these two teammates from playing together (for tests)? */
	public static boolean mates(UUID a, UUID b) {
		Bond bond = BONDS.get(Key.of(a, b));
		return bond != null && bond.mates;
	}

	static int count() {
		int n = 0;
		for (Bond b : BONDS.values()) if (b.mates && AntiEsp.tick - b.last <= KEEP) n++;
		return n;
	}

	static void clear() {
		BONDS.clear();
	}
}
