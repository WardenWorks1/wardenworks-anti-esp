package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.ViewerHolder;
import dev.wardenworks.antiesp.core.ViewerState;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ServerPlayer.class)
abstract class ServerPlayerMixin implements ViewerHolder {
	@Unique
	private final ViewerState wardenworks$state = new ViewerState();

	@Override
	public ViewerState wardenworks$view() {
		return wardenworks$state;
	}
}
