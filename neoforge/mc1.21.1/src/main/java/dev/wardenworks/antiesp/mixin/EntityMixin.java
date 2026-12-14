package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.AntiEsp;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla asks this before sending an entity to a player. We add: "and the player can see it". */
@Mixin(Entity.class)
abstract class EntityMixin {
	@Inject(method = "broadcastToPlayer", at = @At("RETURN"), cancellable = true)
	private void wardenworks$onlyIfVisible(ServerPlayer viewer, CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValueZ() && !AntiEsp.allowBroadcast((Entity) (Object) this, viewer)) {
			cir.setReturnValue(false);
		}
	}
}
