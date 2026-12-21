package dev.wardenworks.antiesp.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * Who plays together. Players who've spent teammateMinutes near each other (within TOGETHER blocks, added up) without
 * hurting each other count as teammates, the same as players on one scoreboard team. Teammates see each other through
 * walls up to teammateDistance blocks: boxing yourself in doesn't make your friend's name tag vanish.
 *
 * Hurting each other (a hit, an arrow) ends it, and time together doesn't count again for COOLDOWN. Someone who
 * follows you around for minutes without attacking gets the same, but only that close, and you saw them all along.
 * Kept until the server stops (by UUID: leaving and coming back keeps it).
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

	static void tick(List<ServerPlayer> players, long now) {
		if (now % EVERY != 0 || AntiEsp.config.teammateDistance <= 0 || AntiEsp.config.teammateMinutes <= 0) return;
		int need = (int) Math.ceil(AntiEsp.config.teammateMinutes * 60 * 20);
		int n = players.size();
		for (int i = 0; i < n; i++) {
			ServerPlayer a = players.get(i);
			for (int j = i + 1; j < n; j++) {
				ServerPlayer b = players.get(j);
				boolean hurt = hurt(a, b) || hurt(b, a);
				boolean near = a.level() == b.level() && a.distanceToSqr(b) <= TOGETHER * TOGETHER;
				if (!hurt && !near) continue;
				Key k = Key.of(a.getUUID(), b.getUUID());
				Bond bond = BONDS.computeIfAbsent(k, x -> new Bond());
				bond.last = now;
				if (hurt) {
					bond.ticks = 0;
					bond.mates = false;
					bond.blockedUntil = now + COOLDOWN;
				} else if (!bond.mates && now >= bond.blockedUntil && (bond.ticks += EVERY) >= need) {
					bond.mates = true;
				}
			}
		}
		if (now % (EVERY * 300) == 0) BONDS.values().removeIf(b -> !b.mates && now - b.last > FORGET);
	}

	/** Did `a` hurt `b`, or `b` hurt `a`, since the last count? (Arrows count as the shooter's.) */
	private static boolean hurt(ServerPlayer a, ServerPlayer b) {
		return (a.getLastHurtByMob() == b && a.tickCount - a.getLastHurtByMobTimestamp() <= EVERY + 1)
				|| (a.getLastHurtMob() == b && a.tickCount - a.getLastHurtMobTimestamp() <= EVERY + 1);
	}

	/** They hurt each other (from a damage event, where there is one): not teammates, and not for a while. */
	public static void hurtEachOther(ServerPlayer a, ServerPlayer b) {
		if (a == b || AntiEsp.config.teammateDistance <= 0 || AntiEsp.config.teammateMinutes <= 0) return;
		Bond bond = BONDS.computeIfAbsent(Key.of(a.getUUID(), b.getUUID()), x -> new Bond());
		bond.ticks = 0;
		bond.mates = false;
		bond.blockedUntil = AntiEsp.tickNumber() + COOLDOWN;
		bond.last = AntiEsp.tickNumber();
	}

	/** A teammate (played together) close enough to see through walls. */
	static boolean close(ServerPlayer viewer, Entity target) {
		if (!(target instanceof ServerPlayer t) || t == viewer || BONDS.isEmpty()) return false;
		double d = AntiEsp.config.teammateDistance;
		if (d <= 0 || AntiEsp.config.teammateMinutes <= 0 || viewer.level() != t.level() || viewer.distanceToSqr(t) > d * d) return false;
		Bond b = BONDS.get(Key.of(viewer.getUUID(), t.getUUID()));
		return b != null && b.mates;
	}

	/** Are these two teammates from playing together (for tests and /antiesp)? */
	public static boolean mates(ServerPlayer a, ServerPlayer b) {
		Bond bond = BONDS.get(Key.of(a.getUUID(), b.getUUID()));
		return bond != null && bond.mates;
	}

	static int count() {
		int n = 0;
		for (Bond b : BONDS.values()) if (b.mates) n++;
		return n;
	}

	static void clear() {
		BONDS.clear();
	}
}
