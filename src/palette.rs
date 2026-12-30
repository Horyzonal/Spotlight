//! Command palette: query state, keyboard/mouse navigation, and drawing.
//! Pure state + layout; the coordinator routes hooks and acts on [`Action`].

use std::sync::Arc;
use std::time::{Duration, Instant};
use crate::calculator::{self, Answer, UtilityRequest};
use crate::screens::fit as fit_text;
use crate::palette_model::{item_facts::ItemFacts, search_operators, MenuAction, MenuRow, SETTINGS};
use crate::{commands, search_worker::{self, SearchWorker}, palette_model::{CommandHistory, HistoryNavigation, Shortcut}, storage::Preferences};

/// Max rows drawn at once; also the page-up/page-down step.
pub const VISIBLE: usize = 9;
const ROWS_TOP: f32 = 80.0;
const FOOTER_H: f32 = 40.0;
const PRIMARY: &str = if cfg!(target_os = "macos") { "Cmd" } else { "Ctrl" };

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
    /// Clipboard payload (answer, result ID or command); handled in the input hook.
    CopyCalculation(String),
    OpenMacros,
    OpenLocations,
    OpenSelector,
}

/// Input-hook requests kept separate from the coordinator's exhaustive Action match.
#[derive(Debug, PartialEq, Eq)]
pub enum Request {
    BindHotkey { id: String, title: String },
    FocusSetting(&'static str),
    AdjustSetting { id: &'static str, direction: i8 },
    Native(UtilityRequest),
}

struct Parent {
    stage: Stage,
    query: String,
    cursor: usize,
    anchor: usize,
    selected: usize,
    scroll: usize,
    results: Vec<usize>,
}

pub struct Palette {
    pub query: String,
    cursor: usize,
    anchor: usize,
    edit_query: String,
    input_positions: Vec<(usize, f32)>,
    input_size: [f32; 2],
    row_focused: bool,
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
    calculation: Option<Answer>,
    request: Option<Request>,
    restore_selection: Option<usize>,
    parent: Option<Parent>,
    menu: Vec<MenuRow>,
    details: Vec<(String, String)>,
    copy_message: Option<String>,
    search_error: Option<String>,
    context: Option<(usize, ItemFacts)>,
}

struct PaletteItem { key: Option<mod_api::ItemKey>, id: String, name: String, facts: ItemFacts }

#[derive(Clone)]
enum Stage {
    Root,
    Items(usize),
    Actions(usize),
    Quantity(usize, usize),
    Details(usize),
    Menu,
    Info,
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
            row_focused: false,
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
            request: None,
            restore_selection: None,
            parent: None,
            menu: Vec::new(),
            details: Vec::new(),
            copy_message: None,
            search_error: None,
            context: None,
        }
    }

    pub fn reset(&mut self) {
        self.cancel_search();
        self.parent = None;
        self.menu.clear();
        self.details.clear();
        self.query.clear();
        self.stage = Stage::Root;
        self.navigation = HistoryNavigation::default();
        self.row_focused = false;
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

    fn item_base(&self) -> usize { commands::catalog().len() + self.custom.len() }

    fn setting(&self, idx: usize) -> Option<&'static (&'static str, &'static str, &'static str)> {
        SETTINGS.get(idx.checked_sub(self.item_base() + self.items.len())?)
    }

    fn entry_id(&self, idx: usize) -> Option<String> {
        if let Some(&(id, _, _)) = self.setting(idx) { return Some(id.into()); }
        if let Some(def) = commands::catalog().get(idx) { return Some(format!("spotlight:{}", def.name)); }
        let idx = idx.checked_sub(commands::catalog().len())?;
        if let Some(def) = self.custom.get(idx) { return Some(format!("server:{}", def.name)); }
        self.items.get(idx.checked_sub(self.custom.len())?).map(|item| format!("item:{}", item.id))
    }

    pub fn toggle_favorite(&mut self, files: &dyn mod_api::ConfigFiles) -> Result<(), String> {
        if self.completion_mode() || matches!(self.stage, Stage::Details(_)) { return Ok(()); }
        let Some(&idx) = self.results.get(self.selected) else { return Ok(()) };
        let Some(id) = self.entry_id(idx) else { return Ok(()) };
        let mut prefs = self.preferences.clone().ok_or("Preferences unavailable")?;
        prefs.toggle_favorite(&id).map_err(|e| e.to_string())?;
        prefs.save(files).map_err(|e| e.to_string())?;
        self.preferences = Some(prefs);
        self.refresh_select(Some(idx));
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
        self.context = None;
        self.items = host.item_keys().into_iter().filter_map(|key| {
            let id = key.id(host);
            if id == "minecraft:air" { return None; }
            let name = host.hover_name(&mod_api::ItemStack::of(key));
            let name = if name.is_empty() { id.clone() } else { name };
            let facts = ItemFacts::read(host, &mod_api::ItemStack::of(key));
            Some(PaletteItem { key: Some(key), id, name, facts })
        }).collect();
        self.refresh();
    }

    /// Schedule after tags/resources change, on the next client tick (never inside Reloading).
    pub fn refresh_item_metadata(&mut self, host: &dyn mod_api::ClientHost) {
        for item in &mut self.items {
            if let Some(key) = item.key { item.facts = ItemFacts::read(host, &mod_api::ItemStack::of(key)); }
        }
        self.context = None;
        let (selected, scroll) = (self.selected, self.scroll);
        self.refresh();
        if matches!(self.stage, Stage::Details(_)) { self.selected = selected; self.scroll = scroll; self.clamp_view(); }
    }

    /// Call from the client tick while the palette is open. No SDK calls occur in draw/search workers.
    pub fn refresh_item_context(&mut self, host: &dyn mod_api::ClientHost) {
        let Some(index) = self.selected_item() else { self.context = None; return };
        let Some(key) = self.items[index].key else { return };
        let stack = mod_api::ItemStack::of(key);
        // Snapshot potentially expensive component and inventory reads once per Quick Look.
        if matches!(self.stage, Stage::Details(_)) && self.overlay_open() && self.details.is_empty() {
            self.details = inspect_item(host, &stack);
        }
        let mut facts = ItemFacts::read(host, &stack);
        let changed = facts.metadata != self.items[index].facts.metadata;
        self.items[index].facts = facts.clone();
        facts.context(host, &stack);
        self.context = Some((index, facts));
        if changed && self.query.starts_with('!') && self.parent.is_none() && !matches!(self.stage, Stage::Details(_)) { self.refresh(); }
    }

    fn selected_item(&self) -> Option<usize> {
        if self.completion_mode() { return None; }
        match self.stage {
            Stage::Actions(item) | Stage::Quantity(_, item) | Stage::Details(item) => Some(item),
            _ => self.results.get(self.selected)?.checked_sub(commands::catalog().len() + self.custom.len()).filter(|&i| i < self.items.len()),
        }
    }

    fn selected_facts(&self, item: usize) -> &ItemFacts {
        self.context.as_ref().filter(|(i, _)| *i == item).map_or(&self.items[item].facts, |(_, facts)| facts)
    }

    fn completion_mode(&self) -> bool {
        self.passthrough() || (self.parent.is_none() && self.query.starts_with('!') && !self.suggestions.is_empty())
    }

    fn view_len(&self) -> usize {
        if matches!(self.stage, Stage::Menu) { self.menu.len() }
        else if matches!(self.stage, Stage::Info) { self.details.len() }
        else if let Stage::Details(item) = self.stage { self.selected_facts(item).cards.len() + self.details.len() }
        else if self.completion_mode() { self.suggestions.len() }
        else { self.results.len() }
    }

    pub fn refresh(&mut self) {
        // External catalog changes invalidate saved row indices.
        self.return_to_parent();
        self.refresh_select(None);
    }

    fn refresh_select(&mut self, restore: Option<usize>) {
        self.request = None;
        self.restore_selection = restore;
        let operators_enabled = matches!(self.stage, Stage::Root | Stage::Items(_));
        let parsed = search_operators::parse(if operators_enabled { &self.query } else { "" });
        self.search_error = parsed.error;
        self.calculation = if self.is_root() { calculator::evaluate_palette(&self.query) } else { None };
        self.copy_message = None;
        self.suggestions = if operators_enabled && self.query.starts_with('!') {
            search_operators::suggestions(&self.query, self.query.len())
        } else if matches!(self.stage, Stage::Root) { slash_suggestions(&self.query) } else { Vec::new() };
        self.selected = 0;
        self.scroll = 0;
        if self.search_error.is_some() || matches!(self.stage, Stage::Details(_)) || self.completion_mode() {
            self.cancel_search();
            self.results.clear();
        } else if matches!(self.stage, Stage::Quantity(_, _)) {
            self.cancel_search();
            self.results.clear();
        } else {
            let base = self.item_base();
            let mut fields: Vec<(usize, Vec<&str>)> = Vec::new();
            if matches!(self.stage, Stage::Root | Stage::Actions(_)) {
                for i in catalog_order() {
                    let c = &commands::catalog()[i];
                    if (matches!(self.stage, Stage::Root) || matches!(c.input, commands::Input::Item | commands::Input::ItemQuantity))
                        && search_operators::matches(c.name, &[], &parsed.operators) {
                        let mut terms = vec![c.name, c.description];
                        if let Some((_, title, _)) = HOME.iter().find(|entry| entry.0 == c.name) { terms.push(title); }
                        fields.push((i, terms));
                    }
                }
            }
            if matches!(self.stage, Stage::Root) {
                fields.extend(self.custom.iter().enumerate()
                    .filter(|(_, c)| search_operators::matches(&c.name, &[], &parsed.operators)).map(|(i, c)| {
                    let mut fields = vec![c.name.as_str(), c.description.as_str()];
                    fields.extend(c.aliases.iter().map(String::as_str));
                    (commands::catalog().len() + i, fields)
                }));
            }
            if matches!(self.stage, Stage::Root | Stage::Items(_)) {
                fields.extend(self.items.iter().enumerate()
                    .filter(|(_, item)| search_operators::matches(&item.id, &item.facts.metadata, &parsed.operators))
                    .map(|(i, item)| {
                        let mut terms = vec![item.name.as_str(), item.id.as_str()];
                        terms.extend(item.facts.metadata.iter().map(String::as_str));
                        (base + i, terms)
                    }));
            }
            if self.is_root() && !self.query.trim().is_empty() {
                if self.query.trim().to_ascii_lowercase().starts_with("setting:") { fields.clear(); }
                for (i, &(id, title, detail)) in SETTINGS.iter().enumerate() {
                    if search_operators::matches(id, &[], &parsed.operators) {
                        fields.push((base + self.items.len() + i, vec![id, title, detail]));
                    }
                }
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
            let query = if self.is_root() && self.query.trim().eq_ignore_ascii_case("setting:*") { String::new() }
                else if operators_enabled { parsed.text } else { self.query.clone() };
            if let Some(result) = self.worker.submit(index, query, usize::MAX) {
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
        if self.calculation.is_some() { self.results.insert(0, usize::MAX); }
        if let Some(idx) = self.restore_selection.take() {
            self.selected = self.results.iter().position(|&i| i == idx).unwrap_or(0);
        }
        self.search_started = None;
        self.clamp_view();
    }

    pub fn is_root(&self) -> bool { matches!(self.stage, Stage::Root) }

    pub fn overlay_open(&self) -> bool { self.parent.is_some() }

    /// The coordinator must not intercept utility names (e.g. `calculators`) before Enter.
    pub fn has_answer(&self) -> bool { self.is_root() && self.calculation.is_some() }

    fn answer_selected(&self) -> bool { self.results.get(self.selected) == Some(&usize::MAX) }

    pub fn poll_search(&mut self) {
        if let Some(result) = self.worker.poll() { self.apply_search(result); }
    }

    fn searching_at(&self, now: Instant) -> bool {
        self.search_started.is_some_and(|start| now.saturating_duration_since(start) >= Duration::from_millis(150))
    }

    fn passthrough(&self) -> bool { matches!(self.stage, Stage::Root) && self.query.starts_with('/') }

    /// Rows actually drawn: the passthrough row, a "No matches" row, or up to VISIBLE results.
    pub fn rows_shown(&self) -> usize {
        if self.parent.is_some() || matches!(self.stage, Stage::Details(_)) || self.completion_mode() {
            self.view_len().max(1).min(self.visible)
        } else if self.results.is_empty() {
            1
        } else {
            self.results.len().div_ceil(self.columns()).min(self.visible)
        }
    }

    fn columns(&self) -> usize { if self.grid_mode && !self.completion_mode() && !matches!(self.stage, Stage::Details(_)) && !self.results.is_empty() { 3 } else { 1 } }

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
            if let Some(answer) = &self.calculation {
                if let Some(example) = &answer.example {
                    self.query.clone_from(example);
                    self.navigation.edited();
                    self.refresh();
                } else if let Some(request) = &answer.native {
                    self.request = Some(Request::Native(request.clone()));
                } else if let Some(value) = &answer.copy {
                    return Action::CopyCalculation(value.clone());
                }
            }
            return Action::None;
        }
        if let Some(&(id, _, _)) = self.setting(idx) {
            if self.is_root() {
                self.request = Some(if crate::palette_model::adjustable_setting(id) && !crate::palette_model::slider_setting(id) {
                    Request::AdjustSetting { id, direction: 1 }
                } else { Request::FocusSetting(id) });
            }
            return Action::None;
        }
        if matches!(self.stage, Stage::Root) { self.submission = Some(self.query.clone()); }
        let base = self.item_base();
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

    pub fn take_request(&mut self) -> Option<Request> { self.request.take() }

    /// Complete on the client thread, before the next input event.
    pub fn native_result(&mut self, request: &UtilityRequest, result: Result<String, String>) {
        let Some(answer) = self.calculation.as_mut().filter(|a| a.native.as_ref() == Some(request)) else { return };
        match result {
            Ok(text) => {
                answer.title = text.lines().next().unwrap_or_default().to_owned();
                answer.detail = "Native local data · Enter to copy full result".into();
                answer.copy = Some(text);
                answer.native = None;
            }
            Err(error) => {
                answer.title = "Native calculation unavailable".into();
                answer.detail = format!("{error} · Enter to retry");
            }
        }
    }

    fn command_title(&self, idx: usize) -> Option<(&str, &str)> {
        if let Some(def) = commands::catalog().get(idx) {
            return Some(HOME.iter().find(|entry| entry.0 == def.name)
                .map(|entry| (entry.1, entry.2)).unwrap_or((def.name, def.description)));
        }
        self.custom.get(idx - commands::catalog().len()).map(|c| (c.name.as_str(), c.description.as_str()))
    }

    fn bind_hotkey(&mut self) {
        if self.completion_mode() || self.search_started.is_some() { return; }
        let Some(&idx) = self.results.get(self.selected) else { return };
        if let (Some(id), Some((title, _))) = (self.entry_id(idx), self.command_title(idx)) {
            self.request = Some(Request::BindHotkey { id, title: title.into() });
        }
    }

    fn save_parent(&mut self, stage: Stage) {
        self.sync_edit();
        self.parent = Some(Parent {
            stage: std::mem::replace(&mut self.stage, stage),
            query: std::mem::take(&mut self.query), cursor: self.cursor, anchor: self.anchor,
            selected: self.selected, scroll: self.scroll, results: std::mem::take(&mut self.results),
        });
        self.copy_message = None;
        self.selected = 0;
        self.scroll = 0;
        self.sync_edit();
    }

    fn return_to_parent(&mut self) {
        let Some(parent) = self.parent.take() else { return };
        self.stage = parent.stage;
        self.query = parent.query;
        self.results = parent.results;
        self.selected = parent.selected;
        self.scroll = parent.scroll;
        self.menu.clear();
        self.details.clear();
        self.sync_edit();
        self.cursor = parent.cursor;
        self.anchor = parent.anchor;
        self.clamp_view();
    }

    fn open_menu(&mut self) {
        if self.search_started.is_some() || self.parent.is_some() || matches!(self.stage, Stage::Details(_)) { return; }
        self.save_parent(Stage::Menu);
        self.filter_menu();
    }

    fn filter_menu(&mut self) {
        use MenuAction::*;
        let Some(parent) = &self.parent else { return };
        let current = self.menu.get(self.selected).map(|row| row.action);
        let filter = self.query.trim().to_lowercase();
        let mut rows = Vec::new();
        let mut add = |action, label: &str, hint: &str| {
            let row = MenuRow { action, label: label.into(), hint: hint.into() };
            if row.matches(&filter) { rows.push(row); }
        };
        if let Some(&idx) = parent.results.get(parent.selected) {
            add(Details, "Quick Look / Inspect components", "Selected result · Details");
            if idx == usize::MAX {
                if self.calculation.as_ref().is_some_and(|a| a.copy.is_some()) {
                    add(Copy, "Copy answer", "Selected result");
                }
            } else if let Some(id) = self.entry_id(idx) {
                if id.starts_with("item:") {
                    add(Choose, "Choose item", "Selected result");
                    for (index, def) in commands::catalog().iter().enumerate() {
                        if self.unavailable_reason(index).is_some() { continue; }
                        match def.input {
                            commands::Input::ItemQuantity => add(ItemCommand(index), &format!("Set quantity · {}", def.name), def.description),
                            commands::Input::Item if def.name == "find_inventory" => add(ItemCommand(index), "Find in inventory and containers", def.description),
                            _ => {}
                        }
                    }
                    add(Copy, "Copy item ID", "Selected result");
                } else {
                    if self.unavailable_reason(idx).is_none() {
                        add(Choose, if self.setting(idx).is_some() { "Open setting" } else { "Run command" }, "Selected result");
                    }
                    add(Copy, if id.starts_with("server:") { "Copy command" } else { "Copy ID" }, "Selected result");
                    if self.command_title(idx).is_some() {
                        add(Hotkey, "Set hotkey", &format!("Command · {PRIMARY}+Shift+H"));
                    }
                }
                if let Some(prefs) = &self.preferences {
                    add(Favorite, if prefs.favorites.contains(&id) { "Unfavorite" } else { "Favorite" }, &format!("Selected result · {PRIMARY}+F"));
                }
            }
        } else if parent.query.starts_with('/') && matches!(parent.stage, Stage::Root) {
            add(Copy, "Copy command", "Selected result");
            add(Selector, "Edit selector", &format!("Command · {PRIMARY}+E"));
        }
        add(All, "All", &format!("Navigation · {PRIMARY}+1"));
        add(Locations, "Locations", &format!("Navigation · {PRIMARY}+2"));
        add(Macros, "Macros", &format!("Navigation · {PRIMARY}+3"));
        add(Back, "Back", "Navigation · Esc");
        add(Close, "Close Spotlight", &format!("Navigation · {PRIMARY}+W"));
        self.selected = rows.iter().position(|row| Some(row.action) == current).unwrap_or(0);
        self.scroll = 0;
        self.menu = rows;
        self.clamp_view();
    }

    fn choose_menu(&mut self, row: usize) -> Action {
        let Some(action) = self.menu.get(row).map(|row| row.action) else { return Action::None };
        self.return_to_parent();
        let idx = self.results.get(self.selected).copied();
        match action {
            MenuAction::Details => self.quick_look(),
            MenuAction::Choose => return idx.map_or(Action::None, |i| self.activate(i)),
            MenuAction::ItemCommand(index) => {
                if self.unavailable_reason(index).is_none() && let Some(item) = self.selected_item() {
                    if self.is_root() { self.submission = Some(self.query.clone()); }
                    return self.choose_command(index, item);
                }
            }
            MenuAction::Copy => {
                if self.passthrough() {
                    let mut command = self.query.clone();
                    if let Some(value) = self.suggestions.get(self.selected) {
                        command.replace_range(command.rfind(' ').map_or(1, |i| i + 1).., value);
                    }
                    return Action::CopyCalculation(command);
                }
                if idx == Some(usize::MAX) { return self.activate(usize::MAX); }
                if let Some(id) = idx.and_then(|i| self.entry_id(i)) {
                    let value = if let Some(item) = id.strip_prefix("item:") { item.into() }
                        else if let Some(name) = id.strip_prefix("server:") { format!("/{name}") } else { id };
                    return Action::CopyCalculation(value);
                }
            }
            MenuAction::Favorite => return Action::Favorite,
            MenuAction::Hotkey => self.bind_hotkey(),
            MenuAction::All => self.reset(),
            MenuAction::Locations => return Action::OpenLocations,
            MenuAction::Macros => return Action::OpenMacros,
            MenuAction::Selector => return Action::OpenSelector,
            MenuAction::Back => {}
            MenuAction::Close => return Action::Close,
        }
        Action::None
    }

    fn quick_look(&mut self) {
        let Some(&idx) = self.results.get(self.selected) else { return };
        if let Some(item) = idx.checked_sub(self.item_base()).filter(|&i| i < self.items.len()) {
            self.save_parent(Stage::Details(item));
            return;
        }
        let (title, detail) = if let Some(info) = self.command_title(idx) { info }
            else if let Some(&(_, title, detail)) = self.setting(idx) { (title, detail) }
            else if let Some(answer) = &self.calculation { (answer.title.as_str(), answer.detail.as_str()) }
            else { return };
        let id = self.entry_id(idx).unwrap_or_else(|| "calculator:copy".into());
        let mut cards = vec![(title.into(), id), ("Description".into(), detail.into())];
        if let Some(reason) = self.unavailable_reason(idx) { cards.push(("Unavailable".into(), reason.into())); }
        if let Some(c) = idx.checked_sub(commands::catalog().len()).and_then(|i| self.custom.get(i)) && !c.aliases.is_empty() {
            cards.push(("Aliases".into(), c.aliases.join(", ")));
        }
        self.save_parent(Stage::Info);
        self.details = cards;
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
        self.row_focused = false;
        self.input_positions.clear();
        self.edit_query.clone_from(&self.query);
        if matches!(self.stage, Stage::Menu) { self.filter_menu(); return; }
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
        let primary = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0;
        let shift = modifiers & 1 != 0;
        let shortcut = crate::palette_model::shortcut(&name, primary, shift, modifiers & 4 != 0, false);
        if matches!(self.stage, Stage::Menu) {
            match key {
                "key.keyboard.escape" if !self.query.is_empty() => {
                    self.query.clear(); self.sync_edit(); self.filter_menu(); return Action::None;
                }
                "key.keyboard.escape" => { self.return_to_parent(); return Action::None; }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => return self.choose_menu(self.selected),
                "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                    let len = self.menu.len();
                    if len != 0 {
                        let reverse = key == "key.keyboard.up" || (key == "key.keyboard.tab" && shift);
                        self.selected = (self.selected + if reverse { len - 1 } else { 1 }) % len;
                        self.clamp_view();
                    }
                    return Action::None;
                }
                _ if shortcut.is_some() => { self.return_to_parent(); return if shortcut == Some(Shortcut::Menu) { Action::None } else { self.key(key, modifiers) }; }
                _ => {}
            }
        } else if self.parent.is_some() {
            match key {
                "key.keyboard.escape" | "key.keyboard.space" => self.return_to_parent(),
                "key.keyboard.up" => self.move_selection(-1),
                "key.keyboard.down" => self.move_selection(1),
                "key.keyboard.page.up" => self.move_selection(-(self.visible as i32)),
                "key.keyboard.page.down" => self.move_selection(self.visible as i32),
                _ => {}
            }
            return Action::None;
        }
        match shortcut {
            Some(Shortcut::Menu) => { self.open_menu(); return Action::None; }
            Some(Shortcut::Hotkey) => { self.bind_hotkey(); return Action::None; }
            Some(Shortcut::Favorite) if self.completion_mode() || self.answer_selected() => return Action::None,
            Some(Shortcut::Favorite) => return Action::Favorite,
            Some(Shortcut::Locations) => return Action::OpenLocations,
            Some(Shortcut::Macros) => return Action::OpenMacros,
            Some(Shortcut::Selector) => return Action::OpenSelector,
            Some(Shortcut::All) => { self.reset(); return Action::None; }
            Some(Shortcut::Close) => return Action::Close,
            _ => {}
        }
        if self.parent.is_none() && primary && name == "I" && !shift && modifiers & 4 == 0 {
            if let Some(item) = self.selected_item() {
                self.stage = Stage::Details(item);
                self.query.clear();
                self.refresh();
            }
            return Action::None;
        }
        if primary && name == "A" {
            self.anchor = 0;
            self.cursor = self.query.len();
            return Action::None;
        }
        let alt = modifiers & 4 != 0;
        let direction = match key {
            "key.keyboard.up" if alt => Some(1),
            "key.keyboard.down" if alt => Some(-1),
            "key.keyboard.left" if !alt && !shift && self.row_focused && self.columns() == 1 => Some(-1),
            "key.keyboard.right" if !alt && !shift && self.row_focused && self.columns() == 1 => Some(1),
            _ => None,
        };
        if !primary && self.is_root() && !self.completion_mode() && self.search_started.is_none() {
            if let Some(direction) = direction {
                if let Some(&(id, _, _)) = self.results.get(self.selected).and_then(|&idx| self.setting(idx)) {
                    if crate::palette_model::adjustable_setting(id) {
                        self.request = Some(Request::AdjustSetting { id, direction });
                        return Action::None;
                    }
                }
            }
        }
        match key {
            "key.keyboard.up" => {
                if matches!(self.stage, Stage::Root) && !self.completion_mode() {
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
                self.row_focused = true;
                if matches!(self.stage, Stage::Root) && !self.completion_mode() {
                    if let Some(query) = self.navigation.down() { self.query = query; self.refresh(); }
                }
                self.move_selection(self.columns() as i32);
                Action::None
            }
            "key.keyboard.left" if self.columns() > 1 && !primary && modifiers & 4 == 0 && !shift => { self.move_selection(-1); Action::None }
            "key.keyboard.right" if self.columns() > 1 && !primary && modifiers & 4 == 0 && !shift => { self.move_selection(1); Action::None }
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
                self.row_focused = true;
                self.move_selection(-((self.visible * self.columns()) as i32));
                Action::None
            }
            "key.keyboard.page.down" => {
                self.row_focused = true;
                self.move_selection((self.visible * self.columns()) as i32);
                Action::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                if matches!(self.stage, Stage::Details(_)) { return Action::None; }
                if self.completion_mode() && !self.passthrough() { self.accept_suggestion(); return Action::None; }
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
                    self.stage = match self.stage { Stage::Quantity(_, item) | Stage::Details(item) => Stage::Actions(item), _ => Stage::Root };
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
        if matches!(self.stage, Stage::Details(_) | Stage::Info) { return; }
        self.sync_edit();
        let range = self.selection();
        let limit: usize = if matches!(self.stage, Stage::Menu) { 256 } else { 32768 };
        let remaining = limit.saturating_sub(self.query.encode_utf16().count() - self.query[range.clone()].encode_utf16().count());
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

    pub fn context_menu(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        let layout = self.layout(size);
        if !in_rect(mouse, layout.panel) || self.parent.is_some() { return; }
        self.visible = layout.rows;
        self.clamp_view();
        for i in 0..self.rows_shown() * self.columns() {
            if self.scroll + i < self.view_len() && in_rect(mouse, layout.cell(i, self.columns())) {
                self.selected = self.scroll + i;
                self.open_menu();
                return;
            }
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
            self.row_focused = false;
            self.cursor = self.input_positions.iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())).unwrap().0.min(self.query.len());
            if !self.query.is_char_boundary(self.cursor) { self.cursor = self.query.len(); }
            self.anchor = self.cursor;
            return Action::None;
        }
        if !in_rect(mouse, panel) {
            if self.parent.is_some() { self.return_to_parent(); return Action::None; }
            return Action::Close;
        }
        for i in 0..3 {
            if in_rect(mouse, layout.tab(i)) {
                if self.parent.is_some() {
                    if i == 0 { self.return_to_parent(); }
                    return Action::None;
                }
                return match i { 0 => { self.reset(); Action::None }, 1 => Action::OpenLocations, _ => Action::OpenMacros };
            }
        }
        for i in 0..self.rows_shown() * self.columns() {
            if in_rect(mouse, layout.cell(i, self.columns())) {
                if matches!(self.stage, Stage::Menu) { return self.choose_menu(self.scroll + i); }
                if self.completion_mode() && !self.suggestions.is_empty() {
                    self.selected = self.scroll + i;
                    self.accept_suggestion();
                    return Action::None;
                }
                if self.passthrough() && let Some(cmd) = commands::slash_passthrough(&self.query) {
                    return Action::Send(cmd);
                }
                if let Some(&idx) = self.results.get(self.scroll + i) {
                    self.selected = self.scroll + i;
                    self.row_focused = true;
                    return self.activate(idx);
                }
                return Action::None; // "No matches" row
            }
        }
        Action::None // search box / padding
    }

    pub fn calculation_copy_result(&mut self, text: &str, success: bool) {
        self.copy_message = Some(if !success { "Clipboard copy failed".into() }
            else if text.contains(['\r', '\n']) || text.len() > 100 { "Copied answer".into() }
            else { format!("Copied {text}") });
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
        let completing = self.completion_mode();
        let has_rows = completing || self.view_len() > 0;
        use crate::themes::ThemeColor as C;
        let color = |c| self.theme.argb(c);
        let shadow = self.theme.text_shadow();
        draw.fill(layout.panel, color(C::PanelBackground));
        outline(draw, layout.panel, color(C::Border));
        draw.fill([px, py, pw, 2.0], color(C::Accent));
        let heading = match self.stage {
            Stage::Root => "Spotlight", Stage::Items(_) => "Choose item", Stage::Actions(_) => "Choose action",
            Stage::Quantity(_, _) => "Quantity", Stage::Details(_) => "Item information",
            Stage::Menu => "Actions", Stage::Info => "Quick Look",
        };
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
            if let Stage::Details(item) = self.stage { draw.text(&self.items[item].name, [x, ty], color(C::Text), shadow); }
            else if matches!(self.stage, Stage::Info) { draw.text("Details", [x, ty], color(C::Text), shadow); }
            else {
                if matches!(self.stage, Stage::Menu) && self.query.is_empty() { draw.text("Search actions", [x + 2.0, ty], color(C::TextMuted), shadow); }
                if now_ms / 500 % 2 == 0 { draw.fill([x + caret, ty, 1.0, 10.0], color(C::Text)); }
            }
            let _ = draw.pop_clip();
        }
        let button = |d: &mut dyn mod_api::DrawContext, r: [f32; 4], title: &str| {
            d.fill(r, color(if in_rect(mouse, r) { C::ButtonHover } else { C::ButtonBackground }));
            outline(d, r, color(C::Border));
            let text = fit_text(d, title, (r[2] - 8.0).max(0.0));
            let x = r[0] + ((r[2] - d.text_width(&text)) / 2.0).floor();
            d.text(&text, [x, r[1] + 5.0], color(C::Text), shadow);
        };
        if self.overlay_open() {
            button(draw, layout.tab(0), "Back · Esc");
        } else {
            for (i, label) in ["• All", "Locations", "Macros"].iter().enumerate() {
                button(draw, layout.tab(i), &format!("{label} · {PRIMARY}+{}", i + 1));
            }
        }

        let track_h = (layout.rows as f32 * layout.stride - 2.0).min(footer - py - ROWS_TOP - 4.0);
        let clip = [px + 1.0, py + ROWS_TOP, pw - 2.0, track_h];
        if track_h > 0.0 && draw.push_clip(clip).is_ok() {
            let len = self.view_len();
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
                if matches!(self.stage, Stage::Menu | Stage::Info | Stage::Details(_)) {
                    let row = self.scroll + i;
                    let pair = match self.stage {
                        Stage::Menu => self.menu.get(row).map(|r| (&r.label, &r.hint)),
                        Stage::Details(item) => {
                            let facts = &self.selected_facts(item).cards;
                            facts.get(row).or_else(|| self.details.get(row.checked_sub(facts.len())?)).map(|(k, v)| (k, v))
                        }
                        _ => self.details.get(row).map(|(k, v)| (k, v)),
                    };
                    if let Some((label, value)) = pair {
                        draw.text(&fit_text(draw, label, r[2] - 12.0), [r[0] + 6.0, ty], color(C::TextMuted), shadow);
                        draw.text(&fit_text(draw, value, r[2] - 12.0), [r[0] + 6.0, ty + 11.0], color(C::Text), shadow);
                    } else if len == 0 {
                        let empty = if matches!(self.stage, Stage::Menu) { "No matching actions" } else { "Item metadata unavailable" };
                        draw.text(empty, [r[0] + 6.0, ty], color(C::TextMuted), shadow);
                    }
                } else if completing {
                    if let Some(suggestion) = self.suggestions.get(self.scroll + i) {
                        draw.text(&fit_text(draw, suggestion, r[2] - 12.0), [r[0] + 6.0, ty], color(C::Text), shadow);
                        if self.query.trim() == "!" && let Some((_, example)) = search_operators::EXAMPLES.get(self.scroll + i) {
                            draw.text(&fit_text(draw, example, r[2] - 12.0), [r[0] + 6.0, ty + 11.0], color(C::TextMuted), shadow);
                        }
                    } else if self.suggestions.is_empty() {
                        draw.text(&format!("Run: {}", self.query), [r[0] + 6.0, ty], color(C::Text), shadow);
                    }
                } else if self.results.is_empty() {
                    let msg = if let Some(error) = &self.search_error { error.as_str() } else if matches!(self.stage, Stage::Quantity(_, _)) { "Enter quantity and press Enter" } else if self.search_started.is_some() { if self.searching_at(Instant::now()) { "Searching…" } else { "" } } else { "No matches" };
                    let w = draw.text_width(msg);
                    draw.text(msg, [px + (pw - w) / 2.0, ty], color(C::TextMuted), shadow);
                } else if let Some(&idx) = self.results.get(self.scroll + i) {
                    let description_owned;
                    let (name, description) = if idx == usize::MAX {
                        let Some(calculation) = &self.calculation else { continue };
                        (calculation.title.as_str(), self.copy_message.as_deref().unwrap_or(&calculation.detail))
                    } else if let Some(&(_, title, detail)) = self.setting(idx) {
                        (title, detail)
                    } else if let Some(command) = self.command_title(idx) {
                        command
                    } else if let Some(item) = self.items.get(idx - commands::catalog().len() - self.custom.len()) {
                        description_owned = item.facts.summary.as_ref().map_or_else(|| item.id.clone(), |summary| format!("{summary} · {}", item.id));
                        (&*item.name, description_owned.as_str())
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
        let status = self.search_error.as_deref().filter(|_| !self.overlay_open()).or(self.copy_message.as_deref()).unwrap_or_else(|| {
            if let Stage::Details(item) = self.stage { self.items[item].id.as_str() }
            else if matches!(self.stage, Stage::Menu) { "Search actions" }
            else if matches!(self.stage, Stage::Info) { "Quick Look" }
            else if self.query.trim() == "!" { "Search operators · Tab completes" }
            else { "Search commands and every loaded item · ! Operators" }
        });
        draw.text(&fit_text(draw, status, width), [px + 12.0, footer], color(C::TextMuted), shadow);
        let hint = if passthrough { "↑↓ Navigate · Enter Run · Tab Complete · Esc Back" }
            else if self.is_root() { "↑ History · ↓ Results · Enter Run · Esc Back" }
            else { "↑↓ Navigate · Enter Select · Esc Back" };
        let hint = if matches!(self.stage, Stage::Menu) { "↑↓ / Tab Navigate · Enter Select · Esc Back".into() }
            else if matches!(self.stage, Stage::Details(_) | Stage::Info) { "↑↓ Scroll · Esc Back".into() }
            else if completing && !passthrough { "↑↓ Navigate · Tab Complete · Enter Complete · Esc Back".into() }
            else if self.answer_selected() { format!("↓ Results · {PRIMARY}+K Actions · Esc Back") }
            else { format!("{hint} · {PRIMARY}+K Actions · {PRIMARY}+F Favorite · {PRIMARY}+I Item info") };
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
        if matches!(self.stage, Stage::Root | Stage::Items(_)) && self.query.starts_with('!') {
            let (range, values) = search_operators::completions(&self.query, self.cursor);
            if let Some(value) = values.get(self.selected.min(values.len().saturating_sub(1))) {
                let insert = format!("{value}{}", if value.ends_with(':') { "" } else { " " });
                self.cursor = range.start + insert.len();
                self.query.replace_range(range, &insert);
                self.anchor = self.cursor;
                self.edit_query = self.query.clone();
                self.navigation.edited();
                self.refresh();
            }
            return;
        }
        if let Some(value) = self.suggestions.get(self.selected) {
            let start = self.query.rfind(' ').map_or(1, |i| i + 1);
            self.query.replace_range(start.., value);
            self.query.push(' ');
            self.refresh();
        }
    }

    fn move_selection(&mut self, delta: i32) {
        let len = self.view_len();
        if len == 0 {
            return;
        }
        let last = len as i32 - 1;
        self.selected = (self.selected as i32 + delta).clamp(0, last) as usize;
        self.clamp_view();
    }

    fn clamp_view(&mut self) {
        let len = self.view_len();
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

fn inspect_item(host: &dyn mod_api::ClientHost, stack: &mod_api::ItemStack) -> Vec<(String, String)> {
    let mut cards = Vec::new();
    let inventory = host.local_inventory();
    if let Some(slots) = inventory {
        let mut total = 0u64;
        for (slot, found) in slots.iter().enumerate() {
            if let Some(found) = found && found.item() == stack.item() && found.count() > 0 {
                total += u64::from(found.count());
                cards.push((format!("Inventory slot {slot}"), format!("×{}", found.count())));
            }
        }
        cards.push(("Inventory · same item ID".into(), format!("Total: {total}")));
    } else {
        cards.push(("Inventory".into(), "Unavailable".into()));
    }
    let Some(ids) = host.registry_entries("minecraft:data_component_type") else {
        cards.push(("Components".into(), "Component registry unavailable".into()));
        return cards;
    };
    let resource = mod_api::ItemResource::of(stack);
    let start = cards.len();
    for id in ids {
        let id = id.to_string();
        if let Some(key) = mod_api::ComponentId::new(&id) && let Some(value) = resource.value(host, &key) {
            cards.push((id, format!("{value:?}")));
        }
    }
    cards[start..].sort_unstable();
    cards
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
        press(&mut p, "key.keyboard.f1");
        assert!(!p.menu.iter().any(|row| row.action == MenuAction::Choose));
        press(&mut p, "key.keyboard.escape");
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
        p.items.push(PaletteItem { key: None, id: "minecraft:stone".into(), name: "Stone".into(), facts: ItemFacts::default() });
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
        assert!(p.answer_selected());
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

    const MOD: u32 = if cfg!(target_os = "macos") { 8 } else { 2 };

    fn menu(p: &mut Palette, filter: &str) -> Action {
        assert_eq!(p.key("key.keyboard.k", MOD), Action::None);
        assert!(matches!(p.stage, Stage::Menu));
        p.paste(filter);
        assert_eq!(p.menu.len(), 1, "{filter}");
        press(p, "key.keyboard.enter")
    }

    #[test]
    fn palette_answers_precede_matches_and_copy_full_output_only() {
        let mut p = Palette::new();
        p.paste("time"); settle(&mut p);
        assert!(p.has_answer() && p.answer_selected() && p.results.len() > 1);
        let example = p.calculation.as_ref().unwrap().example.clone().unwrap();
        press(&mut p, "key.keyboard.f1");
        assert!(!p.menu.iter().any(|r| matches!(r.action, MenuAction::Copy | MenuAction::Favorite | MenuAction::Hotkey)));
        press(&mut p, "key.keyboard.escape");
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert_eq!(p.query, example);
        settle(&mut p);
        let answer = p.calculation.clone().unwrap();
        let copy = answer.copy.unwrap();
        assert_ne!(copy, answer.title);
        assert_eq!(menu(&mut p, "Copy answer"), Action::CopyCalculation(copy.clone()));
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::CopyCalculation(copy));
        assert_eq!(p.key("key.keyboard.f", MOD), Action::None);
        let mut draw = crate::screens::mock::MockDraw::default();
        p.draw(&mut draw, SIZE, [0.0; 2], 0, ["", ""], None, &[]);
        assert!(draw.texts.iter().any(|(s, _, _)| s == &answer.title));
        assert!(draw.texts.iter().any(|(s, _, _)| !s.is_empty() && answer.detail.starts_with(s)));
    }

    #[test]
    fn native_calculation_requires_success_before_copy_and_ignores_stale_results() {
        let mut p = Palette::new();
        p.paste("map #ffffff"); settle(&mut p);
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        let Some(Request::Native(request)) = p.take_request() else { panic!() };
        p.native_result(&request, Err("Unavailable".into()));
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert_eq!(p.take_request(), Some(Request::Native(request.clone())));
        p.native_result(&request, Ok("title\nextra".into()));
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::CopyCalculation("title\nextra".into()));
        p.query = "brew: custom:potion".into(); p.refresh(); settle(&mut p);
        p.native_result(&request, Ok("stale".into()));
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert!(matches!(p.take_request(), Some(Request::Native(r)) if r.id == "brew"));
    }

    #[test]
    fn command_menu_copy_hotkey_filter_and_back_restore_parent() {
        let mut p = Palette::new();
        p.grid_mode = true;
        p.paste("settings"); settle(&mut p);
        p.key("key.keyboard.home", 0);
        let previous = p.results.clone();
        assert_eq!(menu(&mut p, "copy id"), Action::CopyCalculation("spotlight:settings".into()));
        assert_eq!(menu(&mut p, "SET HOTKEY"), Action::None);
        assert_eq!(p.take_request(), Some(Request::BindHotkey { id: "spotlight:settings".into(), title: "Settings".into() }));
        assert_eq!(menu(&mut p, "quick look"), Action::None);
        assert!(matches!(p.stage, Stage::Info));
        assert_eq!(p.details[0].1, "spotlight:settings");
        press(&mut p, "key.keyboard.space");
        assert_eq!((p.query.as_str(), p.cursor), ("settings", 0));
        assert_eq!(p.results, previous);
        press(&mut p, "key.keyboard.f1");
        assert_eq!(p.columns(), 1);
        press(&mut p, "key.keyboard.up");
        assert_eq!(p.selected, p.menu.len() - 1);
        p.paste("nothing matches");
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        press(&mut p, "key.keyboard.escape");
        assert!(p.overlay_open() && p.query.is_empty());
        press(&mut p, "key.keyboard.escape");
        assert_eq!(p.results, previous);
        assert_eq!(menu(&mut p, "back"), Action::None);
        assert_eq!(p.query, "settings");
    }

    #[test]
    fn item_menu_keeps_operator_query_and_disallows_binding() {
        let mut p = Palette::new();
        p.items = vec![item_fixture("demo:stone", "Stone", &["stack:64"])];
        p.paste("!mod:demo"); settle(&mut p);
        let cell = p.layout(SIZE).cell(0, 1);
        let point = [cell[0] + 1., cell[1] + 1.];
        p.context_menu(point, SIZE);
        assert!(!p.menu.iter().any(|row| row.action == MenuAction::Hotkey));
        assert_eq!(p.click(point, SIZE), Action::None);
        assert!(matches!(p.stage, Stage::Details(0)));
        p.ch('x');
        press(&mut p, "key.keyboard.escape");
        assert!(p.is_root());
        assert_eq!(p.query, "!mod:demo");
        assert_eq!(menu(&mut p, "copy item"), Action::CopyCalculation("demo:stone".into()));
        p.key("key.keyboard.h", MOD | 1);
        assert_eq!(p.take_request(), None);
        p.update_access(&crate::world::Snapshot::default());
        press(&mut p, "key.keyboard.f1");
        assert!(!p.menu.iter().any(|row| matches!(row.action, MenuAction::ItemCommand(_))));
        press(&mut p, "key.keyboard.escape");
        p.update_access(&crate::world::Snapshot { in_world: true, permission_level: Some(2), ..Default::default() });
        assert_eq!(menu(&mut p, "command_give"), Action::None);
        assert!(matches!(p.stage, Stage::Quantity(_, 0)));
    }

    #[test]
    fn action_menu_slash_copy_does_not_execute_or_edit_input() {
        let mut p = Palette::new();
        p.paste("/weather ");
        press(&mut p, "key.keyboard.down");
        assert_eq!(menu(&mut p, "copy command"), Action::CopyCalculation("/weather rain".into()));
        assert_eq!(p.query, "/weather ");
        assert_eq!(p.selected, 1);
        assert_eq!(press(&mut p, "key.keyboard.tab"), Action::None);
        assert_eq!(p.query, "/weather rain ");
    }

    #[test]
    fn setting_search_focus_and_favorite_restore_after_ranking() {
        let files = crate::storage::tests::MockFiles::new();
        let mut p = Palette::new();
        p.items.push(item_fixture("demo:stone", "Stone", &[]));
        p.load_preferences(&files).unwrap(); settle(&mut p);
        assert_eq!(p.results.len(), commands::catalog().len() + 1);
        p.paste("setting:*"); settle(&mut p);
        assert_eq!(p.results.len(), 12);
        for row in 0..p.results.len() {
            p.selected = row;
            assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
            let id = SETTINGS[row].0;
            let expected = if crate::palette_model::slider_setting(id) || id == "setting:hotkey" {
                Request::FocusSetting(id)
            } else { Request::AdjustSetting { id, direction: 1 } };
            assert_eq!(p.take_request(), Some(expected));
        }
        assert_eq!(menu(&mut p, "favorite"), Action::Favorite);
        p.toggle_favorite(&files).unwrap(); settle(&mut p);
        assert_eq!(Preferences::load(&files).unwrap().favorites, ["setting:hotkey"]);
        assert_eq!(p.selected, 0);
        assert_eq!(menu(&mut p, "unfavorite"), Action::Favorite);
        p.toggle_favorite(&files).unwrap(); settle(&mut p);
        assert_eq!(p.selected, SETTINGS.len() - 1);
        for query in ["UI scale", "setting:palette_size"] {
            p.query = query.into(); p.refresh(); settle(&mut p);
            assert_eq!(p.selected_item(), None);
            assert_eq!(menu(&mut p, "copy id"), Action::CopyCalculation("setting:palette_size".into()));
            let cell = p.layout(SIZE).cell(0, 1);
            assert_eq!(p.click([cell[0] + 1., cell[1] + 1.], SIZE), Action::None);
            assert_eq!(p.take_request(), Some(Request::FocusSetting("setting:palette_size")));
        }
    }

    #[test]
    fn inline_settings_arrows_preserve_input_grid_and_pending_search() {
        let mut p = Palette::new();
        p.paste("setting:palette_size"); settle(&mut p);
        press(&mut p, "key.keyboard.left");
        assert_eq!(p.take_request(), None, "input arrow edits caret");
        press(&mut p, "key.keyboard.down");
        let query = p.query.clone();
        for (key, modifiers, direction) in [
            ("key.keyboard.left", 0, -1), ("key.keyboard.right", 0, 1),
            ("key.keyboard.down", 4, -1), ("key.keyboard.up", 4, 1),
        ] {
            assert_eq!(p.key(key, modifiers), Action::None);
            assert_eq!(p.take_request(), Some(Request::AdjustSetting { id: "setting:palette_size", direction }));
            assert_eq!(p.query, query);
        }
        p.key("key.keyboard.left", 1);
        assert_eq!(p.take_request(), None, "Shift selects input");
        p.grid_mode = true;
        press(&mut p, "key.keyboard.right");
        assert_eq!(p.take_request(), None, "grid arrows navigate");
        p.key("key.keyboard.up", 4);
        assert!(matches!(p.take_request(), Some(Request::AdjustSetting { direction: 1, .. })));
        p.paste("animation");
        p.key("key.keyboard.up", 4);
        assert_eq!(p.take_request(), None, "pending results cannot adjust");
        settle(&mut p);
        p.query = "setting:hotkey".into(); p.refresh(); settle(&mut p);
        p.key("key.keyboard.up", 4);
        assert_eq!(p.take_request(), None);
        press(&mut p, "key.keyboard.enter");
        assert_eq!(p.take_request(), Some(Request::FocusSetting("setting:hotkey")));
    }

    #[test]
    fn inline_toggle_click_stays_in_palette() {
        let mut p = Palette::new();
        p.paste("setting:animations"); settle(&mut p);
        let cell = p.layout(SIZE).cell(0, 1);
        assert_eq!(p.click([cell[0] + 1., cell[1] + 1.], SIZE), Action::None);
        assert_eq!(p.take_request(), Some(Request::AdjustSetting { id: "setting:animations", direction: 1 }));
        assert!(p.is_root());
        assert_eq!(p.query, "setting:animations");
    }

    #[test]
    fn pending_search_is_not_actionable_and_latest_wins() {
        let mut p = Palette::new();
        p.query = "give".into();
        p.refresh();
        assert!(p.results.is_empty());
        p.key("key.keyboard.k", MOD);
        assert!(!p.overlay_open());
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

    fn item_fixture(id: &str, name: &str, metadata: &[&str]) -> PaletteItem {
        PaletteItem { key: None, id: id.into(), name: name.into(), facts: ItemFacts {
            metadata: metadata.iter().map(|s| (*s).into()).collect(),
            cards: vec![("Max stack".into(), "64".into())], summary: Some("Stack 64".into()),
        } }
    }

    #[test]
    fn operators_filter_before_ranking_and_preserve_item_dispatch() {
        let mut p = Palette::new();
        p.items = vec![
            item_fixture("minecraft:stone", "Stone", &["tool:pickaxe", "light:0", "stack:64"]),
            item_fixture("minecraft:diamond_ore", "Diamond Ore", &["tool:pickaxe", "tier:iron", "light:0", "stack:64"]),
            item_fixture("create:brass_ingot", "Brass Ingot", &["stack:64"]),
            item_fixture("minecraft:apple", "Apple", &["is:food", "stack:64"]),
            item_fixture("minecraft:torch", "Torch", &["light:14", "stack:64"]),
        ];
        let base = commands::catalog().len();
        for (query, expected) in [
            ("!mod:create", vec![base + 2]),
            ("!tool:pickaxe tier:iron diamond", vec![base + 1]),
            ("!light:>=12 torch", vec![base + 4]),
            ("!is:food -mod:create", vec![base + 3]),
            ("!mod:create ", vec![base + 2]),
            ("!stack:16", vec![]),
        ] {
            p.query = query.into(); p.refresh(); settle(&mut p);
            assert!(p.search_error.is_none(), "{query}");
            assert!(p.suggestions.is_empty(), "{query}");
            assert_eq!(p.results, expected, "{query}");
        }
        p.query = "!-mod:create".into(); p.refresh(); settle(&mut p);
        assert!(p.results.contains(&0), "exclusion-only filters keep matching commands, like Java");
        assert!(!p.results.contains(&(base + 2)));
        p.query = "!mod:create".into(); p.refresh(); settle(&mut p);
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert!(matches!(p.stage, Stage::Actions(2)));
        let copy = commands::catalog().iter().position(|c| c.name == "copy_item_id").unwrap();
        assert_eq!(p.activate(copy), Action::ItemCommand { index: copy, item: "create:brass_ingot".into(), quantity: 1 });
    }

    #[test]
    fn operators_complete_click_tab_exclusion_and_caret_without_execution() {
        let mut p = Palette::new();
        p.grid_mode = true;
        p.query = "!".into(); p.refresh();
        assert_eq!(p.suggestions.len(), 9);
        assert_eq!(p.columns(), 1);
        assert_eq!(press(&mut p, "key.keyboard.down"), Action::None);
        assert_eq!(p.selected, 1);
        press(&mut p, "key.keyboard.tab");
        assert_eq!(p.query, "!tool:");
        assert_eq!(p.suggestions, ["!tool:pickaxe", "!tool:axe", "!tool:shovel", "!tool:hoe"]);
        let r = p.layout(SIZE).cell(0, 1);
        assert_eq!(p.click([r[0] + 1.0, r[1] + 1.0], SIZE), Action::None);
        assert_eq!(p.query, "!tool:pickaxe ");
        assert!(p.suggestions.is_empty());
        p.query = "!-tier:di stone".into(); p.refresh(); p.sync_edit();
        p.cursor = 9; p.anchor = 9;
        press(&mut p, "key.keyboard.tab");
        assert_eq!(p.query, "!-tier:diamond  stone");
        assert_eq!(p.cursor, 15);
        assert_eq!(p.anchor, p.cursor);
        p.query = "!is:f".into(); p.refresh();
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert_eq!(p.query, "!is:food ");
    }

    #[test]
    fn operator_errors_cancel_old_results_and_items_picker_supports_filters() {
        let mut p = Palette::new();
        p.items = vec![item_fixture("minecraft:torch", "Torch", &["light:14", "stack:64"])];
        p.query = "!light:14".into(); p.refresh();
        p.query = "!light:16".into(); p.refresh(); settle(&mut p);
        assert!(p.results.is_empty());
        assert_eq!(p.search_error.as_deref(), Some("light: must be between 0 and 15"));
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        let give = commands::catalog().iter().position(|c| c.name == "command_give").unwrap();
        p.stage = Stage::Items(give);
        p.query = "!light:>=12 torch".into(); p.refresh(); settle(&mut p);
        assert_eq!(p.results, [commands::catalog().len()]);
        press(&mut p, "key.keyboard.enter");
        assert!(matches!(p.stage, Stage::Quantity(_, 0)));
    }

    #[test]
    fn item_information_is_read_only_scrollable_and_returns_to_actions() {
        let mut p = Palette::new();
        p.items = vec![item_fixture("minecraft:stone", "Stone", &["stack:64"])];
        p.items[0].facts.cards = (0..20).map(|i| (format!("Fact {i}"), i.to_string())).collect();
        p.results = vec![commands::catalog().len()];
        p.grid_mode = true;
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        assert_eq!(p.key("key.keyboard.i", primary), Action::None);
        assert!(matches!(p.stage, Stage::Details(0)));
        assert_eq!(p.columns(), 1);
        assert_eq!(p.rows_shown(), VISIBLE);
        p.paste("ignored");
        assert!(p.query.is_empty());
        press(&mut p, "key.keyboard.page.down");
        assert_eq!(p.selected, VISIBLE);
        assert!(p.scroll > 0);
        assert_eq!(press(&mut p, "key.keyboard.enter"), Action::None);
        assert_eq!(press(&mut p, "key.keyboard.escape"), Action::None);
        assert!(matches!(p.stage, Stage::Actions(0)));
    }

    #[test]
    fn item_search_and_actions() {
        let mut p = Palette::new();
        for id in ["minecraft:diamond", "example:widget"] {
            p.items.push(PaletteItem { key: None, id: id.into(), name: if id.ends_with("diamond") { "Diamond" } else { "Widget" }.into(), facts: ItemFacts::default() });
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
        assert_eq!(menu(&mut p, "copy command"), Action::CopyCalculation("/customunique".into()));
        p.key("key.keyboard.h", MOD | 1);
        assert_eq!(p.take_request(), Some(Request::BindHotkey { id: "server:customunique".into(), title: "customunique".into() }));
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
        let len = commands::catalog().len();
        for _ in 0..len {
            assert_eq!(press(&mut p, "key.keyboard.down"), Action::None);
        }
        assert_eq!(p.selected, len - 1);
        assert_eq!(p.scroll, len - VISIBLE);
    }

    #[test]
    fn up_clamps_at_zero() {
        let mut p = Palette::new();
        for _ in 0..commands::catalog().len() {
            press(&mut p, "key.keyboard.down");
        }
        for _ in 0..commands::catalog().len() {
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
        let mut p = Palette::new();
        p.query = "!".into(); p.refresh();
        draw.0.clear();
        p.draw(&mut draw, SIZE, [0.0; 2], 0, ["", ""], None, &[]);
        assert!(draw.0.iter().any(|(text, _)| text == "!mod:minecraft food"));
        p.query = "!light:16".into(); p.refresh();
        draw.0.clear();
        p.draw(&mut draw, SIZE, [0.0; 2], 0, ["", ""], None, &[]);
        assert!(draw.0.iter().any(|(text, _)| text == "light: must be between 0 and 15"));
        p.items = vec![item_fixture("minecraft:stone", "Stone", &["stack:64"])];
        p.stage = Stage::Details(0); p.query.clear(); p.refresh();
        draw.0.clear();
        p.draw(&mut draw, SIZE, [0.0; 2], 0, ["", ""], None, &[]);
        assert!(draw.0.iter().any(|(text, _)| text == "Item information"));
        assert!(draw.0.iter().any(|(text, _)| text == "Max stack"));
        assert!(draw.0.iter().any(|(text, _)| text == "64"));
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
