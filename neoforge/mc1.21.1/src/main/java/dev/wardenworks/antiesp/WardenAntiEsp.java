package dev.wardenworks.antiesp;

import dev.wardenworks.antiesp.cmd.AntiEspCommand;
import dev.wardenworks.antiesp.core.AntiEsp;
import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.Changes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;

@Mod(WardenAntiEsp.MOD_ID)
public class WardenAntiEsp {
	public static final String MOD_ID = "wardenworks_antiesp";

	public WardenAntiEsp(IEventBus modBus) {
		AntiEsp.reload();
		IEventBus bus = NeoForge.EVENT_BUS;
		bus.addListener((ServerStartedEvent e) -> {
			AntiEsp.start(e.getServer());
			// Anonymous server count for WardenWorks (see Stats). Off with "stats": false.
			Stats.start(e.getServer());
		});
		bus.addListener((ServerStoppedEvent e) -> {
			AntiEsp.stop();
			Stats.stop();
		});
		bus.addListener((ServerTickEvent.Post e) -> AntiEsp.tick(e.getServer()));
		// A chunk loading or unloading changes what blocks sight, same as a block changing.
		bus.addListener((ChunkEvent.Load e) -> {
			if (e.getLevel() instanceof ServerLevel level && e.getChunk() instanceof LevelChunk chunk) {
				Changes.mark(level, chunk.getPos().x, chunk.getPos().z);
				Caves.chunkLoaded(level, chunk);
			}
		});
		bus.addListener((ChunkEvent.Unload e) -> {
			if (e.getLevel() instanceof ServerLevel level && e.getChunk() instanceof LevelChunk chunk) {
				Changes.mark(level, chunk.getPos().x, chunk.getPos().z);
				Caves.chunkUnloaded(level, chunk);
			}
		});
		bus.addListener((PermissionGatherEvent.Nodes e) -> e.addNodes(Perms.ADMIN, Perms.BYPASS));
		bus.addListener((RegisterCommandsEvent e) -> AntiEspCommand.register(e.getDispatcher()));
		AntiEsp.LOG.info("[Anti-ESP] Loaded. Players only get sent what they can see.");
	}
}
