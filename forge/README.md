# WardenWorks Anti-ESP (Forge)

Forge port of the Fabric mod in [`../fabric`](../fabric). Server-side only: clients connect without it
(`displayTest="IGNORE_SERVER_VERSION"`). Same features, config file (`config/wardenworks-anti-esp.json`) and `/antiesp` command.

Two builds, Minecraft 1.21.x only:

- `mc1.21.11/`: Minecraft 1.21.11, Forge 61.2.5 and up
- `mc1.21.1/`: Minecraft 1.21.1, Forge 52.1.21 and up. No locator bar on this version, so that part is left out.

Forge also has 26.x builds, but Minecraft 26.x needs Java 25 and these are built with Java 21. 1.21.11 is the
newest Forge version that works with Java 21.

## Build

```
cd mc1.21.11   # or mc1.21.1
./gradlew --no-daemon build
```

The jar is in `build/libs/` (the one without `-selftest`). The first build runs the official Forge installer
into `.server/` and compiles against that server's jars.

No ForgeGradle: every ForgeGradle 7 release needs Java 25 to set up, and ForgeGradle 6 can't set up 1.21.11.
Forge 1.20.6+ runs on Mojang's names, so the jar works as compiled, with no remapping.

## Permissions

Through Forge's PermissionAPI, so LuckPerms works.

- `wardenworks.antiesp.admin`: `/antiesp`. Without a permission mod, op level 3.
- `wardenworks.antiesp.bypass`: see everything. Without a permission mod, nobody (same as the Fabric version).

Forge only takes new permission names at server start, so a changed `bypassPermission` needs a restart.

## What was tested

- 1.21.11: the spy self test (`./gradlew runSelftest`, port 25621) ran on a real Forge dedicated server with the
  release jar: 84 of 84 passed. The real-world test (`runRealworld`, port 25622) was not run.
- 1.21.1: compiles, unit tests pass, and every mixin target was checked against the Forge 1.21.1 server jar.
  It has not been tested in-game yet. The self test isn't ported to 1.21.1.
- 1.20.1 was dropped (1.21.x only).

## Changes from the Fabric version

- `WardenAntiEsp` is a Forge `@Mod` and uses Forge events (server start/stop, server tick, chunk load/unload,
  commands, permission nodes). `Perms` replaces fabric-permissions-api.
- Stats report `"software": "forge"`.
- 1.21.1 only: `ResourceLocation` instead of `Identifier`, older world height and block methods, `PacketSendListener`
  instead of netty's listener, and the locator bar mixins are gone.
