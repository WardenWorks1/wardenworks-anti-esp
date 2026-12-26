package dev.wardenworks.antiesp.world;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Slab;

/**
 * Facts about every block state id the server sends: see-through or not, and whether it's a block we hide.
 * Built once at startup from the server's own ids (through PacketEvents' tables).
 *
 * See-through matches the mod: anything that isn't a full solid block (air, water, glass, leaves, slabs, doors...),
 * and lava counts as solid. On Paper the game's own "solid render" answer is used. On Spigot that isn't reachable,
 * so Material#isOccluding is used instead (a few blocks like ice and spawners then count as solid).
 */
public final class BlockTable {
	private static boolean[] see = new boolean[0];
	private static boolean[] solid = new boolean[0];
	private static boolean[] hideable = new boolean[0];
	private static Material[] material = new Material[0];
	/** Per id: where the other half of a double chest is, as (dx + 1) * 3 + (dz + 1); -1 for none. */
	private static byte[] chestOther = new byte[0];
	private static boolean[] waterlogged = new boolean[0];
	private static boolean[] air = new boolean[0];
	private static final Map<BlockData, Integer> ID_CACHE = new ConcurrentHashMap<>();

	public static int AIR, STONE, DEEPSLATE, NETHERRACK, END_STONE, WATER;
	public static ClientVersion version;
	/** True when the exact game answer was used (Paper), false for the Material fallback. */
	public static boolean exact;

	private BlockTable() {
	}

	public static void build(Logger log) {
		version = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
		int n = 0;
		while (n < 200_000) {
			WrappedBlockState st;
			try {
				st = WrappedBlockState.getByGlobalId(version, n, false);
			} catch (Throwable t) {
				break;
			}
			if (st == null || st.getGlobalId() != n) break;
			n++;
		}
		boolean[] see = new boolean[n], solid = new boolean[n], wet = new boolean[n], air = new boolean[n];
		byte[] other = new byte[n];
		java.util.Arrays.fill(other, (byte) -1);
		Material[] mat = new Material[n];
		SolidRender probe = SolidRender.find();
		exact = probe != null;
		int failed = 0;
		for (int id = 0; id < n; id++) {
			BlockData bd;
			try {
				bd = SpigotConversionUtil.toBukkitBlockData(WrappedBlockState.getByGlobalId(version, id, false));
			} catch (Throwable t) {
				bd = null;
			}
			if (bd == null) {
				failed++;
				see[id] = true; // unknown: see-through, so nothing gets hidden by mistake
				continue;
			}
			mat[id] = bd.getMaterial();
			air[id] = mat[id].isAir();
			if (bd instanceof org.bukkit.block.data.Waterlogged w && w.isWaterlogged()) wet[id] = true;
			if (bd instanceof org.bukkit.block.data.type.Chest c && c.getType() != org.bukkit.block.data.type.Chest.Type.SINGLE) {
				// Same as the game: the left half's other half is clockwise of where it faces, the right half's counterclockwise.
				org.bukkit.block.BlockFace f = c.getFacing();
				int dx = f.getModX(), dz = f.getModZ();
				int ox = c.getType() == org.bukkit.block.data.type.Chest.Type.LEFT ? -dz : dz;
				int oz = c.getType() == org.bukkit.block.data.type.Chest.Type.LEFT ? dx : -dx;
				other[id] = (byte) ((ox + 1) * 3 + (oz + 1));
			}
			if (bd instanceof org.bukkit.block.data.type.Bed bed) {
				int to = bed.getPart() == org.bukkit.block.data.type.Bed.Part.FOOT ? 1 : -1;
				other[id] = (byte) ((bed.getFacing().getModX() * to + 1) * 3 + (bed.getFacing().getModZ() * to + 1));
			}
			ID_CACHE.putIfAbsent(bd, id);
			boolean s;
			Boolean r = probe == null ? null : probe.test(bd);
			if (r != null) {
				s = r;
			} else {
				s = bd.getMaterial().isOccluding() || (bd instanceof Slab slab && slab.getType() == Slab.Type.DOUBLE);
			}
			solid[id] = s;
			see[id] = !s && bd.getMaterial() != Material.LAVA;
		}
		BlockTable.see = see;
		BlockTable.solid = solid;
		BlockTable.material = mat;
		BlockTable.chestOther = other;
		BlockTable.waterlogged = wet;
		BlockTable.air = air;
		AIR = idOf(Material.AIR.createBlockData());
		STONE = idOf(Material.STONE.createBlockData());
		DEEPSLATE = idOf(Material.DEEPSLATE.createBlockData());
		NETHERRACK = idOf(Material.NETHERRACK.createBlockData());
		END_STONE = idOf(Material.END_STONE.createBlockData());
		WATER = idOf(Material.WATER.createBlockData());
		log.info("[Anti-ESP] " + n + " block states read (" + (exact ? "exact" : "approximate, Spigot") + " see-through check"
				+ (failed > 0 ? ", " + failed + " unknown" : "") + ").");
	}

	/** Which materials are hidden (chests etc.). Called on every config load. */
	public static void setHidden(Set<Material> mats) {
		boolean[] h = new boolean[material.length];
		for (int i = 0; i < h.length; i++) h[i] = material[i] != null && mats.contains(material[i]);
		hideable = h;
	}

	public static int size() {
		return see.length;
	}

	public static boolean seeThrough(int id) {
		boolean[] a = see;
		return id < 0 || id >= a.length || a[id];
	}

	/** A full solid block (blocks entity and chest sight lines, and can be used as fill). */
	public static boolean solid(int id) {
		boolean[] a = solid;
		return id >= 0 && id < a.length && a[id];
	}

	public static boolean hideable(int id) {
		boolean[] a = hideable;
		return id >= 0 && id < a.length && a[id];
	}

	/** Air of any kind. */
	public static boolean air(int id) {
		boolean[] a = air;
		return id < 0 || id >= a.length || a[id];
	}

	public static Material material(int id) {
		Material[] a = material;
		return id >= 0 && id < a.length ? a[id] : null;
	}

	/** Other half of a double chest or a bed: dx in [0], dz in [1]. Null for anything else. */
	public static int @org.jetbrains.annotations.Nullable [] chestOther(int id) {
		byte[] a = chestOther;
		if (id < 0 || id >= a.length || a[id] < 0) return null;
		return new int[] {a[id] / 3 - 1, a[id] % 3 - 1};
	}

	/** Does this block count for a height map (the surface one, or one of those about what stops you)? */
	public static boolean counts(int id, boolean surface, boolean leaves) {
		Material m = material(id);
		if (m == null || m.isAir()) return false;
		if (surface) return true;
		return (m.isSolid() || m == Material.LAVA || m == Material.WATER || wet(id)) && (leaves || !org.bukkit.Tag.LEAVES.isTagged(m));
	}

	/** Water source or a waterlogged block (hidden ones are sent as water). */
	public static boolean wet(int id) {
		boolean[] a = waterlogged;
		return (id >= 0 && id < a.length && a[id]) || id == WATER;
	}

	public static boolean isWater(int id) {
		return material(id) == Material.WATER;
	}

	public static boolean anyHideable(Collection<Integer> ids) {
		for (int id : ids) if (hideable(id)) return true;
		return false;
	}

	/** The id the client knows this block state by. */
	public static int idOf(BlockData bd) {
		Integer id = ID_CACHE.get(bd);
		if (id != null) return id;
		int v;
		try {
			v = SpigotConversionUtil.fromBukkitBlockData(bd).getGlobalId();
		} catch (Throwable t) {
			v = AIR;
		}
		ID_CACHE.put(bd, v);
		return v;
	}

	/** The game's own isSolidRender, reached by reflection on Paper (Mojang names at runtime). Null when not reachable. */
	private static final class SolidRender {
		private final Method getState;
		private final Method isSolid;
		private final Object[] args;

		private SolidRender(Method getState, Method isSolid, Object[] args) {
			this.getState = getState;
			this.isSolid = isSolid;
			this.args = args;
		}

		static SolidRender find() {
			try {
				BlockData stone = Material.STONE.createBlockData();
				BlockData glass = Material.GLASS.createBlockData();
				Method gs = stone.getClass().getMethod("getState");
				Object state = gs.invoke(stone);
				Method m;
				Object[] args;
				try {
					m = state.getClass().getMethod("isSolidRender");
					args = new Object[0];
				} catch (NoSuchMethodException e) {
					Class<?> getter = Class.forName("net.minecraft.world.level.BlockGetter");
					Class<?> blockPos = Class.forName("net.minecraft.core.BlockPos");
					m = state.getClass().getMethod("isSolidRender", getter, blockPos);
					Object empty = Class.forName("net.minecraft.world.level.EmptyBlockGetter").getField("INSTANCE").get(null);
					Object zero = blockPos.getField("ZERO").get(null);
					args = new Object[] {empty, zero};
				}
				SolidRender r = new SolidRender(gs, m, args);
				// Sanity check: stone is solid, glass isn't.
				if (Boolean.TRUE.equals(r.test(stone)) && Boolean.FALSE.equals(r.test(glass))) return r;
			} catch (Throwable ignored) {
				// Spigot (obfuscated names) or something changed: use the Material fallback.
			}
			return null;
		}

		Boolean test(BlockData bd) {
			try {
				return (Boolean) isSolid.invoke(getState.invoke(bd), args);
			} catch (Throwable t) {
				return null;
			}
		}
	}
}
