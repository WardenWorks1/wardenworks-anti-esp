package dev.wardenworks.antiesp.mixin;

import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.Changes;
import net.minecraft.core.BlockPos;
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
		if (cir.getReturnValue() != null) {
			LevelChunk self = (LevelChunk) (Object) this;
			Changes.mark(self.getLevel(), self.getPos().x, self.getPos().z);
			Caves.blockChanged(self.getLevel(), pos, cir.getReturnValue(), state);
		}
	}
}
