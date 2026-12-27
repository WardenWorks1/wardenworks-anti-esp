# WardenWorks Anti-ESP (plugin)

Plugin port of the WardenWorks Anti-ESP Fabric mod. Players only get sent the players, mobs, chests and caves they can actually see, so ESP, x-ray and freecam have nothing to show.

**Not tested in-game yet.** It starts fine on Paper 1.21.11, but nobody has played on it yet. Try it on a test server first.

## Versions

One jar for Minecraft 1.21, 1.21.1, 1.21.2, 1.21.3, 1.21.4, 1.21.5, 1.21.6, 1.21.7, 1.21.8, 1.21.9, 1.21.10 and 1.21.11.

Servers: Paper, Purpur, Spigot and Folia. Java 21. Nothing older than 1.21.

The locator bar part only runs on 1.21.6 and up (older versions don't have it).

## Install

Drop `wardenworks-anti-esp-<version>.jar` from `build/libs` into `plugins/`. PacketEvents is bundled in the jar (moved to its own package), so you don't need to install it separately and it won't clash with another copy.

Turn off Paper's own anti-xray (`anticheat.anti-xray.enabled: false` in the world config). Both editing the same chunks won't go well.

Config is `plugins/WardenWorksAntiESP/wardenworks-anti-esp.json`, same options as the mod.

## Commands and permissions

- `/antiesp` or `/antiesp status`: stats
- `/antiesp debug <player>`: what that player can't see right now
- `/antiesp reload`: reload the config
- `/antiesp on` / `off`: turn it off for everyone until `on` or a restart
- `wardenworks.antiesp.admin`: use `/antiesp` (ops have it)
- `wardenworks.antiesp.bypass`: see everything (ops don't get it unless you give it to them)

## Build

```
./gradlew --no-daemon build
```

## How it differs from the mod

The plugin can't hook the game the way the mod does, so some things work differently:

- The world is learned from what the server sends players (chunk and block packets). Chunks nobody has loaded don't block sight.
- Chunk and block packets are held back and handled at the player's next tick, so they arrive up to one tick later.
- What players can see of caves is worked out on up to three threads of its own, next to the server. On Paper it goes out at the end of the same tick if it's done by then.
- Hidden entities are taken away with Bukkit's `hideEntity` and given back with `showEntity`. The tab list entry is kept. Bukkit also skips collisions with entities a player can't see, which only matters right at the edge of sight.
- A new entity's first spawn is held until the next tick decides if it's in sight.
- On Spigot the see-through check is approximate (`Material.isOccluding`), so a few blocks like ice and spawners count as solid. Paper, Purpur and Folia use the game's own answer.
- When spectator or the bypass ends, chunks are re-sent with `World#refreshChunk`, which re-sends them to everyone who has them, not just that player.
- Teammates far away show as a direction on the locator bar, not their exact spot.
- Particles aren't filtered.
- Every 30 minutes it sends an anonymous ping so we can count how many servers use it (random server id, plugin and Minecraft version, server software, player count). `"stats": false` turns it off. If the Anti-Cheat is on the same server, both go under one id so it counts as one server.

## Folia

Each player's checks run on their own region thread, one player at a time (there's a single lock). Reading blocks for cave reveals only happens for chunks the current region owns; the rest wait a tick. Hiding and showing entities that sit in another region may fail there, in which case they stay shown (fail-open).
