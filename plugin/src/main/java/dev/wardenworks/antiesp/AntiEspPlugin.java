package dev.wardenworks.antiesp;

import com.github.retrooper.packetevents.PacketEvents;
import dev.wardenworks.antiesp.cmd.AntiEspCommand;
import dev.wardenworks.antiesp.core.AntiEsp;
import dev.wardenworks.antiesp.core.Caves;
import dev.wardenworks.antiesp.core.PacketHandler;
import dev.wardenworks.antiesp.core.Platform;
import dev.wardenworks.antiesp.core.TickEnd;
import dev.wardenworks.antiesp.world.BlockTable;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Bukkit entry point: sets up PacketEvents (bundled), the block table, the listeners and the tick. */
public final class AntiEspPlugin extends JavaPlugin implements Listener {
	@Override
	public void onLoad() {
		PacketEvents.setAPI(SpigotPacketEventsBuilder.build(this));
		PacketEvents.getAPI().getSettings().checkForUpdates(false).bStats(false);
		PacketEvents.getAPI().load();
	}

	@Override
	public void onEnable() {
		PacketEvents.getAPI().init();
		BlockTable.build(getLogger());
		AntiEsp.init(this, getDataFolder().toPath().resolve("wardenworks-anti-esp.json"));
		PacketEvents.getAPI().getEventManager().registerListener(new PacketHandler());
		getServer().getPluginManager().registerEvents(this, this);
		PluginCommand cmd = getCommand("antiesp");
		if (cmd != null) {
			AntiEspCommand c = new AntiEspCommand();
			cmd.setExecutor(c);
			cmd.setTabCompleter(c);
		}
		if (!Platform.FOLIA) {
			Bukkit.getScheduler().runTaskTimer(this, AntiEsp::tickAll, 1L, 1L);
			if (Platform.PAPER) getServer().getPluginManager().registerEvents(new TickEnd(), this);
		}
		for (Player p : Bukkit.getOnlinePlayers()) join(p);
		Stats.start(this);
		getLogger().info("[Anti-ESP] Running on " + Bukkit.getName() + " " + Bukkit.getBukkitVersion()
				+ (Platform.FOLIA ? " (Folia: one task per player)" : "") + (AntiEsp.locatorBar ? ", locator bar on" : "") + ".");
		if (!Bukkit.getOnlinePlayers().isEmpty()) {
			getLogger().warning("[Anti-ESP] Loaded while players are online: they keep what they already have until they rejoin.");
		}
	}

	/** Just before this plugin is turned off: once it is, Bukkit no longer lets it show players again. */
	@EventHandler
	public void onTurnOff(PluginDisableEvent e) {
		if (e.getPlugin() == this) AntiEsp.stop();
	}

	@Override
	public void onDisable() {
		Stats.stop();
		AntiEsp.stop();
		PacketEvents.getAPI().terminate();
	}

	private void join(Player p) {
		AntiEsp.joined(p);
		if (Platform.FOLIA) Platform.everyTick(this, p);
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onJoin(PlayerJoinEvent e) {
		join(e.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onQuit(PlayerQuitEvent e) {
		AntiEsp.quit(e.getPlayer());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onWorldUnload(WorldUnloadEvent e) {
		AntiEsp.worldUnloaded(e.getWorld());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onDamage(EntityDamageByEntityEvent e) {
		Entity attacker = e.getDamager();
		if (attacker instanceof Projectile pr && pr.getShooter() instanceof Entity shooter) attacker = shooter;
		// Crystals, TNT: whoever set it off.
		if (e.getDamageSource().getCausingEntity() instanceof Player by) attacker = by;
		Entity victim = e.getEntity();
		AntiEsp.hit(attacker instanceof Player p ? p : null, attacker.getEntityId(), victim instanceof Player p ? p : null, victim.getEntityId());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onFish(PlayerFishEvent e) {
		if (e.getState() == PlayerFishEvent.State.FISHING) AntiEsp.cast(e.getPlayer(), e.getHook());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onBreak(BlockBreakEvent e) {
		Block b = e.getBlock();
		Caves.broke(e.getPlayer(), b.getX(), b.getY(), b.getZ());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onDamageBlock(BlockDamageEvent e) {
		Block b = e.getBlock();
		Caves.aimedAt(e.getPlayer(), b.getX(), b.getY(), b.getZ());
		Caves.digStarted(e.getPlayer(), b.getX(), b.getY(), b.getZ(), e.getInstaBreak());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onStopDigging(BlockDamageAbortEvent e) {
		Block b = e.getBlock();
		Caves.digStopped(e.getPlayer(), b.getX(), b.getY(), b.getZ());
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onInteract(PlayerInteractEvent e) {
		Block b = e.getClickedBlock();
		if (b == null || (e.getAction() != Action.RIGHT_CLICK_BLOCK && e.getAction() != Action.LEFT_CLICK_BLOCK)) return;
		Caves.aimedAt(e.getPlayer(), b.getX(), b.getY(), b.getZ());
	}
}
