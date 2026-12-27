package dev.wardenworks.antiesp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import dev.wardenworks.antiesp.core.AntiEsp;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/**
 * Anonymous usage stats, so WardenWorks can count how many servers use Anti-ESP (same as the Fabric mod).
 * Shortly after the server starts and then every 30 minutes, this sends a random server id (made once and kept in
 * the config), the plugin's version, the Minecraft version, the server software and the number of players online.
 * Nothing else: no IP addresses, player names or chat. Runs on its own thread and never affects the game;
 * "stats": false turns it off.
 */
public final class Stats {
	/** Where stats go: the WardenWorks stats receiver (the Discord bot). Empty = nowhere. */
	public static final String ADDRESS = "http://fi13.bot-hosting.cloud:26025";

	static final String MOD_ID = "wardenworks_antiesp";
	static final String ANTI_CHEAT_ID = "wardenworks_anticheat";
	private static final String ANTI_CHEAT = "WardenWorksAntiCheat";
	/** After the Anti-Cheat's own ping (10 s): that one only lists itself, and the last ping is what counts. */
	private static final long FIRST_DELAY_SECONDS = 30;
	/** Nobody is on yet right after a restart, so the player count is sent once more when they had time to join. */
	private static final long SECOND_DELAY_SECONDS = 5 * 60;
	private static final long EVERY_SECONDS = 30 * 60;
	private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{8,64}");
	private static final Pattern MC = Pattern.compile("^\\d+(\\.\\d+){1,2}");

	private static ScheduledExecutorService timer;
	private static HttpClient client;
	private static boolean failing;

	private Stats() {
	}

	public static synchronized void start(Plugin plugin) {
		stop();
		// Self tests never send anything, unless they're told where to.
		if (Boolean.getBoolean("wardenworks.selftest") && System.getProperty("wardenworks.stats.url") == null) return;
		if (AntiEsp.config.stats && url(AntiEsp.config.statsUrl) != null) {
			plugin.getLogger().info("[Anti-ESP] Sending anonymous usage stats (server and player count). Turn off with \"stats\": false in the config.");
		}
		timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "WardenWorks Anti-ESP stats");
			t.setDaemon(true);
			return t;
		});
		timer.scheduleAtFixedRate(() -> ping(plugin), FIRST_DELAY_SECONDS, EVERY_SECONDS, TimeUnit.SECONDS);
		timer.schedule(() -> ping(plugin), SECOND_DELAY_SECONDS, TimeUnit.SECONDS);
	}

	public static synchronized void stop() {
		if (timer != null) {
			timer.shutdownNow();
			timer = null;
		}
	}

	/** The full ping address, or null when there's nowhere to send to. */
	static String url(String fromConfig) {
		String u = System.getProperty("wardenworks.stats.url");
		if (u == null) u = fromConfig == null || fromConfig.isBlank() ? ADDRESS : fromConfig;
		u = u.trim();
		while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
		if (u.isEmpty()) return null;
		return u.endsWith("/v1/ping") ? u : u + "/v1/ping";
	}

	private static void ping(Plugin plugin) {
		Logger log = plugin.getLogger();
		try {
			Config c = AntiEsp.config; // read each time, so /antiesp reload counts
			String url = url(c.statsUrl);
			if (!c.stats || url == null) return;
			Map<String, String> mods = new LinkedHashMap<>();
			mods.put(MOD_ID, plugin.getDescription().getVersion().split("\\+")[0]);
			String id = c.statsServerId;
			// The Anti-Cheat has an id of its own. Both under that one, or a server with both would count as two.
			Plugin ac = Bukkit.getPluginManager().getPlugin(ANTI_CHEAT);
			if (ac != null && ac.isEnabled()) {
				String theirs = antiCheatId(ac.getDataFolder().toPath().resolve("config.json"));
				if (theirs != null) {
					id = theirs;
					mods.put(ANTI_CHEAT_ID, ac.getDescription().getVersion().split("\\+")[0]);
				}
			}
			int code = send(url, body(id, mods, minecraft(Bukkit.getBukkitVersion()), software(Bukkit.getName()), Bukkit.getOnlinePlayers().size()));
			if (code / 100 == 2) {
				if (failing) log.info("[Anti-ESP] Usage stats are being sent again.");
				failing = false;
			} else {
				failed(log, "the stats server answered " + code);
			}
		} catch (Throwable t) {
			// Stopped in the middle of one: nothing to tell.
			if (t instanceof InterruptedException) return;
			failed(log, t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage()));
		}
	}

	private static void failed(Logger log, String why) {
		if (!failing) log.info("[Anti-ESP] Couldn't send usage stats (" + why + "). Trying again later.");
		failing = true;
	}

	/** The server id the Anti-Cheat reports with, or null when its stats are off or go somewhere else. */
	static String antiCheatId(Path file) {
		try {
			JsonReader jr = new JsonReader(new StringReader(Files.readString(file, StandardCharsets.UTF_8)));
			jr.setLenient(true); // allows // comments
			JsonObject o = new Gson().fromJson(jr, JsonObject.class);
			if (o == null || !o.has("stats") || !o.get("stats").getAsBoolean()) return null;
			if (o.has("statsUrl") && !o.get("statsUrl").getAsString().isBlank()) return null;
			String id = o.has("statsServerId") ? o.get("statsServerId").getAsString() : "";
			return ID.matcher(id).matches() ? id : null;
		} catch (Exception e) {
			return null;
		}
	}

	/** "1.21.11-R0.1-SNAPSHOT" -> "1.21.11" */
	static String minecraft(String bukkitVersion) {
		Matcher m = MC.matcher(bukkitVersion);
		return m.find() ? m.group() : "?";
	}

	/** paper, purpur, folia or spigot. */
	static String software(String name) {
		String n = name.toLowerCase(Locale.ROOT);
		return n.equals("craftbukkit") ? "spigot" : n;
	}

	static String body(String serverId, Map<String, String> mods, String mc, String software, int players) {
		JsonArray list = new JsonArray();
		mods.forEach((id, version) -> {
			JsonObject mod = new JsonObject();
			mod.addProperty("id", id);
			mod.addProperty("version", version);
			list.add(mod);
		});
		JsonObject o = new JsonObject();
		o.addProperty("server", serverId);
		o.add("mods", list);
		o.addProperty("mc", mc);
		o.addProperty("software", software);
		o.addProperty("players", Math.max(0, players));
		return o.toString();
	}

	static int send(String url, String json) throws Exception {
		if (client == null) client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
		HttpRequest req = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.header("User-Agent", "WardenWorks-AntiESP")
				.POST(HttpRequest.BodyPublishers.ofString(json))
				.build();
		return client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
	}
}
