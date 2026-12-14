# WardenWorks Anti-ESP

Server-side anti-ESP for Minecraft. If a player can't see something, the server just doesn't send it to them, so there's nothing for a hacked client to show. ESP, x-ray and freecam end up seeing walls and stone.

Players don't need to install anything.

![Without Anti-ESP vs with Anti-ESP](pictures/01-what-a-cheat-client-sees.png)

## Download

Grab a jar from [Releases](../../releases):

- **Fabric** (1.21 to 1.21.11): needs Fabric API. It's one jar, it loads the right build for your version.
- **Paper / Purpur / Spigot** (1.21 to 1.21.11): needs Java 21. PacketEvents is already inside.

On Paper or Purpur, turn off the built-in anti-xray (`anticheat.anti-xray.enabled: false` in the world config) or the two will fight over chunks.

It's still a beta. Fabric on 1.21.11 is what we've tested the most. The older Fabric builds compile but haven't been run on a real server yet, and the plugin is newer too. If something breaks, open an issue.

## What it hides

- players and mobs behind walls
- armor stands, item frames, minecarts and boats behind walls
- chests, barrels, shulkers, spawners and other containers until you can see them
- caves and bases you can't see (they get sent as stone, ores too)
- other players' exact health, armor durability and enchants
- where sounds come from, for things you can't see (you still hear them)
- block breaking cracks from players you can't see

Spectators see everything. Stuff within 4 blocks, teammates, pets and whoever you're fighting always show up, and if it isn't sure it shows the thing. It should never hide something you're meant to see.

## Commands

- `/antiesp`: status
- `/antiesp debug <player>`: what that player can't see right now
- `/antiesp reload`: reload the config
- `/antiesp off` and `/antiesp on`: turn it off or on for everyone (it's back on after a restart)

You need op or `wardenworks.antiesp.admin`. Give staff `wardenworks.antiesp.bypass` to let them see everything. Works with LuckPerms.

## Config

- Fabric: `config/wardenworks-anti-esp.json`
- Plugin: `plugins/WardenWorksAntiESP/wardenworks-anti-esp.json`

Every option has a comment in the file.

## Performance

It gets 3 ms per tick by default and pushes anything left over to the next tick. In our tests, 30 players and 300 mobs added about 0.5 ms per tick.

## Stats

The Fabric version sends a small anonymous ping every 30 minutes so we can count how many servers use it. It has a random server id, the mod version, the Minecraft version and the player count. No names or chat, and we don't save IPs. Put `"stats": false` in the config to turn it off. The plugin doesn't send anything.

## Building

You need Java 21.

```
cd fabric && ./gradlew build          # Fabric 1.21.11
cd fabric-legacy && ./gradlew build   # Fabric 1.21 to 1.21.10
cd plugin && ./gradlew build          # Paper / Purpur / Spigot
```

Jars end up in each folder's `build/libs`.

## Found a bypass?

Please don't post it in issues. Tell us privately on our Discord so we can fix it first.

## License

MIT
