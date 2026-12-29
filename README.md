# THIS BRANCH IS DEPRECATED, use main instead
# Spotlight

The minecraft equivilant of MacOS' spotlight, Windows' Powertools, Raycast, Alfred and Vicinae.

With a shit ton of unrelated things.

## How use
The default hotkey is `` ` ``. Type in your command to use.

Though most features can be used by the keyboard, there are a few commands for the mouse.

## Features
- Replaces chat for minecraft /commands (Improvements to the original)
- Text editor (With gradients)
- Banner editor (GUI)
- Crafting recipes (kinda pointless)
- Alternative method of /fill and /clone
- Locations, like waypoints (syncs with map mods)
- UUID grabber
- Alias commands like gmc, gms
- Quickly displaying F3 informations
- Music player
- Games (like uh snake and the dino from chrome)

## FAQ
Q: It's ugli, how fix.

A: Change themes


Q: What's the purpose of this, I can just use other mods and the chat for commands?

A: idk


## Build and install

Requires Minecraft Java **1.21.1**, **Java 21**, **NeoForge 21.1.265+ within 21.1** and **Kotlin for Forge 5.12.0+ within 5.x**. Gradle/compiler use JDK 25; bytecode targets Java 21. Client-only; install Kotlin for Forge separately. Fabric dependencies are not used. Exact dependency versions are pinned in `gradle.properties`.

```sh
scripts/dev build
```

Production artifact: `build/libs/spotlight-neoforge-mc1.21.1-1.2.0.jar`. Development runtime: `run/neoforge-1.21.1/`.


```sh
scripts/dev build check --offline
scripts/dev remoteHeadsCheck --offline -PliveHeads
```

## Attributions

[![Minecraft Heads](docs/images/minecraft-heads.webp)](https://minecraft-heads.com/)

When I don't have inspiration, I just steal from other mods.

thank you
- [ClientCommands](https://github.com/Earthcomputer/clientcommands)
- [FZMM](https://github.com/Zailer43/FZMM-Mod)
- [Mod Menu](https://modrinth.com/mod/modmenu)
- [Hey Wiki](https://modrinth.com/mod/hey-wiki)
- [NBT Editor](https://modrinth.com/mod/nbt-editor)

For ideas, concepts and inspiration.
