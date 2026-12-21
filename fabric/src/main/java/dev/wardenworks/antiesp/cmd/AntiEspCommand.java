package dev.wardenworks.antiesp.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import dev.wardenworks.antiesp.core.AntiEsp;
import java.util.Map;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;

/** /antiesp reload | status | on | off | debug <player>. Needs op level 3 or wardenworks.antiesp.admin. */
public final class AntiEspCommand {
	private AntiEspCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> d) {
		d.register(Commands.literal("antiesp")
				.requires(Permissions.require("wardenworks.antiesp.admin", 3))
				.executes(AntiEspCommand::status)
				.then(Commands.literal("status").executes(AntiEspCommand::status))
				.then(Commands.literal("reload").executes(AntiEspCommand::reload))
				.then(Commands.literal("on").executes(c -> turn(c, true)))
				.then(Commands.literal("off").executes(c -> turn(c, false)))
				.then(Commands.literal("debug")
						.then(Commands.argument("player", EntityArgument.player()).executes(AntiEspCommand::debug))));
	}

	private static MutableComponent header(String title) {
		return Component.literal("🛡 WardenWorks Anti-ESP ").withStyle(ChatFormatting.AQUA)
				.append(Component.literal(title).withStyle(ChatFormatting.GRAY));
	}

	private static void send(CommandSourceStack src, String title, Map<String, String> lines) {
		MutableComponent msg = header(title);
		for (Map.Entry<String, String> e : lines.entrySet()) {
			msg.append(Component.literal("\n" + e.getKey() + ": ").withStyle(ChatFormatting.DARK_AQUA))
					.append(Component.literal(e.getValue()).withStyle(ChatFormatting.WHITE));
		}
		src.sendSuccess(() -> msg, false);
	}

	private static int status(CommandContext<CommandSourceStack> ctx) {
		send(ctx.getSource(), "status", AntiEsp.stats());
		return 1;
	}

	private static int reload(CommandContext<CommandSourceStack> ctx) {
		if (!AntiEsp.reload()) {
			ctx.getSource().sendFailure(Component.literal("Couldn't read the config, so nothing changed. The server log says what's wrong with it."));
			return 0;
		}
		ctx.getSource().sendSuccess(() -> header("config reloaded."), true);
		return 1;
	}

	private static int turn(CommandContext<CommandSourceStack> ctx, boolean on) {
		if (!AntiEsp.config.enabled) {
			ctx.getSource().sendFailure(Component.literal("Anti-ESP is off in the config (\"enabled\": false). Set it to true and run /antiesp reload."));
			return 0;
		}
		if (AntiEsp.paused != on) {
			ctx.getSource().sendSuccess(() -> header(on ? "is already on." : "is already off."), false);
			return 0;
		}
		AntiEsp.paused = !on;
		ctx.getSource().sendSuccess(() -> header(on ? "is on. Players only get sent what they can see again."
				: "is off. Everyone sees everything until /antiesp on or a restart."), true);
		return 1;
	}

	private static int debug(CommandContext<CommandSourceStack> ctx) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		ServerPlayer p = EntityArgument.getPlayer(ctx, "player");
		send(ctx.getSource(), "what " + p.getName().getString() + " can't see", AntiEsp.debug(p));
		return 1;
	}
}
