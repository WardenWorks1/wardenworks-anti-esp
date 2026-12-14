//#if MC >= 1.21.6
package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.AntiEsp;
import java.util.Optional;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Locator bar: players you can't see only get a direction, never an exact block or chunk. */
@Mixin(LivingEntity.class)
abstract class LivingEntityWaypointMixin {
	@Inject(method = "makeWaypointConnectionWith", at = @At("RETURN"), cancellable = true)
	private void wardenworks$directionOnly(ServerPlayer receiver, CallbackInfoReturnable<Optional<WaypointTransmitter.Connection>> cir) {
		Optional<WaypointTransmitter.Connection> made = cir.getReturnValue();
		if (made.isEmpty() || made.get() instanceof WaypointTransmitter.EntityAzimuthConnection) return;
		LivingEntity self = (LivingEntity) (Object) this;
		if (AntiEsp.hideWaypoint(self, receiver)) {
			cir.setReturnValue(Optional.of(new WaypointTransmitter.EntityAzimuthConnection(
					self, self.waypointIcon().cloneAndAssignStyle(self), receiver)));
		}
	}
}
//#endif
