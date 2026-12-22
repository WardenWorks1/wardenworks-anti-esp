package dev.wardenworks.antiesp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;
import dev.wardenworks.antiesp.core.AntiEsp;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** config/wardenworks-anti-esp.json. Comments are allowed. Missing settings get their default. */
public final class Config {
	/** Settings from before this get the newer defaults once (see fix). */
	private static final int VERSION = 2;
	/** Added in version 2: everything else people build with that has data of its own, and ancient debris. */
	private static final List<String> BLOCKS_2 = List.of(
			"minecraft:*_sign", "minecraft:*_bed", "minecraft:*_banner", "minecraft:*_shelf", "minecraft:*copper_chest",
			"minecraft:beacon", "minecraft:conduit", "minecraft:enchanting_table", "minecraft:lectern", "minecraft:jukebox",
			"minecraft:chiseled_bookshelf", "minecraft:decorated_pot", "minecraft:bell", "minecraft:beehive", "minecraft:bee_nest",
			"minecraft:comparator", "minecraft:daylight_detector", "minecraft:*_skull", "minecraft:*_wall_head",
			"minecraft:player_head", "minecraft:zombie_head", "minecraft:creeper_head", "minecraft:piglin_head", "minecraft:dragon_head",
			"minecraft:suspicious_sand", "minecraft:suspicious_gravel", "minecraft:ancient_debris");
	private static final List<String> BLOCKS_1 = List.of(
			"minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel", "minecraft:ender_chest",
			"minecraft:shulker_box", "minecraft:white_shulker_box", "minecraft:orange_shulker_box",
			"minecraft:magenta_shulker_box", "minecraft:light_blue_shulker_box", "minecraft:yellow_shulker_box",
			"minecraft:lime_shulker_box", "minecraft:pink_shulker_box", "minecraft:gray_shulker_box",
			"minecraft:light_gray_shulker_box", "minecraft:cyan_shulker_box", "minecraft:purple_shulker_box",
			"minecraft:blue_shulker_box", "minecraft:brown_shulker_box", "minecraft:green_shulker_box",
			"minecraft:red_shulker_box", "minecraft:black_shulker_box",
			"minecraft:spawner", "minecraft:trial_spawner", "minecraft:vault",
			"minecraft:hopper", "minecraft:dropper", "minecraft:dispenser", "minecraft:crafter",
			"minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker", "minecraft:brewing_stand");
	public static final List<String> DEFAULT_BLOCKS = java.util.stream.Stream.concat(BLOCKS_1.stream(), BLOCKS_2.stream()).toList();

	private static final List<String> DEFAULT_CAVE_WORLDS = List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end");

	public static final class Hide {
		public boolean players = true;
		public boolean mobs = true;
		public boolean armorStands = true;
		public boolean itemFrames = true;
		public boolean minecarts = true;
		public boolean boats = true;
		public boolean droppedItems = true;
		public boolean projectiles = true;
		public boolean other = true;
	}

	public boolean enabled = true;
	public Hide hide = new Hide();
	public boolean hideBlocks = true;
	public List<String> hiddenBlocks = new ArrayList<>(DEFAULT_BLOCKS);
	public boolean hideCaves = true;
	public List<String> caveWorlds = new ArrayList<>(DEFAULT_CAVE_WORLDS);
	public int caveOpenDepth = 8;
	public int caveEntranceDistance = 16;
	public int caveRevealDistance = 0;
	public int caveSightMargin = 3;
	public int caveRevealGroup = 12;
	public int caveFloodRadius = 64;
	public int caveFloodMaxBlocks = 100000;
	public double alwaysVisibleDistance = 4.0;
	public double blockAlwaysVisibleDistance = 5.0;
	public int hideDelayTicks = 20;
	public boolean showTeammates = true;
	public double teammateMinutes = 3.0;
	public double teammateDistance = 15.0;
	public double sameAirDistance = 30.0;
	public boolean showGlowing = true;
	public int combatShowTicks = 60;
	public boolean thirdPersonCameras = true;
	public boolean predictMovement = true;
	public double entityPadding = 0.3;
	public boolean spoofHealth = true;
	public boolean stripEquipment = true;
	public boolean fuzzSounds = true;
	public int soundGrid = 8;
	public boolean protectLocatorBar = true;
	public double tickBudgetMs = 3.0;
	public List<String> disabledWorlds = new ArrayList<>();
	public String bypassPermission = "wardenworks.antiesp.bypass";
	public boolean stats = true;
	public String statsUrl = "";
	public String statsServerId = "";
	/** 0 = a file from before this was here. */
	public int configVersion = 0;

	private static final Gson GSON = new GsonBuilder().create();

	public static Config load(Path file) throws IOException {
		Config c = new Config();
		String before = null;
		if (Files.exists(file)) {
			before = Files.readString(file, StandardCharsets.UTF_8);
			try (Reader r = new StringReader(before)) {
				JsonReader jr = new JsonReader(r);
				jr.setLenient(true); // allows // comments
				Config read = GSON.fromJson(jr, Config.class);
				if (read != null) c = read;
			}
		}
		String id = c.statsServerId;
		c.fix();
		String now = c.toCommentedJson();
		if (now.equals(before)) return c;
		try {
			save(file, now);
		} catch (IOException e) {
			// Read-only, or the disk is full: the settings were read fine, so they're used.
			AntiEsp.LOG.warn("[Anti-ESP] Couldn't save {}: {}", file, e.toString());
			if (!c.statsServerId.equals(id)) c.stats = false; // a new id every start would count this server again and again
		}
		return c;
	}

	/** Written next to it first, then moved over it: a crash or a full disk halfway never costs them their settings. */
	private static void save(Path file, String text) throws IOException {
		Files.createDirectories(file.getParent());
		if (Files.exists(file)) {
			if (!Files.isWritable(file)) throw new IOException("the file is read-only");
			file = file.toRealPath(); // a link stays a link
		}
		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		try {
			Files.writeString(tmp, text, StandardCharsets.UTF_8);
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(tmp);
		}
	}

	private void fix() {
		if (hide == null) hide = new Hide();
		if (hiddenBlocks == null) hiddenBlocks = new ArrayList<>(DEFAULT_BLOCKS);
		if (disabledWorlds == null) disabledWorlds = new ArrayList<>();
		if (caveWorlds == null) caveWorlds = new ArrayList<>(DEFAULT_CAVE_WORLDS);
		// A comma after the last one in a list reads as an empty entry.
		hiddenBlocks.removeIf(java.util.Objects::isNull);
		disabledWorlds.removeIf(java.util.Objects::isNull);
		caveWorlds.removeIf(java.util.Objects::isNull);
		if (configVersion < 2) {
			// Older settings: dropped items weren't hidden and these blocks weren't on the list, so ESP still showed them.
			hide.droppedItems = true;
			if (!hiddenBlocks.isEmpty()) for (String b : BLOCKS_2) if (!hiddenBlocks.contains(b)) hiddenBlocks.add(b);
		}
		if (configVersion < 2 && caveWorlds.equals(List.of("minecraft:overworld"))) caveWorlds = new ArrayList<>(DEFAULT_CAVE_WORLDS);
		configVersion = VERSION;
		caveOpenDepth = (int) clamp(caveOpenDepth, 2, 12);
		caveEntranceDistance = (int) clamp(caveEntranceDistance, 0, 48);
		caveRevealDistance = (int) clamp(caveRevealDistance, 0, 8);
		caveSightMargin = (int) clamp(caveSightMargin, 0, 6);
		caveRevealGroup = (int) clamp(caveRevealGroup, 0, 32);
		caveFloodRadius = (int) clamp(caveFloodRadius, 16, 128);
		caveFloodMaxBlocks = (int) clamp(caveFloodMaxBlocks, 1000, 1_000_000);
		if (bypassPermission == null || bypassPermission.isBlank()) bypassPermission = "wardenworks.antiesp.bypass";
		if (statsUrl == null) statsUrl = "";
		// Made once and kept, so one server counts as one server. Random: it says nothing about the server.
		if (statsServerId == null || !statsServerId.matches("[A-Za-z0-9-]{8,64}")) statsServerId = UUID.randomUUID().toString();
		alwaysVisibleDistance = clamp(alwaysVisibleDistance, 0, 64);
		blockAlwaysVisibleDistance = clamp(blockAlwaysVisibleDistance, 0, 64);
		hideDelayTicks = (int) clamp(hideDelayTicks, 0, 200);
		combatShowTicks = (int) clamp(combatShowTicks, 0, 1200);
		teammateMinutes = clamp(teammateMinutes, 0, 120);
		teammateDistance = clamp(teammateDistance, 0, 64);
		sameAirDistance = clamp(sameAirDistance, 0, 48);
		entityPadding = clamp(entityPadding, 0, 2);
		soundGrid = (int) clamp(soundGrid, 2, 64);
		tickBudgetMs = clamp(tickBudgetMs, 0.5, 40);
	}

	/** The settings that decide what's hidden: when one changes, what players already have is out of date. */
	public String hiding() {
		return GSON.toJson(java.util.Arrays.asList(enabled, GSON.toJson(hide), hideBlocks, hiddenBlocks, hideCaves, caveWorlds, caveOpenDepth, disabledWorlds,
				bypassPermission));
	}

	private static double clamp(double v, double lo, double hi) {
		return Double.isNaN(v) ? lo : Math.max(lo, Math.min(hi, v));
	}

	private static String list(List<String> items, String indent) {
		if (items.isEmpty()) return "[]";
		StringBuilder b = new StringBuilder("[\n");
		for (int i = 0; i < items.size(); i++) {
			b.append(indent).append("  ").append(GSON.toJson(items.get(i)));
			if (i < items.size() - 1) b.append(',');
			b.append('\n');
		}
		return b.append(indent).append(']').toString();
	}

	private static String num(double d) {
		return d == Math.rint(d) ? String.format(Locale.ROOT, "%.1f", d) : String.valueOf(d);
	}

	public String toCommentedJson() {
		return """
				// WardenWorks Anti-ESP settings. Run /antiesp reload after you change something.
				// Players only get sent what they could really see. Things behind walls are not sent at all,
				// so ESP, tracers, chest ESP and freecam have nothing to show.
				{
				  // Turn the whole mod on or off.
				  "enabled": %s,

				  // What gets hidden while it's behind walls.
				  // projectiles: arrows, pearls, potions, fireworks. other: xp, TNT, falling blocks, end crystals, paintings, explosions.
				  // Bosses and display entities are never hidden.
				  "hide": {
				    "players": %s,
				    "mobs": %s,
				    "armorStands": %s,
				    "itemFrames": %s,
				    "minecarts": %s,
				    "boats": %s,
				    "droppedItems": %s,
				    "projectiles": %s,
				    "other": %s
				  },

				  // Hide chests, barrels, spawners and the other blocks below until a player can see them.
				  // Hidden blocks are sent as the block around them (or air), so chest ESP and x-ray show nothing.
				  // * stands for anything: "minecraft:*_sign" is every sign.
				  "hideBlocks": %s,
				  "hiddenBlocks": %s,

				  // Anti-freecam / anti-x-ray: caves, tunnels, ores and bases a player can't see are sent as solid
				  // stone (deepslate below y=0). Only blocks with a clear line from your eye are sent for real.
				  "hideCaves": %s,
				  // Worlds where caves are hidden. In the Nether and the End big open spaces are always sent. What gets hidden
				  // there: tunnels, rooms and everything inside the ground.
				  "caveWorlds": %s,
				  // Air this many blocks from the open sky counts as open (cave mouths, overhangs, under trees).
				  "caveOpenDepth": %d,
				  // Cave entrances this close to you are looked into, so you can see in from outside.
				  "caveEntranceDistance": %d,
				  // Extra blocks around you that are always real. 0 = only what you can see (best against x-ray).
				  "caveRevealDistance": %d,
				  // Close by (24 blocks), blocks touching air you can see are sent too, plus this many blocks of the
				  // cave past it. Hides the loading (it happens just out of view) and blocks you only see a sliver of
				  // show at once. 0 = strictly only what's in sight.
				  "caveSightMargin": %d,
				  // Caves load in patches this big (in blocks) instead of block by block: once you see part of a cave,
				  // the rest of that cave inside the patch loads with it. 0 = block by block.
				  "caveRevealGroup": %d,
				  // How far (in blocks) you can see into hidden caves, and the most blocks checked per look.
				  "caveFloodRadius": %d,
				  "caveFloodMaxBlocks": %d,

				  // Things closer than this (in blocks) are always shown.
				  "alwaysVisibleDistance": %s,
				  "blockAlwaysVisibleDistance": %s,

				  // How long something stays shown after it goes out of sight (20 ticks = 1 second).
				  // Stops things from popping in and out at corners.
				  "hideDelayTicks": %d,

				  // Always show teammates and pets to each other. A scoreboard team only counts when friendly fire is off for it:
				  // rank plugins put everyone with the same rank in one team, and those aren't teammates.
				  "showTeammates": %s,
				  // Players who spend this many minutes near each other, in plain sight, without hurting each other count as
				  // teammates too, and see each other through walls when they're this close (in blocks). It wears off 15 minutes
				  // after they last saw each other. 0 turns it off.
				  "teammateMinutes": %s,
				  "teammateDistance": %s,
				  // Players this close (in blocks) stay in sight round corners and over walls, name tag and all, as long as
				  // they're in the same open air as you (a closed room isn't). Not while sneaking. Chests and the other
				  // hiddenBlocks show this close too when they touch that air. 0 turns it off.
				  "sameAirDistance": %s,
				  // Always show glowing entities (players expect to see them through walls).
				  "showGlowing": %s,
				  // Keep showing someone you're fighting for this many ticks, even behind a wall.
				  "combatShowTicks": %d,

				  // Also check from the F5 (third person) camera spots, so F5 players don't see pop-in.
				  "thirdPersonCameras": %s,
				  // Also check from where the player will be in a moment (helps with lag and fast movement).
				  "predictMovement": %s,
				  // Makes entities a bit bigger for the checks (in blocks), so they show a little early.
				  "entityPadding": %s,

				  // Other players' health and absorption are sent as full, so health ESP shows nothing.
				  "spoofHealth": %s,
				  // Other players' armor and items are sent without durability, enchantments (the glint stays) or stack size.
				  "stripEquipment": %s,
				  // Sounds from hidden players, mobs and chests are moved to the middle of a grid square
				  // this many blocks wide. You still hear them, but sound ESP can't find the exact spot.
				  "fuzzSounds": %s,
				  "soundGrid": %d,
				  // Locator bar: hidden players only show their rough direction, never their exact position.
				  "protectLocatorBar": %s,

				  // Most time (in ms) the mod may use each tick. If it runs out, it carries on next tick.
				  "tickBudgetMs": %s,

				  // Worlds where nothing is hidden, for example "minecraft:the_end".
				  "disabledWorlds": %s,

				  // Players with this permission see everything (for staff). Works with LuckPerms.
				  "bypassPermission": %s,

				  // Anonymous usage stats, so we can count how many servers use Anti-ESP. Every 30 minutes this sends
				  // the random id below, the mod and Minecraft version, and how many players are online. Nothing else:
				  // no IP addresses, player names or chat are stored. Set to false to turn it off.
				  "stats": %s,
				  // Where stats go. Leave empty for WardenWorks.
				  "statsUrl": %s,
				  "statsServerId": %s,

				  // Leave this one alone. It tells newer versions which settings they still have to add.
				  "configVersion": %d
				}
				""".formatted(enabled, hide.players, hide.mobs, hide.armorStands, hide.itemFrames, hide.minecarts,
				hide.boats, hide.droppedItems, hide.projectiles, hide.other, hideBlocks, list(hiddenBlocks, "  "), hideCaves, list(caveWorlds, "  "),
				caveOpenDepth, caveEntranceDistance, caveRevealDistance, caveSightMargin, caveRevealGroup, caveFloodRadius, caveFloodMaxBlocks, num(alwaysVisibleDistance),
				num(blockAlwaysVisibleDistance), hideDelayTicks, showTeammates, num(teammateMinutes), num(teammateDistance), num(sameAirDistance), showGlowing, combatShowTicks,
				thirdPersonCameras, predictMovement, num(entityPadding), spoofHealth, stripEquipment, fuzzSounds,
				soundGrid, protectLocatorBar, num(tickBudgetMs), list(disabledWorlds, "  "), GSON.toJson(bypassPermission),
				stats, GSON.toJson(statsUrl), GSON.toJson(statsServerId), configVersion);
	}
}
