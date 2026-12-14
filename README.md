# grim-pumpkin

[GrimAC](https://github.com/GrimAnticheat/Grim) for [Pumpkin](https://github.com/Pumpkin-MC/Pumpkin) servers.

Grim is a Java anticheat that works on packets; Pumpkin is a Rust server whose plugins are WebAssembly. Grim can't run
inside Pumpkin, so grim-pumpkin runs it **next to** Pumpkin: a small relay sits between your proxy (Velocity) and
Pumpkin, sees every packet in order, and gives Grim what a Bukkit server would.

```
Player ─► Velocity ─► grim-pumpkin (relay + Grim) ─► Pumpkin (localhost)
```

> **Status: early development.** Players join and play through the relay on Pumpkin 0.3.0 (Minecraft 26.4, protocol
> 778) while Grim checks them, sets cheaters back, and alerts Pumpkin's operators; `/grim` works in game. Tested with
> scripted bots only, not yet with real clients or real cheats under load. Don't rely on it on a live server yet.

Not affiliated with GrimAC or Pumpkin.

## Roadmap

1. **Relay** (done): frames, compression and protocol states, per-session event loop, backpressure; players join
   through Velocity's modern forwarding.
2. **Grim attached** (done): Grim's PacketEvents on the relay's connections; the official GrimAC release jar runs
   unchanged (its Bukkit entrypoint is never started). Tested live: bots that play normally raise no flags and answer
   Grim's transactions; a bot sending an impossible pitch is flagged (BadPacketsD) and its packet never reaches Pumpkin.
3. **Platform services** (done): what Grim asks a server for, from what Pumpkin sends: a copy of Pumpkin's blocks
   (Grim's block resyncs are back on), the server's view of each inventory, item use, vehicles. Permissions from
   Pumpkin's operators and `permissions.yml`; `/grim` commands, tab completion and alerts, answered by the relay.
4. **Pumpkin specifics** (done): what changes when the server behind Grim is Pumpkin.
   - Pumpkin kicks a player who confirms a teleport it didn't send ("Send Teleport confirm, but we did not
     teleport"), so the relay shows Grim the confirmation of its setback and drops it.
   - Pumpkin has no movement checks of its own (no "moved too quickly", no "moved wrongly"), so Grim is all there
     is. Grim cancels a move it sets back, so Pumpkin never sees it: tested with a 30-block blink that another player
     never sees.
   - Grim corrects NoFall by rewriting the on-ground flag; Pumpkin computes fall damage from it as vanilla does, so a
     NoFall cheater takes the same damage as an honest faller (none without Grim). An honest fall, simulated as a
     vanilla client falls, raises no flags: Grim's prediction agrees with what Pumpkin sends.
5. **Tests and load**: legit bots raise no flags, cheating bots are caught; CPU per player.
6. Optionally, a companion Pumpkin plugin (permissions, command suggestions).

## Running the relay

Needs Java 25.

```sh
./gradlew installDist # or unpack a release's grim-pumpkin-<version>.zip
build/install/grim-pumpkin/bin/grim-pumpkin --bind 0.0.0.0:25565 --backend 127.0.0.1:25566
```

Grim keeps its config, database and `permissions.yml` in `./grim` (`--grim-folder <dir>` to move it; `--no-grim`
relays without Grim). Pass `--pumpkin-folder <Pumpkin's working folder>` so Pumpkin's operators (`data/ops.json`) get
Grim's staff permissions: alerts, `/grim`. Other players can be given Grim permissions in `permissions.yml`; `op` there makes a player a Grim operator, as on Bukkit (never use `grim.*` for staff: it includes `grim.disabled`, `grim.exempt` and `grim.nosetback`, so Grim would ignore them). The
launcher passes `-DGrimPlatformOverride=fabric`, which Grim reads at startup; if you start the jar yourself, pass it
too (or set `GRIMPLATFORMOVERRIDE=fabric`).

### What works differently from a Bukkit server

The relay sees packets, not Pumpkin's internals, so:

- **Punishment commands**: Pumpkin has no remote console. The relay runs `/grim ...` and `kick <player> [reason]`
  itself; any other command in Grim's punishments is logged and skipped.
- **Permissions**: Pumpkin's operators and `permissions.yml` only; permission plugins inside Pumpkin aren't visible.
- **`/grim spectate`**: needs a game mode change and teleports on the server, which the relay can't make.
- **ViaVersion on the proxy**: Grim normally kicks players a ViaVersion proxy reports, unless it knows it's behind a
  proxy, which only its Bukkit side can tell. The launcher turns that kick off (`-DGrimKickOnViaProxy=false`). Grim sees
  translated players' packets in the server's format, so it simulates everyone as the server's version: players on it,
  or on the release just before it, are checked; older ones are exempted (their movement differs enough to be flagged
  for nothing).
- **Inventory**: Grim's own inventory model is used whenever it is active. When it isn't (a menu Grim doesn't simulate),
  Grim gets the relay's copy of what Pumpkin last sent; when Grim asks the server to resend the inventory, the relay
  has Pumpkin do it.

- In Velocity's `velocity.toml`, point the server entry at the relay's `--bind` address.
- In Pumpkin's `pumpkin.toml`, move the Java listener to the `--backend` address and keep Velocity forwarding on:
  ```toml
  [networking.java]
  address = "127.0.0.1:25566"
  online_mode = false

  [networking.java.compression]
  enabled = false   # Optional: on localhost, compression only costs CPU (the relay handles either)

  [networking.proxy]
  enabled = true
  [networking.proxy.velocity]
  enabled = true
  secret = "<your forwarding secret>"
  ```

Keep Pumpkin's port reachable only from the relay (bind it to `127.0.0.1`): anyone who can reach it directly skips the
anticheat.

### Checking only some players (embedding)

Grim costs about a core per hundred players. A server that runs cheaper checks of its own on everyone can have Grim
check only suspects: embed the relay (`GrimPumpkin.install`, `Relay.start`), choose who is checked from their join with
`GrimPumpkin.checkOnJoin(uuid -> ...)` (everyone by default), and call `GrimPumpkin.promote(uuid)` to start checking
someone mid-session. No world reload: the relay keeps what Pumpkin told each unchecked player (the join, their state,
the entities they see) and its own copy of the blocks, replays that to Grim alone, then sends the client a teleport to
where it already is, which Grim sees confirmed. The client notices at most that teleport (it stops their momentum).

### Extensions

A server can add its own code to the relay without forking it: `--extensions <dir>` loads every jar there that lists
an `io.github.jacksongrow0.grimpumpkin.api.RelayExtension` in `META-INF/services` (embedders call
`GrimPumpkin.enable`). An extension gets a `RelayApi`: every player's packets through PacketEvents listeners (checked
by Grim or not, on the player's event loop, cancellable), join and quit hooks, a `RelayPlayer` view of each player
(position, ground, game mode, abilities, health, effects, ping, and the blocks Pumpkin sent), the relay's tick,
`checkOnJoin` and `promote`. Compile against the Grim jar grim-pumpkin ships (PacketEvents is shaded inside it), and
don't bundle it.

Play packets of players Grim doesn't check skip PacketEvents unless something reads them: the relay's own tracking,
or a listener registered with the packet types it needs (`listen(listener, priority, types)`). The rest (other
entities' rotations, sounds, particles: most of a busy server's traffic) is forwarded as it arrived, uncopied, framed
straight into one write per read batch. A listener registered without types gets every packet of every player, at
several times the relay's CPU on a busy server.

## Building and testing

```sh
./gradlew test
PUMPKIN_BIN=/path/to/pumpkin ./gradlew test   # Also runs bots against a real Pumpkin, with and without Grim
```

The build downloads the pinned GrimAC release and checks its SHA-256 (`build.gradle.kts`). CI runs the live test
against the pinned Pumpkin release.

## Why not the Pumpkin Market?

The [Pumpkin Market](https://market.pumpkinmc.org/) distributes signed `.wasm` plugins only, and Grim needs a JVM.
The relay ships here, on GitHub. A small companion `.wasm` may follow, if the Market accepts plugins that need a
separate program.

## License

GPL-3.0, like GrimAC, which it runs. See [LICENSE](LICENSE).
