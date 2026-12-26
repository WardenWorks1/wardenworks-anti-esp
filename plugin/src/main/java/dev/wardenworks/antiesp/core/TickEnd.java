package dev.wardenworks.antiesp.core;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

/** The end of each server tick. Paper only: Spigot has no event for it, so this isn't loaded there. */
public final class TickEnd implements Listener {
	@EventHandler
	public void onTickEnd(ServerTickEndEvent e) {
		AntiEsp.tickEnd();
	}
}
