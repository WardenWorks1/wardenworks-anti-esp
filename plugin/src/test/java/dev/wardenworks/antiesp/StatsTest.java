package dev.wardenworks.antiesp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StatsTest {
	@TempDir
	Path dir;

	private String antiCheat(String json) throws Exception {
		Path f = dir.resolve("config.json");
		Files.writeString(f, json);
		return Stats.antiCheatId(f);
	}

	@Test
	void bodyHasOnlyWhatWeSay() {
		Map<String, String> mods = new LinkedHashMap<>();
		mods.put(Stats.MOD_ID, "0.1.15");
		mods.put(Stats.ANTI_CHEAT_ID, "0.1.45");
		JsonObject o = JsonParser.parseString(Stats.body("abcdef12-3456", mods, "1.21.11", "paper", 46)).getAsJsonObject();
		assertEquals("[server, mods, mc, software, players]", o.keySet().toString());
		assertEquals(46, o.get("players").getAsInt());
		assertEquals(2, o.getAsJsonArray("mods").size());
		assertEquals("wardenworks_antiesp", o.getAsJsonArray("mods").get(0).getAsJsonObject().get("id").getAsString());
	}

	@Test
	void versionsAndNames() {
		assertEquals("1.21.11", Stats.minecraft("1.21.11-R0.1-SNAPSHOT"));
		assertEquals("1.21", Stats.minecraft("1.21-R0.1-SNAPSHOT"));
		assertEquals("26.2", Stats.minecraft("26.2.build.3-alpha"));
		assertEquals("spigot", Stats.software("CraftBukkit"));
		assertEquals("purpur", Stats.software("Purpur"));
	}

	@Test
	void sharesTheAntiCheatsId() throws Exception {
		assertEquals("9b41126c-87fc", antiCheat("{\n  // comment\n  \"stats\": true,\n  \"statsUrl\": \"\",\n  \"statsServerId\": \"9b41126c-87fc\"\n}"));
		assertNull(antiCheat("{\"stats\": false, \"statsUrl\": \"\", \"statsServerId\": \"9b41126c-87fc\"}"), "its stats are off");
		assertNull(antiCheat("{\"stats\": true, \"statsUrl\": \"http://127.0.0.1:1\", \"statsServerId\": \"9b41126c-87fc\"}"), "it reports somewhere else");
		assertNull(antiCheat("{\"stats\": true, \"statsServerId\": \"no\"}"));
		assertNull(antiCheat("not a config"));
		assertNull(Stats.antiCheatId(dir.resolve("missing.json")));
	}

	@Test
	void newConfigTellsAboutThePing() {
		String text = new Config().toCommentedJson();
		assertFalse(text.contains("doesn't send any stats"));
	}

	@Test
	void sendsAPost() throws Exception {
		AtomicReference<String> got = new AtomicReference<>(), path = new AtomicReference<>();
		HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		http.createContext("/", ex -> {
			path.set(ex.getRequestMethod() + " " + ex.getRequestURI());
			got.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			ex.sendResponseHeaders(204, -1);
			ex.close();
		});
		http.start();
		try {
			String body = Stats.body("abcdef12-3456", Map.of(Stats.MOD_ID, "0.1.15"), "1.21.11", "paper", 6);
			assertEquals(204, Stats.send(Stats.url("http://127.0.0.1:" + http.getAddress().getPort() + "/"), body));
			assertEquals("POST /v1/ping", path.get());
			assertEquals(body, got.get());
		} finally {
			http.stop(0);
		}
	}
}
