package dev.wardenworks.antiesp.cmd;

import dev.wardenworks.antiesp.core.AntiEsp;
import java.util.List;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

/** /antiesp [status | reload | on | off | debug <player>]. Needs wardenworks.antiesp.admin (ops have it by default). */
@SuppressWarnings("deprecation") // ChatColor: plain and works on Spigot too
public final class AntiEspCommand implements TabExecutor {
	private static final String HEADER = ChatColor.AQUA + "WardenWorks Anti-ESP " + ChatColor.GRAY;

	@Override
	public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
		String sub = args.length == 0 ? "status" : args[0].toLowerCase(java.util.Locale.ROOT);
		switch (sub) {
			case "status" -> send(sender, "status", AntiEsp.stats());
			case "reload" -> {
				if (AntiEsp.reload()) sender.sendMessage(HEADER + "config reloaded.");
				else sender.sendMessage(ChatColor.RED + "Couldn't read the config, so nothing changed. The console says what's wrong with it.");
			}
			case "on", "off" -> turn(sender, sub.equals("on"));
			case "debug" -> {
				if (args.length < 2) {
					sender.sendMessage(ChatColor.RED + "Usage: /antiesp debug <player>");
					return true;
				}
				Player p = Bukkit.getPlayerExact(args[1]);
				if (p == null) {
					sender.sendMessage(ChatColor.RED + "No player called " + args[1] + " is online.");
					return true;
				}
				send(sender, "what " + p.getName() + " can't see", AntiEsp.debug(p));
			}
			default -> sender.sendMessage(ChatColor.RED + "Usage: /antiesp [status|reload|on|off|debug <player>]");
		}
		return true;
	}

	private static void turn(CommandSender sender, boolean on) {
		if (!AntiEsp.config.enabled) {
			sender.sendMessage(ChatColor.RED + "Anti-ESP is off in the config (\"enabled\": false). Set it to true and run /antiesp reload.");
			return;
		}
		if (AntiEsp.paused != on) {
			sender.sendMessage(HEADER + (on ? "is already on." : "is already off."));
			return;
		}
		AntiEsp.paused = !on;
		sender.sendMessage(HEADER + (on ? "is on. Players only get sent what they can see again."
				: "is off. Everyone sees everything until /antiesp on or a restart."));
	}

	private static void send(CommandSender to, String title, Map<String, String> lines) {
		StringBuilder b = new StringBuilder(HEADER).append(title);
		for (Map.Entry<String, String> e : lines.entrySet()) {
			b.append('\n').append(ChatColor.DARK_AQUA).append(e.getKey()).append(": ").append(ChatColor.WHITE).append(e.getValue());
		}
		to.sendMessage(b.toString());
	}

	@Override
	public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
		if (args.length == 1) {
			return List.of("status", "reload", "on", "off", "debug").stream().filter(s -> s.startsWith(args[0].toLowerCase(java.util.Locale.ROOT))).toList();
		}
		if (args.length == 2 && args[0].equalsIgnoreCase("debug")) return null; // player names
		return List.of();
	}
}
