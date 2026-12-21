package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.Changes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Notes which chunks had blocks change, so unchanged sight lines don't need re-checking. */
@Mixin(LevelChunk.class)
abstract class LevelChunkMixin {
	@Inject(method = "setBlockState", at = @At("RETURN"))
	//#if MC >= 1.21.5
	private void wardenworks$changed(BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> cir) {
	//#else
	private void wardenworks$changed(BlockPos pos, BlockState state, boolean moved, CallbackInfoReturnable<BlockState> cir) {
	//#endif
		LevelChunk self = (LevelChunk) (Object) this;
		// Only the server's own worlds, on its own thread: in singleplayer the client's world runs through here too.
		if (cir.getReturnValue() != null && self.getLevel() instanceof ServerLevel level && level.getServer().isSameThread()) {
			Changes.mark(level, self.getPos().x, self.getPos().z);
			Caves.blockChanged(level, pos, cir.getReturnValue(), state);
		}
	}
}
