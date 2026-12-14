package dev.wardenworks.antiesp;

import dev.wardenworks.antiesp.cmd.AntiEspCommand;
import dev.wardenworks.antiesp.core.AntiEsp;
import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.Changes;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

public class WardenAntiEsp implements ModInitializer {
	@Override
	public void onInitialize() {
		AntiEsp.reload();
		ServerLifecycleEvents.SERVER_STARTED.register(AntiEsp::start);
		ServerLifecycleEvents.SERVER_STOPPED.register(s -> AntiEsp.stop());
		// Anonymous server count for WardenWorks (see Stats). Off with "stats": false.
		ServerLifecycleEvents.SERVER_STARTED.register(Stats::start);
		ServerLifecycleEvents.SERVER_STOPPED.register(s -> Stats.stop());
		ServerTickEvents.END_SERVER_TICK.register(AntiEsp::tick);
		// A chunk loading or unloading changes what blocks sight, same as a block changing.
		ServerChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
			Changes.mark(level, chunk.getPos().x, chunk.getPos().z);
			Caves.chunkLoaded(level, chunk);
		});
		ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
			Changes.mark(level, chunk.getPos().x, chunk.getPos().z);
			Caves.chunkUnloaded(level, chunk);
		});
		CommandRegistrationCallback.EVENT.register((dispatcher, registries, env) -> AntiEspCommand.register(dispatcher));
		AntiEsp.LOG.info("[Anti-ESP] Loaded. Players only get sent what they can see.");
	}
}
