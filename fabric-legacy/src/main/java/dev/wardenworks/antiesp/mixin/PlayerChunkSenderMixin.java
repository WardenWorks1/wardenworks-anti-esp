package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.AntiEsp;
import dev.wardenworks.antiesp.core.ChunkMask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Right before a chunk is packed up for a player, decide which chests etc. that player gets to see. */
@Mixin(PlayerChunkSender.class)
abstract class PlayerChunkSenderMixin {
	@Inject(method = "sendChunk", at = @At("HEAD"))
	private static void wardenworks$mask(ServerGamePacketListenerImpl conn, ServerLevel level, LevelChunk chunk, CallbackInfo ci) {
		ChunkMask.begin(AntiEsp.prepareChunk(conn.player, level, chunk));
	}

	@Inject(method = "sendChunk", at = @At("RETURN"))
	private static void wardenworks$unmask(ServerGamePacketListenerImpl conn, ServerLevel level, LevelChunk chunk, CallbackInfo ci) {
		ChunkMask.end();
	}
}
