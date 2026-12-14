package dev.wardenworks.antiesp.core;

import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.world.BlockTable;
import java.util.EnumSet;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Material;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Wither;

/** What can be hidden. */
public final class Rules {
	/** Per entity type: hidden or not (worked out on every config load, read from the network thread). */
	private static volatile Set<EntityType> hiddenTypes = EnumSet.noneOf(EntityType.class);

	private Rules() {
	}

	public static void load(Config c, Logger log) {
		Set<Material> mats = EnumSet.noneOf(Material.class);
		for (String id : c.hiddenBlocks) {
			Material m = Material.matchMaterial(id.trim());
			if (m == null || !m.isBlock()) {
				log.warning("[Anti-ESP] Unknown block in hiddenBlocks: " + id);
				continue;
			}
			mats.add(m);
		}
		BlockTable.setHidden(mats);
		Set<EntityType> types = EnumSet.noneOf(EntityType.class);
		for (EntityType t : EntityType.values()) {
			Class<?> k = t.getEntityClass();
			if (k != null && hideable(k, c)) types.add(t);
		}
		hiddenTypes = types;
	}

	private static boolean hideable(Class<?> k, Config c) {
		if (Player.class.isAssignableFrom(k)) return c.hide.players;
		if (EnderDragon.class.isAssignableFrom(k) || Wither.class.isAssignableFrom(k)) return false;
		if (Mob.class.isAssignableFrom(k)) return c.hide.mobs;
		if (ArmorStand.class.isAssignableFrom(k)) return c.hide.armorStands;
		if (ItemFrame.class.isAssignableFrom(k)) return c.hide.itemFrames;
		if (Minecart.class.isAssignableFrom(k)) return c.hide.minecarts;
		if (Boat.class.isAssignableFrom(k)) return c.hide.boats;
		if (Item.class.isAssignableFrom(k)) return c.hide.droppedItems;
		return false;
	}

	public static boolean hideableType(EntityType t) {
		return t != null && hiddenTypes.contains(t);
	}

	public static boolean hideableEntity(Entity e) {
		return hideableType(e.getType());
	}
}
