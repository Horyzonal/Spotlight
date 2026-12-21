//! Kits screen — ports ui/KitScreen.kt + KitInventoryWidget.kt over the Rust
//! storage::Vault kits section (save/replace/delete + read-only preview).
//! Restore is server-authoritative: every kit item becomes a validated `/give`
//! string. ScreenAction carries one Send, so multi-item restores queue the
//! commands in `pub pending_sends` — coordinator drains them via send_chat in
//! the input hook / client_tick_post (same pattern as look.rs pending_look).
//!
//! The SDK exposes main inventory slots and an ItemStack SNBT codec, but this
//! screen receives only a lossy snapshot. Full kit capture needs equipment reads
//! and coordinator integration. Restore cannot clear or target slots; the server
//! places items and may reject stacks.

use mod_api::{ConfigFiles, DrawContext, GameMode};

use crate::storage::{Kit, StackRef, Vault};
use crate::world::Snapshot;

use super::vault::{creative_gate, draw_grid, grid_hit, stack_give_command, vault_guard, CELL};
use super::{
    button, button_row, draw_panel, error_line, fit, in_rect, list_panel, panel_rect, screen_bg,
    title, List, Row, ScreenAction, ACCENT, BTN, MUTED, TEXT,
};

const KIT_SLOTS: usize = 41;
const PAGE: usize = 4; // Kotlin kits.drop(offset).take(4)
const DETAIL_BUTTONS: [&str; 4] = ["Replace", "Restore", "Delete", "Back"];

#[derive(Clone, PartialEq)]
enum Mode {
    List,
    Input { search: bool, value: String },
    Detail { id: String, sel: usize },
    Confirm { id: String, delete: bool, sel: usize },
}

pub struct KitsScreen {
    files: &'static dyn ConfigFiles,
    vault: Vault,
    load_ok: bool,
    inventory: Vec<(String, u32)>,
    in_world: bool,
    gamemode: Option<GameMode>,
    query: String,
    offset: usize,
    mode: Mode,
    list: List,
    error: Option<String>,
    notice: String,
    /// Multi-item restore commands; coordinator sends each via send_chat.
    pub pending_sends: Vec<String>,
}

impl KitsScreen {
    pub fn new(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let (vault, load_ok, error) = match Vault::load(files) {
            Ok(v) => (v, true, None),
            Err(e) => (Vault::default(), false, Some(format!("Cannot load vault: {e}. Original preserved."))),
        };
        let mut s = KitsScreen {
            files,
            vault,
            load_ok,
            inventory: snap.inventory.clone(),
            in_world: snap.in_world,
            gamemode: snap.gamemode,
            query: String::new(),
            offset: 0,
            mode: Mode::List,
            list: List::new(Vec::new()),
            error,
            notice: "Saved kits · inventory capture unavailable".into(),
            pending_sends: Vec::new(),
        };
        s.rebuild();
        s
    }

    pub fn update_inventory(&mut self, inv: &[(String, u32)]) {
        self.inventory = inv.to_vec();
    }


    fn filtered(&self) -> Vec<Kit> {
        let mut kits: Vec<Kit> = self
            .vault
            .kits
            .iter()
            .filter(|k| self.query.is_empty() || k.name.to_lowercase().contains(&self.query.to_lowercase()))
            .cloned()
            .collect();
        kits.sort_by(|a, b| a.name.cmp(&b.name));
        kits
    }

    fn rebuild(&mut self) {
        let kits = self.filtered();
        self.offset = self.offset.min(kits.len().saturating_sub(1) / PAGE * PAGE);
        let mut rows = vec![
            Row::Buttons(vec!["Save inventory as kit".into(), "Back".into()]),
            Row::Buttons(vec!["Search kits".into(), "Reload".into()]),
        ];
        for k in kits.iter().skip(self.offset).take(PAGE) {
            rows.push(Row::Buttons(vec![k.name.clone()]));
        }
        rows.push(Row::Buttons(vec!["Previous".into(), "Next".into()]));
        rows.push(Row::Label("Each kit exposes kit:<SHA-256> command for hotkeys.".into()));
        self.list.set_rows(rows);
    }

    fn kit(&self, id: &str) -> Option<&Kit> {
        self.vault.kits.iter().find(|k| k.id == id)
    }

    /// Guard + mutate + save with rollback (vault.rs edit{} semantics).
    fn edit_kits(&mut self, f: impl FnOnce(&mut Vault) -> Result<(), String>) -> Result<(), String> {
        if !self.load_ok {
            return Err("Vault failed to load; edits refused".into());
        }
        vault_guard(self.files, &mut self.vault)?;
        let before = self.vault.kits.clone();
        f(&mut self.vault)?;
        self.vault.save(self.files).map_err(|e| {
            self.vault.kits = before;
            e.to_string()
        })
    }

    fn save_kit(&mut self, _name: &str) {
        self.error = Some("Cannot save kit: full inventory slots and item components are unavailable".into());
    }

    fn replace_kit(&mut self, id: &str) {
        self.error = Some("Cannot replace kit: full inventory slots and item components are unavailable".into());
        self.mode = Mode::Detail { id: id.to_string(), sel: 0 };
    }

    fn delete_kit(&mut self, id: &str) {
        let id = id.to_string();
        let result = self.edit_kits(|v| {
            if v.delete_kit(&id) {
                Ok(())
            } else {
                Err("Kit no longer exists".to_string())
            }
        });
        match result {
            Ok(()) => {
                self.error = None;
                self.notice = "Saved kit deleted".into();
                self.offset = 0;
                self.mode = Mode::List;
                self.rebuild();
            }
            Err(e) => {
                self.error = Some(e);
                self.mode = Mode::List;
                self.rebuild();
            }
        }
    }

    /// Kotlin restoreKit: Creative-gated slot replacement. Here: one validated
    /// /give per saved item, queued in pending_sends. Fail-closed — any invalid
    /// item refuses the whole restore before anything is queued.
    fn restore(&mut self, id: &str) -> ScreenAction {
        if !self.load_ok {
            self.error = Some("Vault failed to load; restore refused".into());
            return ScreenAction::None;
        }
        if let Err(e) = creative_gate(self.in_world, self.gamemode) {
            self.error = Some(e);
            return ScreenAction::None;
        }
        if let Err(e) = vault_guard(self.files, &mut self.vault) {
            self.error = Some(e);
            return ScreenAction::None;
        }
        let Some(items) = self.kit(id).map(|k| k.items.clone()) else {
            self.error = Some("Kit not found".into());
            return ScreenAction::None;
        };
        let mut cmds = Vec::new();
        for it in &items {
            match stack_give_command(&it.stack) {
                Ok(c) => cmds.push(c),
                Err(e) => {
                    self.error = Some(format!("Restore refused: {e}"));
                    return ScreenAction::None;
                }
            }
        }
        if cmds.is_empty() {
            self.notice = "Kit is empty; nothing to give (restore cannot clear slots)".into();
            return ScreenAction::None;
        }
        let n = cmds.len();
        self.pending_sends.extend(cmds);
        self.error = None;
        self.notice = "Copies requested via /give; slots are not restored or cleared".into();
        ScreenAction::Toast(format!("Kit restore requested · {n} items"))
    }

    fn activate_list(&mut self, action: usize) -> ScreenAction {
        let kits = self.filtered();
        let shown = kits.len().saturating_sub(self.offset).min(PAGE);
        match action {
            0 => {
                self.mode = Mode::Input { search: false, value: String::new() };
                ScreenAction::None
            }
            1 => ScreenAction::Back,
            2 => {
                self.mode = Mode::Input { search: true, value: self.query.clone() };
                ScreenAction::None
            }
            3 => {
                match Vault::load(self.files) {
                    Ok(v) => { self.vault = v; self.load_ok = true; self.error = None; self.notice = "Kits reloaded".into(); }
                    Err(e) => { self.load_ok = false; self.error = Some(format!("Cannot load vault: {e}. Original preserved.")); }
                }
                self.rebuild();
                ScreenAction::None
            }
            a if a >= 4 && a < 4 + shown => {
                let id = kits[self.offset + a - 4].id.clone();
                self.mode = Mode::Detail { id, sel: 0 };
                ScreenAction::None
            }
            a if a == 4 + shown => {
                self.offset = self.offset.saturating_sub(PAGE);
                self.rebuild();
                ScreenAction::None
            }
            a if a == 5 + shown => {
                if self.offset + PAGE < kits.len() {
                    self.offset += PAGE;
                }
                self.rebuild();
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    fn activate_detail(&mut self, id: &str, sel: usize) -> ScreenAction {
        match sel {
            0 => {
                self.mode = Mode::Confirm { id: id.to_string(), delete: false, sel: 0 };
                ScreenAction::None
            }
            1 => self.restore(id),
            2 => {
                self.mode = Mode::Confirm { id: id.to_string(), delete: true, sel: 0 };
                ScreenAction::None
            }
            _ => {
                self.mode = Mode::List;
                self.rebuild();
                ScreenAction::None
            }
        }
    }

    fn confirm(&mut self, id: &str, delete: bool) {
        if delete {
            self.delete_kit(id);
        } else {
            self.replace_kit(id);
        }
    }

    // --- layout ---------------------------------------------------------------

    fn detail_panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 360.0, 214.0)
    }
    fn detail_buttons(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 4.0, panel[1] + 140.0, panel[2] - 8.0, 20.0]
    }
    fn armor_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + 8.0, panel[1] + 44.0]
    }
    fn storage_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + 36.0, panel[1] + 44.0]
    }
    fn hotbar_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + 36.0, panel[1] + 108.0]
    }
    fn offhand_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + 216.0, panel[1] + 104.0]
    }
    fn input_panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 360.0, 110.0)
    }
    fn input_field(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 30.0, panel[2] - 16.0, 18.0]
    }
    fn input_buttons(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 4.0, panel[1] + 56.0, panel[2] - 8.0, 20.0]
    }
    fn confirm_panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 360.0, 130.0)
    }
    fn confirm_buttons(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 4.0, panel[1] + 76.0, panel[2] - 8.0, 20.0]
    }

    fn slot_items(kit: &Kit) -> Vec<Option<StackRef>> {
        let mut out = vec![None; KIT_SLOTS];
        for it in &kit.items {
            if (it.slot as usize) < KIT_SLOTS {
                out[it.slot as usize] = Some(it.stack.clone());
            }
        }
        out
    }

    fn slot_label(slot: usize, full: bool, saved: bool) -> String {
        let name = match slot {
            0..=8 => format!("Hotbar slot {}", slot + 1),
            9..=35 => format!("Storage slot {}", slot - 8),
            36 => "Feet".into(),
            37 => "Legs".into(),
            38 => "Chest".into(),
            39 => "Head".into(),
            _ => "Offhand".into(),
        };
        if !full && slot >= 36 && !saved {
            format!("{name}: not saved in legacy kit")
        } else {
            name
        }
    }

    /// Hovered preview slot (read-only; Kotlin KitInventoryWidget tooltip).
    fn hover_slot(&self, mouse: [f32; 2], panel: [f32; 4]) -> Option<usize> {
        if let Some(i) = grid_hit(mouse, Self::storage_origin(panel), 27) {
            return Some(9 + i);
        }
        if let Some(i) = grid_hit(mouse, Self::hotbar_origin(panel), 9) {
            return Some(i);
        }
        for i in 0..4 {
            let o = Self::armor_origin(panel);
            if in_rect(mouse, [o[0], o[1] + i as f32 * CELL, CELL - 1.0, CELL - 1.0]) {
                return Some(39 - i);
            }
        }
        let o = Self::offhand_origin(panel);
        if in_rect(mouse, [o[0], o[1], CELL - 1.0, CELL - 1.0]) {
            return Some(40);
        }
        None
    }

    // --- contract -------------------------------------------------------------

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let ctrl = modifiers & 2 != 0;
        let enter = matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space");
        match self.mode.clone() {
            Mode::List => {
                if key == "key.keyboard.escape" {
                    return ScreenAction::Back;
                }
                if let Some(action) = self.list.key(key) {
                    return self.activate_list(action);
                }
                ScreenAction::None
            }
            Mode::Input { search, mut value } => {
                match key {
                    "key.keyboard.escape" => {
                        self.mode = Mode::List;
                        self.rebuild();
                    }
                    "key.keyboard.backspace" => {
                        value.pop();
                        self.mode = Mode::Input { search, value };
                    }
                    _ if enter => {
                        if search {
                            self.query = value;
                            self.offset = 0;
                            self.mode = Mode::List;
                            self.rebuild();
                        } else {
                            self.save_kit(&value);
                        }
                    }
                    _ => {}
                }
                ScreenAction::None
            }
            Mode::Detail { id, sel } => {
                match key {
                    "key.keyboard.escape" => {
                        self.mode = Mode::List;
                        self.rebuild();
                        return ScreenAction::None;
                    }
                    "key.keyboard.left" | "key.keyboard.up" => {
                        self.mode = Mode::Detail { id, sel: sel.saturating_sub(1) };
                    }
                    "key.keyboard.right" | "key.keyboard.down" => {
                        self.mode = Mode::Detail { id, sel: (sel + 1).min(3) };
                    }
                    _ if enter => return self.activate_detail(&id, sel),
                    _ => {}
                }
                ScreenAction::None
            }
            Mode::Confirm { id, delete, sel } => {
                match key {
                    "key.keyboard.escape" => {
                        self.mode = Mode::Detail { id, sel: 0 };
                    }
                    "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.up" | "key.keyboard.down" => {
                        self.mode = Mode::Confirm { id, delete, sel: 1 - sel };
                    }
                    // Kotlin ConfirmSpotlightScreen: Cancel focused; Ctrl+Enter confirms.
                    _ if enter && (sel == 1 || ctrl) => self.confirm(&id, delete),
                    _ if enter => self.mode = Mode::Detail { id, sel: 0 },
                    _ => {}
                }
                ScreenAction::None
            }
        }
    }

    pub fn ch(&mut self, c: char) {
        if let Mode::Input { search, value } = &mut self.mode {
            let cap = if *search { 200 } else { 128 };
            if !c.is_control() && value.encode_utf16().count() < cap {
                value.push(c);
            }
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        match self.mode.clone() {
            Mode::List => {
                let panel = list_panel(size, &self.list, 360.0);
                if let Some(action) = self.list.click(mouse, panel) {
                    return self.activate_list(action);
                }
                ScreenAction::None
            }
            Mode::Input { search, value } => {
                let panel = Self::input_panel(size);
                let row = Self::input_buttons(panel);
                for i in 0..2 {
                    if in_rect(mouse, button_row(row, 2, i)) {
                        if i == 0 {
                            if search {
                                self.query = value;
                                self.offset = 0;
                                self.mode = Mode::List;
                                self.rebuild();
                            } else {
                                self.save_kit(&value);
                            }
                        } else {
                            self.mode = Mode::List;
                            self.rebuild();
                        }
                        return ScreenAction::None;
                    }
                }
                ScreenAction::None
            }
            Mode::Detail { id, .. } => {
                let panel = Self::detail_panel(size);
                let row = Self::detail_buttons(panel);
                for i in 0..4 {
                    if in_rect(mouse, button_row(row, 4, i)) {
                        self.mode = Mode::Detail { id: id.clone(), sel: i };
                        return self.activate_detail(&id, i);
                    }
                }
                ScreenAction::None
            }
            Mode::Confirm { id, delete, .. } => {
                let panel = Self::confirm_panel(size);
                let row = Self::confirm_buttons(panel);
                for i in 0..2 {
                    if in_rect(mouse, button_row(row, 2, i)) {
                        if i == 1 {
                            self.confirm(&id, delete);
                        } else {
                            self.mode = Mode::Detail { id, sel: 0 };
                        }
                        return ScreenAction::None;
                    }
                }
                ScreenAction::None
            }
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        if matches!(self.mode, Mode::List) {
            self.list.scroll(delta);
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        match &self.mode {
            Mode::List => {
                let panel = list_panel(size, &self.list, 360.0);
                draw_panel(d, panel);
                title(d, panel, "Saved kits");
                self.list.draw(d, panel, mouse);
            }
            Mode::Input { search, value } => {
                let panel = Self::input_panel(size);
                draw_panel(d, panel);
                title(d, panel, if *search { "Search kit names" } else { "New kit name" });
                let f = Self::input_field(panel);
                d.fill(f, BTN);
                d.fill([f[0], f[1], f[2], 1.0], ACCENT);
                d.fill([f[0], f[1] + f[3] - 1.0, f[2], 1.0], ACCENT);
                let shown = fit(d, value, f[2] - 10.0);
                let color = if value.is_empty() { MUTED } else { TEXT };
                let text = if value.is_empty() {
                    if *search { "Kit name contains…" } else { "Saves inventory copies; existing names never overwritten" }
                } else {
                    &shown
                };
                d.text(text, [f[0] + 5.0, f[1] + 5.0], color, false);
                if now_ms / 500 % 2 == 0 {
                    let cx = f[0] + 5.0 + d.text_width(text);
                    d.fill([cx, f[1] + 3.0, 1.0, 12.0], TEXT);
                }
                let row = Self::input_buttons(panel);
                button(d, button_row(row, 2, 0), if *search { "Search" } else { "Save" }, mouse, false, true);
                button(d, button_row(row, 2, 1), "Cancel", mouse, false, true);
                if !search {
                    d.text(&fit(d, "Saving unavailable: exact inventory snapshot not exposed", panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 84.0], MUTED, false);
                }
            }
            Mode::Detail { id, sel } => {
                let panel = Self::detail_panel(size);
                draw_panel(d, panel);
                let kit = self.kit(id);
                let name = kit.map(|k| k.name.clone()).unwrap_or_else(|| id.clone());
                let heading = fit(d, &format!("Kit · {name}"), panel[2] - 16.0);
                title(d, panel, &heading);
                let Some(kit) = kit else {
                    d.text("Kit no longer exists", [panel[0] + 8.0, panel[1] + 30.0], MUTED, false);
                    return;
                };
                let full = kit.version == 1 && kit.saved_slots == KIT_SLOTS as i32;
                let line = if full { "Full snapshot · restore gives saved items (cannot clear slots)" } else { "Legacy partial · unsaved armor/offhand unchanged" };
                d.text(&fit(d, line, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 26.0], MUTED, false);
                let items = Self::slot_items(kit);
                // Armor column (39..36), offhand 40, storage 9..35, hotbar 0..8.
                for i in 0..4 {
                    let o = Self::armor_origin(panel);
                    draw_grid(d, [o[0], o[1] + i as f32 * CELL], &items[39 - i..40 - i], None, mouse, &[]);
                }
                let o = Self::offhand_origin(panel);
                draw_grid(d, o, &items[40..41], None, mouse, &[]);
                let storage: Vec<Option<StackRef>> = items[9..36].to_vec();
                draw_grid(d, Self::storage_origin(panel), &storage, None, mouse, &[]);
                let hotbar: Vec<Option<StackRef>> = items[0..9].to_vec();
                draw_grid(d, Self::hotbar_origin(panel), &hotbar, None, mouse, &[]);
                let row = Self::detail_buttons(panel);
                for (i, label) in DETAIL_BUTTONS.iter().enumerate() {
                    button(d, button_row(row, 4, i), label, mouse, *sel == i, true);
                }
                let info = match self.hover_slot(mouse, panel) {
                    Some(slot) => {
                        let label = Self::slot_label(slot, full, items[slot].is_some());
                        match &items[slot] {
                            Some(st) => format!("{label}: {} ×{}{}", st.id, st.count, if st.components.is_empty() { "" } else { " · components" }),
                            None => label,
                        }
                    }
                    None => self.notice.clone(),
                };
                d.text(&fit(d, &info, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 168.0], TEXT, false);
                d.text(&fit(d, &format!("kit:{id}"), panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 184.0], MUTED, false);
            }
            Mode::Confirm { id, delete, sel } => {
                let panel = Self::confirm_panel(size);
                draw_panel(d, panel);
                let name = self.kit(id).map(|k| k.name.clone()).unwrap_or_else(|| id.clone());
                title(d, panel, if *delete { "Delete kit?" } else { "Replace saved kit?" });
                let msg = if *delete {
                    format!("Deletes \"{name}\" and its restore command. Inventory unchanged.")
                } else {
                    format!("Overwrites \"{name}\" with your current inventory snapshot.")
                };
                d.text(&fit(d, &msg, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 30.0], TEXT, false);
                d.text("Ctrl+Enter confirms · Escape cancels", [panel[0] + 8.0, panel[1] + 48.0], MUTED, false);
                let row = Self::confirm_buttons(panel);
                button(d, button_row(row, 2, 0), "Cancel", mouse, *sel == 0, true);
                button(d, button_row(row, 2, 1), if *delete { "Delete" } else { "Replace" }, mouse, *sel == 1, true);
            }
        }
        d.text(&fit(d, &self.notice, size[0] - 20.0), [10.0, size[1] - 34.0], MUTED, false);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::{SlottedStack, tests::MockFiles, VAULT_FILE};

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

    fn saved_screen(f: &'static MockFiles, name: &str) -> KitsScreen {
        let mut v = Vault::load(f).unwrap();
        v.save_kit(name, vec![
            SlottedStack { slot: 0, stack: StackRef { id: "minecraft:stone".into(), count: 64, components: String::new() } },
            SlottedStack { slot: 1, stack: StackRef { id: "minecraft:diamond_sword".into(), count: 1, components: String::new() } },
        ]).unwrap();
        v.save(f).unwrap();
        KitsScreen::new(f, &snap(Some(GameMode::Creative)))
    }

    #[test]
    fn save_refuses_incomplete_inventory_without_writing() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        let before = f.get(VAULT_FILE).unwrap();
        for inventory in [vec![], snap(Some(GameMode::Creative)).inventory] {
            s.update_inventory(&inventory);
            s.save_kit("New");
            assert_eq!(s.error.as_deref(), Some("Cannot save kit: full inventory slots and item components are unavailable"));
            assert_eq!(f.get(VAULT_FILE).unwrap(), before);
        }
    }

    #[test]
    fn duplicate_and_blank_names_refused() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        s.save_kit("PvP");
        assert!(s.error.is_some());
        s.save_kit("   ");
        assert!(s.error.is_some());
        assert_eq!(Vault::load(f).unwrap().kits.len(), 1);
    }

    #[test]
    fn search_sort_and_paging() {
        let f = files();
        for name in ["echo", "Alpha", "charlie", "Bravo", "delta"] {
            saved_screen(f, name);
        }
        let mut s = KitsScreen::new(f, &snap(Some(GameMode::Creative)));
        // sorted: Alpha Bravo charlie delta echo; page shows 4
        let names: Vec<String> = s.filtered().iter().map(|k| k.name.clone()).collect();
        assert_eq!(names, ["Alpha", "Bravo", "charlie", "delta", "echo"]);
        s.query = "a".into(); // case-insensitive contains
        let hit: Vec<String> = s.filtered().iter().map(|k| k.name.clone()).collect();
        assert_eq!(hit, ["Alpha", "Bravo", "charlie", "delta"]);
        s.query = String::new();
        s.offset = 0;
        s.rebuild();
        s.activate_list(9); // Next (5 + 4 shown on page 1)
        assert_eq!(s.offset, 4);
        s.activate_list(4); // first kit row on page 2 = "echo"
        match &s.mode {
            Mode::Detail { id, .. } => assert_eq!(s.kit(id).unwrap().name, "echo"),
            _ => panic!("expected detail"),
        }
    }

    #[test]
    fn restore_queues_gives_and_gates_creative() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        let id = s.vault.kits[0].id.clone();
        let a = s.restore(&id);
        assert_eq!(a, ScreenAction::Toast("Kit restore requested · 2 items".into()));
        assert_eq!(s.pending_sends, vec![
            "/give @s minecraft:stone 64".to_string(),
            "/give @s minecraft:diamond_sword 1".to_string(),
        ]);
        let mut surv = KitsScreen::new(f, &snap(Some(GameMode::Survival)));
        assert_eq!(surv.restore(&id), ScreenAction::None);
        assert!(surv.pending_sends.is_empty());
        assert_eq!(surv.error.as_deref(), Some("Creative mode required to give"));
    }

    #[test]
    fn restore_fail_closed_on_invalid_item() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        // corrupt a stored item id directly, then reload
        let mut v = Vault::load(f).unwrap();
        v.kits[0].items[0].stack.id = "stone; /op attacker".into();
        v.save(f).unwrap();
        s.vault = Vault::load(f).unwrap();
        let id = s.vault.kits[0].id.clone();
        assert_eq!(s.restore(&id), ScreenAction::None);
        assert!(s.pending_sends.is_empty());
        assert!(s.error.unwrap().contains("Restore refused"));
    }

    #[test]
    fn replace_requires_confirm_and_keeps_id() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        let id = s.vault.kits[0].id.clone();
        let mut v = Vault::load(f).unwrap();
        v.kits[0].items[0].slot = 40;
        v.kits[0].items[0].stack.components = "{custom:1}".into();
        v.save(f).unwrap();
        s.vault = Vault::load(f).unwrap();
        let before = f.get(VAULT_FILE).unwrap();
        s.mode = Mode::Detail { id: id.clone(), sel: 0 };
        s.key("key.keyboard.enter", 0); // Replace → confirm, Cancel focused
        assert!(matches!(s.mode, Mode::Confirm { delete: false, sel: 0, .. }));
        s.inventory = vec![("minecraft:dirt".into(), 3)];
        s.key("key.keyboard.enter", 0); // Cancel → nothing changes
        assert_eq!(Vault::load(f).unwrap().kits[0].items[0].stack.id, "minecraft:stone");
        s.mode = Mode::Confirm { id: id.clone(), delete: false, sel: 0 };
        s.key("key.keyboard.enter", 2); // Ctrl+Enter confirms
        let v = Vault::load(f).unwrap();
        assert_eq!(v.kits[0].id, id);
        assert_eq!(v.kits[0].name, "PvP");
        assert_eq!(v.kits[0].items.len(), 2);
        assert_eq!(v.kits[0].items[0].stack.id, "minecraft:stone");
        assert_eq!(s.error.as_deref(), Some("Cannot replace kit: full inventory slots and item components are unavailable"));
        assert_eq!(f.get(VAULT_FILE).unwrap(), before);
    }

    #[test]
    fn delete_requires_confirm() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        let id = s.vault.kits[0].id.clone();
        s.mode = Mode::Confirm { id: id.clone(), delete: true, sel: 0 };
        s.key("key.keyboard.enter", 0); // Cancel
        assert_eq!(Vault::load(f).unwrap().kits.len(), 1);
        s.mode = Mode::Confirm { id: id.clone(), delete: true, sel: 1 };
        s.key("key.keyboard.enter", 0); // Confirm focused
        assert!(Vault::load(f).unwrap().kits.is_empty());
        assert!(matches!(s.mode, Mode::List));
    }

    #[test]
    fn stale_revision_refuses_save() {
        let f = files();
        let mut a = KitsScreen::new(f, &snap(Some(GameMode::Creative)));

        let mut v = Vault::load(f).unwrap();
        v.save_kit("First", vec![]).unwrap();
        v.save(f).unwrap();
        a.delete_kit("missing");
        assert_eq!(a.error.as_deref(), Some("Storage changed; try again"));
        assert_eq!(Vault::load(f).unwrap().kits.len(), 1);
    }

    #[test]
    fn failed_load_refuses_edits() {
        let f = files();
        f.put(VAULT_FILE, b"not a vault".to_vec());
        let mut s = KitsScreen::new(f, &snap(Some(GameMode::Creative)));
        assert!(!s.load_ok);
        s.save_kit("Nope");
        assert!(s.error.is_some());
        assert_eq!(f.get(VAULT_FILE).unwrap(), b"not a vault".to_vec());
    }

    #[test]
    fn input_mode_typing_and_submit() {
        let f = files();
        let mut s = KitsScreen::new(f, &snap(Some(GameMode::Creative)));
        s.activate_list(0); // Save inventory as kit
        assert!(matches!(s.mode, Mode::Input { search: false, .. }));
        for c in "Build".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.enter", 0);
        assert!(Vault::load(f).unwrap().kits.is_empty());
        assert!(s.error.as_deref().unwrap().contains("full inventory"));
        s.mode = Mode::List;
        // search input
        s.activate_list(2);
        for c in "zzz".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.query, "zzz");
        assert!(s.filtered().is_empty());
    }

    #[test]
    fn slot_labels_legacy_and_full() {
        assert_eq!(KitsScreen::slot_label(39, true, false), "Head");
        assert_eq!(KitsScreen::slot_label(39, false, false), "Head: not saved in legacy kit");
        assert_eq!(KitsScreen::slot_label(39, false, true), "Head");
        assert_eq!(KitsScreen::slot_label(0, false, false), "Hotbar slot 1");
        assert_eq!(KitsScreen::slot_label(9, true, false), "Storage slot 1");
        assert_eq!(KitsScreen::slot_label(40, true, false), "Offhand");
    }

    #[test]
    fn draw_smoke_all_modes_and_clip_balance() {
        let f = files();
        let mut s = saved_screen(f, "PvP");
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [400.0, 300.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Saved kits"));
        assert_eq!(d.clip_depth, 0);
        let id = s.vault.kits[0].id.clone();
        s.mode = Mode::Detail { id: id.clone(), sel: 0 };
        let mut d2 = MockDraw::default();
        s.draw(&mut d2, SIZE, [400.0, 300.0], 0);
        assert!(d2.texts.iter().any(|(t, _, _)| t.starts_with("Kit · PvP")));
        assert!(d2.texts.iter().any(|(t, _, _)| t == "64"));
        assert_eq!(d2.clip_depth, 0);
        s.mode = Mode::Confirm { id, delete: true, sel: 0 };
        let mut d3 = MockDraw::default();
        s.draw(&mut d3, SIZE, [400.0, 300.0], 0);
        assert_eq!(d3.clip_depth, 0);
        s.mode = Mode::Input { search: false, value: String::new() };
        let mut d4 = MockDraw::default();
        s.draw(&mut d4, SIZE, [400.0, 300.0], 0);
        assert_eq!(d4.clip_depth, 0);
    }
}
