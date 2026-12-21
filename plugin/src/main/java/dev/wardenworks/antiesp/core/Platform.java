package dev.wardenworks.antiesp.core;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** The few places where Paper, Spigot and Folia differ. */
public final class Platform {
	public static final boolean FOLIA = has("io.papermc.paper.threadedregions.RegionizedServer");
	public static final boolean PAPER = has("com.destroystokyo.paper.event.server.ServerTickEndEvent");

	private Platform() {
	}

	private static boolean has(String cls) {
		try {
			Class.forName(cls);
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	private static final boolean UNTRACK_EVENT = has("io.papermc.paper.event.player.PlayerUntrackEntityEvent");

	/** Tells other plugins (custom name tags, say) that this player no longer sees that one. Paper only. */
	static void untracked(Player p, org.bukkit.entity.Entity e) {
		if (UNTRACK_EVENT) Untrack.call(p, e);
	}

	/** Only loaded on Paper. */
	static final class Untrack {
		private Untrack() {
		}

		static void call(Player p, org.bukkit.entity.Entity e) {
			Bukkit.getPluginManager().callEvent(new io.papermc.paper.event.player.PlayerUntrackEntityEvent(p, e));
		}
	}

	/** Can this thread read and change this chunk? Always true off Folia (we're on the main thread there). */
	static boolean owned(World w, int cx, int cz) {
		return !FOLIA || Folia.owned(w, cx, cz);
	}

	/** Runs this on the thread that owns the player (now, if that's this thread on Paper and Spigot). */
	static void runFor(Plugin plugin, Player p, Runnable r) {
		if (FOLIA) {
			Folia.run(plugin, p, r);
		} else if (Bukkit.isPrimaryThread()) {
			r.run();
		} else {
			Bukkit.getScheduler().runTask(plugin, r);
		}
	}

	/** Folia: the player's tick runs on their own region thread, every tick. */
	public static void everyTick(Plugin plugin, Player p) {
		Folia.every(plugin, p, () -> AntiEsp.tickOne(p));
	}

	/** Only loaded on Folia (these classes don't exist on Spigot). */
	static final class Folia {
		private Folia() {
		}

		static boolean owned(World w, int cx, int cz) {
			return Bukkit.isOwnedByCurrentRegion(w, cx, cz);
		}

		static void run(Plugin plugin, Player p, Runnable r) {
			p.getScheduler().run(plugin, t -> r.run(), null);
		}

		static void every(Plugin plugin, Player p, Runnable r) {
			p.getScheduler().runAtFixedRate(plugin, t -> r.run(), null, 1L, 1L);
		}
	}
}
