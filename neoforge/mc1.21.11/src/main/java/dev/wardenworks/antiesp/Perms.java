package dev.wardenworks.antiesp;

import dev.wardenworks.antiesp.core.AntiEsp;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

/**
 * Permissions through NeoForge's PermissionAPI, so LuckPerms and other permission mods can hand them out.
 * Without one, admin falls back to op level 3 and bypass is off for everyone.
 */
public final class Perms {
	public static final PermissionNode<Boolean> ADMIN = new PermissionNode<>("wardenworks", "antiesp.admin", PermissionTypes.BOOLEAN,
			(player, uuid, ctx) -> player != null && player.permissions().hasPermission(Permissions.COMMANDS_ADMIN));
	public static final PermissionNode<Boolean> BYPASS = new PermissionNode<>("wardenworks", "antiesp.bypass", PermissionTypes.BOOLEAN,
			(player, uuid, ctx) -> false);

	private static String warnedAbout;

	private Perms() {
	}

	/** /antiesp: the console and command blocks go by op level, players by the permission (op level 3 by default). */
	public static boolean admin(CommandSourceStack src) {
		ServerPlayer p = src.getPlayer();
		if (p == null) return src.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
		try {
			return PermissionAPI.getPermission(p, ADMIN);
		} catch (Throwable t) {
			return p.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
		}
	}

	/**
	 * The bypass permission from the config. NeoForge only answers for nodes a mod registered, so a different name
	 * in "bypassPermission" works only if some mod registered that node. Otherwise ours is used.
	 */
	public static boolean bypass(ServerPlayer p) {
		return Boolean.TRUE.equals(PermissionAPI.getPermission(p, bypassNode()));
	}

	@SuppressWarnings("unchecked")
	private static PermissionNode<Boolean> bypassNode() {
		String name = AntiEsp.config.bypassPermission;
		if (name.equals(BYPASS.getNodeName())) return BYPASS;
		for (PermissionNode<?> n : PermissionAPI.getRegisteredNodes()) {
			if (n.getNodeName().equals(name) && n.getType() == PermissionTypes.BOOLEAN) return (PermissionNode<Boolean>) n;
		}
		if (!name.equals(warnedAbout)) {
			warnedAbout = name;
			AntiEsp.LOG.warn("[Anti-ESP] No mod registered the permission \"{}\" (bypassPermission), using {} instead.", name, BYPASS.getNodeName());
		}
		return BYPASS;
	}
}
