# Spotlight (Horizon Rust) Codebase Reference

Technical documentation for the **Horizon native Rust port** of Spotlight (`build/horizon-rust`, git worktree branch **`horizon-rust`**, commit `b5b89cd`).

> **Relation to Fabric/Java Spotlight**: This is a separate Rust codebase targeting the **Horizon** native mod SDK (`api = "0.2"`, game `26.4.1`), NOT the Fabric Kotlin codebase at the repository root (`mc/26.4`). It preserves core wire formats, scoring tiers, and feature concepts while adapting to Horizon's `Hooks` / `ClientHost` trait API (no Mixins).

---

## 1. Project Overview & Toolchain

| Field | Value |
| --- | --- |
| Mod ID / Name / Version | `spotlight` / `Spotlight` / `1.2.0` (`horizon-mod.toml`) |
| Cargo Package | `mod-spotlight` `0.1.0`, Rust **edition `2024`** (`Cargo.toml`) |
| Author / License | Horyzon / MIT |
| Repository | `https://codeberg.org/horyzon/Spotlight/` |
| Side / API | `client`, Horizon Content API `0.2`, capability `["registries"]` |
| Pinned Game / Horizon | game **`26.4.1`**, Horizon commit `fe2aeab55844548807f4d4569ef6d4eae54906b1`, mixins commit `4b21053b491513f3991272cca1898e39889de06c` |
| Pinned Rust Toolchain | `1.99.1` (`.horizon/sdk/sdk.json`, `package_format = 6`) |
| Default Hotkey | `` ` `` (`key.keyboard.grave.accent`, registered as `palette`) |
| Build / Check Commands | `cargo horizon-mod build` / `cargo horizon-mod check target/horizon-mod/spotlight.hmod` (lock deps via `horizon-launcher native-lock .`) |

### Pinned Dependencies (`Cargo.toml`)
- **Horizon SDK** (path deps in `.horizon/sdk/api/crates/horizon-mod-api`): `horizon-mod-api` (aliased also as `mod_api`).
- **Registry crates** (exact pins): `ureq =2.12.1` (`native-tls`, `json`, no defaults), `rsa =0.9.10`, `aes-gcm =0.10.3`, `sha2 =0.10.9`, `hmac =0.12.1`, `serde =1.0.230` (`derive`), `serde_json =1.0.157`, `libc =0.2.191`, `smallvec =1.16.6`.
- Note: no `flate2` dependency is pinned; `src/crypto.rs` provides its own stored-block gzip writer and full DEFLATE inflater.

### Source & Asset Inventory
- **59 Rust files (~34,377 lines)**:
  - `src/`: **21** `.rs` modules (+ `src/essentialsx.json`, `src/locale.json`)
  - `src/games/`: **5** `.rs` files
  - `src/screens/`: **33** `.rs` files
- **Assets (`assets/spotlight/`)**:
  - `atlases/pfp.json` (stitches `spotlight:gui/pfp` into atlas `spotlight:pfp`)
  - `lang/en_us.json` (translation keys)
  - `sounds.json` (per-track `file` sound events referencing `minecraft:music/...`)
  - `textures/gui/{pfp.png,pfp.webp}`
- **Docs**: `docs/images/minecraft-heads.webp`, `docs/licenses/clientcommands-LICENSE.txt`, `THIRD_PARTY_NOTICES`.
- **SDK Cache**: `.horizon/sdk/` (current pinned commit `fe2aeab...`) and `.horizon/cache/` (previous cached commits `8c40222...`, `c666da0...`, `fe2aeab...`). Ignored by `.gitignore` along with `/target/`.

---

## 2. Architecture & Host Contract

Because Horizon's `Hooks` trait requires `Send + Sync`, while all client hooks execute on the single client thread, global mod state lives in a thread-local `RefCell`:

```rust
thread_local! {
    static STATE: RefCell<State> = RefCell::new(State::default());
}
```

Worker threads (search worker, HTTP head/wiki/profile fetches, RSA key generation) **never** hold `ClientHost` handles or touch `STATE`; they communicate through `std::sync::mpsc` channels drained on the client thread.

### Entrypoint (`src/lib.rs` — `#[mod_api::horizon_mod] impl Hooks for Mod`)
- `register`: registers `palette` key mapping (`key.keyboard.grave.accent`) and 7 settings from `settings::specs()`.
- `register_gui_layers`: registers `spotlight:toasts` (`GuiLayerPlacement::AboveAll`).
- `register_texture_atlases`: registers `spotlight:pfp`.
- `client_setup`: installs translations from `crate::embedded::EN_US` via `host.set_translations("en_us", ...)`. *(Does **not** touch `config_files()` here because `config_files()` is `WorldOnly` — booting happens lazily in `app::tick` → `boot(...)` on the first in-world tick.)*
- `client_tick_post`: calls `app::tick(host, &mut st)` and consumes `palette` key clicks to open `View::Palette`, loading preferences and items.
- Input hooks (`screen_key_pressed_pre`, `screen_key_released_pre`, `screen_char_typed_pre`, `screen_mouse_button_pressed_pre`, `screen_mouse_button_released_pre`, `screen_mouse_dragged_pre`, `screen_mouse_scrolled_pre`): when `host.mod_screen() == Some("spotlight")`, route to `app::on_*` and return `Flow::Cancel`.
- `screen_render_post`: routes to `app::draw_view`.
- `gui_layer_draw`: draws `st.toasts` on `spotlight:toasts`.
- `music`: delegates to `app::music_hook`.
- `client_chat_received` / `client_chat`: delegates to `app::chat_received` / `app::chat_send`.
- `client_disconnecting` / `client_stopping`: calls `app::disconnect` / `app::stopping`.

### Intent-Queuing Pattern (`src/app.rs` & `src/screens/mod.rs`)
- Input hooks only receive `&dyn ClientHost` (shared reference).
- Actions requiring `&mut dyn ClientHost` (`send_chat`, `open_chat`, closing the mod screen, `entity_set_rotation` for `LookScreen`) are queued into `State` (`pending`, `pending_sends`, `pending_open_chat`, `close_requested`, `pending_look`) and drained in `app::tick` (`client_tick_post`).
- Clipboard writes and setting writes are **input-event-only** in Horizon, so `drain_screen_input` drains `pending_*` intents *inside the input hook that produced them*.

### View State Machine (`src/app.rs`)
```rust
pub enum View {
    Palette,
    Game(GameInstance),       // Snake | Tetris | Game2048 | Dino
    Utility(ScreenInstance),  // 32 variants across 33 screen modules (see Section 5)
}
```
Screens and games are pure state/layout + `DrawContext` renderers; `app.rs` (2,262 lines) owns all host calls, snapshot refreshes, async channel drains, clocks, and now-playing widgets.

---

## 3. Core Modules (`src/*.rs`)

| File | Lines | Responsibility & Key Details |
| --- | --- | --- |
| `lib.rs` | 230 | `Hooks` impl, `thread_local! STATE`, hook routing. |
| `app.rs` | 2,262 | Coordinator: `State`, `View`, `ScreenKind`, `ScreenInstance`, lazy `boot`, `tick`, `drain_screen_input`, `drain_screen_tick`, `drain_keygen`, chat/music/heads glue. |
| `commands.rs` | 662 | Static `CATALOG: [CommandDef; 93]` (phase-2 + R2 spec built-ins), `Input` enum, `CmdKind::{Local, Vanilla}`, `builtin_alias` (`gms`/`gm0`, `gmc`/`gm1`, `gma`/`gm2`, `gmsp`/`gm3`), pure `Outcome` dispatch. |
| `permissions.rs` | 103 | Fail-closed `Access` (`DEFAULT`, `MENU_SAFE`, `OP2`, `CREATIVE`), `permission_granted` (`None` never grants), `access_reason`, `world_unavailable`. |
| `settings.rs` | 103 | Registers 7 Horizon `SettingSpec` toggles (`replace_command_key`, `animations`, `grid_mode`, `endless_music`, `auto_run_argument_free_macros`, `retain_clipboard_history`, `recommendations`). Drops gamma/FOV overrides (no Mixins on Horizon). |
| `palette.rs` | 1,331 | Palette query state, `HOME` presentation order, `VISIBLE = 9`, keyboard/mouse navigation, grid/list drawing, `Action` enum. |
| `palette_model.rs` | 137 | Toolkit-independent `CommandHistory` (cap 100), `HistoryNavigation`, `Shortcut` mapping (`Ctrl`/`Cmd` + `1/2/3/K/F/L/E/N/S/W/Shift+A/H/D` and `F1`), `cycle_tab`. |
| `fuzzy.rs` | 145 | Exact port of Java Spotlight scoring tiers (`0`/`10`/`15`/`20`/`30`/`40..55`/`60+d`) with tolerance-banded optimal-string-alignment distance operating on **UTF-16 code units** for parity. |
| `search_worker.rs` | 259 | Latest-request-wins background thread with immutable `Arc<Index>` snapshots, cooperative cancellation, and 64-entry LRU timing evidence (3 fast samples within budget enable inline search). |
| `calculator.rs` | 161 | Bounded arithmetic evaluator (`<= 512` UTF-16 units) returning decimal display + stack breakdown (`X stacks + Y`). |
| `custom_commands.rs` | 209 | Loads hot-reloaded JSON bundles from `spotlight/commands/*.json` and `spotlight/commands-disabled.json` (default `essentialsx.json` from `embedded.rs`). |
| `clipboard.rs` | 140 | `ClipboardHistory` recording **Spotlight-origin copies only** to `spotlight/clipboard-history.properties` (never reads the system clipboard). |
| `storage.rs` | 1,792 | `CoreStorage`-compatible big-endian binary reader/writer (`StorageReader`/`StorageWriter`, Java modified UTF-8, `MAX_BYTES = 2 MiB`) + minimal `java.util.Properties` parser/writer + `Locations`, `Macros`, `Banners`, `Preferences`, `SpotlightSettings`, `MusicPrefs`, and `Vault`. |
| `themes.rs` | 796 | 21 `ThemeColor` tokens (`#AARRGGBB`), `ThemeMetric` layout bounds, optional `font`, luminance-based `text_shadow()`, `ThemeLibrary` (Default + 4 Catppuccin presets + custom files). |
| `toast.rs` | 229 | Top-right slide-in toast stack (`TOAST_MS = 5000`, `MAX_VISIBLE = 5`), drawn on `spotlight:toasts`. |
| `world.rs` | 586 | Single-pass `Snapshot::read(host)` + pure formatters (`chunk_info`, `coordinates`, `cardinal`, `facing_report`, `position_report`, `dimension_report`, `world_time_report`, `moon_phase_report`, `target_block_report`, `find_entities`, `BlockSearch`, position-preserving `InventorySlot`). |
| `music.rs` | 388 | Static metadata catalog (`MusicTrack`), `MusicPlayer`, music-hook selection, `sound_source_pause`/`sound_source_stop(Music)` control. |
| `heads.rs` | 577 | Off-thread `ureq` client for `https://minecraft-heads.com/scripts/api.php` across 10 categories; strict UUID/control-char/URL allowlist (`textures.minecraft.net`); caches to `spotlight/minecraft-heads-<cat>.json` (16 MiB/cat, 50k/cat, 150k total). |
| `crypto.rs` | 1,065 | Fail-closed wire protocol for `CCΕNC:` (U+0395 Greek Capital Epsilon, gzip + 245B RSA PKCS#1 v1.5 chunks + sparse BaseUTF8) and `SPTENC:` (AES-256-GCM with AAD `0x01 || sender_uuid || recipient_uuid` + RSA-OAEP-SHA256). Includes pure-Rust stored-block gzip writer + full DEFLATE inflater. |
| `chat.rs` | 1,566 | `ChatKeys` (`spotlight/chat-key.pem`), `KeyRing`, off-thread `ProfileFetcher` (`sessionserver.mojang.com`), `ChatHistory` (`LOG_CAP = 200`, opt-in retention, plaintext reconnect confirmation guard), `prepare_send` / `receive_packet`. |
| `embedded.rs` | 2 | Hardcoded Rust `&str` constants `ESSENTIALSX` and `EN_US` (mirrors of `src/essentialsx.json` and `src/locale.json`). |

---

## 4. Mini-Games (`src/games/`)

Pure logic + `DrawContext` renderers in GUI pixels (no host calls):
- `mod.rs` (178L): shared `chrome`, `Rng`, `BG`, `Button::{Restart, Pause, Back}`, `hit_test`.
- `snake.rs` (363L): 20×16 grid, `MOVE_TICKS = 4`, wall/self collision.
- `tetris.rs` (529L): 10×20 board, 7-bag randomizer, rotation kicks, line clears.
- `game2048.rs` (305L): 4×4 slide/merge, `MAX_TILE = 1 << 30`.
- `dino.rs` (400L): 320×100 runner, jump/duck, `MAX_SPEED = 8.0`.

---

## 5. Utility & Editor Screens (`src/screens/`)

`screens/mod.rs` (605L) defines `ScreenAction` (`None`, `Close`, `Back`, `Toast`, `Send`, `OpenChat`, `Open(&'static str)`), thread-local theme helpers (`with_theme`, `color`, `shadow`), and shared panel/list/button drawing primitives.

| Screen Module | Lines | Role |
| --- | --- | --- |
| `macros.rs` | 2,344 | Combined MacroList + MacroEditor + MacroRun UI. |
| `themes_ui.rs` | 1,853 | Theme picker, 21-token color/metric editor, hex editing, presets. |
| `locations.rs` | 1,425 | Add/edit/list/teleport/sync saved waypoints & location menu. |
| `vault.rs` | 1,304 | 54-slot local vault grid + player inventory interaction. |
| `banner.rs` | 1,137 | Banner/shield pattern grid, layer list, Creative give. |
| `chest.rs` | 1,085 | Sparse 54-slot client chest pages over `storage::Vault`. |
| `selector.rs` | 1,024 | Entity selector (`@a/@e/@p/@r/@s[...]`) editor backed by live catalogs. |
| `heads.rs` | 897 | Online Minecraft Heads grid + server/visible heads view. |
| `recipes.rs` | 862 | Crafting recipe browser using SDK client-visible recipe data. |
| `kits.rs` | 847 | Saved inventory kits preview/save/restore over `storage::Vault`. |
| `music_ui.rs` | 603 | Music player track browser + `NowPlaying` footer widget. |
| `fill.rs` | 570 | `/fill` command builder (coordinate text inputs — no world gizmo selector). |
| `enchants.rs` | 513 | Custom enchantment levels menu (no ItemStack component codec in SDK). |
| `wiki.rs` | 472 | Explicit `https://minecraft.wiki/api.php` OpenSearch UI (confirmed links). |
| `look.rs` | 465 | Rotation-only look screen queuing `pending_look`. |
| `text_editor.rs` | 429 | Solid/gradient/rainbow/interleaved styled text editor. |
| `clone.rs` | 403 | `/clone` command builder (coordinate text inputs). |
| `chat.rs` | 383 | Encrypted/plaintext DM UI over `chat::ChatHistory`. |
| `settings_ui.rs` | 363 | In-mod settings toggles screen. |
| `sounds.rs` | 354 | Sound manager/previewer using `fuzzy` filtering. |
| `skull.rs` | 296 | Username/UUID player skull resolver. |
| `emoji.rs` | 233 | Emoji search & clipboard picker. |
| `about.rs` | 208 | About screen drawing `spotlight:gui/pfp`, version, Horyzon/Codeberg links. |
| `tasks.rs` | 187 | Active background search task monitor (`Stop`). |
| `current_song.rs` | 181 | Now playing pause/resume/stop controls. |
| `players.rs` | 165 | Shared screen for **`uuid`** and **`ping`** (`PlayerRow`, latency, copy UUID). |
| `clipboard_history.rs` | 143 | Local Spotlight-origin clipboard history browser. |
| `custom_commands.rs` | 130 | JSON command bundle enable/disable/reload screen. |
| `find.rs` | 110 | Block/entity search results panel. |
| `target_block.rs` | 100 | Targeted block details & copy screen (`ScreenAction::Open("targeted_block")`). |
| `notifications.rs` | 86 | Session notification history (newest first). |
| `smelt_time.rs` | 82 | Furnace smelting duration estimator. |

*(Note: `ScreenKind` has 32 variants including `ServerHeads`, `Uuid`, and `Ping`, which map onto `HeadsScreen` and `PlayersScreen`; `TargetBlock` is opened directly via `open_target_block`.)*

---

## 6. Storage & Persistence (`ConfigFiles`)

All persistence goes through Horizon's `ConfigFiles` service (which provides atomic replace and symlink/traversal rejection via `ConfigPath`). Note that `config_files()` is **`WorldOnly`** — reads/writes only happen after joining a world.

| Path | Format | Notes |
| --- | --- | --- |
| `spotlight.properties` | Properties | Favorites (cap 128) & recents. |
| `spotlight-locations.dat` | `CoreStorage` (`spotlight.locations.1`) | Byte-compatible with Kotlin (cap 4,096). |
| `spotlight-macros.dat` | `CoreStorage` (`spotlight.macros.1`) | Byte-compatible with Kotlin (cap 1,024, template <= 32,768 UTF-16 units). |
| `spotlight-banners.dat` | `CoreStorage` | Byte-compatible with Kotlin (max 20 layers, 50 history). |
| `spotlight/settings.properties` | Properties | Legacy settings mirror / migration. |
| `spotlight/music.properties` | Properties | `endless` toggle. |
| `spotlight/clipboard-history.properties` | Properties | Opt-in local Spotlight-origin copies (<= 1 MiB). |
| `spotlight/chat-key.pem` | PEM RSA-2048 | Generated off-thread on boot when missing. |
| `spotlight/commands/*.json` | JSON | Hot-reloaded command bundles (default `essentialsx.json`). |
| `spotlight/commands-disabled.json` | JSON | Disabled bundle list. |
| `spotlight/minecraft-heads-<cat>.json` | JSON | Remote head cache (10 categories). |
| `item-storage/vault.dat` *(under `data_files()`)* | `CoreStorage` (`spotlight.vault.1`) | **Not** byte-compatible with Kotlin's `vault.nbt`; stores `id + count + opaque SNBT string` (max 16 MiB). |

Load failures preserve the original file and emit a recovery copy (`spotlight-<name>-recovery-<id>.dat`).

---

## 7. Known Horizon SDK Deviations vs Fabric Spotlight

1. **No Mixins**: Extended FOV/gamma overrides (`ExtendedOptions.kt`), command-key `/` interception mixin, and live `SoundEngine` per-instance channel inspection are unavailable or limited to SDK APIs (`sound_source_pause`/`stop`).
2. **Signed Chat Verification**: Horizon SDK does not expose verified signed message content, so received `SPTENC:` Spotlight packets are **fail-closed and rejected** (cannot detect server ciphertext substitution).
3. **No `ItemStack` NBT Codec**: Vault/kits/chest persist opaque SNBT text in `vault.dat` instead of compressed `vault.nbt`.
4. **No Integrated-Server Seed Read / Saved Server Browser / Client Shutdown**: `seed`, `join_server`, and `shutdown` remain gated/unavailable in Horizon.
5. **No Resource-Pack Read API**: `music.rs` uses the static metadata table + `assets/spotlight/sounds.json` rather than walking active resource-pack graphs.
6. **No World Gizmo Corner Picker**: `fill.rs` and `clone.rs` use explicit coordinate text inputs.
7. **Crypto Wire Hardening**: `crypto.rs` uses stored-block gzip encoding (full inflate on decode), rejects trailing partial blocks in `cc_decrypt`, rejects invalid UTF-8 in `unpack_message`, and permits single gzip members only. No `CCΕNC:TEST:` dev backdoor exists.
8. **External Network Endpoints**: `https://minecraft-heads.com/scripts/api.php` (textures restricted to `textures.minecraft.net`), `https://minecraft.wiki/api.php` (OpenSearch), `https://sessionserver.mojang.com/session/minecraft/profile/{uuid}` (profile keys), and informational links (`https://hory.zone/`, `https://codeberg.org/horyzon/Spotlight/`, `https://modrinth.com/mods?g=categories:fabric`).

---

## 8. Testing

The crate contains **559 inline `#[test]` unit tests** inside `src/` (no separate integration tests under `tests/`, which is currently empty). Highest coverage areas:
- `screens/macros.rs` (39), `screens/themes_ui.rs` (33), `chat.rs` (30), `palette.rs` (29), `screens/vault.rs` (23), `screens/heads.rs` (21), `screens/locations.rs` (20), `screens/recipes.rs` (17), `screens/chest.rs` (16), `storage.rs` (14), `screens/banner.rs` (14), `commands.rs` (14), `crypto.rs` (13), `screens/selector.rs` (13), `games/tetris.rs` (13).
- Pure modules like `calculator.rs` can even be compiled standalone (`rustc --test src/calculator.rs`).
- Standard check command: `cargo test` (or `cargo horizon-mod build && cargo horizon-mod check target/horizon-mod/spotlight.hmod`).
