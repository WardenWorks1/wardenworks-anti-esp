package dev.wardenworks.antiesp;

import dev.wardenworks.antiesp.cmd.AntiEspCommand;
import dev.wardenworks.antiesp.core.AntiEsp;
import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.Changes;
import dev.wardenworks.antiesp.core.Teammates;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.server.permission.events.PermissionGatherEvent;

@Mod(WardenAntiEsp.MOD_ID)
public final class WardenAntiEsp {
	public static final String MOD_ID = "wardenworks_antiesp";

	public WardenAntiEsp(FMLJavaModLoadingContext context) {
		AntiEsp.reload();
		ServerStartedEvent.BUS.addListener(e -> AntiEsp.start(e.getServer()));
		ServerStoppedEvent.BUS.addListener(e -> AntiEsp.stop());
		// Anonymous server count for WardenWorks (see Stats). Off with "stats": false.
		ServerStartedEvent.BUS.addListener(e -> Stats.start(e.getServer()));
		ServerStoppedEvent.BUS.addListener(e -> Stats.stop());
		TickEvent.ServerTickEvent.Post.BUS.addListener(e -> AntiEsp.tick(e.server()));
		// A chunk loading or unloading changes what blocks sight, same as a block changing.
		ChunkEvent.Load.BUS.addListener(e -> {
			if (e.getLevel() instanceof ServerLevel level && e.getChunk() instanceof LevelChunk chunk) {
				Changes.mark(level, chunk.getPos().x, chunk.getPos().z);
				AntiEsp.chunkChanged(level, chunk.getPos());
				Caves.chunkLoaded(level, chunk);
			}
		});
		ChunkEvent.Unload.BUS.addListener(e -> {
			if (e.getLevel() instanceof ServerLevel level && e.getChunk() instanceof LevelChunk chunk) {
				Changes.mark(level, chunk.getPos().x, chunk.getPos().z);
				AntiEsp.chunkChanged(level, chunk.getPos());
				Caves.chunkUnloaded(level, chunk);
			}
		});
		LevelEvent.Unload.BUS.addListener(e -> {
			if (e.getLevel() instanceof ServerLevel level) AntiEsp.forgetWorld(level);
		});
		// Killed in one hit, they may be gone before Teammates next looks at who hurt who.
		LivingDeathEvent.BUS.addListener(e -> {
			if (e.getEntity() instanceof ServerPlayer dead && e.getSource().getEntity() instanceof ServerPlayer killer) Teammates.hurtEachOther(dead, killer);
		});
		PermissionGatherEvent.Nodes.BUS.addListener(e -> e.addNodes(Perms.nodes()));
		RegisterCommandsEvent.BUS.addListener(e -> AntiEspCommand.register(e.getDispatcher()));
		AntiEsp.LOG.info("[Anti-ESP] Loaded. Players only get sent what they can see.");
	}
}
