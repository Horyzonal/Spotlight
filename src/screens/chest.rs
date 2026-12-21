//! Client chest — ports ui/ClientChestScreen.kt + ClientChestMenu.kt over the
//! Rust storage::Vault pages: LOCAL 54-slot paged chest, real-inventory COPY
//! sources, live fuzzy search across ALL saved pages (results read-only, click
//! opens the source page). The real inventory is never touched; obtains are
//! server-authoritative `/give` strings (vault.rs helpers reused).
//!
//! pages live in the Rust vault .dat format only. No revision-history files in
//! Rust storage → Revisions omitted. Cursor is session-only (no Cursor section
//! in Rust Vault) and is returned into the page on close, never discarded.
//! keep components opaque); same ceiling as vault.rs search.
//! context only via the copy grid — no selected-slot read is wired here; the
//! player grid below is the copy source (Kotlin main-hand shortcut dropped).

use mod_api::{ConfigFiles, DrawContext, GameMode};

use crate::storage::{StackRef, Vault};
use crate::world::{InventorySlot, Snapshot};

use super::vault::{
    creative_gate, draw_grid, grid_hit, inventory_cell, inventory_items, load_vault, save_page, stack_give_command,
    Draft, COLS, PAGE_SLOTS,
};
use super::{
    button, button_row, draw_panel, error_line, fit, in_rect, list_panel, panel_rect, screen_bg,
    title, List, Row, ScreenAction, ACCENT, BTN, MUTED, TEXT,
};

const SIDEBAR: [&str; 8] = [
    "Prev", "Next", "Go to page", "Find page", "Rename", "Clear search", "Obtain cursor", "Close",
];

#[derive(Clone)]
struct Match {
    page: u32,
    slot: u8,
    stack: StackRef,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InputKind { GoTo, Rename, Find }

#[derive(Clone)]
enum Mode {
    Main,
    Input { kind: InputKind, value: String },
    Find { pages: Vec<u32> },
}

pub struct ChestScreen {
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
    /// Flattened cell selection: 0..53 chest (or matches), 54..89 player copies.
    sel: usize,
    matches: Vec<Match>,
    match_offset: usize,
    mode: Mode,
    find_list: List,
    error: Option<String>,
    notice: String,
}

impl ChestScreen {
    pub fn new(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let (vault, load_ok, error) = load_vault(files);
        let draft = Draft::from_items(&vault.page(1).items);
        ChestScreen {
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
            matches: Vec::new(),
            match_offset: 0,
            mode: Mode::Main,
            find_list: List::new(Vec::new()),
            error,
            notice: "Real inventory unchanged · cursor returned on close".into(),
        }
    }

    pub fn update_inventory(&mut self, _inv: &[(String, u32)]) {
        self.inventory = None;
    }

    /// Coordinator must refresh this from the same current Snapshot every tick.
    pub fn update_inventory_slots(&mut self, slots: &Option<Vec<InventorySlot>>) {
        self.inventory = slots.clone();
    }

    fn searching(&self) -> bool {
        !self.query.trim().is_empty()
    }

    /// Live search across all pages, ranked by fuzzy score (Kotlin
    fn reload_matches(&mut self) {
        self.matches.clear();
        self.match_offset = 0;
        if !self.searching() {
            return;
        }
        let mut scored: Vec<(i32, Match)> = Vec::new();
        for p in &self.vault.pages {
            for it in &p.items {
                if let Some(sc) = crate::fuzzy::score(&self.query, &it.stack.id) {
                    scored.push((sc, Match { page: p.number, slot: it.slot, stack: it.stack.clone() }));
                }
            }
        }
        scored.sort_by(|a, b| b.0.cmp(&a.0));
        self.matches = scored.into_iter().map(|(_, m)| m).collect();
    }

    fn match_items(&self) -> Vec<Option<StackRef>> {
        let mut out = vec![None; PAGE_SLOTS];
        for (i, m) in self.matches.iter().skip(self.match_offset).take(PAGE_SLOTS).enumerate() {
            out[i] = Some(m.stack.clone());
        }
        out
    }

    fn player_items(&self) -> Vec<Option<StackRef>> {
        inventory_items(&self.inventory)
    }

    /// Commit before publish with rollback (vault.rs edit{} / Kotlin persist).
    fn edit(&mut self, f: impl FnOnce(&mut Draft) -> Result<(), String>) -> Result<(), String> {
        if !self.load_ok {
            return Err("Vault failed to load; edits refused".into());
        }
        let before = self.draft.clone();
        let rev = self.vault.revision;
        f(&mut self.draft)?;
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

    fn goto_page(&mut self, n: u32) -> bool {
        if self.draft.cursor.is_some() {
            if let Err(e) = self.edit(|d| {
                d.cancel(None);
                Ok(())
            }) {
                self.error = Some(e);
                return false;
            }
        }
        self.page = n;
        let cursor = self.draft.cursor.take();
        self.draft = Draft::from_items(&self.vault.page(n).items);
        self.draft.cursor = cursor;
        self.sel = 0;
        true
    }

    fn open_match(&mut self, i: usize) {
        let Some(m) = self.matches.get(self.match_offset + i).cloned() else { return };
        if !self.goto_page(m.page) { return; }
        self.query.clear();
        self.search_focus = false;
        self.reload_matches();
        self.sel = m.slot as usize;
        self.notice = format!("Opened source page {} · slot {}; no item moved", m.page, m.slot + 1);
    }

    fn activate_cell(&mut self, idx: usize, right: bool, shift: bool) -> ScreenAction {
        if idx >= 90 {
            return ScreenAction::None;
        }
        self.error = None;
        if self.searching() {
            // Read-only results: click opens the source page, nothing moves.
            if idx < PAGE_SLOTS {
                self.open_match(idx);
            }
            return ScreenAction::None;
        }
        if idx < PAGE_SLOTS {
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

    fn require_page(&self) -> Result<(), String> {
        if self.searching() {
            Err("Clear search to edit a page".into())
        } else {
            Ok(())
        }
    }

    fn activate_sidebar(&mut self, i: usize) -> ScreenAction {
        match i {
            0 => {
                if self.searching() {
                    self.match_offset = self.match_offset.saturating_sub(PAGE_SLOTS);
                } else if self.page > 1 {
                    self.goto_page(self.page - 1);
                }
                ScreenAction::None
            }
            1 => {
                if self.searching() {
                    if self.match_offset + PAGE_SLOTS < self.matches.len() {
                        self.match_offset += PAGE_SLOTS;
                    }
                } else if self.page < i32::MAX as u32 {
                    self.goto_page(self.page + 1);
                }
                ScreenAction::None
            }
            2 | 3 | 4 => {
                if i == 4 {
                    if let Err(e) = self.require_page() {
                        self.error = Some(e);
                        return ScreenAction::None;
                    }
                }
                let (kind, value) = match i {
                    2 => (InputKind::GoTo, self.page.to_string()),
                    3 => (InputKind::Find, String::new()),
                    _ => (InputKind::Rename, self.vault.page(self.page).name),
                };
                self.mode = Mode::Input { kind, value };
                ScreenAction::None
            }
            5 => {
                self.query.clear();
                self.search_focus = false;
                self.reload_matches();
                self.notice = "Search cleared".into();
                ScreenAction::None
            }
            6 => match self.draft.cursor.clone() {
                Some(raw) => self.give_stack(&raw, "Creative copy requested; local cursor retained"),
                None => {
                    self.error = Some("Pick up a local item first".into());
                    ScreenAction::None
                }
            },
            _ => self.close(),
        }
    }

    /// Back/Close: return the cursor into the page first (never discard).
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

    fn submit_input(&mut self, kind: InputKind, value: &str) {
        match kind {
            InputKind::GoTo => match value.trim().parse::<u32>() {
                Ok(n) if n > 0 && n <= i32::MAX as u32 => {
                    if self.goto_page(n) {
                        self.query.clear();
                        self.reload_matches();
                        self.mode = Mode::Main;
                        self.notice = format!("Page {n}");
                    }
                }
                _ => self.error = Some("Page must be 1..2147483647".into()),
            },
            InputKind::Rename => {
                let name = value.trim();
                if name.is_empty() || name.encode_utf16().count() > 128 {
                    self.error = Some("Page name must be 1..128 characters".into());
                    return;
                }
                let items = self.draft.to_slotted();
                match save_page(self.files, &mut self.vault, self.page, items, Some(name.to_string())) {
                    Ok(()) => {
                        self.error = None;
                        self.notice = "Page renamed".into();
                        self.mode = Mode::Main;
                    }
                    Err(e) => self.error = Some(e),
                }
            }
            InputKind::Find => {
                let q = value.trim().to_lowercase();
                let mut pages: Vec<u32> = self
                    .vault
                    .pages
                    .iter()
                    .filter(|p| q.is_empty() || p.name.to_lowercase().contains(&q) || p.number.to_string() == value.trim())
                    .map(|p| p.number)
                    .collect();
                pages.sort_unstable();
                if pages.is_empty() {
                    self.error = Some("No saved page matches".into());
                    return;
                }
                let mut rows: Vec<Row> = pages
                    .iter()
                    .map(|n| Row::Buttons(vec![format!("Page {n} · {}", self.vault.page(*n).name)]))
                    .collect();
                rows.push(Row::Buttons(vec!["Back".into()]));
                self.find_list = List::new(rows);
                self.mode = Mode::Find { pages };
            }
        }
    }

    fn move_sel(&mut self, key: &str) {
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
        if self.searching() {
            self.sel = self.sel.min(PAGE_SLOTS - 1);
        }
    }

    // --- layout ---------------------------------------------------------------

    fn panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 380.0, 340.0)
    }
    fn search_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 26.0, 180.0, 18.0]
    }
    fn local_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + 8.0, panel[1] + 50.0]
    }
    fn inv_origin(panel: [f32; 4]) -> [f32; 2] {
        [panel[0] + 8.0, panel[1] + 190.0]
    }
    fn sidebar_button(panel: [f32; 4], i: usize) -> [f32; 4] {
        [panel[0] + 196.0, panel[1] + 50.0 + i as f32 * 22.0, 176.0, 20.0]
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

    // --- contract -------------------------------------------------------------

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        self.cancel_drag();
        let ctrl = modifiers & 2 != 0;
        let shift = modifiers & 1 != 0;
        match self.mode.clone() {
            Mode::Main => {
                if key == "key.keyboard.escape" {
                    if self.search_focus {
                        self.search_focus = false;
                        return ScreenAction::None;
                    }
                    if !self.query.is_empty() {
                        self.query.clear();
                        self.reload_matches();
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
                            self.reload_matches();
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
                    "key.keyboard.1" | "key.keyboard.2" | "key.keyboard.3" | "key.keyboard.4"
                    | "key.keyboard.5" | "key.keyboard.6" | "key.keyboard.7" | "key.keyboard.8"
                    | "key.keyboard.9" => {
                        if !self.searching() && self.sel < PAGE_SLOTS && self.draft.items[self.sel].is_some() {
                            self.error = Some("Cannot target an empty hotbar slot with /give".into());
                        }
                        ScreenAction::None
                    }
                    _ => ScreenAction::None,
                }
            }
            Mode::Input { kind, mut value } => {
                match key {
                    "key.keyboard.escape" => self.mode = Mode::Main,
                    "key.keyboard.backspace" => {
                        value.pop();
                        self.mode = Mode::Input { kind, value };
                    }
                    "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.submit_input(kind, &value),
                    _ => {}
                }
                ScreenAction::None
            }
            Mode::Find { pages } => {
                if key == "key.keyboard.escape" {
                    self.mode = Mode::Main;
                    return ScreenAction::None;
                }
                if let Some(action) = self.find_list.key(key) {
                    if action < pages.len() {
                        let n = pages[action];
                        if self.goto_page(n) {
                            self.query.clear();
                            self.reload_matches();
                            self.mode = Mode::Main;
                        }
                    } else {
                        self.mode = Mode::Main;
                    }
                }
                ScreenAction::None
            }
        }
    }

    pub fn ch(&mut self, c: char) {
        self.cancel_drag();
        if c.is_control() {
            return;
        }
        if matches!(self.mode, Mode::Main) {
            if self.search_focus && self.query.encode_utf16().count() < 200 {
                self.query.push(c);
                self.reload_matches();
            }
            return;
        }
        if let Mode::Input { kind, value } = &mut self.mode {
            let cap = if *kind == InputKind::Rename { 128 } else { 200 };
            if value.encode_utf16().count() < cap {
                value.push(c);
            }
        }
    }

    /// Capture a placement press. If false, dispatch the press through click_with_button.
    pub fn begin_drag(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool, shift: bool) -> bool {
        self.cancel_drag();
        if shift || self.draft.cursor.is_none() || self.searching() || !matches!(self.mode, Mode::Main) { return false; }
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
        if right && !matches!(self.mode, Mode::Main) { return ScreenAction::None; }
        match self.mode.clone() {
            Mode::Main => {
                let panel = Self::panel(size);
                if in_rect(mouse, Self::search_rect(panel)) {
                    self.search_focus = true;
                    return ScreenAction::None;
                }
                self.search_focus = false;
                if let Some(slot) = grid_hit(mouse, Self::local_origin(panel), PAGE_SLOTS) {
                    return self.activate_cell(slot, right, shift);
                }
                if !self.searching() {
                    if let Some(i) = grid_hit(mouse, Self::inv_origin(panel), 36) {
                        return self.activate_cell(PAGE_SLOTS + i, right, shift);
                    }
                }
                if right { return ScreenAction::None; }
                for i in 0..SIDEBAR.len() {
                    if in_rect(mouse, Self::sidebar_button(panel, i)) {
                        return self.activate_sidebar(i);
                    }
                }
                ScreenAction::None
            }
            Mode::Input { kind, value } => {
                let panel = Self::input_panel(size);
                let row = Self::input_buttons(panel);
                for i in 0..2 {
                    if in_rect(mouse, button_row(row, 2, i)) {
                        if i == 0 {
                            self.submit_input(kind, &value);
                        } else {
                            self.mode = Mode::Main;
                        }
                        return ScreenAction::None;
                    }
                }
                ScreenAction::None
            }
            Mode::Find { pages } => {
                let panel = list_panel(size, &self.find_list, 360.0);
                if let Some(action) = self.find_list.click(mouse, panel) {
                    if action < pages.len() {
                        let n = pages[action];
                        if self.goto_page(n) {
                            self.query.clear();
                            self.reload_matches();
                            self.mode = Mode::Main;
                        }
                    } else {
                        self.mode = Mode::Main;
                    }
                }
                ScreenAction::None
            }
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        self.cancel_drag();
        if matches!(self.mode, Mode::Find { .. }) {
            self.find_list.scroll(delta);
            return;
        }
        if matches!(self.mode, Mode::Main) {
            let last = if self.searching() { PAGE_SLOTS - 1 } else { 89 };
            if delta > 0.0 {
                self.sel = self.sel.saturating_sub(COLS);
            } else if delta < 0.0 {
                self.sel = (self.sel + COLS).min(last);
            }
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        match &self.mode {
            Mode::Main => self.draw_main(d, size, mouse, now_ms),
            Mode::Input { kind, value } => {
                let panel = Self::input_panel(size);
                draw_panel(d, panel);
                title(d, panel, match kind {
                    InputKind::GoTo => "Go to page",
                    InputKind::Rename => "Page name",
                    InputKind::Find => "Search page names",
                });
                let f = Self::input_field(panel);
                d.fill(f, BTN);
                d.fill([f[0], f[1], f[2], 1.0], ACCENT);
                d.fill([f[0], f[1] + f[3] - 1.0, f[2], 1.0], ACCENT);
                let shown = fit(d, value, f[2] - 10.0);
                let color = if value.is_empty() { MUTED } else { TEXT };
                let text = if value.is_empty() { "Type a value…" } else { &shown };
                d.text(text, [f[0] + 5.0, f[1] + 5.0], color, false);
                if now_ms / 500 % 2 == 0 {
                    let cx = f[0] + 5.0 + d.text_width(text);
                    d.fill([cx, f[1] + 3.0, 1.0, 12.0], TEXT);
                }
                let row = Self::input_buttons(panel);
                button(d, button_row(row, 2, 0), "Save", mouse, false, true);
                button(d, button_row(row, 2, 1), "Cancel", mouse, false, true);
            }
            Mode::Find { .. } => {
                let panel = list_panel(size, &self.find_list, 360.0);
                draw_panel(d, panel);
                title(d, panel, "Matching pages");
                self.find_list.draw(d, panel, mouse);
            }
        }
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }

    fn draw_main(&self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        let panel = Self::panel(size);
        draw_panel(d, panel);
        title(d, panel, "Client chest · LOCAL");

        let sr = Self::search_rect(panel);
        d.fill(sr, BTN);
        if self.search_focus {
            d.fill([sr[0], sr[1], sr[2], 1.0], ACCENT);
            d.fill([sr[0], sr[1] + sr[3] - 1.0, sr[2], 1.0], ACCENT);
        }
        let shown = fit(d, &self.query, sr[2] - 10.0);
        let color = if self.query.is_empty() { MUTED } else { TEXT };
        let text = if self.query.is_empty() { "Search all pages (Tab)" } else { &shown };
        d.text(text, [sr[0] + 5.0, sr[1] + 5.0], color, false);
        if self.search_focus && now_ms / 500 % 2 == 0 {
            let cx = sr[0] + 5.0 + d.text_width(text);
            d.fill([cx, sr[1] + 3.0, 1.0, 12.0], TEXT);
        }

        let label = if self.searching() {
            let pages = (self.matches.len() + PAGE_SLOTS - 1) / PAGE_SLOTS;
            format!("{} matches · {}/{} · click opens source", self.matches.len(), self.match_offset / PAGE_SLOTS + 1, pages.max(1))
        } else {
            format!("Page {} · {}", self.page, self.vault.page(self.page).name)
        };
        d.text(&fit(d, &label, 176.0), [panel[0] + 196.0, panel[1] + 30.0], MUTED, false);

        let items = if self.searching() { self.match_items() } else { self.draft.items.clone() };
        let sel = if self.sel < PAGE_SLOTS { Some(self.sel) } else { None };
        draw_grid(d, Self::local_origin(panel), &items, sel, mouse, &[]);

        if !self.searching() {
            d.text("Inventory copies · unsupported stacks hidden", [panel[0] + 8.0, panel[1] + 176.0], MUTED, false);
            let inv = self.player_items();
            let inv_sel = if self.sel >= PAGE_SLOTS { Some(self.sel - PAGE_SLOTS) } else { None };
            draw_grid(d, Self::inv_origin(panel), &inv, inv_sel, mouse, &[]);
        }

        for (i, label) in SIDEBAR.iter().enumerate() {
            button(d, Self::sidebar_button(panel, i), label, mouse, false, true);
        }

        let hover = grid_hit(mouse, Self::local_origin(panel), PAGE_SLOTS).and_then(|s| {
            if self.searching() {
                self.matches.get(self.match_offset + s).map(|m| format!("page {} slot {}: {} ×{}", m.page, m.slot + 1, m.stack.id, m.stack.count))
            } else {
                self.draft.items[s].as_ref().map(|st| format!("{} ×{}{}", st.id, st.count, if st.components.is_empty() { "" } else { " · components" }))
            }
        });
        let status = hover.unwrap_or_else(|| self.notice.clone());
        d.text(&fit(d, &status, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 280.0], TEXT, false);
        let hint = if self.searching() {
            "Results read-only · click opens source page · Clear search to edit"
        } else {
            "Enter act · Ctrl+Enter right · Shift+Enter shift · 1-9 give"
        };
        d.text(&fit(d, hint, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 296.0], MUTED, false);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::screens::vault::CELL;
    use crate::storage::{tests::MockFiles, SlottedStack, VaultPage, VAULT_FILE};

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

    fn two_pages(f: &'static MockFiles) {
        let mut v = Vault::default();
        v.pages.push(VaultPage { number: 1, name: "Stones".into(), items: vec![slotted(0, "minecraft:stone", 10)] });
        v.pages.push(VaultPage { number: 2, name: "Tools".into(), items: vec![slotted(3, "minecraft:stone_pickaxe", 1), slotted(5, "minecraft:dirt", 2)] });
        v.save(f).unwrap();
    }

    #[test]
    fn drag_spread_and_search_guard() {
        let f = files();
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.cursor = Some(stack("minecraft:stone", 4));
        let o = ChestScreen::local_origin(ChestScreen::panel(SIZE));
        let a = [o[0] + 2.0, o[1] + 2.0];
        let b = [o[0] + CELL + 2.0, o[1] + 2.0];
        assert!(s.begin_drag(a, SIZE, true, false));
        s.drag(b, SIZE);
        assert!(s.end_drag(b, SIZE, true));
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 2);
        assert_eq!(ChestScreen::new(f, &snap(None)).draft.items[1].as_ref().unwrap().count, 1);
        s.query = "stone".into();
        assert!(!s.begin_drag(a, SIZE, false, false));
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 2);
    }

    #[test]
    fn drag_stale_revision_retains_cursor() {
        let f = files();
        let mut s = ChestScreen::new(f, &snap(None));
        let mut other = ChestScreen::new(f, &snap(None));
        s.draft.cursor = Some(stack("minecraft:stone", 4));
        let o = ChestScreen::local_origin(ChestScreen::panel(SIZE));
        let a = [o[0] + 2.0, o[1] + 2.0];
        let b = [o[0] + CELL + 2.0, o[1] + 2.0];
        assert!(s.begin_drag(a, SIZE, false, false));
        s.drag(b, SIZE);
        other.edit(|d| { d.items[3] = Some(stack("minecraft:dirt", 1)); Ok(()) }).unwrap();
        assert!(s.end_drag(b, SIZE, false));
        assert_eq!(s.error.as_deref(), Some("Storage changed; try again"));
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 4);
        assert!(s.draft.items[0].is_none());
        assert!(s.draft.items[3].is_some());
    }

    #[test]
    fn mouse_buttons_split_and_copy_stacks() {
        let f = files();
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items[0] = Some(stack("minecraft:stone", 5));
        let o = ChestScreen::local_origin(ChestScreen::panel(SIZE));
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
    fn cross_page_search_opens_source_without_moving() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.search_focus = true;
        for c in "stone".chars() {
            s.ch(c);
        }
        assert_eq!(s.matches.len(), 2); // stone + stone_pickaxe
        // click first match cell → opens its source page, clears query
        let panel = ChestScreen::panel(SIZE);
        let o = ChestScreen::local_origin(panel);
        let a = s.click([o[0] + 5.0, o[1] + 5.0], SIZE);
        assert_eq!(a, ScreenAction::None);
        assert!(s.query.is_empty());
        assert!(s.matches.is_empty());
        let opened = s.page;
        assert!(opened == 1 || opened == 2);
        assert!(s.notice.contains("no item moved"));
        assert!(s.draft.cursor.is_none());
        // source page items intact
        let v = Vault::load(f).unwrap();
        assert_eq!(v.page(opened).items.len(), if opened == 1 { 1 } else { 2 });
    }

    #[test]
    fn search_results_read_only_and_paged() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.search_focus = true;
        for c in "stone".chars() {
            s.ch(c);
        }
        // Shift+Enter on a result must not give or move anything.
        s.sel = 0;
        assert_eq!(s.key("key.keyboard.enter", 1), ScreenAction::None);
        assert!(s.draft.cursor.is_none());
        // editing sidebar refused while searching
        assert_eq!(s.activate_sidebar(4), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("Clear search to edit a page"));
        // clear search restores page editing
        s.activate_sidebar(5);
        assert!(!s.searching());
        assert!(s.error.is_none() || s.notice == "Search cleared");
    }

    #[test]
    fn rename_persists_and_validates() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.activate_sidebar(4); // Rename
        match &mut s.mode {
            Mode::Input { value, .. } => { value.clear(); for c in "My chest".chars() { value.push(c); } }
            _ => panic!("expected input"),
        }
        s.key("key.keyboard.enter", 0);
        assert!(matches!(s.mode, Mode::Main));
        assert_eq!(Vault::load(f).unwrap().page(1).name, "My chest");
        // blank refused
        s.activate_sidebar(4);
        if let Mode::Input { value, .. } = &mut s.mode { value.clear(); }
        s.key("key.keyboard.enter", 0);
        assert!(s.error.is_some());
        assert_eq!(Vault::load(f).unwrap().page(1).name, "My chest");
    }

    #[test]
    fn go_to_page_validation() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.activate_sidebar(2);
        if let Mode::Input { value, .. } = &mut s.mode { *value = "0".into(); }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.error.as_deref(), Some("Page must be 1..2147483647"));
        if let Mode::Input { value, .. } = &mut s.mode { *value = "abc".into(); }
        s.key("key.keyboard.enter", 0);
        assert!(s.error.is_some());
        if let Mode::Input { value, .. } = &mut s.mode { *value = "2".into(); }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.page, 2);
        assert!(matches!(s.mode, Mode::Main));
        assert_eq!(s.draft.items[3].as_ref().unwrap().id, "minecraft:stone_pickaxe");
    }

    #[test]
    fn find_page_by_name_and_number() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.activate_sidebar(3);
        if let Mode::Input { value, .. } = &mut s.mode { *value = "tool".into(); }
        s.key("key.keyboard.enter", 0);
        match &s.mode {
            Mode::Find { pages } => assert_eq!(pages, &vec![2]),
            _ => panic!("expected find"),
        }
        s.key("key.keyboard.enter", 0); // first result
        assert_eq!(s.page, 2);
        assert!(matches!(s.mode, Mode::Main));
        // no match
        s.activate_sidebar(3);
        if let Mode::Input { value, .. } = &mut s.mode { *value = "zzz".into(); }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.error.as_deref(), Some("No saved page matches"));
    }

    #[test]
    fn obtain_cursor_gated_and_retains_cursor() {
        let f = files();
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.cursor = Some(stack("minecraft:stone", 5));
        let a = s.activate_sidebar(6);
        assert_eq!(a, ScreenAction::Send("/give @s minecraft:stone 5".into()));
        assert!(s.draft.cursor.is_some());
        let mut surv = ChestScreen::new(f, &snap(Some(GameMode::Survival)));
        surv.draft.cursor = Some(stack("minecraft:stone", 5));
        assert_eq!(surv.activate_sidebar(6), ScreenAction::None);
        assert_eq!(surv.error.as_deref(), Some("Creative mode required to give"));
        // no cursor → error
        let mut none = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        assert_eq!(none.activate_sidebar(6), ScreenAction::None);
        assert_eq!(none.error.as_deref(), Some("Pick up a local item first"));
    }

    #[test]
    fn local_click_persists_page_and_close_returns_cursor() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.goto_page(2);
        let panel = ChestScreen::panel(SIZE);
        let o = ChestScreen::local_origin(panel);
        // pick up slot 3 (stone_pickaxe)
        s.click([o[0] + 3.0 * CELL + 5.0, o[1] + 5.0], SIZE);
        assert!(s.draft.cursor.is_some());
        assert!(Vault::load(f).unwrap().page(2).items.iter().all(|it| it.slot != 3));
        // Close restores the original slot.
        let a = s.key("key.keyboard.escape", 0);
        assert_eq!(a, ScreenAction::Back);
        let v = Vault::load(f).unwrap();
        assert!(v.page(2).items.iter().any(|it| it.slot == 3 && it.stack.id == "minecraft:stone_pickaxe"));
        assert!(v.page(2).items.iter().any(|it| it.stack.id == "minecraft:dirt"));
    }

    #[test]
    fn close_refuses_to_discard_cursor_when_page_full() {
        let f = files();
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.draft.items = vec![Some(stack("minecraft:stone", 64)); 54];
        s.draft.cursor = Some(stack("minecraft:dirt", 1));
        assert_ne!(s.close(), ScreenAction::Back);
        assert_eq!(s.draft.cursor.as_ref().unwrap().id, "minecraft:dirt");
    }

    #[test]
    fn inventory_import_refuses_missing_components_without_changes() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        let before = f.get(VAULT_FILE).unwrap();
        for (right, shift) in [(false, false), (true, false), (false, true), (true, true)] {
            assert_eq!(s.activate_cell(PAGE_SLOTS + 1, right, shift), ScreenAction::None);
            assert_eq!(s.error.as_deref(), Some("Cannot copy inventory: slot positions and item components are unavailable"));
            assert!(s.draft.cursor.is_none());
            assert_eq!(f.get(VAULT_FILE).unwrap(), before);
        }
        assert_eq!(s.activate_cell(PAGE_SLOTS + 2, false, false), ScreenAction::None);
        assert!(s.error.as_deref().unwrap().contains("slot positions"));
        s.draft.cursor = Some(stack("minecraft:stone", 5));
        assert_eq!(s.activate_cell(PAGE_SLOTS + 1, false, false), ScreenAction::None);
        assert!(s.error.as_deref().unwrap().contains("slot positions"));
        assert_eq!(s.draft.cursor.as_ref().unwrap().count, 5);
        assert_eq!(f.get(VAULT_FILE).unwrap(), before);
    }

    #[test]
    fn page_navigation_from_search_and_hotbar_fail_closed() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        s.query = "stone".into();
        s.reload_matches();
        s.activate_sidebar(2);
        assert!(matches!(s.mode, Mode::Input { kind: InputKind::GoTo, .. }));
        s.submit_input(InputKind::GoTo, "2");
        assert_eq!(s.page, 2);
        assert!(s.query.is_empty());
        s.draft.items[0] = Some(stack("minecraft:stone", 1));
        s.sel = 0;
        assert_eq!(s.key("key.keyboard.1", 0), ScreenAction::None);
        assert!(s.error.as_deref().unwrap().contains("hotbar"));
        s.submit_input(InputKind::GoTo, "2147483648");
        assert_eq!(s.page, 2);
    }

    #[test]
    fn stale_revision_refuses_edits() {
        let f = files();
        two_pages(f);
        let mut a = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        let mut b = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        b.draft.items[0] = Some(stack("minecraft:dirt", 1));
        b.edit(|d| d.click(0, false)).unwrap();
        a.draft.items[1] = Some(stack("minecraft:stone", 1));
        let err = a.edit(|d| d.click(1, false)).unwrap_err();
        assert_eq!(err, "Storage changed; try again");
    }

    #[test]
    fn failed_load_refuses_edits() {
        let f = files();
        f.put(VAULT_FILE, b"not a vault".to_vec());
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        assert!(!s.load_ok);
        assert!(s.edit(|d| d.click(0, false)).is_err());
        assert_eq!(f.get(VAULT_FILE).unwrap(), b"not a vault".to_vec());
    }

    #[test]
    fn draw_smoke_all_modes_and_clip_balance() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(Some(GameMode::Creative)));
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [400.0, 300.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Client chest · LOCAL"));
        assert_eq!(d.clip_depth, 0);
        s.search_focus = true;
        for c in "stone".chars() { s.ch(c); }
        let mut d2 = MockDraw::default();
        s.draw(&mut d2, SIZE, [400.0, 300.0], 0);
        assert!(d2.texts.iter().any(|(t, _, _)| t.contains("matches")));
        assert_eq!(d2.clip_depth, 0);
        s.activate_sidebar(5); // clear search
        s.activate_sidebar(3); // find input
        let mut d3 = MockDraw::default();
        s.draw(&mut d3, SIZE, [400.0, 300.0], 0);
        assert_eq!(d3.clip_depth, 0);
        if let Mode::Input { value, .. } = &mut s.mode { *value = "tool".into(); }
        s.key("key.keyboard.enter", 0);
        let mut d4 = MockDraw::default();
        s.draw(&mut d4, SIZE, [400.0, 300.0], 0);
        assert!(d4.texts.iter().any(|(t, _, _)| t == "Matching pages"));
        assert_eq!(d4.clip_depth, 0);
    }
}
