package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.Config;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
//#if MC >= 1.21.2
import net.minecraft.world.entity.vehicle.AbstractBoat;
//#else
import net.minecraft.world.entity.vehicle.Boat;
//#endif
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;

/** What can be hidden. */
public final class Rules {
	private static Set<Block> blocks = Collections.emptySet();

	private Rules() {
	}

	public static void load(Config c, Logger log) {
		Set<Block> set = Collections.newSetFromMap(new IdentityHashMap<>());
		for (String id : c.hiddenBlocks) {
			ResourceLocation key = ResourceLocation.tryParse(id.trim());
			if (key == null || !BuiltInRegistries.BLOCK.containsKey(key)) {
				log.warn("[Anti-ESP] Unknown block in hiddenBlocks: {}", id);
				continue;
			}
			//#if MC >= 1.21.2
			set.add(BuiltInRegistries.BLOCK.getValue(key));
			//#else
			set.add(BuiltInRegistries.BLOCK.get(key));
			//#endif
		}
		blocks = set;
	}

	public static boolean hideableBlock(BlockState state) {
		return blocks.contains(state.getBlock());
	}

	public static boolean hideableEntity(Entity e, Config c) {
		if (e instanceof Player) return c.hide.players;
		if (e instanceof EnderDragon || e instanceof WitherBoss) return false;
		if (e instanceof Mob) return c.hide.mobs;
		if (e instanceof ArmorStand) return c.hide.armorStands;
		if (e instanceof ItemFrame) return c.hide.itemFrames;
		if (e instanceof AbstractMinecart) return c.hide.minecarts;
		//#if MC >= 1.21.2
		if (e instanceof AbstractBoat) return c.hide.boats;
		//#else
		if (e instanceof Boat) return c.hide.boats;
		//#endif
		if (e instanceof ItemEntity) return c.hide.droppedItems;
		return false;
	}
}
