//#if MC >= 1.21.6
package dev.wardenworks.antiesp.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.wardenworks.antiesp.core.AntiEsp;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keeps a hidden player's locator bar dot as "direction only", even when they're close, and only roughly. */
@Mixin(WaypointTransmitter.EntityAzimuthConnection.class)
abstract class AzimuthConnectionMixin {
	@Shadow
	@Final
	private LivingEntity source;

	@Shadow
	@Final
	private ServerPlayer receiver;

	@WrapOperation(method = {"<init>", "update"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/LivingEntity;position()Lnet/minecraft/world/phys/Vec3;"))
	private Vec3 wardenworks$roughly(LivingEntity source, Operation<Vec3> original) {
		return AntiEsp.waypointSpot(source, receiver, original.call(source));
	}

	@Inject(method = "isBroken", at = @At("HEAD"), cancellable = true)
	private void wardenworks$stayDirectionOnly(CallbackInfoReturnable<Boolean> cir) {
		if (AntiEsp.hideWaypoint(source, receiver)) {
			cir.setReturnValue(WaypointTransmitter.doesSourceIgnoreReceiver(source, receiver));
		}
	}
}
//#endif
