package dev.wardenworks.antiesp.mixin;

import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public interface TrackedEntityAccessor {
	@Accessor("entity")
	Entity wardenworks$entity();

	@Accessor("seenBy")
	Set<ServerPlayerConnection> wardenworks$seenBy();

	/** Vanilla's "should this player get this entity?" re-check. Starts or stops sending it. */
	@Invoker("updatePlayer")
	void wardenworks$updatePlayer(ServerPlayer player);

	@Invoker("getEffectiveRange")
	int wardenworks$effectiveRange();
}
