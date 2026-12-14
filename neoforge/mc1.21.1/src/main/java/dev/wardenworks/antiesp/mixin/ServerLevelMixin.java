package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.net.PacketFilter;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Remembers who made a sound while it's being sent, so sounds of hidden players can be blurred.
 * On 1.21.1 only a player is passed here; for other sounds PacketFilter looks for a hidden entity at the spot.
 */
@Mixin(ServerLevel.class)
abstract class ServerLevelMixin {
	@Inject(method = "playSeededSound(Lnet/minecraft/world/entity/player/Player;DDDLnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V", at = @At("HEAD"))
	private void wardenworks$soundStart(net.minecraft.world.entity.player.@Nullable Player source, double x, double y, double z, Holder<SoundEvent> sound,
			SoundSource category, float volume, float pitch, long seed, CallbackInfo ci) {
		PacketFilter.soundSource = source;
	}

	@Inject(method = "playSeededSound(Lnet/minecraft/world/entity/player/Player;DDDLnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V", at = @At("RETURN"))
	private void wardenworks$soundEnd(net.minecraft.world.entity.player.@Nullable Player source, double x, double y, double z, Holder<SoundEvent> sound,
			SoundSource category, float volume, float pitch, long seed, CallbackInfo ci) {
		PacketFilter.soundSource = null;
	}
}
