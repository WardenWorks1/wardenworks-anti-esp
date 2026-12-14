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

/** Keeps a hidden player's locator bar dot as "direction only", even when they're close. */
@Mixin(WaypointTransmitter.EntityAzimuthConnection.class)
abstract class AzimuthConnectionMixin {
	@Shadow
	@Final
	private LivingEntity source;

	@Shadow
	@Final
	private ServerPlayer receiver;

	@Inject(method = "isBroken", at = @At("HEAD"), cancellable = true)
	private void wardenworks$stayDirectionOnly(CallbackInfoReturnable<Boolean> cir) {
		if (AntiEsp.hideWaypoint(source, receiver)) {
			cir.setReturnValue(WaypointTransmitter.doesSourceIgnoreReceiver(source, receiver));
		}
	}
}
//#endif
