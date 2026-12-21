//! Vault grid screen — ports ui/VaultGridScreen.kt + ui/VaultInteraction.kt.
//! 54 local slots + player-inventory COPY sources, detached cursor transactions,
//! fuzzy search over the current page. The real inventory is never touched:
//! copies come from the coordinator's world snapshot, obtains are server-
//! authoritative `/give` strings (ScreenAction::Send).
//!
//! components text (storage::StackRef). Consequences, all deliberate:
//! - maxStackSize is a suffix heuristic (no registry read); the server
//!   re-validates every /give. Upgrade when a registry API lands.
//!   item-argument codec before accepting component patches.
//! - the cursor is session-only (Rust Vault has no Cursor section); Back/Close
//!   returns it into the page (VaultInteraction.cancel), never discards.
//! - right-click, shift-click and drag-spread operate on detached drafts.
//!
//! Disk commit must succeed before the draft is published (Kotlin edit{}):
//! save_page rolls back on failure and refuses edits when the on-disk revision
//! moved (another screen saved).

use mod_api::{ConfigFiles, DrawContext, GameMode};

use crate::storage::{SlottedStack, StackRef, Vault, VaultPage};
use crate::world::{InventorySlot, Snapshot};

use super::{
    button, button_row, draw_panel, error_line, fit, in_rect, panel_rect, screen_bg, title,
    ScreenAction, ACCENT, BTN, MUTED, TEXT,
};

pub(crate) const PAGE_SLOTS: usize = 54;
pub(crate) const CELL: f32 = 20.0;
pub(crate) const COLS: usize = 9;

/// The SDK exposes item-compound SNBT, not an item-argument encoder. Accept
/// only the unambiguous component-free subset; never reinterpret a patch.
pub(crate) fn inventory_stack(slot: &InventorySlot) -> Result<Option<StackRef>, String> {
    let snbt = match slot {
        InventorySlot::Empty => return Ok(None),
        InventorySlot::SerializationFailed => return Err("Inventory stack serialization failed".into()),
        InventorySlot::Serialized(s) => s,
    };
    let fail = || "Inventory stack cannot be copied losslessly".to_string();
    let body = snbt.strip_prefix('{').and_then(|s| s.strip_suffix('}')).ok_or_else(fail)?;
    let (mut id, mut count, mut components) = (None, None, false);
    for field in body.split(',') {
        let (key, value) = field.trim().split_once(':').ok_or_else(fail)?;
        let value = value.trim();
        match key.trim().trim_matches('"') {
            "id" if id.is_none() => {
                let v = value.strip_prefix('"').and_then(|v| v.strip_suffix('"'))
                    .or_else(|| value.strip_prefix('\'').and_then(|v| v.strip_suffix('\'')))
                    .unwrap_or(value);
                if v.is_empty() || !v.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-:/".contains(&b)) { return Err(fail()); }
                id = Some(v.to_string());
            }
            "count" if count.is_none() => count = Some(value.parse::<i32>().map_err(|_| fail())?),
            "components" if !components && value == "{}" => components = true,
            _ => return Err(fail()),
        }
    }
    let stack = StackRef { id: id.ok_or_else(fail)?, count: count.unwrap_or(1), components: String::new() };
    stack_give_command(&stack).map_err(|_| fail())?;
    Ok(Some(stack))
}

pub(crate) fn inventory_cell(slots: &Option<Vec<InventorySlot>>, cell: usize) -> Result<Option<StackRef>, String> {
    let slots = slots.as_ref().filter(|s| s.len() == 36)
        .ok_or_else(|| "Cannot copy inventory: slot positions and item components are unavailable".to_string())?;
    let slot = if cell < 27 { cell + 9 } else { cell - 27 };
    inventory_stack(slots.get(slot).ok_or_else(|| "Invalid inventory slot".to_string())?)
}

pub(crate) fn inventory_items(slots: &Option<Vec<InventorySlot>>) -> Vec<Option<StackRef>> {
    (0..36).map(|i| inventory_cell(slots, i).ok().flatten()).collect()
}

/// this SDK pin). Wrong for modded items → defaults to 64; the server is the
/// final validator on /give and storage preserves counts verbatim. Upgrade to
/// a registry maxStackSize read when one lands.
pub(crate) fn max_stack(id: &str) -> i32 {
    let path = id.rsplit(':').next().unwrap_or(id);
    const ONE: &[&str] = &[
        "sword", "pickaxe", "axe", "shovel", "hoe", "helmet", "chestplate", "leggings", "boots",
        "shield", "elytra", "trident", "bow", "crossbow", "fishing_rod", "shears",
        "flint_and_steel", "spyglass", "brush", "carrot_on_a_stick", "warped_fungus_on_a_stick",
        "totem_of_undying", "saddle", "horse_armor", "enchanted_book", "music_disc", "goat_horn",
        "debug_stick", "knowledge_book", "shulker_box", "bed", "cake", "beetroot_soup",
        "mushroom_stew", "rabbit_stew", "suspicious_stew",
    ];
    if ONE.iter().any(|s| path == *s || path.ends_with(&format!("_{s}"))) {
        return 1;
    }
    const SIXTEEN: &[&str] = &[
        "ender_pearl", "snowball", "egg", "spawn_egg", "sign", "hanging_sign", "banner", "bucket",
        "potion", "honey_bottle", "armor_stand", "boat", "minecart", "experience_bottle",
        "written_book", "writable_book",
    ];
    if SIXTEEN.iter().any(|s| path == *s || path.ends_with(&format!("_{s}"))) {
        return 16;
    }
    64
}

/// Kotlin ItemStack.isSameItemSameComponents; components are opaque SNBT text,
/// so equality is textual (differently serialized equal components won't merge
/// — safe direction, never merges distinct items).
pub(crate) fn same_stack(a: &StackRef, b: &StackRef) -> bool {
    a.id == b.id && a.components == b.components
}

/// Server-authoritative give string. Security boundary: the id charset is
/// whitelisted and control characters are refused so stored text cannot smuggle
/// extra command lines; components are embedded verbatim as SNBT and the server
/// re-parses them (a malformed bracket just fails the command).
pub(crate) fn stack_give_command(s: &StackRef) -> Result<String, String> {
    let id = if s.id.contains(':') { s.id.clone() } else { format!("minecraft:{}", s.id) };
    if id.is_empty()
        || id.len() > 256
        || !id.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-:/".contains(&b))
    {
        return Err(format!("Invalid item id: {}", s.id));
    }
    if s.count < 1 || s.count > max_stack(&id) {
        return Err("Invalid stack count".into());
    }
    if s.components.chars().any(char::is_control) || s.components.encode_utf16().count() > 65536 {
        return Err("Invalid components".into());
    }
    Ok(if s.components.is_empty() {
        format!("/give @s {id} {}", s.count)
    } else {
        format!("/give @s {id}[{}] {}", s.components, s.count)
    })
}

pub(crate) fn creative_gate(in_world: bool, gamemode: Option<GameMode>) -> Result<(), String> {
    if !in_world {
        return Err("Join a world first".into());
    }
    if gamemode != Some(GameMode::Creative) {
        return Err("Creative mode required to give".into());
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Draft — pure port of ui/VaultInteraction.kt (detached transaction draft).
// ---------------------------------------------------------------------------

#[derive(Clone, Default)]
pub(crate) struct Draft {
    pub items: Vec<Option<StackRef>>,
    pub cursor: Option<StackRef>,
    pub source: Option<usize>,
}

impl Draft {
    pub fn from_items(slots: &[SlottedStack]) -> Self {
        let mut items = vec![None; PAGE_SLOTS];
        for s in slots {
            if (s.slot as usize) < PAGE_SLOTS {
                items[s.slot as usize] = Some(s.stack.clone());
            }
        }
        Draft { items, cursor: None, source: None }
    }

    pub fn to_slotted(&self) -> Vec<SlottedStack> {
        self.items
            .iter()
            .enumerate()
            .filter_map(|(i, s)| {
                s.as_ref().map(|st| SlottedStack { slot: i as u8, stack: st.clone() })
            })
            .collect()
    }

    fn with_count(s: &StackRef, n: i32) -> StackRef {
        let mut c = s.clone();
        c.count = n;
        c
    }

    /// Kotlin copy(raw, half): cursor must be empty; half rounds up.
    pub fn copy(&mut self, raw: &StackRef, half: bool) -> Result<(), String> {
        if self.cursor.is_some() {
            return Err("Place current local cursor first".into());
        }
        if raw.count < 1 || raw.count > max_stack(&raw.id) {
            return Err("Invalid stack count".into());
        }
        let n = raw.count;
        self.cursor = Some(Self::with_count(raw, if half { (n + 1) / 2 } else { n }));
        self.source = None;
        Ok(())
    }

    /// Kotlin click(slot, right): pickup full/half, place all/one with merge up
    /// to maxStackSize, left-click swap. Right-click on a different item is a
    /// no-op (vanilla semantics).
    pub fn click(&mut self, slot: usize, right: bool) -> Result<(), String> {
        if slot >= PAGE_SLOTS {
            return Err("Invalid slot".into());
        }
        let target = self.items[slot].clone();
        let Some(held) = self.cursor.clone() else {
            if let Some(t) = target {
                let n = t.count;
                let take = if right { (n + 1) / 2 } else { n };
                self.cursor = Some(Self::with_count(&t, take));
                self.source = Some(slot);
                self.items[slot] = if take == n { None } else { Some(Self::with_count(&t, n - take)) };
            }
            return Ok(());
        };
        let n = held.count;
        let merge = match &target {
            None => true,
            Some(t) => same_stack(&held, t),
        };
        if merge {
            let old = target.as_ref().map(|t| t.count).unwrap_or(0);
            let put = (if right { 1 } else { n }).min(max_stack(&held.id) - old);
            if put <= 0 {
                return Ok(());
            }
            let base = target.as_ref().unwrap_or(&held);
            self.items[slot] = Some(Self::with_count(base, old + put));
            self.cursor = if put == n { None } else { Some(Self::with_count(&held, n - put)) };
        } else if !right {
            self.items[slot] = Some(held);
            self.cursor = target;
            self.source = Some(slot);
        }
        Ok(())
    }

    /// Kotlin spread(slots, right): distribute across empty/matching slots.
    pub fn spread(&mut self, slots: &[usize], right: bool) {
        let Some(held) = self.cursor.clone() else { return };
        let n = held.count;
        let mut targets: Vec<usize> = Vec::new();
        for &s in slots {
            if s >= PAGE_SLOTS || targets.contains(&s) {
                continue;
            }
            match &self.items[s] {
                None => targets.push(s),
                Some(t) if same_stack(&held, t) && t.count < max_stack(&t.id) => targets.push(s),
                _ => {}
            }
        }
        if targets.is_empty() {
            return;
        }
        let each = if right { 1 } else { n / targets.len() as i32 };
        let mut remaining = n;
        for slot in targets {
            let old = self.items[slot].as_ref().map(|t| t.count).unwrap_or(0);
            let put = each.min(remaining).min(max_stack(&held.id) - old);
            if put > 0 {
                let base = self.items[slot].clone().unwrap_or_else(|| held.clone());
                self.items[slot] = Some(Self::with_count(&base, old + put));
            }
            remaining -= put;
        }
        self.cursor = if remaining == 0 { None } else { Some(Self::with_count(&held, remaining)) };
    }

    /// Kotlin insertCopy: merge into matching slots first, then fill empties;
    /// fails when the page cannot hold it all. Transactional: on any error the
    /// items and the saved cursor are restored (Kotlin discards the draft).
    pub fn insert_copy(&mut self, raw: &StackRef) -> Result<(), String> {
        let saved = self.cursor.take();
        let source = self.source;
        let before = self.items.clone();
        if let Err(e) = self.copy(raw, false) {
            self.cursor = saved;
            self.source = source;
            return Err(e);
        }
        let held = self.cursor.clone().unwrap();
        let mut order: Vec<usize> = (0..PAGE_SLOTS)
            .filter(|&i| self.items[i].as_ref().map(|t| same_stack(&held, t)).unwrap_or(false))
            .collect();
        order.extend((0..PAGE_SLOTS).filter(|&i| self.items[i].is_none()));
        for slot in order {
            if self.cursor.is_none() {
                break;
            }
            if let Err(e) = self.click(slot, false) {
                self.items = before;
                self.cursor = saved;
                self.source = source;
                return Err(e);
            }
        }
        if self.cursor.is_some() {
            self.items = before;
            self.cursor = saved;
            self.source = source;
            return Err("Page full; copy not saved".into());
        }
        self.cursor = saved;
        self.source = source;
        Ok(())
    }

    /// Kotlin cancel(preferred): return the cursor to the page, never discard.
    /// A completely full page keeps the cursor (caller must not lose it).
    pub fn cancel(&mut self, preferred: Option<usize>) {
        if self.cursor.is_none() {
            return;
        }
        let preferred = preferred.or(self.source).filter(|&slot| slot < PAGE_SLOTS);
        let mut candidates: Vec<usize> = preferred.into_iter().collect();
        candidates.extend((0..PAGE_SLOTS).filter(|i| Some(*i) != preferred));
        for slot in candidates {
            if self.cursor.is_none() {
                break;
            }
            let ok = match &self.items[slot] {
                None => true,
                Some(t) => same_stack(self.cursor.as_ref().unwrap(), t),
            };
            if ok {
                let _ = self.click(slot, false);
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Shared vault persistence + grid draw helpers (chest.rs reuses these).
// ---------------------------------------------------------------------------

pub(crate) fn load_vault(files: &dyn ConfigFiles) -> (Vault, bool, Option<String>) {
    match Vault::load(files) {
        Ok(v) => (v, true, None),
        Err(e) => (Vault::default(), false, Some(format!("Cannot load vault: {e}. Original preserved."))),
    }
}

/// Kotlin loadedRevision guard: another screen saved since our load → reload
/// and refuse the edit ("Storage changed; try again"). Fail-closed on read
/// errors so a corrupt file is never clobbered.
pub(crate) fn vault_guard(files: &dyn ConfigFiles, vault: &mut Vault) -> Result<(), String> {
    match Vault::load(files) {
        Ok(v) if v.revision != vault.revision => {
            *vault = v;
            Err("Storage changed; try again".into())
        }
        Ok(_) => Ok(()),
        Err(e) => Err(format!("Vault unavailable: {e}. Original preserved.")),
    }
}

/// Replace one page's items (and optionally name), creating the page if absent.
/// Rolls the in-memory pages back when the disk write fails.
pub(crate) fn save_page(
    files: &dyn ConfigFiles,
    vault: &mut Vault,
    number: u32,
    items: Vec<SlottedStack>,
    name: Option<String>,
) -> Result<(), String> {
    vault_guard(files, vault)?;
    let before = vault.pages.clone();
    match vault.pages.iter_mut().find(|p| p.number == number) {
        Some(p) => {
            p.items = items;
            if let Some(n) = name {
                p.name = n;
            }
        }
        None => vault.pages.push(VaultPage {
            number,
            name: name.unwrap_or_else(|| format!("Page {number}")),
            items,
        }),
    }
    vault.save(files).map_err(|e| {
        vault.pages = before;
        e.to_string()
    })
}

pub(crate) fn slot_rect(origin: [f32; 2], slot: usize) -> [f32; 4] {
    [
        origin[0] + (slot % COLS) as f32 * CELL,
        origin[1] + (slot / COLS) as f32 * CELL,
        CELL - 1.0,
        CELL - 1.0,
    ]
}

pub(crate) fn grid_hit(mouse: [f32; 2], origin: [f32; 2], slots: usize) -> Option<usize> {
    let w = COLS as f32 * CELL;
    let rows = (slots + COLS - 1) / COLS;
    if mouse[0] < origin[0]
        || mouse[0] >= origin[0] + w
        || mouse[1] < origin[1]
        || mouse[1] >= origin[1] + rows as f32 * CELL
    {
        return None;
    }
    let c = ((mouse[0] - origin[0]) / CELL) as usize;
    let r = ((mouse[1] - origin[1]) / CELL) as usize;
    let slot = r * COLS + c;
    if slot < slots {
        Some(slot)
    } else {
        None
    }
}

/// Slots are text-only (no item sprite API for raw ids): occupied fill + count,
/// a corner dot marks stored components, hover/selection gets an accent outline.
/// `dim` marks search-filtered slots (drawn empty, clicks ignored by callers).
pub(crate) fn draw_grid(
    d: &mut dyn DrawContext,
    origin: [f32; 2],
    items: &[Option<StackRef>],
    sel: Option<usize>,
    mouse: [f32; 2],
    dim: &[bool],
) {
    for (i, it) in items.iter().enumerate() {
        let r = slot_rect(origin, i);
        let hidden = dim.get(i).copied().unwrap_or(false);
        let shown = if hidden { None } else { it.as_ref() };
        d.fill(r, if shown.is_some() { BTN } else { 0xFF15151C });
        if sel == Some(i) || in_rect(mouse, r) {
            d.fill([r[0], r[1], r[2], 1.0], ACCENT);
            d.fill([r[0], r[1] + r[3] - 1.0, r[2], 1.0], ACCENT);
            d.fill([r[0], r[1], 1.0, r[3]], ACCENT);
            d.fill([r[0] + r[2] - 1.0, r[1], 1.0, r[3]], ACCENT);
        }
        if let Some(s) = shown {
            if s.count > 1 {
                let t = s.count.to_string();
                let w = d.text_width(&t);
                d.text(&t, [r[0] + r[2] - w - 1.0, r[1] + r[3] - 9.0], TEXT, false);
            }
            if !s.components.is_empty() {
                d.fill([r[0] + 1.0, r[1] + 1.0, 2.0, 2.0], ACCENT);
            }
        }
    }
}

// ---------------------------------------------------------------------------
// VaultScreen
// ---------------------------------------------------------------------------

const BUTTONS: [&str; 4] = ["Prev", "Next", "Give cursor", "Back"];

pub struct VaultScreen {
    files: &'static dyn ConfigFiles,
    vault: Vault,
    load_ok: bool,
    page: u32,
    draft: Draft,
    drag: Option<(bool, Vec<usize>)>,
    inventory: Option<Vec<InventorySlot>>,
    in_world: bool,
    gamemode: Option<GameMode>,
    query: String,
    search_focus: bool,
    /// Flattened cell selection: 0..53 local, 54..89 player copy sources.
    sel: usize,
    error: Option<String>,
    notice: String,
}

impl VaultScreen {
    pub fn new(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let (vault, load_ok, error) = load_vault(files);
        let draft = Draft::from_items(&vault.page(1).items);
        VaultScreen {
            files,
            vault,
            load_ok,
            page: 1,
            draft,
            drag: None,
            inventory: snap.inventory_slots.clone(),
            in_world: snap.in_world,
            gamemode: snap.gamemode,
            query: String::new(),
            search_focus: false,
            sel: 0,
            error,
            notice: "Real inventory unchanged · cursor returned on close".into(),
        }
    }

    /// Coordinator may refresh copy sources each tick (Kotlin inventorySnapshot).
    pub fn update_inventory(&mut self, _inv: &[(String, u32)]) {
        self.inventory = None;
    }

    /// Coordinator must refresh this from the same current Snapshot every tick.
    pub fn update_inventory_slots(&mut self, slots: &Option<Vec<InventorySlot>>) {
        self.inventory = slots.clone();
    }

    fn panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 360.0, 350.0)
    }
    fn search_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 26.0, panel[2] - 16.0, 18.0]
    }
    fn local_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + ((panel[2] - COLS as f32 * CELL) / 2.0).max(4.0), panel[1] + 62.0]
    }
    fn inv_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + ((panel[2] - COLS as f32 * CELL) / 2.0).max(4.0), panel[1] + 200.0]
    }
    fn buttons_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 4.0, panel[1] + 286.0, panel[2] - 8.0, 20.0]
    }

    fn player_items(&self) -> Vec<Option<StackRef>> {
        inventory_items(&self.inventory)
    }

    /// Search filter over the local grid (fuzzy on item id — hover names need a
    fn dimmed(&self) -> Vec<bool> {
        self.draft
            .items
            .iter()
            .map(|it| {
                if self.query.is_empty() {
                    false
                } else {
                    match it {
                        Some(s) => crate::fuzzy::score(&self.query, &s.id).is_none(),
                        None => true,
                    }
                }
            })
            .collect()
    }

    /// Transact on a fresh view of the draft; publish only after the disk commit
    /// succeeds. On failure the draft is rolled back (and re-synced if the guard
    /// reloaded the vault).
    fn edit(&mut self, f: impl FnOnce(&mut Draft) -> Result<(), String>) -> Result<(), String> {
        if !self.load_ok {
            return Err("Vault failed to load; edits refused".into());
        }
        let before = self.draft.clone();
        let rev = self.vault.revision;
        if let Err(e) = f(&mut self.draft) {
            self.draft = before;
            return Err(e);
        }
        let items = self.draft.to_slotted();
        if let Err(e) = save_page(self.files, &mut self.vault, self.page, items, None) {
            self.draft = before;
            if self.vault.revision != rev {
                let cursor = self.draft.cursor.take();
                self.draft = Draft::from_items(&self.vault.page(self.page).items);
                self.draft.cursor = cursor;
            }
            return Err(e);
        }
        Ok(())
    }

    fn give_stack(&mut self, raw: &StackRef, notice: &str) -> ScreenAction {
        if let Err(e) = creative_gate(self.in_world, self.gamemode) {
            self.error = Some(e);
            return ScreenAction::None;
        }
        match stack_give_command(raw) {
            Ok(cmd) => {
                self.notice = notice.into();
                self.error = None;
                ScreenAction::Send(cmd)
            }
            Err(e) => {
                self.error = Some(e);
                ScreenAction::None
            }
        }
    }

    fn activate_cell(&mut self, idx: usize, right: bool, shift: bool) -> ScreenAction {
        if idx >= 90 {
            return ScreenAction::None;
        }
        self.error = None;
        if idx < PAGE_SLOTS {
            if self.draft.cursor.is_none() && self.dimmed()[idx] {
                return ScreenAction::None;
            }
            if shift {
                let Some(raw) = self.draft.items[idx].clone() else { return ScreenAction::None };
                return self.give_stack(&raw, "Creative copy requested; saved original unchanged");
            }
            if let Err(e) = self.edit(|d| d.click(idx, right)) {
                self.error = Some(e);
            }
            ScreenAction::None
        } else {
            let raw = match inventory_cell(&self.inventory, idx - PAGE_SLOTS) {
                Ok(Some(raw)) => raw,
                Ok(None) => return ScreenAction::None,
                Err(e) => { self.error = Some(e); return ScreenAction::None; }
            };
            let result = if shift { self.edit(|d| d.insert_copy(&raw)) } else { self.draft.copy(&raw, right) };
            if let Err(e) = result { self.error = Some(e); }
            ScreenAction::None
        }
    }

    fn goto_page(&mut self, n: u32) {
        if self.draft.cursor.is_some() {
            if let Err(e) = self.edit(|d| {
                d.cancel(None);
                Ok(())
            }) {
                self.error = Some(e);
                return;
            }
        }
        if self.draft.cursor.is_some() {
            self.error = Some("Page full; cursor retained".into());
            return;
        }
        self.page = n;
        let cursor = self.draft.cursor.take();
        self.draft = Draft::from_items(&self.vault.page(n).items);
        self.draft.cursor = cursor;
        self.sel = 0;
    }

    fn activate_button(&mut self, i: usize) -> ScreenAction {
        match i {
            0 => {
                if self.page > 1 {
                    self.goto_page(self.page - 1);
                }
                ScreenAction::None
            }
            1 => {
                if self.page < i32::MAX as u32 {
                    self.goto_page(self.page + 1);
                }
                ScreenAction::None
            }
            2 => match self.draft.cursor.clone() {
                Some(raw) => self.give_stack(&raw, "Creative copy requested; local cursor retained"),
                None => {
                    self.error = Some("Pick up a local item first".into());
                    ScreenAction::None
                }
            },
            _ => self.close(),
        }
    }

    /// Back/Close: return the cursor into the page first (never discard). A
    /// failed commit keeps the screen open so the cursor is not lost.
    fn close(&mut self) -> ScreenAction {
        if self.draft.cursor.is_some() {
            if let Err(e) = self.edit(|d| {
                d.cancel(None);
                Ok(())
            }) {
                return ScreenAction::Toast(format!("Cannot close: {e}"));
            }
        }
        if self.draft.cursor.is_some() {
            return ScreenAction::Toast("Cannot close: page full; cursor retained".into());
        }
        ScreenAction::Back
    }

    fn move_sel(&mut self, key: &str) {
        if key == "key.keyboard.down" && (PAGE_SLOTS - COLS..PAGE_SLOTS).contains(&self.sel) {
            self.sel += COLS;
            return;
        }
        if key == "key.keyboard.up" && (PAGE_SLOTS..PAGE_SLOTS + COLS).contains(&self.sel) {
            self.sel -= COLS;
            return;
        }
        let (base, rows) = if self.sel < PAGE_SLOTS { (0, 6) } else { (PAGE_SLOTS, 4) };
        let i = self.sel - base;
        let last = rows * COLS - 1;
        let next = match key {
            "key.keyboard.up" => i.saturating_sub(COLS),
            "key.keyboard.down" => (i + COLS).min(last),
            "key.keyboard.left" => i.saturating_sub(1),
            _ => (i + 1).min(last),
        };
        self.sel = base + next;
    }

    // --- contract ------------------------------------------------------------

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        self.cancel_drag();
        let ctrl = modifiers & 2 != 0;
        let shift = modifiers & 1 != 0;
        if key == "key.keyboard.escape" {
            if self.search_focus {
                self.search_focus = false;
                return ScreenAction::None;
            }
            if !self.query.is_empty() {
                self.query.clear();
                return ScreenAction::None;
            }
            return self.close();
        }
        if key == "key.keyboard.tab" {
            self.search_focus = !self.search_focus;
            return ScreenAction::None;
        }
        if self.search_focus {
            match key {
                "key.keyboard.backspace" => {
                    self.query.pop();
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.search_focus = false,
                _ => {}
            }
            return ScreenAction::None;
        }
        match key {
            "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.left" | "key.keyboard.right" => {
                self.move_sel(key);
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => {
                self.activate_cell(self.sel, ctrl, shift)
            }
            k @ ("key.keyboard.1" | "key.keyboard.2" | "key.keyboard.3" | "key.keyboard.4"
            | "key.keyboard.5" | "key.keyboard.6" | "key.keyboard.7" | "key.keyboard.8"
            | "key.keyboard.9") => {
                if self.sel < PAGE_SLOTS && self.draft.items[self.sel].is_some() {
                    let _ = k;
                    self.error = Some("Cannot target an empty hotbar slot with /give".into());
                }
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        self.cancel_drag();
        if self.search_focus && !c.is_control() && self.query.encode_utf16().count() + c.len_utf16() <= 200 {
            self.query.push(c);
        }
    }

    /// Capture a placement press. If false, dispatch the press through click_with_button.
    pub fn begin_drag(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool, shift: bool) -> bool {
        self.cancel_drag();
        if shift || self.draft.cursor.is_none() { return false; }
        let Some(slot) = grid_hit(mouse, Self::local_origin(Self::panel(size)), PAGE_SLOTS) else { return false };
        self.search_focus = false;
        self.sel = slot;
        self.drag = Some((right, vec![slot]));
        true
    }

    /// Record local slots crossed while the captured button remains down.
    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        if let Some(slot) = grid_hit(mouse, Self::local_origin(Self::panel(size)), PAGE_SLOTS) {
            if let Some((_, slots)) = &mut self.drag {
                if !slots.contains(&slot) { slots.push(slot); }
            }
        }
    }

    /// Release the captured button; returns false for an unrelated release.
    pub fn end_drag(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool) -> bool {
        if self.drag.as_ref().map(|d| d.0) != Some(right) { return false; }
        let (_, slots) = self.drag.take().unwrap();
        self.error = None;
        if slots.len() > 1 {
            if let Err(e) = self.edit(|d| { d.spread(&slots, right); Ok(()) }) { self.error = Some(e); }
        } else if let Some(slot) = grid_hit(mouse, Self::local_origin(Self::panel(size)), PAGE_SLOTS) {
            self.activate_cell(slot, right, false);
        }
        true
    }

    /// Discard a capture without changing the draft.
    pub fn cancel_drag(&mut self) { self.drag = None; }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        self.click_with_button(mouse, size, false, false)
    }

    pub fn click_with_button(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool, shift: bool) -> ScreenAction {
        self.cancel_drag();
        let panel = Self::panel(size);
        if in_rect(mouse, Self::search_rect(panel)) {
            self.search_focus = true;
            return ScreenAction::None;
        }
        self.search_focus = false;
        if let Some(slot) = grid_hit(mouse, Self::local_origin(panel), PAGE_SLOTS) {
            self.sel = slot;
            return self.activate_cell(slot, right, shift);
        }
        if let Some(i) = grid_hit(mouse, Self::inv_origin(panel), 36) {
            self.sel = PAGE_SLOTS + i;
            return self.activate_cell(self.sel, right, shift);
        }
        if right { return ScreenAction::None; }
        let row = Self::buttons_rect(panel);
        for (i, _) in BUTTONS.iter().enumerate() {
            if in_rect(mouse, button_row(row, BUTTONS.len(), i)) {
                return self.activate_button(i);
            }
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        self.cancel_drag();
        // Wheel pages through the local grid rows (no scrollable list here).
        if delta > 0.0 {
            self.sel = self.sel.saturating_sub(COLS);
        } else if delta < 0.0 {
            self.sel = (self.sel + COLS).min(89);
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = Self::panel(size);
        draw_panel(d, panel);
        title(d, panel, "Vault grid");

        let sr = Self::search_rect(panel);
        d.fill(sr, BTN);
        if self.search_focus {
            d.fill([sr[0], sr[1], sr[2], 1.0], ACCENT);
            d.fill([sr[0], sr[1] + sr[3] - 1.0, sr[2], 1.0], ACCENT);
        }
        let shown = fit(d, &self.query, sr[2] - 10.0);
        let color = if self.query.is_empty() { MUTED } else { TEXT };
        let text = if self.query.is_empty() { "Search items (Tab)" } else { &shown };
        d.text(text, [sr[0] + 5.0, sr[1] + 5.0], color, false);
        if self.search_focus && now_ms / 500 % 2 == 0 {
            let cx = sr[0] + 5.0 + d.text_width(text);
            d.fill([cx, sr[1] + 3.0, 1.0, 12.0], TEXT);
        }

        let name = self.vault.page(self.page).name;
        let label = format!("Page {} · {}", self.page, name);
        let label = fit(d, &label, panel[2] - 16.0);
        d.text(&label, [panel[0] + 8.0, panel[1] + 48.0], MUTED, false);

        let dim = self.dimmed();
        draw_grid(d, Self::local_origin(panel), &self.draft.items, Some(self.sel), mouse, &dim);
        d.text("Inventory copies · unsupported stacks hidden", [panel[0] + 8.0, panel[1] + 186.0], MUTED, false);
        let inv = self.player_items();
        let inv_sel = if self.sel >= PAGE_SLOTS { Some(self.sel - PAGE_SLOTS) } else { None };
        draw_grid(d, Self::inv_origin(panel), &inv, inv_sel, mouse, &[]);

        let row = Self::buttons_rect(panel);
        for (i, label) in BUTTONS.iter().enumerate() {
            button(d, button_row(row, BUTTONS.len(), i), label, mouse, false, true);
        }

        // Hovered cell info, else the notice line.
        let hover = grid_hit(mouse, Self::local_origin(panel), PAGE_SLOTS)
            .and_then(|s| self.draft.items[s].as_ref().map(|st| (s, st)))
            .or_else(|| {
                grid_hit(mouse, Self::inv_origin(panel), 36)
                    .and_then(|i| inv[i].as_ref().map(|st| (PAGE_SLOTS + i, st)))
            });
        let status = match hover {
            Some((_, st)) => format!("{} ×{}{}", st.id, st.count, if st.components.is_empty() { "" } else { " · components" }),
            None => self.notice.clone(),
        };
        let status = fit(d, &status, panel[2] - 16.0);
        d.text(&status, [panel[0] + 8.0, panel[1] + 312.0], TEXT, false);
        let hint = fit(d, "Enter act · Ctrl+Enter right · Shift+Enter copy", panel[2] - 16.0);
        d.text(&hint, [panel[0] + 8.0, panel[1] + 328.0], MUTED, false);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::tests::MockFiles;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn files() -> &'static MockFiles {
        Box::leak(Box::new(MockFiles::new()))
    }

    fn snap(gamemode: Option<GameMode>) -> Snapshot {
        Snapshot {
            in_world: true,
            gamemode,
            inventory: vec![("minecraft:stone".into(), 64), ("minecraft:diamond_sword".into(), 1)],
            ..Default::default()
        }
    }

    fn stack(id: &str, count: i32) -> StackRef {
        StackRef { id: id.into(), count, components: String::new() }
    }

    fn slotted(slot: u8, id: &str, count: i32) -> SlottedStack {
        SlottedStack { slot, stack: stack(id, count) }
    }

    #[test]
    fn drag_spread_transaction_and_cancel() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.cursor = Some(stack("minecraft:stone", 10));
        let o = VaultScreen::local_origin(VaultScreen::panel(SIZE));
        let a = [o[0] + 2.0, o[1] + 2.0];
        let b = [o[0] + CELL + 2.0, o[1] + 2.0];
        assert!(s.begin_drag(a, SIZE, false, false));
        s.drag(b, SIZE);
        s.drag(b, SIZE);
        assert!(!s.end_drag(b, SIZE, true));
        assert!(s.end_drag(b, SIZE, false));
        assert_eq!(s.draft.items[0].as_ref().unwrap().count, 5);
        assert_eq!(s.draft.items[1].as_ref().unwrap().count, 5);
        assert!(s.draft.cursor.is_none());
        let reloaded = VaultScreen::new(f, &snap(None));
        assert_eq!(reloaded.draft.items[1].as_ref().unwrap().count, 5);
        s.draft.cursor = Some(stack("minecraft:stone", 3));
        assert!(s.begin_drag(a, SIZE, true, false));
        s.drag(b, SIZE);
        s.cancel_drag();
        assert!(!s.end_drag(b, SIZE, true));
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 3);
    }

    #[test]
    fn navigation_and_filtered_placement() {
        let mut s = VaultScreen::new(files(), &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 4));
        s.query = "stone".into();
        s.activate_cell(0, false, false);
        s.activate_cell(1, false, false);
        assert_eq!(s.draft.items[1].as_ref().unwrap().count, 4);
        s.sel = 50;
        s.key("key.keyboard.down", 0);
        assert_eq!(s.sel, 59);
        s.key("key.keyboard.up", 0);
        assert_eq!(s.sel, 50);
        let origin = VaultScreen::local_origin(VaultScreen::panel(SIZE));
        s.click([origin[0] + 2.0 * CELL + 1.0, origin[1] + 1.0], SIZE);
        assert_eq!(s.sel, 2);
    }

    #[test]
    fn page_change_keeps_full_page_cursor_on_source_page() {
        let mut s = VaultScreen::new(files(), &snap(Some(GameMode::Creative)));
        s.draft.items = vec![Some(stack("minecraft:stone", 64)); PAGE_SLOTS];
        s.draft.cursor = Some(stack("minecraft:dirt", 1));
        s.goto_page(2);
        assert_eq!(s.page, 1);
        assert_eq!(s.draft.cursor.as_ref().unwrap().id, "minecraft:dirt");
    }

    #[test]
    fn edit_error_rolls_back_and_search_respects_utf16_limit() {
        let mut s = VaultScreen::new(files(), &snap(Some(GameMode::Creative)));
        assert!(s.edit(|d| { d.items[0] = Some(stack("stone", 1)); Err("failed".into()) }).is_err());
        assert!(s.draft.items[0].is_none());
        s.search_focus = true;
        s.query = "a".repeat(199);
        s.ch('😀');
        assert_eq!(s.query.len(), 199);
    }

    #[test]
    fn close_refuses_to_discard_cursor_when_page_full() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items = vec![Some(stack("minecraft:stone", 64)); PAGE_SLOTS];
        s.draft.cursor = Some(stack("minecraft:dirt", 1));
        assert_ne!(s.close(), ScreenAction::Back);
        assert_eq!(s.draft.cursor.as_ref().unwrap().id, "minecraft:dirt");
    }

    #[test]
    fn cancel_prefers_source_after_swap() {
        let mut d = Draft::from_items(&[slotted(5, "minecraft:stone", 1), slotted(7, "minecraft:dirt", 1)]);
        d.click(5, false).unwrap();
        d.click(7, false).unwrap();
        d.cancel(None);
        assert_eq!(d.items[7].as_ref().unwrap().id, "minecraft:stone");
        assert_eq!(d.items[0].as_ref().unwrap().id, "minecraft:dirt");
        assert!(d.cursor.is_none());
    }

    // --- pure Draft (VaultInteraction) ---------------------------------------

    #[test]
    fn click_pickup_place_swap_merge() {
        let mut d = Draft::from_items(&[slotted(0, "minecraft:stone", 10)]);
        d.click(0, false).unwrap();
        assert_eq!(d.cursor.as_ref().unwrap().count, 10);
        assert!(d.items[0].is_none());
        // place into empty slot 1
        d.click(1, false).unwrap();
        assert!(d.cursor.is_none());
        assert_eq!(d.items[1].as_ref().unwrap().count, 10);
        // right-click pickup halves (round up)
        d.click(1, true).unwrap();
        assert_eq!(d.cursor.as_ref().unwrap().count, 5);
        assert_eq!(d.items[1].as_ref().unwrap().count, 5);
        // merge back up to the same count
        d.click(1, false).unwrap();
        assert_eq!(d.items[1].as_ref().unwrap().count, 10);
        assert!(d.cursor.is_none());
        // swap with a different item
        d.items[2] = Some(stack("minecraft:dirt", 3));
        d.click(1, false).unwrap(); // pick up stone
        d.click(2, false).unwrap(); // swap
        assert_eq!(d.items[2].as_ref().unwrap().id, "minecraft:stone");
        assert_eq!(d.cursor.as_ref().unwrap().id, "minecraft:dirt");
        // right-click on a different item is a no-op
        d.click(1, true).unwrap();
        assert_eq!(d.cursor.as_ref().unwrap().id, "minecraft:dirt");
    }

    #[test]
    fn merge_respects_max_stack() {
        let mut d = Draft::from_items(&[slotted(0, "minecraft:ender_pearl", 15)]);
        d.cursor = Some(stack("minecraft:ender_pearl", 5));
        d.click(0, false).unwrap();
        assert_eq!(d.items[0].as_ref().unwrap().count, 16);
        assert_eq!(d.cursor.as_ref().unwrap().count, 4);
        // full slot refuses further placement
        d.click(0, false).unwrap();
        assert_eq!(d.cursor.as_ref().unwrap().count, 4);
    }

    #[test]
    fn spread_even_and_right() {
        let mut d = Draft::default();
        d.items = vec![None; PAGE_SLOTS];
        d.cursor = Some(stack("minecraft:stone", 10));
        d.spread(&[0, 1, 2, 0], false);
        assert_eq!(d.items[0].as_ref().unwrap().count, 3);
        assert_eq!(d.items[1].as_ref().unwrap().count, 3);
        assert_eq!(d.items[2].as_ref().unwrap().count, 3);
        assert_eq!(d.cursor.as_ref().unwrap().count, 1);
        let mut r = Draft::default();
        r.items = vec![None; PAGE_SLOTS];
        r.cursor = Some(stack("minecraft:stone", 4));
        r.spread(&[0, 1, 2, 3], true);
        for i in 0..4 {
            assert_eq!(r.items[i].as_ref().unwrap().count, 1);
        }
        assert!(r.cursor.is_none());
    }

    #[test]
    fn insert_copy_merges_then_fills_and_fails_when_full() {
        let mut d = Draft::from_items(&[slotted(0, "minecraft:stone", 60)]);
        d.insert_copy(&stack("minecraft:stone", 10)).unwrap();
        assert_eq!(d.items[0].as_ref().unwrap().count, 64);
        assert_eq!(d.items[1].as_ref().unwrap().count, 6);
        assert!(d.cursor.is_none());
        // full page: every slot occupied by a different item
        let mut full = Draft::default();
        full.items = (0..PAGE_SLOTS).map(|_| Some(stack("minecraft:dirt", 1))).collect();
        assert!(full.insert_copy(&stack("minecraft:stone", 1)).is_err());
        // failure is transactional: items untouched, prior cursor restored
        let mut held = Draft::default();
        held.items = (0..PAGE_SLOTS).map(|_| Some(stack("minecraft:dirt", 64))).collect();
        held.cursor = Some(stack("minecraft:stone", 2));
        assert!(held.insert_copy(&stack("minecraft:dirt", 1)).is_err());
        assert_eq!(held.cursor.as_ref().unwrap().id, "minecraft:stone");
        assert_eq!(held.cursor.as_ref().unwrap().count, 2);
        assert_eq!(held.items[0].as_ref().unwrap().count, 64);
        // invalid raw count restores the cursor too
        let mut bad = Draft::default();
        bad.cursor = Some(stack("minecraft:stone", 3));
        assert!(bad.insert_copy(&stack("minecraft:stone", 0)).is_err());
        assert_eq!(bad.cursor.as_ref().unwrap().count, 3);
    }

    #[test]
    fn cancel_returns_cursor_preferred_first_never_discards() {
        let mut d = Draft::from_items(&[slotted(5, "minecraft:stone", 1)]);
        d.cursor = Some(stack("minecraft:stone", 2));
        d.cancel(Some(5));
        assert!(d.cursor.is_none());
        assert_eq!(d.items[5].as_ref().unwrap().count, 3);
        // completely full page keeps the cursor
        let mut full = Draft::default();
        full.items = (0..PAGE_SLOTS).map(|_| Some(stack("minecraft:dirt", 64))).collect();
        full.cursor = Some(stack("minecraft:stone", 1));
        full.cancel(None);
        assert!(full.cursor.is_some());
    }

    #[test]
    fn max_stack_heuristic() {
        assert_eq!(max_stack("minecraft:diamond_sword"), 1);
        assert_eq!(max_stack("minecraft:ender_pearl"), 16);
        assert_eq!(max_stack("minecraft:white_banner"), 16);
        assert_eq!(max_stack("minecraft:stone"), 64);
        assert_eq!(max_stack("minecraft:shulker_box"), 1);
    }

    #[test]
    fn give_command_strings_and_validation() {
        assert_eq!(stack_give_command(&stack("minecraft:stone", 64)).unwrap(), "/give @s minecraft:stone 64");
        let mut s = stack("minecraft:stone", 1);
        s.components = "damage:0".into();
        assert_eq!(stack_give_command(&s).unwrap(), "/give @s minecraft:stone[damage:0] 1");
        // namespace normalization
        assert_eq!(stack_give_command(&stack("stone", 2)).unwrap(), "/give @s minecraft:stone 2");
        // injection / invalid input refused
        assert!(stack_give_command(&stack("stone; /op attacker", 1)).is_err());
        assert!(stack_give_command(&stack("minecraft:stone", 0)).is_err());
        assert!(stack_give_command(&stack("minecraft:ender_pearl", 64)).is_err());
        let mut bad = stack("minecraft:stone", 1);
        bad.components = "x\n/y".into();
        assert!(stack_give_command(&bad).is_err());
    }

    // --- screen ---------------------------------------------------------------

    #[test]
    fn inventory_copy_uses_slots_and_refuses_component_loss() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        let mut slots = vec![InventorySlot::Empty; 36];
        slots[9] = InventorySlot::Serialized(r#"{id:"minecraft:stone",count:5}"#.into());
        slots[0] = InventorySlot::Serialized(r#"{id:"minecraft:diamond",count:2,components:{"minecraft:custom_name":"x"}}"#.into());
        s.update_inventory_slots(&Some(slots));
        assert_eq!(s.activate_cell(PAGE_SLOTS, true, false), ScreenAction::None);
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 3);
        s.draft.cursor = None;
        assert_eq!(s.activate_cell(PAGE_SLOTS + 27, false, false), ScreenAction::None);
        assert!(s.error.as_deref().unwrap().contains("losslessly"));
        assert!(s.draft.cursor.is_none());
    }

    #[test]
    fn mouse_buttons_split_and_copy_stacks() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 5));
        let o = VaultScreen::local_origin(VaultScreen::panel(SIZE));
        let first = [o[0] + 5.0, o[1] + 5.0];
        let second = [o[0] + 23.0, o[1] + 5.0];
        assert_eq!(s.click_with_button(first, SIZE, true, false), ScreenAction::None);
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 3);
        assert_eq!(s.draft.items[0].as_ref().unwrap().count, 2);
        s.click_with_button(second, SIZE, true, false);
        assert_eq!(s.draft.items[1].as_ref().unwrap().count, 1);
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 2);
        let action = s.click_with_button(first, SIZE, false, true);
        assert_eq!(action, ScreenAction::Send("/give @s minecraft:stone 2".into()));
        assert_eq!(s.draft.items[0].as_ref().unwrap().count, 2);
    }

    #[test]
    fn shift_local_gives_and_player_copy_is_refused() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 3));
        // Shift+Enter on local slot 0 → /give, original unchanged
        s.sel = 0;
        let a = s.key("key.keyboard.enter", 1);
        assert_eq!(a, ScreenAction::Send("/give @s minecraft:stone 3".into()));
        assert_eq!(s.draft.items[0].as_ref().unwrap().count, 3);
        // Inventory positions and components cannot be inferred.
        let panel = VaultScreen::panel(SIZE);
        let inv_origin = VaultScreen::inv_origin(panel);
        let a = s.click([inv_origin[0] + 5.0, inv_origin[1] + 5.0], SIZE);
        assert_eq!(a, ScreenAction::None);
        assert!(s.draft.cursor.is_none());
        assert!(s.error.as_deref().unwrap().contains("slot positions"));
    }

    #[test]
    fn shift_player_refuses_lossy_copy() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.sel = PAGE_SLOTS; // first player cell (stone ×64)
        let a = s.key("key.keyboard.enter", 1);
        assert_eq!(a, ScreenAction::None);
        let saved = Vault::load(f).unwrap();
        assert!(saved.page(1).items.is_empty());
        assert!(s.error.as_deref().unwrap().contains("item components"));
        assert!(s.draft.cursor.is_none());
    }

    #[test]
    fn give_refused_outside_creative() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Survival)));
        s.draft.items[0] = Some(stack("minecraft:stone", 1));
        s.sel = 0;
        assert_eq!(s.key("key.keyboard.enter", 1), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("Creative mode required to give"));
        let mut s2 = VaultScreen::new(f, &Snapshot::default());
        s2.draft.items[0] = Some(stack("minecraft:stone", 1));
        s2.sel = 0;
        s2.key("key.keyboard.enter", 1);
        assert_eq!(s2.error.as_deref(), Some("Join a world first"));
    }

    #[test]
    fn local_click_persists_and_close_returns_cursor() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 7));
        let panel = VaultScreen::panel(SIZE);
        let o = VaultScreen::local_origin(panel);
        // pick up slot 0 (commits empty page), cursor held
        s.click([o[0] + 5.0, o[1] + 5.0], SIZE);
        assert!(s.draft.cursor.is_some());
        assert!(Vault::load(f).unwrap().page(1).items.is_empty());
        // Escape returns the cursor into the page and closes
        let a = s.key("key.keyboard.escape", 0);
        assert_eq!(a, ScreenAction::Back);
        let saved = Vault::load(f).unwrap();
        assert_eq!(saved.page(1).items[0].stack.count, 7);
    }

    #[test]
    fn revision_guard_refuses_stale_edits() {
        let f = files();
        let mut a = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        let mut b = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        // b commits first (bumps revision)
        b.draft.items[0] = Some(stack("minecraft:dirt", 1));
        b.edit(|_| Ok(())).unwrap();
        // a's edit is refused and a reloads
        a.draft.items[1] = Some(stack("minecraft:stone", 1));
        let err = a.edit(|d| d.click(1, false)).unwrap_err();
        assert_eq!(err, "Storage changed; try again");
        assert_eq!(a.vault.page(1).items[0].stack.id, "minecraft:dirt");
    }

    #[test]
    fn search_dims_non_matching_slots() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 1));
        s.draft.items[1] = Some(stack("minecraft:dirt", 1));
        s.search_focus = true;
        for c in "sto".chars() {
            s.ch(c);
        }
        let dim = s.dimmed();
        assert!(!dim[0]);
        assert!(dim[1]);
        // clicking a dimmed slot is a no-op
        let panel = VaultScreen::panel(SIZE);
        let o = VaultScreen::local_origin(panel);
        s.click([o[0] + CELL + 5.0, o[1] + 5.0], SIZE);
        assert!(s.draft.items[1].is_some());
        assert!(s.draft.cursor.is_none());
    }

    #[test]
    fn failed_load_refuses_edits() {
        let f = files();
        f.put(crate::storage::VAULT_FILE, b"not a vault".to_vec());
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        assert!(!s.load_ok);
        assert!(s.edit(|d| d.click(0, false)).is_err());
        // original corrupt bytes preserved
        assert_eq!(f.get(crate::storage::VAULT_FILE).unwrap(), b"not a vault".to_vec());
    }

    #[test]
    fn draw_smoke_and_clip_balance() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 12));
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [400.0, 300.0], 0);
        assert!(!d.fills.is_empty());
        assert!(d.texts.iter().any(|(t, _, _)| t == "Vault grid"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "12"));
        assert_eq!(d.clip_depth, 0);
    }
}
