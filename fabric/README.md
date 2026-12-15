# WardenWorks Anti-ESP (Fabric)

Server-side anti-ESP. Players only get sent what they could really see. See the [main README](../README.md) for what it does.

## Build

```
./gradlew build
```

The jar is in `build/libs/` (the one without `-sources`).

Stats go to `Stats.ADDRESS` (the WardenWorks Discord bot). If you fork this, change it in both `fabric/` and
`fabric-legacy/`, or set it to `""` so nothing gets sent unless a server sets `statsUrl`.

## Test

```
./gradlew test          # line-of-sight math
./gradlew runSelftest   # real server with spy players, writes run-selftest/selftest-report.txt
./gradlew runRealworld  # normal world: digs to bedrock, spectator, dying; writes run-realworld/selftest-report.txt
```

The self test builds arenas in a flat world, spawns fake "spy" players that record every packet, and checks:
walls hide players and chests, glass and leaves don't, peeking works, the close-range rule, block cracks, sounds,
health, armor, locator bar, chunk data, caves (freecam far away, standing at an entrance, walking into a tunnel,
digging into a hidden pocket, teleporting into a sealed base, light data, creative and spectator, digging down through
deepslate caves block by block), plus random walks through mazes (nothing hidden leaks, nothing in view is missing)
and a load test with 30 players and 300 mobs. The real-world test digs 1-wide shafts from the surface to bedrock
in a normal world, checks every few blocks that only what's in sight is real (for the digger and for a player 40 blocks
away), then goes spectator and back, and dies and respawns, with a chest, mobs and a chest minecart sealed in the rock.
It also times loading a big cave (teleported in, and flying through it) and checks a base sealed in the rock nearby
never reaches the client, packet by packet, through spectator, flying far away and back, digging and an explosion.

## How it works

- `EntityMixin`: vanilla only sends an entity when `Entity.broadcastToPlayer` says yes. We add "and the player can see it".
- `AntiEsp.tick`: re-checks what each player can see (close things every tick, far things less often, 3 ms budget)
  and tells vanilla to start or stop sending when the answer changes. `Changes` + `LevelChunkMixin` track which chunks
  had blocks change, so a check is skipped when nothing moved and nothing was built or broken in between.
- `PlayerChunkSenderMixin` + `ChunkPacketDataMixin`: chunk packets are built from an edited copy with hidden blocks swapped out.
- `PacketFilter`: edits block updates, block entity data, block events, sounds, health, equipment and break cracks per player.
- Waypoint mixins: hidden players only get a direction on the locator bar.
- `CaveMap`: per chunk, which blocks are hidden (not near the sky, and not touching air that's near the sky).
  Worked out with a small flood from the sky, cached, and redone when a block turns solid or see-through. Lava counts
  as solid, and a hole narrower than about 4 blocks (a dug shaft) doesn't count as sky.
- `CaveSight`: per player, what of the hidden blocks has a clear line from the eye. Spreads from the eye (and from cave
  entrances in range) to neighbouring blocks, testing a few lines to each with a voxel walk from both ends. A close look
  (16 blocks) is redone when the eye moves 0.4 blocks; the far look (64) goes on "onward" from what the close look just
  found (through unseen blocks only), and is redone in full every 4 blocks or when something changes. Both share one
  budget per tick. Section bits are looked up through a small fixed table, not a map. Within 24 blocks, blocks touching
  air in sight are sent without more lines, plus `caveSightMargin` (3) blocks of hidden air past that and its walls.
  A player's own block break is looked at right away (from `ServerPlayerGameMode.destroyBlock`), not at the end of the tick.
  A block a player starts breaking or clicks on that they have as fill is sent for real at once, if it has a side facing
  them with air they have in front (all a real client can aim at). Standing still for 2 ticks starts a fine look
  (out to 24 blocks): hidden blocks touching what they have, each tried with 125 lines (5x5 per side for solid ones).
  Long range (eye in hidden air only): lines cast from the eye over the six faces of a cube, out to the player's view
  distance. Each walks see-through blocks to the first solid one and sends the hidden ones it passes; it splits in four
  once lines are 0.8 blocks apart, and each finer line checks its own way back to the eye. Costs about a step per block
  in sight. Recast every 6 blocks moved, 200k steps a tick, at most once a tick. Finds are sent the same tick.
- `Caves`: queues what `CaveSight` found and sends it as section updates (or the whole chunk again if it's a lot),
  skipping rock that looks the same as the fill. Also hides light. What each player was sent is kept as bitsets that are
  never changed in place, so most of them are the cave map's own (no copy per player).

## Usage stats

`Stats`: shortly after the server starts and then every 30 minutes, a background thread POSTs to `<address>/v1/ping`:
`{"server":"<random id>","mods":[{"id":"wardenworks_antiesp","version":"0.1.1"}],"mc":"1.21.11","software":"fabric","players":3}`.
The random id is made once and kept in the config (`statsServerId`). No IP addresses, names or chat. Failures are logged
once and never affect the game. `"stats": false` turns it off. The self test sends nothing unless it's run with
`-Dwardenworks.stats.url=http://...` (which also overrides the address, for testing).
