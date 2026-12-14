package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.net.PacketFilter;
//#if MC >= 1.21.6
import io.netty.channel.ChannelFutureListener;
//#else
import net.minecraft.network.PacketSendListener;
//#endif
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Every packet to a player goes through here. */
@Mixin(ServerCommonPacketListenerImpl.class)
abstract class ServerCommonPacketListenerImplMixin {
	//#if MC >= 1.21.6
	@Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V",
			at = @At("HEAD"), cancellable = true)
	private void wardenworks$filter(Packet<?> packet, @Nullable ChannelFutureListener listener, CallbackInfo ci) {
	//#else
	@Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
			at = @At("HEAD"), cancellable = true)
	private void wardenworks$filter(Packet<?> packet, @Nullable PacketSendListener listener, CallbackInfo ci) {
	//#endif
		if ((Object) this instanceof ServerGamePacketListenerImpl game && PacketFilter.handle(game, packet, listener)) {
			ci.cancel();
		}
	}
}
