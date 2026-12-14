package dev.wardenworks.antiesp.mixin;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
	/** Entity id -> ChunkMap.TrackedEntity (a private class, so it's Object here; cast to TrackedEntityAccessor). */
	@Accessor("entityMap")
	Int2ObjectMap<Object> wardenworks$entityMap();

	@Invoker("getPlayerViewDistance")
	int wardenworks$viewDistance(ServerPlayer player);
}
