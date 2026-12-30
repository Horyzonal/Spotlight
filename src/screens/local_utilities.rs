//! Coordinator-owned screen: route key/ch/click/scroll/draw, paste clipboard in
//! the input hook, call drain_host_input(host), then drain pending_clipboard. Screenshot capture requires a
//! mutable ClientHost: drain pending_screenshot in client_tick_post; folder-open
//! may run in the input hook. refresh_world must run before input/save actions.
use mod_api::ConfigFiles;
use crate::{calculator, storage::SavedLocation, utilities::{self, LocalNote, LocalNoteKind, LocalNotes, LocalLocationFormat}, world};
use super::{List, Row, ScreenAction, button, button_row, draw_panel, error_line, fit, in_rect, list_panel, panel_rect, screen_bg, title, TEXT, MUTED};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LocalUtilitiesTab { Deaths, Screenshots, Players, World, Locations, Calculators }
impl LocalUtilitiesTab {
    pub const ALL: [Self; 6] = [Self::Deaths, Self::Screenshots, Self::Players, Self::World, Self::Locations, Self::Calculators];
    pub fn command(self) -> &'static str { match self { Self::Deaths => "death_history", Self::Screenshots => "screenshots", Self::Players => "player_notes", Self::World => "world_notes", Self::Locations => "copy_location_formats", Self::Calculators => "calculators" } }
    pub fn title(self) -> &'static str { match self { Self::Deaths => "Death history", Self::Screenshots => "Screenshots", Self::Players => "Player notes", Self::World => "World notes", Self::Locations => "Copy location formats", Self::Calculators => "Calculators" } }
    pub fn from_command(id: &str) -> Option<Self> { let id = id.strip_prefix("spotlight:").unwrap_or(id); Self::ALL.into_iter().find(|t| t.command() == id) }
    pub fn menu_safe(self) -> bool { matches!(self, Self::Screenshots | Self::Calculators) }
}
#[derive(Clone, Default)]
struct Draft { text: String, anchor: usize, cursor: usize }
impl Draft {
    fn new(text: String) -> Self { let cursor = text.len(); Self { text, anchor: cursor, cursor } }
    fn range(&self) -> std::ops::Range<usize> { self.anchor.min(self.cursor)..self.anchor.max(self.cursor) }
    fn insert(&mut self, value: &str, limit: usize) -> bool {
        let range = self.range();
        if self.text.encode_utf16().count() - self.text[range.clone()].encode_utf16().count() + value.encode_utf16().count() > limit { return false; }
        let cursor = range.start + value.len(); self.text.replace_range(range, value); self.anchor = cursor; self.cursor = cursor; true
    }
    fn backspace(&mut self) { if self.anchor == self.cursor { self.anchor = self.text[..self.cursor].char_indices().next_back().map_or(0, |(i, _)| i); } self.insert("", usize::MAX); }
    fn delete(&mut self) { if self.anchor == self.cursor { self.anchor = self.cursor + self.text[self.cursor..].chars().next().map_or(0, char::len_utf8); } self.insert("", usize::MAX); }
    fn move_cursor(&mut self, key: &str, shift: bool) {
        self.cursor = match key {
            "key.keyboard.left" => if !shift && self.anchor != self.cursor { self.range().start } else { self.text[..self.cursor].char_indices().next_back().map_or(0, |(i, _)| i) },
            "key.keyboard.right" => if !shift && self.anchor != self.cursor { self.range().end } else { self.cursor + self.text[self.cursor..].chars().next().map_or(0, char::len_utf8) },
            "key.keyboard.up" | "key.keyboard.down" => {
                let start = self.text[..self.cursor].rfind('\n').map_or(0, |i| i + 1);
                let column = self.text[start..self.cursor].chars().count();
                let target = if key == "key.keyboard.up" {
                    if start == 0 { None } else { Some(self.text[..start - 1].rfind('\n').map_or(0, |i| i + 1)) }
                } else { self.text[self.cursor..].find('\n').map(|i| self.cursor + i + 1) };
                target.map_or(self.cursor, |pos| {
                    let line = self.text[pos..].split('\n').next().unwrap_or("");
                    pos + line.char_indices().nth(column).map_or(line.len(), |(i, _)| i)
                })
            }
            "key.keyboard.home" => self.text[..self.cursor].rfind('\n').map_or(0, |i| i + 1),
            "key.keyboard.end" => self.text[self.cursor..].find('\n').map_or(self.text.len(), |i| self.cursor + i),
            _ => self.cursor,
        };
        if !shift { self.anchor = self.cursor; }
    }
}
enum Mode {
    List,
    Details(LocalNote),
    Edit { original: LocalNote, draft: Draft, fresh: bool },
    Search(Draft),
    PlayerUuid(Draft),
    Coordinates(Draft),
    Location(SavedLocation),
    Calculator { id: String, draft: Draft, output: Option<String>, pending: bool },
    Discard(Box<Mode>),
}
#[derive(Clone)]
enum Action { Tab(LocalUtilitiesTab), Search, Refresh, Back, NewWorld(bool), Coordinates, PlayerUuid, Player(String, String), Note(LocalNote), Edit, CopyNote, Location(SavedLocation), Format(LocalLocationFormat), Teleport, Screenshot, OpenScreenshots, Calculator(String), Keep, Discard }

pub struct LocalUtilitiesScreen {
    files: &'static dyn ConfigFiles,
    scope: Option<String>,
    store: Option<LocalNotes>,
    tab: LocalUtilitiesTab,
    mode: Mode,
    list: List,
    actions: Vec<Action>,
    query: String,
    current: Option<SavedLocation>,
    looked: Option<SavedLocation>,
    saved: Vec<SavedLocation>,
    world_ok: bool,
    players: Vec<(String, String)>,
    load_players: bool,
    pending_deaths: usize,
    preview: bool,
    scroll_line: usize,
    max_scroll: std::cell::Cell<usize>,
    error: Option<String>,
    pub pending_clipboard: Option<String>,
    pub pending_paste: bool,
    pub pending_screenshot: bool,
    pub pending_open_screenshots: bool,
}
impl LocalUtilitiesScreen {
    pub fn new(files: &'static dyn ConfigFiles, scope: Option<String>, tab: LocalUtilitiesTab, snap: &world::Snapshot) -> Self {
        let (store, error) = match scope.as_deref().map(|s| LocalNotes::load(files, s)) { Some(Ok(s)) => (Some(s), None), Some(Err(e)) => (None, Some(format!("Cannot load notes; saves disabled: {e}"))), None => (None, None) };
        let mut s = Self { files, scope: scope.clone(), store, tab, mode: Mode::List, list: List::new(vec![]), actions: vec![], query: String::new(), current: None, looked: None, saved: vec![], world_ok: false, players: Vec::new(), load_players: true, pending_deaths: 0, preview: false, scroll_line: 0, max_scroll: std::cell::Cell::new(0), error, pending_clipboard: None, pending_paste: false, pending_screenshot: false, pending_open_screenshots: false };
        s.refresh_world(scope.as_deref(), snap); s.rebuild(); s
    }
    /// Pass the live connection scope, not the scope captured when opening the screen.
    pub fn refresh_world(&mut self, scope: Option<&str>, snap: &world::Snapshot) {
        let was_ok = self.world_ok;
        self.world_ok = snap.in_world && scope.is_some() && scope == self.scope.as_deref();
        let previous = (self.current.take(), self.looked.take());
        if !self.world_ok {
            if was_ok {
                self.players.clear();
                self.load_players = true;
                self.query.clear();
                self.error = None;
                self.pending_clipboard = None;
                self.pending_paste = false;
                if let Mode::Calculator { pending, output, .. } = &mut self.mode { *pending = false; *output = None; }
                self.rebuild();
            }
            return;
        }
        if let (Some(pos), Some(dimension), Some(scope)) = (snap.position, &snap.dimension, &self.scope) {
            let location = SavedLocation { id: "current".into(), name: "Current location".into(), x: pos[0], y: pos[1], z: pos[2], dimension: dimension.clone(), scope: scope.clone() };
            self.current = Some(location.clone());
            if let Some((p, _)) = &snap.target_block { self.looked = Some(SavedLocation { id: "looked".into(), name: "Looked-at block".into(), x: p[0] as f64, y: p[1] as f64, z: p[2] as f64, ..location }); }
        }
        if !was_ok || (self.tab == LocalUtilitiesTab::Locations && matches!(self.mode, Mode::List)
            && (previous.0 != self.current || previous.1 != self.looked)) { self.rebuild(); }
    }
    /// Call on opening and after input. Only explicit submissions run native calculations.
    pub fn drain_host_input(&mut self, host: &dyn mod_api::ClientHost) {
        if self.tab == LocalUtilitiesTab::Players && self.world_ok && self.load_players && matches!(self.mode, Mode::List) {
            self.load_players = false;
            let players = host.local_player().and_then(|_| host.client_session().client_tab_list())
                .map(|tab| tab.entries.into_iter().take(4096).filter_map(|entry| {
                    crate::storage::text(&entry.name, "Player label", 128).ok()?;
                    Some((utilities::uuid_string(entry.uuid), entry.name))
                }).collect::<Vec<_>>()).unwrap_or_default();
            if self.players != players { self.players = players; self.rebuild(); }
        }
        let Mode::Calculator { id, draft, output, pending } = &mut self.mode else { return; };
        if !std::mem::take(pending) { return; }
        let result = match id.as_str() {
            "brew" => utilities::brewing_path(host, &draft.text),
            "map" if host.local_player().is_none() => Err("Join a world for block colors".into()),
            "map" => utilities::map_colors(host, &draft.text).map_err(|e| e.to_string()),
            _ => return,
        };
        match result {
            Ok(text) => { *output = Some(text); self.error = None; }
            Err(e) => { *output = None; self.error = Some(e); }
        }
    }
    /// Call at open and after each nonempty flush, including immediate success (0 pending).
    /// Never refresh an open editor's conflict snapshot.
    pub fn set_pending_deaths(&mut self, count: usize) {
        self.pending_deaths = count;
        if self.tab == LocalUtilitiesTab::Deaths && matches!(self.mode, Mode::List) && self.world_ok { self.refresh(); }
    }
    /// Optional coordinator-provided saved locations; only the current scope is displayed.
    pub fn set_locations(&mut self, locations: Vec<SavedLocation>) { self.saved = locations.into_iter().filter(|l| Some(&l.scope) == self.scope.as_ref()).collect(); self.rebuild(); }
    fn world_check(&self) -> Result<(), String> { if self.world_ok { Ok(()) } else { Err("World changed or unavailable; close and reopen local utilities".into()) } }
    fn add(rows: &mut Vec<Row>, actions: &mut Vec<Action>, label: impl Into<String>, action: Action) { rows.push(Row::Buttons(vec![label.into()])); actions.push(action); }
    fn rebuild(&mut self) {
        let mut rows = Vec::new(); let mut actions = Vec::new();
        match &self.mode {
            Mode::List => {
                rows.push(Row::Buttons(LocalUtilitiesTab::ALL.iter().map(|t| t.title().into()).collect())); actions.extend(LocalUtilitiesTab::ALL.map(Action::Tab));
                rows.push(Row::Buttons(vec![format!("Search: {}", if self.query.is_empty() { "all" } else { &self.query }), "Refresh".into(), "Back".into()])); actions.extend([Action::Search, Action::Refresh, Action::Back]);
                if !self.tab.menu_safe() && !self.world_ok { rows.push(Row::Label("Join the original world/server; reopen after changing worlds".into())); }
                else { match self.tab {
                    LocalUtilitiesTab::Screenshots => {
                        rows.push(Row::Label("Native screenshot library browsing/preview/rename unavailable in this SDK".into()));
                        Self::add(&mut rows, &mut actions, "Capture screenshot", Action::Screenshot);
                        Self::add(&mut rows, &mut actions, "Open screenshots folder", Action::OpenScreenshots);
                    }
                    LocalUtilitiesTab::Calculators => { for tool in calculator::TOOLS { if self.matches(&format!("{} {} {}", tool.id, tool.title, tool.syntax)) { Self::add(&mut rows, &mut actions, tool.title, Action::Calculator(tool.id.into())); } } }
                    LocalUtilitiesTab::Locations => {
                        for l in self.current.iter().chain(self.looked.iter()).chain(self.saved.iter()) { if self.matches(&format!("{} {}", l.name, l.dimension)) { Self::add(&mut rows, &mut actions, format!("{} · {}", l.name, LocalLocationFormat::Dimension.format(l).unwrap_or_default()), Action::Location(l.clone())); } }
                    }
                    tab => {
                        if tab == LocalUtilitiesTab::World {
                            for (label, action) in [("New note here", Action::NewWorld(false)), ("At looked block", Action::NewWorld(true)), ("At coordinates", Action::Coordinates)] { Self::add(&mut rows, &mut actions, label, action); }
                        } else if tab == LocalUtilitiesTab::Players {
                            Self::add(&mut rows, &mut actions, "Enter player UUID (no online lookup)", Action::PlayerUuid);
                            for (id, label) in &self.players {
                                if self.matches(&format!("{label} {id}")) {
                                    Self::add(&mut rows, &mut actions, format!("{} · {id}", label.replace('§', "�")), Action::Player(id.clone(), label.clone()));
                                }
                            }
                        } else { rows.push(Row::Label(format!("Observed deaths only · pending saves: {}", self.pending_deaths))); }
                        let kind = match tab { LocalUtilitiesTab::World => LocalNoteKind::World, LocalUtilitiesTab::Players => LocalNoteKind::Player, _ => LocalNoteKind::Death };
                        if let Some(store) = &self.store {
                            let notes = store.list(kind); let mut count = 0;
                            for note in notes { let location = note.location.as_ref().and_then(|l| LocalLocationFormat::Dimension.format(l).ok()).unwrap_or_default();
                                if self.matches(&format!("{} {} {} {} {}", note.text, note.label, note.player.as_deref().unwrap_or(""), location, note.time)) {
                                    count += 1; let safe: String = utilities::parse_markdown(&note.text).iter().map(|r| r.text.replace('\n', " ")).collect();
                                    Self::add(&mut rows, &mut actions, format!("{} · {} · {safe} {location}", note.time, note.label.replace('§', "�")), Action::Note(note));
                                }
                            }
                            rows.push(Row::Label(format!("{count} results · timestamps are Unix milliseconds")));
                        }
                    }
                } }
            }
            Mode::Details(note) => {
                rows.push(Row::Label(format!("Unix milliseconds: {} · {}", note.time, note.label.replace('§', "�"))));
                if let Some(p) = &note.player { rows.push(Row::Label(p.clone())); }
                if note.kind != LocalNoteKind::Death { Self::add(&mut rows, &mut actions, "Edit note", Action::Edit); }
                Self::add(&mut rows, &mut actions, "Copy literal note", Action::CopyNote);
                if let Some(l) = &note.location { Self::add(&mut rows, &mut actions, "Coordinate actions", Action::Location(l.clone())); }
                Self::add(&mut rows, &mut actions, "Back", Action::Back);
            }
            Mode::Location(l) => {
                rows.push(Row::Label(LocalLocationFormat::Dimension.format(l).unwrap_or_default()));
                for (label, format) in [("Copy coordinates", LocalLocationFormat::Coordinates), ("Copy coordinates + dimension", LocalLocationFormat::Dimension), ("Copy Xaero waypoint", LocalLocationFormat::Xaero), ("Copy JourneyMap waypoint", LocalLocationFormat::JourneyMap)] { Self::add(&mut rows, &mut actions, label, Action::Format(format)); }
                Self::add(&mut rows, &mut actions, "Open teleport command in chat (not sent)", Action::Teleport);
                Self::add(&mut rows, &mut actions, "Back", Action::Back);
            }
            Mode::Discard(_) => { rows.push(Row::Label("Unsaved note. Discard changes?".into())); Self::add(&mut rows, &mut actions, "Keep editing", Action::Keep); Self::add(&mut rows, &mut actions, "Discard changes", Action::Discard); }
            _ => (),
        }
        self.list.set_rows(rows); self.actions = actions;
    }
    fn matches(&self, s: &str) -> bool { s.to_lowercase().contains(&self.query.to_lowercase()) }
    fn refresh(&mut self) {
        self.load_players = true;
        if !self.world_ok { self.rebuild(); return; }
        if let Some(scope) = &self.scope {
            let result = if let Some(store) = &mut self.store { store.refresh(self.files) } else { LocalNotes::load(self.files, scope).map(|s| self.store = Some(s)) };
            if let Err(e) = result { self.error = Some(format!("Refresh failed; original data preserved: {e}")); } else { self.error = None; }
        }
        self.rebuild();
    }
    fn edit_new(&mut self, mut location: SavedLocation) -> Result<(), String> {
        self.world_check()?;
        if self.store.is_none() { return Err("Notes unavailable; refresh before starting a new note".into()); }
        location.name = "World note".into();
        self.mode = Mode::Edit { original: LocalNote { id: utilities::new_note_id(), kind: LocalNoteKind::World, text: String::new(), time: utilities::now_millis(), location: Some(location), player: None, label: String::new() }, draft: Draft::default(), fresh: true }; Ok(())
    }
    fn edit_player(&mut self, id: &str, label: &str) -> Result<(), String> {
        self.world_check()?;
        let id = utilities::canonical_uuid(id).map_err(|e| e.to_string())?;
        let store = self.store.as_ref().ok_or("Notes unavailable; refresh first")?;
        let existing = store.get(&id);
        let original = existing.cloned().unwrap_or_else(|| LocalNote { id: id.clone(), kind: LocalNoteKind::Player, text: String::new(), time: utilities::now_millis(), location: None, player: Some(id.clone()), label: if label.is_empty() { id } else { label.into() } });
        if original.kind != LocalNoteKind::Player { return Err("UUID already belongs to another note kind".into()); }
        self.mode = Mode::Edit { draft: Draft::new(original.text.clone()), original, fresh: existing.is_none() };
        Ok(())
    }
    fn run(&mut self, action: Action) -> ScreenAction {
        self.error = None;
        self.preview = false;
        self.scroll_line = 0;
        let result: Result<ScreenAction, String> = (|| { Ok(match action {
            Action::Tab(tab) => { self.tab = tab; self.query.clear(); if self.world_ok && matches!(tab, LocalUtilitiesTab::Deaths | LocalUtilitiesTab::World | LocalUtilitiesTab::Players) { self.refresh(); return Ok(ScreenAction::None); } ScreenAction::None }
            Action::Search => { self.mode = Mode::Search(Draft::new(self.query.clone())); ScreenAction::None }
            Action::Refresh => { self.refresh(); return Ok(ScreenAction::None); }
            Action::Back => {
                if matches!(self.mode, Mode::List) { return Ok(ScreenAction::Back); }
                self.mode = Mode::List;
                if self.world_ok && matches!(self.tab, LocalUtilitiesTab::Deaths | LocalUtilitiesTab::World | LocalUtilitiesTab::Players) {
                    self.refresh(); return Ok(ScreenAction::None);
                }
                ScreenAction::None
            }
            Action::NewWorld(looked) => { let l = if looked { self.looked.clone() } else { self.current.clone() }.ok_or("Location unavailable; look at a loaded block within reach")?; self.edit_new(l)?; ScreenAction::None }
            Action::Coordinates => { self.world_check()?; self.mode = Mode::Coordinates(Draft::default()); ScreenAction::None }
            Action::PlayerUuid => { self.world_check()?; self.mode = Mode::PlayerUuid(Draft::default()); ScreenAction::None }
            Action::Player(id, label) => { self.edit_player(&id, &label)?; ScreenAction::None }
            Action::Note(note) => { self.world_check()?; self.mode = Mode::Details(note); ScreenAction::None }
            Action::Edit => { self.world_check()?; if let Mode::Details(n) = &self.mode { self.mode = Mode::Edit { original: n.clone(), draft: Draft::new(n.text.clone()), fresh: false }; } ScreenAction::None }
            Action::CopyNote => { self.world_check()?; if let Mode::Details(n) = &self.mode { self.pending_clipboard = Some(n.text.clone()); } ScreenAction::None }
            Action::Location(l) => { self.world_check()?; self.mode = Mode::Location(l); ScreenAction::None }
            Action::Format(f) => { self.world_check()?; if let Mode::Location(l) = &self.mode { self.pending_clipboard = Some(f.format(l).map_err(|e| e.to_string())?); } ScreenAction::None }
            Action::Teleport => { self.world_check()?; if let (Mode::Location(l), Some(current)) = (&self.mode, &self.current) { ScreenAction::OpenChat(utilities::teleport_command(l, &current.dimension).map_err(|e| e.to_string())?) } else { ScreenAction::None } }
            Action::Screenshot => { self.pending_screenshot = true; ScreenAction::None }
            Action::OpenScreenshots => { self.pending_open_screenshots = true; ScreenAction::None }
            Action::Calculator(id) => { let tool = calculator::TOOLS.iter().find(|t| t.id == id).ok_or("Unknown calculator")?; self.mode = Mode::Calculator { id, draft: Draft::new(tool.example.into()), output: None, pending: false }; ScreenAction::None }
            Action::Keep => { if let Mode::Discard(mode) = std::mem::replace(&mut self.mode, Mode::List) { self.mode = *mode; } ScreenAction::None }
            Action::Discard => { self.mode = Mode::List; ScreenAction::None }
        }) })();
        self.rebuild(); match result { Ok(a) => a, Err(e) => { self.error = Some(e); ScreenAction::None } }
    }
    fn save(&mut self) {
        let result: Result<(), String> = (|| {
            self.world_check()?;
            let Mode::Edit { original, draft, fresh } = &self.mode else { return Ok(()); };
            let store = self.store.as_mut().ok_or("Cannot save: notes failed to load; refresh first")?;
            if *fresh && store.get(&original.id).is_some() { return Err("Note ID collision; reopen editor".into()); }
            // Refreshing elsewhere must not turn a stale open editor into a blind overwrite.
            if !*fresh && store.get(&original.id) != Some(original) { return Err("Note changed; reopen editor after refresh. Draft retained.".into()); }
            let mut note = original.clone(); note.text = draft.text.clone(); note.time = utilities::now_millis();
            store.put(self.files, note.clone()).map_err(|e| e.to_string())?;
            self.preview = false; self.scroll_line = 0;
            self.mode = Mode::Details(note); Ok(())
        })();
        match result { Ok(()) => self.error = None, Err(e) => self.error = Some(e) } self.rebuild();
    }
    fn draft_changed(&mut self) {
        self.error = None;
        self.scroll_line = 0;
        if let Mode::Calculator { output, pending, .. } = &mut self.mode {
            *output = None;
            *pending = false;
            self.pending_clipboard = None;
        }
    }
    fn draft(&mut self) -> Option<(&mut Draft, usize, bool)> {
        match &mut self.mode {
            Mode::Edit { draft, .. } => Some((draft, utilities::MAX_TEXT_LENGTH, true)),
            Mode::Search(d) => Some((d, 256, false)), Mode::PlayerUuid(d) => Some((d, 36, false)), Mode::Coordinates(d) => Some((d, 256, false)),
            Mode::Calculator { draft, .. } => Some((draft, 32768, false)), _ => None,
        }
    }
    pub fn paste(&mut self, value: Option<String>) {
        self.pending_paste = false;
        if self.preview || (!self.tab.menu_safe() && !self.world_ok) { return; }
        let Some(value) = value else { self.error = Some("Clipboard unavailable".into()); return; };
        if let Some((draft, limit, multiline)) = self.draft() {
            if value.len() > limit * 3 || value.chars().any(|c| c.is_control() && !(multiline && c == '\n')) || !draft.insert(&value, limit) {
                self.error = Some("Invalid clipboard controls or draft limit exceeded; draft preserved".into());
            } else { self.draft_changed(); }
        }
    }
    pub fn ch(&mut self, c: char) {
        if c.is_control() || self.preview || (!self.tab.menu_safe() && !self.world_ok) { return; }
        if let Some((draft, limit, _)) = self.draft() {
            if draft.insert(&c.to_string(), limit) { self.draft_changed(); }
            else { self.error = Some(format!("Draft limit: {limit} UTF-16 units")); }
        }
    }
    fn format_selection(&mut self, marker: &str) {
        if self.preview { return; }
        if let Mode::Edit { draft, .. } = &mut self.mode {
            let anchor = draft.text[..draft.anchor].encode_utf16().count(); let cursor = draft.text[..draft.cursor].encode_utf16().count();
            match utilities::wrap_markdown(&draft.text, anchor, cursor, marker) {
                Ok(e) => { let byte = |units| { let mut n = 0; e.text.char_indices().find_map(|(i, c)| { if n == units { Some(i) } else { n += c.len_utf16(); None } }).unwrap_or(e.text.len()) }; let a = byte(e.anchor); let c = byte(e.cursor); *draft = Draft { text: e.text, anchor: a, cursor: c }; }
                Err(e) => self.error = Some(e.to_string()),
            }
        }
    }
    fn submit(&mut self) {
        let result: Result<(), String> = (|| {
            match &self.mode {
                Mode::Search(d) => { self.query = d.text.clone(); self.mode = Mode::List; }
                Mode::Coordinates(d) => {
                    self.world_check()?; let values = d.text.split(|c: char| c.is_whitespace() || c == ',').filter(|s| !s.is_empty()).map(str::parse::<f64>).collect::<Result<Vec<_>, _>>().map_err(|_| "Expected X Y Z or X, Y, Z")?;
                    if values.len() != 3 || !values.iter().all(|n| n.is_finite()) { return Err("Expected three finite coordinates".into()); }
                    let mut l = self.current.clone().ok_or("Current dimension unavailable")?; l.x = values[0]; l.y = values[1]; l.z = values[2]; self.edit_new(l)?;
                }
                Mode::PlayerUuid(d) => self.edit_player(&d.text.clone(), "")?,
                Mode::Calculator { output: Some(result), .. } => self.pending_clipboard = Some(result.clone()),
                Mode::Calculator { .. } => {
                    if let Mode::Calculator { id, draft, output, pending } = &mut self.mode {
                        self.scroll_line = 0;
                        if matches!(id.as_str(), "brew" | "map") { *pending = true; }
                        else { *output = Some(calculator::calculate(id, &draft.text)?); }
                    }
                }
                _ => (),
            } Ok(())
        })();
        match result { Ok(()) => self.error = None, Err(e) => self.error = Some(e) } self.rebuild();
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let primary = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0 && modifiers & 4 == 0;
        let shift = modifiers & 1 != 0;
        if key == "key.keyboard.escape" {
            if self.preview { self.preview = false; self.scroll_line = 0; return ScreenAction::None; }
            match &self.mode {
                Mode::Edit { original, draft, .. } if original.text != draft.text => { let mode = std::mem::replace(&mut self.mode, Mode::List); self.mode = Mode::Discard(Box::new(mode)); self.list.sel = 0; self.rebuild(); return ScreenAction::None; }
                Mode::Discard(_) => return self.run(Action::Keep),
                _ => return self.run(Action::Back),
            }
        }
        if self.private_view_blocked() { self.error = Some("World changed; return to the original world or press Esc".into()); return ScreenAction::None; }
        if primary && !shift && matches!(self.mode, Mode::Edit { .. }) {
            if key == "key.keyboard.s" { self.save(); return ScreenAction::None; }
            if key == "key.keyboard.p" { self.preview = !self.preview; self.scroll_line = 0; return ScreenAction::None; }
        }
        if self.scrollable_text() && matches!(key, "key.keyboard.page.up" | "key.keyboard.page.down") {
            self.move_text(if key == "key.keyboard.page.up" { -5 } else { 5 }); return ScreenAction::None;
        }
        if self.preview { return ScreenAction::None; }
        if primary && !shift && matches!(key, "key.keyboard.b" | "key.keyboard.i") { self.format_selection(if key == "key.keyboard.b" { "**" } else { "_" }); return ScreenAction::None; }
        if self.draft().is_some() {
            if primary && key == "key.keyboard.v" { self.pending_paste = true; return ScreenAction::None; }
            if primary && matches!(key, "key.keyboard.c" | "key.keyboard.x") {
                let text = if let Some((d, _, _)) = self.draft() { let value = d.text[d.range()].to_string(); if key == "key.keyboard.x" { d.insert("", usize::MAX); } value } else { String::new() };
                if !text.is_empty() {
                    if key == "key.keyboard.x" { self.draft_changed(); }
                    self.pending_clipboard = Some(text);
                }
                return ScreenAction::None;
            }
            if matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter") {
                if matches!(self.mode, Mode::Edit { .. }) { if primary { self.save(); } else if let Some((d, limit, _)) = self.draft() { if d.insert("\n", limit) { self.draft_changed(); } else { self.error = Some("Note limit: 8192 UTF-16 units".into()); } } }
                else { self.submit(); } return ScreenAction::None;
            }
            if let Some((d, _, _)) = self.draft() { match key {
                "key.keyboard.a" if primary => { d.anchor = 0; d.cursor = d.text.len(); }
                "key.keyboard.backspace" => d.backspace(), "key.keyboard.delete" => d.delete(),
                "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end" | "key.keyboard.up" | "key.keyboard.down" => d.move_cursor(key, shift), _ => (),
            } }
            if matches!(key, "key.keyboard.backspace" | "key.keyboard.delete") { self.draft_changed(); }
            return ScreenAction::None;
        }
        if let Some(i) = self.list.key(key) { if let Some(action) = self.actions.get(i).cloned() { return self.run(action); } }
        ScreenAction::None
    }
    fn list_rect(&self, size: [f32; 2]) -> [f32; 4] {
        let mut panel = list_panel(size, &self.list, 640.);
        if matches!(self.mode, Mode::Details(_)) {
            panel[1] = 8.;
            panel[3] = panel[3].min((size[1] - 64.).max(1.));
        }
        panel
    }
    fn private_view_blocked(&self) -> bool {
        !self.world_ok && !self.tab.menu_safe() && !matches!(self.mode, Mode::List | Mode::Discard(_))
    }
    fn scrollable_text(&self) -> bool {
        self.preview || matches!(self.mode, Mode::Details(_) | Mode::Calculator { output: Some(_), .. })
    }
    fn move_text(&mut self, lines: isize) {
        self.scroll_line = self.scroll_line.saturating_add_signed(lines).min(self.max_scroll.get());
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if self.private_view_blocked() { return ScreenAction::None; }
        if self.draft().is_some() {
            let panel = panel_rect(size, 640., 380.); let row = [panel[0] + 8., panel[1] + panel[3] - 34., panel[2] - 16., 24.];
            let count = if matches!(self.mode, Mode::Edit { .. }) { 5 } else { 2 };
            for i in 0..count {
                if !in_rect(mouse, button_row(row, count, i)) { continue; }
                match i {
                    0 if count == 5 => self.save(),
                    0 => self.submit(),
                    1 if count == 5 => self.format_selection("**"),
                    2 => self.format_selection("_"),
                    3 => { self.preview = !self.preview; self.scroll_line = 0; }
                    _ => return self.key("key.keyboard.escape", 0),
                }
                break;
            }
        } else {
            let panel = self.list_rect(size);
            if let Some(i) = self.list.click(mouse, panel) { if let Some(action) = self.actions.get(i).cloned() { return self.run(action); } }
        } ScreenAction::None
    }
    pub fn scroll(&mut self, delta: f64) {
        if self.scrollable_text() { if delta != 0. { self.move_text(if delta > 0. { -2 } else { 2 }); } }
        else { self.list.scroll(delta); }
    }
    pub fn tick(&mut self) {}
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0., 0., size[0], size[1]], screen_bg());
        if self.private_view_blocked() { error_line(d, size, "World changed; return to the original world or press Esc"); return; }
        match &self.mode {
            Mode::Edit { draft, .. } => self.draw_editor(d, size, mouse, now_ms, "Private local note · Ctrl+S save · Esc cancel", draft, None, true),
            Mode::Search(draft) => self.draw_editor(d, size, mouse, now_ms, "Search local records", draft, None, false),
            Mode::PlayerUuid(draft) => self.draw_editor(d, size, mouse, now_ms, "Complete UUID only · no online lookup", draft, None, false),
            Mode::Coordinates(draft) => self.draw_editor(d, size, mouse, now_ms, "X Y Z or X, Y, Z · current dimension", draft, None, false),
            Mode::Calculator { id, draft, output, .. } => self.draw_editor(d, size, mouse, now_ms, calculator::TOOLS.iter().find(|t| t.id == id).map_or("Calculator", |t| t.syntax), draft, output.as_deref(), false),
            _ => {
                let panel = self.list_rect(size); draw_panel(d, panel); title(d, panel, self.tab.title()); self.list.draw(d, panel, mouse);
                if let Mode::Details(note) = &self.mode {
                    let rect = [panel[0] + 8., panel[1] + panel[3] + 4., panel[2] - 16., (size[1] - panel[1] - panel[3] - 28.).max(0.)];
                    self.max_scroll.set(draw_text(d, &note.text, rect, true, self.scroll_line));
                }
            }
        }
        if let Some(e) = &self.error { error_line(d, size, e); }
    }
    fn draw_editor(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64, heading: &str, draft: &Draft, output: Option<&str>, note: bool) {
        let p = panel_rect(size, 640., 380.); draw_panel(d, p); let heading = fit(d, heading, p[2] - 16.); title(d, p, &heading);
        let content = [p[0] + 8., p[1] + 30., p[2] - 16., (p[3] - 80.).max(0.)];
        if self.preview {
            self.max_scroll.set(draw_text(d, &draft.text, content, true, self.scroll_line));
        } else if d.push_clip([content[0], content[1], content[2], if output.is_some() { 24. } else { content[3] }]).is_ok() {
            let height = if output.is_some() { 24. } else { content[3] };
            let capacity = (height / 11.).floor().max(1.) as usize;
            let mut x = content[0]; let mut line = 0usize;
            let mut widths = std::collections::HashMap::new();
            let mut glyphs = Vec::new();
            let mut first = 0;
            for (i, c) in draft.text.char_indices().chain(std::iter::once((draft.text.len(), '\0'))) {
                let safe = if c == '§' { '�' } else { c };
                let width = if c == '\n' || c == '\0' { 0. } else { *widths.entry(safe).or_insert_with(|| d.text_width(&safe.to_string())) };
                if x > content[0] && x + width > content[0] + content[2] { x = content[0]; line += 1; }
                if i == draft.cursor { first = (line + 1).saturating_sub(capacity); }
                if i > draft.cursor && line >= first + capacity { break; }
                glyphs.push((line, x, width, i, safe));
                if c == '\n' { x = content[0]; line += 1; } else { x += width; }
            }
            for (line, x, width, i, c) in glyphs.into_iter().filter(|g| g.0 >= first) {
                let y = content[1] + (line - first) as f32 * 11.;
                if i == draft.cursor && now_ms % 1000 < 500 { d.fill([x, y, 1., 10.], TEXT); }
                if matches!(c, '\n' | '\0') { continue; }
                if draft.range().contains(&i) { d.fill([x, y, width, 10.], super::ACCENT & 0x60ffffff); }
                d.text(&c.to_string(), [x, y], TEXT, false);
            }
            let _ = d.pop_clip();
        }
        let row = [p[0] + 8., p[1] + p[3] - 34., p[2] - 16., 24.];
        let labels: &[&str] = if note {
            &["Save · Ctrl+S", "Bold · Ctrl+B", "Italic · Ctrl+I", if self.preview { "Edit" } else { "Preview" }, "Cancel · Esc"]
        } else { &[if output.is_some() { "Copy answer" } else { "Apply · Enter" }, "Cancel · Esc"] };
        for (i, label) in labels.iter().enumerate() {
            button(d, button_row(row, labels.len(), i), label, mouse, false, !self.preview || !matches!(i, 1 | 2));
        }
        if let Some(output) = output {
            self.max_scroll.set(draw_text(d, output, [content[0], content[1] + 32., content[2], (content[3] - 32.).max(0.)], false, self.scroll_line));
        }
        if note { d.text(&format!("{} / 8192 UTF-16 units · literal Markdown only", draft.text.encode_utf16().count()), [p[0] + 8., p[1] + p[3] - 47.], MUTED, false); }
    }
}
fn draw_text(d: &mut dyn mod_api::DrawContext, text: &str, rect: [f32; 4], markdown: bool, first: usize) -> usize {
    if rect[3] < 10. || d.push_clip(rect).is_err() { return 0; }
    let mut x = rect[0]; let mut y = rect[1] - first as f32 * 11.; let mut draws = Vec::new();
    let runs = if markdown { utilities::parse_markdown(text) } else {
        // Registry names and calculator formulas are literal, not note formatting.
        vec![utilities::MarkdownRun { text: text.replace('§', "�"), bold: false, italic: false, code: false }]
    };
    let mut widths = std::collections::HashMap::new();
    for run in runs {
        for c in run.text.chars() {
            if c == '\n' { x = rect[0]; y += 11.; continue; }
            let width = *widths.entry(c).or_insert_with(|| d.text_width(&c.to_string())) + f32::from(run.bold);
            if x > rect[0] && x + width > rect[0] + rect[2] { x = rect[0]; y += 11.; }
            if y + 9. > rect[1] + rect[3] || y < rect[1] { x += width; continue; }
            let color = if run.code { super::ACCENT } else { TEXT };
            if run.bold || run.italic {
                let mut text = mod_api::Text::literal(c.to_string());
                text.style.bold = Some(run.bold); text.style.italic = Some(run.italic);
                draws.push(mod_api::GuiDraw::Text { text, x: x as i32, y: y as i32, color, shadow: false });
            } else { d.text(&c.to_string(), [x, y], color, false); }
            x += width;
        }
    }
    if !draws.is_empty() { let _ = d.gui_paint(&draws); }
    let _ = d.pop_clip();
    let lines = 1 + ((y - rect[1]) / 11. + first as f32).round() as usize;
    lines.saturating_sub(((rect[3] + 2.) / 11.).floor() as usize)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::tests::MockFiles;
    struct Menu;
    impl mod_api::Host for Menu {}
    mod_api::impl_host_areas!(Menu);
    impl mod_api::ClientHost for Menu {}
    mod_api::impl_client_host_areas!(Menu, except(menus));
    impl mod_api::prelude::MenusClientHost for Menu {
        fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
    }
    fn snapshot() -> world::Snapshot {
        world::Snapshot { in_world: true, position: Some([1., 64., 0.]), dimension: Some("minecraft:overworld".into()), ..Default::default() }
    }
    fn screen(tab: LocalUtilitiesTab) -> (LocalUtilitiesScreen, &'static MockFiles) {
        let files = Box::leak(Box::new(MockFiles::new()));
        (LocalUtilitiesScreen::new(files, Some("scope".into()), tab, &snapshot()), files)
    }

    #[test]
    fn native_screen_requests_are_single_use_and_cancel_on_edit_or_back() {
        let (mut s, _) = screen(LocalUtilitiesTab::Calculators);
        for id in ["brew", "map"] {
            s.run(Action::Calculator(id.into()));
            s.key("key.keyboard.enter", 0);
            assert!(matches!(s.mode, Mode::Calculator { pending: true, output: None, .. }));
            s.drain_host_input(&Menu);
            assert!(s.error.as_deref().unwrap().starts_with("Join a world"));
            assert!(s.pending_clipboard.is_none());
            s.error = None;
            s.drain_host_input(&Menu);
            assert!(s.error.is_none());
            s.key("key.keyboard.enter", 0);
            s.ch('x');
            s.drain_host_input(&Menu);
            assert!(s.error.is_none());
            s.key("key.keyboard.enter", 0);
            s.key("key.keyboard.escape", 0);
            s.drain_host_input(&Menu);
            assert!(matches!(s.mode, Mode::List));
            assert!(s.error.is_none() && s.pending_clipboard.is_none());
        }
    }

    #[test]
    fn clipboard_requires_a_current_result_and_keeps_registry_names_literal() {
        let (mut s, _) = screen(LocalUtilitiesTab::Calculators);
        s.run(Action::Calculator("time".into()));
        s.submit();
        assert!(s.pending_clipboard.is_none());
        s.key("key.keyboard.left", 0);
        s.submit();
        assert!(s.pending_clipboard.take().unwrap().starts_with("tick=200\n"));
        s.key("key.keyboard.a", 2);
        s.key("key.keyboard.x", 2);
        assert_eq!(s.pending_clipboard.take().as_deref(), Some("100 rt"));
        s.submit();
        assert!(s.error.is_some() && s.pending_clipboard.is_none());
        s.run(Action::Calculator("map".into()));
        if let Mode::Calculator { output, .. } = &mut s.mode { *output = Some("minecraft:light_blue_wool".into()); }
        s.submit();
        assert_eq!(s.pending_clipboard.take().as_deref(), Some("minecraft:light_blue_wool"));
    }

    #[test]
    fn conflict_preserves_draft_and_discard_defaults_to_keep() {
        let (mut s, files) = screen(LocalUtilitiesTab::Players);
        let id = utilities::uuid_string(23);
        s.edit_player(&id, "Known").unwrap();
        s.paste(Some("private draft".into()));
        let mut external = LocalNotes::load(files, "scope").unwrap();
        external.put_player(files, &id, "Other", "newer".into()).unwrap();
        s.save();
        assert!(s.error.as_deref().unwrap().contains("changed on disk"));
        assert!(matches!(&s.mode, Mode::Edit { draft, .. } if draft.text == "private draft"));
        s.list.sel = 8;
        s.key("key.keyboard.escape", 0);
        s.key("key.keyboard.enter", 0);
        assert!(matches!(&s.mode, Mode::Edit { draft, .. } if draft.text == "private draft"));
        s.refresh_world(Some("other"), &snapshot());
        s.key("key.keyboard.a", 2); s.key("key.keyboard.c", 2); s.key("key.keyboard.s", 2);
        assert!(s.pending_clipboard.is_none() && s.private_view_blocked());
        assert_eq!(LocalNotes::load(files, "scope").unwrap().get(&id).unwrap().text, "newer");
        assert!(LocalNotes::load(files, "other").unwrap().get(&id).is_none());
    }

    #[test]
    fn failed_note_save_can_retry_without_leaving_editor() {
        let (mut s, files) = screen(LocalUtilitiesTab::World);
        s.run(Action::NewWorld(false));
        s.paste(Some("# Heading\n**keep** 😀".into()));
        s.key("key.keyboard.p", 2); s.ch('x'); s.key("key.keyboard.p", 2);
        let path = utilities::notes_path("scope").unwrap();
        let mut empty = crate::storage::StorageWriter::new();
        empty.utf("spotlight.local-notes.1").unwrap(); empty.i32(0);
        files.put(path.as_str(), b"corrupt".to_vec());
        s.save();
        assert!(matches!(&s.mode, Mode::Edit { draft, .. } if draft.text == "# Heading\n**keep** 😀"));
        assert_eq!(files.get(path.as_str()).unwrap(), b"corrupt");
        files.put(path.as_str(), empty.finish());
        s.save();
        assert!(matches!(s.mode, Mode::Details(_)));
        let notes = LocalNotes::load(files, "scope").unwrap().list(LocalNoteKind::World);
        assert_eq!(notes.len(), 1); assert_eq!(notes[0].text, "# Heading\n**keep** 😀");
    }

    #[test]
    fn immediate_death_save_refreshes_even_when_pending_count_stays_zero() {
        let (mut screen, files) = screen(LocalUtilitiesTab::Deaths);
        let mut recorder = utilities::LocalDeathRecorder::new();
        recorder.observe(Some(1), Some(true), None, None, 1).unwrap();
        recorder.observe(Some(1), Some(false), screen.current.clone(), Some("fall"), 2).unwrap();
        assert!(recorder.flush(files).is_empty());
        screen.set_pending_deaths(recorder.pending_count());
        assert!(screen.actions.iter().any(|a| matches!(a, Action::Note(n) if n.text == "fall")));
        screen.refresh_world(Some("other"), &snapshot());
        assert!(!screen.actions.iter().any(|a| matches!(a, Action::Note(_))));
    }

    #[test]
    fn long_editor_follows_caret_and_preview_scrolls_on_small_screens() {
        let (mut s, _) = screen(LocalUtilitiesTab::World);
        s.run(Action::NewWorld(false));
        s.paste(Some(format!("{}😀é", "line\n".repeat(60))));
        let mut d = crate::screens::mock::MockDraw::default();
        s.draw(&mut d, [320., 180.], [0., 0.], 0);
        assert!(d.texts.iter().any(|(text, _, _)| text == "😀"));
        assert_eq!(d.clip_depth, 0);
        s.key("key.keyboard.up", 0);
        let Mode::Edit { draft, .. } = &s.mode else { panic!() };
        assert_eq!(draft.cursor, 59 * 5 + 2);
        s.key("key.keyboard.p", 2);
        s.draw(&mut d, [320., 180.], [0., 0.], 0);
        s.key("key.keyboard.page.down", 0);
        assert_eq!(s.scroll_line, 5);
        s.scroll(1.);
        assert_eq!(s.scroll_line, 3);
        assert_eq!(d.clip_depth, 0);
    }

    #[test]
    fn editor_selection_is_unicode_safe_and_bounded() {
        let mut d = Draft::new("😀x".into()); d.move_cursor("key.keyboard.left", true); assert_eq!(&d.text[d.range()], "x");
        assert!(d.insert("é", 3)); assert_eq!(d.text, "😀é"); assert!(!d.insert("x", 3));
        d.backspace(); assert_eq!(d.text, "😀"); d.move_cursor("key.keyboard.home", false); d.delete(); assert!(d.text.is_empty());
    }
    #[test]
    fn command_ids_and_menu_access() {
        for tab in LocalUtilitiesTab::ALL { assert_eq!(LocalUtilitiesTab::from_command(&format!("spotlight:{}", tab.command())), Some(tab)); }
        assert!(LocalUtilitiesTab::Screenshots.menu_safe()); assert!(!LocalUtilitiesTab::World.menu_safe());
    }
}
