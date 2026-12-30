# AI
MOST OF THE CODE BASE IS AI GENERATED

Im not skilled though to do rust.

Model:
- OpenAI GPT-6.1 Terra
- OpenAI GPT-6.1 luna
# Spotlight

The minecraft equivilant of MacOS' spotlight, Windows' Powertools, Raycast, Alfred and Vicinae.

With a shit ton of unrelated things.

## How use
The default hotkey is `` ` ``. Type in your command to use.

Though most features can be used by the keyboard, there are a few commands for the mouse.

## Port status

Rust/Horizon port compared with Java/Kotlin **1.5.2 at `13c573b`**, frozen at that commit; not a full-parity release. The upstream version is a comparison baseline, not proof that this native package implements every feature. About and the head-browser User-Agent use `CARGO_PKG_VERSION`; Cargo.toml, Cargo.lock and horizon-mod.toml now agree on 1.5.2.

Implemented areas include the command palette, local calculators, themes, storage browsers, text/banner editors, recipe browsing, fill/clone command builders, saved locations, registry sound playback and games. Some screens provide previews or command forwarding rather than direct game mutations. Server commands remain subject to server support and permissions; saved locations do not imply map-mod synchronization.

Validation: 765 tests passed; native build and package checks passed for Minecraft 26.4.1. Live gameplay and full visual parity remain unverified. All 20 assigned scopes were reviewed; this does **not** establish that every post-1.2.0 feature is implemented.

Known implementation gaps beyond SDK constraints: Kotlin compressed NBT vault migration; draggable palette sliders, live setting-value labels and pinning; release publication automation; canonical cross-target world-scope migration. Existing Rust vaults stay in their original root; new stores use the SDK bulk-data root. Failed or ambiguous legacy reads never silently create a replacement store.

Palette setting results toggle in place; keyboard adjustments step percentages by 5% within 50–200%. Enter opens focused settings for sliders and opening-key capture. Persistence failures remain visible; title-screen adjustments are refused.

Archive capture covers main inventory, verified open-container slots and carried items. Unavailable or inconsistent menu reads are skipped without mutating inventory or cursor.

Safe mode is session-only: `safe_mode` forces the default theme and blocks macro/custom-command execution, including hotkeys, without rewriting saved settings. It survives disconnects; toggle it again to restore saved customizations.

### Current SDK and integration limits

- Client permission level is unavailable; privileged actions must treat unknown permission as unknown, not operator access. Integrated-server seed is not exposed; `/seed` is server-command forwarding.
- Held-slot replacement is unavailable for safe item edits. Kit snapshots expose 36 main inventory slots, not equipment; give copies are not slot-preserving inventory restoration.
- Client memory/heap, server tick duration/TPS and chunk inhabited time are unavailable; no fabricated memory, TPS or local-difficulty values.
- Saved-server enumeration and native screenshot library enumeration/preview/rename are unavailable. Title transitions require the SDK's permitted title context. Native quit must use its supported setup action, not the unsupported wasm import.
- Chat-session public keys and verified signed incoming content are unavailable. Encrypted-chat interoperability is incomplete; received Spotlight packets fail closed. Retention is opt-in, memory-only, per server, not a durable chat archive.
- FOV/brightness are reads, not extended overrides. Full language-key/provider enumeration is unavailable. Opening-key Controls bindings support Shift/Ctrl/Alt, not Super; independent command hotkeys can support Super.
- Registry sound playback cannot select a particular recording from a multi-file sound event. Brewing uses client-visible recipe data with bounded searches; server rules may differ. Client item facts omit unavailable metadata rather than guess.
- About currently copies links; the SDK has `open_url`, so link confirmation/opening is a coordinator integration gap, not an SDK blocker. Settings/config-file access is world-only; title-screen settings reads use defaults.

### Translation and asset handoff

`src/locale.json` is the runtime English source through `src/embedded.rs`. It covers labels and tooltips for all 12 registrar options: replace command key, animations, close-on-open-key, grid, side preview, endless music, auto-run macros, chat retention, clipboard retention, recommendations, palette size and animation speed. The opening key is a separate keybinding, not a thirteenth registrar option. Most custom-screen prose remains English; these keys do not establish full UI localization.

`assets/spotlight/lang/en_us.json` is synchronized with `src/locale.json`. Restore the upstream attribution banner at `docs/images/minecraft-heads.webp` if the README banner is wanted. Retain the existing pfp textures/atlas; verify atlas packaging and in-game rendering. The coordinator synchronized the packaged locale after scope20; image assets remain unchanged.

## FAQ
Q: It's ugli, how fix.

A: Change themes


Q: What's the purpose of this, I can just use other mods and the chat for commands?

A: idk


## Build and install

Install the Horizon mod toolchain, then build the package from the repository root:

```sh
cargo horizon-mod build
cargo horizon-mod check target/horizon-mod/spotlight.hmod
```

The manifest pins the supported game and Horizon versions.

## Attributions

[Minecraft Heads](https://minecraft-heads.com/) provides head-browser API data. [API v1](https://minecraft-heads.com/scripts/api.php), [terms](https://minecraft-heads.com/terms-of-use), [attribution banners](https://minecraft-heads.com/support-us). Spotlight is not affiliated with or endorsed by Minecraft Heads.

See [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES) for ClientCommands C2C attribution, its bundled LGPL license, and the Catppuccin MIT notice.

When I don't have inspiration, I just steal from other mods.

thank you
- [ClientCommands](https://github.com/Earthcomputer/clientcommands)
- [FZMM](https://github.com/Zailer43/FZMM-Mod)
- [Mod Menu](https://modrinth.com/mod/modmenu)
- [Hey Wiki](https://modrinth.com/mod/hey-wiki)
- [NBT Editor](https://modrinth.com/mod/nbt-editor)

For ideas, concepts and inspiration.
