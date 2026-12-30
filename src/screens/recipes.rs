// Crafting recipe browser using client-visible SDK recipe data.

use super::{draw_panel, list_panel, screen_bg, title, List, Row, ScreenAction};
use mod_api::{ClientHost, Ingredient, ItemKey, ItemStack, Recipe, RecipeRule};

fn recipe_inputs(recipe: &Recipe) -> Vec<&Ingredient> {
    match &recipe.rule {
        Some(RecipeRule::Stonecutting { input, .. }) => vec![input],
        Some(RecipeRule::SmithingTransform { template, base, addition, .. }) => {
            template.iter().chain(std::iter::once(base)).chain(addition.iter()).collect()
        }
        Some(RecipeRule::SmithingTrim { template, base, addition, .. }) => vec![template, base, addition],
        Some(_) => Vec::new(),
        None => recipe.ingredients.iter().collect(),
    }
}

fn recipe_output(recipe: &Recipe) -> Option<&ItemStack> {
    match &recipe.rule {
        Some(RecipeRule::Stonecutting { result, .. }) => Some(result),
        _ => recipe.results.first(),
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Availability { Available, Missing, Unknown }

impl Availability {
    fn label(self) -> &'static str {
        match self { Self::Available => "Available", Self::Missing => "Missing ingredients", Self::Unknown => "Availability unknown" }
    }
}

// Find a distinct inventory unit for every ingredient, including overlapping alternatives.
fn ingredient_status<K: Eq>(ingredients: &[Option<Vec<K>>], inventory: Option<&[(K, u32)]>) -> Vec<Availability> {
    let Some(inventory) = inventory else { return vec![Availability::Unknown; ingredients.len()] };
    let units: Vec<&K> = inventory.iter().flat_map(|(key, count)| std::iter::repeat_n(key, (*count as usize).min(ingredients.len()))).collect();
    fn assign<K: Eq>(i: usize, ingredients: &[Option<Vec<K>>], units: &[&K], seen: &mut [bool], assigned: &mut [Option<usize>]) -> bool {
        for (j, key) in units.iter().enumerate() {
            if seen[j] || !ingredients[i].as_ref().is_some_and(|keys| keys.contains(key)) { continue; }
            seen[j] = true;
            if assigned[j].is_none() || assign(assigned[j].unwrap(), ingredients, units, seen, assigned) {
                assigned[j] = Some(i);
                return true;
            }
        }
        false
    }
    let mut assigned = vec![None; units.len()];
    for i in 0..ingredients.len() {
        if ingredients[i].is_some() { assign(i, ingredients, &units, &mut vec![false; units.len()], &mut assigned); }
    }
    let mut status: Vec<_> = ingredients.iter().map(|keys| if keys.is_some() { Availability::Missing } else { Availability::Unknown }).collect();
    for i in assigned.into_iter().flatten() { status[i] = Availability::Available; }
    status
}

fn availability<K: Eq>(ingredients: &[Option<Vec<K>>], inventory: Option<&[(K, u32)]>) -> Availability {
    let status = ingredient_status(ingredients, inventory);
    if status.contains(&Availability::Missing) { Availability::Missing }
    else if status.is_empty() || status.contains(&Availability::Unknown) { Availability::Unknown }
    else { Availability::Available }
}

fn craft_count<K: Eq + Clone>(ingredients: &[Option<Vec<K>>], inventory: Option<&[(K, u32)]>) -> Option<usize> {
    let inventory = inventory?;
    if ingredients.is_empty() || ingredients.iter().any(Option::is_none) { return None; }
    let (mut low, mut high) = (0, 65);
    while low + 1 < high {
        let mid = (low + high) / 2;
        let repeated: Vec<_> = (0..mid).flat_map(|_| ingredients.iter().cloned()).collect();
        if availability(&repeated, Some(inventory)) == Availability::Available { low = mid; } else { high = mid; }
    }
    Some(low)
}

// SDK shaped ingredients omit empty cells and follow pattern order.
fn numbered_pattern(recipe: &Recipe) -> Option<Vec<String>> {
    let pattern = recipe.json.get("pattern")?.as_array()?;
    if pattern.is_empty() || pattern.len() > 3 { return None; }
    let mut count = 0;
    let mut width = None;
    let mut rows = Vec::new();
    for row in pattern {
        let row = row.as_str()?;
        let cells: Vec<_> = row.chars().collect();
        if cells.is_empty() || cells.len() > 3 || width.is_some_and(|w| w != cells.len()) { return None; }
        width = Some(cells.len());
        let mut rendered = Vec::new();
        for cell in cells {
            if cell == ' ' { rendered.push("·".to_string()); }
            else { count += 1; rendered.push(count.to_string()); }
        }
        rows.push(rendered.join(" "));
    }
    if count == recipe.ingredients.len() && count > 0 { Some(rows) } else { None }
}

// Each index refers to recipe_inputs, not a registry or inventory index.
fn preview_cells(recipe: &Recipe) -> [Option<usize>; 9] {
    let mut cells = [None; 9];
    if let Some(pattern) = numbered_pattern(recipe) {
        for (y, row) in pattern.iter().enumerate() {
            for (x, value) in row.split_whitespace().enumerate() {
                cells[y * 3 + x] = value.parse::<usize>().ok().map(|n| n - 1);
            }
        }
    } else if let Some(RecipeRule::SmithingTransform { template, addition, .. }) = &recipe.rule {
        let mut i = 0;
        if template.is_some() { cells[0] = Some(i); i += 1; }
        cells[1] = Some(i); i += 1;
        if addition.is_some() { cells[2] = Some(i); }
    } else {
        for (i, cell) in cells.iter_mut().enumerate().take(recipe_inputs(recipe).len().min(9)) { *cell = Some(i); }
    }
    cells
}

const STATIONS: [(&str, &str); 7] = [
    ("Crafting", "minecraft:crafting"), ("Furnace", "minecraft:smelting"),
    ("Blast furnace", "minecraft:blasting"), ("Smoker", "minecraft:smoking"),
    ("Stonecutter", "minecraft:stonecutting"), ("Smithing", "minecraft:smithing"),
    ("Campfire", "minecraft:campfire_cooking"),
];

fn station_item(kind: &str) -> Option<&'static str> {
    match kind {
        "minecraft:crafting" => Some("minecraft:crafting_table"),
        "minecraft:smelting" => Some("minecraft:furnace"),
        "minecraft:blasting" => Some("minecraft:blast_furnace"),
        "minecraft:smoking" => Some("minecraft:smoker"),
        "minecraft:stonecutting" => Some("minecraft:stonecutter"),
        "minecraft:smithing" => Some("minecraft:smithing_table"),
        "minecraft:campfire_cooking" => Some("minecraft:campfire"),
        _ => None,
    }
}

fn wide_layout(size: [f32; 2]) -> Option<[f32; 4]> {
    let width = (size[0] - 16.0).min(760.0);
    if width < 480.0 || size[1] < 202.0 { return None; }
    Some([(size[0] - width) / 2.0, 8.0, width, (size[1] - 16.0).max(0.0)])
}

fn station_rect(panel: [f32; 4], index: usize) -> [f32; 4] {
    let width = panel[2] / (STATIONS.len() + 1) as f32;
    [panel[0] + width * index as f32, panel[1] + 24.0, width, 20.0]
}

fn tool_rect(panel: [f32; 4], index: usize) -> [f32; 4] {
    super::button_row([panel[0], panel[1] + 68.0, panel[2], 20.0], 2, index)
}

fn result_rect(panel: [f32; 4], row: usize) -> [f32; 4] {
    [panel[0], panel[1] + 94.0 + row as f32 * 22.0, panel[2] / 2.0 - 4.0, 20.0]
}

fn result_capacity(panel: [f32; 4]) -> usize {
    (((panel[3] - 146.0) / 22.0).floor() as usize).clamp(1, 12)
}

const SOURCE_STATUS: &str = "[C] client index, not origin; server data may be incomplete";

fn ingredient_tooltip(ingredient: &Ingredient) -> String {
    if !ingredient.order.is_empty() { ingredient.order.join(" / ") }
    else if !ingredient.items.is_empty() {
        let mut items: Vec<_> = ingredient.items.iter().map(String::as_str).collect();
        items.sort_unstable();
        items.join(" / ")
    } else { "Custom or empty ingredient".into() }
}

fn inside(mouse: [f32; 2], rect: [f32; 4]) -> bool {
    mouse[0] >= rect[0] && mouse[1] >= rect[1] && mouse[0] < rect[0] + rect[2] && mouse[1] < rect[1] + rect[3]
}

pub struct RecipesScreen {
    recipes: Vec<Recipe>,
    labels: Vec<String>,
    ingredients: Vec<Vec<Option<Vec<ItemKey>>>>,
    inventory: Option<Vec<(ItemKey, u32)>>,
    station_icons: Vec<Option<ItemKey>>,
    matches: Vec<usize>,
    query: String,
    station: usize,
    craftable_only: bool,
    selected: Option<usize>,
    list: List,
    pub pending_clipboard: Option<String>,
    pub pending_reload: bool,
    notice: String,
}

impl RecipesScreen {
    pub fn new(host: &dyn ClientHost) -> Self {
        let mut recipes: Vec<_> = STATIONS.iter().flat_map(|(_, kind)| host.recipes_of_type(kind).to_vec()).collect();
        recipes.sort_by(|a, b| a.id.cmp(&b.id));
        let labels = recipes.iter().map(|r| {
            recipe_output(r).map(|s| host.hover_name(s)).filter(|name| !name.is_empty())
                .unwrap_or_else(|| if recipe_output(r).is_none() { "Dynamic output".into() } else { "Unknown output".into() })
        }).collect();
        let ingredients = recipes.iter().map(|r| recipe_inputs(r).iter().map(|i| i.item_keys(host).ok().map(|keys| keys.to_vec())).collect()).collect();
        let station_icons = STATIONS.iter().map(|(_, kind)| station_item(kind)
            .and_then(|id| mod_api::Identifier::parse(id).ok())
            .and_then(|id| host.item_key(&id))).collect();
        let mut screen = Self { recipes, labels, ingredients, inventory: None, station_icons, matches: Vec::new(), query: String::new(), station: 0, craftable_only: false, selected: None, list: List::new(Vec::new()), pending_clipboard: None, pending_reload: false, notice: String::new() };
        screen.update_inventory(host);
        screen.rebuild();
        screen
    }

    pub fn reload(&mut self, host: &dyn ClientHost) {
        let selected = self.selected.map(|i| self.recipes[i].id.clone());
        let mut fresh = Self::new(host);
        fresh.query = self.query.clone();
        fresh.station = self.station;
        fresh.craftable_only = self.craftable_only;
        fresh.rebuild();
        fresh.selected = selected.and_then(|id| fresh.matches.iter().copied().find(|&i| fresh.recipes[i].id == id));
        fresh.rebuild();
        *self = fresh;
    }

    /// Concrete selected output only; dynamic smithing output must not be fabricated.
    pub fn selected_output(&self) -> Option<ItemStack> {
        self.selected.and_then(|i| self.recipes.get(i)).and_then(|recipe| {
            if matches!(recipe.rule, Some(RecipeRule::SmithingTransform { .. } | RecipeRule::SmithingTrim { .. })) { None }
            else { recipe_output(recipe).cloned() }
        })
    }

    pub fn clipboard_result(&mut self, success: bool) {
        self.notice = if success { "Copied recipe ID" } else { "Clipboard unavailable; not copied" }.into();
        self.rebuild();
    }

    pub fn update_inventory(&mut self, host: &dyn ClientHost) {
        let inventory = host.local_player().and_then(|p| p.inventory(host))
            .map(|stacks| stacks.iter().map(|s| (s.item(), s.count())).collect());
        if self.inventory != inventory {
            self.inventory = inventory;
            self.rebuild();
        }
    }

    fn rebuild(&mut self) {
        let mut matches: Vec<_> = self.recipes.iter().enumerate().filter_map(|(i, r)| {
            if self.station != 0 && r.kind != STATIONS[self.station - 1].1 { return None; }
            if self.craftable_only && availability(&self.ingredients[i], self.inventory.as_deref()) != Availability::Available { return None; }
            let score = [crate::fuzzy::score(&self.query, &r.id), crate::fuzzy::score(&self.query, &self.labels[i]), crate::fuzzy::score(&self.query, &r.group)]
                .into_iter().chain(recipe_inputs(r).into_iter().flat_map(|ingredient| {
                    ingredient.items.iter().chain(ingredient.order.iter()).map(|item| crate::fuzzy::score(&self.query, item))
                })).flatten().min()?;
            Some((i, score))
        }).collect();
        matches.sort_by_key(|&(_, score)| score);
        self.matches = matches.into_iter().map(|(i, _)| i).collect();
        if self.selected.is_some_and(|i| !self.matches.contains(&i)) { self.selected = self.matches.first().copied(); }
        let mut rows = vec![Row::Label(format!("Search: {}", self.query))];
        if let Some(i) = self.selected {
            let recipe = &self.recipes[i];
            rows.push(Row::Label(format!("[C] {}", recipe.id)));
            rows.push(Row::Label(SOURCE_STATUS.into()));
            if let Some(pos) = self.matches.iter().position(|&index| index == i) {
                rows.push(Row::Label(format!("Result {} of {}", pos + 1, self.matches.len())));
            }
            if !recipe.group.is_empty() { rows.push(Row::Label(format!("Recipe group: {}", recipe.group))); }
            rows.push(Row::Label("Up/Down: previous/next result".into()));
            rows.push(Row::Label(format!("Output: {}", self.labels[i])));
            if let Some(pattern) = numbered_pattern(recipe) {
                rows.push(Row::Label("Shaped pattern (numbers match inputs):".into()));
                for row in pattern { rows.push(Row::Label(format!("  {row}"))); }
            } else if recipe.json.get("type").and_then(|t| t.as_str()).is_some_and(|t| t.ends_with(":crafting_shapeless")) {
                rows.push(Row::Label("Shapeless".into()));
            }
            rows.push(Row::Label(format!("Workstation: {}", STATIONS.iter().find(|(_, kind)| *kind == recipe.kind).map_or("Unknown", |(name, _)| *name))));
            if let Some(stack) = recipe_output(recipe) { rows.push(Row::Label(format!("Output count: {}", stack.count()))); }
            if let Some(RecipeRule::SmithingTransform { result, .. }) = &recipe.rule {
                if let Some(item) = &result.item { rows.push(Row::Label(format!("Output item: {item}"))); }
                rows.push(Row::Label(format!("Template count: {}; output components depend on input", result.count)));
            } else if matches!(recipe.rule, Some(RecipeRule::SmithingTrim { .. })) {
                rows.push(Row::Label("Output depends on smithing inputs".into()));
            }
            if let Some(ticks) = recipe.cooking_time { rows.push(Row::Label(format!("Cooking time: {ticks} ticks"))); }
            if matches!(recipe.kind.as_str(), "minecraft:smelting" | "minecraft:blasting" | "minecraft:smoking") {
                rows.push(Row::Label("Fuel examples (vanilla estimates; server values may differ):".into()));
                for (name, burn) in [("Coal / charcoal", 1600u32), ("Lava bucket", 20000), ("Stick", 100)] {
                    let estimate = recipe.cooking_time.filter(|&ticks| ticks > 0)
                        .map(|ticks| format!("{} items per fuel", burn / ticks))
                        .unwrap_or_else(|| "yield unknown".into());
                    rows.push(Row::Label(format!("  {name}: {burn} ticks; {estimate}")));
                }
                rows.push(Row::Label("Estimates assume continuous cooking; fuel availability not checked".into()));
            }
            if let Some(xp) = recipe.experience { rows.push(Row::Label(format!("Experience: {xp}"))); }
            rows.push(Row::Label(format!("Inventory: {}", availability(&self.ingredients[i], self.inventory.as_deref()).label())));
            if let Some(count) = craft_count(&self.ingredients[i], self.inventory.as_deref()) {
                rows.push(Row::Label(format!("Ingredient batches: {}{} (maximum 64; excludes fuel and workstation)", count, if count == 64 { "+" } else { "" })));
            }
            let inputs = recipe_inputs(recipe);
            if inputs.is_empty() {
                rows.push(Row::Label("Dynamic or unavailable ingredients".into()));
            }
            let statuses = ingredient_status(&self.ingredients[i], self.inventory.as_deref());
            for (index, (ingredient, status)) in inputs.into_iter().zip(statuses).enumerate() {
                let names = ingredient_tooltip(ingredient);
                rows.push(Row::Label(format!("{}. {names} [{}]", index + 1, status.label())));
            }
            rows.push(Row::Buttons(vec!["Copy recipe ID".into(), "Back to results".into()]));
            if !self.notice.is_empty() { rows.push(Row::Label(self.notice.clone())); }
        } else {
            rows.push(Row::Buttons(vec![format!("Workstation: {} (click to change)", if self.station == 0 { "All" } else { STATIONS[self.station - 1].0 })]));
            rows.push(Row::Buttons(vec![format!("Craftable only: {}", if self.craftable_only { "On" } else { "Off" })]));
            rows.push(Row::Label(format!("{} recipes; {}", self.matches.len(), SOURCE_STATUS)));
            rows.push(Row::Label("Availability checks inventory ingredients only; unknown recipes excluded when filtered".into()));
            if self.recipes.is_empty() {
                rows.push(Row::Label("No recipes available; server data may not be synced".into()));
            } else if self.matches.is_empty() {
                rows.push(Row::Label("No matching recipes".into()));
            }
            for &i in &self.matches {
                rows.push(Row::Buttons(vec![format!("[C] {} — {} [{}]", self.labels[i], self.recipes[i].id, availability(&self.ingredients[i], self.inventory.as_deref()).label())]));
            }
            rows.push(Row::Buttons(vec!["Reload".into(), "Back".into()]));
        }
        rows.push(Row::Buttons(vec!["Loom / banner tool (not recipes)".into(), "Enchantment compatibility".into()]));
        self.list.set_rows(rows);
    }

    fn activate(&mut self, action: usize) -> ScreenAction {
        let tools = if self.selected.is_some() { 2 } else { self.matches.len() + 4 };
        if action == tools { return ScreenAction::Open("banner"); }
        if action == tools + 1 { return ScreenAction::Open("enchantment_compatibility"); }
        if let Some(i) = self.selected {
            if action == 0 {
                self.pending_clipboard = Some(self.recipes[i].id.clone());
                return ScreenAction::None;
            }
            self.selected = None;
            self.notice.clear();
        } else if action == 0 {
            self.station = (self.station + 1) % (STATIONS.len() + 1);
        } else if action == 1 {
            self.craftable_only = !self.craftable_only;
        } else if let Some(&i) = self.matches.get(action - 2) {
            self.selected = Some(i);
        } else if action == self.matches.len() + 2 {
            self.pending_reload = true;
            return ScreenAction::None;
        } else {
            return ScreenAction::Back;
        }
        self.list.sel = 0;
        self.list.scroll = 0;
        self.rebuild();
        ScreenAction::None
    }

    pub fn key(&mut self, key: &str, _: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" if self.selected.is_some() => self.activate(1),
            "key.keyboard.up" | "key.keyboard.down" if self.selected.is_some() => {
                if let Some(pos) = self.matches.iter().position(|&i| Some(i) == self.selected) {
                    let next = if key == "key.keyboard.up" { pos.saturating_sub(1) } else { (pos + 1).min(self.matches.len() - 1) };
                    self.selected = Some(self.matches[next]);
                    self.notice.clear();
                    self.list.sel = 0;
                    self.list.scroll = 0;
                    self.rebuild();
                }
                ScreenAction::None
            }
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.backspace" => {
                self.query.pop(); self.list.sel = 0; self.list.scroll = 0; self.rebuild(); ScreenAction::None
            }
            _ => match self.list.key(key) { Some(action) => self.activate(action), None => ScreenAction::None },
        }
    }

    pub fn ch(&mut self, c: char) {
        if !c.is_control() && self.query.chars().count() < 128 {
            self.query.push(c); self.list.sel = 0; self.list.scroll = 0; self.rebuild();
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if let Some(panel) = wide_layout(size) {
            for index in 0..=STATIONS.len() {
                if inside(mouse, station_rect(panel, index)) {
                    self.station = index;
                    self.rebuild();
                    return ScreenAction::None;
                }
            }
            let filter = [panel[0], panel[1] + 46.0, panel[2], 20.0];
            if inside(mouse, filter) {
                self.craftable_only = !self.craftable_only;
                self.rebuild();
                return ScreenAction::None;
            }
            for (index, id) in ["banner", "enchantment_compatibility"].iter().enumerate() {
                if inside(mouse, tool_rect(panel, index)) { return ScreenAction::Open(id); }
            }
            let capacity = result_capacity(panel);
            let start = self.selected.and_then(|i| self.matches.iter().position(|&v| v == i)).unwrap_or(0) / capacity * capacity;
            for row in 0..capacity {
                if inside(mouse, result_rect(panel, row)) {
                    if let Some(&i) = self.matches.get(start + row) {
                        self.selected = Some(i);
                        self.list.scroll = 0;
                        self.list.sel = 0;
                        self.rebuild();
                    }
                    return ScreenAction::None;
                }
            }
            let footer = [panel[0], panel[1] + panel[3] - 20.0, panel[2], 20.0];
            for index in 0..3 {
                if inside(mouse, super::button_row(footer, 3, index)) {
                    return match index {
                        0 => { if let Some(i) = self.selected { self.pending_clipboard = Some(self.recipes[i].id.clone()); } ScreenAction::None },
                        1 => { self.pending_reload = true; ScreenAction::None },
                        _ => ScreenAction::Back,
                    };
                }
            }
            if self.selected.is_some() {
                return match self.list.click(mouse, self.content_panel(size)) {
                    Some(action) => self.activate(action), None => ScreenAction::None,
                };
            }
            return ScreenAction::None;
        }
        match self.list.click(mouse, self.content_panel(size)) {
            Some(action) => self.activate(action), None => ScreenAction::None,
        }
    }
    pub fn scroll(&mut self, delta: f64) { self.list.scroll(delta); }
    pub fn tick(&mut self) {}
    fn content_panel(&self, size: [f32; 2]) -> [f32; 4] {
        if let Some(panel) = wide_layout(size) {
            return [panel[0] + panel[2] / 2.0 + 4.0, panel[1] + 94.0 + 92.0, panel[2] / 2.0 - 4.0, (panel[3] - 94.0 - 92.0 - 28.0).max(0.0)];
        }
        let mut panel = list_panel(size, &self.list, 440.0);
        if self.selected.is_some() {
            let full = super::panel_rect(size, 440.0, panel[3] + 92.0);
            let preview = 92.0_f32.min(full[3]);
            panel = [full[0], full[1] + preview, full[2], full[3] - preview];
        }
        panel
    }

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        self.draw_with_tooltips(d, size, mouse, now, &mut |_, _, _| false);
    }

    /// The callback draws an item tooltip and returns true when it handled the stack.
    pub fn draw_with_tooltips(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64, tooltip_draw: &mut dyn FnMut(&mut dyn mod_api::DrawContext, &ItemStack, [f32; 2]) -> bool) {
        let mut tooltip_stack = None;
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = self.content_panel(size);
        let preview = 92.0_f32.min((size[1] - 16.0).max(1.0));
        let wide = wide_layout(size);
        let full = if self.selected.is_some() { [panel[0], panel[1] - preview, panel[2], panel[3] + preview] } else { panel };
        if let Some(outer) = wide {
            draw_panel(d, outer);
            d.text(&super::fit(d, &format!("Search: {}", self.query), outer[2] - 8.0), [outer[0] + 4.0, outer[1] + 6.0], super::TEXT, true);
            for index in 0..=STATIONS.len() {
                let label = if index == 0 { "All" } else { STATIONS[index - 1].0 };
                super::button(d, station_rect(outer, index), label, mouse, self.station == index, true);
            }
            super::button(d, [outer[0], outer[1] + 46.0, outer[2], 20.0], &format!("Craftable only: {}", if self.craftable_only { "On" } else { "Off" }), mouse, self.craftable_only, true);
            for (index, label) in ["Loom / banner tool (not recipes)", "Enchantment compatibility"].iter().enumerate() {
                super::button(d, tool_rect(outer, index), label, mouse, false, true);
            }
            let capacity = result_capacity(outer);
            let start = self.selected.and_then(|i| self.matches.iter().position(|&v| v == i)).unwrap_or(0) / capacity * capacity;
            for (row, &i) in self.matches.iter().skip(start).take(capacity).enumerate() {
                super::button(d, result_rect(outer, row), &format!("[C] {}", self.labels[i]), mouse, self.selected == Some(i), true);
            }
            if self.selected.is_none() {
                let message = if self.recipes.is_empty() { "No recipes available; server data may not be synced" } else if self.matches.is_empty() { "No matching recipes" } else { "Select a recipe" };
                let x = outer[0] + outer[2] / 2.0 + 8.0;
                d.text(&super::fit(d, message, outer[2] / 2.0 - 12.0), [x, outer[1] + 100.0], super::TEXT, false);
                d.text(&super::fit(d, SOURCE_STATUS, outer[2] / 2.0 - 12.0), [x, outer[1] + 113.0], super::TEXT, false);
            }
            let footer = [outer[0], outer[1] + outer[3] - 20.0, outer[2], 20.0];
            for (index, label) in ["Copy recipe ID", "Reload", "Back (Esc)"].iter().enumerate() {
                super::button(d, super::button_row(footer, 3, index), label, mouse, false, index != 0 || self.selected.is_some());
            }
        } else {
            draw_panel(d, full);
            title(d, full, "Recipes by workstation");
        }
        let mut tooltip = wide.filter(|_| self.selected.is_none()).and_then(|outer| {
            let x = outer[0] + outer[2] / 2.0 + 8.0;
            inside(mouse, [x, outer[1] + 111.0, (outer[2] / 2.0 - 12.0).max(0.0), 13.0]).then(|| SOURCE_STATUS.to_string())
        });
        if let Some(i) = self.selected {
            let recipe = &self.recipes[i];
            let statuses = ingredient_status(&self.ingredients[i], self.inventory.as_deref());
            let x = full[0] + 10.0;
            let y = full[1] + 28.0;
            if d.push_clip([full[0] + 1.0, y, (full[2] - 2.0).max(0.0), (full[3] - 30.0).max(0.0)]).is_ok() {
                let clip = [full[0] + 1.0, y, (full[2] - 2.0).max(0.0), (full[3] - 30.0).max(0.0)];
                for (cell, input) in preview_cells(recipe).iter().enumerate() {
                    let at = [x + (cell % 3) as f32 * 20.0, y + (cell / 3) as f32 * 20.0];
                    d.fill([at[0], at[1], 19.0, 19.0], 0xff415877);
                    d.fill([at[0] + 1.0, at[1] + 1.0, 17.0, 17.0], 0xff161d29);
                    if let Some(input) = input {
                        if inside(mouse, clip) && inside(mouse, [at[0], at[1], 19.0, 19.0]) {
                            let ingredient = recipe_inputs(recipe).get(*input).copied();
                            tooltip = Some(ingredient.map(ingredient_tooltip).unwrap_or_else(|| "Unknown ingredient".into()));
                        }
                        if let Some(keys) = self.ingredients[i].get(*input).and_then(Option::as_ref).filter(|v| !v.is_empty()) {
                            let key = keys[(now / 1000) as usize % keys.len()];
                            let stack = ItemStack::of(key);
                            if inside(mouse, clip) && inside(mouse, [at[0], at[1], 19.0, 19.0]) { tooltip_stack = Some(stack.clone()); }
                            d.item_stack(&stack, [at[0] + 1.5, at[1] + 1.5], 16.0);
                        } else {
                            d.text("?", [at[0] + 6.0, at[1] + 5.0], 0xffffffff, false);
                        }
                        if statuses.get(*input) == Some(&Availability::Missing) { d.fill([at[0] + 1.0, at[1] + 1.0, 17.0, 17.0], 0x55ffb4a9); }
                    }
                }
                d.text("→", [x + 65.0, y + 25.0], 0xfff2f5fc, false);
                let out = [x + 84.0, y + 20.0];
                d.fill([out[0], out[1], 19.0, 19.0], 0xff415877);
                d.fill([out[0] + 1.0, out[1] + 1.0, 17.0, 17.0], 0xff161d29);
                if inside(mouse, clip) && inside(mouse, [out[0], out[1], 19.0, 19.0]) { tooltip = Some(self.labels[i].clone()); }
                if let Some(stack) = recipe_output(recipe) {
                    if inside(mouse, clip) && inside(mouse, [out[0], out[1], 19.0, 19.0]) { tooltip_stack = Some(stack.clone()); }
                    d.item_stack(stack, [out[0] + 1.5, out[1] + 1.5], 16.0);
                    if stack.count() > 1 { d.text(&stack.count().to_string(), [out[0] + 13.0, out[1] + 11.0], 0xffffffff, true); }
                } else { d.text("?", [out[0] + 6.0, out[1] + 5.0], 0xffffffff, false); }
                if let Some(station) = STATIONS.iter().position(|(_, kind)| *kind == recipe.kind) {
                    let at = [x + 115.0, y + 20.0];
                    if let Some(key) = self.station_icons.get(station).copied().flatten() {
                        let stack = ItemStack::of(key);
                        if inside(mouse, clip) && inside(mouse, [at[0], at[1], 16.0, 16.0]) { tooltip_stack = Some(stack.clone()); }
                        d.item_stack(&stack, at, 16.0);
                    }
                    else { d.text("?", [at[0] + 4.0, at[1] + 3.0], 0xffffffff, false); }
                    if inside(mouse, clip) && inside(mouse, [at[0], at[1], 16.0, 16.0]) { tooltip = Some(format!("Workstation: {}", STATIONS[station].0)); }
                }
                let _ = d.pop_clip();
            }
        }
        if wide.is_none() || self.selected.is_some() { self.list.draw(d, panel, mouse); }
        if !tooltip_stack.as_ref().is_some_and(|stack| tooltip_draw(d, stack, mouse)) {
            if let Some(text) = tooltip { let _ = d.gui_tooltip(&[mod_api::Text::literal(text)], mouse); }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    struct RecipeHost {
        recipes: Arc<[Recipe]>,
        requested: std::cell::RefCell<Vec<String>>,
    }
    impl mod_api::prelude::RecipesHost for RecipeHost {
        fn recipes_of_type(&self, kind: &str) -> Arc<[Recipe]> {
            self.requested.borrow_mut().push(kind.to_string());
            self.recipes.iter().filter(|recipe| recipe.kind == kind).cloned().collect::<Vec<_>>().into()
        }
    }
    impl mod_api::Host for RecipeHost {}
    impl mod_api::prelude::ItemsHost for RecipeHost {
        fn item_key(&self, _: &mod_api::Identifier) -> Option<ItemKey> { None }
    }
    mod_api::impl_host_areas!(RecipeHost, except(recipes, items));
    impl mod_api::ClientHost for RecipeHost {}
    impl mod_api::prelude::MenusClientHost for RecipeHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
    }
    mod_api::impl_client_host_areas!(RecipeHost, except(menus));

    #[test]
    fn source_status_and_ingredient_tooltip_identify_client_data() {
        let mut ingredient = Ingredient::of(vec!["minecraft:stone".into(), "minecraft:granite".into()]);
        ingredient.order.clear();
        assert_eq!(ingredient_tooltip(&ingredient), "minecraft:granite / minecraft:stone");
        ingredient.order = vec!["#minecraft:stone".into()];
        assert_eq!(ingredient_tooltip(&ingredient), "#minecraft:stone");
        assert_eq!(ingredient_tooltip(&Ingredient::of(vec![])), "Custom or empty ingredient");
        let host = RecipeHost { recipes: vec![Recipe::new("test:one", "minecraft:crafting", Arc::default())].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Buttons(labels) if labels.iter().any(|label| label.starts_with("[C] ")))));
        screen.selected = Some(0);
        screen.rebuild();
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text == SOURCE_STATUS)));
    }

    #[test]
    fn selected_output_absent_for_unselected_missing_or_stale_recipe() {
        let host = RecipeHost { recipes: vec![Recipe::new("test:dynamic", "minecraft:crafting", Arc::default())].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        assert!(screen.selected_output().is_none());
        screen.activate(2);
        assert!(screen.selected_output().is_none());
        assert_eq!(screen.activate(3), ScreenAction::Open("enchantment_compatibility"));
        assert!(screen.selected.is_some());
        screen.selected = Some(usize::MAX);
        assert!(screen.selected_output().is_none());
    }

    #[test]
    fn allocation_reassigns_chained_alternatives_without_double_spending() {
        let inputs = vec![Some(vec!["a", "b"]), Some(vec!["b", "c"]), Some(vec!["a"])];
        assert_eq!(ingredient_status(&inputs, Some(&[("a", 1), ("b", 1), ("c", 1)])), vec![Availability::Available; 3]);
        let status = ingredient_status(&inputs, Some(&[("a", 1), ("b", 1)]));
        assert_eq!(status.iter().filter(|&&v| v == Availability::Available).count(), 2);
        assert_eq!(availability(&inputs, Some(&[("a", 1), ("b", 1)])), Availability::Missing);
    }

    #[test]
    fn tool_links_route_from_both_layouts_and_detail() {
        let host = RecipeHost { recipes: vec![Recipe::new("test:one", "minecraft:crafting", Arc::default())].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        let size = [800.0, 500.0];
        let panel = wide_layout(size).unwrap();
        for (index, id) in ["banner", "enchantment_compatibility"].iter().enumerate() {
            let r = tool_rect(panel, index);
            assert_eq!(screen.click([r[0] + r[2] / 2.0, r[1] + r[3] / 2.0], size), ScreenAction::Open(id));
            assert_eq!(screen.activate(screen.matches.len() + 4 + index), ScreenAction::Open(id));
        }
        screen.activate(2);
        for (index, id) in ["banner", "enchantment_compatibility"].iter().enumerate() {
            assert_eq!(screen.activate(2 + index), ScreenAction::Open(id));
            let r = tool_rect(panel, index);
            assert_eq!(screen.click([r[0] + 1.0, r[1] + 1.0], size), ScreenAction::Open(id));
        }
    }

    #[test]
    fn wide_buttons_hit_their_drawn_rectangles() {
        let recipes = vec![Recipe::new("test:one", "minecraft:crafting", Arc::default()), Recipe::new("test:two", "minecraft:smelting", Arc::default())];
        let host = RecipeHost { recipes: recipes.into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        let size = [800.0, 500.0];
        let panel = wide_layout(size).unwrap();
        let center = |r: [f32; 4]| [r[0] + r[2] / 2.0, r[1] + r[3] / 2.0];
        screen.click(center(station_rect(panel, 2)), size);
        assert_eq!(screen.station, 2);
        assert_eq!(screen.matches.len(), 1);
        screen.click(center(result_rect(panel, 0)), size);
        assert_eq!(screen.selected, Some(screen.matches[0]));
        assert!(screen.content_panel(size)[0] > result_rect(panel, 0)[0] + result_rect(panel, 0)[2]);
        let footer = [panel[0], panel[1] + panel[3] - 20.0, panel[2], 20.0];
        screen.click(center(super::super::button_row(footer, 3, 0)), size);
        assert_eq!(screen.pending_clipboard.as_deref(), Some("test:two"));
        screen.click(center(super::super::button_row(footer, 3, 1)), size);
        assert!(screen.pending_reload);
        assert!(matches!(screen.click(center(super::super::button_row(footer, 3, 2)), size), ScreenAction::Back));
        assert!(wide_layout([320.0, 500.0]).is_none());
    }

    #[test]
    fn selection_follows_filtered_results_and_reload() {
        let recipes = ["test:apple", "test:bread"].into_iter()
            .map(|id| Recipe::new(id, "minecraft:crafting", Arc::default())).collect::<Vec<_>>();
        let host = RecipeHost { recipes: recipes.into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        screen.selected = Some(0);
        screen.query = "bread".into();
        screen.rebuild();
        assert_eq!(screen.selected, Some(1));
        screen.reload(&host);
        assert_eq!(screen.selected, Some(1));
        screen.query = "nonexistent".into();
        screen.rebuild();
        assert_eq!(screen.selected, None);
    }

    #[test]
    fn searches_ingredient_ids() {
        let mut recipe = Recipe::new("test:result", "minecraft:crafting", Arc::default());
        recipe.ingredients = vec![Ingredient::of(vec!["minecraft:diamond".into()])];
        let host = RecipeHost { recipes: vec![recipe].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        screen.query = "diamond".into();
        screen.rebuild();
        assert_eq!(screen.matches, vec![0]);
        screen.query = "netherite".into();
        screen.rebuild();
        assert!(screen.matches.is_empty());
    }

    #[test]
    fn searches_groups_and_ingredient_display_names_and_shows_position() {
        let mut recipe = Recipe::new("test:result", "minecraft:crafting", Arc::default());
        recipe.group = "building_blocks".into();
        let mut ingredient = Ingredient::of(vec!["minecraft:stone".into()]);
        ingredient.order = vec!["#minecraft:stone_tool_materials".into()];
        recipe.ingredients = vec![ingredient];
        let host = RecipeHost { recipes: vec![recipe].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        for query in ["building_blocks", "stone_tool_materials"] {
            screen.query = query.into();
            screen.rebuild();
            assert_eq!(screen.matches, vec![0]);
        }
        screen.selected = Some(0);
        screen.rebuild();
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text == "Result 1 of 1")));
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text == "Recipe group: building_blocks")));
    }

    #[test]
    fn fuel_examples_only_apply_to_furnaces() {
        let mut recipe = Recipe::new("test:cooking", "minecraft:smelting", Arc::default());
        recipe.cooking_time = Some(200);
        let host = RecipeHost { recipes: vec![recipe.clone()].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        screen.selected = Some(0);
        screen.rebuild();
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text.contains("Coal / charcoal: 1600 ticks; 8 items per fuel"))));
        recipe.cooking_time = Some(0);
        screen.recipes[0] = recipe;
        screen.rebuild();
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text.contains("yield unknown"))));
        screen.recipes[0].kind = "minecraft:campfire_cooking".into();
        screen.rebuild();
        assert!(!screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text.contains("Fuel examples"))));
    }

    #[test]
    fn reads_crafting_recipes_from_host_and_handles_empty() {
        let host = RecipeHost {
            recipes: vec![Recipe::new("minecraft:torch", "minecraft:crafting", Arc::default()), Recipe::new("minecraft:stick", "minecraft:crafting", Arc::default())].into(),
            requested: Default::default(),
        };
        let screen = RecipesScreen::new(&host);
        assert_eq!(&*host.requested.borrow(), &STATIONS.iter().map(|(_, kind)| kind.to_string()).collect::<Vec<_>>());
        assert_eq!(screen.recipes.iter().map(|r| r.id.as_str()).collect::<Vec<_>>(), vec!["minecraft:stick", "minecraft:torch"]);
        assert_eq!(screen.labels, vec!["Dynamic output", "Dynamic output"]);
        let empty = RecipeHost { recipes: Arc::from([]), requested: Default::default() };
        let screen = RecipesScreen::new(&empty);
        assert!(screen.matches.is_empty());
        assert!(screen.list.rows.iter().any(|row| matches!(row, Row::Label(text) if text.contains("No recipes available"))));
    }

    #[test]
    fn inventory_matching_respects_counts_alternatives_and_unknowns() {
        let ingredients = vec![Some(vec!["oak", "birch"]), Some(vec!["oak"])];
        assert_eq!(availability(&ingredients, Some(&[("oak", 1), ("birch", 1)])), Availability::Available);
        assert_eq!(availability(&ingredients, Some(&[("oak", 1)])), Availability::Missing);
        assert_eq!(availability(&ingredients, Some(&[("oak", 2)])), Availability::Available);
        assert_eq!(availability(&ingredients, None), Availability::Unknown);
        assert_eq!(availability::<&str>(&[], Some(&[])), Availability::Unknown);
        assert_eq!(availability(&[Some(vec!["oak"]), None], Some(&[("oak", 2)])), Availability::Unknown);
        assert_eq!(availability(&[Some(vec!["oak"]), None], Some(&[])), Availability::Missing);
        assert_eq!(availability::<&str>(&[Some(vec![])], Some(&[])), Availability::Missing);
        assert_eq!(ingredient_status(&ingredients, Some(&[("oak", 1), ("birch", 1)])), vec![Availability::Available, Availability::Available]);
        assert_eq!(ingredient_status(&[Some(vec!["oak"]), Some(vec!["oak"]), None], Some(&[("oak", 1)])), vec![Availability::Available, Availability::Missing, Availability::Unknown]);
        assert_eq!(ingredient_status(&ingredients, None), vec![Availability::Unknown, Availability::Unknown]);
    }

    #[test]
    fn batch_count_handles_overlapping_alternatives_and_unknowns() {
        let inputs = vec![Some(vec!["oak", "birch"]), Some(vec!["oak"])];
        assert_eq!(craft_count(&inputs, Some(&[("oak", 3), ("birch", 1)])), Some(2));
        assert_eq!(craft_count(&inputs, Some(&[("oak", 1)])), Some(0));
        assert_eq!(craft_count(&inputs, Some(&[("oak", 200)])), Some(64));
        assert_eq!(craft_count(&inputs, None), None);
        assert_eq!(craft_count(&[Some(vec!["oak"]), None], Some(&[("oak", 2)])), None);
        assert_eq!(craft_count::<&str>(&[], Some(&[])), None);
    }

    #[test]
    fn shaped_pattern_maps_each_occupied_cell_to_its_input() {
        let mut recipe = Recipe::new("test:shape", "minecraft:crafting", Arc::new(serde_json::json!({"pattern": ["A A", " BB"]})));
        recipe.ingredients = (0..4).map(|_| Ingredient::of(vec!["minecraft:stick".into()])).collect();
        assert_eq!(numbered_pattern(&recipe), Some(vec!["1 · 2".into(), "· 3 4".into()]));
        recipe.ingredients.pop();
        assert_eq!(numbered_pattern(&recipe), None);
        recipe.json = Arc::new(serde_json::json!({"pattern": ["A", "AA"]}));
        assert_eq!(numbered_pattern(&recipe), None);
    }

    #[test]
    fn preview_preserves_shaped_holes_and_optional_smithing_slots() {
        let mut recipe = Recipe::new("test:shape", "minecraft:crafting", Arc::new(serde_json::json!({"pattern": [" A", "B "]})));
        recipe.ingredients = vec![Ingredient::of(vec!["a".into()]), Ingredient::of(vec!["b".into()])];
        assert_eq!(preview_cells(&recipe), [None, Some(0), None, Some(1), None, None, None, None, None]);
        recipe.rule = Some(RecipeRule::SmithingTransform {
            template: None, base: Ingredient::of(vec!["base".into()]),
            addition: Some(Ingredient::of(vec!["addition".into()])),
            result: mod_api::RecipeTemplate::new(None, 1, None),
        });
        recipe.json = Arc::default();
        assert_eq!(preview_cells(&recipe), [None, Some(0), Some(1), None, None, None, None, None, None]);
    }

    #[test]
    fn smithing_inputs_include_only_required_slots() {
        let mut recipe = Recipe::new("test:smithing", "minecraft:smithing", Arc::default());
        recipe.rule = Some(RecipeRule::SmithingTransform {
            template: None,
            base: Ingredient::of(vec!["minecraft:iron_sword".into()]),
            addition: Some(Ingredient::of(vec!["minecraft:diamond".into()])),
            result: mod_api::RecipeTemplate::new(None, 1, None),
        });
        let inputs = recipe_inputs(&recipe);
        assert_eq!(inputs.len(), 2);
        assert_eq!(inputs[0].order, ["minecraft:iron_sword"]);
        assert_eq!(inputs[1].order, ["minecraft:diamond"]);
        assert!(recipe_output(&recipe).is_none());
    }

    #[test]
    fn station_icons_and_hover_bounds() {
        assert!(STATIONS.iter().all(|(_, kind)| station_item(kind).is_some()));
        assert_eq!(station_item("unknown"), None);
        assert!(inside([10.0, 20.0], [10.0, 20.0, 16.0, 16.0]));
        assert!(!inside([26.0, 20.0], [10.0, 20.0, 16.0, 16.0]));
    }

    #[test]
    fn craftable_filter_tracks_inventory_and_reload() {
        let host = RecipeHost { recipes: vec![Recipe::new("test:recipe", "minecraft:crafting", Arc::default())].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        assert_eq!(screen.matches.len(), 1);
        screen.activate(1);
        assert!(screen.craftable_only);
        assert!(screen.matches.is_empty());
        screen.reload(&host);
        assert!(screen.craftable_only);
        screen.ingredients[0] = vec![Some(vec![])];
        screen.inventory = Some(vec![]);
        screen.rebuild();
        assert!(screen.matches.is_empty());
        screen.activate(1);
        assert_eq!(screen.matches, vec![0]);
    }

    #[test]
    fn detail_arrows_navigate_filtered_results_and_clamp() {
        let host = RecipeHost { recipes: vec![
            Recipe::new("test:apple", "minecraft:crafting", Arc::default()),
            Recipe::new("test:apricot", "minecraft:crafting", Arc::default()),
            Recipe::new("test:pear", "minecraft:smelting", Arc::default()),
        ].into(), requested: Default::default() };
        let mut screen = RecipesScreen::new(&host);
        screen.station = 1;
        screen.rebuild();
        assert_eq!(screen.matches, vec![0, 1]);
        screen.activate(2);
        screen.key("key.keyboard.up", 0);
        assert_eq!(screen.selected, Some(0));
        screen.notice = "old".into();
        screen.key("key.keyboard.down", 0);
        assert_eq!(screen.selected, Some(1));
        assert!(screen.notice.is_empty());
        screen.key("key.keyboard.down", 0);
        assert_eq!(screen.selected, Some(1));
        screen.key("key.keyboard.up", 0);
        assert_eq!(screen.selected, Some(0));
    }

    #[test]
    fn search_selection_and_back() {
        let recipes = vec![Recipe::new("minecraft:stick", "minecraft:crafting", Arc::default()), Recipe::new("minecraft:torch", "minecraft:crafting", Arc::default())];
        let mut s = RecipesScreen { recipes, labels: vec!["Stick".into(), "Torch".into()], ingredients: vec![vec![], vec![]], inventory: None, station_icons: vec![], matches: vec![], query: String::new(), station: 0, craftable_only: false, selected: None, list: List::new(vec![]), pending_clipboard: None, pending_reload: false, notice: String::new() };
        s.query = "stick".into();
        s.rebuild();
        assert_eq!(s.matches.first(), Some(&0));
        s.query.clear();
        for c in "trch".chars() { s.ch(c); }
        assert_eq!(s.matches, vec![1]);
        assert_eq!(s.activate(2), ScreenAction::None);
        assert_eq!(s.selected, Some(1));
        assert_eq!(s.activate(0), ScreenAction::None);
        assert_eq!(s.pending_clipboard.as_deref(), Some("minecraft:torch"));
        s.clipboard_result(false);
        assert!(s.notice.contains("unavailable"));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None);
        assert_eq!(s.selected, None);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        s.activate(s.matches.len() + 2);
        assert!(s.pending_reload);
        s.activate(0);
        assert_eq!(s.station, 1);
        assert_eq!(s.matches, vec![1]);
        s.activate(0);
        assert!(s.matches.is_empty());
    }
}
