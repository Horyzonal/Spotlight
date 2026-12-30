//! Vault grid screen — ports ui/VaultGridScreen.kt + ui/VaultInteraction.kt.
//! 54 local slots + player-inventory COPY sources, detached cursor transactions,
//! fuzzy search over the current page. The real inventory is never touched:
//! copies come from the coordinator's world snapshot, obtains are server-
//! authoritative `/give` strings (ScreenAction::Send).
//!
//! Page, cursor and provenance commit together, even on pickup. Archive
//! selections are disposable copies and never replace a saved cursor.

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

/// Split only at the outer level of the SDK's canonical item compound.
/// Nested component values (including quoted commas) stay byte-for-byte intact.
fn fields(raw: &str) -> Option<Vec<(&str, &str)>> {
    let body = raw.strip_prefix('{')?.strip_suffix('}')?;
    let mut result = Vec::new();
    if body.trim().is_empty() { return Some(result); }
    let mut nesting = Vec::new();
    let (mut quote, mut escaped) = (None, false);
    let (mut start, mut colon) = (0, None);
    for (i, c) in body.char_indices().chain(std::iter::once((body.len(), ','))) {
        if let Some(q) = quote {
            if escaped { escaped = false; }
            else if c == '\\' { escaped = true; }
            else if c == q { quote = None; }
            continue;
        }
        match c {
            '\'' | '"' => quote = Some(c),
            '{' | '[' if nesting.len() >= 512 => return None,
            '{' => nesting.push('}'),
            '[' => nesting.push(']'),
            '}' | ']' => if nesting.pop() != Some(c) { return None; },
            ':' if nesting.is_empty() && colon.is_none() => colon = Some(i),
            ',' if nesting.is_empty() => {
                let split = colon.take()?;
                let key = unquote(body[start..split].trim());
                let value = body[split + 1..i].trim();
                if key.is_empty() || value.is_empty() { return None; }
                result.push((key, value));
                start = i + 1;
            }
            _ => {}
        }
    }
    (start > body.len()).then_some(result)
}

fn unquote(s: &str) -> &str {
    for q in ['"', '\''] {
        if let Some(value) = s.strip_prefix(q).and_then(|s| s.strip_suffix(q)) { return value; }
    }
    s
}

fn valid_id(id: &str) -> bool {
    let (ns, path) = id.split_once(':').unwrap_or(("minecraft", id));
    let allowed = |b: u8| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-".contains(&b);
    !ns.is_empty() && !path.is_empty() && id.len() <= 256 && ns.bytes().all(allowed)
        && path.bytes().all(|b| allowed(b) || b == b'/')
}

/// InventorySlot::Serialized is host codec output, not a user-supplied command.
pub(crate) fn inventory_stack(slot: &InventorySlot) -> Result<Option<StackRef>, String> {
    let snbt = match slot {
        InventorySlot::Empty => return Ok(None),
        InventorySlot::SerializationFailed => return Err("Inventory stack serialization failed".into()),
        InventorySlot::Serialized(s) => s,
    };
    let fail = || "Inventory stack cannot be copied losslessly".to_string();
    let (mut id, mut count, mut components) = (None, None, None);
    for (key, value) in fields(snbt.trim()).ok_or_else(fail)? {
        match key {
            "id" if id.is_none() => id = Some(unquote(value)),
            "count" if count.is_none() => count = Some(value.parse::<i32>().map_err(|_| fail())?),
            "components" if components.is_none() => {
                if value.len() > 65535 || value.chars().any(char::is_control) { return Err(fail()); }
                let patch = fields(value).ok_or_else(fail)?;
                components = Some(if patch.is_empty() { "" } else { value });
            }
            _ => return Err(fail()),
        }
    }
    let id = id.ok_or_else(fail)?;
    let count = count.unwrap_or(1);
    if !valid_id(id) || matches!(id, "air" | "minecraft:air") || !(1..=99).contains(&count) { return Err(fail()); }
    let stack = StackRef { id: id.into(), count, components: components.unwrap_or_default().into() };
    Ok(Some(stack))
}

pub(crate) fn inventory_cell(slots: &Option<Vec<InventorySlot>>, cell: usize) -> Result<Option<StackRef>, String> {
    let slots = slots.as_ref().filter(|s| s.len() == 36)
        .ok_or_else(|| "Cannot copy inventory: slot positions and item components are unavailable".to_string())?;
    if cell >= 36 { return Err("Invalid inventory slot".into()); }
    let slot = if cell < 27 { cell + 9 } else { cell - 27 };
    inventory_stack(slots.get(slot).ok_or_else(|| "Invalid inventory slot".to_string())?)
}

pub(crate) fn inventory_items(slots: &Option<Vec<InventorySlot>>) -> Vec<Option<StackRef>> {
    (0..36).map(|i| inventory_cell(slots, i).ok().flatten()).collect()
}

/// Replace with effective limits when supplied by the coordinator.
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

fn stack_limit(s: &StackRef) -> i32 {
    if s.components.starts_with('{') && let Some(patch) = fields(&s.components) {
        for (key, value) in patch {
            if matches!(key, "minecraft:max_stack_size" | "max_stack_size") {
                return value.parse().ok().filter(|n| (1..=99).contains(n)).unwrap_or(0);
            }
        }
    }
    max_stack(&s.id)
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
    if !valid_id(&id) || id == "minecraft:air" {
        return Err(format!("Invalid item id: {}", s.id));
    }
    if s.count < 1 || s.count > stack_limit(s) {
        return Err("Invalid stack count".into());
    }
    if s.components.chars().any(char::is_control) || s.components.encode_utf16().count() > 65536 {
        return Err("Invalid components".into());
    }
    Ok(if s.components.is_empty() {
        format!("/give @s {id} {}", s.count)
    } else if s.components.starts_with('{') {
        let patch = fields(&s.components).ok_or("Invalid component patch")?;
        let mut args = Vec::new();
        for (key, value) in patch {
            if let Some(removed) = key.strip_prefix('!') {
                if !valid_id(removed) || value != "{}" { return Err("Invalid component removal".into()); }
                args.push(key.to_string());
            } else if valid_id(key) {
                args.push(format!("{key}={value}"));
            } else { return Err("Invalid component ID".into()); }
        }
        format!("/give @s {id}[{}] {}", args.join(","), s.count)
    } else {
        // Legacy vaults and the banner editor store item-argument text.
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

    pub(super) fn load(vault: &Vault, page: u32) -> Self {
        let mut draft = Self::from_items(&vault.page(page).items);
        draft.cursor = vault.cursor.clone();
        draft.source = vault.cursor_source.filter(|&(p, _)| p == page).map(|(_, s)| s as usize);
        draft
    }

    pub(super) fn transact(&mut self, files: &dyn ConfigFiles, vault: &mut Vault, page: u32,
                          edit: impl FnOnce(&mut Draft) -> Result<(), String>) -> Result<(), String> {
        let mut next = self.clone();
        edit(&mut next)?;
        if next.cursor.is_none() { next.source = None; }
        let current = Vault::load(files).map_err(|e| e.to_string())?;
        if current.pages_revision != vault.pages_revision || current.pages != vault.pages
            || current.cursor != vault.cursor || current.cursor_source != vault.cursor_source {
            // A cursor picked up on another page must not be returned here.
            if current.cursor_source.is_some_and(|(p, _)| p != page) {
                return Err("Cursor moved to another page; reopen vault".into());
            }
            *vault = current;
            *self = Self::load(vault, page);
            return Err("Storage changed; try again".into());
        }
        // Background archive capture and kit saves do not invalidate a page.
        *vault = current;
        vault.mutate(files, |v| {
            let items = next.to_slotted();
            if !items.is_empty() || v.pages.iter().any(|p| p.number == page) {
                page_mut(v, page).items = items;
            }
            v.cursor = next.cursor.clone();
            v.cursor_source = next.source.map(|slot| (page, slot as u8));
            Ok(())
        }).map_err(|e| e.to_string())?;
        *self = next;
        Ok(())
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
        if raw.count < 1 || raw.count > stack_limit(raw) {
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
        for stack in target.iter().chain(&self.cursor) {
            if !(1..=stack_limit(stack)).contains(&stack.count) {
                return Err("Invalid stack count; original preserved".into());
            }
        }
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
            let put = (if right { 1 } else { n }).min(stack_limit(&held) - old);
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
        let limit = stack_limit(&held);
        if !(1..=limit).contains(&n) { return; }
        let mut targets: Vec<usize> = Vec::new();
        for &s in slots {
            if s >= PAGE_SLOTS || targets.contains(&s) {
                continue;
            }
            match &self.items[s] {
                None => targets.push(s),
                Some(t) if same_stack(&held, t) && t.count < limit => targets.push(s),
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
            let put = each.min(remaining).min(limit - old);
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

pub(super) fn page_mut(vault: &mut Vault, number: u32) -> &mut VaultPage {
    if let Some(i) = vault.pages.iter().position(|p| p.number == number) {
        return &mut vault.pages[i];
    }
    vault.pages.push(VaultPage { number, name: format!("Page {number}"), items: Vec::new() });
    vault.pages.last_mut().unwrap()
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
            let short: String = s.id.rsplit(':').next().unwrap_or_default().chars().take(2).collect();
            d.text(&short, [r[0] + 3.0, r[1] + 1.0], MUTED, false);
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

const BUTTONS: [&str; 5] = ["Prev", "Next", "Give cursor", "Back", "Chest"];
const ARCHIVE_BUTTONS: [&str; 6] = ["Prev", "Next", "Give", "Back", "Chest", "Copy page"];

// Unavailable/stale menus contribute nothing, never synthetic empty slots.
fn read_archive_menu<T>(
    indices: impl IntoIterator<Item = usize>,
    slot: impl Fn(usize) -> Option<Option<T>>,
    carried: impl FnOnce() -> Option<Option<T>>,
    serialize: impl Fn(&T) -> Option<String>,
    valid: impl FnOnce() -> bool,
) -> Option<Vec<InventorySlot>> {
    let encode = |item: Option<T>| match item {
        None => InventorySlot::Empty,
        Some(item) => serialize(&item).map_or(InventorySlot::SerializationFailed, InventorySlot::Serialized),
    };
    let mut slots = Vec::new();
    for index in indices { slots.push(encode(slot(index)?)); }
    slots.push(encode(carried()?));
    valid().then_some(slots)
}

pub(crate) fn archive_menu(host: &dyn mod_api::ClientHost) -> Option<Vec<InventorySlot>> {
    let player = host.local_player()?;
    let menu = player.container_menu(host)?;
    let before = menu.state_id(host)?;
    let screen_menu = host.screen_menu();
    if screen_menu.is_some_and(|shown| shown != menu) { return None; }
    let mut indices = Vec::new();
    if screen_menu == Some(menu) {
        let count = menu.slot_count(host)?;
        if count > 4096 { return None; }
        let kinds = menu.slot_kinds(host);
        if kinds.as_ref().is_some_and(|k| k.len() != count) { return None; }
        for index in 0..count {
            if matches!(menu.slot_backing(host, index), Some(mod_api::MenuSlotBacking::Player(_)))
                || kinds.as_ref().is_some_and(|k| matches!(k[index], mod_api::MenuSlotKind::Player(_))) { continue; }
            indices.push(index);
        }
    }
    read_archive_menu(indices, |index| menu.slot(host, index), || menu.carried(host),
        |stack| host.item_to_snbt(stack), || {
            menu.state_id(host) == Some(before) && player.container_menu(host) == Some(menu)
                && host.local_player() == Some(player) && host.screen_menu() == screen_menu
        })
}

/// Compare snapshots before touching disk; failures pause until explicit resume.
#[derive(Default)]
pub struct ArchiveCapture {
    previous: Vec<InventorySlot>,
    stopped: bool,
}

impl ArchiveCapture {
    pub fn resume(&mut self) { *self = Self::default(); }

    pub fn observe(&mut self, files: &dyn ConfigFiles, slots: &Option<Vec<InventorySlot>>) -> Result<bool, String> {
        self.observe_menu(files, slots, &[])
    }

    pub(crate) fn observe_menu(&mut self, files: &dyn ConfigFiles, slots: &Option<Vec<InventorySlot>>, menu: &[InventorySlot]) -> Result<bool, String> {
        let Some(main) = slots else { self.previous.clear(); return Ok(false) };
        if self.stopped { return Ok(false); }
        if main.len() != 36 { self.stopped = true; return Err("Incomplete inventory; archive paused".into()); }
        let slots = [main.as_slice(), menu].concat();
        if self.previous == slots { return Ok(false); }
        let result = self.capture(files, &slots);
        match result {
            Ok(_) => self.previous = slots,
            Err(_) => self.stopped = true,
        }
        result
    }

    fn capture(&self, files: &dyn ConfigFiles, slots: &[InventorySlot]) -> Result<bool, String> {
        let mut additions = Vec::new();
        for (i, slot) in slots.iter().enumerate() {
            if self.previous.get(i) == Some(slot) { continue; }
            if let Some(stack) = inventory_stack(slot)? && !stack.components.is_empty() && !additions.contains(&stack) {
                additions.push(stack);
            }
        }
        if additions.is_empty() { return Ok(false); }
        let mut vault = Vault::load(files).map_err(|e| e.to_string())?;
        additions.retain(|s| !vault.archive.contains(s));
        if additions.is_empty() { return Ok(false); }
        vault.mutate(files, |v| { v.archive.extend(additions); Ok(()) }).map_err(|e| e.to_string())?;
        Ok(true)
    }
}

pub(super) fn search_score(query: &str, stack: &StackRef, name: &str) -> Option<i32> {
    crate::fuzzy::score_fields(query, &[&stack.id, &stack.components, name, &stack.count.to_string()], || false).ok().flatten()
}

#[derive(Default)]
struct Archive {
    matches: Vec<usize>,
    destination: Option<String>,
    capture: ArchiveCapture,
    menu: Vec<InventorySlot>,
}

pub struct VaultScreen {
    files: &'static dyn ConfigFiles,
    vault: Vault,
    load_ok: bool,
    archive: Option<Archive>,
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
        let page = vault.cursor_source.map_or(1, |s| s.0);
        let draft = Draft::load(&vault, page);
        VaultScreen {
            files,
            vault,
            load_ok,
            page,
            archive: None,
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

    pub fn is_archive(&self) -> bool { self.archive.is_some() }

    pub fn archive(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let mut screen = Self::new(files, snap);
        screen.archive = Some(Archive::default());
        screen.draft.cursor = None;
        screen.draft.source = None;
        screen.notice = "Read-only · Shift gives a copy · Esc cancels selection".into();
        screen.filter_archive();
        screen.observe();
        screen
    }

    fn observe(&mut self) {
        let Some(archive) = &mut self.archive else { return };
        if !self.load_ok || archive.destination.is_some() || self.drag.is_some() { return; }
        match archive.capture.observe_menu(self.files, &self.inventory, &archive.menu) {
            Ok(true) => match Vault::load(self.files) {
                Ok(v) => { self.vault = v; self.filter_archive(); }
                Err(e) => { self.load_ok = false; self.error = Some(e.to_string()); }
            },
            Ok(false) => (),
            Err(e) => self.error = Some(format!("Capture stopped: {e} · Resume to retry")),
        }
    }

    fn filter_archive(&mut self) {
        let Some(archive) = &mut self.archive else { return };
        let mut hits = Vec::new();
        let mut seen = std::collections::HashSet::new();
        let blank = self.query.trim().is_empty();
        for (i, stack) in self.vault.archive.iter().enumerate().rev() {
            if !seen.insert((&stack.id, stack.count, &stack.components)) { continue; }
            if blank { hits.push((0, i)); }
            else if let Some(score) = search_score(&self.query, stack, "") { hits.push((score, i)); }
        }
        hits.sort_by_key(|&(score, _)| score);
        archive.matches = hits.into_iter().map(|(_, i)| i).collect();
        self.goto_page(1);
    }

    fn copy_archive(&mut self, value: &str) -> Result<(), String> {
        if !self.load_ok || self.archive.is_none() { return Err("Archive unavailable".into()); }
        let number = value.trim().parse::<u32>().ok().filter(|n| (1..=i32::MAX as u32).contains(n))
            .ok_or("Page must be 1..2147483647")?;
        let items = self.draft.to_slotted();
        if items.is_empty() { return Err("No visible entries".into()); }
        if !self.vault.page(number).items.is_empty() { return Err("Destination page must be empty".into()); }
        self.vault.mutate(self.files, |v| { page_mut(v, number).items = items; Ok(()) }).map_err(|e| e.to_string())?;
        self.notice = format!("Copied visible entries to chest page {number}");
        Ok(())
    }

    /// Coordinator may refresh copy sources each tick (Kotlin inventorySnapshot).
    pub fn update_inventory(&mut self, _inv: &[(String, u32)]) {
        self.inventory = None;
    }

    pub fn refresh_world(&mut self, host: &dyn mod_api::ClientHost, snap: &Snapshot) {
        if let Some(archive) = &mut self.archive {
            archive.menu = if snap.in_world { archive_menu(host).unwrap_or_default() } else { Vec::new() };
        }
        self.in_world = snap.in_world;
        self.gamemode = snap.gamemode;
        self.update_inventory_slots(&snap.inventory_slots);
    }

    /// Coordinator must refresh this from the same current Snapshot every tick.
    pub fn update_inventory_slots(&mut self, slots: &Option<Vec<InventorySlot>>) {
        self.inventory.clone_from(slots);
        self.observe();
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

    /// Archive entries have already been ranked and paged.
    fn dimmed(&self) -> Vec<bool> {
        self.draft
            .items
            .iter()
            .map(|it| {
                if self.archive.is_some() || self.query.trim().is_empty() {
                    false
                } else {
                    match it {
                        Some(s) => search_score(&self.query, s, "").is_none(),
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
        if self.archive.is_some() { return Err("Archive originals are read-only".into()); }
        self.draft.transact(self.files, &mut self.vault, self.page, f)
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
        if self.archive.is_some() {
            if idx >= PAGE_SLOTS {
                self.error = Some("Cannot target an inventory slot with /give".into());
            } else if let Some(raw) = self.draft.items[idx].clone() {
                if shift { return self.give_stack(&raw, "Creative copy requested; archive unchanged"); }
                let mut copy = Draft::default();
                match copy.copy(&raw, right) {
                    Ok(()) => self.draft.cursor = copy.cursor,
                    Err(e) => self.error = Some(e),
                }
            } else { self.draft.cursor = None; }
            return ScreenAction::None;
        }
        if idx < PAGE_SLOTS {
            if self.dimmed()[idx] && (self.draft.items[idx].is_some() || self.draft.cursor.is_none()) {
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
            let result = self.edit(|d| if shift { d.insert_copy(&raw) } else { d.copy(&raw, right) });
            if let Err(e) = result { self.error = Some(e); }
            ScreenAction::None
        }
    }

    fn goto_page(&mut self, n: u32) {
        self.cancel_drag();
        if let Some(archive) = &self.archive {
            let last = archive.matches.len().div_ceil(PAGE_SLOTS).max(1) as u32;
            self.page = n.clamp(1, last);
            self.sel = 0;
            self.draft.items.fill(None);
            let start = (self.page as usize - 1) * PAGE_SLOTS;
            for (slot, &i) in self.draft.items.iter_mut().zip(archive.matches.iter().skip(start)) {
                *slot = Some(self.vault.archive[i].clone());
            }
            return;
        }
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
        self.draft = Draft::load(&self.vault, n);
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
            4 => ScreenAction::Open("chest"),
            5 => {
                if let Some(archive) = &mut self.archive { archive.destination = Some(String::new()); }
                ScreenAction::None
            }
            _ => self.close(),
        }
    }

    /// Back/Close: return the cursor into the page first (never discard). A
    /// failed commit keeps the screen open so the cursor is not lost.
    fn close(&mut self) -> ScreenAction {
        self.cancel_drag();
        if self.archive.is_some() { return ScreenAction::Back; }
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
        if self.drag.take().is_some() && key == "key.keyboard.escape" { return ScreenAction::None; }
        if let Some(value) = self.archive.as_mut().and_then(|a| a.destination.as_mut()) {
            match key {
                "key.keyboard.escape" => { self.archive.as_mut().unwrap().destination = None; self.error = None; }
                "key.keyboard.backspace" => { value.pop(); }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                    let number = value.clone();
                    self.error = self.copy_archive(&number).err();
                    if self.error.is_none() { self.archive.as_mut().unwrap().destination = None; }
                }
                _ => ()
            }
            return ScreenAction::None;
        }
        let ctrl = modifiers & 2 != 0;
        let shift = modifiers & 1 != 0;
        if key == "key.keyboard.escape" {
            if self.archive.is_some() && self.draft.cursor.take().is_some() { return ScreenAction::None; }
            if self.search_focus {
                self.search_focus = false;
                return ScreenAction::None;
            }
            if !self.query.is_empty() {
                self.query.clear();
                self.filter_archive();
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
                    self.filter_archive();
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.search_focus = false,
                _ => {}
            }
            return ScreenAction::None;
        }
        match key {
            "key.keyboard.page.up" => self.activate_button(0),
            "key.keyboard.page.down" => self.activate_button(1),
            "key.keyboard.c" if self.archive.is_some() => self.activate_button(5),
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
        if let Some(value) = self.archive.as_mut().and_then(|a| a.destination.as_mut()) {
            if c.is_ascii_digit() && value.len() < 10 { value.push(c); }
        } else if self.search_focus && !c.is_control() && self.query.encode_utf16().count() + c.len_utf16() <= 200 {
            self.query.push(c);
            self.filter_archive();
        }
    }

    /// A pickup is itself a durable transaction. Only its optional transfer
    /// waits for release, so cancelling a drag cannot strand an unsaved item.
    pub fn begin_drag(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool, shift: bool) -> bool {
        self.cancel_drag();
        if shift || self.archive.is_some() { return false; }
        let panel = Self::panel(size);
        let hit = grid_hit(mouse, Self::local_origin(panel), PAGE_SLOTS);
        if self.draft.cursor.is_none() {
            let Some(start) = hit.or_else(|| grid_hit(mouse, Self::inv_origin(panel), 36).map(|i| PAGE_SLOTS + i)) else { return false };
            self.search_focus = false;
            self.sel = start;
            self.activate_cell(start, right, false);
            if self.error.is_none() && self.draft.cursor.is_some() { self.drag = Some((right, Vec::new())); }
            return true;
        }
        let Some(slot) = hit else { return false };
        if self.draft.items[slot].is_some() && self.dimmed()[slot] { return false; }
        self.search_focus = false;
        self.sel = slot;
        self.drag = Some((right, vec![slot]));
        true
    }

    /// Record local slots crossed while the captured button remains down.
    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        if let Some(slot) = grid_hit(mouse, Self::local_origin(Self::panel(size)), PAGE_SLOTS) {
            if self.draft.items[slot].is_some() && self.dimmed()[slot] { return; }
            if let Some((_, slots)) = &mut self.drag {
                if !slots.is_empty() && !slots.contains(&slot) { slots.push(slot); }
            }
        }
    }

    /// Release the captured button; returns false for an unrelated release.
    pub fn end_drag(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool) -> bool {
        if self.drag.as_ref().map(|d| d.0) != Some(right) { return false; }
        let (_, slots) = self.drag.take().unwrap();
        let Some(slot) = grid_hit(mouse, Self::local_origin(Self::panel(size)), PAGE_SLOTS) else { return true };
        self.error = None;
        if slots.len() > 1 {
            if let Err(e) = self.edit(|d| { d.spread(&slots, right); Ok(()) }) { self.error = Some(e); }
        } else if !slots.is_empty() || slot != self.sel {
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
        if self.archive.as_ref().is_some_and(|a| a.destination.is_some()) {
            let row = Self::buttons_rect(panel);
            for (i, key) in ["key.keyboard.enter", "key.keyboard.escape"].iter().enumerate() {
                if !right && in_rect(mouse, button_row(row, 2, i)) { return self.key(key, 0); }
            }
            return ScreenAction::None;
        }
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
        if let Some(archive) = &mut self.archive && in_rect(mouse, Self::resume_rect(panel)) {
            archive.capture.resume();
            self.error = None;
            self.notice = "Capture resumed".into();
            self.observe();
            return ScreenAction::None;
        }
        let buttons = self.buttons();
        for i in 0..buttons.len() {
            if in_rect(mouse, button_row(row, buttons.len(), i)) {
                return self.activate_button(i);
            }
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        self.cancel_drag();
        if let Some(a) = &self.archive {
            if a.destination.is_none() && delta != 0.0 { self.activate_button(usize::from(delta < 0.0)); }
            return;
        }
        if delta > 0.0 {
            self.sel = self.sel.saturating_sub(COLS);
        } else if delta < 0.0 {
            self.sel = (self.sel + COLS).min(89);
        }
    }

    fn buttons(&self) -> &'static [&'static str] {
        match &self.archive {
            Some(a) if a.destination.is_some() => &["Copy to empty page", "Cancel"],
            Some(_) => &ARCHIVE_BUTTONS,
            None => &BUTTONS,
        }
    }

    fn resume_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + panel[2] - 86.0, panel[1] + 46.0, 78.0, 15.0]
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = Self::panel(size);
        draw_panel(d, panel);
        title(d, panel, if self.archive.is_some() { "Item archive · newest unique first" } else { "Vault grid" });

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

        let label = if let Some(a) = &self.archive {
            button(d, Self::resume_rect(panel), "Resume", mouse, false, a.destination.is_none());
            format!("{} variants · page {} · read only", a.matches.len(), self.page)
        } else { format!("Page {} · {}", self.page, self.vault.page(self.page).name) };
        let label = fit(d, &label, panel[2] - if self.archive.is_some() { 96.0 } else { 16.0 });
        d.text(&label, [panel[0] + 8.0, panel[1] + 48.0], MUTED, false);

        let dim = self.dimmed();
        draw_grid(d, Self::local_origin(panel), &self.draft.items, Some(self.sel), mouse, &dim);
        let inventory_label = if self.is_archive() { "Inventory · view only" } else { "Inventory copies · unsupported stacks hidden" };
        d.text(inventory_label, [panel[0] + 8.0, panel[1] + 186.0], MUTED, false);
        let inv = self.player_items();
        let inv_sel = if self.sel >= PAGE_SLOTS { Some(self.sel - PAGE_SLOTS) } else { None };
        draw_grid(d, Self::inv_origin(panel), &inv, inv_sel, mouse, &[]);

        let row = Self::buttons_rect(panel);
        let buttons = self.buttons();
        for (i, label) in buttons.iter().enumerate() {
            button(d, button_row(row, buttons.len(), i), label, mouse, false, true);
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
        let status = match self.archive.as_ref().and_then(|a| a.destination.as_ref()) {
            Some(value) => format!("Destination chest page (empty only): {value}_"),
            None => status,
        };
        let status = fit(d, &status, panel[2] - 16.0);
        d.text(&status, [panel[0] + 8.0, panel[1] + 312.0], TEXT, false);
        let hint = match &self.draft.cursor {
            Some(stack) => format!("Cursor: {} ×{}", stack.id, stack.count),
            None if self.archive.is_some() => "C: copy page · Shift: give · PgUp/PgDn".into(),
            None => "Enter act · Ctrl+Enter right · Shift+Enter copy".into(),
        };
        let hint = fit(d, &hint, panel[2] - 16.0);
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
    fn forced_close_cancel_and_failed_write_keep_one_cursor() {
        use mod_api::{ConfigEntry, ConfigFileError, ConfigPath, ConfigStat};
        use crate::storage::VAULT_FILE;
        struct FailCurrent(MockFiles, std::cell::Cell<bool>);
        impl ConfigFiles for FailCurrent {
            fn read(&self, path: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> { self.0.read(path) }
            fn stat(&self, path: &ConfigPath) -> Result<Option<ConfigStat>, ConfigFileError> { self.0.stat(path) }
            fn list(&self, path: &ConfigPath, after: Option<&str>, limit: u32) -> Result<Vec<ConfigEntry>, ConfigFileError> {
                self.0.list(path, after, limit)
            }
            fn delete(&self, path: &ConfigPath) -> Result<(), ConfigFileError> { self.0.delete(path) }
            fn write(&self, path: &ConfigPath, data: &[u8]) -> Result<(), ConfigFileError> {
                if self.1.get() && path.as_str() == VAULT_FILE { return Err(ConfigFileError::Io("disk full".into())); }
                self.0.write(path, data)
            }
        }
        let f = Box::leak(Box::new(FailCurrent(MockFiles::new(), false.into())));
        let mut v = Vault::default();
        page_mut(&mut v, 7).items.push(slotted(8, "stone", 7));
        v.save(f).unwrap();
        let mut s = VaultScreen::new(f, &snap(None));
        s.goto_page(7);
        f.1.set(true);
        s.activate_cell(8, true, false);
        assert!(s.error.is_some());
        assert_eq!(s.draft.items[8], Some(stack("stone", 7)));
        assert!(s.draft.cursor.is_none());
        f.1.set(false);
        s.activate_cell(8, true, false);
        drop(s);
        let mut s = VaultScreen::new(f, &snap(None));
        assert_eq!((s.page, s.draft.source), (7, Some(8)));
        let before = Vault::load(f).unwrap();
        assert_eq!(before.cursor, Some(stack("stone", 4)));
        assert_eq!(before.cursor_source, Some((7, 8)));
        let a = VaultScreen::local_origin(VaultScreen::panel(SIZE));
        let b = [a[0] + CELL, a[1]];
        for cancel in [true, false] {
            assert!(s.begin_drag(a, SIZE, false, false));
            s.drag(b, SIZE);
            if cancel {
                assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None);
                assert!(!s.end_drag(b, SIZE, false));
            } else {
                f.1.set(true);
                assert!(s.end_drag(b, SIZE, false));
                assert!(s.error.is_some());
                assert!(matches!(s.close(), ScreenAction::Toast(_)));
            }
            assert_eq!(s.draft.cursor, before.cursor);
            assert_eq!(s.draft.source, Some(8));
            assert_eq!(s.draft.to_slotted(), before.page(7).items);
            assert_eq!(Vault::load(f).unwrap(), before);
        }
        f.1.set(false);
        let mut other = crate::screens::chest::ChestScreen::new(f, &snap(None));
        assert_eq!(other.key("key.keyboard.escape", 0), ScreenAction::Back);
        assert_ne!(s.close(), ScreenAction::Back);
        assert!(s.draft.cursor.is_none());
        let after = Vault::load(f).unwrap();
        assert_eq!(after.page(7).items, v.page(7).items);
        assert_eq!((after.cursor, after.cursor_source), (None, None));
    }

    #[test]
    fn archive_menu_empty_unreadable_failed_and_stale() {
        let read = |slots: Vec<Option<Option<u8>>>, cursor, stable| {
            read_archive_menu(0..slots.len(), |i| slots[i], || cursor,
                |n| (*n != 9).then(|| format!("item{n}")), || stable)
        };
        assert_eq!(read(vec![Some(None)], Some(None), true), Some(vec![InventorySlot::Empty; 2]));
        assert_eq!(read(vec![None], Some(None), true), None);
        assert_eq!(read(vec![], None, true), None);
        assert_eq!(read(vec![], Some(Some(2)), true), Some(vec![InventorySlot::Serialized("item2".into())]));
        assert_eq!(read(vec![Some(Some(1))], Some(Some(2)), false), None);
        assert_eq!(read(vec![Some(Some(1))], Some(Some(9)), true),
            Some(vec![InventorySlot::Serialized("item1".into()), InventorySlot::SerializationFailed]));
    }

    #[test]
    fn archive_menu_capture_deduplicates_preserves_inventory_and_pauses_atomically() {
        let f = files();
        let mut vault = Vault { cursor: Some(stack("dirt", 2)), cursor_source: Some((4, 7)), ..Vault::default() };
        vault.save(f).unwrap();
        let initial = Vault::load(f).unwrap();
        let main = Some(vec![InventorySlot::Empty; 36]);
        let item = |id| InventorySlot::Serialized(format!(r#"{{id:"minecraft:{id}",components:{{"minecraft:custom_data":{{x:1}}}}}}"#));
        let mut capture = ArchiveCapture::default();
        assert!(!capture.observe_menu(f, &main, &[InventorySlot::Empty]).unwrap());
        let menu = vec![item("stone"), item("stone"), item("diamond")];
        assert!(capture.observe_menu(f, &main, &menu).unwrap());
        let saved = Vault::load(f).unwrap();
        assert_eq!(saved.archive.len(), 2);
        assert_eq!(saved.pages_revision, initial.pages_revision);
        assert_eq!((&saved.cursor, saved.cursor_source), (&initial.cursor, initial.cursor_source));
        assert!(!capture.observe_menu(f, &main, &menu).unwrap());
        assert!(!capture.observe_menu(f, &main, &[]).unwrap());
        assert!(!capture.observe_menu(f, &main, &menu).unwrap());
        assert_eq!(Vault::load(f).unwrap(), saved);
        assert_eq!(main.as_ref().unwrap(), &vec![InventorySlot::Empty; 36]);
        assert!(capture.observe_menu(f, &main, &[item("emerald"), InventorySlot::SerializationFailed]).is_err());
        assert_eq!(Vault::load(f).unwrap(), saved);
        assert!(!capture.observe_menu(f, &main, &[item("emerald")]).unwrap());
        capture.resume();
        assert!(capture.observe_menu(f, &main, &[item("emerald")]).unwrap());
        assert_eq!(Vault::load(f).unwrap().archive.len(), 3);
    }

    #[test]
    fn archive_captures_modified_variants_once_preserving_nested_data_and_cursor() {
        let f = files();
        let mut v = Vault { cursor: Some(stack("dirt", 2)), cursor_source: Some((4, 7)), ..Vault::default() };
        v.save(f).unwrap();
        let mut slots = vec![InventorySlot::Empty; 36];
        let patch = r#"{"minecraft:custom_data":{note:'a,b}c',list:[1,2]}}"#;
        let item = |n| InventorySlot::Serialized(format!(r#"{{components:{patch},count:{n},id:"minecraft:stone"}}"#));
        slots[0] = item(1);
        slots[1] = item(1);
        slots[2] = item(5);
        slots[3] = InventorySlot::Serialized("{id:dirt}".into());
        let mut snap = snap(Some(GameMode::Creative));
        snap.inventory_slots = Some(slots);
        let mut s = VaultScreen::archive(f, &snap);
        assert_eq!(s.vault.archive.len(), 2);
        assert_eq!(s.vault.archive[0].components, patch);
        assert_eq!(s.draft.items[0].as_ref().unwrap().count, 5);
        assert_eq!(s.vault.pages_revision, 0);
        let before = s.vault.clone();
        s.update_inventory_slots(&snap.inventory_slots);
        s.activate_cell(0, true, false);
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 3);
        assert!(!s.begin_drag(VaultScreen::local_origin(VaultScreen::panel(SIZE)), SIZE, false, false));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None);
        assert!(s.draft.cursor.is_none());
        assert_eq!(Vault::load(f).unwrap(), before);
        s.key("key.keyboard.c", 0);
        s.ch('4');
        s.key("key.keyboard.enter", 0);
        let saved = Vault::load(f).unwrap();
        assert_eq!(saved.page(4).items[0].stack, before.archive[1]);
        assert_eq!(saved.cursor, before.cursor);
        assert_eq!(saved.cursor_source, before.cursor_source);
        assert!(s.copy_archive("4").is_err());
        assert_eq!(Vault::load(f).unwrap(), saved);
        assert_eq!(stack_give_command(&before.archive[1]).unwrap(),
            "/give @s minecraft:stone[minecraft:custom_data={note:'a,b}c',list:[1,2]}] 5");
    }

    #[test]
    fn archive_scroll_filter_pause_and_resume() {
        let f = files();
        let mut v = Vault::default();
        for i in 0..55 { v.archive.push(StackRef { components: format!("{{tag:{i}}}"), ..stack("stone", 1) }); }
        v.archive[0].components = "{label:precious}".into();
        v.save(f).unwrap();
        let mut s = VaultScreen::archive(f, &snap(None));
        s.scroll(-1.0);
        assert_eq!(s.draft.items[0].as_ref(), Some(&v.archive[0]));
        s.key("key.keyboard.tab", 0);
        for c in "precious".chars() { s.ch(c); }
        assert_eq!(s.page, 1);
        assert_eq!(s.draft.to_slotted().len(), 1);
        let mut slots = vec![InventorySlot::Empty; 36];
        slots[0] = InventorySlot::Serialized("{id:stone,components:{x:[1}}".into());
        s.update_inventory_slots(&Some(slots.clone()));
        assert!(s.error.is_some());
        slots[0] = InventorySlot::Serialized("{id:stone,components:{x:1}}".into());
        s.update_inventory_slots(&Some(slots));
        assert_eq!(Vault::load(f).unwrap(), v);
        let r = VaultScreen::resume_rect(VaultScreen::panel(SIZE));
        s.click([r[0], r[1]], SIZE);
        assert_eq!(Vault::load(f).unwrap().archive.len(), 56);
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
    fn inventory_copy_uses_slots_and_preserves_components() {
        let f = files();
        let mut s = VaultScreen::new(f, &snap(Some(GameMode::Creative)));
        let mut slots = vec![InventorySlot::Empty; 36];
        slots[9] = InventorySlot::Serialized(r#"{id:"minecraft:stone",count:5}"#.into());
        slots[0] = InventorySlot::Serialized(r#"{id:"minecraft:diamond",count:2,components:{"minecraft:custom_name":"x"}}"#.into());
        s.update_inventory_slots(&Some(slots));
        assert_eq!(s.activate_cell(PAGE_SLOTS, true, false), ScreenAction::None);
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 3);
        assert_eq!(Vault::load(f).unwrap().cursor, s.draft.cursor);
        s.activate_cell(0, false, false);
        assert_eq!(s.activate_cell(PAGE_SLOTS + 27, false, false), ScreenAction::None);
        let saved = Vault::load(f).unwrap();
        assert_eq!(saved.cursor, s.draft.cursor);
        assert_eq!(saved.cursor.unwrap().components, r#"{"minecraft:custom_name":"x"}"#);
        assert_eq!(saved.cursor_source, None);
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
