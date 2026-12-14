package dev.wardenworks.antiesp;

import dev.wardenworks.antiesp.core.AntiEsp;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraftforge.server.permission.PermissionAPI;
import net.minecraftforge.server.permission.nodes.PermissionNode;
import net.minecraftforge.server.permission.nodes.PermissionTypes;

/**
 * Permissions through Forge's PermissionAPI (LuckPerms and other permission mods hook into it).
 * Without a permission mod: admin = op level 3, bypass = nobody.
 */
public final class Perms {
	public static final String ADMIN = "wardenworks.antiesp.admin";
	public static final String BYPASS = "wardenworks.antiesp.bypass";

	private static final PermissionNode<Boolean> ADMIN_NODE = node(ADMIN, true);
	private static final PermissionNode<Boolean> BYPASS_NODE = node(BYPASS, false);
	/** The config's bypassPermission, when it isn't the default name. Forge only takes new nodes at server start. */
	private static PermissionNode<Boolean> customBypass;
	private static boolean warned;

	private Perms() {
	}

	private static PermissionNode<Boolean> node(String name, boolean opFallback) {
		int dot = name.indexOf('.');
		return new PermissionNode<>(name.substring(0, dot), name.substring(dot + 1), PermissionTypes.BOOLEAN,
				(player, uuid, ctx) -> opFallback && player != null && player.permissions().hasPermission(Permissions.COMMANDS_ADMIN));
	}

	/** Called while Forge gathers permission nodes (server start). */
	public static List<PermissionNode<?>> nodes() {
		List<PermissionNode<?>> out = new ArrayList<>(List.of(ADMIN_NODE, BYPASS_NODE));
		String custom = AntiEsp.config.bypassPermission;
		customBypass = null;
		if (custom != null && !custom.equals(BYPASS) && custom.indexOf('.') > 0) {
			customBypass = node(custom, false);
			out.add(customBypass);
		}
		return out;
	}

	public static boolean admin(CommandSourceStack src) {
		ServerPlayer p = src.getPlayer();
		if (p == null) return src.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
		return check(p, ADMIN_NODE, p.permissions().hasPermission(Permissions.COMMANDS_ADMIN));
	}

	public static boolean bypass(ServerPlayer p) {
		String name = AntiEsp.config.bypassPermission;
		PermissionNode<Boolean> n = BYPASS_NODE;
		if (customBypass != null && customBypass.getNodeName().equals(name)) {
			n = customBypass;
		} else if (name != null && !name.equals(BYPASS) && !warned) {
			warned = true;
			AntiEsp.LOG.warn("[Anti-ESP] bypassPermission changed to {}. Forge only picks up new permission names on a restart, "
					+ "using {} until then.", name, BYPASS);
		}
		return check(p, n, false);
	}

	private static boolean check(ServerPlayer p, PermissionNode<Boolean> n, boolean fallback) {
		if (!PermissionAPI.getRegisteredNodes().contains(n)) return fallback;
		return PermissionAPI.getPermission(p, n);
	}
}
