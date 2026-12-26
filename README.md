## Download

Grab a jar from [Releases](../../releases):

- **Fabric** (1.21 to 1.21.11): needs Fabric API. It's one jar, it loads the right build for your version.
- **Paper, Purpur, Spigot** (1.21 to 1.21.11): one plugin jar for all three. Needs Java 21, PacketEvents is already inside.
- **Forge** (1.21.11 or 1.21.1): pick the jar for your version.
- **NeoForge** (1.21.11 or 1.21.1): pick the jar for your version.

0.1.14 is only for the plugin. The Fabric, Forge and NeoForge jars are in [0.1.13](../../releases/tag/v0.1.13).

On Paper or Purpur, turn off the built-in anti-xray (`anticheat.anti-xray.enabled: false` in the world config) or the two will fight over chunks.

It's still a beta. We test it with fake players that write down every packet they get. That's been done on every Fabric build, NeoForge, Forge 1.21.11 and Paper 1.21.11. The Forge 1.21.1 build only got compiled for this version, and Spigot and older Paper versions haven't been tested much. If something breaks, open an issue.

## What it hides

- players and mobs behind walls
- armor stands, item frames, minecarts and boats behind walls
- dropped items, arrows, pearls, XP, TNT, end crystals and explosions behind walls
- chests, barrels, shulkers, spawners, signs, beds, beacons and other blocks people build with, until you can see them
- caves and bases you can't see (they get sent as stone, ores too), in the Nether and the End as well. Big open spaces there are still sent
- other players' exact health, armor durability and enchants
- where sounds come from, for things you can't see (you still hear them)
- block breaking cracks from players you can't see

Spectators see everything. Stuff within 4 blocks, players, drops and chests in the same open air within 30 blocks, teammates, pets and whoever you're fighting always show up, and if it isn't sure it shows the thing. It should never hide something you're meant to see.

A scoreboard team only counts as teammates if friendly fire is off for it. Rank plugins put everyone with the same rank in one team, and they'd see each other through walls otherwise.

## Commands

- `/antiesp`: status
- `/antiesp debug <player>`: what that player can't see right now
- `/antiesp reload`: reload the config
- `/antiesp off` and `/antiesp on`: turn it off or on for everyone (it's back on after a restart)

You need op or `wardenworks.antiesp.admin`. Give staff `wardenworks.antiesp.bypass` to let them see everything. Works with LuckPerms.

## Config

- Fabric, Forge, NeoForge: `config/wardenworks-anti-esp.json`
- Plugin: `plugins/WardenWorksAntiESP/wardenworks-anti-esp.json`

Every option has a comment in the file.

## Performance

It gets 3 ms per tick by default and pushes anything left over to the next tick. In our load test on the mod versions, 30 players walking around in a maze with 300 mobs added 1.5 to 5 ms per tick, depending on how busy the PC was. If that's too much, lower `tickBudgetMs` in the config, things just take a bit longer to show up then.

The plugin got a lot lighter in 0.1.14. With 16 players moving around, mostly in caves, it took 1.2 ms per tick in our test. 0.1.13 took 7.4 ms in the same one. It works out what you can see in caves on threads of its own now, so the server doesn't wait for that.

## Stats

The Fabric, Forge and NeoForge versions send a small anonymous ping every 30 minutes so we can count how many servers use it. It has a random server id, the mod version, the Minecraft version and the player count. No names or chat, and we don't save IPs. Put `"stats": false` in the config to turn it off. The plugin doesn't send anything.

## Building

You need Java 21.

```
cd fabric && ./gradlew build          # Fabric 1.21.11
cd fabric-legacy && ./gradlew build   # Fabric 1.21 to 1.21.10
cd plugin && ./gradlew build          # Paper / Purpur / Spigot
cd forge/mc1.21.11 && ./gradlew build # Forge 1.21.11 (or forge/mc1.21.1)
cd neoforge && ./gradlew build        # NeoForge 1.21.11 and 1.21.1
```

Jars end up in each folder's `build/libs`. The first Forge build downloads a Forge server into `.server/` to compile against.

## Found a bypass?

Please don't post it in issues. Tell us privately on our Discord so we can fix it first.

## License

MIT
