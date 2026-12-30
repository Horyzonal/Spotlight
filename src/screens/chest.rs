//! Client chest — ports ui/ClientChestScreen.kt + ClientChestMenu.kt over the
//! Rust storage::Vault pages: LOCAL 54-slot paged chest, real-inventory COPY
//! sources, live fuzzy search across ALL saved pages (results read-only, click
//! opens the source page). The real inventory is never touched; obtains are
//! server-authoritative `/give` strings (vault.rs helpers reused).
//! Library operations preserve opaque stacks; recovery always previews before
//! restoring an entire snapshot. Legacy recovery copies rather than stripping
//! metadata that the current storage format cannot attach to a page.

use mod_api::{ConfigFiles, DrawContext, GameMode};

use crate::storage::{SlottedStack, StackRef, StoreError, Vault, VaultPage};
use crate::world::{InventorySlot, Snapshot};

use super::vault::{
    creative_gate, draw_grid, grid_hit, inventory_cell, inventory_items, inventory_stack, load_vault,
    page_mut, search_score, stack_give_command,
    Draft, COLS, PAGE_SLOTS,
};
use super::{
    button, button_row, draw_panel, error_line, fit, in_rect, list_panel, panel_rect, screen_bg,
    title, List, Row, ScreenAction, ACCENT, BTN, MUTED, TEXT,
};

const SIDEBAR: [&str; 11] = [
    "Prev", "Next", "Go to page", "Find page", "Rename", "Clear search", "Obtain cursor", "Close",
    "Library / actions", "Revision history", "Recover legacy",
];

#[derive(Clone)]
struct Match {
    page: u32,
    slot: u8,
    stack: StackRef,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InputKind { GoTo, Rename, Find, Create, Move, Duplicate, Obtain }

#[derive(Clone, Copy)]
enum Confirm { Remove, DeletePage, Recover }

fn free_page(v: &Vault) -> u32 {
    let mut numbers: Vec<_> = v.pages.iter().map(|p| p.number).collect();
    numbers.sort_unstable();
    let mut n = 1;
    for number in numbers {
        if number != n { break; }
        n += 1;
    }
    n
}

fn append(page: &mut VaultPage, stack: StackRef) -> Result<u8, StoreError> {
    let slot = (0..PAGE_SLOTS as u8).find(|s| !page.items.iter().any(|it| it.slot == *s))
        .ok_or_else(|| StoreError::Invalid("Collection holds 54 templates".into()))?;
    page.items.push(SlottedStack { slot, stack });
    Ok(slot)
}

#[derive(Clone)]
enum Mode {
    Main,
    Input { kind: InputKind, value: String },
    Find { pages: Vec<u32> },
    Library,
    Confirm(Confirm),
    History(Vec<String>),
    Preview(String, std::rc::Rc<Vault>),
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
    browsing: bool,
    search_focus: bool,
    /// Flattened cell selection: 0..53 chest (or matches), 54..89 player copies.
    sel: usize,
    matches: Vec<Match>,
    match_offset: usize,
    mode: Mode,
    find_list: List,
    pub pending_clipboard: Option<String>,
    pub pending_save_held: bool,
    error: Option<String>,
    notice: String,
}

impl ChestScreen {
    pub fn new(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let (vault, load_ok, error) = load_vault(files);
        let page = vault.cursor_source.map_or(1, |s| s.0);
        let draft = Draft::load(&vault, page);
        ChestScreen {
            files,
            vault,
            load_ok,
            page,
            pending_clipboard: None,
            pending_save_held: false,
            draft,
            drag: None,
            inventory: snap.inventory_slots.clone(),
            in_world: snap.in_world,
            gamemode: snap.gamemode,
            query: String::new(),
            browsing: false,
            search_focus: false,
            sel: 0,
            matches: Vec::new(),
            match_offset: 0,
            mode: Mode::Main,
            find_list: List::new(Vec::new()),
            error,
            notice: "Shift inventory: save template · K: actions · H: history".into(),
        }
    }

    /// The command opens an all-collections browser. The original editable
    /// grid remains available for saved cursors and explicit page selection.
    pub fn templates(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let mut screen = Self::new(files, snap);
        screen.browsing = screen.draft.cursor.is_none() && screen.load_ok;
        if screen.browsing {
            screen.page = screen.vault.pages.iter().map(|p| p.number).min().unwrap_or(1);
            screen.draft = Draft::load(&screen.vault, screen.page);
            screen.reload_matches();
            screen.notice = "Select a template for details · K: library · H: revisions".into();
        }
        screen
    }

    pub fn update_inventory(&mut self, _inv: &[(String, u32)]) {
        self.inventory = None;
    }

    pub fn refresh_world(&mut self, snap: &Snapshot) {
        self.in_world = snap.in_world;
        self.gamemode = snap.gamemode;
        self.update_inventory_slots(&snap.inventory_slots);
    }

    /// Coordinator must refresh this from the same current Snapshot every tick.
    pub fn update_inventory_slots(&mut self, slots: &Option<Vec<InventorySlot>>) {
        self.inventory.clone_from(slots);
    }

    fn searching(&self) -> bool {
        self.browsing || !self.query.trim().is_empty()
    }

    /// Rank across collections with stable numeric page/slot ties.
    fn reload_matches(&mut self) {
        self.matches.clear();
        self.match_offset = 0;
        if !self.searching() {
            return;
        }
        self.sel = 0;
        let blank = self.query.trim().is_empty();
        let mut scored: Vec<(i32, Match)> = Vec::new();
        for p in &self.vault.pages {
            for it in &p.items {
                let score = if blank { Some(0) } else { search_score(&self.query, &it.stack, &p.name) };
                if let Some(sc) = score {
                    scored.push((sc, Match { page: p.number, slot: it.slot, stack: it.stack.clone() }));
                }
            }
        }
        scored.sort_by_key(|(score, m)| (*score, m.page, m.slot));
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
        self.draft.transact(self.files, &mut self.vault, self.page, f)
    }

    fn give_stack(&mut self, raw: &StackRef, notice: &str) -> ScreenAction {
        if let Err(e) = creative_gate(self.in_world, self.gamemode).and_then(|_| self.check_current()) {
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
        self.cancel_drag();
        if self.draft.cursor.is_some() {
            if let Err(e) = self.edit(|d| {
                d.cancel(None);
                Ok(())
            }) {
                self.error = Some(e);
                return false;
            }
        }
        if self.draft.cursor.is_some() {
            self.error = Some("Page full; cursor retained".into());
            return false;
        }
        self.browsing = false;
        self.page = n;
        self.draft = Draft::load(&self.vault, n);
        self.sel = 0;
        true
    }

    fn open_match(&mut self, i: usize) {
        let Some(m) = self.matches.get(self.match_offset + i).cloned() else { return };
        if self.draft.cursor.is_some() { self.error = Some("Place saved cursor before opening a result".into()); return; }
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
        if self.browsing {
            self.sel = idx;
            if self.selected().is_some() { self.library(); }
            return ScreenAction::None;
        }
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
            let result = if shift { self.save_template(raw) } else { self.edit(|d| d.copy(&raw, right)) };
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
                self.browsing = false;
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
            8 => { self.library(); ScreenAction::None }
            9 => { self.history(); ScreenAction::None }
            10 => { self.confirm(Confirm::Recover); ScreenAction::None }
            _ => self.close(),
        }
    }

    /// Back/Close: return the cursor into the page first (never discard).
    fn close(&mut self) -> ScreenAction {
        self.cancel_drag();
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

    fn menu(&mut self, mode: Mode, rows: Vec<Row>) {
        self.cancel_drag();
        self.search_focus = false;
        self.error = None;
        self.mode = mode;
        self.find_list = List::new(rows);
    }

    fn history(&mut self) {
        match Vault::history(self.files) {
            Ok(mut names) => {
                names.reverse();
                let mut rows: Vec<_> = names.iter().map(|n| Row::Buttons(vec![n.clone()])).collect();
                if names.is_empty() { rows.push(Row::Label("No saved revisions".into())); }
                rows.push(Row::Buttons(vec!["Back".into()]));
                self.menu(Mode::History(names), rows);
            }
            Err(e) => self.error = Some(e.to_string()),
        }
    }

    fn preview(&mut self, name: String) {
        match Vault::read_revision(self.files, &name) {
            Ok(v) => {
                let mut rows = vec![
                    Row::Label(format!("Revision {} · {} pages · {} kits · {} archived", v.revision, v.pages.len(), v.kits.len(), v.archive.len())),
                    Row::Label(format!("Local inventory: {} · cursor: {}", v.local_inventory.len(),
                        v.cursor.as_ref().map_or_else(|| "empty".into(), |s| format!("{} ×{}", s.id, s.count)))),
                    Row::Label("Restores the entire vault. Real inventory unchanged.".into()),
                    Row::Buttons(vec!["Cancel".into()]),
                ];
                if !self.load_ok { rows.push(Row::Label("Current vault unreadable; preview only".into())); }
                else if self.draft.cursor.is_some() { rows.push(Row::Label("Place saved cursor before restoring".into())); }
                else { rows.push(Row::Buttons(vec!["Restore as new revision".into()])); }
                rows.extend(v.pages.iter().map(|p| Row::Label(format!("#{} {} · {} items", p.number, p.name, p.items.len()))));
                self.menu(Mode::Preview(name, std::rc::Rc::new(v)), rows);
            }
            Err(e) => self.error = Some(format!("Cannot preview: {e}")),
        }
    }

    fn selected(&self) -> Option<(u32, u8, &StackRef)> {
        if self.sel >= PAGE_SLOTS { return None; }
        if self.searching() {
            let m = self.matches.get(self.match_offset + self.sel)?;
            Some((m.page, m.slot, &m.stack))
        } else {
            Some((self.page, self.sel as u8, self.draft.items[self.sel].as_ref()?))
        }
    }

    fn library(&mut self) {
        let mut rows = Vec::new();
        if let Some((page, slot, s)) = self.selected() {
            rows.push(Row::Label(format!("#{page} slot {} · {} ×{}", slot + 1, s.id, s.count)));
            if !s.components.is_empty() { rows.push(Row::Label(s.components.clone())); }
        }
        for label in ["New collection", "Save held", "Save from inventory", "All collections", "Revision history",
                      "Recover legacy cursor / inventory", "Delete empty collection…", "Copy item ID", "Copy item data",
                      "Move to page…", "Duplicate to page…", "Obtain count…", "Remove template…",
                      "Browse all templates", "Open source page", "Back"] {
            rows.push(Row::Buttons(vec![label.into()]));
        }
        self.menu(Mode::Library, rows);
    }

    fn confirm(&mut self, kind: Confirm) {
        let label = match kind {
            Confirm::Remove => {
                let Some((page, slot, s)) = self.selected() else { self.error = Some("Select a template".into()); return };
                format!("Remove {} ×{} from #{page}, slot {}?", s.id, s.count, slot + 1)
            }
            Confirm::DeletePage => format!("Delete empty collection #{}?", self.page),
            Confirm::Recover => "Copy cursor and local inventory to a new page? Originals kept.".into(),
        };
        self.menu(Mode::Confirm(kind), vec![Row::Label(label), Row::Buttons(vec!["Cancel".into()]), Row::Buttons(vec!["Confirm".into()])]);
    }

    fn refresh(&mut self, page: u32, slot: usize, message: &str) {
        self.browsing = false;
        self.page = page;
        self.draft = Draft::load(&self.vault, page);
        self.query.clear();
        self.reload_matches();
        self.sel = slot;
        self.search_focus = false;
        self.mode = Mode::Main;
        self.notice = message.into();
        self.error = None;
    }

    fn check_current(&mut self) -> Result<(), String> {
        if !self.load_ok { return Err("Vault unreadable; original preserved".into()); }
        let current = Vault::load(self.files).map_err(|e| e.to_string())?;
        if current.pages_revision != self.vault.pages_revision || current.pages != self.vault.pages
            || current.cursor != self.vault.cursor || current.cursor_source != self.vault.cursor_source
            || current.local_inventory != self.vault.local_inventory {
            return Err("Stale selection; reopen chest".into());
        }
        self.vault = current;
        Ok(())
    }

    fn change<T>(&mut self, f: impl FnOnce(&mut Vault) -> Result<T, StoreError>) -> Result<T, String> {
        self.check_current()?;
        self.vault.mutate(self.files, f).map_err(|e| e.to_string())
    }

    fn save_template(&mut self, stack: StackRef) -> Result<(), String> {
        let page = self.page;
        let slot = self.change(|v| {
            let first = v.pages.is_empty();
            let target = page_mut(v, page);
            if first { target.name = "Saved items".into(); }
            if let Some(it) = target.items.iter().find(|it| it.stack == stack) { return Ok(it.slot); }
            append(target, stack)
        })?;
        self.refresh(page, slot as usize, "Template saved · real inventory unchanged");
        Ok(())
    }

    /// Coordinator supplies fresh main-hand SNBT, never a guessed hotbar slot.
    pub fn save_held(&mut self, slot: &InventorySlot) {
        self.pending_save_held = false;
        self.error = inventory_stack(slot).and_then(|s| self.save_template(s.ok_or("Hold an item first")?)).err();
    }

    fn confirmed(&mut self, kind: Confirm) -> Result<(), String> {
        let page = self.page;
        match kind {
            Confirm::Recover => {
                let number = self.change(|v| {
                    let mut items = v.local_inventory.clone();
                    if let Some(stack) = &v.cursor { items.push(SlottedStack { slot: 36, stack: stack.clone() }); }
                    if items.is_empty() { return Err(StoreError::Invalid("No legacy items".into())); }
                    let number = free_page(v);
                    v.pages.push(VaultPage { number, name: format!("Recovery {number}"), items });
                    Ok(number)
                })?;
                // Keep the active draft on its source page; closing must not put
                // the persisted cursor into the recovery page a second time.
                self.refresh(if self.vault.cursor.is_some() { page } else { number }, 0,
                    &format!("Copied legacy items to #{number}; originals preserved"));
            }
            Confirm::DeletePage => {
                self.require_page()?;
                self.change(|v| {
                    let i = v.pages.iter().position(|p| p.number == page && p.items.is_empty())
                        .ok_or_else(|| StoreError::Invalid("Select an empty saved collection".into()))?;
                    if v.cursor_source.is_some_and(|s| s.0 == page) { return Err(StoreError::Invalid("Place cursor first".into())); }
                    v.pages.remove(i);
                    Ok(())
                })?;
                self.refresh(page, 0, "Empty collection deleted");
            }
            Confirm::Remove => self.transfer(None, true)?,
        }
        Ok(())
    }

    fn transfer(&mut self, destination: Option<u32>, remove: bool) -> Result<(), String> {
        let (page, slot, stack) = self.selected().ok_or("Select a template")?;
        let stack = stack.clone();
        self.change(|v| {
            let source = v.pages.iter_mut().find(|p| p.number == page).ok_or_else(|| StoreError::Invalid("Missing page".into()))?;
            let i = source.items.iter().position(|s| s.slot == slot && s.stack == stack)
                .ok_or_else(|| StoreError::Invalid("Stale template".into()))?;
            if remove && destination == Some(page) { return Ok(()); }
            if remove { source.items.remove(i); }
            if let Some(n) = destination {
                let target = v.pages.iter_mut().find(|p| p.number == n).ok_or_else(|| StoreError::Invalid("Unknown destination".into()))?;
                append(target, stack)?;
            }
            Ok(())
        })?;
        self.refresh(self.page, 0, if destination.is_none() { "Template removed" } else if remove { "Template moved" } else { "Template duplicated" });
        Ok(())
    }

    fn choose(&mut self, action: usize) -> Result<ScreenAction, String> {
        self.error = None;
        match self.mode.clone() {
            Mode::Find { pages } => {
                if let Some(&n) = pages.get(action) {
                    if self.goto_page(n) { self.refresh(n, 0, "Opened collection"); }
                } else { self.mode = Mode::Main; }
            }
            Mode::History(names) => match names.get(action) {
                Some(name) => self.preview(name.clone()),
                None => self.mode = Mode::Main,
            },
            Mode::Preview(name, preview) => {
                if action == 0 { self.history(); }
                else if action == 1 && self.load_ok && self.draft.cursor.is_none() {
                    if Vault::read_revision(self.files, &name).map_err(|e| e.to_string())? != *preview {
                        return Err("Revision changed; preview again".into());
                    }
                    self.vault.restore_revision(self.files, &name).map_err(|e| e.to_string())?;
                    let page = self.vault.cursor_source.map_or(self.page, |s| s.0);
                    self.refresh(page, 0, "Vault restored · real inventory unchanged");
                }
            }
            Mode::Confirm(kind) => if action == 1 { self.confirmed(kind)?; } else { self.mode = Mode::Main; },
            Mode::Library => match action {
                0 => self.mode = Mode::Input { kind: InputKind::Create, value: String::new() },
                1 => { self.pending_save_held = true; self.mode = Mode::Main; }
                2 => { self.activate_sidebar(5); self.sel = PAGE_SLOTS; self.mode = Mode::Main; self.notice = "Shift-click an inventory slot to save a copy".into(); }
                3 => return Ok(self.submit_input(InputKind::Find, "")),
                4 => self.history(),
                5 => self.confirm(Confirm::Recover),
                6 => self.confirm(Confirm::DeletePage),
                7..=11 => {
                    let (_, _, s) = self.selected().ok_or("Select a template")?;
                    if action <= 8 {
                        self.pending_clipboard = Some(if action == 7 { s.id.clone() } else {
                            let patch = if s.components.is_empty() { "" } else if s.components.starts_with('{') { ",components:" } else { return Err("Legacy argument text is not a component compound".into()); };
                            format!("{{id:{},count:{}{patch}{}}}", serde_json::to_string(&s.id).unwrap(), s.count, s.components)
                        });
                        self.mode = Mode::Main;
                    } else {
                        let kind = match action { 9 => InputKind::Move, 10 => InputKind::Duplicate, _ => InputKind::Obtain };
                        self.mode = Mode::Input { kind, value: String::new() };
                    }
                }
                12 => self.confirm(Confirm::Remove),
                13 => { self.browsing = true; self.query.clear(); self.reload_matches(); self.mode = Mode::Main; }
                14 => {
                    self.selected().ok_or("Select a template")?;
                    self.mode = Mode::Main;
                    if self.searching() { self.open_match(self.sel); }
                }
                _ => self.mode = Mode::Main,
            },
            _ => ()
        }
        Ok(ScreenAction::None)
    }

    fn choose_action(&mut self, action: usize) -> ScreenAction {
        match self.choose(action) {
            Ok(a) => a,
            Err(e) => { self.error = Some(e); ScreenAction::None }
        }
    }

    fn submit_input(&mut self, kind: InputKind, value: &str) -> ScreenAction {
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
            InputKind::Rename | InputKind::Create => {
                let name = value.trim();
                if crate::storage::text(value, "Page name", 128).is_err() || value.chars().any(|c| matches!(c,
                    '\u{ad}' | '\u{61c}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{feff}')) {
                    self.error = Some("Page name must be 1..128 characters without controls".into());
                    return ScreenAction::None;
                }
                let create = kind == InputKind::Create;
                if create && self.draft.cursor.is_some() { self.error = Some("Place cursor first".into()); return ScreenAction::None; }
                let page = if create { free_page(&self.vault) } else { self.page };
                match self.change(|v| { page_mut(v, page).name = name.into(); Ok(()) }) {
                    Ok(()) => self.refresh(page, 0, if create { "Collection created" } else { "Page renamed" }),
                    Err(e) => self.error = Some(e),
                }
            }
            InputKind::Move | InputKind::Duplicate => {
                self.error = value.trim().parse::<u32>().map_err(|_| "Invalid destination".to_string())
                    .and_then(|n| self.transfer(Some(n), kind == InputKind::Move)).err();
            }
            InputKind::Obtain => {
                if let Some((_, _, stack)) = self.selected() && let Ok(count) = value.trim().parse::<i32>() {
                    let mut copy = stack.clone();
                    if let Err(e) = stack_give_command(&copy) { self.error = Some(e); return ScreenAction::None; }
                    copy.count = count;
                    let action = self.give_stack(&copy, "Creative copy requested; original unchanged");
                    if self.error.is_none() { self.mode = Mode::Main; }
                    return action;
                }
                self.error = Some("Enter a valid count".into());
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
                    return ScreenAction::None;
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
        ScreenAction::None
    }

    fn move_sel(&mut self, key: &str) {
        if !self.searching() && key == "key.keyboard.down" && (PAGE_SLOTS - COLS..PAGE_SLOTS).contains(&self.sel) {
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
        [panel[0] + 196.0, panel[1] + 50.0 + i as f32 * 20.0, (panel[2] - 204.0).max(1.0), 18.0]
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
        if self.drag.take().is_some() && key == "key.keyboard.escape" { return ScreenAction::None; }
        let ctrl = modifiers & 2 != 0;
        let shift = modifiers & 1 != 0;
        match self.mode.clone() {
            Mode::Main => {
                if modifiers & (2 | 8) != 0 && modifiers & (1 | 4) == 0 {
                    match key {
                        "key.keyboard.f" => { self.search_focus = true; return ScreenAction::None; }
                        "key.keyboard.k" => { self.library(); return ScreenAction::None; }
                        "key.keyboard.n" => { self.mode = Mode::Input { kind: InputKind::Create, value: String::new() }; return ScreenAction::None; }
                        "key.keyboard.s" => { self.pending_save_held = true; return ScreenAction::None; }
                        "key.keyboard.i" => { self.activate_sidebar(5); self.sel = PAGE_SLOTS; return ScreenAction::None; }
                        _ => ()
                    }
                }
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
                        "key.keyboard.down" | "key.keyboard.up" => self.search_focus = false,
                        "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                            self.search_focus = false;
                            if self.browsing && self.selected().is_some() { self.library(); }
                        }
                        _ => {}
                    }
                    return ScreenAction::None;
                }
                match key {
                    "key.keyboard.h" => self.activate_sidebar(9),
                    "key.keyboard.k" => self.activate_sidebar(8),
                    "key.keyboard.delete" if modifiers == 0 => { self.confirm(Confirm::Remove); ScreenAction::None }
                    "key.keyboard.page.up" => self.activate_sidebar(0),
                    "key.keyboard.page.down" => self.activate_sidebar(1),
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
                    "key.keyboard.enter" | "key.keyboard.keypad.enter" => return self.submit_input(kind, &value),
                    _ => {}
                }
                ScreenAction::None
            }
            _ => {
                if key == "key.keyboard.escape" {
                    if matches!(self.mode, Mode::Preview(..)) { self.history(); } else { self.mode = Mode::Main; }
                    return ScreenAction::None;
                }
                if let Some(action) = self.find_list.key(key) { return self.choose_action(action); }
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
            if self.search_focus && self.query.encode_utf16().count() + c.len_utf16() <= 200 {
                self.query.push(c);
                self.reload_matches();
            }
            return;
        }
        if let Mode::Input { kind, value } = &mut self.mode {
            let cap = if matches!(kind, InputKind::Rename | InputKind::Create) { 128 } else { 200 };
            if value.encode_utf16().count() + c.len_utf16() <= cap {
                value.push(c);
            }
        }
    }

    /// Capture a placement press. If false, dispatch the press through click_with_button.
    pub fn begin_drag(&mut self, mouse: [f32; 2], size: [f32; 2], right: bool, shift: bool) -> bool {
        self.cancel_drag();
        if shift || self.searching() || !matches!(self.mode, Mode::Main) { return false; }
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
        self.search_focus = false;
        self.sel = slot;
        self.drag = Some((right, vec![slot]));
        true
    }

    /// Record local slots crossed while the captured button remains down.
    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        if let Some(slot) = grid_hit(mouse, Self::local_origin(Self::panel(size)), PAGE_SLOTS) {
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
                    self.sel = slot;
                    if self.searching() && right { self.library(); return ScreenAction::None; }
                    return self.activate_cell(slot, right, shift);
                }
                if !self.searching() {
                    if let Some(i) = grid_hit(mouse, Self::inv_origin(panel), 36) {
                        self.sel = PAGE_SLOTS + i;
                        return self.activate_cell(self.sel, right, shift);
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
                            return self.submit_input(kind, &value);
                        } else {
                            self.mode = Mode::Main;
                        }
                        return ScreenAction::None;
                    }
                }
                ScreenAction::None
            }
            _ => {
                let panel = list_panel(size, &self.find_list, 360.0);
                if let Some(action) = self.find_list.click(mouse, panel) { return self.choose_action(action); }
                ScreenAction::None
            }
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        self.cancel_drag();
        if !matches!(self.mode, Mode::Main | Mode::Input { .. }) {
            self.find_list.scroll(delta);
            return;
        }
        if matches!(self.mode, Mode::Main) {
            if self.browsing && delta != 0.0 { self.activate_sidebar(usize::from(delta < 0.0)); return; }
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
                    InputKind::Create => "New collection",
                    InputKind::Move => "Move to existing page number",
                    InputKind::Duplicate => "Duplicate to existing page number",
                    InputKind::Obtain => "Creative copy count",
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
            mode => {
                let panel = list_panel(size, &self.find_list, 360.0);
                draw_panel(d, panel);
                title(d, panel, match mode {
                    Mode::History(_) => "Vault revisions · newest first",
                    Mode::Preview(..) => "Review saved revision",
                    Mode::Library => "Library / selected template",
                    Mode::Confirm(_) => "Confirm library change",
                    _ => "Matching pages",
                });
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
        title(d, panel, if self.browsing { "Client chest · all templates" } else { "Client chest · LOCAL" });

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
            format!("{} matches · {}/{}", self.matches.len(), self.match_offset / PAGE_SLOTS + 1, pages.max(1))
        } else {
            format!("Page {} · {}", self.page, self.vault.page(self.page).name)
        };
        d.text(&fit(d, &label, 176.0), [panel[0] + 196.0, panel[1] + 30.0], MUTED, false);

        let items = if self.searching() { self.match_items() } else { self.draft.items.clone() };
        let sel = if self.sel < PAGE_SLOTS { Some(self.sel) } else { None };
        draw_grid(d, Self::local_origin(panel), &items, sel, mouse, &[]);

        if !self.searching() {
            d.text("Shift: save inventory copy", [panel[0] + 8.0, panel[1] + 176.0], MUTED, false);
            let inv = self.player_items();
            let inv_sel = if self.sel >= PAGE_SLOTS { Some(self.sel - PAGE_SLOTS) } else { None };
            draw_grid(d, Self::inv_origin(panel), &inv, inv_sel, mouse, &[]);
        }

        for (i, label) in SIDEBAR.iter().enumerate() {
            let label = if self.browsing && i == 5 { "Edit page" } else { label };
            button(d, Self::sidebar_button(panel, i), label, mouse, false, true);
        }

        let hover = grid_hit(mouse, Self::local_origin(panel), PAGE_SLOTS).and_then(|s| {
            if self.searching() {
                self.matches.get(self.match_offset + s).map(|m| format!("page {} slot {}: {} ×{}", m.page, m.slot + 1, m.stack.id, m.stack.count))
            } else {
                self.draft.items[s].as_ref().map(|st| format!("{} ×{}{}", st.id, st.count, if st.components.is_empty() { "" } else { " · components" }))
            }
        });
        let status = hover.or_else(|| self.selected().map(|(p, slot, s)| format!("#{p} · slot {} · {} ×{}", slot + 1, s.id, s.count)))
            .unwrap_or_else(|| self.notice.clone());
        d.text(&fit(d, &status, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 280.0], TEXT, false);
        let hint = if self.browsing {
            "Enter: details · K: library · Ctrl/Cmd+I: save inventory copy"
        } else if self.searching() {
            "Results read-only · click opens source page · Clear search to edit"
        } else {
            "K: actions · H: recovery · Shift: give / save · Tab: search"
        };
        d.text(&fit(d, hint, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 296.0], MUTED, false);
        if let Some(s) = &self.draft.cursor {
            let label = format!("Saved cursor: {} ×{}", s.id, s.count);
            d.text(&fit(d, &label, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 312.0], ACCENT, false);
        }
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
    fn legacy_path_browse_and_pickup_drag_survive_background_capture() {
        let f = files();
        let mut w = crate::storage::StorageWriter::new();
        w.utf("spotlight.vault.1").unwrap();
        w.i32(1);
        w.i64(8);
        w.i32(1);
        w.i32(3);
        w.utf("Legacy").unwrap();
        w.i32(1);
        w.i32(0);
        w.utf("minecraft:stone").unwrap();
        w.i32(4);
        w.utf("{custom:42}").unwrap();
        w.i32(0);
        let old = w.finish();
        f.put("item-storage/vault.dat", old.clone());
        f.put("item-storage/vault.nbt", vec![31, 139, 8]);
        let mut s = ChestScreen::templates(f, &snap(Some(GameMode::Creative)));
        assert!(s.browsing);
        s.key("key.keyboard.enter", 0);
        assert!(matches!(s.mode, Mode::Library));
        assert_eq!(f.get(VAULT_FILE), Some(old));
        s.choose_action(14);
        assert_eq!(s.page, 3);
        let a = ChestScreen::local_origin(ChestScreen::panel(SIZE));
        let b = [a[0] + CELL, a[1]];
        assert!(s.begin_drag(a, SIZE, false, false));
        let mut external = Vault::load(f).unwrap();
        assert_eq!(external.cursor_source, Some((3, 0)));
        external.archive.push(external.cursor.clone().unwrap());
        external.save(f).unwrap();
        s.drag(b, SIZE);
        assert!(s.end_drag(b, SIZE, false));
        let after = Vault::load(f).unwrap();
        assert_eq!(after.archive, external.archive);
        assert_eq!(after.page(3).items[0].slot, 1);
        assert_eq!(after.page(3).items[0].stack.components, "{custom:42}");
        assert_eq!(after.cursor, None);
        assert_eq!(f.get("item-storage/vault.nbt"), Some(vec![31, 139, 8]));
        s.refresh_world(&snap(Some(GameMode::Survival)));
        assert_eq!(s.activate_cell(1, false, true), ScreenAction::None);
    }

    #[test]
    fn revision_replaced_after_preview_cannot_be_restored() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(None));
        s.submit_input(InputKind::Rename, "New name");
        let history = Vault::history(f).unwrap();
        s.preview(history[0].clone());
        let other = files();
        let mut v = Vault::default();
        v.archive.push(stack("stone", 1));
        v.save(other).unwrap();
        f.put(&format!("item-storage/{}", history[0]), other.get(VAULT_FILE).unwrap());
        s.choose_action(1);
        assert!(s.error.as_deref().unwrap().contains("changed"));
        assert_eq!(Vault::load(f).unwrap().page(1).name, "New name");
    }

    #[test]
    fn forced_reopen_and_cancelled_drag_preserve_cursor_until_placement() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(None));
        s.goto_page(2);
        s.activate_cell(5, true, false);
        let before = Vault::load(f).unwrap();
        assert_eq!(before.cursor_source, Some((2, 5)));
        assert_eq!(before.cursor, Some(stack("minecraft:dirt", 1)));
        let a = ChestScreen::local_origin(ChestScreen::panel(SIZE));
        let b = [a[0] + CELL, a[1]];
        assert!(s.begin_drag(a, SIZE, true, false));
        s.drag(b, SIZE);
        drop(s);
        let mut s = ChestScreen::new(f, &snap(None));
        assert_eq!(s.page, 2);
        assert_eq!(s.draft.source, Some(5));
        assert!(s.begin_drag(a, SIZE, true, false));
        s.drag(b, SIZE);
        assert!(s.end_drag([0.0, 0.0], SIZE, true));
        assert_eq!(Vault::load(f).unwrap(), before);
        assert!(s.begin_drag(a, SIZE, true, false));
        s.drag(b, SIZE);
        s.key("key.keyboard.escape", 0);
        assert!(!s.end_drag(b, SIZE, true));
        assert!(s.edit(|d| { d.click(1, false)?; Err("cancel".into()) }).is_err());
        assert_eq!(s.draft.cursor, before.cursor);
        assert_eq!(s.draft.to_slotted(), before.page(2).items);
        s.activate_cell(1, false, false);
        let after = Vault::load(f).unwrap();
        assert_eq!(after.page(2).items.iter().find(|i| i.slot == 1).unwrap().stack, before.cursor.unwrap());
        assert_eq!((after.cursor, after.cursor_source), (None, None));
    }

    #[test]
    fn revision_preview_cancel_restore_and_corrupt_current_read_only() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(None));
        s.submit_input(InputKind::Rename, "Changed");
        let before = Vault::load(f).unwrap();
        s.key("key.keyboard.h", 0);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert!(matches!(s.mode, Mode::Preview(..)));
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0.0; 2], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t.contains("Stones")));
        assert_eq!(d.clip_depth, 0);
        s.key("key.keyboard.enter", 0); // Cancel is the default.
        assert_eq!(Vault::load(f).unwrap(), before);
        s.choose_action(1);
        s.choose_action(1);
        assert_eq!(s.vault.page(1).name, "Stones");
        assert!(s.vault.revision > before.revision);
        assert!(s.vault.pages_revision > before.pages_revision);
        s.activate_cell(0, false, false);
        s.history();
        s.choose_action(1);
        assert_eq!(s.find_list.actions(), 1);
        s.choose_action(1);
        assert!(Vault::load(f).unwrap().cursor.is_some());
        f.put(VAULT_FILE, b"corrupt".to_vec());
        let mut s = ChestScreen::new(f, &snap(None));
        s.history();
        s.choose_action(0);
        assert!(matches!(s.mode, Mode::Preview(..)));
        assert_eq!(s.find_list.actions(), 1);
        s.choose_action(1);
        assert_eq!(f.get(VAULT_FILE).unwrap(), b"corrupt");
    }

    #[test]
    fn missing_current_restores_cursor_and_legacy_recovery_preserves_metadata() {
        let f = files();
        let mut v = Vault { cursor: Some(stack("dirt", 2)), cursor_source: Some((7, 3)),
            local_inventory: vec![slotted(32, "mod:opaque", 4)], ..Vault::default() };
        v.local_inventory[0].stack.components = "{custom:{x:42}}".into();
        v.save(f).unwrap();
        f.delete(&mod_api::ConfigPath::new(VAULT_FILE).unwrap()).unwrap();
        let mut s = ChestScreen::new(f, &snap(None));
        s.history();
        s.choose_action(0);
        s.choose_action(1);
        assert_eq!(s.page, 7);
        assert_eq!(s.draft.cursor, v.cursor);
        s.activate_sidebar(10);
        s.choose_action(1);
        let after = Vault::load(f).unwrap();
        assert_eq!(after.page(1).items[0], v.local_inventory[0]);
        assert_eq!(after.page(1).items[1].stack, v.cursor.clone().unwrap());
        assert_eq!(after.local_inventory, v.local_inventory);
        assert_eq!(after.cursor_source, v.cursor_source);
        assert_eq!(s.page, 7);
    }

    #[test]
    fn library_exact_save_transfer_search_and_stale_removal() {
        let f = files();
        two_pages(f);
        let mut s = ChestScreen::new(f, &snap(None));
        let raw = InventorySlot::Serialized(r#"{id:"minecraft:stone",count:2,components:{label:iridescent}}"#.into());
        s.save_held(&raw);
        let rev = s.vault.revision;
        s.save_held(&raw);
        assert_eq!(s.vault.revision, rev);
        assert_eq!(s.sel, 1);
        s.submit_input(InputKind::Duplicate, "2");
        s.query = "tools iridescent".into();
        s.reload_matches();
        assert_eq!(s.matches.len(), 1);
        s.library();
        s.choose_action(8);
        assert_eq!(s.pending_clipboard.take(), Some(match raw { InventorySlot::Serialized(s) => s, _ => unreachable!() }));
        let before = s.vault.clone();
        s.submit_input(InputKind::Move, "42");
        assert!(s.error.is_some());
        assert_eq!(Vault::load(f).unwrap(), before);
        s.key("key.keyboard.delete", 0);
        let mut other = ChestScreen::new(f, &snap(None));
        other.submit_input(InputKind::Rename, "Edited");
        s.choose_action(1);
        assert!(s.error.as_deref().unwrap().contains("Stale"));
        assert_eq!(Vault::load(f).unwrap().page(2), before.page(2));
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
        let mut v = Vault { cursor: Some(stack("minecraft:stone", 4)), ..Vault::default() };
        v.save(f).unwrap();
        let mut s = ChestScreen::new(f, &snap(None));
        let mut other = ChestScreen::new(f, &snap(None));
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
