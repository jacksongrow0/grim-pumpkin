# grim-pumpkin

[GrimAC](https://github.com/GrimAnticheat/Grim) for [Pumpkin](https://github.com/Pumpkin-MC/Pumpkin) servers.

Grim is a Java anticheat that works on packets; Pumpkin is a Rust server whose plugins are WebAssembly. Grim can't run
inside Pumpkin, so grim-pumpkin runs it **next to** Pumpkin: a small relay sits between your proxy (Velocity) and
Pumpkin, sees every packet in order, and gives Grim what a Bukkit server would.

```
Player ─► Velocity ─► grim-pumpkin (relay + Grim) ─► Pumpkin (localhost)
```

> **Status: early development.** The relay works: players join and play through it on Pumpkin 0.2.2 (Minecraft 26.3,
> protocol 777), with or without compression. Grim is not attached yet. Don't use it on a live server.

Not affiliated with GrimAC or Pumpkin.

## Roadmap

1. **Relay** (done): frames, compression and protocol states, per-session event loop, backpressure; players join
   through Velocity's modern forwarding.
2. **Grim attached**: Grim's PacketEvents on the relay's connections; the official GrimAC release jar runs unchanged
   (its Bukkit entrypoint is never started).
3. **Platform services**: what Grim asks a server for, tracked from packets: game mode, inventory, position, and a copy
   of the blocks Pumpkin sent (for Grim's ghost-block resyncs). `/grim` commands and alerts.
4. **Pumpkin specifics**: Pumpkin kicks a player who confirms a teleport it didn't send ("Wrong teleport id"), so the
   relay drops confirmations of Grim's setbacks.
5. **Tests and load**: legit bots raise no flags, cheating bots are caught; CPU per player.
6. Optionally, a companion Pumpkin plugin (permissions, command suggestions).

## Running the relay

Needs Java 25.

```sh
./gradlew installDist
build/install/grim-pumpkin/bin/grim-pumpkin --bind 0.0.0.0:25565 --backend 127.0.0.1:25566
```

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

## Building and testing

```sh
./gradlew test
PUMPKIN_BIN=/path/to/pumpkin ./gradlew test   # Also runs bots against a real Pumpkin through the relay
```

The build downloads the pinned GrimAC release and checks its SHA-256 (`build.gradle.kts`). CI runs the live test
against the pinned Pumpkin release.

## Why not the Pumpkin Market?

The [Pumpkin Market](https://market.pumpkinmc.org/) distributes signed `.wasm` plugins only, and Grim needs a JVM.
The relay ships here, on GitHub. A small companion `.wasm` may follow, if the Market accepts plugins that need a
separate program.

## License

GPL-3.0, like GrimAC, which it runs. See [LICENSE](LICENSE).
