package dev.wardenworks.antiesp.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.wardenworks.antiesp.core.ChunkMask;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Writes the player's edited copy of the chunk instead of the real one (see ChunkMask). */
@Mixin(ClientboundLevelChunkPacketData.class)
abstract class ChunkPacketDataMixin {
	@WrapOperation(method = {"calculateChunkSize", "extractChunkData"},
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunk;getSections()[Lnet/minecraft/world/level/chunk/LevelChunkSection;"))
	private static LevelChunkSection[] wardenworks$sections(LevelChunk chunk, Operation<LevelChunkSection[]> original) {
		return ChunkMask.sections(chunk, original.call(chunk));
	}

	@WrapOperation(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunk;getBlockEntities()Ljava/util/Map;"))
	private Map<BlockPos, BlockEntity> wardenworks$blockEntities(LevelChunk chunk, Operation<Map<BlockPos, BlockEntity>> original) {
		return ChunkMask.blockEntities(chunk, original.call(chunk));
	}

	@WrapOperation(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunk;getHeightmaps()Ljava/util/Collection;"))
	private java.util.Collection<Map.Entry<Heightmap.Types, Heightmap>> wardenworks$heightmaps(LevelChunk chunk,
			Operation<java.util.Collection<Map.Entry<Heightmap.Types, Heightmap>>> original) {
		return ChunkMask.heightmaps(chunk, original.call(chunk));
	}
}
