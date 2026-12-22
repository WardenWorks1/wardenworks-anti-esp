package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.Config;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.Painting;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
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
			if (id.indexOf('*') >= 0) {
				set.addAll(matching(id.trim()));
				continue;
			}
			ResourceLocation key = ResourceLocation.tryParse(id.trim());
			if (key == null || !BuiltInRegistries.BLOCK.containsKey(key)) {
				// Not every version has all the default ones.
				if (!Config.DEFAULT_BLOCKS.contains(id)) log.warn("[Anti-ESP] Unknown block in hiddenBlocks: {}", id);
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

	/** The blocks a name with * in it stands for. */
	private static Set<Block> matching(String id) {
		Set<Block> out = Collections.newSetFromMap(new IdentityHashMap<>());
		StringBuilder re = new StringBuilder();
		for (String part : (id.indexOf(':') < 0 ? "minecraft:" + id : id).split("\\*", -1)) {
			if (!re.isEmpty() || part.isEmpty()) re.append(".*");
			re.append(java.util.regex.Pattern.quote(part));
		}
		java.util.regex.Pattern p = java.util.regex.Pattern.compile(re.toString());
		for (Block b : BuiltInRegistries.BLOCK) if (p.matcher(BuiltInRegistries.BLOCK.getKey(b).toString()).matches()) out.add(b);
		return out;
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
		if (e instanceof Projectile) return c.hide.projectiles;
		if (e instanceof EndCrystal crystal) return c.hide.other && !crystal.showsBottom(); // the ones on the End's towers are for everyone to see (their beam heals the dragon)
		if (e instanceof ExperienceOrb || e instanceof PrimedTnt || e instanceof FallingBlockEntity || e instanceof Painting || e instanceof AreaEffectCloud) return c.hide.other;
		return false;
	}
}
