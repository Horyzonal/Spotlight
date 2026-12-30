//! Held enchantments and read-only compatibility. Never replace a held slot with a give.
use std::{cell::Cell, collections::BTreeMap};
use crate::{fuzzy, permissions, world};
use super::{button, button_row, draw_panel, error_color, fit, in_rect, panel_rect, screen_bg, title, List, Row, ScreenAction, ACCENT, MUTED, TEXT};
use mod_api::{ClientHost, ComponentId, EnchantmentInfo, GameMode, Identifier, ItemResource, ItemStack, Tag};

const DIRECT: &str = "minecraft:enchantments";
const STORED: &str = "minecraft:stored_enchantments";
const BOOK: &str = "minecraft:enchanted_book";
const REMOVE: &str = "Remove unavailable: no safe held-slot replacement";

type Levels = BTreeMap<String, u32>;

fn levels(value: Option<Tag>) -> Option<Levels> {
    let Some(value) = value else { return Some(Levels::new()) };
    let Tag::Compound(entries) = value else { return None };
    entries.into_iter().map(|(key, value)| {
        let id = key.to_string().ok()?;
        Identifier::parse_namespaced(&id)?;
        let n = match value {
            Tag::Byte(n) => i64::from(n), Tag::Short(n) => i64::from(n),
            Tag::Int(n) => i64::from(n), Tag::Long(n) => n, _ => return None,
        };
        (1..=255).contains(&n).then_some((id, n as u32))
    }).collect()
}

#[derive(Default, PartialEq)]
struct Item {
    stack: Option<ItemStack>,
    slot: Option<u8>,
    player: Option<mod_api::PlayerRef>,
    world: Option<mod_api::LevelRef>,
    name: String,
    current: Levels,
    other: Levels,
    invalid: bool,
}

impl Item {
    fn read(host: &dyn ClientHost, target: Option<&ItemStack>) -> Self {
        let Some(stack) = target.cloned().or_else(|| host.local_held_stack(mod_api::Hand::Main)) else { return Self::default() };
        let id = stack.item().id(host);
        if id.is_empty() || id == "minecraft:air" { return Self::default(); }
        let resource = ItemResource::of(&stack);
        let get = |key| levels(resource.value(host, &ComponentId::new(key).unwrap()));
        let (current, other) = if id == BOOK { (get(STORED), get(DIRECT)) } else { (get(DIRECT), get(STORED)) };
        let name = host.hover_name(&stack);
        let player = host.local_player();
        Self {
            stack: Some(stack), slot: if target.is_none() { host.local_selected_slot().filter(|s| *s < 9) } else { None },
            player, world: player.and_then(|p| p.level(host)), name: if name.is_empty() { id } else { name },
            invalid: current.is_none() || other.is_none(),
            current: current.unwrap_or_default(), other: other.unwrap_or_default(),
        }
    }
}

#[derive(Default, PartialEq, Clone)]
struct Badge {
    supported: Option<bool>,
    conflicts: Vec<String>,
}

impl Badge {
    fn label(&self) -> &'static str {
        match self.supported { Some(true) => "Compatible", Some(false) => "Not supported", None => "Hold an item" }
    }
}

fn badges(catalog: &[EnchantmentInfo], item: &Item, supports: impl Fn(&str) -> bool,
          compatible: impl Fn(&str, &str) -> bool) -> Vec<Badge> {
    let equipped: Vec<_> = catalog.iter().filter(|e| item.current.contains_key(&e.id) || item.other.contains_key(&e.id)).collect();
    catalog.iter().map(|e| Badge {
        supported: Some(supports(&e.id)),
        conflicts: equipped.iter().filter(|other| other.id != e.id && !compatible(&e.id, &other.id))
            .map(|other| entry_label(other)).collect(),
    }).collect()
}

fn creative_access(host: &dyn ClientHost, snap: &world::Snapshot, item: &Item) -> Result<(), &'static str> {
    if !snap.in_world || snap.connection.is_none() { return Err("World / connection unavailable"); }
    let player = host.local_player().ok_or("Join a world first")?;
    if snap.gamemode != Some(GameMode::Creative) || player.game_mode(host) != Some(GameMode::Creative)
        || !player.abilities(host).is_some_and(|a| a.instabuild) { return Err("Creative mode required"); }
    if item.invalid { return Err("Invalid enchantment data"); }
    if item.stack.is_none() || snap.held_item != Some(true) || item.slot.is_none() || item.player != Some(player)
        || item.world.is_none() || snap.uuid != Some(player.uuid()) { return Err("Cannot verify held item"); }
    let menu = player.container_menu(host).ok_or("Inventory unavailable")?;
    if menu.inventory_type(host).as_deref() != Some("inventory") || menu.carried(host) != Some(None) {
        return Err("Close container and empty cursor first");
    }
    Ok(())
}

fn duplicate(host: &mut dyn ClientHost, current: &Levels) -> Result<(), String> {
    if current.is_empty() { return Err("No enchantments to duplicate".into()); }
    let key = host.item_key(&Identifier::parse(BOOK).unwrap()).ok_or("Book unavailable")?;
    let value = Tag::compound(current.iter().map(|(id, n)| (id.as_str(), Tag::Int(*n as i32))));
    let book = ItemResource::of(&ItemStack::of(key)).with_component(host, &ComponentId::new(STORED).unwrap(), value)
        .map_err(|_| "Invalid book components")?;
    let stack = book.as_stack();
    if host.item_to_snbt(stack).and_then(|s| host.item_from_snbt(&s)).as_ref() != Some(stack)
        || stack.stored_enchantments().into_iter().collect::<Levels>() != *current {
        return Err("Cannot verify book data".into());
    }
    match host.give_stack(stack) {
        Ok(None) => Ok(()), Ok(Some(_)) => Err("Inventory full".into()), Err(e) => Err(format!("Book refused: {e:?}")),
    }
}

fn label(id: &str) -> String {
    let path = id.split(':').nth(1).unwrap_or(id).replace('_', " ");
    let mut c = path.chars();
    match c.next() {
        Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
        None => path,
    }
}

fn entry_label(entry: &EnchantmentInfo) -> String {
    let description = entry.description.plain();
    if description.is_empty() || description.starts_with("enchantment.") {
        label(&entry.id)
    } else {
        description
    }
}

/// ASCII digits, 1..=max (vanilla cap). Kotlin parseLevel allowed 1..255.
fn parse_level(text: &str, max: u32) -> Option<u32> {
    if text.is_empty() || !text.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let v: u32 = text.parse().ok()?;
    (1..=max).contains(&v).then_some(v)
}

const PANEL_W: f32 = 760.0;
const PANEL_H: f32 = 480.0;

#[derive(Clone, Copy, PartialEq, Eq)]
enum View { Item, Catalog, Compatibility }

#[derive(PartialEq, Debug)]
enum Request { Add(String), Book }

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Focus {
    Search,
    List,
    Level,
    Max,
    Add,
    Book,
    Back,
    Close,
}

pub struct EnchantsScreen {
    in_world: bool,
    view: View,
    target: Option<ItemStack>,
    item: Item,
    badges: Vec<Badge>,
    access: Result<(), &'static str>,
    operator: bool,
    pending: Option<Request>,
    replace_level: bool,
    page: Cell<(usize, usize)>,
    catalog: Vec<EnchantmentInfo>,
    query: String,
    level: String,
    focus: Focus,
    list: List,
    results: Vec<usize>,
    chosen: bool,
    error: Option<String>,
}

impl EnchantsScreen {
    pub fn new(snap: &world::Snapshot, catalog: Vec<EnchantmentInfo>) -> Self {
        let mut s = EnchantsScreen {
            in_world: snap.in_world,
            view: if snap.held_item == Some(true) { View::Item } else { View::Catalog },
            target: None,
            item: Item::default(),
            badges: Vec::new(),
            access: Err("Held item unavailable"),
            operator: false,
            pending: None,
            replace_level: false,
            page: Cell::new((1, 8)),
            catalog: Vec::new(),
            query: String::new(),
            level: "1".into(),
            focus: if snap.held_item == Some(true) { Focus::List } else { Focus::Search },
            list: List::new(Vec::new()),
            results: Vec::new(),
            chosen: false,
            error: None,
        };
        s.sync(snap.in_world, catalog);
        if s.view == View::Item { s.rebuild(); }
        s
    }

    /// None follows the main hand; a recipe/palette target never falls back to it.
    pub fn compatibility(target: Option<ItemStack>) -> Self {
        let mut s = Self::new(&world::Snapshot::default(), Vec::new());
        s.view = View::Compatibility;
        s.target = target;
        s
    }

    /// Catalog-only callers cannot authorize an inventory or command request.
    pub fn sync(&mut self, in_world: bool, mut catalog: Vec<EnchantmentInfo>) {
        self.in_world = in_world;
        self.access = Err("Held item unavailable");
        self.operator = false;
        self.pending = None;
        if !in_world { self.chosen = false; }
        catalog.sort_by(|a, b| a.id.cmp(&b.id));
        self.refresh(Item::default(), vec![Badge::default(); catalog.len()], catalog);
    }

    /// World tick only. Recheck the captured hand and permissions before consuming input.
    pub fn update(&mut self, host: &mut dyn ClientHost, snap: &world::Snapshot) {
        if !snap.in_world || host.local_player().is_none() {
            self.sync(false, vec![]);
            self.error = Some("Join a world first".into());
            return;
        }
        if !self.in_world { self.error = None; }
        self.in_world = true;
        let mut item = Item::read(host, self.target.as_ref());
        let mut catalog = host.enchantments();
        catalog.sort_by(|a, b| a.id.cmp(&b.id));
        item.invalid |= item.current.keys().chain(item.other.keys()).any(|id| !catalog.iter().any(|e| &e.id == id));
        let facts = match &item.stack {
            Some(stack) => badges(&catalog, &item, |id| host.enchantment_supports(id, stack.item()),
                |a, b| host.enchantments_compatible(a, b)),
            None => vec![Badge::default(); catalog.len()],
        };
        self.access = if self.view == View::Compatibility { Err("Read only") } else { creative_access(host, snap, &item) };
        self.operator = permissions::permission_granted(2, snap.permission_level);
        self.refresh(item, facts, catalog);
        let Some(request) = self.pending.take() else { return };
        let result = match request {
            Request::Add(command) => match self.command() {
                Ok(fresh) if fresh == command => host.send_chat(&command),
                _ => Err("Cannot verify enchantment request".into()),
            },
            Request::Book => match self.book_access() {
                Ok(()) => duplicate(host, &self.item.current), Err(e) => Err(e.into()),
            },
        };
        self.error = Some(result.err().unwrap_or_else(|| "Requested; server may reject".into()));
    }

    fn refresh(&mut self, item: Item, facts: Vec<Badge>, catalog: Vec<EnchantmentInfo>) {
        if self.item == item && self.badges == facts && self.catalog == catalog { return; }
        if self.item != item || self.pending.is_some() {
            if self.chosen || self.pending.is_some() { self.error = Some("Item or registry changed; select again".into()); }
            self.chosen = false;
            self.pending = None;
            self.list.sel = 0;
            self.list.scroll = 0;
            if self.focus == Focus::Level { self.focus = Focus::List; }
        }
        let selected = self.selected().filter(|_| self.chosen).map(|i| self.catalog[i].id.clone());
        self.item = item;
        self.badges = facts;
        self.catalog = catalog;
        self.rebuild();
        if let Some(id) = selected {
            if let Some(pos) = self.results.iter().position(|&i| self.catalog[i].id == id) {
                self.list.sel = pos;
            } else {
                self.list.sel = self.results.len();
                self.chosen = false;
            }
        }
    }

    fn rebuild(&mut self) {
        let query = self.query.to_lowercase();
        let mut found = Vec::new();
        for (i, entry) in self.catalog.iter().enumerate() {
            let badge = &self.badges[i];
            let level = self.item.current.get(&entry.id);
            if self.view == View::Item && level.is_none() { continue; }
            let name = entry_label(entry);
            let mut fields = format!("{name} {} {}", entry.id, badge.label()).to_lowercase();
            if !badge.conflicts.is_empty() { fields.push_str(&format!(" conflicts {}", badge.conflicts.join(" ").to_lowercase())); }
            if level.is_some() { fields.push_str(" on item"); }
            if entry.curse { fields.push_str(" curse"); }
            if !query.split_whitespace().all(|word| fields.contains(word)) && (self.view == View::Compatibility
                || fuzzy::score(&query, &format!("{name} {}", entry.id)).is_none()) { continue; }
            found.push((self.view != View::Item && badge.supported != Some(true), name.to_lowercase(), i));
        }
        found.sort();
        self.results = found.into_iter().map(|(_, _, i)| i).collect();
        let mut rows: Vec<_> = self.results.iter().map(|&i| {
            let e = &self.catalog[i];
            let level = self.item.current.get(&e.id).or_else(|| self.item.other.get(&e.id));
            let level = level.map(|n| format!("Lv {n} · ")).unwrap_or_default();
            Row::Buttons(vec![format!("{level}{}{}", entry_label(e), if e.curse { " · curse" } else { "" })])
        }).collect();
        if self.view == View::Item { rows.push(Row::Buttons(vec!["+ Add enchantment".into()])); }
        self.list.set_rows(rows);
    }

    fn selected(&self) -> Option<usize> {
        self.results.get(self.list.sel).copied()
    }

    fn fail(&mut self, msg: &str) -> ScreenAction {
        self.error = Some(msg.to_string());
        ScreenAction::None
    }

    fn command(&self) -> Result<String, String> {
        let idx = self.selected().filter(|_| self.chosen && self.view == View::Catalog).ok_or("Choose an enchantment")?;
        let entry = &self.catalog[idx];
        let max = entry.max_level;
        let level = parse_level(&self.level, max).ok_or_else(|| format!("Level must be an ASCII integer from 1 to {max}"))?;
        self.access?;
        if !self.operator { return Err("Requires verified permission level 2".into()); }
        if self.badges[idx].supported != Some(true) || !self.badges[idx].conflicts.is_empty() {
            return Err("Unsupported or conflicting enchantment".into());
        }
        let id = Identifier::parse_namespaced(&entry.id).ok_or("Invalid enchantment ID")?;
        Ok(format!("/enchant @s {id} {level}"))
    }

    fn book_access(&self) -> Result<(), &'static str> {
        if self.view == View::Compatibility { return Err("Read only"); }
        self.access?;
        if self.item.current.is_empty() { return Err("No enchantments to duplicate"); }

        Ok(())
    }

    fn add(&mut self) -> ScreenAction {
        if !self.in_world { return ScreenAction::Toast("Join a world first".into()); }
        match self.command() {
            Ok(cmd) => { self.pending = Some(Request::Add(cmd)); ScreenAction::None }
            Err(e) => self.fail(&e),
        }
    }

    fn switch(&mut self, view: View) {
        self.pending = None;
        self.view = view;
        self.focus = if view == View::Item { Focus::List } else { Focus::Search };
        self.chosen = false;
        self.error = None;
        self.query.clear();
        self.list.scroll = 0;
        self.list.sel = 0;
        self.rebuild();
    }

    fn choose(&mut self) {
        let selected = self.selected();
        if self.view == View::Item {
            self.switch(View::Catalog);
            let Some(pos) = self.results.iter().position(|&i| Some(i) == selected) else { return };
            self.list.sel = pos;
        }
        let Some(i) = selected else { return };
        self.error = None;
        self.chosen = true;
        if self.view == View::Compatibility { self.focus = Focus::List; return; }
        self.level = self.item.current.get(&self.catalog[i].id).copied().unwrap_or(1).to_string();
        self.replace_level = true;
        self.focus = Focus::Level;
    }

    fn set_max(&mut self) -> ScreenAction {
        if let Some(idx) = self.selected().filter(|_| self.chosen) {
            self.level = self.catalog[idx].max_level.to_string();
            self.error = None;
            self.replace_level = true;
        }
        ScreenAction::None
    }

    fn activate(&mut self) -> ScreenAction {
        match self.focus {
            Focus::Search | Focus::List => {
                if self.focus == Focus::Search { self.list.sel = 0; }
                self.choose();
                ScreenAction::None
            }
            Focus::Level | Focus::Add => self.add(),
            Focus::Max => self.set_max(),
            Focus::Book => match self.book_access() {
                Ok(()) => { self.pending = Some(Request::Book); ScreenAction::None }
                Err(e) => self.fail(e),
            },
            Focus::Back => { self.switch(View::Item); ScreenAction::None }
            Focus::Close => ScreenAction::Back,
        }
    }

    fn search_changed(&mut self) {
        self.error = None;
        self.chosen = false;
        self.list.sel = 0;
        self.list.scroll = 0;
        self.rebuild();
    }

    fn navigate(&mut self, key: &str) {
        let (cols, page) = self.page.get();
        let last = self.list.rows.len().saturating_sub(1);
        let old = self.list.sel;
        let next = match key {
            "key.keyboard.home" => 0,
            "key.keyboard.end" => last,
            _ if self.focus == Focus::Search => 0,
            "key.keyboard.left" => old.saturating_sub(1),
            "key.keyboard.right" => old + 1,
            "key.keyboard.up" => old.saturating_sub(cols),
            "key.keyboard.down" => old + cols,
            "key.keyboard.page.up" => old.saturating_sub(page),
            _ => old + page,
        };
        self.focus = Focus::List;
        self.list.sel = next.min(last);
        let row = self.list.sel / cols;
        self.list.scroll = self.list.scroll.min(row).max((row + 1).saturating_sub(page / cols));
        if old != self.list.sel { self.chosen = false; self.error = None; }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        use Focus::*;
        let primary = matches!(modifiers & 15, 2 | 8);
        let plain = modifiers & 15 == 0;
        let editing = matches!(self.focus, Search | Level);
        match key {
            "key.keyboard.escape" if self.view == View::Catalog => self.switch(View::Item),
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.f" if primary => {
                if self.view == View::Item { self.switch(View::Catalog); }
                self.focus = Search;
            }
            "key.keyboard.a" if primary && self.focus == Level => self.replace_level = true,
            "key.keyboard.d" if primary && self.view != View::Compatibility => {
                self.focus = Book;
                return self.activate();
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if primary && self.view == View::Catalog => return self.add(),
            "key.keyboard.tab" => {
                let order: &[Focus] = match self.view {
                    View::Item => &[List, Book, Close],
                    View::Compatibility => &[Search, List, Close],
                    View::Catalog => &[Search, List, Level, Max, Add, Book, Back, Close],
                };
                let pos = order.iter().position(|f| *f == self.focus).unwrap_or(0);
                let step = if modifiers & 1 == 0 { 1 } else { order.len() - 1 };
                self.focus = order[(pos + step) % order.len()];
            }
            "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.page.up" | "key.keyboard.page.down"
                if plain && matches!(self.focus, Search | List) => self.navigate(key),
            "key.keyboard.home" | "key.keyboard.end" | "key.keyboard.left" | "key.keyboard.right"
                if plain && self.focus == List => self.navigate(key),
            "key.keyboard.space" if plain && self.view == View::Item && self.focus == List => self.switch(View::Catalog),
            "key.keyboard.space" if plain && !editing => return self.activate(),
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if plain => return self.activate(),
            "key.keyboard.delete" if plain && !editing && self.view == View::Catalog => return self.fail(REMOVE),
            "key.keyboard.backspace" if self.focus == Search => { self.query.pop(); self.search_changed(); }
            "key.keyboard.backspace" | "key.keyboard.delete" if self.focus == Level => {
                if self.replace_level { self.level.clear(); } else if key.ends_with("backspace") { self.level.pop(); }
                self.replace_level = false;
                self.error = None;
            }
            _ => {}
        }
        ScreenAction::None
    }

    pub fn ch(&mut self, c: char) {
        if c.is_control() { return; }
        match self.focus {
            Focus::List if c == '+' && self.view != View::Compatibility => self.switch(View::Catalog),
            Focus::Search if self.query.encode_utf16().count() + c.len_utf16() <= 256 => {
                self.query.push(c);
                self.search_changed();
            }
            Focus::Level if c.is_ascii_digit() => {
                if self.replace_level { self.level.clear(); self.replace_level = false; }
                if self.level.len() < 10 { self.level.push(c); }
                self.error = None;
            }
            _ => {}
        }
    }

    fn cells(&self, p: Rect) -> impl Iterator<Item = (usize, Rect)> {
        let grid = self.view == View::Compatibility;
        let area = list_rect(p, self.view);
        let cols = if grid { ((area[2] / 220.0) as usize).clamp(1, 4) } else { 1 };
        let h = if grid { 78.0_f32.min(area[3]) } else { 24.0 };
        let rows = (area[3] / h.max(1.0)) as usize;
        self.page.set((cols, cols * rows.max(1)));
        let len = self.list.rows.len();
        let selected = self.list.sel.min(len.saturating_sub(1)) / cols;
        let start = self.list.scroll.min(selected).min(len.div_ceil(cols).saturating_sub(rows))
            .max((selected + 1).saturating_sub(rows)) * cols;
        let w = area[2] / cols as f32;
        (start..(start + rows * cols).min(len)).map(move |i| {
            let x = area[0] + (i % cols) as f32 * w;
            let y = area[1] + ((i - start) / cols) as f32 * h;
            (i, [x, y, (w - 2.0).max(0.0), h - 3.0])
        })
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let p = panel_rect(size, PANEL_W, PANEL_H);
        if self.view != View::Item && in_rect(mouse, search_field(p)) {
            self.focus = Focus::Search;
            return ScreenAction::None;
        }
        let hit = self.cells(p).find(|(_, r)| in_rect(mouse, *r));
        if let Some((i, _)) = hit {
            self.list.sel = i;
            self.choose();
            return ScreenAction::None;
        }
        if self.view == View::Catalog {
            let (level, max) = level_row(p);
            if in_rect(mouse, level) { self.focus = Focus::Level; self.replace_level = true; }
            if in_rect(mouse, max) { self.focus = Focus::Max; return self.set_max(); }
            if in_rect(mouse, action(p, 0)) { self.focus = Focus::Add; return self.add(); }
            if in_rect(mouse, action(p, 1)) { return self.fail(REMOVE); }
        }
        if self.view != View::Compatibility && in_rect(mouse, book_rect(p, self.view)) {
            self.focus = Focus::Book;
            return self.activate();
        }
        let (back, close) = bottom_row(p);
        if self.view == View::Catalog && in_rect(mouse, back) { self.switch(View::Item); }
        if in_rect(mouse, close) { return ScreenAction::Back; }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        if delta == 0.0 || !delta.is_finite() { return; }
        let focus = self.focus;
        self.focus = Focus::List;
        self.navigate(if delta > 0.0 { "key.keyboard.up" } else { "key.keyboard.down" });
        self.focus = focus;
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let p = panel_rect(size, PANEL_W, PANEL_H);
        draw_panel(d, p);
        if d.push_clip(p).is_err() { return; }
        let grid = self.view == View::Compatibility;
        let heading = fit(d, if grid { "Enchantment compatibility" } else { "Enchantments" }, p[2] - 8.0);
        title(d, p, &heading);
        let [x, y, w, h] = p;
        let name = if self.item.name.is_empty() { "Hold an item" } else { &self.item.name };
        let prefix = if self.target.is_some() { "Selected" } else { "Held" };
        let summary = format!("{prefix}: {name} · {} enchantment(s)", self.item.current.len());
        line(d, &summary, [x + 8.0, y + 22.0], w - 16.0, TEXT);
        if self.view != View::Item {
            let r = search_field(p);
            let cursor = if self.focus == Focus::Search && now_ms / 500 % 2 == 0 { "|" } else { "" };
            button(d, r, &format!("Search: {}{cursor}", self.query), mouse, self.focus == Focus::Search, true);
        }
        if self.list.rows.is_empty() {
            let msg = if self.catalog.is_empty() { "No loaded enchantments" } else { "No matching enchantments" };
            line(d, msg, [x + 8.0, y + 62.0], w - 16.0, MUTED);
        }
        for (pos, r) in self.cells(p) {
            let Row::Buttons(labels) = &self.list.rows[pos] else { continue };
            let selected = pos == self.list.sel && (self.focus == Focus::List || self.chosen);
            let Some(&i) = self.results.get(pos) else { button(d, r, &labels[0], mouse, selected, true); continue };
            let badge = &self.badges[i];
            let entry = &self.catalog[i];
            let conflict = !badge.conflicts.is_empty();
            let color = if conflict || badge.supported == Some(false) { error_color() } else if badge.supported.is_some() { ACCENT } else { MUTED };
            button(d, r, "", mouse, selected, true);
            let [left, top, width, height] = r;
            if grid {
                let mut details = format!("Levels 1–{}", entry.max_level);
                if entry.weight != 0 { details.push_str(&format!(" · Weight {}", entry.weight)); }
                let last = if conflict { format!("Conflicts: {}", badge.conflicts.join(", ")) } else { entry.id.clone() };
                for (j, (text, ink)) in [(labels[0].as_str(), TEXT), (&details, MUTED), (badge.label(), color), (&last, if conflict { color } else { MUTED })].into_iter().enumerate() {
                    let offset = 6.0 + j as f32 * 16.0;
                    if offset + 9.0 <= height { line(d, text, [left + 6.0, top + offset], width - 12.0, ink); }
                }
            } else {
                let status = if conflict { "Conflicts" } else { badge.label() };
                let bw = (d.text_width(status) + 8.0).min(width * 0.48);
                line(d, &format!("{} · max {} · {}", labels[0], entry.max_level, entry.id), [left + 5.0, top + 6.0], width - bw - 10.0, TEXT);
                line(d, status, [left + width - bw, top + 6.0], bw - 4.0, color);
            }
        }
        let (back, close) = bottom_row(p);
        if self.view == View::Catalog {
            let (level, max) = level_row(p);
            button(d, level, &format!("Level: {}", self.level), mouse, self.focus == Focus::Level, true);
            if self.focus == Focus::Level && self.replace_level { d.fill([level[0], level[1] + 18.0, level[2], 2.0], ACCENT); }
            button(d, max, "Max", mouse, self.focus == Focus::Max, self.chosen);
            button(d, action(p, 0), "Add (/enchant)", mouse, self.focus == Focus::Add, self.command().is_ok());
            button(d, action(p, 1), "Remove", mouse, false, false);
            button(d, back, "Back to item", mouse, self.focus == Focus::Back, true);
        }
        if !grid { button(d, book_rect(p, self.view), "Duplicate to book", mouse, self.focus == Focus::Book, self.book_access().is_ok()); }
        button(d, close, "Close", mouse, self.focus == Focus::Close, true);
        let hint = if let Some(msg) = &self.error { msg.clone() }
            else if self.item.invalid { "Invalid enchantment data".into() }
            else if grid {
                let detail = self.selected().filter(|_| self.chosen).map(|i| self.catalog[i].id.as_str()).unwrap_or("");
                format!("Read only · {}/{} {detail}", self.results.len(), self.catalog.len())
            }
            else if let Err(reason) = self.access { reason.into() }
            else if self.view == View::Item { "+ / Space: add · Ctrl/Cmd+F: search".into() }
            else if let Some(i) = self.selected().filter(|_| self.chosen) {
                let badge = &self.badges[i];
                if !badge.conflicts.is_empty() { format!("Conflicts: {}", badge.conflicts.join(", ")) }
                else { format!("{} · max {} · {}", entry_label(&self.catalog[i]), self.catalog[i].max_level,
                    self.command().err().unwrap_or_else(|| "Enter: request /enchant".into())) }
            }
            else if !self.operator { "/enchant requires verified permission level 2".into() }
            else { self.command().err().unwrap_or_else(|| "Enter: request /enchant".into()) };
        line(d, &hint, [x + 8.0, y + h - 40.0], w - 16.0, if self.error.is_some() { error_color() } else { MUTED });
        let _ = d.pop_clip();
    }
}

type Rect = [f32; 4];
fn line(d: &mut dyn mod_api::DrawContext, text: &str, at: [f32; 2], width: f32, color: u32) {
    d.text(&fit(d, text, width.max(0.0)), at, color, false);
}
fn search_field([x,y,w,_]: Rect) -> Rect { [x + 8.0, y + 35.0, (w - 16.0).max(0.0), 20.0] }
fn list_rect([x,y,w,h]: Rect, view: View) -> Rect {
    let top = if view == View::Item { 36.0 } else { 59.0 };
    let bottom = if view == View::Catalog { if w >= 560.0 { 68.0 } else { 92.0 } } else { 44.0 };
    [x + 8.0, y + top, (w - 14.0).max(0.0), (h - top - bottom).max(0.0)]
}
fn level_row([x,y,w,h]: Rect) -> (Rect, Rect) {
    let width = (w - 16.0).clamp(0.0, 180.0);
    let top = y + h - if w >= 560.0 { 66.0 } else { 90.0 };
    ([x + 8.0, top, width * 0.6, 20.0], [x + 10.0 + width * 0.6, top, (width * 0.4 - 2.0).max(0.0), 20.0])
}
fn action([x,y,w,h]: Rect, col: usize) -> Rect {
    let pad = if w >= 560.0 { 184.0 } else { 0.0 };
    button_row([x + 8.0 + pad, y + h - 66.0, (w - 16.0 - pad).max(0.0), 20.0], 3, col)
}
fn book_rect(p: Rect, view: View) -> Rect { if view == View::Item { bottom_row(p).0 } else { action(p, 2) } }
fn bottom_row([x,y,w,h]: Rect) -> (Rect, Rect) {
    let r = [x + 8.0, y + h - 26.0, (w - 16.0).max(0.0), 20.0];
    (button_row(r, 2, 0), button_row(r, 2, 1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn catalog() -> Vec<EnchantmentInfo> {
        vec![EnchantmentInfo::new("minecraft:sharpness".into(), 5, 1, 1, false, mod_api::Text::literal("Sharpness")), EnchantmentInfo::new("custom:glow".into(), 300, 1, 1, false, mod_api::Text::literal("Glow"))]
    }

    fn screen() -> EnchantsScreen {
        let mut s = EnchantsScreen::new(&world::Snapshot { in_world: true, ..Default::default() }, catalog());
        s.access = Ok(());
        s.operator = true;
        for badge in &mut s.badges { badge.supported = Some(true); }
        s
    }

    fn select(s: &mut EnchantsScreen, id: &str) {
        let idx = s.catalog.iter().position(|entry| entry.id == id).unwrap();
        s.list.sel = s.results.iter().position(|&r| r == idx).unwrap();
        s.chosen = true;
    }

    #[test]
    fn level_cap_is_vanilla_max() {
        assert_eq!(parse_level("5", 5), Some(5));
        assert_eq!(parse_level("6", 5), None);
        assert_eq!(parse_level("255", 5), None); // Kotlin 1..255 dropped
        assert_eq!(parse_level("0", 5), None);
        assert_eq!(parse_level("", 5), None);
        assert_eq!(parse_level("1x", 5), None);
        assert_eq!(parse_level("1", 1), Some(1));
        assert_eq!(parse_level("2", 1), None);
    }

    #[test]
    fn add_queues_vanilla_enchant_for_revalidation() {
        let mut s = screen();
        select(&mut s, "minecraft:sharpness");
        s.level = "3".into();
        assert_eq!(s.add(), ScreenAction::None);
        assert_eq!(s.pending.take(), Some(Request::Add("/enchant @s minecraft:sharpness 3".into())));
        s.level = "6".into();
        assert!(matches!(s.add(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Level must be an ASCII integer from 1 to 5"));
        s.set_max();
        assert_eq!(s.level, "5");
        assert_eq!(s.command().unwrap(), "/enchant @s minecraft:sharpness 5");
    }

    #[test]
    fn world_gate_and_no_selection() {
        let mut s = EnchantsScreen::new(&world::Snapshot::default(), catalog());
        assert_eq!(s.add(), ScreenAction::Toast("Join a world first".into()));
        let mut s = screen();
        s.query = "zzzznomatch".into();
        s.rebuild();
        assert!(s.results.is_empty());
        assert!(matches!(s.add(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Choose an enchantment"));
    }

    #[test]
    fn fuzzy_search_filters_catalog() {
        let mut s = screen();
        assert_eq!(s.results.len(), s.catalog.len());
        for c in "sharp".chars() {
            s.focus = Focus::Search;
            s.ch(c);
        }
        assert!(s.results.iter().any(|&i| s.catalog[i].id == "minecraft:sharpness"));
        assert!(s.results.len() < s.catalog.len());
    }

    #[test]
    fn search_resets_scroll_and_level_controls_fit_narrow_panel() {
        let mut s = screen();
        s.list.scroll = 20;
        s.ch('s');
        assert_eq!(s.list.scroll, 0);
        s.list.scroll = 1;
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.list.scroll, 0);
        let panel = panel_rect([180.0, 600.0], PANEL_W, PANEL_H);
        let (level, max) = level_row(panel);
        assert!(level[0] + level[2] <= max[0]);
        assert!(max[0] + max[2] <= panel[0] + panel[2]);
    }

    #[test]
    fn registry_reload_preserves_selection_and_uses_new_limits() {
        let mut s = screen();
        select(&mut s, "custom:glow");
        s.set_max();
        assert_eq!(s.command().unwrap(), "/enchant @s custom:glow 300");
        s.sync(true, vec![EnchantmentInfo::new("custom:glow".into(), 7, 1, 1, false, mod_api::Text::literal("Glow")), EnchantmentInfo::new("a:other".into(), 1, 1, 1, false, mod_api::Text::literal("Other"))]);
        assert_eq!(s.catalog[s.selected().unwrap()].id, "custom:glow");
        assert_eq!(s.add(), ScreenAction::None);
        s.set_max();
        assert!(s.command().is_err()); // catalog alone cannot grant access
        s.access = Ok(());
        s.operator = true;
        s.badges[s.results[s.list.sel]].supported = Some(true);
        assert_eq!(s.command().unwrap(), "/enchant @s custom:glow 7");
        s.sync(true, vec![EnchantmentInfo::new("a:other".into(), 1, 1, 1, false, mod_api::Text::literal("Other"))]);
        assert_eq!(s.selected(), None);
        assert_eq!(s.add(), ScreenAction::None);
        s.sync(true, Vec::new());
        assert_eq!(s.selected(), None);
        s.sync(false, catalog());
        assert_eq!(s.add(), ScreenAction::Toast("Join a world first".into()));
    }

    #[test]
    fn clicking_catalog_row_focuses_level() {
        let mut s = screen();
        let rect = list_rect(panel_rect(SIZE, PANEL_W, PANEL_H), s.view);
        s.click([rect[0] + 10.0, rect[1] + 5.0], SIZE);
        assert_eq!(s.focus, Focus::Level);
    }

    #[test]
    fn explicit_selection_required_after_search_and_navigation() {
        let mut s = screen();
        assert_eq!(s.add(), ScreenAction::None);
        select(&mut s, "minecraft:sharpness");
        assert!(s.command().is_ok());
        s.focus = Focus::Search;
        s.ch('s');
        assert_eq!(s.add(), ScreenAction::None);
        s.focus = Focus::List;
        s.activate();
        assert!(s.command().is_ok());
        s.focus = Focus::Search;
        s.key("key.keyboard.backspace", 0);
        s.focus = Focus::List;
        s.key("key.keyboard.home", 0);
        s.activate();
        s.focus = Focus::List;
        s.key("key.keyboard.down", 0);
        assert_eq!(s.add(), ScreenAction::None);
    }

    #[test]
    fn catalog_uses_description_and_marks_curses() {
        let entry = EnchantmentInfo::new("example:odd_name".into(), 1, 1, 1, true, mod_api::Text::literal("Binding Curse"));
        let mut s = EnchantsScreen::new(&world::Snapshot::default(), vec![entry]);
        assert_eq!(entry_label(&s.catalog[0]), "Binding Curse");
        assert!(matches!(&s.list.rows[0], Row::Buttons(labels) if labels[0].contains("curse")));
        for c in "binding".chars() { s.ch(c); }
        assert_eq!(s.results.len(), 1);
    }

    #[test]
    fn navigation_and_draw() {
        let mut s = screen();
        s.focus = Focus::Search;
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.focus, Focus::List);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.list.sel, 1);
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.focus, Focus::Level);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Enchantments"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Add (/enchant)"));
        assert_eq!(d.clip_depth, 0);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None);
        assert_eq!(s.focus, Focus::List);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn both_components_conflicts_search_and_read_only() {
        let mut s = EnchantsScreen::compatibility(None);
        let item = Item {
            current: levels(Some(Tag::compound([("custom:glow", Tag::Short(3))]))).unwrap(),
            other: levels(Some(Tag::compound([("minecraft:sharpness", Tag::Byte(2))]))).unwrap(),
            ..Default::default()
        };
        assert!(levels(Some(Tag::compound([("bad id", Tag::Int(2))]))).is_none());
        assert!(levels(Some(Tag::compound([("custom:glow", Tag::Int(256))]))).is_none());
        let catalog = catalog();
        let facts = badges(&catalog, &item, |id| id == "minecraft:sharpness", |a, b| { assert_ne!(a,b); false });
        assert_eq!(facts[0].conflicts, ["Glow"]);
        assert_eq!(facts[1].conflicts, ["Sharpness"]);
        s.refresh(item, facts, catalog);
        for c in "compatible conflicts GLOW".chars() { s.ch(c); }
        assert_eq!(s.results, [0]);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.focus, Focus::List);
        for key in ["key.keyboard.d", "key.keyboard.enter", "key.keyboard.delete"] {
            assert_eq!(s.key(key, 8), ScreenAction::None);
        }
        assert!(s.pending.is_none());
    }

    #[test]
    fn held_selection_focus_guard_and_stale_request() {
        let mut s = screen();
        s.item.current.insert("minecraft:sharpness".into(), 3);
        s.switch(View::Item);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.level, "3");
        assert_eq!(s.focus, Focus::Level);
        s.ch('4');
        assert_eq!(s.level, "4");
        s.key("key.keyboard.space", 0);
        s.key("key.keyboard.enter", 3);
        assert!(s.pending.is_none());
        s.key("key.keyboard.enter", 8);
        assert!(s.pending.is_some());
        s.refresh(Item { slot: Some(4), ..Default::default() }, s.badges.clone(), s.catalog.clone());
        assert!(!s.chosen && s.pending.is_none());
        s.key("key.keyboard.escape", 0);
        s.key("key.keyboard.space", 1);
        assert!(s.view == View::Item);
        s.key("key.keyboard.space", 0);
        assert_eq!(s.focus, Focus::Search);
        s.key("key.keyboard.tab", 1);
        assert_eq!(s.focus, Focus::Close);
    }

    #[test]
    fn unavailable_actions_never_send() {
        let mut s = screen();
        select(&mut s, "minecraft:sharpness");
        let i = s.selected().unwrap();
        for permission in [None, Some(0), Some(1)] {
            s.operator = permissions::permission_granted(2, permission);
            assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
            assert!(s.pending.is_none());
        }
        s.operator = true;
        s.access = Err("Creative mode required");
        s.item.current.insert("minecraft:sharpness".into(), 2);
        s.add();
        s.key("key.keyboard.d", 2);
        assert!(s.pending.is_none());
        s.access = Ok(());
        s.badges[i].supported = Some(false);
        assert!(s.command().is_err());
        s.badges[i].supported = Some(true);
        s.badges[i].conflicts.push("Smite".into());
        assert!(s.command().is_err());
        s.badges[i].conflicts.clear();
        s.catalog[i].id.push_str(" 1\\n/give");
        s.add();
        s.key("key.keyboard.delete", 0);
        assert!(s.pending.is_none());
    }

    #[test]
    fn disconnect_cancels_requests_before_world_access() {
        struct Offline;
        impl mod_api::Host for Offline {}
        mod_api::impl_host_areas!(Offline);
        impl mod_api::ClientHost for Offline {}
        impl mod_api::prelude::MenusClientHost for Offline {
            fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
        }
        mod_api::impl_client_host_areas!(Offline, except(menus));
        for in_world in [true, false] {
            let mut s = screen();
            select(&mut s, "minecraft:sharpness");
            s.item.current.insert("minecraft:sharpness".into(), 1);
            if in_world { s.key("key.keyboard.d", 8); } else { s.add(); }
            assert!(s.pending.is_some());
            s.update(&mut Offline, &world::Snapshot { in_world, ..Default::default() });
            assert!(s.pending.is_none() && !s.chosen && s.access.is_err());
            assert!(s.item.current.is_empty() && s.results.is_empty());
        }
    }

    #[test]
    fn short_windows_page_and_hit_test_last_row() {
        let mut s = screen();
        let entries = (0..43).map(|i| EnchantmentInfo::new(format!("test:item{i}"), 1, 1, 1, false, mod_api::Text::literal(format!("Item {i}")))).collect();
        s.sync(true, entries);
        for size in [[180., 200.], [320., 240.], [560., 240.], [800., 300.]] {
            for view in [View::Catalog, View::Compatibility] {
                s.switch(view);
                let mut d = MockDraw::default();
                s.draw(&mut d, size, [-1.; 2], 0);
                s.key("key.keyboard.down", 0);
                s.key("key.keyboard.end", 0);
                let p = panel_rect(size, PANEL_W, PANEL_H);
                let (pos, r) = s.cells(p).last().unwrap();
                assert_eq!(pos, 42);
                assert!(r[1] + r[3] <= if view == View::Catalog { level_row(p).0[1] } else { bottom_row(p).0[1] });
                s.click([r[0] + 1., r[1] + 1.], size);
                assert!(s.chosen);
                assert!(d.fills.iter().all(|([x,y,w,h],_)| *x >= 0. && *y >= 0. && x+w <= size[0] && y+h <= size[1]));
                assert_eq!(d.clip_depth, 0);
            }
        }
    }
}
