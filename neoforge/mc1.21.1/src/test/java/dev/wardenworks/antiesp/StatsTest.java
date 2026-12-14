package dev.wardenworks.antiesp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class StatsTest {
	@Test
	void bodyHasOnlyTheAnonymousFields() {
		JsonObject o = JsonParser.parseString(Stats.body("abcdef12-3456", "0.1.0", "1.21.11", 7)).getAsJsonObject();
		assertEquals("abcdef12-3456", o.get("server").getAsString());
		assertEquals("wardenworks_antiesp", o.getAsJsonArray("mods").get(0).getAsJsonObject().get("id").getAsString());
		assertEquals("0.1.0", o.getAsJsonArray("mods").get(0).getAsJsonObject().get("version").getAsString());
		assertEquals("1.21.11", o.get("mc").getAsString());
		assertEquals("neoforge", o.get("software").getAsString());
		assertEquals(7, o.get("players").getAsInt());
		assertEquals(5, o.keySet().size(), "nothing else is sent");
	}

	@Test
	void pingArrives() throws Exception {
		AtomicReference<String> got = new AtomicReference<>();
		AtomicReference<String> path = new AtomicReference<>();
		HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		http.createContext("/", ex -> {
			path.set(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
			got.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			ex.sendResponseHeaders(204, -1);
			ex.close();
		});
		http.start();
		try {
			String body = Stats.body(UUID.randomUUID().toString(), "0.1.0", "1.21.11", 3);
			int code = Stats.send("http://127.0.0.1:" + http.getAddress().getPort() + "/v1/ping", body);
			assertEquals(204, code);
			assertEquals("POST /v1/ping", path.get());
			assertEquals(body, got.get());
		} finally {
			http.stop(0);
		}
	}

	/** With WW_STATS_TEST_URL set (e.g. the Discord bot running locally), the real receiver must accept the ping. */
	@Test
	void realReceiverAcceptsIt() throws Exception {
		String url = System.getenv("WW_STATS_TEST_URL");
		if (url == null || url.isBlank()) return;
		int code = Stats.send(url, Stats.body(UUID.randomUUID().toString(), "0.1.0", "1.21.11", 5));
		assertTrue(code == 204, "receiver answered " + code);
	}
}
