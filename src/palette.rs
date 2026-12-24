//! Command palette: query state, keyboard/mouse navigation, and drawing.
//! Pure state + layout; the coordinator routes hooks and acts on [`Action`].

use std::sync::Arc;
use std::time::{Duration, Instant};
use crate::{commands, search_worker::{self, SearchWorker}, palette_model::{CommandHistory, HistoryNavigation, Shortcut}, storage::Preferences};

/// Max rows drawn at once; also the page-up/page-down step.
pub const VISIBLE: usize = 9;
const ROWS_TOP: f32 = 80.0;
const FOOTER_H: f32 = 40.0;

// Presentation order only: catalog indices are also used for dispatch.
const HOME: &[(&str, &str, &str)] = &[
    ("settings", "Settings", "Configure Spotlight"),
    ("join_server", "Join server", "Saved server browsing unavailable in Horizon"),
    ("about", "About Spotlight", "Made by Horyzon · website, source and mod homepage"),
    ("themes", "Themes", "Change, edit or create themes: Default and four Catppuccin presets"),
    ("shutdown", "Shutdown Minecraft", "Client shutdown unavailable in Horizon"),
    ("custom_commands", "Custom command bundles", "Enable, reload or remove custom command bundles"),
    ("minecraft_settings", "Minecraft settings", "Enter to choose"),
    ("sound_manager", "Sounds", "Manage playing sounds: stop instance or manually play"),
    ("music_player", "Music player", "Search loaded Minecraft music and loop selected track client-side"),
];

fn catalog_order() -> Vec<usize> {
    let mut order: Vec<_> = (0..commands::catalog().len()).collect();
    order.sort_by_key(|&i| HOME.iter().position(|entry| entry.0 == commands::catalog()[i].name).unwrap_or(HOME.len()));
    order
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Action {
    None,
    Close,
    /// Catalog index (not a row index) to run through `commands::execute`.
    Execute(usize),
    Send(String),
    ItemCommand { index: usize, item: String, quantity: u32 },
    Favorite,
    CopyCalculation(String),
    OpenMacros,
    OpenLocations,
    OpenSelector,
}

pub struct Palette {
    pub query: String,
    cursor: usize,
    anchor: usize,
    edit_query: String,
    input_positions: Vec<(usize, f32)>,
    input_size: [f32; 2],
    pub selected: usize,
    pub scroll: usize,
    visible: usize,
    /// Catalog indices, best match first. Empty while the query is a `/` passthrough.
    pub results: Vec<usize>,
    pub custom: Vec<crate::custom_commands::CustomCommand>,
    pub grid_mode: bool,
    pub theme: crate::themes::Theme,
    unavailable: Vec<Option<String>>,
    suggestions: Vec<String>,
    items: Vec<PaletteItem>,
    stage: Stage,
    preferences: Option<Preferences>,
    history: CommandHistory,
    navigation: HistoryNavigation,
    submission: Option<String>,
    worker: SearchWorker,
    snapshot: Option<(Vec<search_worker::Entry>, Vec<String>, Vec<String>, Arc<search_worker::Index>)>,
    search_started: Option<Instant>,
    calculation: Option<crate::calculator::Calculation>,
    copy_message: Option<String>,
}

struct PaletteItem { key: Option<mod_api::ItemKey>, id: String, name: String }

#[derive(Clone)]
enum Stage {
    Root,
    Items(usize),
    Actions(usize),
    Quantity(usize, usize),
}

// Layout: shared by `click` and `draw`, pure so tests can check the math.

struct Layout {
    panel: [f32; 4],
    rows: usize,
    stride: f32,
}

impl Layout {
    fn tab(&self, i: usize) -> [f32; 4] {
        let [x, y, w, _] = self.panel;
        let width = ((w - 28.0) / 3.0).floor().max(1.0);
        [x + 10.0 + i as f32 * (width + 4.0), y + 54.0, width, 20.0]
    }

    fn cell(&self, i: usize, columns: usize) -> [f32; 4] {
        let [x, y, w, _] = self.panel;
        let width = ((w - 18.0) / columns as f32).floor().max(7.0) - 6.0;
        [x + 10.0 + (i % columns) as f32 * (width + 6.0),
         y + ROWS_TOP + (i / columns) as f32 * self.stride, width, self.stride - 2.0]
    }

    fn music(&self) -> [f32; 4] {
        let [x, y, w, h] = self.panel;
        let width = if w >= 264.0 { (w / 3.0).floor().min(180.0) } else { (w - 25.0).clamp(0.0, 32.0) };
        [x + w - 12.0 - width, y + h - FOOTER_H, width, 20.0]
    }
}

fn outline(d: &mut dyn mod_api::DrawContext, [x,y,w,h]: [f32; 4], color: u32) {
    d.fill([x,y,w,1.0], color);
    d.fill([x,y+h-1.0,w,1.0], color);
    d.fill([x,y,1.0,h], color);
    d.fill([x+w-1.0,y,1.0,h], color);
}

pub fn in_rect(p: [f32; 2], r: [f32; 4]) -> bool {
    p[0] >= r[0] && p[0] < r[0] + r[2] && p[1] >= r[1] && p[1] < r[1] + r[3]
}

impl Palette {
    pub fn new() -> Self {
        Palette {
            query: String::new(),
            cursor: 0,
            anchor: 0,
            edit_query: String::new(),
            input_positions: Vec::new(),
            input_size: [0.0; 2],
            selected: 0,
            scroll: 0,
            visible: VISIBLE,
            results: catalog_order(),
            custom: Vec::new(),
            grid_mode: false,
            theme: crate::themes::Theme::default(),
            unavailable: Vec::new(),
            suggestions: Vec::new(),
            items: Vec::new(),
            stage: Stage::Root,
            preferences: None,
            history: CommandHistory::default(),
            navigation: HistoryNavigation::default(),
            submission: None,
            worker: SearchWorker::new(Duration::from_millis(2)),
            snapshot: None,
            search_started: None,
            calculation: None,
            copy_message: None,
        }
    }

    pub fn reset(&mut self) {
        self.cancel_search();
        self.query.clear();
        self.stage = Stage::Root;
        self.navigation = HistoryNavigation::default();
        self.submission = None;
        self.selected = 0;
        self.scroll = 0;
        self.refresh();
    }

    pub fn load_preferences(&mut self, files: &dyn mod_api::ConfigFiles) -> Result<(), crate::storage::StoreError> {
        self.preferences = None;
        self.preferences = Some(Preferences::load(files)?);
        self.refresh();
        Ok(())
    }

    fn entry_id(&self, idx: usize) -> Option<String> {
        if let Some(def) = commands::catalog().get(idx) { return Some(format!("spotlight:{}", def.name)); }
        let idx = idx.checked_sub(commands::catalog().len())?;
        if let Some(def) = self.custom.get(idx) { return Some(format!("server:{}", def.name)); }
        self.items.get(idx.checked_sub(self.custom.len())?).map(|item| format!("item:{}", item.id))
    }

    pub fn toggle_favorite(&mut self, files: &dyn mod_api::ConfigFiles) -> Result<(), String> {
        if self.passthrough() { return Ok(()); }
        let Some(id) = self.results.get(self.selected).and_then(|&idx| self.entry_id(idx)) else { return Ok(()) };
        let mut prefs = self.preferences.clone().ok_or("Preferences unavailable")?;
        prefs.toggle_favorite(&id).map_err(|e| e.to_string())?;
        prefs.save(files).map_err(|e| e.to_string())?;
        self.preferences = Some(prefs);
        self.refresh();
        self.selected = self.results.iter().position(|&idx| self.entry_id(idx).as_deref() == Some(&id)).unwrap_or(0);
        self.clamp_view();
        Ok(())
    }

    pub fn record_success(&mut self, files: &dyn mod_api::ConfigFiles, index: Option<usize>, item: Option<&str>) -> Result<(), String> {
        let submission = if index.is_some() { self.submission.take() } else { self.submission = None; None };
        self.history.record(submission.as_deref().unwrap_or(&self.query));
        let Some(index) = index else { return Ok(()) };
        let Some(id) = self.entry_id(index) else { return Ok(()) };
        let mut prefs = self.preferences.clone().ok_or("Preferences unavailable")?;
        if let Some(item) = item { prefs.record_recent(&format!("item:{item}")).map_err(|e| e.to_string())?; }
        prefs.record_recent(&id).map_err(|e| e.to_string())?;
        prefs.save(files).map_err(|e| e.to_string())?;
        self.preferences = Some(prefs);
        Ok(())
    }

    pub fn load_items(&mut self, host: &dyn mod_api::ClientHost) {
        self.items = host.item_keys().into_iter().filter_map(|key| {
            let id = key.id(host);
            if id == "minecraft:air" { return None; }
            let name = host.hover_name(&mod_api::ItemStack::of(key));
            let name = if name.is_empty() { id.clone() } else { name };
            Some(PaletteItem { key: Some(key), id, name })
        }).collect();
        self.refresh();
    }

    pub fn refresh(&mut self) {
        self.calculation = if matches!(self.stage, Stage::Root) { crate::calculator::evaluate(&self.query) } else { None };
        self.copy_message = None;
        self.suggestions = if matches!(self.stage, Stage::Root) { slash_suggestions(&self.query) } else { Vec::new() };
        self.selected = 0;
        self.scroll = 0;
        if matches!(self.stage, Stage::Root) && self.query.starts_with('/') {
            self.cancel_search();
            self.results.clear();
        } else if matches!(self.stage, Stage::Quantity(_, _)) {
            self.cancel_search();
            self.results.clear();
        } else {
            let base = commands::catalog().len() + self.custom.len();
            let mut fields: Vec<(usize, Vec<&str>)> = Vec::new();
            if matches!(self.stage, Stage::Root | Stage::Actions(_)) {
                for i in catalog_order() {
                    let c = &commands::catalog()[i];
                    if matches!(self.stage, Stage::Root) || matches!(c.input, commands::Input::Item | commands::Input::ItemQuantity) {
                        let mut terms = vec![c.name, c.description];
                        if let Some((_, title, _)) = HOME.iter().find(|entry| entry.0 == c.name) { terms.push(title); }
                        fields.push((i, terms));
                    }
                }
            }
            if matches!(self.stage, Stage::Root) {
                fields.extend(self.custom.iter().enumerate().map(|(i, c)| {
                    let mut fields = vec![c.name.as_str(), c.description.as_str()];
                    fields.extend(c.aliases.iter().map(String::as_str));
                    (commands::catalog().len() + i, fields)
                }));
            }
            if matches!(self.stage, Stage::Root | Stage::Items(_)) {
                fields.extend(self.items.iter().enumerate().map(|(i, item)| (base + i, vec![item.name.as_str(), item.id.as_str()])));
            }
            let entries: Vec<_> = fields.iter().map(|(idx, fields)| search_worker::Entry {
                value: *idx, id: self.entry_id(*idx).unwrap_or_default(),
                fields: fields.iter().map(|field| (*field).to_owned()).collect(),
            }).collect();
            let favorites: Vec<_> = self.preferences.iter().flat_map(|p| p.favorites.iter().cloned()).collect();
            let recent: Vec<_> = self.preferences.iter().flat_map(|p| p.recent.iter().cloned()).collect();
            if !self.snapshot.as_ref().is_some_and(|(e, f, r, _)| *e == entries && *f == favorites && *r == recent) {
                let index = Arc::new(search_worker::Index::new(entries.clone(), favorites.clone(), recent.clone()));
                self.snapshot = Some((entries, favorites, recent, index));
            }
            let index = self.snapshot.as_ref().unwrap().3.clone();
            self.results.clear();
            self.search_started = Some(Instant::now());
            if let Some(result) = self.worker.submit(index, self.query.clone(), usize::MAX) {
                self.apply_search(result);
            }
        }
        self.clamp_view();
    }

    pub fn cancel_search(&mut self) {
        self.worker.cancel();
        self.search_started = None;
    }

    fn apply_search(&mut self, result: search_worker::SearchResult) {
        self.results = result.matches.into_iter().map(|(index, _)| index).collect();
        if self.calculation.is_some() { self.results.push(usize::MAX); }
        self.search_started = None;
        self.clamp_view();
    }

    pub fn is_root(&self) -> bool { matches!(self.stage, Stage::Root) }

    pub fn poll_search(&mut self) {
        if let Some(result) = self.worker.poll() { self.apply_search(result); }
    }

    fn searching_at(&self, now: Instant) -> bool {
        self.search_started.is_some_and(|start| now.saturating_duration_since(start) >= Duration::from_millis(150))
    }

    fn passthrough(&self) -> bool { matches!(self.stage, Stage::Root) && self.query.starts_with('/') }

    /// Rows actually drawn: the passthrough row, a "No matches" row, or up to VISIBLE results.
    pub fn rows_shown(&self) -> usize {
        if self.passthrough() {
            self.suggestions.len().max(1).min(self.visible)
        } else if self.results.is_empty() {
            1
        } else {
            self.results.len().div_ceil(self.columns()).min(self.visible)
        }
    }

    fn columns(&self) -> usize { if self.grid_mode && !self.passthrough() && !self.results.is_empty() { 3 } else { 1 } }

    fn layout(&self, [width, height]: [f32; 2]) -> Layout {
        use crate::themes::ThemeMetric::*;
        let w = (self.theme.metric(PaletteWidth) as f32).min((width - 16.0).max(1.0));
        let stride = self.theme.metric(if height < 240.0 { CompactRowHeight } else { RowHeight }) as f32;
        let rows = (((height - 90.0 - FOOTER_H) / stride) as usize).clamp(1, VISIBLE);
        let h = (86.0 + rows as f32 * stride + FOOTER_H).min(height);
        Layout { panel: [((width-w)/2.0).floor(), ((height-h)/2.0).floor(), w, h], rows, stride }
    }

    pub fn music_hit(&self, mouse: [f32; 2], size: [f32; 2]) -> bool {
        in_rect(mouse, self.layout(size).music())
    }

    pub fn update_access(&mut self, snap: &crate::world::Snapshot) {
        self.unavailable = commands::catalog().iter().map(|def| commands::unavailable_reason(def, snap))
            .chain(self.custom.iter().map(|cmd| {
                let access = crate::permissions::Access { menu_safe: cmd.menu_safe, min_permission: cmd.permission, gamemode: None };
                let ctx = crate::permissions::Ctx { in_menu: !snap.in_world, permission_granted: crate::permissions::permission_granted(cmd.permission, snap.permission_level), gamemode: snap.gamemode };
                crate::permissions::access_reason(access, &ctx).or_else(||
                    (!crate::permissions::permission_granted(cmd.permission, snap.permission_level)).then(|| format!("Requires permission level {}", cmd.permission)))
            })).collect();
    }

    fn unavailable_reason(&self, idx: usize) -> Option<&str> {
        self.unavailable.get(idx).and_then(Option::as_deref)
    }

    fn activate(&mut self, idx: usize) -> Action {
        if self.unavailable_reason(idx).is_some() && matches!(self.stage, Stage::Root | Stage::Actions(_)) { return Action::None; }
        if idx == usize::MAX {
            return self.calculation.as_ref().map_or(Action::None, |value| Action::CopyCalculation(value.display.clone()));
        }
        if matches!(self.stage, Stage::Root) { self.submission = Some(self.query.clone()); }
        let base = commands::catalog().len() + self.custom.len();
        if idx >= base {
            let item = idx - base;
            if item >= self.items.len() { return Action::None; }
            match self.stage {
                Stage::Items(command) => return self.choose_command(command, item),
                Stage::Root => self.stage = Stage::Actions(item),
                _ => return Action::None,
            }
        } else if let Stage::Actions(item) = self.stage {
            return self.choose_command(idx, item);
        } else if let Some(def) = commands::catalog().get(idx) {
            if matches!(def.input, commands::Input::Item | commands::Input::ItemQuantity) {
                self.stage = Stage::Items(idx);
            } else { return Action::Execute(idx); }
        } else { return Action::Execute(idx); }
        self.query.clear();
        self.refresh();
        Action::None
    }

    fn choose_command(&mut self, index: usize, item: usize) -> Action {
        if commands::catalog()[index].input == commands::Input::ItemQuantity {
            self.stage = Stage::Quantity(index, item);
            self.query.clear();
            self.refresh();
            Action::None
        } else {
            Action::ItemCommand { index, item: self.items[item].id.clone(), quantity: 1 }
        }
    }

    fn sync_edit(&mut self) {
        if self.query != self.edit_query {
            self.input_positions.clear();
            self.cursor = self.query.len();
            self.anchor = self.cursor;
            self.edit_query.clone_from(&self.query);
        }
    }

    fn edited(&mut self) {
        self.input_positions.clear();
        self.edit_query.clone_from(&self.query);
        self.navigation.edited();
        self.refresh();
    }

    fn selection(&self) -> std::ops::Range<usize> {
        self.cursor.min(self.anchor)..self.cursor.max(self.anchor)
    }

    fn word_edge(&self, right: bool) -> usize {
        let mut pos = self.cursor;
        if right {
            while let Some(c) = self.query[pos..].chars().next() {
                if c != ' ' { break; }
                pos += c.len_utf8();
            }
            while let Some(c) = self.query[pos..].chars().next() {
                if c == ' ' { break; }
                pos += c.len_utf8();
            }
        } else {
            while let Some(c) = self.query[..pos].chars().next_back() {
                if c != ' ' { break; }
                pos -= c.len_utf8();
            }
            while let Some(c) = self.query[..pos].chars().next_back() {
                if c == ' ' { break; }
                pos -= c.len_utf8();
            }
        }
        pos
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> Action {
        self.sync_edit();
        let name = key.strip_prefix("key.keyboard.").unwrap_or(key).to_ascii_uppercase();
        let primary = modifiers & if cfg!(target_os = "macos") { 8 } else { 2 } != 0;
        match crate::palette_model::shortcut(&name, primary, modifiers & 1 != 0, modifiers & 4 != 0, false) {
            Some(Shortcut::Favorite) => return Action::Favorite,
            Some(Shortcut::Locations) => return Action::OpenLocations,
            Some(Shortcut::Macros) => return Action::OpenMacros,
            Some(Shortcut::Selector) => return Action::OpenSelector,
            Some(Shortcut::All) => { self.reset(); return Action::None; }
            Some(Shortcut::Close) => return Action::Close,
            _ => {}
        }
        let shift = modifiers & 1 != 0;
        if primary && name == "A" {
            self.anchor = 0;
            self.cursor = self.query.len();
            return Action::None;
        }
        match key {
            "key.keyboard.up" => {
                if matches!(self.stage, Stage::Root) {
                    if let Some(query) = self.navigation.up(&self.query, || self.history.snapshot()) {
                        self.query = query;
                        self.refresh();
                        return Action::None;
                    }
                }
                self.move_selection(-(self.columns() as i32));
                Action::None
            }
            "key.keyboard.down" => {
                if matches!(self.stage, Stage::Root) {
                    if let Some(query) = self.navigation.down() { self.query = query; self.refresh(); }
                }
                self.move_selection(self.columns() as i32);
                Action::None
            }
            "key.keyboard.left" if self.grid_mode && !primary && modifiers & 4 == 0 && !shift => { self.move_selection(-1); Action::None }
            "key.keyboard.right" if self.grid_mode && !primary && modifiers & 4 == 0 && !shift => { self.move_selection(1); Action::None }
            "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end" => {
                let right = key == "key.keyboard.right";
                let selection = self.selection();
                self.cursor = match key {
                    "key.keyboard.home" => 0,
                    "key.keyboard.end" => self.query.len(),
                    _ if !shift && !selection.is_empty() => if right { selection.end } else { selection.start },
                    _ if primary => self.word_edge(right),
                    _ if right => self.cursor + self.query[self.cursor..].chars().next().map_or(0, char::len_utf8),
                    _ => self.cursor - self.query[..self.cursor].chars().next_back().map_or(0, char::len_utf8),
                };
                if !shift { self.anchor = self.cursor; }
                Action::None
            }
            "key.keyboard.page.up" => {
                self.move_selection(-((self.visible * self.columns()) as i32));
                Action::None
            }
            "key.keyboard.page.down" => {
                self.move_selection((self.visible * self.columns()) as i32);
                Action::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                if let Stage::Quantity(index, item) = self.stage {
                    let quantity = if self.query.is_empty() { Some(1) } else { self.query.parse::<u32>().ok().filter(|n| (1..=2304).contains(n)) };
                    return quantity.map_or(Action::None, |quantity| Action::ItemCommand { index, item: self.items[item].id.clone(), quantity });
                }
                if matches!(self.stage, Stage::Root) && let Some(cmd) = commands::slash_passthrough(&self.query) {
                    Action::Send(cmd)
                } else if let Some(&idx) = self.results.get(self.selected) {
                    self.activate(idx)
                } else {
                    Action::None
                }
            }
            "key.keyboard.escape" => {
                if self.query.is_empty() && !matches!(self.stage, Stage::Root) {
                    self.stage = match self.stage { Stage::Quantity(_, item) => Stage::Actions(item), _ => Stage::Root };
                    self.refresh();
                    Action::None
                } else if self.query.is_empty() {
                    Action::Close
                } else {
                    self.query.clear();
                    self.refresh();
                    Action::None
                }
            }
            "key.keyboard.backspace" | "key.keyboard.delete" => {
                let mut range = self.selection();
                if range.is_empty() {
                    let right = key == "key.keyboard.delete";
                    let edge = if primary { self.word_edge(right) } else if right {
                        self.cursor + self.query[self.cursor..].chars().next().map_or(0, char::len_utf8)
                    } else {
                        self.cursor - self.query[..self.cursor].chars().next_back().map_or(0, char::len_utf8)
                    };
                    range = edge.min(self.cursor)..edge.max(self.cursor);
                }
                if !range.is_empty() {
                    self.cursor = range.start;
                    self.query.replace_range(range, "");
                    self.anchor = self.cursor;
                    self.edited();
                }
                Action::None
            }
            "key.keyboard.tab" => {
                self.accept_suggestion();
                Action::None
            },
            _ => Action::None,
        }
    }

    pub fn selected_text(&mut self) -> String {
        self.sync_edit();
        self.query[self.selection()].to_owned()
    }

    pub fn cut_selection(&mut self) {
        self.sync_edit();
        let range = self.selection();
        if range.is_empty() { return; }
        self.cursor = range.start;
        self.query.replace_range(range, "");
        self.anchor = self.cursor;
        self.edited();
    }

    pub fn paste(&mut self, text: &str) {
        self.sync_edit();
        let range = self.selection();
        let remaining = 32768usize.saturating_sub(self.query.encode_utf16().count() - self.query[range.clone()].encode_utf16().count());
        let mut used = 0;
        let insert: String = text.chars().filter(|c| !c.is_control()).take_while(|c| {
            used += c.len_utf16();
            used <= remaining
        }).collect();
        if insert.is_empty() { return; }
        self.cursor = range.start + insert.len();
        self.query.replace_range(range, &insert);
        self.anchor = self.cursor;
        self.edited();
    }

    pub fn ch(&mut self, c: char) {
        if !c.is_control() { self.paste(&c.to_string()); }
    }

    pub fn scroll(&mut self, delta: f64) {
        if delta > 0.0 {
            self.move_selection(-1);
        } else if delta < 0.0 {
            self.move_selection(1);
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> Action {
        let layout = self.layout(size);
        self.visible = layout.rows;
        self.clamp_view();
        let panel = layout.panel;
        let input = [panel[0] + 10.0, panel[1] + 29.0, (panel[2] - 20.0).max(1.0), 20.0];
        if in_rect(mouse, input) && self.input_size == size && !self.input_positions.is_empty() {
            self.sync_edit();
            self.cursor = self.input_positions.iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())).unwrap().0.min(self.query.len());
            if !self.query.is_char_boundary(self.cursor) { self.cursor = self.query.len(); }
            self.anchor = self.cursor;
            return Action::None;
        }
        if !in_rect(mouse, panel) {
            return Action::Close;
        }
        for i in 0..3 {
            if in_rect(mouse, layout.tab(i)) {
                return match i { 0 => { self.reset(); Action::None }, 1 => Action::OpenLocations, _ => Action::OpenMacros };
            }
        }
        for i in 0..self.rows_shown() * self.columns() {
            if in_rect(mouse, layout.cell(i, self.columns())) {
                if self.passthrough() && !self.suggestions.is_empty() {
                    self.selected = self.scroll + i;
                    self.accept_suggestion();
                    return Action::None;
                }
                if self.passthrough() && let Some(cmd) = commands::slash_passthrough(&self.query) {
                    return Action::Send(cmd);
                }
                if let Some(&idx) = self.results.get(self.scroll + i) {
                    self.selected = self.scroll + i;
                    return self.activate(idx);
                }
                return Action::None; // "No matches" row
            }
        }
        Action::None // search box / padding
    }

    pub fn calculation_copy_result(&mut self, text: &str, success: bool) {
        self.copy_message = Some(if success { format!("Copied {text}") } else { "Clipboard copy failed".into() });
    }

    pub fn draw(&mut self, draw: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64,
                clocks: [&str; 2], track: Option<&str>, recommended: &[usize]) {
        self.sync_edit();
        let layout = self.layout(size);
        self.visible = layout.rows;
        self.clamp_view();
        let rows = self.rows_shown();
        let [px, py, pw, ph] = layout.panel;
        let footer = py + ph - FOOTER_H;
        let passthrough = self.passthrough();
        let has_rows = passthrough || !self.results.is_empty();
        use crate::themes::ThemeColor as C;
        let color = |c| self.theme.argb(c);
        let shadow = self.theme.text_shadow();
        draw.fill(layout.panel, color(C::PanelBackground));
        outline(draw, layout.panel, color(C::Border));
        draw.fill([px, py, pw, 2.0], color(C::Accent));
        let heading = match self.stage { Stage::Root => "Spotlight", Stage::Items(_) => "Choose item", Stage::Actions(_) => "Choose action", Stage::Quantity(_, _) => "Quantity" };
        let mut right = px + pw - 8.0;
        for (label, time, tint) in [("IRL", clocks[1], 0xFF7CFC9A), ("MC", clocks[0], color(C::Accent))] {
            let label_w = draw.text_width(label);
            let w = label_w + draw.text_width(time) + 16.0;
            if right - w < px + 20.0 + draw.text_width(heading) { continue; }
            let x = right - w;
            let rect = [x, py + 5.0, w, 18.0];
            draw.fill(rect, 0xF20B1220);
            outline(draw, rect, color(C::Border));
            draw.text(label, [x + 6.0, py + 10.0], color(C::TextMuted), shadow);
            draw.text(time, [x + 10.0 + label_w, py + 10.0], tint, shadow);
            right = x - 4.0;
        }
        draw.text(heading, [px + 12.0, py + 12.0], color(C::Text), shadow);
        let input = [px + 10.0, py + 29.0, (pw - 20.0).max(1.0), 20.0];
        draw.fill(input, 0xFF000000);
        outline(draw, input, 0xFFFFFFFF);
        let tx = px + 14.0;
        let ty = py + 35.0;
        if draw.push_clip([tx, ty, (pw - 28.0).max(1.0), 11.0]).is_ok() {
            let caret = draw.text_width(&self.query[..self.cursor]);
            let x = tx - (caret + 7.0 - (pw - 28.0)).max(0.0);
            self.input_size = size;
            self.input_positions.clear();
            self.input_positions.push((0, x));
            self.input_positions.extend(self.query.char_indices().map(|(i, c)| {
                let end = i + c.len_utf8();
                (end, x + draw.text_width(&self.query[..end]))
            }));
            let selection = self.selection();
            if !selection.is_empty() {
                let left = draw.text_width(&self.query[..selection.start]);
                let right = draw.text_width(&self.query[..selection.end]);
                draw.fill([x + left, ty, right - left, 10.0], color(C::Accent));
            }
            draw.text(&self.query, [x, ty], color(C::Text), shadow);
            if now_ms / 500 % 2 == 0 { draw.fill([x + caret, ty, 1.0, 10.0], color(C::Text)); }
            let _ = draw.pop_clip();
        }
        let button = |d: &mut dyn mod_api::DrawContext, r: [f32; 4], title: &str| {
            d.fill(r, color(if in_rect(mouse, r) { C::ButtonHover } else { C::ButtonBackground }));
            outline(d, r, color(C::Border));
            let text = fit_text(d, title, (r[2] - 8.0).max(0.0));
            let x = r[0] + ((r[2] - d.text_width(&text)) / 2.0).floor();
            d.text(&text, [x, r[1] + 5.0], color(C::Text), shadow);
        };
        let modifier = if cfg!(target_os = "macos") { "Cmd" } else { "Ctrl" };
        for (i, label) in ["• All", "Locations", "Macros"].iter().enumerate() {
            button(draw, layout.tab(i), &format!("{label} · {modifier}+{}", i + 1));
        }

        let track_h = (layout.rows as f32 * layout.stride - 2.0).min(footer - py - ROWS_TOP - 4.0);
        let clip = [px + 1.0, py + ROWS_TOP, pw - 2.0, track_h];
        if track_h > 0.0 && draw.push_clip(clip).is_ok() {
            let len = if passthrough { self.suggestions.len() } else { self.results.len() };
            let capacity = layout.rows * self.columns();
            if len > capacity {
                let thumb = (track_h * capacity as f32 / len as f32).floor().max(6.0).min(track_h);
                let max_scroll = (len - capacity).div_ceil(self.columns()) * self.columns();
                let y = ((track_h - thumb) * self.scroll as f32 / max_scroll as f32).floor();
                draw.fill([px + pw - 9.0, clip[1], 2.0, track_h], color(C::Separator));
                draw.fill([px + pw - 9.0, clip[1] + y, 2.0, thumb], color(C::Accent));
            }
            for i in 0..rows * self.columns() {
                let r = layout.cell(i, self.columns());
                if self.scroll + i < len.max(1) && has_rows {
                    let selected = self.scroll + i == self.selected;
                    let bg = if in_rect(mouse, r) { C::RowHover } else if selected { C::RowSelected } else { C::ButtonBackground };
                    draw.fill(r, color(bg));
                    if selected { draw.fill([r[0], r[1], 2.0, r[3]], color(C::Accent)); }
                }
                let ty = r[1] + 4.0;
                if passthrough {
                    if let Some(suggestion) = self.suggestions.get(self.scroll + i) {
                        draw.text(suggestion, [r[0] + 6.0, ty], color(C::Text), shadow);
                    } else if self.suggestions.is_empty() {
                        draw.text(&format!("Run: {}", self.query), [r[0] + 6.0, ty], color(C::Text), shadow);
                    }
                } else if self.results.is_empty() {
                    let msg = if matches!(self.stage, Stage::Quantity(_, _)) { "Enter quantity and press Enter" } else if self.search_started.is_some() { if self.searching_at(Instant::now()) { "Searching…" } else { "" } } else { "No matches" };
                    let w = draw.text_width(msg);
                    draw.text(msg, [px + (pw - w) / 2.0, ty], color(C::TextMuted), shadow);
                } else if let Some(&idx) = self.results.get(self.scroll + i) {
                    let description_owned;
                    let (name, description) = if idx == usize::MAX {
                        let Some(calculation) = &self.calculation else { continue };
                        description_owned = self.copy_message.clone().unwrap_or_else(|| format!("{} · Enter to copy answer", calculation.stacks));
                        (calculation.display.as_str(), description_owned.as_str())
                    } else if let Some(def) = commands::catalog().get(idx) {
                        HOME.iter().find(|entry| entry.0 == def.name).map(|entry| (entry.1, entry.2)).unwrap_or((def.name, def.description))
                    } else if let Some(def) = self.custom.get(idx - commands::catalog().len()) {
                        (def.name.as_str(), def.description.as_str())
                    } else if let Some(item) = self.items.get(idx - commands::catalog().len() - self.custom.len()) {
                        (&*item.name, &*item.id)
                    } else { continue };
                    let icon = idx.checked_sub(commands::catalog().len() + self.custom.len()).and_then(|i| self.items.get(i));
                    let text_x = if let Some(item) = icon {
                        if let Some(key) = item.key { draw.item_stack(&mod_api::ItemStack::of(key), [r[0] + 6.0, r[1] + (r[3] - 16.0) / 2.0], 16.0); }
                        r[0] + 28.0
                    } else { r[0] + 8.0 };
                    let favorite = self.entry_id(idx).is_some_and(|id| self.preferences.as_ref().is_some_and(|p| p.favorites.contains(&id)));
                    let mut right = r[0] + r[2] - 6.0;
                    if favorite {
                        right -= 10.0;
                        draw.text("★", [right, ty], color(C::Favorite), shadow);
                    }
                    let avail = (right - text_x).max(0.0);
                    if self.is_root() && self.query.trim().is_empty() && recommended.contains(&idx) {
                        let x = right - draw.text_width("Recommendation");
                        if x > text_x + 36.0 {
                            draw.text("Recommendation", [x, ty], color(C::Accent), shadow);
                            right = x - 4.0;
                        }
                    }
                    let name = fit_text(draw, name, right - text_x);
                    draw.text(&name, [text_x, ty], color(if self.unavailable_reason(idx).is_some() { C::RowTextDisabled } else { C::Text }), shadow);
                    let reason = self.unavailable_reason(idx);
                    let desc = fit_text(&*draw, reason.unwrap_or(description), avail);
                    draw.text(&desc, [text_x, ty + 11.0], color(if reason.is_some() { C::Unavailable } else { C::TextMuted }), shadow);
                }
            }
            let _ = draw.pop_clip();
        }

        draw.fill([px + 8.0, footer - 3.0, (pw - 16.0).max(0.0), 1.0], color(C::Separator));
        let music = layout.music();
        let width = (pw - 24.0 - music[2] - 8.0).max(1.0);
        if let Some(label) = track {
            button(draw, music, if music[2] <= 32.0 { "♫" } else { label });
        }
        let status = self.copy_message.as_deref().unwrap_or("Search commands and every loaded item");
        draw.text(&fit_text(draw, status, width), [px + 12.0, footer], color(C::TextMuted), shadow);
        let hint = if passthrough { "↑↓ Navigate · Enter Run · Tab Complete · Esc Back" }
            else if self.is_root() { "↑ History · ↓ Results · Enter Run · Esc Back" }
            else { "↑↓ Navigate · Enter Select · Esc Back" };
        let hint = format!("{hint} · {modifier}+F Favorite");
        let mut line = String::new();
        let mut y = footer + 13.0;
        for word in hint.split_whitespace() {
            if y == footer + 13.0 && draw.text_width(&format!("{line} {word}")) > width {
                draw.text(&line, [px + 12.0, y], color(C::TextMuted), shadow);
                y += 9.0;
                line.clear();
            }
            if !line.is_empty() { line.push(' '); }
            line.push_str(word);
        }
        draw.text(&fit_text(draw, &line, width), [px + 12.0, y], color(C::TextMuted), shadow);
    }

    fn accept_suggestion(&mut self) {
        if let Some(value) = self.suggestions.get(self.selected) {
            let start = self.query.rfind(' ').map_or(1, |i| i + 1);
            self.query.replace_range(start.., value);
            self.query.push(' ');
            self.refresh();
        }
    }

    fn move_selection(&mut self, delta: i32) {
        let len = if self.passthrough() { self.suggestions.len() } else { self.results.len() };
        if len == 0 {
            return;
        }
        let last = len as i32 - 1;
        self.selected = (self.selected as i32 + delta).clamp(0, last) as usize;
        self.clamp_view();
    }

    fn clamp_view(&mut self) {
        let len = if self.passthrough() { self.suggestions.len() } else { self.results.len() };
        self.selected = self.selected.min(len.saturating_sub(1));
        let columns = self.columns();
        let capacity = self.visible * columns;
        self.scroll = self.scroll.min(len.saturating_sub(capacity).div_ceil(columns) * columns);
        self.scroll -= self.scroll % columns;
        if self.selected < self.scroll {
            self.scroll = self.selected / columns * columns;
        } else if self.selected >= self.scroll + capacity {
            self.scroll = (self.selected / columns + 1 - self.visible) * columns;
        }
    }
}

fn slash_suggestions(query: &str) -> Vec<String> {
    let Some(text) = query.strip_prefix('/') else { return Vec::new() };
    if !text.contains(' ') {
        return commands::catalog().iter()
            .filter(|c| c.kind == commands::CmdKind::Vanilla && c.name.starts_with(text))
            .map(|c| c.name.to_owned()).collect();
    }
    let words: Vec<&str> = text.split(' ').collect();
    let prefix = words.last().copied().unwrap_or("");
    let values: &[&str] = match words.as_slice() {
        ["gamemode", _] => &["survival", "creative", "adventure", "spectator"],
        ["difficulty", _] => &["peaceful", "easy", "normal", "hard"],
        ["weather", _] => &["clear", "rain", "thunder"],
        ["time", _] => &["set", "add", "query"],
        ["time", "set", _] => &["day", "noon", "night", "midnight"],
        ["time", "query", _] => &["daytime", "gametime", "day"],
        ["effect", _] => &["give", "clear"],
        _ => &[],
    };
    values.iter().filter(|v| v.starts_with(prefix)).map(|v| (*v).to_owned()).collect()
}

fn fit_text(draw: &dyn mod_api::DrawContext, text: &str, max_w: f32) -> String {
    let mut s = text.to_string();
    while !s.is_empty() && draw.text_width(&s) > max_w {
        s.pop();
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unavailable_commands_are_grey_and_cannot_activate() {
        let mut p = Palette::new();
        let enchant = commands::catalog().iter().position(|c| c.name == "enchants").unwrap();
        let mut snap = crate::world::Snapshot { in_world: true, gamemode: Some(mod_api::GameMode::Survival), held_item: Some(true), ..Default::default() };
        p.update_access(&snap);
        p.results = vec![enchant];
        let mut d = crate::screens::mock::MockDraw::default();
        p.draw(&mut d, SIZE, [0.0; 2], 0, ["06:00", "12:00"], None, &[]);
        assert!(d.texts.iter().any(|(text, _, c)| text == "enchants" && *c == p.theme.argb(crate::themes::ThemeColor::RowTextDisabled)));
        assert!(d.texts.iter().any(|(text, _, c)| text == "Requires creative mode" && *c == p.theme.argb(crate::themes::ThemeColor::Unavailable)));
        assert_eq!(p.key("key.keyboard.enter", 0), Action::None);
        let rect = p.layout(SIZE).cell(0, 1);
        assert_eq!(p.click([rect[0] + 5.0, rect[1] + 5.0], SIZE), Action::None);
        snap.gamemode = Some(mod_api::GameMode::Creative);
        snap.held_item = Some(false);
        p.update_access(&snap);
        assert_eq!(p.unavailable_reason(enchant), Some("Hold an item"));
        snap.held_item = Some(true);
        p.update_access(&snap);
        assert_eq!(p.key("key.keyboard.enter", 0), Action::Execute(enchant));
        snap.gamemode = None;
        p.update_access(&snap);
        assert_eq!(p.key("key.keyboard.enter", 0), Action::None);
    }

    #[test]
    fn unknown_server_permissions_defer_builtins_but_not_custom_commands() {
        let mut p = Palette::new();
        let fill = commands::catalog().iter().position(|c| c.name == "fill").unwrap();
        p.custom.push(crate::custom_commands::CustomCommand { name: "restricted".into(), aliases: vec![], description: String::new(), template: "hello".into(), permission: 2, menu_safe: false, source: String::new() });
        let mut snap = crate::world::Snapshot { in_world: true, permission_level: None, ..Default::default() };
        p.update_access(&snap);
        assert_eq!(p.unavailable_reason(fill), None);
        assert_eq!(p.unavailable_reason(commands::catalog().len()), Some("Requires permission level 2"));
        p.results = vec![fill];
        assert_eq!(p.key("key.keyboard.enter", 0), Action::Execute(fill));
        snap.permission_level = Some(1);
        p.update_access(&snap);
        assert_eq!(p.unavailable_reason(fill), Some("Requires permission level 2"));
        assert_eq!(p.key("key.keyboard.enter", 0), Action::None);
        snap.permission_level = Some(4);
        p.update_access(&snap);
        assert_eq!(p.unavailable_reason(fill), None);
    }

    #[test]
    fn unavailable_item_command_does_not_open_picker_or_block_items() {
        let mut p = Palette::new();
        let give = commands::catalog().iter().position(|c| c.name == "creative_give").unwrap();
        let snap = crate::world::Snapshot { in_world: true, gamemode: Some(mod_api::GameMode::Survival), ..Default::default() };
        p.update_access(&snap);
        p.results = vec![give];
        assert_eq!(p.key("key.keyboard.enter", 0), Action::None);
        assert!(p.is_root());
        p.stage = Stage::Items(give);
        p.items.push(PaletteItem { key: None, id: "minecraft:stone".into(), name: "Stone".into() });
        let item = commands::catalog().len() + p.custom.len();
        p.results = vec![item];
        assert_eq!(p.key("key.keyboard.enter", 0), Action::None);
        assert!(matches!(p.stage, Stage::Quantity(_, _)));
    }

    #[test]
    fn unicode_cursor_selection_and_editing() {
        let mut p = super::Palette::new();
        for c in "ab é猫".chars() { p.ch(c); }
        p.key("key.keyboard.left", 0);
        p.key("key.keyboard.left", 1);
        p.ch('X');
        assert_eq!(p.query, "ab X猫");
        p.key("key.keyboard.home", 0);
        p.key("key.keyboard.delete", 0);
        assert_eq!(p.query, "b X猫");
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        p.key("key.keyboard.a", primary);
        p.ch('界');
        assert_eq!(p.query, "界");
        p.key("key.keyboard.backspace", 0);
        assert!(p.query.is_empty());
    }

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn press(p: &mut Palette, key: &str) -> Action {
        p.key(key, 0)
    }

    fn settle(p: &mut Palette) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while p.search_started.is_some() {
            p.poll_search();
            assert!(Instant::now() < deadline, "search timed out");
            std::thread::yield_now();
        }
    }

    #[test]
    fn navigation_shortcuts_route_to_existing_screens() {
        let mut palette = Palette::new();
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        assert_eq!(palette.key("key.keyboard.2", primary), Action::OpenLocations);
        assert_eq!(palette.key("key.keyboard.3", primary), Action::OpenMacros);
        assert_eq!(palette.key("key.keyboard.e", primary), Action::OpenSelector);
        palette.query = "draft".into();
        assert_eq!(palette.key("key.keyboard.1", primary), Action::None);
        assert!(palette.query.is_empty());
        assert_eq!(palette.key("key.keyboard.2", primary | 4), Action::None);
    }

    #[test]
    fn calculator_root_copy_click_and_stale_search() {
        let files = crate::storage::tests::MockFiles::new();
        let mut p = Palette::new();
        p.query = "2+3".into();
        p.refresh();
        settle(&mut p);
        assert_eq!(p.results.last(), Some(&usize::MAX));
        p.selected = p.results.len() - 1;
        p.toggle_favorite(&files).unwrap();
        assert_eq!(p.key("key.keyboard.enter", 0), Action::CopyCalculation("5".into()));
        p.calculation_copy_result("5", true);
        assert_eq!(p.copy_message.as_deref(), Some("Copied 5"));
        p.scroll = p.selected;
        let rect = p.layout(SIZE).cell(0, p.columns());
        assert_eq!(p.click([rect[0] + 3.0, rect[1] + 3.0], SIZE), Action::CopyCalculation("5".into()));
        p.query = "1+".into();
        p.refresh();
        settle(&mut p);
        assert!(!p.results.contains(&usize::MAX));
        p.query = "7*9".into();
        p.refresh();
        p.query = "/say hello".into();
        p.refresh();
        p.poll_search();
        assert!(p.calculation.is_none());
        assert!(p.results.is_empty());
        p.stage = Stage::Items(0);
        p.query = "2+2".into();
        p.refresh();
        settle(&mut p);
        assert!(!p.results.contains(&usize::MAX));
    }

    #[test]
    fn pending_search_is_not_actionable_and_latest_wins() {
        let mut p = Palette::new();
        p.query = "give".into();
        p.refresh();
        assert!(p.results.is_empty());
        let start = p.search_started.unwrap();
        assert!(!p.searching_at(start + Duration::from_millis(149)));
        assert!(p.searching_at(start + Duration::from_millis(150)));
        assert_eq!(p.key("key.keyboard.enter", 0), Action::None);
        p.query = "no_such_command_987654321".into();
        p.refresh();
        settle(&mut p);
        assert!(p.results.is_empty());
        p.query = "give".into();
        p.refresh();
        p.query = "/hello".into();
        p.refresh();
        assert!(p.search_started.is_none());
        assert!(p.results.is_empty());
        p.poll_search();
        assert!(p.results.is_empty());
    }

    #[test]
    fn preferences_and_history_drive_palette() {
        let files = crate::storage::tests::MockFiles::new();
        let mut p = Palette::new();
        p.load_preferences(&files).unwrap();
        settle(&mut p);
        let idx = 3;
        let id = p.entry_id(idx).unwrap();
        p.selected = p.results.iter().position(|&i| i == idx).unwrap();
        p.toggle_favorite(&files).unwrap();
        assert_eq!(Preferences::load(&files).unwrap().favorites, [id.clone()]);
        p.query = "draft".into();
        p.record_success(&files, Some(idx), None).unwrap();
        assert_eq!(Preferences::load(&files).unwrap().recent, [id]);
        p.reset();
        p.query = "unfinished".into();
        p.key("key.keyboard.up", 0);
        assert_eq!(p.query, "draft");
        p.key("key.keyboard.down", 0);
        assert_eq!(p.query, "unfinished");
        assert_eq!(p.key("key.keyboard.f", if cfg!(target_os = "macos") { 8 } else { 2 }), Action::Favorite);
    }

    #[test]
    fn item_search_and_actions() {
        let mut p = Palette::new();
        for id in ["minecraft:diamond", "example:widget"] {
            p.items.push(PaletteItem { key: None, id: id.into(), name: if id.ends_with("diamond") { "Diamond" } else { "Widget" }.into() });
        }
        p.query = "widget".into();
        p.refresh();
        settle(&mut p);
        assert_eq!(p.results[0], commands::catalog().len() + 1);
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert!(matches!(p.stage, Stage::Actions(1)));
        let copy = commands::catalog().iter().position(|c| c.name == "copy_item_id").unwrap();
        assert_eq!(p.activate(copy), Action::ItemCommand { index: copy, item: "example:widget".into(), quantity: 1 });
        let give = commands::catalog().iter().position(|c| c.name == "command_give").unwrap();
        assert_eq!(p.activate(give), Action::None);
        p.query = "2305".into();
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        p.query = "64".into();
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::ItemCommand { index: give, item: "example:widget".into(), quantity: 64 });
    }

    #[test]
    fn slash_completion_selects_without_sending() {
        let mut p = Palette::new();
        for c in "/weather ".chars() { p.ch(c); }
        assert_eq!(p.suggestions, ["clear", "rain", "thunder"]);
        press(&mut p, "key.keyboard.down");
        assert_eq!(press(&mut p, "key.keyboard.tab"), Action::None);
        assert_eq!(p.query, "/weather rain ");
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::Send("/weather rain ".into()));
    }

    #[test]
    fn slash_unknown_and_unicode_are_preserved() {
        let mut p = Palette::new();
        for c in "/plugin ü".chars() { p.ch(c); }
        assert!(p.suggestions.is_empty());
        press(&mut p, "key.keyboard.tab");
        assert_eq!(p.query, "/plugin ü");
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::Send("/plugin ü".into()));
    }

    #[test]
    fn custom_commands_rank_and_execute() {
        let (_, commands) = crate::custom_commands::parse_bundle(r#"{"commands":[{"name":"customunique","aliases":["specialalias"],"template":"/say hi"}]}"#, "test").unwrap();
        let mut p = Palette::new();
        p.custom = commands;
        p.query = "customunique".into();
        p.refresh();
        settle(&mut p);
        assert_eq!(p.key("key.keyboard.enter", 0), Action::Execute(commands::catalog().len()));
        p.query = "specialalias".into();
        p.refresh();
        settle(&mut p);
        assert_eq!(p.key("key.keyboard.enter", 0), Action::Execute(commands::catalog().len()));
    }

    #[test]
    fn grid_navigation_and_click() {
        let mut p = Palette::new();
        p.grid_mode = true;
        press(&mut p, "key.keyboard.down");
        assert_eq!(p.selected, 3);
        press(&mut p, "key.keyboard.right");
        assert_eq!(p.selected, 4);
        let r = p.layout(SIZE).cell(2, p.columns());
        assert_eq!(p.click([r[0] + 1.0, r[1] + 1.0], SIZE), Action::Execute(catalog_order()[2]));
    }

    #[test]
    fn new_is_full_catalog() {
        let p = Palette::new();
        assert_eq!(p.results, catalog_order());
        assert_eq!((p.selected, p.scroll, p.query.as_str()), (0, 0, ""));
    }

    #[test]
    fn down_clamps_and_scrolls() {
        let mut p = Palette::new();
        for _ in 0..100 {
            assert_eq!(press(&mut p, "key.keyboard.down"), Action::None);
        }
        let len = commands::catalog().len();
        assert_eq!(p.selected, len - 1);
        assert_eq!(p.scroll, len - VISIBLE);
    }

    #[test]
    fn up_clamps_at_zero() {
        let mut p = Palette::new();
        for _ in 0..100 {
            press(&mut p, "key.keyboard.down");
        }
        for _ in 0..100 {
            press(&mut p, "key.keyboard.up");
        }
        assert_eq!((p.selected, p.scroll), (0, 0));
    }

    #[test]
    fn page_steps() {
        let mut p = Palette::new();
        press(&mut p, "key.keyboard.page.down");
        assert_eq!(p.selected, VISIBLE);
        assert_eq!(p.scroll, 1);
        press(&mut p, "key.keyboard.page.up");
        assert_eq!((p.selected, p.scroll), (0, 0));
    }

    #[test]
    fn escape_clears_then_closes() {
        let mut p = Palette::new();
        p.ch('z');
        assert_eq!(press(&mut p, "key.keyboard.escape"), Action::None);
        settle(&mut p);
        assert_eq!(p.query, "");
        assert_eq!(p.results.len(), commands::catalog().len());
        assert_eq!(press(&mut p, "key.keyboard.escape"), Action::Close);
    }

    #[test]
    fn enter_executes_selected() {
        let mut p = Palette::new();
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::Execute(catalog_order()[0]));
        for _ in 0..3 {
            press(&mut p, "key.keyboard.down");
        }
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::Execute(catalog_order()[3]));
    }

    #[test]
    fn refresh_ranks_and_slash_empties() {
        let mut p = Palette::new();
        for c in "give".chars() {
            p.ch(c);
        }
        settle(&mut p);
        let give = commands::catalog().iter().position(|c| c.name == "give").unwrap();
        // Only "give" is a subsequence match for "give", so it must rank first.
        assert_eq!(p.results.first(), Some(&give));
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::Execute(give));

        p.reset();
        for c in "/tp 0 64 0".chars() {
            p.ch(c);
        }
        assert!(p.results.is_empty());
        assert_eq!(p.rows_shown(), 1);
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::Send("/tp 0 64 0".to_string()));
    }

    #[test]
    fn empty_query_refresh_keeps_order() {
        let mut p = Palette::new();
        p.ch('g');
        p.query.clear();
        p.refresh();
        settle(&mut p);
        assert_eq!(p.results, catalog_order());
    }

    #[test]
    fn backspace_and_control_filter() {
        let mut p = Palette::new();
        p.ch('a');
        p.ch('\n');
        assert_eq!(p.query, "a");
        assert_eq!(press(&mut p, "key.keyboard.backspace"), Action::None);
        settle(&mut p);
        assert_eq!(p.query, "");
        assert_eq!(p.results.len(), commands::catalog().len());
    }

    #[test]
    fn wheel_moves_one_row() {
        let mut p = Palette::new();
        for _ in 0..5 {
            press(&mut p, "key.keyboard.down");
        }
        p.scroll(1.0); // wheel up = previous
        assert_eq!(p.selected, 4);
        p.scroll(-1.0);
        assert_eq!(p.selected, 5);
        p.scroll(0.0);
        assert_eq!(p.selected, 5);
    }

    #[test]
    fn paste_selection_is_unicode_safe_and_limited() {
        let mut p = Palette::new();
        p.paste("a😀b\n");
        assert_eq!(p.query, "a😀b");
        p.key("key.keyboard.left", 0);
        p.key("key.keyboard.left", 1);
        assert_eq!(p.selected_text(), "😀");
        p.paste("雪");
        assert_eq!(p.query, "a雪b");
        p.key("key.keyboard.a", if cfg!(target_os = "macos") { 8 } else { 2 });
        p.cut_selection();
        assert!(p.query.is_empty());
        p.paste(&"😀".repeat(16385));
        assert_eq!(p.query.encode_utf16().count(), 32768);
    }

    #[test]
    fn click_input_places_cursor_at_rendered_character() {
        let mut p = Palette::new();
        p.paste("a😀b");
        let mut draw = crate::screens::mock::MockDraw::default();
        p.draw(&mut draw, SIZE, [0.0; 2], 0, ["06:00", "21:28:49"], None, &[]);
        let panel = p.layout(SIZE).panel;
        p.click([panel[0] + 20.0, panel[1] + 35.0], SIZE);
        p.ch('X');
        assert_eq!(p.query, "aX😀b");
    }

    #[test]
    fn palette_text_uses_theme_shadow() {
        #[derive(Default)]
        struct Draw(Vec<(String, bool)>);
        impl mod_api::DrawContext for Draw {
            fn text_width(&self, text: &str) -> f32 { text.chars().count() as f32 * 6.0 }
            fn push_clip(&mut self, _: [f32; 4]) -> Result<(), mod_api::GuiClipRefusal> { Ok(()) }
            fn pop_clip(&mut self) -> Result<(), mod_api::GuiClipRefusal> { Ok(()) }
            fn fill(&mut self, _: [f32; 4], _: u32) {}
            fn text(&mut self, text: &str, _: [f32; 2], _: u32, shadow: bool) {
                self.0.push((text.into(), shadow));
            }
        }
        let mut draw = Draw::default();
        Palette::new().draw(&mut draw, SIZE, [0.0; 2], 0, ["06:00", "21:28:49"], None, &[]);
        assert!(draw.0.contains(&("Spotlight".into(), true)));
        assert!(draw.0.iter().all(|(_, shadow)| *shadow));
    }

    #[test]
    fn layout_math() {
        let mut p = Palette::new();
        let layout = p.layout(SIZE);
        assert_eq!(layout.panel, [120.0, 102.0, 560.0, 396.0]);
        assert_eq!(layout.cell(0, 1), [130.0, 182.0, 536.0, 28.0]);
        assert_eq!(layout.cell(2, 1), [130.0, 242.0, 536.0, 28.0]);
        assert_eq!(commands::catalog()[p.results[0]].name, "settings");
        let size = [320.0, 220.0];
        let small = p.layout(size);
        assert_eq!(small.panel, [8.0, 11.0, 304.0, 198.0]);
        assert_eq!(small.rows, 3);
        p.click([20.0, 50.0], size);
        press(&mut p, "key.keyboard.page.down");
        assert_eq!((p.selected, p.scroll), (3, 1));
    }

    #[test]
    fn click_hit_test() {
        let mut p = Palette::new();
        let layout = p.layout(SIZE);
        let panel = layout.panel;
        let first = layout.cell(0, 1);
        let third = layout.cell(2, 1);
        assert_eq!(p.click([first[0] + 10.0, first[1] + 5.0], SIZE), Action::Execute(catalog_order()[0]));
        assert_eq!(p.selected, 0);
        assert_eq!(p.click([third[0] + 10.0, third[1] + 5.0], SIZE), Action::Execute(catalog_order()[2]));
        assert_eq!(p.selected, 2);
        assert_eq!(p.click([panel[0] + 15.0, panel[1] + 35.0], SIZE), Action::None);
        assert_eq!(p.click([panel[0] + 220.0, panel[1] + 60.0], SIZE), Action::OpenLocations);
        assert_eq!(p.click([panel[0] + 420.0, panel[1] + 60.0], SIZE), Action::OpenMacros);
        assert_eq!(p.click([5.0, 5.0], SIZE), Action::Close);
    }

    #[test]
    fn click_passthrough_row_sends() {
        let mut p = Palette::new();
        for c in "/unknown-command".chars() {
            p.ch(c);
        }
        let row = p.layout(SIZE).cell(0, 1);
        assert_eq!(p.click([row[0] + 10.0, row[1] + 5.0], SIZE), Action::Send("/unknown-command".to_string()));
    }
}
