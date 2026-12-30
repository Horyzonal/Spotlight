# Spotlight Rust port — parallel ownership

One Zed thread per numbered row. These are assignments, not running jobs. Start each thread with this prompt, replacing NN with its number:

> Take scope NN from `build/horizon-rust/docs/port-ownership.md`. Compare the listed behavior with the Kotlin implementation after `1.2.0`. Implement missing behavior, add focused regression tests, and report remaining gaps and integration calls. Obey the write boundary in that document.

Rust root: `build/horizon-rust/` (nested Git repository, branch `horizon-rust`). Paths below are relative to that root. Kotlin reference: outer repository `1.2.0..13c573b`, especially `core/src/main/kotlin/zone/hory/spotlight/core/` and `src/main/kotlin/zone/hory/spotlight/`. Java/Kotlin, SDK, and other threads' files are read-only. Start from the current working tree, **not** a checkout of HEAD: substantial uncommitted work is shared.

| Thread | Exclusive write paths | Deliverable and regression case |
|---|---|---|
| 01 | `src/palette.rs`, `src/palette_model.rs` | Cmd/Ctrl+K action menu, setting search, `evaluate_palette` answers. Test command vs item actions, non-copyable results and Back. Report new action variants. |
| 02 | `src/item_facts.rs`, `src/search_operators.rs` | Compare `ItemFacts` and `SearchOperators` against Java. Test harvest tiers, metadata omissions, exclusions, invalid comparisons and Unicode completion. |
| 03 | `src/fuzzy.rs`, `src/search_worker.rs` | Match Java ranking, normalization cache and bounded results. Verify ties and cancellation of superseded searches. |
| 04 | `src/hotkeys.rs`, `src/settings.rs`, `src/screens/settings_ui.rs` | Hotkey editor, modifier semantics, settings focus, scrolling and slider persistence. Test release-only bindings, conflicts and failed saves. Provide focus API to 01 via coordinator. |
| 05 | `src/inventory_index.rs`, `src/screens/inventory_search.rs` | Match per-world container index and live-source validation. Test world switching, stale container IDs, malformed snapshots, variant quantities. |
| 06 | `src/calculator.rs`, `src/utilities.rs`, `src/screens/local_utilities.rs` | Finish utility calculators, brewing resolver where supported, notes/death history. Preserve `evaluate_palette` API for 01. Test failed saves and retries. |
| 07 | `src/storage.rs` | Java-compatible vault recovery and property migration. Preserve existing readers and unknown fields. Test corrupt data, revision limits and failed atomic writes. Report additive APIs to 08/09. |
| 08 | `src/screens/vault.rs`, `src/screens/chest.rs` | Vault, archive and chest UI parity. Test cursor preservation, drag cancellation and failed persistence. Request storage changes from 07; do not edit storage. |
| 09 | `src/screens/kits.rs`, `src/screens/banner.rs` | Component-preserving kit capture and banner import from serialized inventory. Test malformed stacks and inventory gaps; never substitute destructive slot edits. |
| 10 | `src/screens/enchants.rs`, `src/screens/text_editor.rs` | Enchantment compatibility, focus, badges and styled preview scrolling. Test small windows and unavailable mutations. |
| 11 | `src/screens/chat.rs`, `src/chat_fonts.rs` | Chat UI, Unicode font exceptions, timestamps and per-conversation drafts. Test switching recipients and formatted input. Leave protocol and key handling unchanged. |
| 12 | `src/clipboard.rs`, `src/screens/clipboard_history.rs` | Disabled-history privacy and malformed-file preservation. Test disable/re-enable and deletion failure. Report cache invalidation API. |
| 13 | `src/themes.rs`, `src/screens/themes_ui.rs` | Theme import, legacy name collisions and editor navigation. Test duplicate names and preservation of user files. |
| 14 | `src/toast.rs`, `src/screens/notifications.rs` | Match Kotlin wrapping, visibility count, age, animation and expiry. Test disabled animations and boundary times. |
| 15 | `src/music.rs`, `src/screens/music_ui.rs`, `src/screens/current_song.rs`, `src/screens/sounds.rs` | Runtime catalog and disc metadata, playback-state UI only. Test registry IDs and absent metadata. No audio downloads or music assets. |
| 16 | `src/custom_commands.rs`, `src/screens/custom_commands.rs`, `src/screens/macros.rs`, `src/screens/selector.rs` | Bundle invalidation, aliases, literal argument handling and macro previews. Test changed bundles, invalid inputs and auto-run opt-in. |
| 17 | `src/screens/diagnostics.rs`, `src/screens/mods.rs`, `src/screens/quit.rs` | Verify utility adapters, report redaction, confirmation and native quit refusal. No fabricated metrics. Report coordinator intents. |
| 18 | `src/screens/fill.rs`, `src/screens/clone.rs`, `src/screens/target_block.rs`, `src/screens/recipes.rs`, `src/screens/smelt_time.rs` | Match block details, tool icons, region materials and recipe allocation. Test missing metadata, unloaded targets and ingredient overlap. |
| 19 | `src/world.rs`, `src/permissions.rs`, `src/screens/look.rs`, `src/screens/locations.rs` | Snapshot safety, permission gates, look targets and location scope. Test no player, unknown permission, creative vs operator, changed dimension. |
| 20 | `src/screens/about.rs`, `src/heads.rs`, `src/locale.json`, `src/embedded.rs`, `THIRD_PARTY_NOTICES`, `README.md` | Compare current release metadata, credits, translation keys, head-browser user agent and documented SDK limits. Report manifest and asset changes to coordinator. Do not publish. |

## Coordinator only (original thread)

`src/lib.rs`, `src/app.rs`, `src/commands.rs`, `src/screens/mod.rs`, `Cargo.toml`, `Cargo.lock`, `horizon-mod.toml`, `docs/port-ownership.md`. All unlisted files are frozen. New files need an explicit allocation before creation. Coordinator handles module registration, action matching, shared hooks, SDK phases, catalog entries, assets, release workflow decisions and final packaging. In particular, 01 needs the existing Cmd/Ctrl+K capture shortcut in `app.rs` redirected to its menu once ready.

## Shared worktree rules

1. Read other files freely. Edit only the exact paths in your row, including tests. Keep tests inline. Do not change this table, create handoff files, update dependencies, format the workspace, reset, stash, stage, commit, push or publish.
2. Preserve existing interfaces until consumers are ready. Prefer additive methods. If another owner must change a call site or signature, send its exact path, signature and expected effect to the coordinator. Do not patch around a concurrent change or overwrite another thread's edits.
3. From the Rust root run `cargo test --offline --locked --quiet FILTER` with your actual test filter. Cargo may serialize builds. Check whitespace with `git --no-pager diff --check -- PATHS` for your tracked files. Inspect newly created files separately. Report other scopes' failures rather than editing them.
4. Return **scope, changed paths, tests run/results, required coordinator changes, unsupported SDK behavior**. No shared progress file. Coordinator integrates after handoffs and runs `cargo test --offline --locked --quiet`, `cargo horizon-mod build`, then `cargo horizon-mod check target/horizon-mod/spotlight.hmod`.
