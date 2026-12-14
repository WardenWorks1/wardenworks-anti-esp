//#if MC >= 1.21.6
package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.AntiEsp;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** When a player goes out of sight, their exact locator bar dot is swapped for a direction-only one. */
@Mixin(WaypointTransmitter.EntityBlockConnection.class)
abstract class BlockConnectionMixin {
	@Shadow
	@Final
	private LivingEntity source;

	@Shadow
	@Final
	private ServerPlayer receiver;

	@Inject(method = "isBroken", at = @At("HEAD"), cancellable = true)
	private void wardenworks$breakWhenHidden(CallbackInfoReturnable<Boolean> cir) {
		if (AntiEsp.hideWaypoint(source, receiver)) cir.setReturnValue(true);
	}
}
//#endif
