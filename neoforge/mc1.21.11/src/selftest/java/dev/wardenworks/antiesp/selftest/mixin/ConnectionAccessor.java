package dev.wardenworks.antiesp.selftest.mixin;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Connection.class)
public interface ConnectionAccessor {
	@Accessor("channel")
	void selftest$setChannel(Channel channel);

	@Accessor("packetListener")
	void selftest$setListener(PacketListener listener);
}
