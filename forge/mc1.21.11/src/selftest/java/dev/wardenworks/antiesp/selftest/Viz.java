package dev.wardenworks.antiesp.selftest;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import dev.wardenworks.antiesp.core.AntiEsp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/** Saves raw test data to run-selftest/viz/ so the results can be drawn as pictures afterwards. */
final class Viz {
	private static final Gson GSON = new Gson();

	static JsonArray arr(Number... values) {
		JsonArray a = new JsonArray();
		for (Number v : values) a.add(v);
		return a;
	}

	static JsonArray event(long tick, String label) {
		JsonArray a = new JsonArray();
		a.add(tick);
		a.add(label);
		return a;
	}

	static String id(BlockState s) {
		return BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
	}

	/** Every non-air block at feet and head height in the area: [dx, dz, feetBlock, headBlock]. */
	static JsonArray area(ServerLevel level, BlockPos min, BlockPos max) {
		JsonArray out = new JsonArray();
		for (int x = min.getX(); x <= max.getX(); x++) {
			for (int z = min.getZ(); z <= max.getZ(); z++) {
				BlockState feet = level.getBlockState(new BlockPos(x, min.getY(), z));
				BlockState head = level.getBlockState(new BlockPos(x, min.getY() + 1, z));
				if (feet.isAir() && head.isAir()) continue;
				JsonArray a = new JsonArray();
				a.add(x - min.getX());
				a.add(z - min.getZ());
				a.add(id(feet));
				a.add(id(head));
				out.add(a);
			}
		}
		return out;
	}

	static void save(String name, JsonElement data) {
		try {
			Path dir = Path.of("viz");
			Files.createDirectories(dir);
			Files.writeString(dir.resolve(name + ".json"), GSON.toJson(data));
		} catch (IOException e) {
			AntiEsp.LOG.error("[selftest] couldn't save {}", name, e);
		}
	}

	private Viz() {
	}
}
