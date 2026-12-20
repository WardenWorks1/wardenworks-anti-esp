package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.Caves;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Digging: a block a player aims at is real for them (no mining stone that isn't there), what's behind it is sent just
 * before it breaks, and the moment they break it, what it opened up (in their sight) is sent, not at the end of the tick.
 */
@Mixin(ServerPlayerGameMode.class)
abstract class ServerPlayerGameModeMixin {
	@Shadow
	@Final
	protected ServerPlayer player;

	@Inject(method = "handleBlockBreakAction", at = @At("HEAD"))
	private void wardenworks$dig(BlockPos pos, ServerboundPlayerActionPacket.Action action, Direction dir, int maxY, int sequence, CallbackInfo ci) {
		if (action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
			Caves.aimedAt(player, pos);
			Caves.digStarted(player, pos);
		} else {
			Caves.digStopped(player, pos);
		}
	}

	/** Clicking on a block (placing against it, using it): if they had fill there, they get the real block first. */
	@Inject(method = "useItemOn", at = @At("HEAD"))
	private void wardenworks$use(ServerPlayer p, net.minecraft.world.level.Level level, net.minecraft.world.item.ItemStack stack,
			net.minecraft.world.InteractionHand hand, net.minecraft.world.phys.BlockHitResult hit,
			CallbackInfoReturnable<net.minecraft.world.InteractionResult> cir) {
		Caves.aimedAt(player, hit.getBlockPos());
	}

	@Inject(method = "destroyBlock", at = @At("RETURN"))
	private void wardenworks$broke(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValueZ()) Caves.afterBreak(player, pos);
	}
}
