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

## Development
```sh
scripts/dev --list
scripts/dev --all build                 # All targets, including tests
scripts/dev --all assemble              # Compile/package without checks
scripts/dev build --targets fabric-26.4 fabric-26.3
scripts/dev --all build --offline --timeout 1800
scripts/dev --check
```

```sh
scripts/dev --list
scripts/dev --target fabric-1.21.1
scripts/dev --target neoforge-1.21.1 runClient -PclientDebug
scripts/dev --target forge-1.20.1 runClient
scripts/dev --target fabric-26.3 runClient --dry-run
scripts/dev --hotswap --target fabric-1.21.1
scripts/dev --all --parity
scripts/dev --benchmark fuzzy
scripts/dev --benchmark synthetic
```

Release notes on Modrinth use the tagged commit's full message (subject and body),
including multiline Markdown. The workflow no longer reads `RELEASE_NOTES`.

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
