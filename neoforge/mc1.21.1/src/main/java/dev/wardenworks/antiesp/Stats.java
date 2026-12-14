package dev.wardenworks.antiesp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.wardenworks.antiesp.core.AntiEsp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.neoforged.fml.ModList;
import net.minecraft.server.MinecraftServer;

/**
 * Anonymous usage stats, so WardenWorks can count how many servers use Anti-ESP.
 * Shortly after the server starts and then every 30 minutes, this sends a random server id (made once and kept in
 * the config), this mod's version, the Minecraft version and the number of players online. Nothing else: no IP
 * addresses, player names or chat. Runs on its own thread and never affects the game; "stats": false turns it off.
 */
public final class Stats {
	/** Where stats go: the WardenWorks stats receiver (the Discord bot), like "http://203.0.113.5:25570".
	 *  Empty = nothing is sent unless a server sets "statsUrl" itself. Set this before a release. */
	public static final String ADDRESS = "http://fi13.bot-hosting.cloud:26025";

	static final String MOD_ID = "wardenworks_antiesp";
	private static final long FIRST_DELAY_SECONDS = 10;
	private static final long EVERY_SECONDS = 30 * 60;

	private static ScheduledExecutorService timer;
	private static HttpClient client;
	private static boolean failing;

	private Stats() {
	}

	public static synchronized void start(MinecraftServer server) {
		stop();
		String override = System.getProperty("wardenworks.stats.url");
		// The self test never sends anything, unless it's told where to (to test this class).
		if (Boolean.getBoolean("wardenworks.selftest") && override == null) return;
		if (AntiEsp.config.stats && url() != null) {
			AntiEsp.LOG.info("[Anti-ESP] Sending anonymous usage stats (server count only). Turn off with \"stats\": false in the config.");
		}
		timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "WardenWorks Anti-ESP stats");
			t.setDaemon(true);
			return t;
		});
		timer.scheduleAtFixedRate(() -> ping(server), FIRST_DELAY_SECONDS, EVERY_SECONDS, TimeUnit.SECONDS);
	}

	public static synchronized void stop() {
		if (timer != null) {
			timer.shutdownNow();
			timer = null;
		}
	}

	/** The full ping address, or null when there's nowhere to send to. */
	static String url() {
		String u = System.getProperty("wardenworks.stats.url");
		if (u == null) u = AntiEsp.config.statsUrl == null || AntiEsp.config.statsUrl.isBlank() ? ADDRESS : AntiEsp.config.statsUrl;
		u = u.trim();
		while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
		if (u.isEmpty()) return null;
		return u.endsWith("/v1/ping") ? u : u + "/v1/ping";
	}

	private static void ping(MinecraftServer server) {
		try {
			Config c = AntiEsp.config;
			String url = url();
			if (!c.stats || url == null) return;
			int code = send(url, body(c.statsServerId, version(MOD_ID), version("minecraft"), server.getPlayerCount()));
			if (code / 100 == 2) {
				if (failing) AntiEsp.LOG.info("[Anti-ESP] Usage stats are being sent again.");
				failing = false;
			} else {
				failed("the stats server answered " + code);
			}
		} catch (Throwable t) {
			failed(t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage()));
		}
	}

	// Say it once, then stay quiet until it works again.
	private static void failed(String why) {
		if (!failing) AntiEsp.LOG.info("[Anti-ESP] Couldn't send usage stats ({}). Trying again in 30 minutes.", why);
		failing = true;
	}

	static String version(String modId) {
		ModList mods = ModList.get();
		if (mods == null) return "unknown";
		return mods.getModContainerById(modId)
				.map(m -> m.getModInfo().getVersion().toString().split("\\+")[0]) // "0.1.0+mc1.21.11-neoforge" -> "0.1.0"
				.orElse("unknown");
	}

	static String body(String serverId, String modVersion, String mc, int players) {
		JsonObject mod = new JsonObject();
		mod.addProperty("id", MOD_ID);
		mod.addProperty("version", modVersion);
		JsonArray mods = new JsonArray();
		mods.add(mod);
		JsonObject o = new JsonObject();
		o.addProperty("server", serverId);
		o.add("mods", mods);
		o.addProperty("mc", mc);
		o.addProperty("software", "neoforge");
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
