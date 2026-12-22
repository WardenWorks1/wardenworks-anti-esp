package dev.wardenworks.antiesp.selftest;

import dev.wardenworks.antiesp.Config;
import dev.wardenworks.antiesp.core.AntiEsp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.Husk;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Starts with `./gradlew runSelftest`. Builds test arenas in a flat world, spawns spy players, moves them around
 * and checks every packet they got. Writes run-selftest/selftest-report.txt and stops the server.
 */
@net.neoforged.fml.common.Mod("wardenworks_antiesp_selftest")
public final class SelfTest {
	private Runner runner;

	public SelfTest() {
		if (!Boolean.getBoolean("wardenworks.selftest")) return;
		net.neoforged.bus.api.IEventBus bus = net.neoforged.neoforge.common.NeoForge.EVENT_BUS;
		bus.addListener((net.neoforged.neoforge.event.server.ServerStartedEvent e) -> runner = new Runner(e.getServer()));
		bus.addListener((net.neoforged.neoforge.event.tick.ServerTickEvent.Pre e) -> {
			if (runner != null) runner.startTick();
		});
		// After Anti-ESP's own tick listener (registered first, same priority), like on Fabric.
		bus.addListener(net.neoforged.bus.api.EventPriority.LOW, (net.neoforged.neoforge.event.tick.ServerTickEvent.Post e) -> {
			if (runner != null) runner.endTick();
		});
	}

	interface Step {
		boolean tick(int age);
	}

	static final class Runner {
		final MinecraftServer server;
		final ServerLevel level;
		final List<Step> steps = new ArrayList<>();
		final List<String> report = new ArrayList<>();
		final List<Spy> spies = new ArrayList<>();
		int index, age, passed, failed;
		final Random random = new Random(1234);

		final BlockPos o = new BlockPos(2000, -60, 2000);
		Spy a, b, c;
		BlockPos roomChest, roomSpawner, openChest, buriedBarrel, placedChest;
		// Picture data for the first test (A and B, wall between them).
		com.google.gson.JsonArray wallTicks, wallEvents;

		Runner(MinecraftServer server) {
			this.server = server;
			this.level = server.overworld();
			AntiEsp.LOG.info("[selftest] starting");
			plan();
		}

		// ------------------------------------------------------------ plumbing

		void startTick() {
			for (Spy s : spies) s.tick();
			for (Spy s : spies) if (s.walker != null) s.walker.run();
		}

		void endTick() {
			if (wallTicks != null && a != null && b != null) {
				boolean vis = Truth.boxVisible(level, a.player.getEyePosition(), b.player.getBoundingBox());
				wallTicks.add(Viz.arr(server.getTickCount(), a.known.contains(id(b)) ? 1 : 0, vis ? 1 : 0));
			}
			for (Spy s : spies) s.noteEye();
			// The flat test world spawns slimes; they'd kill spies in survival halfway through a test.
			if (server.getTickCount() % 20 == 0) {
				for (net.minecraft.world.entity.monster.Slime e : level.getEntities(EntityType.SLIME, x -> true)) e.discard();
			}
			if (index >= steps.size()) return;
			boolean done;
			try {
				done = steps.get(index).tick(age++);
			} catch (Throwable t) {
				fail("step " + index + " crashed", t.toString());
				AntiEsp.LOG.error("[selftest] crash", t);
				done = true;
			}
			if (done) {
				index++;
				age = 0;
				if (index == steps.size()) finish();
			}
		}

		void mark(String label) {
			if (wallEvents != null) wallEvents.add(Viz.event(server.getTickCount(), label));
		}

		void then(Runnable r) {
			steps.add(age -> {
				r.run();
				return true;
			});
		}

		void sleep(int ticks) {
			steps.add(age -> age >= ticks);
		}

		void every(int ticks, IntConsumer body) {
			steps.add(age -> {
				body.accept(age);
				return age >= ticks - 1;
			});
		}

		/** Waits up to `max` ticks for cond. Reports how long it took. */
		void waitFor(String name, int min, int max, BooleanSupplier cond) {
			steps.add(age -> {
				if (cond.getAsBoolean()) {
					check(name, age >= min && age <= max, "took " + age + " ticks (allowed " + min + "-" + max + ")");
					return true;
				}
				if (age >= max) {
					check(name, false, "didn't happen within " + max + " ticks");
					return true;
				}
				return false;
			});
		}

		void check(String name, boolean ok, String detail) {
			if (ok) passed++;
			else failed++;
			String line = (ok ? "PASS  " : "FAIL  ") + name + (detail.isEmpty() ? "" : "  -  " + detail);
			report.add(line);
			AntiEsp.LOG.info("[selftest] {}", line);
		}

		void fail(String name, String detail) {
			check(name, false, detail);
		}

		void note(String text) {
			report.add("      " + text);
			AntiEsp.LOG.info("[selftest] {}", text);
		}

		void finish() {
			report.add("");
			report.add(passed + " passed, " + failed + " failed");
			try {
				Files.write(Path.of("selftest-report.txt"), report);
			} catch (IOException e) {
				AntiEsp.LOG.error("[selftest] couldn't write report", e);
			}
			AntiEsp.LOG.info("[selftest] DONE: {} passed, {} failed", passed, failed);
			for (Spy s : spies) s.leave();
			server.halt(false);
		}

		BlockPos at(int dx, int dy, int dz) {
			return o.offset(dx, dy, dz);
		}

		void fill(BlockPos p1, BlockPos p2, BlockState s) {
			for (BlockPos p : BlockPos.betweenClosed(p1, p2)) level.setBlock(p, s, Block.UPDATE_ALL);
		}

		Spy spy(String name, BlockPos feet, float yaw) {
			Spy s = new Spy(server, name);
			s.join(level, feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, yaw, 0);
			spies.add(s);
			return s;
		}

		void place(Spy s, BlockPos feet, float yaw) {
			s.moveTo(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, yaw, 0);
		}

		int id(Spy s) {
			return s.player.getId();
		}

		// ------------------------------------------------------------ the tests

		void plan() {
			if ("realworld".equals(System.getProperty("wardenworks.selftest.mode"))) {
				realWorld();
				return;
			}
			// For quick runs while working on one part: -Dwardenworks.selftest.only=caves,deepCaves,fuzzBlocks
			String only = System.getProperty("wardenworks.selftest.only", "");
			// The strict "only what you can see" checks are for the sight itself: patches (caveRevealGroup) are off except in
			// groups(), which checks them.
			then(() -> {
				AntiEsp.config.caveRevealGroup = 0;
				AntiEsp.config.sameAirDistance = 0;
			});
			// Monsters that come at night kill spies halfway through (a dead spy fails whatever is checked next).
			then(() -> {
				level.getGameRules().getRule(net.minecraft.world.level.GameRules.RULE_DOMOBSPAWNING).set(false, server);
				for (net.minecraft.world.entity.Mob e : level.getEntities(net.minecraft.world.level.entity.EntityTypeTest.forClass(net.minecraft.world.entity.Mob.class), x -> true)) e.discard();
			});
			if (!only.isEmpty()) {
				then(() -> AntiEsp.config.hideDelayTicks = 20);
				for (String part : only.split(",")) {
					switch (part.trim()) {
						case "caves" -> caves();
						case "lavaFall" -> lavaFall();
						case "deepCaves" -> deepCaves();
						case "fuzzEntities" -> fuzzEntities();
						case "fuzzBlocks" -> fuzzBlocks();
						case "lava" -> lava();
						case "ahead" -> ahead();
						case "lavaLake" -> lavaLake();
						case "teammates" -> teammates();
						case "groups" -> groups();
						case "leaks" -> leaks();
						case "farLook" -> farLook();
						case "upkeep" -> upkeep();
						case "play" -> play();
						case "performance" -> performance();
						default -> note("unknown part " + part);
					}
				}
				return;
			}
			// Setup: load the arena, build a stone wall between A and B.
			then(() -> {
				for (int cx = -8; cx <= 8; cx++) for (int cz = -8; cz <= 8; cz++) level.getChunk((o.getX() >> 4) + cx, (o.getZ() >> 4) + cz);
				fill(at(-40, 0, -40), at(40, 12, 40), Blocks.AIR.defaultBlockState());
				for (Entity e : level.getEntities((Entity) null, new AABB(at(-60, -5, -60).getCenter(), at(60, 30, 60).getCenter()), e -> !(e instanceof net.minecraft.world.entity.player.Player))) e.discard();
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.STONE.defaultBlockState());
				AntiEsp.config.hideDelayTicks = 20;
				AntiEsp.config.sameAirDistance = 0; // the walls in here don't go on forever
			});
			then(() -> {
				a = spy("SpyA", at(0, 0, 0), -90);
				b = spy("SpyB", at(20, 0, 0), 90);
				placedChest = at(20, 0, 3);
				roomChest = at(33, 1, -27);
				roomSpawner = at(34, 1, -26);
				openChest = at(-10, 0, 10);
				buriedBarrel = at(-12, -2, -12);
				for (Spy s : List.of(a, b)) {
					s.watch(placedChest);
					s.watch(roomChest);
				}
			});
			sleep(60);

			then(() -> {
				wallTicks = new com.google.gson.JsonArray();
				wallEvents = new com.google.gson.JsonArray();
				mark("Stone wall between A and B");
				check("Player behind a wall is never sent (A can't see B)", !a.known.contains(id(b)),
						"packets about B that A got: " + a.mentionsOf(id(b)).size());
				check("Not one packet mentions the hidden player", a.mentionsOf(id(b)).isEmpty(), describe(a.mentionsOf(id(b))) + " first sent " + a.addTrace.get(id(b)));
				check("Works both ways (B can't see A)", !b.known.contains(id(a)), "");
			});

			// Remove the wall: B must show up right away.
			then(() -> {
				mark("Wall removed");
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.AIR.defaultBlockState());
			});
			waitFor("Wall removed: B shows up fast", 0, 3, () -> a.known.contains(id(b)));
			// Build it again: B is hidden after the hide delay.
			then(() -> {
				mark("Stone wall back");
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.STONE.defaultBlockState());
			});
			waitFor("Wall back: B disappears after the hide delay", 12, 40, () -> !a.known.contains(id(b)));

			// Glass doesn't hide.
			then(() -> {
				mark("Glass wall");
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.GLASS.defaultBlockState());
			});
			waitFor("Glass wall: B is visible through glass", 0, 3, () -> a.known.contains(id(b)));
			then(() -> {
				mark("Leaves wall");
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.OAK_LEAVES.defaultBlockState());
			});
			sleep(30);
			then(() -> check("Leaves wall: B is visible through leaves", a.known.contains(id(b)), ""));
			then(() -> {
				mark("Stone again");
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.STONE.defaultBlockState());
			});
			waitFor("Stone again: B hidden", 12, 40, () -> !a.known.contains(id(b)));

			// Peeking past the end of the wall.
			then(() -> {
				mark("B walks past the wall's end");
				place(b, at(20, 0, 25), 90);
			});
			waitFor("B steps out past the wall's end: visible", 0, 4, () -> a.known.contains(id(b)));
			then(() -> {
				mark("B back behind the wall");
				place(b, at(20, 0, 0), 90);
			});
			waitFor("B steps back behind the wall: hidden", 12, 40, () -> !a.known.contains(id(b)));

			// Very close: always visible, even through a wall.
			then(() -> {
				mark("B 3 blocks away (small wall)");
				fill(at(2, 0, -2), at(2, 3, 2), Blocks.STONE.defaultBlockState());
				place(b, at(3, 0, 0), 90);
			});
			waitFor("B 3 blocks away behind a wall: shown (close range rule)", 0, 3, () -> a.known.contains(id(b)));
			then(() -> {
				mark("B back behind the big wall");
				place(b, at(20, 0, 0), 90);
				fill(at(2, 0, -2), at(2, 3, 2), Blocks.AIR.defaultBlockState());
			});
			waitFor("B back behind the big wall: hidden", 12, 40, () -> !a.known.contains(id(b)));

			// Block break progress from a hidden player.
			then(() -> {
				com.google.gson.JsonObject w = new com.google.gson.JsonObject();
				w.add("ticks", wallTicks);
				w.add("events", wallEvents);
				w.addProperty("hideDelay", AntiEsp.config.hideDelayTicks);
				Viz.save("wall_timeline", w);
				wallTicks = null;
				wallEvents = null;
				a.clearLog();
				level.destroyBlockProgress(id(b), at(19, -1, 0), 5);
			});
			sleep(2);
			then(() -> check("Hidden player's block breaking cracks aren't sent",
					a.all.stream().noneMatch(s -> s.packet() instanceof ClientboundBlockDestructionPacket), ""));

			// Sounds from a hidden player get blurred.
			then(() -> {
				a.clearLog();
				level.playSound(b.player, b.player.getX(), b.player.getY(), b.player.getZ(), SoundEvents.PLAYER_HURT, SoundSource.PLAYERS, 2.0F, 1.0F);
				level.playSound(null, b.player.getX() + 0.3, b.player.getY(), b.player.getZ() - 0.2, SoundEvents.ZOMBIE_AMBIENT, SoundSource.HOSTILE, 2.0F, 1.0F);
			});
			sleep(2);
			then(() -> {
				List<ClientboundSoundPacket> sounds = a.all.stream().map(Spy.Seen::packet)
						.filter(p -> p instanceof ClientboundSoundPacket).map(p -> (ClientboundSoundPacket) p).toList();
				boolean blurred = !sounds.isEmpty() && sounds.stream().allMatch(sp -> Math.abs(sp.getX() - b.player.getX()) > 0.2
						|| Math.abs(sp.getZ() - b.player.getZ()) > 0.2 || Math.abs(sp.getY() - b.player.getY()) > 0.2);
				check("Sounds from a hidden player are moved off their exact spot", blurred,
						sounds.size() + " sounds; " + sounds.stream().map(sp -> fmt(sp.getX(), sp.getY(), sp.getZ())).toList()
								+ " real " + fmt(b.player.getX(), b.player.getY(), b.player.getZ()));
			});

			// Chests: one placed behind the wall (block update path).
			then(() -> level.setBlock(placedChest, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL));
			sleep(3);
			then(() -> {
				BlockState seen = a.clientBlock(placedChest);
				check("Chest placed behind a wall is sent as something else", seen != null && !seen.is(Blocks.CHEST), "A sees " + seen);
				check("...and its block entity isn't sent", !a.clientHasBlockEntity(placedChest), "");
				BlockState seenB = b.clientBlock(placedChest);
				check("The player next to it sees the real chest", seenB != null && seenB.is(Blocks.CHEST), "B sees " + seenB);
				a.clearLog();
				level.blockEvent(placedChest, Blocks.CHEST, 1, 1);
			});
			sleep(2);
			then(() -> check("Chest open animation of a hidden chest isn't sent",
					a.all.stream().noneMatch(s -> s.packet() instanceof ClientboundBlockEventPacket), ""));

			// Chunk path: closed room with a chest and spawner, an open chest, a buried barrel; spy C joins after.
			then(() -> {
				fill(at(30, 0, -30), at(36, 6, -24), Blocks.STONE.defaultBlockState());
				fill(at(31, 1, -29), at(35, 5, -25), Blocks.AIR.defaultBlockState());
				level.setBlock(roomChest, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(roomSpawner, Blocks.SPAWNER.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(openChest, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(buriedBarrel, Blocks.BARREL.defaultBlockState(), Block.UPDATE_ALL);
			});
			sleep(3);
			then(() -> check("Chest built inside a closed room near A is hidden from A",
					a.clientBlock(roomChest) != null && !a.clientBlock(roomChest).is(Blocks.CHEST), "A sees " + a.clientBlock(roomChest)));
			then(() -> {
				c = new Spy(server, "SpyC");
				for (BlockPos p : List.of(roomChest, roomSpawner, openChest, buriedBarrel)) c.watch(p);
				c.join(level, o.getX() + 0.5, o.getY(), o.getZ() - 4.5, 180, 0);
				spies.add(c);
			});
			sleep(80);
			then(() -> {
				BlockState rc = c.clientBlock(roomChest), rs = c.clientBlock(roomSpawner), oc = c.clientBlock(openChest), bb = c.clientBlock(buriedBarrel);
				check("Chunk data: chest in a closed room is swapped out", rc != null && !rc.is(Blocks.CHEST), "C sees " + rc);
				check("Chunk data: its block entity is left out", !c.clientHasBlockEntity(roomChest), "");
				check("Chunk data: spawner in the room is swapped out", rs != null && !rs.is(Blocks.SPAWNER), "C sees " + rs);
				check("Chunk data: buried barrel is swapped out", bb != null && !bb.is(Blocks.BARREL), "C sees " + bb);
				check("Chunk data: chest in plain view is sent as normal", oc != null && oc.is(Blocks.CHEST) && c.clientHasBlockEntity(openChest), "C sees " + oc);
				// Open a doorway and walk up to it.
				fill(at(33, 1, -24), at(33, 2, -24), Blocks.AIR.defaultBlockState());
				c.moveTo(o.getX() + 33.5, o.getY(), o.getZ() - 15.5, 180, 0);
			});
			waitFor("Walking up to the doorway reveals the chest", 0, 6,
					() -> c.clientBlock(roomChest) != null && c.clientBlock(roomChest).is(Blocks.CHEST) && c.clientHasBlockEntity(roomChest));
			then(() -> {
				if (!(c.clientBlock(roomChest) != null && c.clientBlock(roomChest).is(Blocks.CHEST))) note("C sees " + c.clientBlock(roomChest) + " be=" + c.clientHasBlockEntity(roomChest));
			});

			// Health, armor and locator bar need B visible.
			then(() -> {
				a.clearLog();
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.AIR.defaultBlockState());
			});
			waitFor("B visible again", 0, 3, () -> a.known.contains(id(b)));
			then(() -> {
				a.clearLog();
				b.clearLog();
				b.player.setHealth(7.0F);
				ItemStack chest = new ItemStack(Items.DIAMOND_CHESTPLATE);
				chest.enchant(level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.PROTECTION), 4);
				chest.setDamageValue(200);
				b.player.setItemSlot(EquipmentSlot.CHEST, chest);
				level.destroyBlockProgress(id(b), at(19, -1, 0), 5);
				level.playSound(b.player, b.player.getX(), b.player.getY(), b.player.getZ(), SoundEvents.PLAYER_HURT, SoundSource.PLAYERS, 2.0F, 1.0F);
			});
			sleep(3);
			then(() -> {
				Float health = null;
				for (Spy.Seen s : a.mentionsOf(id(b))) {
					if (s.packet() instanceof ClientboundSetEntityDataPacket p) {
						for (SynchedEntityData.DataValue<?> dv : p.packedItems()) if (dv.id() == 9 && dv.value() instanceof Float f) health = f;
					}
				}
				check("Other players see B's health as full (health ESP gets nothing)", health != null && health == b.player.getMaxHealth(), "A got " + health);
				Float own = null;
				for (Spy.Seen s : b.mentionsOf(id(b))) {
					if (s.packet() instanceof ClientboundSetEntityDataPacket p) {
						for (SynchedEntityData.DataValue<?> dv : p.packedItems()) if (dv.id() == 9 && dv.value() instanceof Float f) own = f;
					}
				}
				check("B still sees its own real health", own != null && own == 7.0F, "B got " + own);
				ItemStack seen = null;
				for (Spy.Seen s : a.mentionsOf(id(b))) {
					if (s.packet() instanceof ClientboundSetEquipmentPacket p) {
						for (var slot : p.getSlots()) if (slot.getFirst() == EquipmentSlot.CHEST) seen = slot.getSecond();
					}
				}
				ItemEnchantments ench = seen == null ? null : seen.get(DataComponents.ENCHANTMENTS);
				check("Armor: no enchantments, no durability, glint kept",
						seen != null && seen.is(Items.DIAMOND_CHESTPLATE) && (ench == null || ench.isEmpty()) && !seen.isDamaged()
								&& Boolean.TRUE.equals(seen.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
						"A got " + (seen == null ? "nothing" : seen + " ench=" + ench + " dmg=" + seen.getDamageValue()));
				check("Visible player's block cracks are sent", a.all.stream().anyMatch(s -> s.packet() instanceof ClientboundBlockDestructionPacket), "");
				boolean exact = a.all.stream().map(Spy.Seen::packet).filter(p -> p instanceof ClientboundSoundPacket)
						.map(p -> (ClientboundSoundPacket) p).anyMatch(sp -> Math.abs(sp.getX() - b.player.getX()) < 0.2 && Math.abs(sp.getZ() - b.player.getZ()) < 0.2);
				check("Visible player's sounds are exact", exact, "");
			});

			// Locator bar.
			then(() -> {
				a.clearLog();
				fill(at(10, 0, -8), at(10, 8, 8), Blocks.STONE.defaultBlockState());
			});
			long[] hiddenAt = {Long.MAX_VALUE};
			waitFor("Wall again: B hidden", 12, 40, () -> {
				if (a.known.contains(id(b))) return false;
				hiddenAt[0] = server.getTickCount();
				return true;
			});
			then(() -> {
				place(b, at(21, 0, 1), 90);
				place(a, at(0, 0, 1), -90);
			});
			sleep(5);
			then(() -> {
				// The locator bar came in 1.21.6, there's nothing to check on 1.21.1.
				note("Locator bar: not in Minecraft 1.21.1, skipped");
			});

			caves();
			deepCaves();
			lava();
			ahead();
			lavaLake();
			lavaFall();
			teammates();
			groups();
			leaks();
			farLook();
			upkeep();
			play();
			fuzzEntities();
			fuzzBlocks();
			performance();
		}

		// ------------------------------------------------------------ caves (anti-freecam / anti-x-ray)

		BlockPos hill = at(-24, 0, -330);

		BlockPos h(int x, int y, int z) {
			return hill.offset(x, y, z);
		}

		void quickFill(BlockPos p1, BlockPos p2, BlockState s) {
			for (BlockPos p : BlockPos.betweenClosed(p1, p2)) level.setBlock(p, s, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
		}

		/**
		 * The ground truth for "nothing you can see is ever covered": every see-through block connected to the eye
		 * (through see-through blocks, within r), plus every block touching one of them.
		 */
		java.util.Set<BlockPos> realView(Vec3 eye, int r) {
			BlockPos start = BlockPos.containing(eye);
			java.util.Set<BlockPos> air = new java.util.HashSet<>();
			java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
			air.add(start);
			q.add(start);
			while (!q.isEmpty()) {
				BlockPos c = q.poll();
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					BlockPos n = c.relative(d);
					if (Math.abs(n.getX() - start.getX()) > r || Math.abs(n.getY() - start.getY()) > r || Math.abs(n.getZ() - start.getZ()) > r) continue;
					if (n.getY() < level.getMinBuildHeight() || air.contains(n) || level.getBlockState(n).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO)) continue;
					air.add(n);
					q.add(n);
				}
			}
			java.util.Set<BlockPos> out = new java.util.HashSet<>(air);
			for (BlockPos c : air) for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) out.add(c.relative(d));
			return out;
		}

		/**
		 * The ground truth for "everything you can see is real": hidden blocks clearly in sight from the eye (a line
		 * to the middle of an air block, or to the middle of a side of a solid block facing the eye, that doesn't
		 * graze any block on the way). Walks the see-through blocks around the eye (middles within r) to find them.
		 * Blocks everyone has for real are left out.
		 */
		java.util.Set<BlockPos> inSight(Vec3 eye, int r) {
			BlockPos start = BlockPos.containing(eye);
			java.util.Set<BlockPos> seen = new java.util.HashSet<>(), out = new java.util.HashSet<>();
			java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
			seen.add(start);
			q.add(start);
			while (!q.isEmpty()) {
				BlockPos c = q.poll();
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					BlockPos n = c.relative(d);
					if (Vec3.atCenterOf(n).distanceToSqr(eye) > (double) r * r) continue;
					if (n.getY() < level.getMinBuildHeight() || n.getY() > (level.getMaxBuildHeight() - 1) || !seen.add(n)) continue;
					boolean hid = dev.wardenworks.antiesp.core.Caves.hiddenAt(level, n);
					if (Truth.solid(level, n.getX(), n.getY(), n.getZ())) {
						if (hid && Truth.blockClearlyVisible(level, eye, n)) out.add(n);
						continue;
					}
					if (hid) {
						if (!Truth.pointClearlyVisible(level, eye, Vec3.atCenterOf(n))) continue;
						out.add(n);
					}
					q.add(n);
				}
			}
			return out;
		}

		/**
		 * The ground truth for "nothing you can't see is sent": hidden blocks in the box that the spy has for real
		 * (and that look different from fill) but that no eye position it had since `since` could see any part of.
		 * Chests and the like are left out (they have their own checks). `ok` remembers blocks already cleared.
		 */
		/** Blocks only a thin slice of was in sight (found by the finer look in unseen()): fine, but counted. */
		int slicesSeen;

		int unseen(Spy s, BlockPos lo, BlockPos hi, int since, java.util.Set<BlockPos> ok, List<String> ex) {
			return unseen(s, lo, hi, since, ok, ex, false);
		}

		/** digger: the spy digs, so blocks one ahead of what it could reach and see are fine too (see Caves.digStarted). */
		int unseen(Spy s, BlockPos lo, BlockPos hi, int since, java.util.Set<BlockPos> ok, List<String> ex, boolean digger) {
			int bad = 0;
			List<Vec3> eyes = s.eyes.subList(Math.min(since, s.eyes.size()), s.eyes.size());
			java.util.Map<BlockPos, Boolean> seenAir = new java.util.HashMap<>();
			// Lines go out as far as they can see (their view distance), so the truth has to look that far too.
			double far = dev.wardenworks.antiesp.core.Caves.sightRange(s.player) + 2, far2 = far * far;
			for (BlockPos p : BlockPos.betweenClosed(lo, hi)) {
				if (p.getY() < level.getMinBuildHeight() || p.getY() > (level.getMaxBuildHeight() - 1)) continue;
				BlockState real = level.getBlockState(p);
				if (real == dev.wardenworks.antiesp.core.Caves.fill(level, p.getY()) || dev.wardenworks.antiesp.core.Rules.hideableBlock(real)) continue;
				if (s.clientBlock(p) != real || !dev.wardenworks.antiesp.core.Caves.hiddenAt(level, p)) continue;
				BlockPos q = p.immutable();
				if (ok.contains(q)) continue;
				boolean seenIt = false;
				for (int i = eyes.size() - 1; i >= 0 && !seenIt; i--) {
					Vec3 e = eyes.get(i);
					if (e.distanceToSqr(Vec3.atCenterOf(q)) > far2) continue;
					seenIt = Truth.anyPartVisible(level, e, q);
				}
				if (seenIt || inMargin(q, eyes, seenAir) || (digger && oneAhead(q, eyes)) || lavaClose(s, q)) {
					ok.add(q);
					continue;
				}
				// The 5x5x5 points can miss a thin slice that's in sight: look again with 17x17x17 before calling it a leak.
				Vec3 sliceEye = null;
				for (int i = eyes.size() - 1; i >= 0 && sliceEye == null; i--) {
					Vec3 e = eyes.get(i);
					if (e.distanceToSqr(Vec3.atCenterOf(q)) <= far2 && Truth.slicesVisible(level, e, q)) sliceEye = e;
				}
				if (sliceEye != null) {
					ok.add(q);
					slicesSeen++;
					continue;
				}
				bad++;
				if (ex.size() < 4) ex.add(q.toShortString() + " " + Viz.id(real) + " (" + s.name + " at " + BlockPos.containing(s.player.getEyePosition()).toShortString() + ")");
			}
			return bad;
		}

		/**
		 * The margin (config caveSightMargin): close by, blocks touching air in sight may be sent too, and so may air up
		 * to `margin` blocks past it, with its walls. True when this block is within that of air some eye could see.
		 */
		boolean inMargin(BlockPos q, List<Vec3> eyes, java.util.Map<BlockPos, Boolean> seenAir) {
			int M = AntiEsp.config.caveSightMargin;
			if (M <= 0) return false;
			java.util.Map<BlockPos, Integer> step = new java.util.HashMap<>();
			java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
			if (Truth.solid(level, q.getX(), q.getY(), q.getZ())) {
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					BlockPos n = q.relative(d);
					if (!Truth.solid(level, n.getX(), n.getY(), n.getZ()) && step.putIfAbsent(n, 0) == null) queue.add(n);
				}
			} else {
				step.put(q, 0);
				queue.add(q);
			}
			while (!queue.isEmpty()) {
				BlockPos c = queue.poll();
				int st = step.get(c);
				if (airSeen(c, eyes, seenAir)) return true;
				if (st >= M) continue;
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					BlockPos n = c.relative(d);
					if (Truth.solid(level, n.getX(), n.getY(), n.getZ()) || step.putIfAbsent(n, st + 1) != null) continue;
					queue.add(n);
				}
			}
			return false;
		}

		/** Within 6 blocks of where they were while touching lava: sent for real on purpose (see Caves.near). */
		boolean lavaClose(Spy s, BlockPos q) {
			for (BlockPos e : s.lavaEyes) if (e.distSqr(q) <= 6 * 6 + 6) return true;
			return false;
		}

		/** Touches a block some eye could see within reach (what breaking that block would show: sent one block ahead). */
		boolean oneAhead(BlockPos q, List<Vec3> eyes) {
			for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
				BlockPos n = q.relative(d);
				Vec3 mid = Vec3.atCenterOf(n);
				for (int i = eyes.size() - 1; i >= 0; i--) {
					Vec3 e = eyes.get(i);
					if (e.distanceToSqr(mid) <= 6.5 * 6.5 && Truth.anyPartVisible(level, e, n)) return true;
				}
			}
			return false;
		}

		/** Could some eye (close enough for the margin) see any part of this air block? Remembered per check. */
		boolean airSeen(BlockPos c, List<Vec3> eyes, java.util.Map<BlockPos, Boolean> seenAir) {
			Boolean known = seenAir.get(c);
			if (known != null) return known;
			boolean r = false;
			Vec3 mid = Vec3.atCenterOf(c);
			double range = dev.wardenworks.antiesp.core.Caves.marginRange() + 2;
			for (int i = eyes.size() - 1; i >= 0 && !r; i--) {
				Vec3 e = eyes.get(i);
				if (e.distanceToSqr(mid) > range * range) continue;
				r = Truth.cellVisibleExact(level, e, c);
			}
			seenAir.put(c, r);
			return r;
		}

		/** Blocks in `cells` where the spy's client doesn't have the real block. */
		int wrong(Spy s, Iterable<BlockPos> cells, List<String> examples) {
			int bad = 0;
			for (BlockPos p : cells) {
				if (p.getY() < level.getMinBuildHeight() || p.getY() > (level.getMaxBuildHeight() - 1)) continue;
				BlockState have = s.clientBlock(p);
				BlockState real = level.getBlockState(p);
				if (have == null || have == real) continue;
				// A chest the player can't see yet is allowed to be swapped (that's the other feature).
				if (dev.wardenworks.antiesp.core.AntiEsp.view(s.player).isBlockHidden(p)) continue;
				bad++;
				if (examples.size() < 4) examples.add(p.subtract(hill).toShortString() + " has " + Viz.id(have) + " real " + Viz.id(real));
			}
			return bad;
		}

		/** Blocks in `cells` the spy got for real instead of as fill. */
		int leaked(Spy s, Iterable<BlockPos> cells, List<String> examples) {
			int bad = 0;
			for (BlockPos p : cells) {
				BlockState have = s.clientBlock(p);
				BlockState fill = dev.wardenworks.antiesp.core.Caves.fill(level, p.getY());
				if (have == null) {
					bad++;
					if (examples.size() < 4) examples.add(p.subtract(hill).toShortString() + " chunk not sent");
					continue;
				}
				if (have == fill) continue;
				bad++;
				if (examples.size() < 4) examples.add(p.subtract(hill).toShortString() + " has " + Viz.id(have));
			}
			return bad;
		}

		List<BlockPos> box(BlockPos a, BlockPos b) {
			List<BlockPos> out = new ArrayList<>();
			for (BlockPos p : BlockPos.betweenClosed(a, b)) out.add(p.immutable());
			return out;
		}

		com.google.gson.JsonObject slice(Spy s, int y) {
			com.google.gson.JsonObject o = new com.google.gson.JsonObject();
			com.google.gson.JsonArray client = new com.google.gson.JsonArray(), real = new com.google.gson.JsonArray();
			for (int z = -6; z <= 53; z++) {
				StringBuilder cr = new StringBuilder(), rr = new StringBuilder();
				for (int x = -6; x <= 53; x++) {
					BlockPos p = h(x, y, z);
					cr.append(code(s.clientBlock(p), p));
					rr.append(code(level.getBlockState(p), p));
				}
				client.add(cr.toString());
				real.add(rr.toString());
			}
			o.add("client", client);
			o.add("real", real);
			o.addProperty("x", s.player.getX() - hill.getX());
			o.addProperty("z", s.player.getZ() - hill.getZ());
			o.addProperty("y", y);
			return o;
		}

		char code(@org.jspecify.annotations.Nullable BlockState st, BlockPos p) {
			if (st == null) return '?';
			if (st.isAir()) return '.';
			if (st == dev.wardenworks.antiesp.core.Caves.fill(level, p.getY()) && !level.getBlockState(p).is(st.getBlock())) return '#';
			if (st.is(Blocks.CHEST)) return 'C';
			if (st.is(Blocks.DIAMOND_ORE) || st.is(Blocks.DEEPSLATE_DIAMOND_ORE)) return 'D';
			if (st.is(Blocks.OAK_PLANKS)) return 'P';
			if (st.is(Blocks.GLOWSTONE)) return 'G';
			if (st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.DIRT)) return 'g';
			return 'S';
		}

		void caves() {
			BlockPos chest = h(20, 2, 20), glow = h(24, 6, 24);
			List<BlockPos> roomAir = new ArrayList<>(), tunnelDeep = new ArrayList<>(), pocket = new ArrayList<>(), ores = new ArrayList<>();
			Spy[] d = new Spy[1], e = new Spy[1], f = new Spy[1];
			com.google.gson.JsonObject viz = new com.google.gson.JsonObject();
			then(() -> {
				for (int cx = (hill.getX() - 48) >> 4; cx <= (hill.getX() + 64) >> 4; cx++) {
					for (int cz = (hill.getZ() - 48) >> 4; cz <= (hill.getZ() + 64) >> 4; cz++) level.getChunk(cx, cz);
				}
				// A stone hill (48 x 48, 32 high) on the flat ground.
				quickFill(h(0, 0, 0), h(47, 31, 47), Blocks.STONE.defaultBlockState());
				// A tunnel going into it from the west side, 2 high, 31 long.
				quickFill(h(0, 0, 10), h(30, 1, 10), Blocks.AIR.defaultBlockState());
				// A sealed air pocket 2 blocks from the tunnel, with diamonds in its walls.
				quickFill(h(25, 0, 13), h(27, 1, 14), Blocks.AIR.defaultBlockState());
				level.setBlock(h(28, 0, 13), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(), Block.UPDATE_ALL);
				// A sealed base: 9 x 9 room, planks floor, a chest, glowstone light.
				quickFill(h(18, 1, 18), h(26, 1, 26), Blocks.OAK_PLANKS.defaultBlockState());
				quickFill(h(18, 2, 18), h(26, 6, 26), Blocks.AIR.defaultBlockState());
				level.setBlock(chest, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(glow, Blocks.GLOWSTONE.defaultBlockState(), Block.UPDATE_ALL);
				// Diamonds buried in the stone.
				for (BlockPos p : List.of(h(40, 15, 40), h(10, 20, 30), h(35, 5, 8), h(12, 3, 38), h(30, 25, 20))) {
					level.setBlock(p, Blocks.DIAMOND_ORE.defaultBlockState(), Block.UPDATE_ALL);
					ores.add(p);
				}
				for (BlockPos p : BlockPos.betweenClosed(h(18, 2, 18), h(26, 6, 26))) if (level.getBlockState(p).isAir()) roomAir.add(p.immutable());
				tunnelDeep.addAll(box(h(11, 0, 10), h(30, 1, 10)));
				pocket.addAll(box(h(25, 0, 13), h(27, 1, 14)));
			});
			sleep(60); // let the light engine catch up
			then(() -> {
				d[0] = spy("SpyFar", h(-40, 0, 24), -90);
				e[0] = spy("SpyCaver", h(-6, 0, 10), -90);
				f[0] = spy("SpyAbove", h(22, 32, 22), 0);
				for (Spy s : List.of(d[0], e[0], f[0])) {
					for (int cx = hill.getX() >> 4; cx <= (hill.getX() + 47) >> 4; cx++) {
						for (int cz = hill.getZ() >> 4; cz <= (hill.getZ() + 47) >> 4; cz++) s.lightChunks.add(net.minecraft.world.level.ChunkPos.asLong(cx, cz));
					}
				}
			});
			sleep(60);
			then(() -> {
				Spy far = d[0], caver = e[0], above = f[0];
				List<String> ex = new ArrayList<>();
				int n = leaked(far, roomAir, ex);
				check("Freecam: a sealed base far away is sent as solid stone", n == 0, n + " of " + roomAir.size() + " air blocks sent " + ex);
				BlockState c = far.clientBlock(chest);
				check("Freecam: the chest in that base isn't sent at all", c != null && !c.is(Blocks.CHEST) && !far.clientHasBlockEntity(chest), "far player has " + c);
				ex.clear();
				n = leaked(far, ores, ex);
				check("X-ray: buried diamonds are sent as stone", n == 0, n + " of " + ores.size() + " " + ex);
				ex.clear();
				n = leaked(far, tunnelDeep, ex);
				check("Freecam: a tunnel's hidden part is covered for a player far away", n == 0, n + " of " + tunnelDeep.size() + " " + ex);
				int lightFar = far.clientBlockLight(glow.below()), lightRoom = far.clientBlockLight(h(22, 3, 22));
				check("Light: the base's glowstone light isn't in the light data", lightFar == 0 && lightRoom == 0,
						"light next to glowstone " + lightFar + ", room middle " + lightRoom + " (real " + level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, glow.below()) + ")");
				ex.clear();
				n = wrong(far, box(h(0, 0, 0), h(0, 31, 47)), ex) + wrong(far, box(h(0, 31, 0), h(47, 31, 47)), ex) + wrong(far, box(h(0, 0, 9), h(8, 1, 11)), ex);
				check("Far player: the outside of the hill and the tunnel mouth look normal", n == 0, n + " wrong " + ex);
				ex.clear();
				n = wrong(far, inSight(far.player.getEyePosition(), 20), ex);
				check("Far player: everything they can actually see is real", n == 0, n + " wrong " + ex);
				ex.clear();
				n = wrong(caver, inSight(caver.player.getEyePosition(), 24), ex);
				check("Standing at a cave entrance: everything you can see is real", n == 0, n + " wrong " + ex);
				ex.clear();
				n = wrong(caver, tunnelDeep, ex);
				check("Standing near a cave entrance shows the cave behind it", n == 0, n + " of " + tunnelDeep.size() + " still covered " + ex);
				if (n > 0) {
					for (int x = 9; x <= 13; x++) note("caver sight, tunnel x=" + x + ": " + dev.wardenworks.antiesp.core.Caves.debugSight(caver.player, h(x, 0, 10))
							+ " WHY " + dev.wardenworks.antiesp.core.Caves.why(caver.player, h(x, 0, 10)));
				}
				ex.clear();
				n = leaked(caver, pocket, ex);
				check("...but not a sealed pocket next to it", n == 0, n + " of " + pocket.size() + " " + ex);
				ex.clear();
				n = leaked(above, roomAir, ex);
				check("Freecam from right above: the base under you is still stone", n == 0, n + " of " + roomAir.size() + " " + ex);
				viz.add("far", slice(far, 0));
				viz.add("farRoom", slice(far, 2));
				viz.add("caverStart", slice(caver, 0));
				place(caver, h(26, 0, 10), -90);
			});
			waitFor("Walking deep into a tunnel: everything you can see is real", 0, 4, () -> {
				List<String> ex = new ArrayList<>();
				return wrong(e[0], inSight(e[0].player.getEyePosition(), 24), ex) == 0;
			});
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = wrong(e[0], inSight(e[0].player.getEyePosition(), 24), ex);
				if (n > 0) note("caver still has " + n + " wrong: " + ex);
				ex.clear();
				n = leaked(d[0], tunnelDeep, ex);
				check("Someone in the tunnel doesn't make it show for the far player", n == 0, n + " " + ex);
				viz.add("caverTunnel", slice(e[0], 0));
				d[0].clearLog();
				f[0].clearLog();
				// Dig sideways into the hidden pocket, the way a client does it.
				for (BlockPos p : List.of(h(26, 0, 11), h(26, 0, 12))) {
					e[0].player.gameMode.handleBlockBreakAction(p, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
							net.minecraft.core.Direction.NORTH, level.getMaxBuildHeight(), 0);
					level.destroyBlock(p, false, e[0].player);
				}
			});
			waitFor("Digging into a hidden pocket shows what you can see of it", 0, 4, () -> {
				List<String> ex = new ArrayList<>();
				return wrong(e[0], inSight(e[0].player.getEyePosition(), 24), ex) == 0;
			});
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = unseen(e[0], h(-6, -2, 0), h(47, 33, 47), 0, new java.util.HashSet<>(), ex);
				check("...and nothing you can't see (pocket corners, the diamond behind it, the rest of the hill)", n == 0, n + " " + ex);
			});
			then(() -> {
				int leaks = 0;
				List<String> what = new ArrayList<>();
				BlockPos lo = h(10, 0, 5), hi = h(40, 20, 40);
				for (Spy s : List.of(d[0], f[0])) {
					for (Spy.Seen seen : s.all) {
						BlockPos at = null;
						if (seen.packet() instanceof net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket p) at = p.getPos();
						else if (seen.packet() instanceof ClientboundBlockDestructionPacket p) at = p.getPos();
						else if (seen.packet() instanceof net.minecraft.network.protocol.game.ClientboundLevelEventPacket p) at = p.getPos();
						else if (seen.packet() instanceof ClientboundBlockEventPacket p) at = p.getPos();
						else if (seen.packet() instanceof net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket p) {
							BlockPos[] first = {null};
							p.runUpdates((pos, st) -> {
								if (first[0] == null && pos.getX() >= lo.getX() && pos.getX() <= hi.getX() && pos.getY() >= lo.getY() && pos.getY() <= hi.getY()
										&& pos.getZ() >= lo.getZ() && pos.getZ() <= hi.getZ()) first[0] = pos.immutable();
							});
							at = first[0];
						}
						if (at != null && at.getX() >= lo.getX() && at.getX() <= hi.getX() && at.getY() >= lo.getY() && at.getY() <= hi.getY()
								&& at.getZ() >= lo.getZ() && at.getZ() <= hi.getZ()) {
							leaks++;
							if (what.size() < 4) what.add(s.name + ":" + seen.packet().getClass().getSimpleName() + "@" + at.subtract(hill).toShortString());
						}
					}
				}
				check("Mining in a hidden tunnel: other players get no packet about it", leaks == 0, leaks + " " + what);
				List<String> ex = new ArrayList<>();
				int n = leaked(d[0], pocket, ex);
				check("...and the pocket stays stone for them", n == 0, n + " " + ex);
				viz.add("caverDug", slice(e[0], 0));
				// Teleport into the sealed base.
				place(e[0], h(22, 2, 22), 0);
			});
			waitFor("Teleported into a sealed base: everything you can see in the room is real", 0, 6, () -> {
				List<String> ex = new ArrayList<>();
				return wrong(e[0], inSight(e[0].player.getEyePosition(), 24), ex) == 0;
			});
			then(() -> {
				Spy caver = e[0];
				List<String> ex = new ArrayList<>();
				int n = wrong(caver, inSight(caver.player.getEyePosition(), 24), ex);
				if (n > 0) note("caver in room still has " + n + " wrong: " + ex);
				BlockState c = caver.clientBlock(chest);
				check("Inside the base: the chest is there", c != null && c.is(Blocks.CHEST) && caver.clientHasBlockEntity(chest), "caver has " + c);
				int light = caver.clientBlockLight(glow.below());
				check("Inside the base: the light is there too", light > 0, "light next to glowstone " + light);
				ex.clear();
				n = leaked(d[0], roomAir, ex);
				check("Someone in the base doesn't make it show for the far player", n == 0, n + " " + ex);
				viz.add("caverRoom", slice(caver, 2));
				viz.add("farRoomAfter", slice(d[0], 2));
				viz.addProperty("stats", dev.wardenworks.antiesp.core.AntiEsp.stats().get("Caves"));
				Viz.save("caves", viz);
				note("Caves: " + dev.wardenworks.antiesp.core.AntiEsp.stats().get("Caves"));
				// Creative is treated just like survival.
				d[0].player.setGameMode(net.minecraft.world.level.GameType.CREATIVE);
			});
			sleep(10);
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = leaked(d[0], roomAir, ex) + leaked(d[0], ores, ex);
				check("Creative sees the same as survival: the base and diamonds are still stone", n == 0, n + " " + ex);
				d[0].player.setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
			});
			waitFor("Spectator sees everything: the base, its chest and the player inside show up", 0, 40, () ->
					wrong(d[0], roomAir, new ArrayList<>()) == 0 && d[0].clientHasBlockEntity(chest) && d[0].known.contains(id(e[0])));
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = leaked(f[0], roomAir, ex) + leaked(f[0], ores, ex);
				check("Spectator only shows it to that player: the one above still gets stone", n == 0, n + " " + ex);
				d[0].player.setGameMode(net.minecraft.world.level.GameType.CREATIVE);
			});
			waitFor("Out of spectator: the base is stone again", 0, 30, () ->
					leaked(d[0], roomAir, new ArrayList<>()) == 0 && !d[0].clientHasBlockEntity(chest));
			waitFor("Out of spectator: the player inside is hidden again right away", 0, 5, () -> !d[0].known.contains(id(e[0])));
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = leaked(d[0], ores, ex) + leaked(d[0], tunnelDeep, ex) + leaked(d[0], pocket, ex);
				check("Out of spectator: diamonds, tunnel and pocket are stone again", n == 0, n + " " + ex);
				ex.clear();
				n = wrong(d[0], inSight(d[0].player.getEyePosition(), 20), ex);
				check("Out of spectator: everything you can actually see is still real", n == 0, n + " wrong " + ex);
				for (Spy s : List.of(d[0], e[0], f[0])) {
					s.leave();
					spies.remove(s);
				}
			});
		}

		// ------------------------------------------------------------ real world: normal terrain, dig to bedrock

		/**
		 * Runs instead of the arena tests with -Dwardenworks.selftest.mode=realworld (./gradlew runRealworld), in a normal
		 * world with a fixed seed. A spy in creative digs a 1x1 shaft from the surface down to bedrock at a few spots, the
		 * way players do, while another spy watches from 40 blocks away. Then spectator and back, and dying and respawning,
		 * deep down. Everything is checked against an independent line-of-sight check: nothing the spy couldn't have seen
		 * from where it was may be real on its side, and what's clearly in sight must be.
		 */
		void realWorld() {
			List<BlockPos> spots = new ArrayList<>();
			Spy[] mw = new Spy[2];
			int[] bad = new int[5]; // seen wrong, miner unseen, watcher unseen, checks, blocks dug
			List<String> exSeen = new ArrayList<>(), exMiner = new ArrayList<>(), exWatch = new ArrayList<>();
			java.util.Set<BlockPos> okMiner = new java.util.HashSet<>(), okWatch = new java.util.HashSet<>();
			long[] cost = new long[6]; // sight nanos at start, ticks at start, nanos, ticks, units at start, units
			com.google.gson.JsonObject viz = new com.google.gson.JsonObject();
			then(() -> {
				AntiEsp.config.hideDelayTicks = 20;
				AntiEsp.config.sameAirDistance = 0; // the walls in here don't go on forever
				AntiEsp.config.caveRevealGroup = 0; // strict checks below are for the sight itself
				// Land spots near spawn (skip water), at least 120 blocks apart, with the ground around them generated.
				BlockPos sp = level.getSharedSpawnPos();
				List<String> skipped = new ArrayList<>();
				for (String xz : System.getProperty("wardenworks.selftest.spots", "").split(";")) {
					String[] a = xz.trim().split(",");
					if (a.length != 2) continue;
					int x = Integer.parseInt(a[0].trim()), z = Integer.parseInt(a[1].trim());
					level.getChunk(x >> 4, z >> 4);
					spots.add(new BlockPos(x, level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z));
				}
				search:
				for (int ring = 0; ring <= 24; ring++) {
					for (int i = -ring; i <= ring; i++) {
						for (int[] t : new int[][] {{i, -ring}, {i, ring}, {-ring, i}, {ring, i}}) {
							if (spots.size() >= 3) break search;
							if (Math.abs(t[0]) != ring && Math.abs(t[1]) != ring) continue;
							int x = sp.getX() + t[0] * 40, z = sp.getZ() + t[1] * 40;
							boolean far = true;
							for (BlockPos q : spots) if (Math.abs(q.getX() - x) < 120 && Math.abs(q.getZ() - z) < 120) far = false;
							if (!far) continue;
							level.getChunk(x >> 4, z >> 4);
							int y = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
							BlockState under = level.getBlockState(new BlockPos(x, y - 1, z));
							if (!under.getFluidState().isEmpty() || !under.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO) || y < 50) {
								if (skipped.size() < 6) skipped.add(x + "," + z + "=" + Viz.id(under) + "@" + y);
								continue;
							}
							spots.add(new BlockPos(x, y, z));
						}
					}
				}
				for (BlockPos q : spots) {
					for (int cx = (q.getX() >> 4) - 4; cx <= (q.getX() >> 4) + 4; cx++) for (int cz = (q.getZ() >> 4) - 4; cz <= (q.getZ() >> 4) + 4; cz++) level.getChunk(cx, cz);
				}
				if (spots.isEmpty()) fail("Real world: no land to dig in", "skipped " + skipped);
				note("Skipped (water): " + skipped);
				note("Dig spots: " + spots);
			});
			sleep(20);
			then(() -> {
				BlockPos s0 = spots.get(0);
				mw[0] = spy("SpyMiner", s0, 0);
				mw[1] = spy("SpyWatcher", watchSpot(s0), 90);
				fly(mw[0]);
				fly(mw[1]);
			});
			sleep(80);
			for (int si = 0; si < 3; si++) {
				final int k = si;
				then(() -> {
					if (k >= spots.size()) return;
					BlockPos s = spots.get(k);
					place(mw[0], s, 0);
					place(mw[1], watchSpot(s), 90);
					mw[0].eyes.clear();
					mw[1].eyes.clear();
					okMiner.clear();
					okWatch.clear();
				});
				sleep(60);
				// Straight down, one block at a time, checking as it goes.
				int[] y = {Integer.MIN_VALUE};
				steps.add(age -> {
					if (k >= spots.size()) return true;
					BlockPos s = spots.get(k);
					if (y[0] == Integer.MIN_VALUE) {
						y[0] = s.getY();
						cost[0] = dev.wardenworks.antiesp.core.Caves.sightNanos();
						cost[1] = server.getTickCount();
						cost[4] = dev.wardenworks.antiesp.core.Caves.sightUnits();
					}
					if (age % 3 != 0) return false;
					BlockPos lo = new BlockPos(s.getX() - 24, level.getMinBuildHeight(), s.getZ() - 24), hi = new BlockPos(s.getX() + 24, s.getY() + 4, s.getZ() + 24);
					if (age % 12 == 0) {
						int w0 = bad[0];
						java.util.Set<BlockPos> sight = inSight(mw[0].player.getEyePosition(), CLOSE);
						bad[0] += wrong(mw[0], sight, new ArrayList<>());
						if (bad[0] > w0 && exSeen.size() < 4) {
							Vec3 eye = mw[0].player.getEyePosition();
							for (BlockPos q : sight) {
								if (mw[0].clientBlock(q) == level.getBlockState(q) || exSeen.size() >= 4) continue;
								exSeen.add(String.format(Locale.ROOT, "%s %s (d=%.1f from %s) WHY %s", q.toShortString(), Viz.id(level.getBlockState(q)),
										Math.sqrt(Vec3.atCenterOf(q).distanceToSqr(eye)), fmt(eye.x, eye.y, eye.z), dev.wardenworks.antiesp.core.Caves.why(mw[0].player, q)));
							}
						}
						bad[1] += unseen(mw[0], lo, hi, 0, okMiner, exMiner, true);
						bad[2] += unseen(mw[1], lo, hi, 0, okWatch, exWatch);
						bad[3]++;
					}
					if (y[0] <= level.getMinBuildHeight() + 6) {
						cost[2] += dev.wardenworks.antiesp.core.Caves.sightNanos() - cost[0];
						cost[3] += server.getTickCount() - cost[1];
						cost[5] += dev.wardenworks.antiesp.core.Caves.sightUnits() - cost[4];
						return true;
					}
					BlockPos below = new BlockPos(s.getX(), y[0] - 1, s.getZ());
					if (level.getBlockState(below).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO)) {
						dig(mw[0], below);
						bad[4]++;
					}
					y[0]--;
					place(mw[0], below, 0);
					return false;
				});
				sleep(10);
				waitFor("Real world, spot " + (k + 1) + ": down at bedrock, everything in sight is real (out to 40 blocks)", 0, 80,
						() -> k >= spots.size() || wrong(mw[0], inSight(mw[0].player.getEyePosition(), 40), new ArrayList<>()) == 0);
				then(() -> {
					if (k >= spots.size()) return;
					BlockPos s = spots.get(k);
					BlockPos lo = new BlockPos(s.getX() - 24, level.getMinBuildHeight(), s.getZ() - 24), hi = new BlockPos(s.getX() + 24, s.getY() + 4, s.getZ() + 24);
					bad[1] += unseen(mw[0], lo, hi, 0, okMiner, exMiner, true);
					bad[2] += unseen(mw[1], lo, hi, 0, okWatch, exWatch);
					if (k == 0) {
						viz.add("shaft", realSlice(mw[0], s));
						viz.add("shaftWatcher", realSlice(mw[1], s));
					}
				});
			}
			then(() -> {
				check("Real world: digging to bedrock, everything in sight close by is real every 4 blocks", bad[0] == 0,
						bad[0] + " wrong over " + bad[3] + " checks " + exSeen);
				check("Real world: digging to bedrock, nothing you can't see is sent (ores, caves, lava, other tunnels)", bad[1] == 0, bad[1] + " " + exMiner
						+ " (" + slicesSeen + " only a thin slice was in sight)");
				check("Real world: a player 40 blocks away gets none of the digging", bad[2] == 0, bad[2] + " " + exWatch);
				double ms = cost[3] == 0 ? 0 : cost[2] / 1e6 / cost[3];
				check("Real world: line of sight costs under 0.5 ms a tick for a player digging", ms < 0.5,
						String.format(Locale.ROOT, "%.3f ms a tick over %d ticks, %d blocks dug, %.0f work units a tick (digger %.0fk, watcher %.0fk in all)", ms, cost[3], bad[4],
								cost[5] / (double) Math.max(1, cost[3]), dev.wardenworks.antiesp.core.Caves.unitsOf(mw[0].player) / 1e3,
								dev.wardenworks.antiesp.core.Caves.unitsOf(mw[1].player) / 1e3));
				note("Caves: " + AntiEsp.stats().get("Caves"));
			});

			// How fast caves show up: teleported into a big cave in fresh ground, then flying through it at walking speed.
			BlockPos[] cave = new BlockPos[1];
			List<Vec3> route = new ArrayList<>();
			long[] bench = new long[18]; // nanos at start, ticks to all in sight, walk ticks, walk missing, walk ticks wrong, max wrong, nanos walk start
			then(() -> {
				BlockPos c0 = spots.get(0).offset(160, 0, 0);
				for (int cx = (c0.getX() >> 4) - 6; cx <= (c0.getX() >> 4) + 6; cx++) for (int cz = (c0.getZ() >> 4) - 6; cz <= (c0.getZ() >> 4) + 6; cz++) level.getChunk(cx, cz);
				int best = -1;
				for (int x = c0.getX() - 40; x <= c0.getX() + 40; x += 4) {
					for (int z = c0.getZ() - 40; z <= c0.getZ() + 40; z += 4) {
						for (int y = level.getMinBuildHeight() + 8; y <= 40; y += 3) {
							BlockPos p = new BlockPos(x, y, z);
							if (!roomy(p) || !dev.wardenworks.antiesp.core.Caves.hiddenAt(level, p)) continue;
							int n = 0;
							for (BlockPos q : BlockPos.betweenClosed(p.offset(-5, -3, -5), p.offset(5, 3, 5))) if (!Truth.solid(level, q.getX(), q.getY(), q.getZ())) n++;
							if (n > best) {
								best = n;
								cave[0] = p.immutable();
							}
						}
					}
				}
				if (cave[0] == null) {
					fail("Real world: no cave found for the speed test", "");
					return;
				}
				// The farthest roomy spot reachable within 40 blocks, and the way there.
				java.util.Map<BlockPos, BlockPos> from = new java.util.HashMap<>();
				java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
				from.put(cave[0], cave[0]);
				q.add(cave[0]);
				BlockPos far = cave[0];
				while (!q.isEmpty() && from.size() < 40000) {
					BlockPos c = q.poll();
					if (c.distSqr(cave[0]) > far.distSqr(cave[0])) far = c;
					for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
						BlockPos n = c.relative(d);
						if (from.containsKey(n) || n.distSqr(cave[0]) > 40 * 40 || !roomy(n)) continue;
						from.put(n, c);
						q.add(n);
					}
				}
				List<BlockPos> path = new ArrayList<>();
				for (BlockPos c = far; !c.equals(cave[0]); c = from.get(c)) path.add(0, c);
				path.add(0, cave[0]);
				for (int i = 0; i + 1 < path.size(); i++) {
					Vec3 a = Vec3.atBottomCenterOf(path.get(i)), b = Vec3.atBottomCenterOf(path.get(i + 1));
					for (int k = 0; k < 4; k++) route.add(a.lerp(b, k / 4.0));
				}
				note("Speed test cave at " + cave[0].toShortString() + " (" + best + " air around), route " + path.size() + " blocks");
				// First hover high above it, so the chunks are there (that's chunk loading, not what's measured).
				fly(mw[0]);
				int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, cave[0].getX(), cave[0].getZ());
				place(mw[0], new BlockPos(cave[0].getX(), top + 30, cave[0].getZ()), 0);
			});
			sleep(80);
			then(() -> {
				if (cave[0] == null) return;
				place(mw[0], cave[0], 0);
				bench[0] = dev.wardenworks.antiesp.core.Caves.sightNanos();
				bench[10] = dev.wardenworks.antiesp.core.Caves.sightUnits();
			});
			steps.add(age -> {
				if (cave[0] == null) return true;
				if (age == 0) return false;
				int n = wrong(mw[0], inSight(mw[0].player.getEyePosition(), 48), new ArrayList<>());
				if (n == 0 || age >= 200) {
					bench[1] = n == 0 ? age : 999;
					bench[2] = dev.wardenworks.antiesp.core.Caves.sightNanos() - bench[0];
					bench[11] = dev.wardenworks.antiesp.core.Caves.sightUnits() - bench[10];
					return true;
				}
				return false;
			});
			then(() -> {
				bench[6] = dev.wardenworks.antiesp.core.Caves.sightNanos();
				bench[12] = dev.wardenworks.antiesp.core.Caves.sightUnits();
			});
			steps.add(age -> {
				if (cave[0] == null || route.isEmpty()) return true;
				if (age > 0) {
					// What one look from here (last tick) got right: everything in sight close by.
					int n = wrong(mw[0], inSight(mw[0].player.getEyePosition(), CLOSE), new ArrayList<>());
					bench[3] += n;
					if (n > 0) bench[4]++;
					bench[5] = Math.max(bench[5], n);
					if (age % 4 == 0) {
						// And further out: what's in sight out to 48 blocks (the far look's part).
						int f = wrong(mw[0], inSight(mw[0].player.getEyePosition(), 48), new ArrayList<>());
						bench[14]++;
						bench[15] += f;
						if (f > 0) bench[16]++;
					}
				}
				if (age >= route.size()) {
					bench[7] = age;
					bench[8] = dev.wardenworks.antiesp.core.Caves.sightNanos() - bench[6];
					bench[13] = dev.wardenworks.antiesp.core.Caves.sightUnits() - bench[12];
					return true;
				}
				Vec3 at = route.get(age);
				mw[0].moveTo(at.x, at.y, at.z, 0, 0);
				return false;
			});
			then(() -> {
				if (cave[0] == null) return;
				note(String.format(Locale.ROOT, "Walking, out to 48 blocks: %d of %d checks had something in sight still stone, %.1f blocks on average",
						bench[16], bench[14], bench[15] / (double) Math.max(1, bench[14])));
				check("Real world speed: teleported into a big cave, everything in sight out to 48 blocks is real within 2 ticks", bench[1] <= 2,
						String.format(Locale.ROOT, "%d ticks, %.2f ms of sight work, %.0fk units", bench[1], bench[2] / 1e6, bench[11] / 1e3));
				check("Real world speed: flying through it, close by is right after one look almost every tick", bench[4] * 20 <= bench[7],
						String.format(Locale.ROOT, "%d of %d ticks had something in sight still stone (%d block-ticks, at most %d at once), %.3f ms a tick, %.0f units a tick",
								bench[4], bench[7], bench[3], bench[5], bench[8] / 1e6 / Math.max(1, bench[7]), bench[13] / (double) Math.max(1, bench[7])));
			});
			// Stops along that way through the cave: aim everywhere, then stand still.
			standAndAim(mw, () -> {
				List<Vec3> st = new ArrayList<>();
				for (int i = 1; i <= 8 && !route.isEmpty(); i++) st.add(route.get(Math.min(route.size() - 1, route.size() * i / 9)));
				return st;
			}, 8, "Real world");
			breakAround(mw, () -> {
				List<Vec3> st = new ArrayList<>();
				for (int i = 1; i <= 6 && !route.isEmpty(); i++) st.add(route.get(Math.min(route.size() - 1, route.size() * i / 7)));
				return st;
			}, 6, 20, "Real world");

			// Spectator deep down, then back to creative: what spectator showed must be hidden again.
			BlockPos[] deepAt = new BlockPos[1];
			List<BlockPos> pockets = new ArrayList<>();
			List<Entity> marks = new ArrayList<>();
			int[] since = new int[1];
			java.util.Set<BlockPos> okSpec = new java.util.HashSet<>();
			then(() -> {
				BlockPos s = spots.get(0);
				deepAt[0] = new BlockPos(s.getX(), level.getMinBuildHeight() + 6, s.getZ());
				place(mw[0], deepAt[0], 0);
				// Sealed pockets in the rock around: a chest, an armor stand, a chest minecart, a zombie that doesn't move.
				int[][] offs = {{14, 2, 3}, {-12, 4, -9}, {5, 8, -15}, {-6, 1, 13}};
				for (int i = 0; i < offs.length; i++) {
					BlockPos p = deepAt[0].offset(offs[i][0], offs[i][1], offs[i][2]);
					quickFill(p.offset(-2, -1, -2), p.offset(2, 3, 2), Blocks.DEEPSLATE.defaultBlockState());
					quickFill(p, p.above(), Blocks.AIR.defaultBlockState());
					pockets.add(p);
					Entity e = switch (i) {
						case 0 -> null;
						case 1 -> EntityType.ARMOR_STAND.create(level);
						case 2 -> EntityType.CHEST_MINECART.create(level);
						default -> EntityType.ZOMBIE.create(level);
					};
					if (i == 0) {
						level.setBlock(p, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
					} else if (e != null) {
						e.moveTo(p.getX() + 0.5, p.getY(), p.getZ() + 0.5, 0, 0);
						if (e instanceof net.minecraft.world.entity.Mob mob) {
							mob.setNoAi(true);
							mob.setPersistenceRequired();
						}
						e.setInvulnerable(true);
						level.addFreshEntity(e);
						marks.add(e);
					}
				}
			});
			sleep(40);
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = markersKnown(mw[0], pockets, marks, ex);
				check("Real world, deep down: chests and mobs sealed in the rock around aren't sent", n == 0, n + " " + ex);
				mw[0].player.setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
			});
			waitFor("Real world, spectator: the sealed chest and mobs show up", 0, 60, () -> markersKnown(mw[0], pockets, marks, new ArrayList<>()) == 1 + marks.size());
			// Fly through the rock to the pockets, like spectator does.
			for (int i = 0; i < 4; i++) {
				final int j = i;
				then(() -> place(mw[0], pockets.get(j).offset(0, 0, -3), 0));
				sleep(15);
			}
			then(() -> {
				place(mw[0], deepAt[0], 0);
				okSpec.clear();
				fly(mw[0]);
				since[0] = sinceNow(mw[0]);
			});
			waitFor("Real world, out of spectator: sealed mobs and minecarts are hidden again right away", 0, 5, () -> {
				int n = 0;
				for (Entity e : marks) if (mw[0].known.contains(e.getId())) n++;
				return n == 0;
			});
			waitFor("Real world, out of spectator: caves, ores and the chest are hidden again", 0, 60, () -> {
				BlockPos c = deepAt[0];
				return unseen(mw[0], c.offset(-30, -6, -30), c.offset(30, 30, 30), since[0], okSpec, new ArrayList<>()) == 0
						&& markersKnown(mw[0], pockets, marks, new ArrayList<>()) == 0;
			});
			// /antiesp off: everyone sees everything (like spectator), and /antiesp on hides it all again.
			then(() -> AntiEsp.paused = true);
			waitFor("Real world, /antiesp off: the sealed chest and mobs show up", 0, 60, () -> markersKnown(mw[0], pockets, marks, new ArrayList<>()) == 1 + marks.size());
			then(() -> {
				AntiEsp.paused = false;
				okSpec.clear();
				since[0] = sinceNow(mw[0]);
			});
			waitFor("Real world, /antiesp on: sealed mobs and minecarts are hidden again right away", 0, 5, () -> {
				int n = 0;
				for (Entity e : marks) if (mw[0].known.contains(e.getId())) n++;
				return n == 0;
			});
			waitFor("Real world, /antiesp on: caves, ores and the chest are hidden again", 0, 60, () -> {
				BlockPos c = deepAt[0];
				return unseen(mw[0], c.offset(-30, -6, -30), c.offset(30, 30, 30), since[0], okSpec, new ArrayList<>()) == 0
						&& markersKnown(mw[0], pockets, marks, new ArrayList<>()) == 0;
			});
			then(() -> {
				List<String> ex = new ArrayList<>();
				BlockPos c = deepAt[0];
				int n = unseen(mw[0], c.offset(-30, -6, -30), c.offset(30, 30, 30), since[0], okSpec, ex);
				if (n > 0) note("after spectator still " + n + " " + ex);
				// Now die down here (like falling out of the world) and press respawn.
				mw[0].die();
			});
			sleep(10);
			then(() -> {
				mw[0].respawn();
				since[0] = sinceNow(mw[0]);
				okSpec.clear();
			});
			sleep(80);
			then(() -> {
				List<String> ex = new ArrayList<>();
				BlockPos c = deepAt[0];
				// Respawned far up at spawn: nothing down here may be real unless it's in sight from up there.
				int n = unseen(mw[0], c.offset(-30, -6, -30), c.offset(30, 30, 30), since[0], okSpec, ex);
				n += markersKnown(mw[0], pockets, marks, ex);
				check("Real world, after dying and respawning: nothing hidden shows (caves, ores, chests, mobs)", n == 0, n + " " + ex);
				// Back down where they died.
				fly(mw[0]);
				place(mw[0], deepAt[0], 0);
			});
			sleep(60);
			then(() -> {
				List<String> ex = new ArrayList<>();
				BlockPos c = deepAt[0];
				int n = unseen(mw[0], c.offset(-30, -6, -30), c.offset(30, 30, 30), since[0], okSpec, ex);
				n += markersKnown(mw[0], pockets, marks, ex);
				check("Real world, back down after respawning: still only what you can see", n == 0, n + " " + ex);
				ex.clear();
				n = wrong(mw[0], inSight(mw[0].player.getEyePosition(), 40), ex);
				check("Real world, back down after respawning: everything in sight is real", n == 0, n + " " + ex);
			});
			// Flashes: a base built in the rock close by (all at once, like /fill) must never reach the client while out of
			// sight, not even for one packet, while the player flies around in the shaft and goes spectator and back.
			List<BlockPos> baseBlocks = new ArrayList<>();
			int[] flash = new int[6]; // bad packets, packets checked, window packets, longest window (ticks), exit tick, updates
			List<String> flashEx = new ArrayList<>();
			boolean[] specNow = {false};
			String[] phase = {"spectator and back"};
			then(() -> {
				fly(mw[0]);
				place(mw[0], deepAt[0], 0);
				BlockPos c = deepAt[0].offset(0, 9, 17);
				for (BlockPos p : BlockPos.betweenClosed(c.offset(-6, -4, -6), c.offset(6, 4, 6))) level.setBlock(p, Blocks.DEEPSLATE.defaultBlockState(), Block.UPDATE_ALL);
				for (BlockPos p : BlockPos.betweenClosed(c.offset(-4, -3, -4), c.offset(4, 3, 4))) level.setBlock(p, Blocks.OAK_PLANKS.defaultBlockState(), Block.UPDATE_ALL);
				for (BlockPos p : BlockPos.betweenClosed(c.offset(-3, -2, -3), c.offset(3, 2, 3))) level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(c.offset(-2, -2, -2), Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(c.offset(2, -2, -2), Blocks.FURNACE.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(c.offset(0, 2, 0), Blocks.GLOWSTONE.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(c.offset(0, -2, 2), Blocks.CRAFTING_TABLE.defaultBlockState(), Block.UPDATE_ALL);
				for (BlockPos p : BlockPos.betweenClosed(c.offset(-4, -3, -4), c.offset(4, 3, 4))) baseBlocks.add(p.immutable());
				mw[0].afterBlocks = sp -> {
					if (specNow[0]) return;
					int n = 0;
					BlockPos first = null;
					for (BlockPos p : baseBlocks) {
						BlockState have = sp.clientBlock(p);
						BlockState real = level.getBlockState(p);
						if (have == null || have == dev.wardenworks.antiesp.core.Caves.fill(level, p.getY())) continue;
						if (have == real || sp.clientHasBlockEntity(p)) {
							n++;
							if (first == null) first = p;
						}
					}
					flash[1]++;
					if (n == 0) return;
					int after = server.getTickCount() - flash[4];
					if (flash[4] != 0 && after <= 20) {
						flash[2]++;
						flash[3] = Math.max(flash[3], after);
					} else {
						flash[0]++;
						if (flashEx.size() < 6) flashEx.add(phase[0] + ": " + n + " base blocks real at tick " + server.getTickCount() + ", first " + first.toShortString() + " eye "
								+ BlockPos.containing(sp.player.getEyePosition()).toShortString());
					}
				};
			});
			for (int cycle = 0; cycle < 3; cycle++) {
				final int cy = cycle;
				// Fly up the shaft and back down.
				steps.add(age -> {
					if (age > 40) return true;
					int k = age <= 20 ? age : 40 - age;
					place(mw[0], deepAt[0].above(k), cy * 90);
					return false;
				});
				// Change things in the base now and then (a furnace lighting up, a block swapped), like a working base.
				then(() -> {
					BlockPos c = deepAt[0].offset(0, 9, 17);
					level.setBlock(c.offset(2, -2, -2), Blocks.FURNACE.defaultBlockState().setValue(net.minecraft.world.level.block.FurnaceBlock.LIT, cy % 2 == 0), Block.UPDATE_ALL);
					level.setBlock(c.offset(0, -2, 0), cy % 2 == 0 ? Blocks.TORCH.defaultBlockState() : Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
					flash[5] += 2;
				});
				then(() -> {
					specNow[0] = true;
					mw[0].player.setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
				});
				sleep(5 + cycle * 10);
				then(() -> {
					fly(mw[0]);
					flash[4] = server.getTickCount();
					specNow[0] = false;
				});
				sleep(20);
			}
			// Flying far away (the chunks are dropped) and back at speed, then down the shaft: the base's chunks come fresh.
			then(() -> {
				phase[0] = "far away and back";
				flash[4] = 0;
			});
			steps.add(age -> {
				if (age > 60) return true;
				mw[0].moveTo(deepAt[0].getX() + 0.5 + age * 6, 150, deepAt[0].getZ() + 0.5, -90, 0);
				return false;
			});
			sleep(40);
			steps.add(age -> {
				int back = 360 - age * 2, down = 150 - deepAt[0].getY();
				if (back > 0) mw[0].moveTo(deepAt[0].getX() + 0.5 + back, 150, deepAt[0].getZ() + 0.5, 90, 0);
				else if (-back <= down) mw[0].moveTo(deepAt[0].getX() + 0.5, 150 + back, deepAt[0].getZ() + 0.5, 0, 0);
				else return true;
				return false;
			});
			sleep(20);
			// Someone digs a tunnel towards the base (stops 3 blocks short), in sight of the player in the shaft.
			then(() -> phase[0] = "tunnel dug towards it");
			steps.add(age -> {
				if (age == 0) place(mw[0], deepAt[0].above(8), 0);
				if (age % 4 != 0) return false;
				int z = age / 4 + 1;
				if (z > 9) return true;
				for (int dy = 8; dy <= 9; dy++) level.setBlock(deepAt[0].offset(0, dy, z), Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
				return false;
			});
			sleep(20);
			// An explosion in the rock on the far side of the base, out of sight.
			then(() -> {
				phase[0] = "explosion next to it";
				BlockPos c = deepAt[0].offset(0, 9, 17);
				level.explode(null, c.getX() + 0.5, c.getY() + 0.5, c.getZ() + 13.5, 4f, net.minecraft.world.level.Level.ExplosionInteraction.TNT);
			});
			sleep(30);
			// Teleported away (out of view distance) and straight back.
			then(() -> {
				phase[0] = "teleport away and back";
				place(mw[0], deepAt[0].offset(300, 0, 0), 0);
			});
			sleep(60);
			then(() -> place(mw[0], deepAt[0].above(8), 0));
			sleep(60);
			then(() -> {
				mw[0].afterBlocks = null;
				check("Real world: a base close by never flashes up, not even for one packet (flying around, building, spectator and back, far away and back, digging and explosions next to it)",
						flash[0] == 0, flash[0] + " of " + flash[1] + " packets " + flashEx);
				check("Real world: after spectator, the base is gone again within 2 ticks", flash[3] <= 2,
						"still there " + flash[3] + " ticks after (" + flash[2] + " packets)");
			});
			then(() -> {
				viz.addProperty("stats", AntiEsp.stats().get("Caves"));
				Viz.save("realworld", viz);
				for (Entity e : marks) e.discard();
				for (Spy s : List.of(mw[0], mw[1])) {
					s.leave();
					spies.remove(s);
				}
			});
		}

		/** Index into the spy's eye positions from where it is now on (for "seen since"). */
		int sinceNow(Spy s) {
			s.noteEye();
			return Math.max(0, s.eyes.size() - 1);
		}

		/** Feet and head fit: both see-through, no lava. */
		boolean roomy(BlockPos p) {
			return p.getY() > level.getMinBuildHeight() + 5 && !Truth.solid(level, p.getX(), p.getY(), p.getZ()) && !Truth.solid(level, p.getX(), p.getY() + 1, p.getZ());
		}

		/** Creative and flying: stays where it's put. */
		void fly(Spy s) {
			s.player.setGameMode(net.minecraft.world.level.GameType.CREATIVE);
			s.player.getAbilities().flying = true;
			s.player.onUpdateAbilities();
		}

		BlockPos watchSpot(BlockPos s) {
			int x = s.getX() + 40, z = s.getZ();
			int y = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
			return new BlockPos(x, y, z);
		}

		/** How many of the sealed markers the spy knows about: the chest (block or its data) and the entities. */
		int markersKnown(Spy s, List<BlockPos> pockets, List<Entity> marks, List<String> ex) {
			int n = 0;
			BlockPos chest = pockets.get(0);
			BlockState c = s.clientBlock(chest);
			if ((c != null && c.is(Blocks.CHEST)) || s.clientHasBlockEntity(chest)) {
				n++;
				if (ex.size() < 4) ex.add("chest " + chest.toShortString());
			}
			for (Entity e : marks) {
				if (!s.known.contains(e.getId())) continue;
				n++;
				if (ex.size() < 4) ex.add(e.getType().toShortString() + " " + e.blockPosition().toShortString());
			}
			return n;
		}

		/** Side view through a dig spot, from just above the ground to bedrock (rows top to bottom, columns along z). */
		com.google.gson.JsonObject realSlice(Spy s, BlockPos spot) {
			com.google.gson.JsonObject o = new com.google.gson.JsonObject();
			com.google.gson.JsonArray client = new com.google.gson.JsonArray(), real = new com.google.gson.JsonArray();
			for (int y = spot.getY() + 6; y >= level.getMinBuildHeight(); y--) {
				StringBuilder cr = new StringBuilder(), rr = new StringBuilder();
				for (int z = -32; z <= 32; z++) {
					BlockPos p = new BlockPos(spot.getX(), y, spot.getZ() + z);
					cr.append(realCode(s.clientBlock(p), p));
					rr.append(realCode(level.getBlockState(p), p));
				}
				client.add(cr.toString());
				real.add(rr.toString());
			}
			o.add("client", client);
			o.add("real", real);
			o.addProperty("top", spot.getY() + 6);
			return o;
		}

		char realCode(@org.jspecify.annotations.Nullable BlockState st, BlockPos p) {
			if (st == null) return '?';
			if (st.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) return 'L';
			if (st.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) return 'W';
			if (!st.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO)) return '.';
			if (st == dev.wardenworks.antiesp.core.Caves.fill(level, p.getY())) return dev.wardenworks.antiesp.core.Caves.hiddenAt(level, p) ? '#' : (p.getY() < 0 ? 'd' : 'S');
			String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
			if (id.endsWith("_ore")) return 'O';
			if (id.equals("bedrock")) return 'B';
			if (id.contains("dirt") || id.contains("grass") || id.contains("sand") || id.contains("gravel")) return 'g';
			return p.getY() < 0 ? 'd' : 'S';
		}

		// ------------------------------------------------------------ deep caves: digging down into deepslate

		BlockPos deep = at(-24, 0, -440);
		/** How far "everything in sight is real" is checked right after each move (the close look's reach). */
		static final int CLOSE = 15; // the close look reaches 16 blocks; 15 leaves room for where it started

		BlockPos g(int x, int y, int z) {
			return deep.offset(x, y, z);
		}

		/** See-through blocks connected to `start` inside the box, plus every block touching one of them. */
		java.util.Set<BlockPos> viewIn(BlockPos start, BlockPos min, BlockPos max, boolean withWalls) {
			java.util.Set<BlockPos> air = new java.util.HashSet<>();
			java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
			air.add(start);
			q.add(start);
			while (!q.isEmpty()) {
				BlockPos c = q.poll();
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					BlockPos n = c.relative(d);
					if (n.getX() < min.getX() || n.getY() < min.getY() || n.getZ() < min.getZ() || n.getX() > max.getX() || n.getY() > max.getY() || n.getZ() > max.getZ()) continue;
					if (air.contains(n) || level.getBlockState(n).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO)) continue;
					air.add(n);
					q.add(n);
				}
			}
			if (!withWalls) return air;
			java.util.Set<BlockPos> out = new java.util.HashSet<>(air);
			for (BlockPos c : air) for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) out.add(c.relative(d));
			return out;
		}

		void carve(double cx, double cy, double cz, double r) {
			for (int x = (int) Math.floor(cx - r); x <= cx + r; x++) {
				for (int y = (int) Math.floor(cy - r); y <= cy + r; y++) {
					for (int z = (int) Math.floor(cz - r); z <= cz + r; z++) {
						if (x < 10 || x > 37 || y < 2 || y > 22 || z < 10 || z > 37) continue;
						double dx = x + 0.5 - cx, dy = y + 0.5 - cy, dz = z + 0.5 - cz;
						if (dx * dx + dy * dy + dz * dz <= r * r) level.setBlock(g(x, y, z), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
					}
				}
			}
		}

		// ------------------------------------------------------------ aiming and standing still

		/**
		 * Aims the way a client does: along `dir` from the eye, through the spy's own copy of the world, the first block
		 * whose shape the line goes into (within reach). Null if none.
		 */
		@org.jspecify.annotations.Nullable BlockPos aimAt(Spy s, Vec3 eye, Vec3 dir, double reach) {
			BlockPos[] hit = aimHit(s, eye, dir, reach);
			return hit == null ? null : hit[0];
		}

		/** Like aimAt, plus the block the line was in just before (so the side it hit). */
		BlockPos @org.jspecify.annotations.Nullable [] aimHit(Spy s, Vec3 eye, Vec3 dir, double reach) {
			BlockPos last = null, before = BlockPos.containing(eye);
			for (double t = 0; t <= reach; t += 0.01) {
				Vec3 p = eye.add(dir.scale(t));
				BlockPos b = BlockPos.containing(p);
				BlockState st = s.clientBlock(b);
				if (st == null) return null;
				if (st.isAir()) {
					if (!b.equals(last)) before = last == null ? before : last;
					last = b;
					continue;
				}
				if (b.equals(last)) continue;
				var shape = st.getShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, b);
				double lx = p.x - b.getX(), ly = p.y - b.getY(), lz = p.z - b.getZ();
				for (net.minecraft.world.phys.AABB box : shape.toAabbs()) {
					if (lx >= box.minX && lx <= box.maxX && ly >= box.minY && ly <= box.maxY && lz >= box.minZ && lz <= box.maxZ) {
						return new BlockPos[] {b.immutable(), last == null ? before : last};
					}
				}
				if (!b.equals(last)) before = last == null ? before : last;
				last = b;
			}
			return null;
		}

		/**
		 * At each stop, breaks the hidden blocks it can aim at that are seen most edge-on (a sliver of them in sight),
		 * one a tick like fast mining, the way a client does: start, then the server breaks it. Afterwards every broken
		 * block must be gone on the spy's side too (not put back), and nothing in sight close by may be stone.
		 */
		void breakAround(Spy[] who, java.util.function.Supplier<List<Vec3>> stops, int count, int perStop, String where) {
			int[] r = new int[7]; // stops, broken, came back, wrong in sight after, edge-on (under 20 degrees), partly seen stone right after, breaks with any
			List<String> exBack = new ArrayList<>(), exSight = new ArrayList<>(), exNow = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				final int ii = i;
				java.util.ArrayDeque<Object[]> todo = new java.util.ArrayDeque<>();
				List<BlockPos> broken = new ArrayList<>();
				then(() -> {
					List<Vec3> st = stops.get();
					if (ii >= st.size()) return;
					Vec3 at = st.get(ii);
					who[0].moveTo(at.x, at.y, at.z, (ii * 71) % 360, 0);
				});
				sleep(3);
				then(() -> {
					if (ii >= stops.get().size()) return;
					r[0]++;
					Spy sp = who[0];
					Vec3 eye = sp.player.getEyePosition();
					double reach = 4.5;
					java.util.Map<BlockPos, Object[]> best = new java.util.HashMap<>();
					for (int pitch = -85; pitch <= 85; pitch += 5) {
						for (int yaw = 0; yaw < 360; yaw += 5) {
							Vec3 dir = Vec3.directionFromRotation(pitch, yaw);
							BlockPos[] hit = aimHit(sp, eye, dir, reach);
							if (hit == null || !dev.wardenworks.antiesp.core.Caves.hiddenAt(level, hit[0])) continue;
							if (!Truth.solid(level, hit[0].getX(), hit[0].getY(), hit[0].getZ())) continue;
							BlockPos n = hit[1].subtract(hit[0]);
							double dot = Math.abs(dir.x * n.getX() + dir.y * n.getY() + dir.z * n.getZ());
							Object[] old = best.get(hit[0]);
							if (old == null || dot < (double) old[2]) best.put(hit[0], new Object[] {hit[0], dir, dot});
						}
					}
					List<Object[]> all = new ArrayList<>(best.values());
					all.sort(java.util.Comparator.comparingDouble(o -> (double) o[2]));
					for (int k = 0; k < Math.min(perStop, all.size()); k++) todo.add(all.get(k));
				});
				steps.add(age -> {
					if (todo.isEmpty()) return true;
					Object[] t = todo.poll();
					Spy sp = who[0];
					var pl = sp.player;
					BlockPos target = (BlockPos) t[0];
					Vec3 eye = pl.getEyePosition();
					// Still the first block that way? (Earlier breaks may have opened it up.)
					if (!target.equals(aimAt(sp, eye, (Vec3) t[1], 4.5)) || level.getBlockState(target).isAir()) return todo.isEmpty();
					boolean creative = pl.isCreative();
					pl.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
					pl.getAbilities().mayfly = true;
					pl.getAbilities().flying = true;
					pl.onUpdateAbilities();
					net.minecraft.core.Direction face = net.minecraft.core.Direction.getNearest(eye.subtract(Vec3.atCenterOf(target)));
					pl.gameMode.handleBlockBreakAction(target, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, face, level.getMaxBuildHeight(), 0);
					if (pl.gameMode.destroyBlock(target)) sp.predictBreak(target);
					if (creative) fly(sp);
					broken.add(target);
					// Right after the break (before the tick ends): nothing even partly in sight close by is stone.
					int n = partlySeenFake(sp, 8, exNow);
					r[5] += n;
					if (n > 0) r[6]++;
					if ((double) t[2] < Math.sin(Math.toRadians(20))) r[4]++;
					return todo.isEmpty();
				});
				sleep(3);
				then(() -> {
					Spy sp = who[0];
					for (BlockPos b : broken) {
						r[1]++;
						if (sp.clientBlock(b) != level.getBlockState(b)) {
							r[2]++;
							if (exBack.size() < 4) exBack.add(b.toShortString() + " has " + Viz.id(sp.clientBlock(b)) + " WHY " + dev.wardenworks.antiesp.core.Caves.why(sp.player, b));
						}
					}
					r[3] += wrong(sp, inSight(sp.player.getEyePosition(), CLOSE), exSight);
				});
			}
			then(() -> {
				check(where + ": breaking blocks you see edge-on (one a tick, from every angle), none comes back", r[2] == 0,
						String.format(Locale.ROOT, "%d came back of %d broken (%d under 20 degrees), %d stops %s", r[2], r[1], r[4], r[0], exBack));
				check(where + ": ...and right after, everything in sight close by is real", r[3] == 0, r[3] + " " + exSight);
				check(where + ": ...and the moment each breaks, nothing even partly in sight within 8 blocks is stone", r[5] == 0,
						r[5] + " blocks after " + r[6] + " of " + r[1] + " breaks " + exNow);
			});
		}

		/**
		 * Aims in every direction (every 10 degrees, full survival reach) and, at every block aimed at that the spy has
		 * as something it isn't (fill), starts breaking it the way a client does. Right after, the spy must have the real
		 * block, or it would mine stone that isn't there. Returns {blocks aimed at, of them fake, still fake after}.
		 */
		int[] aimAll(Spy s, List<String> ex) {
			var pl = s.player;
			boolean creative = pl.isCreative();
			pl.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
			pl.getAbilities().mayfly = true;
			pl.getAbilities().flying = true;
			pl.onUpdateAbilities();
			Vec3 eye = pl.getEyePosition();
			double reach = pl.blockInteractionRange();
			java.util.Set<BlockPos> targets = new java.util.LinkedHashSet<>();
			for (int pitch = -85; pitch <= 85; pitch += 10) {
				for (int yaw = 0; yaw < 360; yaw += 10) {
					BlockPos t = aimAt(s, eye, Vec3.directionFromRotation(pitch, yaw), reach);
					if (t != null) targets.add(t);
				}
			}
			int fakes = 0, stuck = 0;
			for (BlockPos t : targets) {
				BlockState have = s.clientBlock(t);
				if (have == null || have == level.getBlockState(t) || AntiEsp.view(pl).isBlockHidden(t)) continue;
				fakes++;
				pl.gameMode.handleBlockBreakAction(t, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
						net.minecraft.core.Direction.getNearest(eye.subtract(Vec3.atCenterOf(t))), level.getMaxBuildHeight(), 0);
				if (s.clientBlock(t) != level.getBlockState(t)) {
					stuck++;
					if (ex.size() < 4) ex.add(t.toShortString() + " has " + Viz.id(s.clientBlock(t)) + " real " + Viz.id(level.getBlockState(t)) + " from "
							+ fmt(eye.x, eye.y, eye.z) + " WHY " + dev.wardenworks.antiesp.core.Caves.why(pl, t));
				}
				pl.gameMode.handleBlockBreakAction(t, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
						net.minecraft.core.Direction.UP, level.getMaxBuildHeight(), 0);
			}
			if (creative) fly(s);
			return new int[] {targets.size(), fakes, stuck};
		}

		private static final double[] FINE = {0.05, 0.275, 0.5, 0.725, 0.95};

		/**
		 * Hidden blocks within r that the spy still has as fill although some part of them is in sight: any of 5x5x5
		 * points inside an air block, or 5x5 points on a side of a solid one, by exact lines that don't squeeze between
		 * two blocks at an edge. The finest check: what the fine look (standing still) must have found.
		 */
		int partlySeenFake(Spy s, int r, List<String> ex) {
			Vec3 eye = s.player.getEyePosition();
			BlockPos start = BlockPos.containing(eye);
			java.util.Set<BlockPos> air = new java.util.HashSet<>(), check = new java.util.HashSet<>();
			java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
			air.add(start);
			q.add(start);
			double r2 = (double) r * r;
			while (!q.isEmpty()) {
				BlockPos c = q.poll();
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					BlockPos n = c.relative(d);
					if (n.getY() < level.getMinBuildHeight() || n.getY() > (level.getMaxBuildHeight() - 1) || Vec3.atCenterOf(n).distanceToSqr(eye) > r2) continue;
					if (Truth.solid(level, n.getX(), n.getY(), n.getZ())) {
						check.add(n);
						continue;
					}
					if (air.add(n)) q.add(n);
				}
			}
			check.addAll(air);
			int bad = 0;
			for (BlockPos c : check) {
				BlockState have = s.clientBlock(c), real = level.getBlockState(c);
				if (have == null || have == real || !dev.wardenworks.antiesp.core.Caves.hiddenAt(level, c) || AntiEsp.view(s.player).isBlockHidden(c)) continue;
				boolean solid = Truth.solid(level, c.getX(), c.getY(), c.getZ());
				if (!(solid ? solidSeenStrict(eye, c) : airSeenStrict(eye, c))) continue;
				bad++;
				if (ex.size() < 4) ex.add(c.toShortString() + (solid ? " solid" : " air") + String.format(Locale.ROOT, " d=%.1f", Math.sqrt(Vec3.atCenterOf(c).distanceToSqr(eye)))
						+ " from " + fmt(eye.x, eye.y, eye.z) + " WHY " + dev.wardenworks.antiesp.core.Caves.why(s.player, c));
			}
			return bad;
		}

		boolean airSeenStrict(Vec3 eye, BlockPos c) {
			if (BlockPos.containing(eye).equals(c)) return true;
			for (double u : FINE) for (double v : FINE) for (double w : FINE) {
				if (Truth.exactClear(level, eye, new Vec3(c.getX() + u, c.getY() + v, c.getZ() + w), true)) return true;
			}
			return false;
		}

		boolean solidSeenStrict(Vec3 eye, BlockPos pos) {
			if (BlockPos.containing(eye).equals(pos)) return true;
			for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
				BlockPos n = pos.relative(d);
				if (Truth.solid(level, n.getX(), n.getY(), n.getZ())) continue;
				boolean posDir = d.getAxisDirection() == net.minecraft.core.Direction.AxisDirection.POSITIVE;
				double plane = posDir ? pos.get(d.getAxis()) + 1 : pos.get(d.getAxis());
				double e = d.getAxis().choose(eye.x, eye.y, eye.z);
				if (posDir ? e <= plane : e >= plane) continue;
				double w = posDir ? plane + 0.05 : plane - 0.05;
				for (double u : FINE) for (double v : FINE) {
					Vec3 p = switch (d.getAxis()) {
						case X -> new Vec3(w, pos.getY() + u, pos.getZ() + v);
						case Y -> new Vec3(pos.getX() + u, w, pos.getZ() + v);
						case Z -> new Vec3(pos.getX() + u, pos.getY() + v, w);
					};
					if (Truth.exactClear(level, eye, p, true)) return true;
				}
			}
			return false;
		}

		/**
		 * At each stop: one look, then aim everywhere and start breaking every fake block hit; then stand still for a
		 * second: nothing even partly in sight may still be stone, and aim everywhere again.
		 */
		void standAndAim(Spy[] who, java.util.function.Supplier<List<Vec3>> stops, int count, String where) {
			int[] r = new int[8]; // stops, aimed at, fake, stuck, partly seen still stone, fake after standing
			List<String> exStuck = new ArrayList<>(), exPartly = new ArrayList<>(), exNudge = new ArrayList<>();
			long[] fine = new long[2];
			then(() -> fine[0] = dev.wardenworks.antiesp.core.Caves.fineUnits());
			for (int i = 0; i < count; i++) {
				final int ii = i;
				then(() -> {
					List<Vec3> st = stops.get();
					if (ii >= st.size()) return;
					Vec3 at = st.get(ii);
					who[0].moveTo(at.x, at.y, at.z, (ii * 47) % 360, 0);
				});
				sleep(1);
				then(() -> {
					if (ii >= stops.get().size()) return;
					int[] a = aimAll(who[0], exStuck);
					r[0]++;
					r[1] += a[0];
					r[2] += a[1];
					r[3] += a[2];
				});
				sleep(20);
				then(() -> {
					if (ii >= stops.get().size()) return;
					r[4] += partlySeenFake(who[0], 23, exPartly);
					int[] a = aimAll(who[0], exStuck);
					r[1] += a[0];
					r[5] += a[1];
					r[3] += a[2];
				});
				// Shuffling a little (too little for a new close look), then standing still again.
				for (double[] d : new double[][]{{0.25, 0.25}, {-0.25, -0.25}, {0.25, -0.25}, {-0.25, 0.25}}) {
					boolean[] moved = {false};
					then(() -> {
						if (ii >= stops.get().size()) return;
						Vec3 at = stops.get().get(ii);
						net.minecraft.world.phys.AABB box = who[0].player.getBoundingBox();
						moved[0] = level.noCollision(who[0].player, box.move(at.x + d[0] - who[0].player.getX(), 0, at.z + d[1] - who[0].player.getZ()));
						if (moved[0]) who[0].moveTo(at.x + d[0], who[0].player.getY(), at.z + d[1], (ii * 47) % 360, 0);
					});
					sleep(8);
					then(() -> {
						if (!moved[0]) return;
						r[6]++;
						r[7] += partlySeenFake(who[0], 23, exNudge);
					});
				}
			}
			then(() -> {
				fine[1] = dev.wardenworks.antiesp.core.Caves.fineUnits() - fine[0];
				check(where + ": every block you can aim at (all directions, full reach) is real once you start breaking it", r[3] == 0,
						String.format(Locale.ROOT, "%d still fake of %d fake, %d aimed at, %d stops %s", r[3], r[2] + r[5], r[1], r[0], exStuck));
				check(where + ": standing still a second, nothing even partly in sight is stone (24 blocks, 125 lines a block)", r[4] == 0,
						String.format(Locale.ROOT, "%d still stone over %d stops, fine look %.0fk units %s", r[4], r[0], fine[1] / 1e3, exPartly));
				check(where + ": standing still again after a small shuffle, nothing even partly in sight is stone", r[7] == 0,
						r[7] + " still stone over " + r[6] + " shuffles " + exNudge);
			});
		}

		void dig(Spy s, BlockPos p) {
			s.player.gameMode.handleBlockBreakAction(p, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
					net.minecraft.core.Direction.UP, level.getMaxBuildHeight(), 0);
			// The game's own break (where a real client's break ends up), not just removing the block.
			if (!level.getBlockState(p).isAir() && !s.player.gameMode.destroyBlock(p)) level.destroyBlock(p, false, s.player);
		}

		/**
		 * Right after a break, before the tick ends: blocks in sight the spy doesn't have for real. The blocks just broken
		 * are left out (a real client already shows them broken, before the server says so).
		 */
		int wrongNow(Spy s, java.util.Set<BlockPos> broken, List<String> ex) {
			java.util.Set<BlockPos> sight = inSight(s.player.getEyePosition(), CLOSE);
			sight.removeAll(broken);
			return wrong(s, sight, ex);
		}

		/** Lava: swimming in a lava lake deep in the rock, and mining down into it from the cave above it. */
		void lava() {
			BlockPos base = at(400, 0, 400);
			BlockPos goldInLava = base.offset(12, 6, 15), floorOre = base.offset(12, 4, 12), wallOre = base.offset(9, 6, 12),
					farOre = base.offset(12, 6, 23), oreInLava = base.offset(18, 7, 18);
			Spy[] sw = new Spy[1], up = new Spy[1];
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 48) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 48) >> 4; cz++) level.getChunk(cx, cz);
				}
				// A sealed block of stone (30 x 20 x 30): a lava lake 10 x 4 x 10 inside, a cave on top of it with a stone ledge around.
				quickFill(base, base.offset(29, 19, 29), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(10, 5, 10), base.offset(19, 8, 19), Blocks.LAVA.defaultBlockState());
				quickFill(base.offset(8, 9, 8), base.offset(21, 11, 21), Blocks.AIR.defaultBlockState());
				for (BlockPos p : List.of(floorOre, wallOre, farOre, oreInLava)) level.setBlock(p, Blocks.DIAMOND_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				level.setBlock(goldInLava, Blocks.GOLD_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
			});
			sleep(5);
			then(() -> {
				sw[0] = spy("LavaSwimmer", base.offset(12, 6, 12), 0);
				up[0] = spy("LavaMiner", base.offset(20, 9, 20), 0); // on the ledge at the lake's corner
				for (Spy s : List.of(sw[0], up[0])) {
					s.player.getAbilities().invulnerable = true;
					s.player.onUpdateAbilities();
				}
			});
			// Wait for their chunks to arrive (a check before that would pass on nothing).
			steps.add(age -> age > 100 || (sw[0].clientBlock(base.offset(12, 6, 12)) != null && up[0].clientBlock(base.offset(20, 9, 20)) != null));
			waitFor("In lava: the lava and blocks you can reach around you are real (not stone)", 0, 10, () ->
					wrong(sw[0], ball(sw[0].player.getEyePosition(), 5.0), new ArrayList<>()) == 0);
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = wrong(sw[0], ball(sw[0].player.getEyePosition(), 5.0), ex);
				if (n > 0) note("swimmer still has " + n + " wrong: " + ex);
				BlockState g = sw[0].clientBlock(goldInLava), f = sw[0].clientBlock(floorOre), w = sw[0].clientBlock(wallOre);
				check("In lava: ore standing in the lava, in the floor and in the wall is real (so it can be mined)",
						g != null && g.is(Blocks.GOLD_ORE) && f != null && f.is(Blocks.DIAMOND_ORE) && w != null && w.is(Blocks.DIAMOND_ORE),
						"has " + g + ", " + f + ", " + w);
				ex.clear();
				n = leaked(sw[0], List.of(farOre), ex);
				check("In lava: a diamond 10 blocks away in the rock is still stone", n == 0, n + " " + ex);
				// From the ledge: they see the top of the lava. Mining down into it the way a client does.
				aim(up[0], base.offset(19, 7, 19));
			});
			waitFor("Above lava: a lava block under the top layer that you mine into is sent as lava", 0, 10, () -> {
				BlockState s = up[0].clientBlock(base.offset(19, 7, 19));
				return s != null && s.is(Blocks.LAVA);
			});
			then(() -> aim(up[0], base.offset(19, 6, 19)));
			waitFor("Above lava: and the one under that", 0, 10, () -> {
				BlockState s = up[0].clientBlock(base.offset(19, 6, 19));
				return s != null && s.is(Blocks.LAVA);
			});
			then(() -> aim(up[0], oreInLava));
			waitFor("Above lava: ore in the lava that you mine through the lava is real", 0, 10, () -> {
				BlockState s = up[0].clientBlock(oreInLava);
				return s != null && s.is(Blocks.DIAMOND_ORE);
			});
			then(() -> {
				List<String> ex = new ArrayList<>();
				int n = leaked(up[0], List.of(farOre, floorOre, wallOre, goldInLava), ex);
				check("Above lava: ores you didn't mine into stay stone", n == 0, n + " " + ex);
				check("Above lava: the miner on the ledge isn't in the lava (test setup)", !dev.wardenworks.antiesp.core.Caves.inLava(up[0].player), "" + up[0].player.position());
				for (Spy s : List.of(sw[0], up[0])) {
					s.leave();
					spies.remove(s);
				}
			});
		}

		/**
		 * Falling into lava: what's under the surface has to be real on the client before they're there, or they land on
		 * blocks that don't exist. With lag that's a lot earlier than when the server has them in the lava: the client is
		 * ahead of what the server knows, and what it sends takes a while. So this counts how much lag it can take.
		 */
		void lavaFall() {
			BlockPos base = at(400, 0, 800);
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 64) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 48) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(base, base.offset(47, 75, 29), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(6, 4, 6), base.offset(41, 17, 23), Blocks.LAVA.defaultBlockState());
				quickFill(base.offset(6, 18, 6), base.offset(41, 70, 23), Blocks.AIR.defaultBlockState());
				level.setBlock(base.offset(14, 14, 14), Blocks.DIAMOND_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
			});
			sleep(5);
			fall(base, "a 50 block fall", new Vec3(12.5, 68, 14.5), Vec3.ZERO, false, 10);
			fall(base, "a 5 block fall", new Vec3(24.5, 23, 14.5), Vec3.ZERO, false, 6);
			fall(base, "hopping in", new Vec3(24.5, 19.25, 9.5), new Vec3(0.2, 0, 0), false, 6);
			fall(base, "an elytra dive", new Vec3(8.5, 50, 18.5), new Vec3(1.1, -1.3, 0), true, 10);
		}

		void fall(BlockPos base, String how, Vec3 from, Vec3 speed, boolean glide, int ticksOfLag) {
			Spy[] sp = new Spy[1];
			List<Vec3> path = new ArrayList<>();
			java.util.Map<BlockPos, Integer> reached = new java.util.LinkedHashMap<>(), real = new java.util.HashMap<>();
			int[] lands = {-1}, leaks = new int[1], glided = new int[1];
			then(() -> {
				Vec3 p = Vec3.atLowerCornerOf(base).add(from), v = speed;
				for (int t = 0, in = 0; t < 120 && in < 14; t++) {
					path.add(p);
					// The way the game does it: move, then slow down (a lot in lava).
					Vec3 n = p.add(v);
					boolean lava = level.getBlockState(BlockPos.containing(n)).is(Blocks.LAVA) || level.getBlockState(BlockPos.containing(p)).is(Blocks.LAVA);
					for (double k = 0; k <= 1; k += 0.05) {
						Vec3 q = p.add(v.scale(k));
						for (int c = 0; c < 4; c++) {
							BlockPos b = BlockPos.containing(q.x + (c & 1) * 0.6 - 0.3, q.y, q.z + (c >> 1) * 0.6 - 0.3);
							if (level.getBlockState(b).is(Blocks.LAVA)) reached.putIfAbsent(b, t + 1);
						}
					}
					if (lava && lands[0] < 0) lands[0] = t + 1;
					if (lava) in++;
					v = lava ? new Vec3(v.x * 0.5, v.y * 0.5 - 0.02, v.z * 0.5) : glide ? v : new Vec3(v.x * 0.91, (v.y - 0.08) * 0.98, v.z * 0.91);
					p = n;
				}
				sp[0] = spy("Faller", BlockPos.containing(path.get(0)), 0);
				sp[0].player.getAbilities().invulnerable = true;
				sp[0].player.onUpdateAbilities();
				sp[0].player.setNoGravity(true); // it only goes where the path says
				sp[0].moveTo(path.get(0).x, path.get(0).y, path.get(0).z, 0, 60);
			});
			steps.add(age -> age > 100 || sp[0].clientBlock(BlockPos.containing(path.get(0))) != null);
			sleep(50); // up there for a while: the surface is real by then
			steps.add(age -> {
				for (BlockPos b : reached.keySet()) if (!real.containsKey(b) && sp[0].clientBlock(b) != null && sp[0].clientBlock(b).is(Blocks.LAVA)) real.put(b, age);
				if (age == lands[0] - 1) {
					// Not in it yet: only lava right where they come down.
					BlockPos at = BlockPos.containing(path.get(lands[0]));
					for (BlockPos b : BlockPos.betweenClosed(base.offset(6, 4, 6), base.offset(41, 16, 23))) {
						BlockState have = sp[0].clientBlock(b);
						if (have == null || level.getBlockState(b) != have) continue;
						if (have.is(Blocks.DIAMOND_ORE) || Math.abs(b.getZ() - at.getZ()) > 5 || b.getX() < at.getX() - 5 || b.getX() > at.getX() + 9) leaks[0]++;
					}
				}
				if (sp[0].player.isFallFlying()) glided[0]++;
				if (age >= path.size()) return true;
				if (glide && !sp[0].player.isFallFlying()) {
					sp[0].player.setItemSlot(net.minecraft.world.entity.EquipmentSlot.CHEST, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.ELYTRA));
					sp[0].player.setOnGround(false);
					sp[0].player.startFallFlying();
				}
				Vec3 q = path.get(age);
				sp[0].moveTo(q.x, q.y, q.z, 0, 60);
				return false;
			});
			then(() -> {
				int worst = 999;
				BlockPos where = null;
				for (var e : reached.entrySet()) {
					int margin = e.getValue() - real.getOrDefault(e.getKey(), 1000);
					if (margin < worst) {
						worst = margin;
						where = e.getKey();
					}
				}
				check("Into lava, " + how + ": all the lava they fall through is real in time, also with " + ticksOfLag * 50 + " ms ping", !reached.isEmpty() && worst >= ticksOfLag,
						(worst < -500 ? "never sent" : "good for " + worst * 50 + " ms") + ", " + reached.size() + " blocks, worst one " + (where == null ? "" : where.subtract(base).toShortString()) + ", in it after " + lands[0] + " ticks");
				if (glide) check("Into lava, " + how + ": it was really gliding (test setup)", glided[0] > lands[0] / 2, glided[0] + " ticks");
				check("Into lava, " + how + ": ore in the lava and lava further away isn't sent before that", leaks[0] == 0, leaks[0] + " sent");
				sp[0].leave();
				spies.remove(sp[0]);
			});
		}

		/**
		 * A big lava lake in a sealed cavern (88 x 88), with blocks standing in it and sticking out of it. Spies look at it
		 * from the shore, from up high and while walking along the shore: lava (and what's in it) that's in plain sight has
		 * to turn real within a tick or two, not stay stone.
		 */
		void lavaLake() {
			BlockPos base = at(400, 0, 560);
			final int W = 95, H = 34;
			List<BlockPos> top = new ArrayList<>();
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + W + 16) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + W + 16) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(base, base.offset(W, H, W), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(3, 8, 3), base.offset(W - 3, H - 3, W - 3), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(6, 5, 6), base.offset(W - 6, 7, W - 6), Blocks.LAVA.defaultBlockState());
				Random r = new Random(7);
				BlockState[] kinds = {Blocks.DEEPSLATE.defaultBlockState(), Blocks.MAGMA_BLOCK.defaultBlockState(), Blocks.GOLD_ORE.defaultBlockState(), Blocks.DIAMOND_ORE.defaultBlockState()};
				for (int i = 0; i < 80; i++) {
					BlockPos p = base.offset(8 + r.nextInt(W - 16), 7, 8 + r.nextInt(W - 16));
					level.setBlock(p, kinds[i % 4], Block.UPDATE_CLIENTS);
					if (i % 3 == 0) level.setBlock(p.above(), kinds[i % 4], Block.UPDATE_CLIENTS);
				}
				for (int x = 6; x <= W - 6; x++) {
					for (int z = 6; z <= W - 6; z++) {
						top.add(base.offset(x, 7, z));
						if (Truth.solid(level, base.getX() + x, base.getY() + 8, base.getZ() + z)) top.add(base.offset(x, 8, z));
					}
				}
			});
			sleep(5);
			lakeLook("shore", base.offset(4, 8, W / 2), -90, top, base.offset(W - 8, 7, W / 2));
			lakeLook("high up", base.offset(4, 20, 12), -60, top, base.offset(W - 8, 7, W - 8));
			lakeWalk(base, W, top);
		}

		/** Lake blocks in `top` clearly in sight from the eye (and, with a look, within that many degrees of it). */
		List<BlockPos> lakeSeen(Vec3 eye, List<BlockPos> top, Vec3 look) {
			return lakeSeen(eye, top, look, 40);
		}

		List<BlockPos> lakeSeen(Vec3 eye, List<BlockPos> top, Vec3 look, double degrees) {
			List<BlockPos> out = new ArrayList<>();
			for (BlockPos p : top) {
				if (!dev.wardenworks.antiesp.core.Caves.hiddenAt(level, p)) continue;
				Vec3 d = Vec3.atCenterOf(p).subtract(eye);
				if (look != null && d.normalize().dot(look) < Math.cos(Math.toRadians(degrees))) continue;
				if (Truth.blockClearlyVisible(level, eye, p)) out.add(p);
			}
			return out;
		}

		int lakeWrong(Spy s, List<BlockPos> cells, List<String> ex) {
			int n = 0;
			for (BlockPos p : cells) {
				BlockState have = s.clientBlock(p);
				if (have == level.getBlockState(p)) continue;
				n++;
				if (ex.size() < 3) ex.add(p.toShortString() + " has " + (have == null ? "nothing" : Viz.id(have)));
			}
			return n;
		}

		/** The lake's corner (lavaLake builds it at at(400, 0, 560)). */
		BlockPos base(BlockPos probe) {
			return at(400, 0, 560);
		}

		/** A spy appears at `feet`, looking along the yaw; counts lake blocks in sight it still has as stone after a few ticks. */
		void lakeLook(String where, BlockPos feet, float yaw, List<BlockPos> top, BlockPos probe) {
			Spy[] sp = new Spy[1];
			List<BlockPos> seen = new ArrayList<>(), ahead = new ArrayList<>(), cross = new ArrayList<>();
			int[] at = {-1};
			StringBuilder log = new StringBuilder();
			then(() -> {
				sp[0] = spy("Lake" + where.replace(" ", ""), feet, yaw);
				sp[0].player.getAbilities().invulnerable = true;
				sp[0].player.onUpdateAbilities();
			});
			steps.add(age -> {
				if (at[0] < 0) {
					if (sp[0].clientBlock(probe) == null && age < 100) return false;
					at[0] = age;
					// Worked out now: the cave map may only exist once a player is in the world.
					Vec3 eye = sp[0].player.getEyePosition();
					seen.addAll(lakeSeen(eye, top, null));
					ahead.addAll(lakeSeen(eye, top, sp[0].player.getLookAngle()));
					cross.addAll(lakeSeen(eye, top, sp[0].player.getLookAngle(), 10));
				}
				int t = age - at[0];
				if (t == 1 || t == 2 || t == 5 || t == 10 || t == 20 || t == 60) {
					int all = lakeWrong(sp[0], seen, new ArrayList<>()), front = lakeWrong(sp[0], ahead, new ArrayList<>());
					log.append(String.format(Locale.ROOT, " t%d: %d/%d in front, %d/%d all;", t, front, ahead.size(), all, seen.size()));
					if (t == 1) {
						int c = lakeWrong(sp[0], cross, new ArrayList<>());
						check("Lava lake from " + where + ": what's at your crosshair is real after a tick", c == 0, c + " of " + cross.size() + " still stone");
					}
					if (t == 10) {
						// Just got here, in a cave this big: a few ticks for all of it (what they look at is first, above).
						List<String> ex = new ArrayList<>();
						int n = lakeWrong(sp[0], seen, ex);
						check("Lava lake from " + where + ": everything in sight is real after 10 ticks", n == 0, n + " of " + seen.size() + " still stone " + ex);
					}
				}
				if (t < 60) return false;
				{
					List<String> ex = new ArrayList<>();
					int leak = unseen(sp[0], base(probe).offset(0, 0, 0), base(probe).offset(95, 34, 95), 0, new java.util.HashSet<>(), ex);
					check("Lava lake from " + where + ": nothing you can't see is sent", leak == 0, leak + " " + ex);
				}
				note("lake from " + where + " (still stone):" + log + " players online " + server.getPlayerList().getPlayerCount() + ", "
						+ dev.wardenworks.antiesp.core.Caves.debugSight(sp[0].player, probe).split(" ")[0]);
				int shownN = 0;
				for (BlockPos q : seen) {
					if (sp[0].clientBlock(q) == level.getBlockState(q)) continue;
					if (shownN++ < 2) note("  still stone " + q.subtract(feet).toShortString() + " " + dev.wardenworks.antiesp.core.Caves.why(sp[0].player, q));
				}
				note("Caves: " + AntiEsp.stats().get("Caves") + "; " + AntiEsp.stats().get("Time per tick"));
				sp[0].leave();
				spies.remove(sp[0]);
				return true;
			});
		}

		/** A spy walks along the shore (sprinting): what it saw 2 ticks ago must be real by now, and what's in front of it. */
		void lakeWalk(BlockPos base, int W, List<BlockPos> top) {
			Spy[] sp = new Spy[1];
			java.util.ArrayDeque<Object[]> due = new java.util.ArrayDeque<>(), late = new java.util.ArrayDeque<>();
			int[] worst = {0, 0, 0}, total = {0, 0, 0}, samples = {0};
			List<String> ex = new ArrayList<>();
			then(() -> {
				sp[0] = spy("LakeWalker", base.offset(4, 8, 8), -60);
				sp[0].player.getAbilities().invulnerable = true;
				sp[0].player.onUpdateAbilities();
			});
			steps.add(age -> age > 100 || sp[0].clientBlock(base.offset(W - 8, 7, W - 8)) != null);
			sleep(30); // what it sees from where it appeared is done (that's lakeLook's part)
			steps.add(age -> {
				double z = 8.5 + age * 0.28; // from where it is (it appeared in the middle of the block)
				float yaw = (float) (-90 + 40 * Math.sin(age * 0.05));
				if (z > W - 8) {
					note(String.format(Locale.ROOT, "lake walk: %d samples, still stone 2 ticks after being in sight: worst %d, total %d; 5 ticks after: worst %d, total %d; in front, now: worst %d, total %d %s",
							samples[0], worst[0], total[0], worst[2], total[2], worst[1], total[1], ex));
					check("Lava lake walk: next to nothing in sight is still stone 2 ticks later", total[0] <= 250, "total " + total[0] + ", worst " + worst[0] + " " + ex);
					check("Lava lake walk: next to nothing in sight is still stone 5 ticks later", total[2] <= 10, "total " + total[2] + ", worst " + worst[2]);
					List<String> lx = new ArrayList<>();
					int leak = unseen(sp[0], base, base.offset(W, 34, W), 0, new java.util.HashSet<>(), lx);
					check("Lava lake walk: nothing you can't see is sent", leak == 0, leak + " " + lx);
					note("Caves: " + AntiEsp.stats().get("Caves") + "; " + AntiEsp.stats().get("Time per tick"));
					sp[0].leave();
					spies.remove(sp[0]);
					return true;
				}
				sp[0].moveTo(base.getX() + 4.5, base.getY() + 8, base.getZ() + z, yaw, 0);
				Vec3 eye = sp[0].player.getEyePosition();
				if (age % 8 == 0) {
					due.add(new Object[] {age + 2, eye});
					late.add(new Object[] {age + 5, eye});
				}
				while (!late.isEmpty() && (int) late.peek()[0] <= age) {
					Vec3 le = (Vec3) late.poll()[1];
					List<BlockPos> ls = lakeSeen(le, top, null);
					int n = lakeWrong(sp[0], ls, new ArrayList<>());
					if (n > 0 && System.getProperty("wardenworks.selftest.only", "").contains("lavaLake")) {
						int shown = 0;
						for (BlockPos q : ls) if (sp[0].clientBlock(q) != level.getBlockState(q)) {
							String w = dev.wardenworks.antiesp.core.Caves.why(sp[0].player, q);
							if (w.contains("shown=true")) shown++;
							else if (shown == 0 && n > 0) {
								note("still stone " + q.subtract(base).toShortString() + " from " + le + " dist " + String.format(Locale.ROOT, "%.1f", Vec3.atCenterOf(q).distanceTo(le)) + ": " + w);
								n = -n;
								break;
							}
						}
						n = Math.abs(n);
						if (shown > 0) note(shown + " still stone though shown");
					}
					total[2] += n;
					worst[2] = Math.max(worst[2], n);
				}
				while (!due.isEmpty() && (int) due.peek()[0] <= age) {
					Vec3 e = (Vec3) due.poll()[1];
					int n = lakeWrong(sp[0], lakeSeen(e, top, null), ex);
					int f = lakeWrong(sp[0], lakeSeen(eye, top, sp[0].player.getLookAngle()), new ArrayList<>());
					samples[0]++;
					if (n > 20) note("lake walk: " + n + " still stone 2 ticks after, at step " + age + " z " + String.format(Locale.ROOT, "%.2f", e.z - base.getZ()));
					total[0] += n;
					worst[0] = Math.max(worst[0], n);
					total[1] += f;
					worst[1] = Math.max(worst[1], f);
				}
				return false;
			});
		}

		/**
		 * Teammates by playing together: a spy boxed in stone, a friend 8 blocks outside. Not shown, however long that takes;
		 * shown through the walls once they've been near each other in plain sight long enough; hidden again past teammateDistance, and when one hurts
		 * the other. A stranger who just arrived stays hidden.
		 */
		void teammates() {
			BlockPos base = at(400, 0, 640);
			Spy[] s = new Spy[3];
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 48) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 32) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(base, base.offset(40, 8, 16), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(3, 0, 3), base.offset(7, 4, 7), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(5, 1, 5), base.offset(5, 2, 5), Blocks.AIR.defaultBlockState());
				AntiEsp.config.teammateMinutes = 0.1; // 6 seconds, for the test
				AntiEsp.config.teammateDistance = 15;
				s[0] = spy("Boxed", base.offset(5, 1, 5), -90);
				s[1] = spy("Friend", base.offset(13, 1, 5), 90);
			});
			sleep(200);
			then(() -> {
				check("Teammates: someone waiting outside your box isn't shown, however long they wait", !s[0].known.contains(id(s[1]))
						&& !dev.wardenworks.antiesp.core.Teammates.mates(s[0].player, s[1].player), "");
				quickFill(base.offset(3, 0, 3), base.offset(7, 4, 7), Blocks.AIR.defaultBlockState());
				place(s[0], base.offset(5, 1, 5), -90);
			});
			waitFor("Teammates: a while together in plain sight makes you teammates", 60, 180, () -> dev.wardenworks.antiesp.core.Teammates.mates(s[0].player, s[1].player));
			then(() -> {
				quickFill(base.offset(3, 0, 3), base.offset(7, 4, 7), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(5, 1, 5), base.offset(5, 2, 5), Blocks.AIR.defaultBlockState());
			});
			sleep(60);
			then(() -> check("Teammates: after that your friend outside the box is shown through the walls", s[0].known.contains(id(s[1])) && s[1].known.contains(id(s[0])), ""));
			then(() -> {
				s[2] = spy("Stranger", base.offset(5, 1, 13), 180);
				place(s[1], base.offset(30, 1, 5), 90);
			});
			waitFor("Teammates: past teammateDistance your friend is hidden again", 0, 60, () -> !s[0].known.contains(id(s[1])));
			then(() -> {
				check("Teammates: a stranger who just got here isn't shown through the walls", !s[0].known.contains(id(s[2])), "");
				place(s[1], base.offset(13, 1, 5), 90);
			});
			waitFor("Teammates: back close, shown again", 0, 10, () -> s[0].known.contains(id(s[1])));
			then(() -> s[0].player.setLastHurtByMob(s[1].player)); // what a hit leaves behind (the damage call differs across versions)
			waitFor("Teammates: once your friend hurts you, they're hidden behind walls again", 0, 80,
					() -> !s[0].known.contains(id(s[1])) && !dev.wardenworks.antiesp.core.Teammates.mates(s[0].player, s[1].player));
			then(() -> {
				AntiEsp.config.teammateMinutes = 3;
				for (Spy x : s) {
					x.leave();
					spies.remove(x);
				}
			});
		}

		/** Writes the config file like an admin would, then /antiesp reload. */
		boolean reloadWith(String text) {
			try {
				Files.writeString(AntiEsp.CONFIG_FILE, text);
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
			return AntiEsp.reload();
		}

		String configText() {
			try {
				return Files.readString(AntiEsp.CONFIG_FILE);
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}

		/** What the client was told is the highest block of this column, or null when it doesn't have the chunk. */
		private Integer clientHeight(Spy s, BlockPos p) {
			Integer h = null;
			for (Spy.Seen x : s.all) {
				if (!(x.packet() instanceof net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket c) || c.getX() != p.getX() >> 4 || c.getZ() != p.getZ() >> 4) continue;
				long[] raw = c.getChunkData().getHeightmaps().getLongArray("WORLD_SURFACE");
				h = new net.minecraft.util.SimpleBitStorage(net.minecraft.util.Mth.ceillog2(level.getHeight() + 1), 256, raw.clone()).get((p.getZ() & 15) << 4 | p.getX() & 15);
			}
			return h;
		}

		/**
		 * What else an ESP could go by: a scoreboard team that's only a rank, things that aren't players or mobs, blocks on
		 * the surface, height maps, explosions, locator bar directions, and rooms in the Nether and the End.
		 */
		void leaks() {
			BlockPos base = at(400, 0, 1120);
			Spy[] s = new Spy[3];
			Entity[] e = new Entity[6];
			Block[] kinds = {Blocks.OAK_SIGN, Blocks.BEACON, Blocks.ENCHANTING_TABLE, Blocks.LECTERN, Blocks.BEEHIVE, Blocks.DECORATED_POT, Blocks.PLAYER_HEAD};
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 64) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 32) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(base, base.offset(60, 12, 16), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.STONE.defaultBlockState()); // a wall
				for (int i = 0; i < kinds.length; i++) level.setBlock(base.offset(20, 0, 2 + 2 * i), kinds[i].defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
				s[0] = spy("Leaker", base.offset(2, 0, 8), -90);
				s[1] = spy("Ranked", base.offset(24, 0, 8), 90);
				var board = server.getScoreboard();
				var team = board.addPlayerTeam("leaks");
				board.addPlayerToTeam("Leaker", team);
				board.addPlayerToTeam("Ranked", team);
				double x = base.getX() + 24.5, y = base.getY(), z = base.getZ() + 0.5;
				e[0] = new net.minecraft.world.entity.item.ItemEntity(level, x, y, z + 5, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND), 0, 0, 0);
				((net.minecraft.world.entity.item.ItemEntity) e[0]).setNeverPickUp();
				e[1] = new net.minecraft.world.entity.projectile.Arrow(EntityType.ARROW, level);
				e[2] = new net.minecraft.world.entity.boss.enderdragon.EndCrystal(level, x + 4, y, z + 7);
				((net.minecraft.world.entity.boss.enderdragon.EndCrystal) e[2]).setShowBottom(false);
				e[3] = new net.minecraft.world.entity.ExperienceOrb(level, x + 12, y, z + 11, 3);
				e[4] = new net.minecraft.world.entity.projectile.Arrow(EntityType.ARROW, level);
				((net.minecraft.world.entity.projectile.Projectile) e[4]).setOwner(s[0].player);
				for (int i = 1; i < 5; i += 3) {
					e[i].setPos(x + 2, y + 1, z + 9 + i);
					e[i].setNoGravity(true);
				}
				for (int i = 0; i < 5; i++) level.addFreshEntity(e[i]);
			});
			sleep(40);
			then(() -> {
				check("Leaks: someone with the same rank (a scoreboard team with friendly fire on) isn't shown through walls", !s[0].known.contains(id(s[1])) && s[0].mentionsOf(id(s[1])).isEmpty(), "");
				check("Leaks: a drop, an arrow, a crystal and experience behind the wall aren't sent",
						!s[0].known.contains(e[0].getId()) && !s[0].known.contains(e[1].getId()) && !s[0].known.contains(e[2].getId()) && !s[0].known.contains(e[3].getId()),
						s[0].known.contains(e[0].getId()) + " " + s[0].known.contains(e[1].getId()) + " " + s[0].known.contains(e[2].getId()) + " " + s[0].known.contains(e[3].getId()));
				check("Leaks: ...but your own arrow is", s[0].known.contains(e[4].getId()), "");
				List<String> bad = new ArrayList<>();
				for (int i = 0; i < kinds.length; i++) {
					BlockPos p = base.offset(20, 0, 2 + 2 * i);
					if (s[0].clientBlock(p) == null || s[0].clientBlock(p).is(kinds[i]) || s[0].clientHasBlockEntity(p)) bad.add(p.toShortString() + " " + s[0].clientBlock(p));
				}
				check("Leaks: signs, beacons, tables, hives, pots and heads behind the wall aren't sent", bad.isEmpty(), bad.toString());
				Integer h = clientHeight(s[0], base.offset(20, 0, 4)), next = clientHeight(s[0], base.offset(21, 0, 4));
				check("Leaks: the height map doesn't show them either", h != null && h.equals(next), "column with the beacon " + h + ", next to it " + next);
				s[0].clearLog();
				level.explode(null, base.getX() + 40.5, base.getY() + 1, base.getZ() + 8.5, 0.5F, Level.ExplosionInteraction.NONE);
				check("Leaks: an explosion behind the wall is heard, not sent", got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundExplodePacket) == 0
						&& got(s[0], x -> x instanceof ClientboundSoundPacket q && q.getSource() == SoundSource.BLOCKS) == 1, "");
				s[0].clearLog();
				place(s[0], base.offset(2, 0, 4), -90);
			});
			sleep(10);
			then(() -> quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.AIR.defaultBlockState()));
			waitFor("Leaks: wall gone, everything behind it shows", 0, 12, () -> {
				for (int i = 0; i < 5; i++) if (!s[0].known.contains(e[i].getId())) return false;
				for (int i = 0; i < kinds.length; i++) if (!s[0].clientBlock(base.offset(20, 0, 2 + 2 * i)).is(kinds[i])) return false;
				return s[0].known.contains(id(s[1]));
			});
			then(() -> {
				List<String> late = new ArrayList<>();
				for (int i = 0; i < 5; i++) if (!s[0].known.contains(e[i].getId())) late.add(e[i] + " removed " + e[i].isRemoved());
				for (int i = 0; i < kinds.length; i++) if (!s[0].clientBlock(base.offset(20, 0, 2 + 2 * i)).is(kinds[i])) late.add(kinds[i] + " is " + s[0].clientBlock(base.offset(20, 0, 2 + 2 * i)));
				if (!s[0].known.contains(id(s[1]))) late.add("player");
				if (!late.isEmpty()) note("Leaks: still missing " + late);
			});
			then(() -> {
				s[0].clearLog();
				level.explode(null, base.getX() + 40.5, base.getY() + 1, base.getZ() + 8.5, 0.5F, Level.ExplosionInteraction.NONE);
				check("Leaks: an explosion in sight is sent", got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundExplodePacket) == 1, "");
				quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.STONE.defaultBlockState());
			});
			waitFor("Leaks: wall back, they're hidden again", 0, 60, () -> !s[0].known.contains(id(s[1])) && !s[0].known.contains(e[0].getId()) && !s[0].known.contains(e[2].getId()));
			then(() -> server.getScoreboard().getPlayerTeam("leaks").setAllowFriendlyFire(false));
			waitFor("Leaks: a team that can't hurt each other is shown through walls", 0, 20, () -> s[0].known.contains(id(s[1])));
			then(() -> {
				server.getScoreboard().removePlayerTeam(server.getScoreboard().getPlayerTeam("leaks"));
				for (int i = 0; i < 5; i++) e[i].discard();
				for (int i = 0; i < 2; i++) {
					s[i].leave();
					spies.remove(s[i]);
				}
				s[2] = spy("Traveler", base.offset(2, 0, 8), -90);
			});
			sleep(20);
			netherOrEnd(s, Level.NETHER, Blocks.NETHERRACK, "Nether");
			netherOrEnd(s, Level.END, Blocks.END_STONE, "End");
			then(() -> {
				s[2].leave();
				spies.remove(s[2]);
			});
		}

		/** A small room with a spy in it, and a base 25 blocks away, both sealed in the ground. */
		void netherOrEnd(Spy[] s, net.minecraft.resources.ResourceKey<Level> where, Block ground, String name) {
			then(() -> {
				ServerLevel w = server.getLevel(where);
				for (int cx = -1; cx <= 3; cx++) for (int cz = -1; cz <= 1; cz++) w.getChunk(cx, cz);
				BlockPos.betweenClosed(-6, 52, -8, 42, 76, 16).forEach(p -> w.setBlock(p, ground.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE));
				BlockPos.betweenClosed(2, 61, 2, 6, 64, 6).forEach(p -> w.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE));
				BlockPos.betweenClosed(29, 61, 2, 33, 64, 6).forEach(p -> w.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE));
				w.setBlock(new BlockPos(30, 61, 3), Blocks.CRAFTING_TABLE.defaultBlockState(), Block.UPDATE_CLIENTS);
				w.setBlock(new BlockPos(31, 61, 3), Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS);
				w.setBlock(new BlockPos(32, 61, 5), Blocks.DIAMOND_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);
				w.setBlock(new BlockPos(11, 62, 4), Blocks.ANCIENT_DEBRIS.defaultBlockState(), Block.UPDATE_CLIENTS);
				s[2].clientChunks.clear();
				s[2].player.teleportTo(w, 4.5, 61, 4.5, -90, 0);
			});
			waitFor(name + " (setup): the chunks are there", 0, 400, () -> s[2].clientBlock(new BlockPos(4, 61, 4)) != null && s[2].clientBlock(new BlockPos(31, 61, 3)) != null);
			sleep(25);
			then(() -> {
				ServerLevel w = server.getLevel(where);
				int shown = 0, wrong = 0;
				for (BlockPos p : BlockPos.betweenClosed(28, 60, 1, 34, 65, 7)) if (!s[2].clientBlock(p).is(ground)) shown++;
				for (BlockPos p : BlockPos.betweenClosed(1, 60, 1, 7, 65, 7)) if (s[2].clientBlock(p) != w.getBlockState(p)) wrong++;
				check(name + ": a base in the ground isn't sent", shown == 0, shown + " blocks of it sent");
				check(name + ": neither is ancient debris in the ground", s[2].clientBlock(new BlockPos(11, 62, 4)).is(ground), "" + s[2].clientBlock(new BlockPos(11, 62, 4)));
				check(name + ": the room you're in is real", wrong == 0, wrong + " blocks wrong");
				// Dig over to it: from the wall on, it's there.
				BlockPos.betweenClosed(7, 61, 4, 28, 62, 4).forEach(p -> w.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL));
			});
			waitFor(name + ": a tunnel dug to it, the end of the room in sight shows", 0, 30, () -> s[2].clientBlock(new BlockPos(30, 62, 4)).isAir() && s[2].clientBlock(new BlockPos(20, 62, 4)).isAir());
		}

		/** Things that change under a player: riders, dying, cracks, blocks swapped out of sight, the config. */
		void upkeep() {
			BlockPos base = at(400, 0, 880);
			// A copy of a section that gets a block it didn't have yet, with a block list that's just full (1, 16, 256) or not.
			then(() -> {
				StringBuilder bad = new StringBuilder();
				for (int n : new int[] {1, 2, 15, 16, 17, 32, 255, 256, 257, 400}) {
					LevelChunkSection real = new LevelChunkSection(server.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME));
					for (int i = 0; i < 4096; i++) real.setBlockState(i & 15, i >> 8, i >> 4 & 15, Block.BLOCK_STATE_REGISTRY.byId(1 + i % n), false);
					BlockState extra = Block.BLOCK_STATE_REGISTRY.byId(5000);
					try {
						LevelChunkSection copy = dev.wardenworks.antiesp.core.Caves.copy(real);
						for (int i = 0; i < 4096; i += 7) copy.setBlockState(i & 15, i >> 8, i >> 4 & 15, extra, false);
						int wrong = 0, changed = 0;
						for (int i = 0; i < 4096; i++) {
							BlockState want = Block.BLOCK_STATE_REGISTRY.byId(1 + i % n);
							if (copy.getBlockState(i & 15, i >> 8, i >> 4 & 15) != (i % 7 == 0 ? extra : want)) wrong++;
							if (real.getBlockState(i & 15, i >> 8, i >> 4 & 15) != want) changed++;
						}
						if (wrong + changed > 0) bad.append(n).append(" kinds: ").append(wrong).append(" wrong, ").append(changed).append(" changed in the world; ");
					} catch (RuntimeException e) {
						bad.append(n).append(" kinds: ").append(e.getMessage()).append("; ");
					}
				}
				check("Swapping blocks in a copy of a chunk section leaves the rest and the world alone", bad.isEmpty(), bad.toString());
			});
			Spy[] s = new Spy[2];
			Entity[] e = new Entity[3];
			int[] n = new int[2];
			BlockPos ore = base.offset(26, 2, 28), chest = base.offset(26, 2, 40);
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 64) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 64) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(base, base.offset(40, 12, 50), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.STONE.defaultBlockState()); // a wall
				quickFill(base.offset(30, 0, 5), base.offset(34, 5, 9), Blocks.STONE.defaultBlockState()); // a sealed box
				quickFill(base.offset(32, 1, 7), base.offset(32, 2, 7), Blocks.AIR.defaultBlockState());
				s[0] = spy("Watcher", base.offset(2, 0, 7), -90);
				s[1] = spy("Rider", base.offset(20, 0, 7), 90);
				var board = server.getScoreboard();
				var team = board.addPlayerTeam("upkeep");
				team.setAllowFriendlyFire(false);
				board.addPlayerToTeam("Watcher", team);
				board.addPlayerToTeam("Rider", team);
				e[0] = EntityType.BOAT.create(level);
				e[0].moveTo(base.getX() + 20.5, base.getY(), base.getZ() + 7.5, 90, 0);
				level.addFreshEntity(e[0]);
				s[1].player.startRiding(e[0], true);
			});
			waitFor("Riding: a teammate in a boat is shown through walls, with the boat", 0, 40,
					() -> s[0].known.contains(id(s[1])) && s[0].known.contains(e[0].getId()));
			every(100, age -> {
				if (!s[0].known.contains(id(s[1])) || !s[0].known.contains(e[0].getId())) n[0]++;
			});
			then(() -> {
				check("Riding: ...and neither of them flickers", n[0] == 0, n[0] + " of 100 ticks gone");
				server.getScoreboard().removePlayerTeam(server.getScoreboard().getPlayerTeam("upkeep"));
			});
			waitFor("Riding: not teammates any more, both hidden", 0, 60, () -> !s[0].known.contains(id(s[1])) && !s[0].known.contains(e[0].getId()));
			// Only their name tag shows over the wall: the boat has to come along, not take them away again.
			then(() -> {
				quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(17, 0, 4), base.offset(17, 1, 10), Blocks.STONE.defaultBlockState());
				level.setBlock(base.offset(2, 0, 7), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
				place(s[0], base.offset(2, 1, 7), -90);
				n[0] = 0;
			});
			waitFor("Riding: only the name tag over a wall in sight, both shown", 0, 20, () -> s[0].known.contains(id(s[1])) && s[0].known.contains(e[0].getId()));
			every(100, age -> {
				if (!s[0].known.contains(id(s[1])) || !s[0].known.contains(e[0].getId())) n[0]++;
			});
			then(() -> {
				check("Riding: ...and neither of them flickers", n[0] == 0, n[0] + " of 100 ticks gone");
				s[1].player.stopRiding();
				e[0].discard();
				quickFill(base.offset(17, 0, 4), base.offset(17, 1, 10), Blocks.AIR.defaultBlockState());
				place(s[1], base.offset(20, 0, 7), 90);
			});
			waitFor("Cracks (setup): the digger is in sight", 0, 10, () -> s[0].known.contains(id(s[1])));
			then(() -> {
				s[0].clearLog();
				level.destroyBlockProgress(id(s[1]), base.offset(21, -1, 7), 3);
				quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.STONE.defaultBlockState());
			});
			waitFor("Cracks (setup): the digger went out of sight", 0, 40, () -> !s[0].known.contains(id(s[1])));
			then(() -> {
				level.destroyBlockProgress(id(s[1]), base.offset(21, -1, 7), 6);
				level.destroyBlockProgress(id(s[1]), base.offset(21, -1, 7), 7);
				List<ClientboundBlockDestructionPacket> got = s[0].all.stream().map(Spy.Seen::packet)
						.filter(p -> p instanceof ClientboundBlockDestructionPacket).map(p -> (ClientboundBlockDestructionPacket) p).toList();
				check("Cracks: taken off once the digger is out of sight, without saying where", got.size() == 2 && got.get(0).getProgress() == 3
						&& got.get(1).getProgress() == -1 && !got.get(1).getPos().equals(base.offset(21, -1, 7)), got.size() + " packets");
				quickFill(base.offset(10, 0, 0), base.offset(10, 10, 16), Blocks.AIR.defaultBlockState());
				// A name tag made of a text display on a mob in the sealed box.
				Husk h = EntityType.HUSK.create(level);
				h.moveTo(base.getX() + 32.5, base.getY() + 1, base.getZ() + 7.5, 0, 0);
				h.setNoAi(true);
				h.setPersistenceRequired();
				e[1] = h;
				e[2] = EntityType.TEXT_DISPLAY.create(level);
				e[2].moveTo(h.position());
				level.addFreshEntity(h);
				level.addFreshEntity(e[2]);
				e[2].startRiding(h, true);
			});
			waitFor("Riding: a text display goes with the hidden mob it rides", 0, 20, () -> !s[0].known.contains(e[1].getId()) && !s[0].known.contains(e[2].getId()));
			then(() -> e[2].stopRiding());
			waitFor("Riding: ...and is back once it's off, with nobody moving", 0, 4, () -> s[0].known.contains(e[2].getId()));
			then(() -> {
				e[1].discard();
				e[2].discard();
				s[1].player.setRespawnPosition(level.dimension(), base.offset(32, 1, 7), 0, true, false);
			});
			waitFor("Respawn (setup): in sight before they die", 0, 40, () -> s[0].known.contains(id(s[1])));
			then(() -> {
				s[1].die();
				s[1].respawn();
				n[0] = 0;
			});
			every(40, age -> {
				if (s[0].known.contains(id(s[1]))) n[0]++;
			});
			then(() -> {
				check("Respawn: someone who died in front of you and respawned in a sealed box isn't sent", n[0] == 0 && base.offset(32, 1, 7).closerThan(s[1].player.blockPosition(), 2),
						n[0] + " of 40 ticks shown, they're at " + s[1].player.blockPosition().toShortString());
				s[1].leave();
				spies.remove(s[1]);
				// Rock with a bent tunnel, ore at one end, and a sealed room with a chest.
				quickFill(base.offset(14, 0, 18), base.offset(40, 12, 50), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(26, 1, 29), base.offset(26, 2, 36), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(27, 1, 36), base.offset(36, 2, 36), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(25, 2, 40), base.offset(27, 3, 42), Blocks.AIR.defaultBlockState());
				level.setBlock(ore, Blocks.DIAMOND_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				level.setBlock(chest, Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS);
				place(s[0], base.offset(26, 1, 34), 180);
			});
			waitFor("Swapped out of sight (setup): the ore at the end of the tunnel is real", 0, 40, () -> s[0].clientBlock(ore).is(Blocks.DIAMOND_ORE));
			then(() -> place(s[0], base.offset(35, 1, 36), -90));
			sleep(20);
			then(() -> level.setBlock(ore, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS));
			sleep(5);
			then(() -> level.setBlock(ore, dev.wardenworks.antiesp.core.Caves.fill(level, ore.getY()), Block.UPDATE_CLIENTS));
			sleep(5);
			then(() -> {
				check("Swapped out of sight (setup): they didn't get that", s[0].clientBlock(ore).is(Blocks.DIAMOND_ORE), "has " + s[0].clientBlock(ore));
				place(s[0], base.offset(26, 1, 34), 180);
			});
			waitFor("Swapped out of sight: back there, the ore that was mined and filled in is gone", 0, 20, () -> s[0].clientBlock(ore) == level.getBlockState(ore));

			// The config: broken, a comma too many, off and on again.
			Config[] was = new Config[1];
			then(() -> {
				was[0] = AntiEsp.config;
				String broken = "{ \"enabled\": false, oops";
				check("Config: a broken file is refused and the settings stay", !reloadWith(broken) && AntiEsp.config == was[0], "");
				check("Config: ...and the file is left as it was", configText().equals(broken), "");
				// A setting missing from it, so it would be written again if it could be.
				String some = "{ \"soundGrid\": 11, \"stats\": false }";
				reloadWith(some);
				check("Config: missing settings are filled in and saved, with nothing left behind", AntiEsp.config.soundGrid == 11 && configText().equals(AntiEsp.config.toCommentedJson())
						&& !Files.exists(AntiEsp.CONFIG_FILE.resolveSibling(AntiEsp.CONFIG_FILE.getFileName() + ".tmp")), "");
				some = some.replace("11", "12");
				try {
					Files.writeString(AntiEsp.CONFIG_FILE, some);
				} catch (IOException x) {
					throw new RuntimeException(x);
				}
				AntiEsp.CONFIG_FILE.toFile().setWritable(false);
				boolean read = AntiEsp.reload();
				check("Config: a read-only file is still used, and left alone", read && AntiEsp.config.soundGrid == 12 && configText().equals(some), "");
				AntiEsp.CONFIG_FILE.toFile().setWritable(true);
				String extra = was[0].toCommentedJson().replace("\"minecraft:brewing_stand\"", "\"minecraft:brewing_stand\",");
				boolean ok = reloadWith(extra);
				check("Config: a comma too many in a list is fine", ok && AntiEsp.config.hiddenBlocks.equals(was[0].hiddenBlocks), AntiEsp.config.hiddenBlocks.size() + " blocks");
				// They watched the room being built, so it's real for them until the config changes.
				reloadWith(was[0].toCommentedJson().replace("\"caveOpenDepth\": 8", "\"caveOpenDepth\": 7"));
			});
			waitFor("Config: caveOpenDepth changed and reloaded, the sealed room is worked out again", 0, 60,
					() -> !s[0].clientBlock(chest).is(Blocks.CHEST) && !s[0].clientBlock(chest.above()).isAir());
			then(() -> {
				reloadWith(was[0].toCommentedJson().replace("\"enabled\": true", "\"enabled\": false"));
			});
			waitFor("Config: turned off and reloaded, the sealed room and its chest are sent", 0, 60,
					() -> s[0].clientBlock(chest).is(Blocks.CHEST) && s[0].clientBlock(chest.above()).isAir());
			waitFor("Config: ...then it really is off", 0, 60, () -> !AntiEsp.active());
			then(() -> reloadWith(was[0].toCommentedJson()));
			waitFor("Config: on again and reloaded, they're hidden again", 0, 60,
					() -> !s[0].clientBlock(chest).is(Blocks.CHEST) && !s[0].clientBlock(chest.above()).isAir() && !s[0].clientHasBlockEntity(chest));
			then(() -> reloadWith(was[0].toCommentedJson().replace("\"hideCaves\": true", "\"hideCaves\": false")));
			waitFor("Config: hideCaves off and reloaded, the room's air is sent but not the chest", 0, 60, () -> s[0].clientBlock(chest.above()).isAir());
			then(() -> {
				check("Config: ...the chest still isn't", !s[0].clientBlock(chest).is(Blocks.CHEST), "has " + s[0].clientBlock(chest));
				reloadWith(was[0].toCommentedJson());
			});
			waitFor("Config: hideCaves on and reloaded, the room is stone again", 0, 60, () -> !s[0].clientBlock(chest.above()).isAir());
			then(() -> {
				s[0].leave();
				spies.remove(s[0]);
			});
		}

		/** A spy looking at `target` from `feet` (yaw and pitch worked out). */
		Spy spyLooking(String name, BlockPos feet, Vec3 target) {
			return spyLooking(name, feet, target, 0);
		}

		/** Same, turned `turn` degrees to the side of it. */
		Spy spyLooking(String name, BlockPos feet, Vec3 target, float turn) {
			Spy s = new Spy(server, name);
			double x = feet.getX() + 0.5, y = feet.getY(), z = feet.getZ() + 0.5;
			double dx = target.x - x, dy = target.y - (y + 1.62), dz = target.z - z;
			float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz)), pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
			s.join(level, x, y, z, yaw + turn, pitch);
			spies.add(s);
			s.player.getAbilities().invulnerable = true;
			s.player.onUpdateAbilities();
			return s;
		}

		/** How many of these the spy has for real. */
		int realCount(Spy s, List<BlockPos> cells) {
			int n = 0;
			for (BlockPos p : cells) if (s.clientBlock(p) == level.getBlockState(p)) n++;
			return n;
		}

		/** What players run into in fights and normal play: corners, pearls, crystals, rods, leads, pickups, horns, floating text. */
		void play() {
			BlockPos base = at(-400, 0, 400), sealed = base.offset(50, 9, -30);
			Spy[] s = new Spy[2]; // the one looking, and the other one
			Entity[] e = new Entity[4]; // item, hook, cow, armor stand
			int[] k = new int[4];
			double[] pad = new double[1];
			then(() -> {
				for (int cx = (base.getX() - 32) >> 4; cx <= (base.getX() + 144) >> 4; cx++) {
					for (int cz = (base.getZ() - 64) >> 4; cz <= (base.getZ() + 64) >> 4; cz++) level.getChunk(cx, cz);
				}
				BlockState stone = Blocks.STONE.defaultBlockState();
				quickFill(base.offset(-10, 0, -15), base.offset(120, 24, 45), Blocks.AIR.defaultBlockState());
				quickFill(base.offset(-10, -1, -45), base.offset(120, -1, 45), stone);
				quickFill(base.offset(5, 0, -12), base.offset(5, 7, 10), stone); // the wall they fight around
				quickFill(base.offset(100, 0, 20), base.offset(100, 7, 40), stone); // far away: what's behind it pearls in
				quickFill(base.offset(12, -3, 38), base.offset(12, -1, 38), stone);
				quickFill(base.offset(40, 0, -40), base.offset(60, 20, -20), stone);
				quickFill(sealed.offset(-1, -1, -1), sealed.offset(1, 1, 1), Blocks.AIR.defaultBlockState());
				pad[0] = AntiEsp.config.entityPadding;
				AntiEsp.config.entityPadding = 0; // strict: the corner itself, not a bit before it
				AntiEsp.config.thirdPersonCameras = false;
				k[0] = k[1] = -1;
			});
			sleep(5);
			then(() -> {
				s[0] = spy("SpyLook", base.offset(0, 0, 8), -90);
				s[1] = spy("SpyFoe", base.offset(20, 0, 5), 90);
			});
			sleep(40);
			// Strafing out from behind the wall at sprint speed: they're sent before they come into sight.
			every(45, age -> {
				if (k[0] < 0 && s[0].known.contains(id(s[1]))) k[0] = age - 1; // from where they were last tick
				s[0].moveTo(base.getX() + 0.5, base.getY(), base.getZ() + 8.5 + 0.28 * age, -90, 0);
				if (k[1] < 0 && Truth.boxVisible(level, s[0].player.getEyePosition(), s[1].player.getBoundingBox())) k[1] = age;
			});
			then(() -> check("Fights: strafing round a corner, the enemy is there before they come into sight", k[0] > 0 && k[1] > 0 && k[0] < k[1],
					"sent at step " + k[0] + ", in sight at step " + k[1]));
			// Elytra speed straight at the wall from behind it: where they'll be in a moment isn't on this side.
			then(() -> {
				place(s[0], base.offset(0, 0, 5), -90);
				place(s[1], base.offset(20, 0, 5), 90);
				k[2] = 0;
			});
			sleep(40);
			for (int i = 0; i < 4; i++) {
				final double off = i * 0.35;
				every(14, age -> {
					double x = Math.max(6.35, 20.5 + off - 1.4 * age);
					s[1].moveTo(base.getX() + x, base.getY(), base.getZ() + 5.5, 90, 0);
					if (s[0].known.contains(id(s[1]))) k[2]++;
				});
				then(() -> place(s[1], base.offset(20, 0, 5), 90));
				sleep(25);
				then(() -> {
					if (s[0].known.contains(id(s[1]))) k[2]++;
				});
			}
			then(() -> check("Fights: someone flying at a wall from behind doesn't show through it", k[2] == 0, k[2] + " ticks shown"));
			// Someone far away and out of sight pearls in, right in front of them.
			then(() -> {
				place(s[0], base.offset(0, 0, 30), -90);
				k[2] = 0;
			});
			for (int i = 0; i < 8; i++) {
				final int ii = i;
				then(() -> {
					place(s[1], base.offset(110, 0, 30), 90);
					k[3] = -1;
				});
				sleep(30 + i);
				then(() -> {
					if (s[0].known.contains(id(s[1]))) k[2] = 1000; // should be hidden back there
					place(s[1], base.offset(8, 0, 30), 90);
				});
				every(12, age -> {
					if (k[3] < 0 && s[0].known.contains(id(s[1]))) k[3] = age;
				});
				then(() -> k[2] = Math.max(k[2], k[3] < 0 ? 99 : k[3]));
			}
			then(() -> check("Fights: someone who pearls in from far away shows up at once", k[2] <= 0, k[2] + " ticks late at most, 8 times"));
			// The other one behind the wall; next to it, in sight: an item, their fishing hook and a cow on their lead.
			then(() -> {
				AntiEsp.config.entityPadding = pad[0];
				place(s[0], base.offset(0, 0, 8), -90);
				place(s[1], base.offset(20, 0, 9), 0);
				s[1].player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
				s[1].player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.FISHING_ROD));
				net.minecraft.world.entity.item.ItemEntity item = new net.minecraft.world.entity.item.ItemEntity(level, base.getX() + 20.5, base.getY(), base.getZ() + 19.5,
						new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 3), 0, 0, 0);
				item.setNeverPickUp();
				level.addFreshEntity(item);
				e[0] = item;
				Entity cow = EntityType.COW.create(level);
				((net.minecraft.world.entity.Mob) cow).setNoAi(true);
				cow.moveTo(base.getX() + 20.5, base.getY(), base.getZ() + 18.5, 0, 0);
				level.addFreshEntity(cow);
				((net.minecraft.world.entity.Leashable) cow).setLeashedTo(s[1].player, true);
				e[2] = cow;
			});
			sleep(35);
			then(() -> {
				net.minecraft.world.entity.projectile.FishingHook hook = new net.minecraft.world.entity.projectile.FishingHook(s[1].player, level, 0, 0);
				hook.setPos(base.getX() + 20.5, base.getY() + 1, base.getZ() + 19.5);
				hook.setDeltaMovement(Vec3.ZERO);
				level.addFreshEntity(hook);
				e[1] = hook;
			});
			sleep(5);
			then(() -> {
				check("Normal play (setup): the one behind the wall is hidden, the item and the cow aren't",
						!s[0].known.contains(id(s[1])) && s[0].known.contains(e[0].getId()) && s[0].known.contains(e[2].getId()),
						s[0].known.contains(id(s[1])) + " " + s[0].known.contains(e[0].getId()) + " " + s[0].known.contains(e[2].getId()));
				s[0].clearLog();
				s[1].player.take(e[0], 3);
				level.playSound(null, s[1].player, net.minecraft.sounds.SoundEvents.GOAT_HORN_SOUND_VARIANTS.get(0).value(), net.minecraft.sounds.SoundSource.RECORDS, 16, 1);
				check("Normal play: an item someone hidden picks up doesn't fly to you", got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket) == 0, "");
				check("Normal play: ...and you still hear it", got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundSoundPacket q
						&& q.getSound().value() == net.minecraft.sounds.SoundEvents.ITEM_PICKUP) == 1, "");
				check("Normal play: a goat horn blown out of sight is heard", got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundSoundPacket q
						&& q.getSound().value() == net.minecraft.sounds.SoundEvents.GOAT_HORN_SOUND_VARIANTS.get(0).value()) == 1
						&& got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundSoundEntityPacket) == 0, "");
				s[0].clearLog();
				place(s[1], base.offset(20, 0, 20), 0); // out from behind the wall
			});
			sleep(4);
			then(() -> {
				int player = -1, hook = -1, lead = -1;
				for (int i = 0; i < s[0].all.size(); i++) {
					net.minecraft.network.protocol.Packet<?> x = s[0].all.get(i).packet();
					if (x instanceof net.minecraft.network.protocol.game.ClientboundAddEntityPacket q && q.getId() == id(s[1])) player = i;
					if (x instanceof net.minecraft.network.protocol.game.ClientboundAddEntityPacket q && q.getId() == e[1].getId()) hook = i;
					if (x instanceof net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket q && q.getSourceId() == e[2].getId() && q.getDestId() == id(s[1])) lead = i;
				}
				check("Fights: their fishing line is back when they come out", player >= 0 && hook > player && !e[1].isRemoved(), "player " + player + ", hook " + hook + (e[1].isRemoved() ? ", hook gone" : ""));
				check("Normal play: so is the lead they hold", player >= 0 && lead > player, "player " + player + ", lead " + lead);
				for (int i = 0; i < 3; i++) if (e[i] != null) e[i].discard();
				place(s[1], base.offset(20, 0, 5), 90); // back behind the wall
			});
			sleep(100);
			then(() -> {
				check("Fights (setup): hidden again behind the wall", !s[0].known.contains(id(s[1])), "");
				// What a crystal does: hurt by the blast, and the one who set it off is only named as the cause.
				s[1].player.hurt(level.damageSources().explosion(null, s[0].player), 1.0F);
			});
			waitFor("Fights: whoever you hurt with a crystal shows for a moment, like with a hit", 0, 3, () -> s[0].known.contains(id(s[1])));
			// Text floating over the floor, made of an armor stand that's down in the floor.
			then(() -> {
				net.minecraft.world.entity.decoration.ArmorStand st = new net.minecraft.world.entity.decoration.ArmorStand(level, base.getX() + 12.5, base.getY() - 2.2, base.getZ() + 38.5);
				st.setInvisible(true);
				st.setNoGravity(true);
				st.setCustomName(net.minecraft.network.chat.Component.literal("Welcome"));
				st.setCustomNameVisible(true);
				level.addFreshEntity(st);
				e[3] = st;
				place(s[0], base.offset(0, 0, 38), -90);
			});
			sleep(6);
			then(() -> {
				check("Normal play: floating text whose armor stand is in the floor shows", s[0].known.contains(e[3].getId()), "");
				e[3].discard();
				place(s[0], base.offset(36, 0, -30), -90);
			});
			sleep(40);
			then(() -> {
				check("Normal play (setup): the pocket in the rock is hidden", s[0].clientBlock(sealed) != level.getBlockState(sealed), "" + s[0].clientBlock(sealed));
				s[0].clearLog();
				level.levelEvent(null, 2001, sealed, Block.getId(Blocks.STONE.defaultBlockState()));
				check("Normal play: someone mining out of sight is heard, without the particles", got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundSoundPacket q
						&& q.getSound().value() == net.minecraft.sounds.SoundEvents.STONE_BREAK) == 1
						&& got(s[0], x -> x instanceof net.minecraft.network.protocol.game.ClientboundLevelEventPacket) == 0, "");
				AntiEsp.config.thirdPersonCameras = true;
				for (Spy x : s) {
					x.leave();
					spies.remove(x);
				}
			});
		}

		private int got(Spy s, java.util.function.Predicate<net.minecraft.network.protocol.Packet<?>> what) {
			int n = 0;
			for (Spy.Seen x : s.all) if (what.test(x.packet())) n++;
			return n;
		}

		/**
		 * Caves load in patches (caveRevealGroup): seeing part of a cave sends the rest of that same air in the patch, with
		 * its walls, round corners you can't see past. Another cave in the patch that isn't joined to it stays hidden, and
		 * so does the cave past the patch's edge.
		 */
		void groups() {
			BlockPos base = at(400, 0, 720);
			final int g = 12;
			BlockPos anchor = base.offset(24, 12, 12);
			BlockPos c = new BlockPos(Math.floorDiv(anchor.getX(), g) * g, Math.floorDiv(anchor.getY(), g) * g, Math.floorDiv(anchor.getZ(), g) * g);
			List<BlockPos> round = new ArrayList<>(), pocket = new ArrayList<>(), past = new ArrayList<>(), front = new ArrayList<>();
			Spy[] sp = new Spy[1];
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 64) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 48) >> 4; cz++) level.getChunk(cx, cz);
				}
				AntiEsp.config.caveRevealGroup = g;
				quickFill(base, base.offset(47, 31, 31), Blocks.STONE.defaultBlockState());
				quickFill(c.offset(-12, 2, 0), c.offset(-9, 4, 4), Blocks.AIR.defaultBlockState()); // the room they're in
				quickFill(c.offset(-8, 3, 2), c.offset(0, 3, 2), Blocks.AIR.defaultBlockState()); // a long narrow tunnel east
				quickFill(c.offset(1, 2, 1), c.offset(5, 4, 3), Blocks.AIR.defaultBlockState()); // the cave: what they see of it
				quickFill(c.offset(1, 2, 4), c.offset(3, 4, 14), Blocks.AIR.defaultBlockState()); // round the corner, on past the patch
				quickFill(c.offset(8, 2, 8), c.offset(10, 4, 10), Blocks.AIR.defaultBlockState()); // a sealed pocket in the same patch
				for (int x = 1; x <= 3; x++) level.setBlock(c.offset(x, 1, 10), Blocks.DIAMOND_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				for (int x = 1; x <= 3; x++) for (int y = 2; y <= 4; y++) for (int z = 8; z <= 10; z++) round.add(c.offset(x, y, z));
				for (int x = 1; x <= 3; x++) round.add(c.offset(x, 1, 10));
				for (int x = 8; x <= 10; x++) for (int y = 2; y <= 4; y++) for (int z = 8; z <= 10; z++) pocket.add(c.offset(x, y, z));
				for (int x = 1; x <= 3; x++) for (int y = 2; y <= 4; y++) for (int z = 13; z <= 14; z++) past.add(c.offset(x, y, z));
				for (int y = 2; y <= 4; y++) for (int z = 1; z <= 3; z++) front.add(c.offset(6, y, z));
			});
			sleep(5);
			then(() -> sp[0] = spyLooking("SpyPatch", c.offset(-11, 2, 2), Vec3.atCenterOf(c.offset(6, 3, 2))));
			waitFor("Patches (setup): the cave wall at the end of the tunnel is real", 0, 40, () -> realCount(sp[0], front) == front.size());
			sleep(10);
			then(() -> {
				Vec3 eye = sp[0].player.getEyePosition();
				int seen = 0;
				for (BlockPos q : round) if (Truth.anyPartVisible(level, eye, q)) seen++;
				check("Patches (setup): the far end round the corner really is out of sight", seen == 0, seen + " in sight");
				int r = realCount(sp[0], round);
				check("Patches: the rest of a cave you see part of loads with it (round a corner, same 12x12x12 patch)", r == round.size(), r + " of " + round.size() + " real");
				int k = realCount(sp[0], pocket);
				check("Patches: a cave in the same patch that isn't joined to it stays hidden", k == 0, k + " of " + pocket.size() + " sent");
				int x = realCount(sp[0], past);
				check("Patches: the same cave past the patch's edge isn't sent", x == 0, x + " of " + past.size() + " sent");
				AntiEsp.config.caveRevealGroup = 0;
				sp[0].leave();
				spies.remove(sp[0]);
			});
		}

		/**
		 * Far away, standing still: a cave across a 40-block pit open to the sky. From the surface, looking at it (lines
		 * round the crosshair go out to view distance), and from a cave on the other side, looking 30 degrees off it.
		 */
		void farLook() {
			BlockPos base = at(400, 0, 800);
			List<BlockPos> room = new ArrayList<>();
			Spy[] sp = new Spy[2];
			List<List<BlockPos>> want = new ArrayList<>();
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 112) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 48) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(base, base.offset(99, 40, 31), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(20, 10, 2), base.offset(59, 40, 29), Blocks.AIR.defaultBlockState()); // the pit, open to the sky
				quickFill(base.offset(60, 28, 12), base.offset(72, 38, 18), Blocks.AIR.defaultBlockState()); // a tunnel into the far wall
				quickFill(base.offset(73, 26, 6), base.offset(78, 39, 24), Blocks.AIR.defaultBlockState()); // a room at its end (hidden)
				quickFill(base.offset(4, 34, 13), base.offset(19, 38, 17), Blocks.AIR.defaultBlockState()); // a cave on the near side
				for (int y = 26; y <= 39; y++) for (int z = 6; z <= 24; z++) {
					room.add(base.offset(79, y, z));
					if (y % 2 == 0 && z % 3 == 0) level.setBlock(base.offset(79, y, z), Blocks.GOLD_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				}
			});
			sleep(5);
			then(() -> {
				Vec3 target = Vec3.atCenterOf(base.offset(79, 32, 15));
				sp[0] = spyLooking("SpySurface", base.offset(18, 41, 15), target);
				// From the near cave, turned 30 degrees away from the far tunnel.
				sp[1] = spyLooking("SpyCaveSide", base.offset(5, 34, 15), target, 30);
			});
			steps.add(age -> age > 60 || (sp[0].clientBlock(base.offset(79, 32, 15)) != null && sp[1].clientBlock(base.offset(79, 32, 15)) != null));
			then(() -> {
				for (Spy s : sp) {
					Vec3 eye = s.player.getEyePosition();
					List<BlockPos> w = new ArrayList<>();
					for (BlockPos q : room) if (dev.wardenworks.antiesp.core.Caves.hiddenAt(level, q) && Truth.blockClearlyVisible(level, eye, q)) w.add(q);
					want.add(w);
				}
				check("Far look (setup): part of the far room's back wall is in sight from both", !want.get(0).isEmpty() && !want.get(1).isEmpty(),
						want.get(0).size() + " / " + want.get(1).size());
			});
			waitFor("Far look: from the surface, a cave 60 blocks away across a pit loads while you stand still looking at it", 0, 20,
					() -> realCount(sp[0], want.get(0)) == want.get(0).size());
			waitFor("Far look: from a cave, a cave across the open pit loads even 30 degrees off where you look", 0, 40,
					() -> realCount(sp[1], want.get(1)) == want.get(1).size());
			then(() -> {
				for (int i = 0; i < 2; i++) {
					List<String> ex = new ArrayList<>();
					int leak = unseen(sp[i], base, base.offset(99, 40, 31), 0, new java.util.HashSet<>(), ex);
					check("Far look: " + sp[i].name + " gets nothing it can't see", leak == 0, leak + " " + ex);
				}
				for (Spy s : sp) {
					s.leave();
					spies.remove(s);
				}
			});
		}

		/**
		 * One block ahead: what a break will show is sent just before it, so nothing changes on screen when it breaks.
		 * A spy in a sealed room digs into the wall: slowly, stopping early, starting and stopping over and over, and
		 * breaking instantly.
		 */
		void ahead() {
			BlockPos base = at(400, 0, 480);
			BlockPos slow = base.offset(22, 10, 12), slowBack = base.offset(23, 10, 12), slowDeep = base.offset(24, 10, 12);
			BlockPos quit = base.offset(22, 10, 14), quitBack = base.offset(23, 10, 14);
			BlockPos fast = base.offset(22, 10, 13), fastAhead = base.offset(24, 10, 13), fastFar = base.offset(25, 10, 13);
			List<BlockPos> spam = new ArrayList<>();
			for (int y : new int[] {9, 11}) for (int z = 10; z <= 15; z++) spam.add(base.offset(22, y, z));
			Spy[] d = new Spy[1];
			then(() -> {
				for (int cx = (base.getX() - 16) >> 4; cx <= (base.getX() + 48) >> 4; cx++) {
					for (int cz = (base.getZ() - 16) >> 4; cz <= (base.getZ() + 48) >> 4; cz++) level.getChunk(cx, cz);
				}
				// A sealed block of stone with a room inside; diamonds behind the room's east wall.
				quickFill(base, base.offset(29, 19, 29), Blocks.STONE.defaultBlockState());
				quickFill(base.offset(8, 9, 8), base.offset(21, 11, 21), Blocks.AIR.defaultBlockState());
				for (int y = 9; y <= 11; y++) for (int z = 10; z <= 15; z++) level.setBlock(base.offset(23, y, z), Blocks.DIAMOND_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				level.setBlock(slowDeep, Blocks.EMERALD_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				level.setBlock(fastAhead, Blocks.EMERALD_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
				level.setBlock(fastFar, Blocks.GOLD_ORE.defaultBlockState(), Block.UPDATE_CLIENTS);
			});
			sleep(5);
			then(() -> {
				d[0] = spy("SpyDigger", base.offset(20, 9, 12), -90); // facing the east wall, 1.5 blocks from it
				d[0].player.getAbilities().invulnerable = true;
				d[0].player.onUpdateAbilities();
			});
			steps.add(age -> age > 100 || d[0].clientBlock(base.offset(20, 9, 12)) != null);
			waitFor("Dig ahead (setup): the room you're in is real", 0, 20, () ->
					wrong(d[0], inSight(d[0].player.getEyePosition(), 8), new ArrayList<>()) == 0);
			then(() -> {
				var pl = d[0].player;
				pl.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
				pl.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_PICKAXE));
				int n = leaked(d[0], List.of(slowBack, quitBack, fastAhead), new ArrayList<>());
				check("Dig ahead: before digging, the ores behind the wall are stone", n == 0, n + " real");
				digStart(d[0], slow);
				BlockState got = d[0].clientBlock(slowBack);
				check("Dig ahead: a slow dig doesn't send what's behind right away", got == dev.wardenworks.antiesp.core.Caves.fill(level, slowBack.getY()),
						"has " + got + " (" + speedOf(d[0], slow) + " a tick)");
			});
			waitFor("Dig ahead: a slow dig gets what's behind just before it breaks", 1, 600, () -> has(d[0], slowBack, Blocks.DIAMOND_ORE));
			then(() -> {
				check("Dig ahead: ...sent while the block is still there", !level.getBlockState(slow).isAir(), "");
				digStop(d[0], slow);
				if (!level.getBlockState(slow).isAir()) d[0].player.gameMode.destroyBlock(slow);
				d[0].predictBreak(slow);
				int n = leaked(d[0], List.of(slowDeep), new ArrayList<>());
				check("Dig ahead: after the break, nothing two blocks deep shows", n == 0, n + " real");
				digStart(d[0], quit);
			});
			sleep(2);
			then(() -> digAbort(d[0], quit));
			sleep(60);
			then(() -> {
				int n = leaked(d[0], List.of(quitBack), new ArrayList<>());
				check("Dig ahead: stopping a dig early shows nothing behind it", n == 0, n + " real");
				// A fast pickaxe (2 ticks a block): what's behind goes at once, so starting and stopping is what's limited.
				var pl = d[0].player;
				ItemStack pick = new ItemStack(Items.NETHERITE_PICKAXE);
				pick.enchant(level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.EFFICIENCY), 5);
				pl.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, pick);
			});
			sleep(3); // Efficiency counts from the player's next tick (it's an attribute now)
			then(() -> {
				var pl = d[0].player;
				int shown = 0;
				float speed = 0;
				for (BlockPos t : spam) {
					pl.setOnGround(true);
					speed = speedOf(d[0], t);
					digStart(d[0], t);
					digAbort(d[0], t);
					if (has(d[0], t.east(), Blocks.DIAMOND_ORE)) shown++;
				}
				check("Dig ahead: starting and stopping digs over and over, only the first " + dev.wardenworks.antiesp.core.Caves.AHEAD_TRIES + " show what's behind",
						shown == dev.wardenworks.antiesp.core.Caves.AHEAD_TRIES, shown + " of " + spam.size() + " showed (" + speed + " a tick)");
				// Breaking instantly (creative): the next block breaks the moment it's aimed at, so what's behind it is sent now.
				fly(d[0]);
				digStart(d[0], fast);
				d[0].predictBreak(fast);
				check("Dig ahead: breaking instantly, what's behind the next block is already there",
						level.getBlockState(fast).isAir() && has(d[0], fastAhead, Blocks.EMERALD_ORE),
						"block " + level.getBlockState(fast) + ", spy has " + d[0].clientBlock(fastAhead));
				int n = leaked(d[0], List.of(fastFar), new ArrayList<>());
				check("Dig ahead: ...and nothing past that", n == 0, n + " real");
				d[0].leave();
				spies.remove(d[0]);
			});
		}

		void digStart(Spy s, BlockPos p) {
			s.player.gameMode.handleBlockBreakAction(p, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
					net.minecraft.core.Direction.WEST, level.getMaxBuildHeight(), 0);
		}

		void digStop(Spy s, BlockPos p) {
			s.player.gameMode.handleBlockBreakAction(p, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
					net.minecraft.core.Direction.WEST, level.getMaxBuildHeight(), 0);
		}

		void digAbort(Spy s, BlockPos p) {
			s.player.gameMode.handleBlockBreakAction(p, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
					net.minecraft.core.Direction.WEST, level.getMaxBuildHeight(), 0);
		}

		boolean has(Spy s, BlockPos p, Block b) {
			BlockState st = s.clientBlock(p);
			return st != null && st.is(b);
		}

		float speedOf(Spy s, BlockPos p) {
			return level.getBlockState(p).getDestroyProgress(s.player, level, p);
		}

		/** Starts breaking a block the way a client does (doesn't finish it). */
		void aim(Spy s, BlockPos p) {
			s.player.gameMode.handleBlockBreakAction(p, net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
					net.minecraft.core.Direction.UP, level.getMaxBuildHeight(), 0);
		}

		/** Blocks whose middle is within r of the eye. */
		List<BlockPos> ball(Vec3 eye, double r) {
			List<BlockPos> out = new ArrayList<>();
			BlockPos c = BlockPos.containing(eye);
			int R = (int) Math.ceil(r);
			for (BlockPos p : BlockPos.betweenClosed(c.offset(-R, -R, -R), c.offset(R, R, R))) {
				if (Vec3.atCenterOf(p).distanceTo(eye) <= r) out.add(p.immutable());
			}
			return out;
		}

		/**
		 * A 48 x 40 x 48 block buried like real ground: deepslate with winding caves and ores, stone on top.
		 * A spy digs straight down into it and then sideways, the way a player mines, checked after every block.
		 */
		void deepCaves() {
			final int SX = 24, SZ = 24;
			int[] bottom = {40};
			int[] bad = new int[6]; // seen wrong, miner leaks, far leaks, steps checked, wrong right after a break, breaks
			List<String> exSeen = new ArrayList<>(), exMiner = new ArrayList<>(), exFar = new ArrayList<>(), exNow = new ArrayList<>();
			Spy[] m = new Spy[1], o = new Spy[1];
			java.util.Set<BlockPos> caveA = new java.util.HashSet<>(), caveB = new java.util.HashSet<>();
			BlockPos lo = g(0, 0, 0), hi = g(47, 39, 47);
			com.google.gson.JsonObject viz = new com.google.gson.JsonObject();
			then(() -> {
				for (int cx = (deep.getX() - 48) >> 4; cx <= (deep.getX() + 64) >> 4; cx++) {
					for (int cz = (deep.getZ() - 16) >> 4; cz <= (deep.getZ() + 64) >> 4; cz++) level.getChunk(cx, cz);
				}
				quickFill(g(0, 0, 0), g(47, 31, 47), Blocks.DEEPSLATE.defaultBlockState());
				quickFill(g(0, 32, 0), g(47, 39, 47), Blocks.STONE.defaultBlockState());
				// Two caves the digging is sure to hit: one across the shaft, one across the side tunnel.
				for (double z = 11; z <= 36; z += 0.5) carve(SX + 0.5, 14.5, z, 1.7);
				for (double z = 11; z <= 36; z += 0.5) carve(32.5, 7.5, z, 1.5);
				// Random winding caves, some joined to those, most not.
				java.util.Random r = new java.util.Random(20261213L);
				for (int w = 0; w < 12; w++) {
					double x = 12 + r.nextDouble() * 24, y = 4 + r.nextDouble() * 16, z = 12 + r.nextDouble() * 24;
					double yaw = r.nextDouble() * Math.PI * 2, pitch = 0;
					for (int step = 0; step < 36; step++) {
						carve(x, y, z, 1.2 + r.nextDouble());
						yaw += (r.nextDouble() - 0.5) * 0.8;
						pitch = Math.max(-0.5, Math.min(0.5, pitch + (r.nextDouble() - 0.5) * 0.4));
						x = Math.max(11, Math.min(36, x + Math.cos(yaw) * Math.cos(pitch)));
						z = Math.max(11, Math.min(36, z + Math.sin(yaw) * Math.cos(pitch)));
						y = Math.max(3, Math.min(21, y + Math.sin(pitch)));
					}
				}
				// Ores in the rock.
				for (int i = 0; i < 150; i++) {
					BlockPos p = g(6 + r.nextInt(36), 2 + r.nextInt(36), 6 + r.nextInt(36));
					if (!level.getBlockState(p).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO)) continue;
					BlockState ore = p.getY() - deep.getY() < 32 ? Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState() : Blocks.DIAMOND_ORE.defaultBlockState();
					level.setBlock(p, ore, Block.UPDATE_CLIENTS);
				}
				caveA.addAll(viewIn(g(SX, 14, SZ), lo, hi, true));
				caveB.addAll(viewIn(g(32, 7, SZ), lo, hi, true));
			});
			sleep(40);
			then(() -> {
				m[0] = spy("SpyMiner", g(SX, 40, SZ), 0);
				o[0] = spy("SpyDeepFar", g(-30, 0, SZ), -90);
				// Flying, so the miner stays where it's put instead of dropping through the caves it digs into.
				fly(m[0]);
			});
			sleep(60);
			java.util.Set<BlockPos> okMiner = new java.util.HashSet<>(), okFar = new java.util.HashSet<>();
			int[] debugNotes = new int[1];
			Runnable checkAll = () -> {
				Spy miner = m[0], far = o[0];
				// What's in sight close by is real (the close look is redone every time the eye moves)...
				int w0 = bad[0];
				java.util.Set<BlockPos> sight = inSight(miner.player.getEyePosition(), CLOSE);
				bad[0] += wrong(miner, sight, exSeen);
				if (bad[0] > w0 && debugNotes[0]++ < 3) {
					Vec3 eye = miner.player.getEyePosition();
					StringBuilder d = new StringBuilder("dig miss at eye " + fmt(eye.x, eye.y, eye.z) + ":");
					for (BlockPos q : sight) {
						if (miner.clientBlock(q) == level.getBlockState(q)) continue;
						d.append(String.format(Locale.ROOT, " %s(d=%.1f,%s)", q.subtract(deep).toShortString(), Math.sqrt(Vec3.atCenterOf(q).distanceToSqr(eye)),
								level.getBlockState(q).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO) ? "solid" : "air"));
						if (d.length() < 200) {
							d.append(" WHY ").append(dev.wardenworks.antiesp.core.Caves.why(miner.player, q));
							// The cells on the way there, as the test sees them.
							for (net.minecraft.core.Direction dir : net.minecraft.core.Direction.values()) {
								BlockPos nb = q.relative(dir);
								d.append(" | ").append(dir.getSerializedName().charAt(0)).append(nb.subtract(deep).toShortString()).append(':')
										.append(level.getBlockState(nb).isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO) ? "S" : "A").append(dev.wardenworks.antiesp.core.Caves.hiddenAt(level, nb) ? "h" : "o")
										.append(Truth.pointClearlyVisible(level, eye, Vec3.atCenterOf(nb)) ? "v" : "-");
							}
						}
						if (d.length() > 1400) break;
					}
					note(d + " | " + dev.wardenworks.antiesp.core.Caves.debugSight(miner.player, miner.player.blockPosition()) + " budgetHits=" + AntiEsp.budgetHits);
				}
				// ...and nothing anyone couldn't have seen from where they were is.
				bad[1] += unseen(miner, lo.offset(-2, 0, -2), hi.offset(2, 2, 2), 0, okMiner, exMiner, true);
				bad[2] += unseen(far, lo.offset(-2, 0, -2), hi.offset(2, 2, 2), 0, okFar, exFar);
				bad[3]++;
			};
			then(() -> {
				checkAll.run();
				check("Deep caves: before digging, every cave and ore is stone for everyone", bad[1] == 0 && bad[2] == 0,
						"miner " + bad[1] + " " + exMiner + ", far " + bad[2] + " " + exFar);
				bad[0] = bad[1] = bad[2] = bad[3] = 0;
				exSeen.clear();
				exMiner.clear();
				exFar.clear();
			});
			long[] pk = new long[4];
			java.util.Map<String, Long> kinds = new java.util.HashMap<>();
			then(() -> {
				pk[0] = dev.wardenworks.antiesp.core.AntiEsp.ownPackets;
				pk[1] = m[0].packets;
				pk[2] = dev.wardenworks.antiesp.core.AntiEsp.view(m[0].player).ownPackets;
				pk[3] = dev.wardenworks.antiesp.core.AntiEsp.view(o[0].player).ownPackets;
				kinds.putAll(dev.wardenworks.antiesp.core.AntiEsp.ownByKind);
			});
			// Straight down, one block at a time.
			for (int y = 39; y >= 6; y--) {
				final int yy = y;
				then(() -> {
					dig(m[0], g(SX, yy, SZ));
					bad[4] += wrongNow(m[0], java.util.Set.of(g(SX, yy, SZ)), exNow);
					bad[5]++;
					bottom[0] = yy;
					place(m[0], g(SX, yy, SZ), 0);
				});
				sleep(3);
				then(checkAll);
				if (y == 11) {
					waitFor("Digging down into a cave: all of it you can see shows (out to 40 blocks)", 0, 30,
							() -> wrong(m[0], inSight(m[0].player.getEyePosition(), 40), new ArrayList<>()) == 0);
					then(() -> viz.add("shaft", vslice(m[0], SX)));
				}
			}
			// Then sideways, 2 high, through the second cave.
			for (int x = SX + 1; x <= SX + 14; x++) {
				final int xx = x;
				then(() -> {
					dig(m[0], g(xx, 7, SZ));
					dig(m[0], g(xx, 6, SZ));
					bad[4] += wrongNow(m[0], java.util.Set.of(g(xx, 7, SZ), g(xx, 6, SZ)), exNow);
					bad[5]++;
					place(m[0], g(xx, 6, SZ), -90);
				});
				sleep(3);
				then(checkAll);
				if (x == SX + 10) waitFor("Digging sideways into a cave: all of it you can see shows too", 0, 30,
						() -> wrong(m[0], inSight(m[0].player.getEyePosition(), 40), new ArrayList<>()) == 0);
			}
			then(() -> {
				check("Digging down into deepslate: everything you can see is real, every step", bad[0] == 0, bad[0] + " wrong over " + bad[3] + " steps " + exSeen);
				check("Breaking a block: what it opens up in sight is sent the same moment (not at the end of the tick)", bad[4] == 0,
						bad[4] + " wrong right after " + bad[5] + " breaks " + exNow);
				check("Digging into deepslate: nothing you can't see shows (no ores or caves in the walls)", bad[1] == 0, bad[1] + " leaked " + exMiner);
				check("Someone digging deep: a far player sees none of it", bad[2] == 0, bad[2] + " leaked " + exFar);
				int dug = 34 + 14 * 2;
				double own = (dev.wardenworks.antiesp.core.AntiEsp.ownPackets - pk[0]) / (double) dug, all = (m[0].packets - pk[1]) / (double) dug;
				java.util.Map<String, Long> by = new java.util.TreeMap<>();
				for (var en : dev.wardenworks.antiesp.core.AntiEsp.ownByKind.object2LongEntrySet()) {
					long d = en.getLongValue() - kinds.getOrDefault(en.getKey(), 0L);
					if (d > 0) by.put(en.getKey(), d);
				}
				double miner = (dev.wardenworks.antiesp.core.AntiEsp.view(m[0].player).ownPackets - pk[2]) / (double) dug;
				double far = (dev.wardenworks.antiesp.core.AntiEsp.view(o[0].player).ownPackets - pk[3]) / (double) dug;
				check("Digging: the digger gets at most 2 extra packets per block", miner <= 2.0,
						String.format(Locale.ROOT, "%.2f extra per block (%.2f per block in all, vanilla's included)", miner, all));
				check("Digging: a player far away gets at most 2 extra packets per block", far <= 2.0,
						String.format(Locale.ROOT, "%.2f extra per block; both together %.2f, by kind %s", far, own, by));
				viz.add("tunnel", hslice(m[0], 7));
				viz.add("tunnelFar", hslice(o[0], 7));
				viz.add("shaftFar", vslice(o[0], SX));
				Viz.save("deep", viz);
			});
			// A block that isn't really there: the miner goes away, the tunnel wall next to where it was is mined out of
			// its sight (so it keeps the stone), then it comes back and starts breaking that stone.
			BlockPos[] wall = new BlockPos[1];
			Vec3[] back = new Vec3[1];
			then(() -> {
				Spy mi = m[0];
				back[0] = mi.player.position();
				BlockPos eyeCell = BlockPos.containing(mi.player.getEyePosition());
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
					BlockPos w = eyeCell.relative(d);
					if (Truth.solid(level, w.getX(), w.getY(), w.getZ()) && dev.wardenworks.antiesp.core.Caves.hiddenAt(level, w) && mi.clientBlock(w) == level.getBlockState(w)) {
						wall[0] = w.immutable();
						break;
					}
				}
				if (wall[0] == null) return;
				place(mi, g(SX, 30, SZ), 0);
				level.setBlock(wall[0], Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
			});
			sleep(2);
			then(() -> {
				if (wall[0] == null) {
					fail("Breaking stone that isn't really there: no wall to test with", "");
					return;
				}
				Spy mi = m[0];
				boolean fake = mi.clientBlock(wall[0]) != level.getBlockState(wall[0]);
				mi.moveTo(back[0].x, back[0].y, back[0].z, 0, 0);
				var pl = mi.player;
				pl.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
				pl.gameMode.handleBlockBreakAction(wall[0], net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
						net.minecraft.core.Direction.getNearest(pl.getEyePosition().subtract(Vec3.atCenterOf(wall[0]))), level.getMaxBuildHeight(), 0);
				boolean fixed = mi.clientBlock(wall[0]) == level.getBlockState(wall[0]);
				pl.gameMode.handleBlockBreakAction(wall[0], net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
						net.minecraft.core.Direction.UP, level.getMaxBuildHeight(), 0);
				fly(mi);
				check("Breaking stone that isn't really there (air on the server): it goes away as soon as you start, it doesn't come back", fake && fixed,
						"had stone before: " + fake + ", real right after starting: " + fixed + " WHY " + dev.wardenworks.antiesp.core.Caves.why(pl, wall[0]));
			});
			standAndAim(m, () -> List.of(Vec3.atBottomCenterOf(g(SX, 20, SZ)), new Vec3(SX + 0.5, 13, SZ + 8.5).add(Vec3.atLowerCornerOf(deep)),
					new Vec3(32.5, 6, SZ + 5.5).add(Vec3.atLowerCornerOf(deep)), Vec3.atBottomCenterOf(g(SX + 7, 6, SZ)), Vec3.atBottomCenterOf(g(SX, 6, SZ))),
					5, "Digging into deepslate");
			breakAround(m, () -> List.of(new Vec3(SX + 0.5, 13, SZ + 8.5).add(Vec3.atLowerCornerOf(deep)), new Vec3(32.5, 6, SZ + 5.5).add(Vec3.atLowerCornerOf(deep)),
					Vec3.atBottomCenterOf(g(SX + 7, 6, SZ)), new Vec3(SX + 0.5, 13, SZ + 14.5).add(Vec3.atLowerCornerOf(deep))), 4, 20, "Digging into deepslate");
			then(() -> {
				for (Spy s : List.of(m[0], o[0])) {
					s.leave();
					spies.remove(s);
				}
			});
		}

		/** Side view of the deep block at x (rows from top to bottom, columns along z). */
		com.google.gson.JsonObject vslice(Spy s, int x) {
			com.google.gson.JsonObject o = new com.google.gson.JsonObject();
			com.google.gson.JsonArray client = new com.google.gson.JsonArray(), real = new com.google.gson.JsonArray();
			for (int y = 43; y >= -2; y--) {
				StringBuilder cr = new StringBuilder(), rr = new StringBuilder();
				for (int z = -4; z <= 51; z++) {
					BlockPos p = g(x, y, z);
					cr.append(deepCode(s.clientBlock(p), p));
					rr.append(deepCode(level.getBlockState(p), p));
				}
				client.add(cr.toString());
				real.add(rr.toString());
			}
			o.add("client", client);
			o.add("real", real);
			o.addProperty("px", s.player.getZ() - deep.getZ() + 4);
			o.addProperty("py", 43 - (s.player.getY() - deep.getY()));
			return o;
		}

		/** Top view of the deep block at height y. */
		com.google.gson.JsonObject hslice(Spy s, int y) {
			com.google.gson.JsonObject o = new com.google.gson.JsonObject();
			com.google.gson.JsonArray client = new com.google.gson.JsonArray(), real = new com.google.gson.JsonArray();
			for (int z = -4; z <= 51; z++) {
				StringBuilder cr = new StringBuilder(), rr = new StringBuilder();
				for (int x = -4; x <= 51; x++) {
					BlockPos p = g(x, y, z);
					cr.append(deepCode(s.clientBlock(p), p));
					rr.append(deepCode(level.getBlockState(p), p));
				}
				client.add(cr.toString());
				real.add(rr.toString());
			}
			o.add("client", client);
			o.add("real", real);
			o.addProperty("px", s.player.getX() - deep.getX() + 4);
			o.addProperty("py", s.player.getZ() - deep.getZ() + 4);
			return o;
		}

		char deepCode(@org.jspecify.annotations.Nullable BlockState st, BlockPos p) {
			if (st == null) return '?';
			if (st.isAir()) return '.';
			BlockState fill = dev.wardenworks.antiesp.core.Caves.fill(level, p.getY());
			if (st == fill && !level.getBlockState(p).is(st.getBlock())) return '#';
			if (st.is(Blocks.DIAMOND_ORE) || st.is(Blocks.DEEPSLATE_DIAMOND_ORE)) return 'D';
			if (st.is(Blocks.DEEPSLATE)) return 'd';
			if (st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.DIRT)) return 'g';
			return 'S';
		}

		// ------------------------------------------------------------ random walk test, entities

		static final class Walker implements Runnable {
			final Runner r;
			final Spy s;
			final BlockPos min, max;
			double tx, tz;

			Walker(Runner r, Spy s, BlockPos min, BlockPos max) {
				this.r = r;
				this.s = s;
				this.min = min;
				this.max = max;
				pick();
			}

			void pick() {
				tx = min.getX() + 1 + r.random.nextDouble() * (max.getX() - min.getX() - 2);
				tz = min.getZ() + 1 + r.random.nextDouble() * (max.getZ() - min.getZ() - 2);
			}

			boolean free(double x, double y, double z) {
				for (double dx : new double[] {-0.3, 0.3}) {
					for (double dz : new double[] {-0.3, 0.3}) {
						for (int dy = 0; dy <= 1; dy++) {
							BlockPos p = BlockPos.containing(x + dx, y + dy, z + dz);
							if (!r.level.getBlockState(p).getCollisionShape(r.level, p).isEmpty()) return false;
						}
					}
				}
				return true;
			}

			@Override
			public void run() {
				var p = s.player;
				double dx = tx - p.getX(), dz = tz - p.getZ();
				double d = Math.sqrt(dx * dx + dz * dz);
				if (d < 0.5) {
					pick();
					return;
				}
				double speed = 0.15 + r.random.nextDouble() * 0.15;
				double nx = p.getX() + dx / d * speed, nz = p.getZ() + dz / d * speed;
				if (!free(nx, p.getY(), nz)) {
					pick();
					return;
				}
				float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)) + r.random.nextGaussian() * 30);
				s.moveTo(nx, p.getY(), nz, yaw, (float) (r.random.nextGaussian() * 15));
			}
		}

		void maze(BlockPos min, BlockPos max, int pillars, int walls) {
			fill(min, max.offset(0, 6, 0), Blocks.AIR.defaultBlockState());
			int w = max.getX() - min.getX(), d = max.getZ() - min.getZ();
			for (int i = 0; i < pillars; i++) {
				BlockPos p = min.offset(1 + random.nextInt(w - 2), 0, 1 + random.nextInt(d - 2));
				fill(p, p.above(2 + random.nextInt(2)), Blocks.STONE.defaultBlockState());
			}
			BlockState[] mats = {Blocks.STONE.defaultBlockState(), Blocks.STONE.defaultBlockState(), Blocks.OAK_PLANKS.defaultBlockState(),
					Blocks.GLASS.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(), Blocks.OAK_FENCE.defaultBlockState()};
			for (int i = 0; i < walls; i++) {
				BlockPos p = min.offset(2 + random.nextInt(w - 4), 0, 2 + random.nextInt(d - 4));
				boolean alongX = random.nextBoolean();
				int len = 3 + random.nextInt(7);
				BlockPos e = alongX ? p.offset(Math.min(len, max.getX() - p.getX() - 1), 0, 0) : p.offset(0, 0, Math.min(len, max.getZ() - p.getZ() - 1));
				fill(p, e.above(2 + random.nextInt(2)), mats[random.nextInt(mats.length)]);
			}
		}

		void fuzzEntities() {
			BlockPos min = at(200, 0, -24), max = at(248, 0, 24);
			List<Entity> mobs = new ArrayList<>();
			List<Spy> walkers = new ArrayList<>();
			int ticks = 1200;
			int grace = AntiEsp.config.hideDelayTicks + 12;
			// counters[viewer][target]
			int[][][] hiddenRun = new int[1][][], visibleRun = new int[1][][];
			int[] leaks = new int[1], missed = new int[1], hiddenTicks = new int[1], pairTicks = new int[1], leakExamples = new int[1], missExamples = new int[1];
			java.util.Map<Integer, Vec3[]> moves = new java.util.HashMap<>(); // per target: last position, last two moves
			java.util.Map<String, Vec3> lastEye = new java.util.HashMap<>(); // things move one after another in a tick, so sight from here counts too
			List<String> examples = new ArrayList<>();
			com.google.gson.JsonArray frames = new com.google.gson.JsonArray();
			com.google.gson.JsonObject vizE = new com.google.gson.JsonObject();
			then(() -> {
				AntiEsp.config.thirdPersonCameras = false;
				AntiEsp.config.predictMovement = false;
				AntiEsp.config.entityPadding = 0;
				for (int cx = -2; cx <= 5; cx++) for (int cz = -3; cz <= 3; cz++) level.getChunk(((o.getX() + 200) >> 4) + cx, (o.getZ() >> 4) + cz);
				maze(min, max, 90, 40);
				for (int i = 0; i < 8; i++) {
					Husk h = EntityType.HUSK.create(level);
					BlockPos p;
					do {
						p = min.offset(1 + random.nextInt(46), 0, 1 + random.nextInt(46));
					} while (!level.getBlockState(p).isAir() || !level.getBlockState(p.above()).isAir());
					h.moveTo(p.getX() + 0.5, p.getY(), p.getZ() + 0.5, random.nextFloat() * 360, 0);
					h.setNoAi(true);
					h.setSilent(true);
					h.setPersistenceRequired();
					level.addFreshEntity(h);
					mobs.add(h);
				}
				if (a == null) { // run on its own
					a = spy("SpyA", min.offset(5, 0, 5), 0);
					b = spy("SpyB", min.offset(40, 0, 5), 0);
				}
				walkers.add(a);
				walkers.add(b);
				walkers.add(spy("SpyD", min.offset(40, 0, 40), 0));
				walkers.add(spy("SpyE", min.offset(5, 0, 40), 0));
				int k = 0;
				for (Spy s : walkers) {
					BlockPos start;
					do {
						start = min.offset(1 + random.nextInt(46), 0, 1 + random.nextInt(46));
					} while (!level.getBlockState(start).isAir() || !level.getBlockState(start.above()).isAir());
					place(s, start, random.nextFloat() * 360);
					s.walker = new Walker(this, s, min, max);
					s.keepAll = false;
					k++;
				}
				int n = walkers.size(), m = n + mobs.size();
				hiddenRun[0] = new int[n][m];
				visibleRun[0] = new int[n][m];
				vizE.add("blocks", Viz.area(level, min, max));
				vizE.add("size", Viz.arr(max.getX() - min.getX(), max.getZ() - min.getZ()));
				com.google.gson.JsonArray names = new com.google.gson.JsonArray();
				for (Spy s : walkers) names.add(s.name);
				for (int i = 0; i < mobs.size(); i++) names.add("Husk " + (i + 1));
				vizE.add("names", names);
			});
			sleep(60); // let chunks arrive
			every(ticks, age -> {
				int n = walkers.size();
				com.google.gson.JsonObject frame = new com.google.gson.JsonObject();
				com.google.gson.JsonArray pos = new com.google.gson.JsonArray(), km = new com.google.gson.JsonArray(), vm = new com.google.gson.JsonArray();
				for (int t = 0; t < n + mobs.size(); t++) {
					Entity e = t < n ? walkers.get(t).player : mobs.get(t - n);
					pos.add(Viz.arr(Math.round((e.getX() - min.getX()) * 100) / 100.0, Math.round((e.getZ() - min.getZ()) * 100) / 100.0, Math.round(e.getYHeadRot())));
				}
				for (int v = 0; v < n; v++) {
					Spy viewer = walkers.get(v);
					int kBits = 0, vBits = 0;
					for (int t = 0; t < n + mobs.size(); t++) {
						Entity target = t < n ? walkers.get(t).player : mobs.get(t - n);
						if (target == viewer.player) continue;
						if (viewer.known.contains(target.getId())) kBits |= 1 << t;
						if (Truth.boxVisible(level, viewer.player.getEyePosition(), target.getBoundingBox())) vBits |= 1 << t;
					}
					km.add(kBits);
					vm.add(vBits);
				}
				frame.addProperty("t", age);
				frame.add("p", pos);
				frame.add("k", km);
				frame.add("v", vm);
				for (int t = 0; t < n; t++) {
					Vec3 at = walkers.get(t).player.position();
					Vec3[] mv = moves.get(t);
					moves.put(t, mv == null ? new Vec3[]{at, Vec3.ZERO, Vec3.ZERO} : new Vec3[]{at, at.subtract(mv[0]), mv[1]});
				}
				frames.add(frame);
				for (int v = 0; v < n; v++) {
					Spy viewer = walkers.get(v);
					Vec3 eye = viewer.player.getEyePosition();
					for (int t = 0; t < n + mobs.size(); t++) {
						Entity target = t < n ? walkers.get(t).player : mobs.get(t - n);
						if (target == viewer.player) continue;
						// They're looked for where they'll be in 2 ticks (one tick without a move doesn't count as stopping).
						Vec3[] mv = moves.get(t);
						AABB box = target.getBoundingBox();
						if (mv != null) box = box.minmax(target.getBoundingBox().expandTowards(mv[1].scale(2))).minmax(target.getBoundingBox().expandTowards(mv[2].scale(2)));
						double dist = Math.sqrt(box.distanceToSqr(eye));
						boolean anyVisible = dist <= AntiEsp.config.alwaysVisibleDistance + 0.5 || Truth.boxVisible(level, eye, box)
								|| target instanceof net.minecraft.world.entity.player.Player && dist < 64 && tagVisible(level, eye, box);
						Vec3 before = lastEye.get(viewer.name);
						if (!anyVisible && before != null) {
							anyVisible = Truth.boxVisible(level, before, box)
									|| target instanceof net.minecraft.world.entity.player.Player && dist < 64 && tagVisible(level, before, box);
						}
						boolean centerVisible = Truth.pointVisible(level, eye, target.getBoundingBox().getCenter());
						hiddenRun[0][v][t] = anyVisible ? 0 : hiddenRun[0][v][t] + 1;
						visibleRun[0][v][t] = centerVisible ? visibleRun[0][v][t] + 1 : 0;
						boolean known = viewer.known.contains(target.getId());
						pairTicks[0]++;
						if (!known) hiddenTicks[0]++;
						if (hiddenRun[0][v][t] >= grace && known) {
							leaks[0]++;
							if (leakExamples[0] < 6 && hiddenRun[0][v][t] == grace) {
								leakExamples[0]++;
								examples.add("LEAK " + viewer.name + " saw " + target.getName().getString() + " hidden for " + hiddenRun[0][v][t] + " ticks at " + fmt(target.getX(), target.getY(), target.getZ()) + " from " + fmt(eye.x, eye.y, eye.z) + " | " + AntiEsp.explain(viewer.player, target));
							}
						}
						if (visibleRun[0][v][t] >= 10 && !known) {
							missed[0]++;
							if (missExamples[0] < 6 && visibleRun[0][v][t] == 10) {
								missExamples[0]++;
								examples.add("MISS " + viewer.name + " couldn't see " + target.getName().getString() + " in plain view for " + visibleRun[0][v][t] + " ticks at " + fmt(target.getX(), target.getY(), target.getZ()) + " from " + fmt(eye.x, eye.y, eye.z) + " | " + AntiEsp.explain(viewer.player, target));
							}
						}
					}
					lastEye.put(viewer.name, eye);
				}
			});
			then(() -> {
				for (Spy s : walkers) s.walker = null;
				check("Random walk (" + ticks + " ticks, 4 players + 8 mobs in a maze): nothing hidden ever leaks", leaks[0] == 0, leaks[0] + " leaking pair-ticks");
				check("Random walk: everything in plain view is shown", missed[0] == 0, missed[0] + " missing pair-ticks");
				vizE.add("frames", frames);
				vizE.addProperty("leaks", leaks[0]);
				vizE.addProperty("missed", missed[0]);
				vizE.addProperty("pairTicks", pairTicks[0]);
				vizE.addProperty("hiddenTicks", hiddenTicks[0]);
				Viz.save("fuzz_entities", vizE);
				note(String.format(Locale.ROOT, "%d pair-ticks checked, %.0f%% of them hidden", pairTicks[0], 100.0 * hiddenTicks[0] / Math.max(1, pairTicks[0])));
				for (String e : examples) note(e);
				for (Entity e : mobs) e.discard();
				AntiEsp.config.thirdPersonCameras = true;
				AntiEsp.config.predictMovement = true;
				AntiEsp.config.entityPadding = 0.3;
			});
		}

		// ------------------------------------------------------------ random walk test, blocks

		void fuzzBlocks() {
			BlockPos min = at(-248, 0, -24), max = at(-200, 0, 24);
			List<BlockPos> chests = new ArrayList<>(), late = new ArrayList<>(), buried = new ArrayList<>();
			List<Spy> walkers = new ArrayList<>();
			int ticks = 1200;
			int[] wrongReveal = new int[1], missed = new int[1], buriedLeak = new int[1], revealed = new int[1];
			List<String> examples = new ArrayList<>();
			java.util.Map<String, boolean[]> ever = new java.util.HashMap<>();
			java.util.Map<String, Vec3> lastEye = new java.util.HashMap<>();
			java.util.Map<String, int[]> run = new java.util.HashMap<>();
			java.util.Map<String, int[]> firstSeen = new java.util.HashMap<>(), firstShown = new java.util.HashMap<>();
			java.util.Map<String, com.google.gson.JsonArray> paths = new java.util.HashMap<>();
			then(() -> {
				AntiEsp.config.thirdPersonCameras = false;
				AntiEsp.config.predictMovement = false;
				for (int cx = -5; cx <= 2; cx++) for (int cz = -3; cz <= 3; cz++) level.getChunk(((o.getX() - 200) >> 4) + cx, (o.getZ() >> 4) + cz);
				// Solid ground again under it: an earlier test can leave a hole here, and a barrel next to that isn't buried.
				fill(min.offset(-2, -3, -2), max.offset(2, -2, 2), Blocks.DIRT.defaultBlockState());
				fill(min.offset(-2, -1, -2), max.offset(2, -1, 2), Blocks.GRASS_BLOCK.defaultBlockState());
				maze(min, max, 80, 45);
				for (int i = 0; i < 40; i++) {
					BlockPos p;
					do {
						p = min.offset(1 + random.nextInt(46), 0, 1 + random.nextInt(46));
					} while (!level.getBlockState(p).isAir() || tooClose(p, chests) || tooClose(p, late));
					(i < 28 ? chests : late).add(p);
				}
				for (BlockPos p : chests) level.setBlock(p, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				for (int i = 0; i < 8; i++) {
					BlockPos p = min.offset(1 + random.nextInt(46), -2, 1 + random.nextInt(46));
					level.setBlock(p, Blocks.BARREL.defaultBlockState(), Block.UPDATE_ALL);
					buried.add(p);
				}
				Spy f = new Spy(server, "SpyF");
				Spy g = new Spy(server, "SpyG");
				for (Spy s : List.of(f, g)) {
					for (BlockPos p : chests) s.watch(p);
					for (BlockPos p : late) s.watch(p);
					for (BlockPos p : buried) s.watch(p);
					BlockPos start;
					do {
						start = min.offset(1 + random.nextInt(46), 0, 1 + random.nextInt(46));
					} while (!level.getBlockState(start).isAir() || !level.getBlockState(start.above()).isAir());
					s.join(level, start.getX() + 0.5, start.getY(), start.getZ() + 0.5, random.nextFloat() * 360, 0);
					s.keepAll = false;
					spies.add(s);
					walkers.add(s);
					ever.put(s.name, new boolean[chests.size() + late.size()]);
					run.put(s.name, new int[chests.size() + late.size()]);
					firstSeen.put(s.name, new int[chests.size() + late.size()]);
					firstShown.put(s.name, new int[chests.size() + late.size()]);
					java.util.Arrays.fill(firstSeen.get(s.name), -1);
					java.util.Arrays.fill(firstShown.get(s.name), -1);
					paths.put(s.name, new com.google.gson.JsonArray());
				}
			});
			sleep(60);
			then(() -> {
				for (BlockPos p : late) level.setBlock(p, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				for (Spy s : walkers) {
					lastEye.put(s.name, s.player.getEyePosition());
					s.walker = new Walker(this, s, min, max);
				}
			});
			every(ticks, age -> {
				List<BlockPos> allChests = new ArrayList<>(chests);
				allChests.addAll(late);
				for (Spy s : walkers) {
					Vec3 eye = s.player.getEyePosition();
					boolean[] ev = ever.get(s.name);
					int[] rn = run.get(s.name);
					int[] fs = firstSeen.get(s.name), fw = firstShown.get(s.name);
					paths.get(s.name).add(Viz.arr(Math.round((s.player.getX() - min.getX()) * 100) / 100.0, Math.round((s.player.getZ() - min.getZ()) * 100) / 100.0));
					for (int i = 0; i < allChests.size(); i++) {
						BlockPos p = allChests.get(i);
						if (!level.getBlockState(p).is(Blocks.CHEST)) continue;
						double d = Math.sqrt(new AABB(p).distanceToSqr(eye));
						boolean near = d <= AntiEsp.config.blockAlwaysVisibleDistance + 0.01;
						if (near || Truth.blockVisible(level, eye, p, false) || !ev[i] && Truth.blockVisible(level, lastEye.get(s.name), p, false)) ev[i] = true;
						rn[i] = Truth.blockVisible(level, eye, p, true) ? rn[i] + 1 : 0;
						BlockState client = s.clientBlock(p);
						boolean shown = client != null && client.is(Blocks.CHEST);
						if (ev[i] && fs[i] < 0) fs[i] = age;
						if (shown && fw[i] < 0) fw[i] = age;
						if (shown && !ev[i]) {
							wrongReveal[0]++;
							if (examples.size() < 6) examples.add("LEAK " + s.name + " got chest at " + p.toShortString() + " without ever seeing it");
						}
						if (rn[i] >= 40 && !shown) {
							missed[0]++;
							if (examples.size() < 6) examples.add("MISS " + s.name + " chest at " + p.toShortString() + " in view for " + rn[i] + " ticks, client has " + client);
						}
					}
					for (BlockPos p : buried) {
						BlockState client = s.clientBlock(p);
						if (client != null && client.is(Blocks.BARREL)) buriedLeak[0]++;
					}
					lastEye.put(s.name, eye);
				}
			});
			then(() -> {
				for (Spy s : walkers) {
					s.walker = null;
					for (BlockPos p : chests) if (s.clientBlock(p) != null && s.clientBlock(p).is(Blocks.CHEST)) revealed[0]++;
					for (BlockPos p : late) if (s.clientBlock(p) != null && s.clientBlock(p).is(Blocks.CHEST)) revealed[0]++;
				}
				check("Random walk (" + ticks + " ticks, 40 chests): no chest is ever sent before it was in sight", wrongReveal[0] == 0, wrongReveal[0] + " bad chest-ticks");
				check("Random walk: chests in plain view get shown", missed[0] == 0, missed[0] + " missing chest-ticks");
				check("Random walk: buried barrels are never sent", buriedLeak[0] == 0, buriedLeak[0] + " leaking ticks");
				com.google.gson.JsonObject vb = new com.google.gson.JsonObject();
				vb.add("blocks", Viz.area(level, min, max));
				vb.add("size", Viz.arr(max.getX() - min.getX(), max.getZ() - min.getZ()));
				com.google.gson.JsonArray cj = new com.google.gson.JsonArray();
				for (BlockPos p : chests) cj.add(Viz.arr(p.getX() - min.getX(), p.getZ() - min.getZ(), 0));
				for (BlockPos p : late) cj.add(Viz.arr(p.getX() - min.getX(), p.getZ() - min.getZ(), 1));
				vb.add("chests", cj);
				com.google.gson.JsonArray bj = new com.google.gson.JsonArray();
				for (BlockPos p : buried) {
					com.google.gson.JsonArray e = Viz.arr(p.getX() - min.getX(), p.getZ() - min.getZ());
					for (Spy s : walkers) e.add(s.clientBlock(p) == null ? "not sent" : Viz.id(s.clientBlock(p)));
					bj.add(e);
				}
				vb.add("buried", bj);
				com.google.gson.JsonObject spiesJ = new com.google.gson.JsonObject();
				for (Spy s : walkers) {
					com.google.gson.JsonObject sj = new com.google.gson.JsonObject();
					sj.add("path", paths.get(s.name));
					com.google.gson.JsonArray a1 = new com.google.gson.JsonArray(), a2 = new com.google.gson.JsonArray();
					for (int x : firstSeen.get(s.name)) a1.add(x);
					for (int x : firstShown.get(s.name)) a2.add(x);
					sj.add("firstSeen", a1);
					sj.add("firstShown", a2);
					spiesJ.add(s.name, sj);
				}
				vb.add("spies", spiesJ);
				vb.addProperty("wrongReveal", wrongReveal[0]);
				vb.addProperty("missed", missed[0]);
				vb.addProperty("buriedLeak", buriedLeak[0]);
				Viz.save("fuzz_blocks", vb);
				note(revealed[0] + " of " + 2 * (chests.size() + late.size()) + " chest views ended up revealed (the rest were never in sight)");
				for (String e : examples) note(e);
				AntiEsp.config.thirdPersonCameras = true;
				AntiEsp.config.predictMovement = true;
			});
		}

		private static boolean tooClose(BlockPos p, List<BlockPos> others) {
			for (BlockPos q : others) if (q.distManhattan(p) <= 1) return true;
			return false;
		}

		// ------------------------------------------------------------ performance

		void performance() {
			BlockPos min = at(-24, 0, 200), max = at(56, 0, 280);
			List<Spy> crowd = new ArrayList<>();
			List<Entity> mobs = new ArrayList<>();
			int ticks = 400;
			long[] on = new long[2], off = new long[2], pkt = new long[4];
			com.google.gson.JsonArray offT = new com.google.gson.JsonArray(), onT = new com.google.gson.JsonArray(), espT = new com.google.gson.JsonArray();
			then(() -> {
				for (int cx = -3; cx <= 6; cx++) for (int cz = 11; cz <= 19; cz++) level.getChunk((o.getX() >> 4) + cx, (o.getZ() >> 4) + cz);
				maze(min, max, 250, 120);
				for (int i = 0; i < 30; i++) {
					BlockPos p;
					do {
						p = min.offset(1 + random.nextInt(78), 0, 1 + random.nextInt(78));
					} while (!level.getBlockState(p).isAir() || !level.getBlockState(p.above()).isAir());
					Spy s = spy("Load" + i, p, random.nextFloat() * 360);
					s.keepAll = false;
					s.model = false;
					crowd.add(s);
				}
				for (int i = 0; i < 300; i++) {
					Husk h = EntityType.HUSK.create(level);
					BlockPos p = min.offset(1 + random.nextInt(78), 0, 1 + random.nextInt(78));
					h.moveTo(p.getX() + 0.5, p.getY() + 3, p.getZ() + 0.5, random.nextFloat() * 360, 0);
					h.setNoAi(true);
					h.setSilent(true);
					h.setPersistenceRequired();
					level.addFreshEntity(h);
					mobs.add(h);
				}
				for (int i = 0; i < 120; i++) {
					BlockPos p = min.offset(1 + random.nextInt(78), 0, 1 + random.nextInt(78));
					if (level.getBlockState(p).isAir()) level.setBlock(p, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
				}
			});
			sleep(100);
			then(() -> {
				for (Spy s : crowd) s.walker = new Walker(this, s, min, max);
				AntiEsp.config.enabled = false;
				for (Spy s : crowd) pkt[0] -= s.packets;
			});
			every(ticks, age -> {
				long last = lastTickTime();
				off[0] += last;
				off[1]++;
				offT.add(Math.round(last / 1e4) / 100.0);
			});
			then(() -> {
				for (Spy s : crowd) pkt[0] += s.packets;
				AntiEsp.config.enabled = true;
			});
			sleep(40);
			then(() -> {
				for (Spy s : crowd) pkt[1] -= s.packets;
				pkt[2] = AntiEsp.ownPackets;
			});
			every(ticks, age -> {
				long last = lastTickTime();
				on[0] += last;
				on[1]++;
				onT.add(Math.round(last / 1e4) / 100.0);
				espT.add(Math.round(AntiEsp.lastTickNanos / 1e4) / 100.0);
			});
			then(() -> {
				for (Spy s : crowd) pkt[1] += s.packets;
				pkt[3] = AntiEsp.ownPackets - pkt[2];
				for (Spy s : crowd) s.walker = null;
				double offMs = off[0] / (double) Math.max(1, off[1]) / 1e6, onMs = on[0] / (double) Math.max(1, on[1]) / 1e6;
				note(String.format(Locale.ROOT, "Load test: 30 players walking + 300 mobs + 120 chests in a maze, %d ticks each", ticks));
				note(String.format(Locale.ROOT, "Server tick without Anti-ESP: %.2f ms, with Anti-ESP: %.2f ms", offMs, onMs));
				com.google.gson.JsonObject stats = new com.google.gson.JsonObject();
				for (var e : AntiEsp.stats().entrySet()) {
					note(e.getKey() + ": " + e.getValue());
					stats.addProperty(e.getKey(), String.valueOf(e.getValue()));
				}
				com.google.gson.JsonObject vp = new com.google.gson.JsonObject();
				vp.add("serverOff", offT);
				vp.add("serverOn", onT);
				vp.add("antiEsp", espT);
				vp.add("stats", stats);
				vp.addProperty("budgetMs", AntiEsp.config.tickBudgetMs);
				vp.addProperty("checks", AntiEsp.checks);
				vp.addProperty("skips", AntiEsp.skips);
				Viz.save("performance", vp);
				check("Load test: Anti-ESP adds less than 5 ms per tick", onMs - offMs < 5.0, String.format(Locale.ROOT, "+%.2f ms", onMs - offMs));
				double perOff = pkt[0] / 30.0 / (ticks / 20.0), perOn = pkt[1] / 30.0 / (ticks / 20.0), own = pkt[3] / 30.0 / (ticks / 20.0);
				vp.addProperty("packetsOff", perOff);
				vp.addProperty("packetsOn", perOn);
				vp.addProperty("packetsOwn", own);
				Viz.save("performance", vp);
				check("Load test: players get no more packets with Anti-ESP than without", perOn <= perOff * 1.05,
						String.format(Locale.ROOT, "%.0f packets/s per player with, %.0f without (%.1f/s of them sent by Anti-ESP itself)", perOn, perOff, own));
				for (Entity e : mobs) e.discard();
			});
		}

		/** The last finished tick's time (the current tick isn't written yet at end-of-tick). */
		long lastTickTime() {
			long[] t = server.getTickTimesNanos();
			return t[Math.floorMod(server.getTickCount() - 1, t.length)];
		}

		static String fmt(double x, double y, double z) {
			return String.format(Locale.ROOT, "(%.1f, %.1f, %.1f)", x, y, z);
		}

		static String describe(List<Spy.Seen> seen) {
			List<String> names = new ArrayList<>();
			for (Spy.Seen s : seen) {
				if (names.size() >= 8) break;
				names.add(s.packet().getClass().getSimpleName());
			}
			return names.toString();
		}
	}

	/** Where a player's name tag is drawn: over the middle of the box, 0.5 to 0.8 above the top, about a block wide. */
	/** Any of a name tag in sight? The corners of where it can be, and the strip itself, turned to the eye. */
	static boolean tagVisible(ServerLevel level, Vec3 eye, AABB box) {
		AABB tag = nameTag(box);
		if (Truth.boxVisible(level, eye, tag)) return true;
		Vec3 c = tag.getCenter();
		double dx = c.x - eye.x, dz = c.z - eye.z, len = Math.sqrt(dx * dx + dz * dz);
		if (len < 1e-6) return false;
		for (int i = -4; i <= 4; i++) {
			for (int j = 0; j <= 2; j++) {
				if (Truth.pointVisible(level, eye, new Vec3(c.x - dz / len * i / 8, tag.minY + 0.15 * j, c.z + dx / len * i / 8))) return true;
			}
		}
		return false;
	}

	static AABB nameTag(AABB box) {
		double cx = (box.minX + box.maxX) / 2, cz = (box.minZ + box.maxZ) / 2;
		return new AABB(cx - 0.5, box.maxY + 0.5, cz - 0.5, cx + 0.5, box.maxY + 0.8, cz + 0.5);
	}
}
