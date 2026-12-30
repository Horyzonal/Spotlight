//! Entity-selector editor — ui/SelectorScreen.kt + ui/SelectorModel.kt port.
//!
//! Catalogs and an authoritative semantic validator can be supplied by the coordinator.
//! Without a validator, only locally checkable semantics are checked; the server
//! remains authoritative. `@n` is accepted alongside Kotlin's `seapr` set.
//!
//! Apply exposes `pending_apply`: the coordinator drains it inside the input
//! hook (inserts the selector into the caller, e.g. the chat prefill) and then
//! unwinds with Back. No host calls here.

use crate::fuzzy;

use super::{button, button_row, draw_panel, error_line, fit, in_rect, panel_rect, screen_bg, title, ScreenAction, ACCENT, BTN, TEXT};

/// Vanilla flag names (EntitySelectorOptions.suggestNames subset; the server
/// accepts the full set — free text covers the rest).
const FLAGS: [&str; 23] = [
    "type", "name", "gamemode", "team", "tag", "tags", "sort", "limit", "distance", "x", "y", "z",
    "dx", "dy", "dz", "x_rotation", "y_rotation", "predicate", "nbt", "scores", "advancements",
    "level", "target",
];

/// Quote/bracket-aware span of the selector around `cursor` (byte/char index),
/// port of SelectorModel.kt `selectorSpan`. Returns (start, end-exclusive).
pub fn selector_span(text: &str, cursor: usize) -> Option<(usize, usize)> {
    let chars: Vec<char> = text.chars().collect();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    let mut start: i64 = -1;
    let mut depth = 0i32;
    for (i, &c) in chars.iter().enumerate() {
        if let Some(q) = quote {
            if escaped {
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else if c == q {
                quote = None;
            }
        } else if c == '"' || c == '\'' {
            quote = Some(c);
        } else if start < 0 && c == '@' && (i == 0 || chars[i - 1].is_whitespace()) && chars.get(i + 1).is_some_and(|n| "seaprn".contains(*n)) {
            start = i as i64;
        } else if start >= 0 {
            if c == '[' {
                depth += 1;
            } else if c == ']' {
                depth -= 1;
            } else if c.is_whitespace() && depth == 0 {
                if (start as usize..=i).contains(&cursor) {
                    return Some((start as usize, i));
                }
                start = -1;
            }
        }
    }
    if start >= 0 && (start as usize..=chars.len()).contains(&cursor) {
        Some((start as usize, chars.len()))
    } else {
        None
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelectorModel {
    pub base: String,
    /// (key, raw `flag=value` text) in source order.
    pub options: Vec<(String, String)>,
}

impl SelectorModel {
    pub fn text(&self) -> String {
        if self.options.is_empty() {
            self.base.clone()
        } else {
            format!("{}[{}]", self.base, self.options.iter().map(|(_, raw)| raw.as_str()).collect::<Vec<_>>().join(","))
        }
    }

    /// Replace/append one flag, preserving the other flags' order. Multi-value
    /// `tag=a,b` parses to a single merged option (Kotlin tag-list merge).
    pub fn set(&self, key: &str, value: &str) -> Result<SelectorModel, String> {
        if key.is_empty() || !key.chars().all(|c| c.is_ascii_lowercase() || c == '_') {
            return Err("Invalid selector flag".into());
        }
        if value.trim().is_empty() {
            return Err("Enter flag value".into());
        }
        // A non-tag flag holds one value; a top-level comma means several.
        if key != "tag" && key != "tags" && has_top_level_comma(value) {
            return Err("Enter one flag value".into());
        }
        let parsed = Self::parse(&format!("{}[{}={}]", self.base, key, value))?;
        if parsed.options.len() != 1 {
            return Err("Enter one flag value".into());
        }
        let opt = parsed.options.into_iter().next().unwrap();
        let mut options = self.options.clone();
        match options.iter().position(|(k, _)| k == key) {
            Some(pos) => options[pos] = opt,
            None => options.push(opt),
        }
        Ok(SelectorModel { base: self.base.clone(), options })
    }

    pub fn parse(text: &str) -> Result<SelectorModel, String> {
        if text.chars().any(|c| c.is_control()) {
            return Err("Control characters not allowed".into());
        }
        let chars: Vec<char> = text.chars().collect();
        if chars.len() < 2 || chars[0] != '@' || !"seaprn".contains(chars[1]) {
            return Err("Choose vanilla selector".into());
        }
        let base: String = chars[..2].iter().collect();
        if chars.len() == 2 {
            return Ok(SelectorModel { base, options: Vec::new() });
        }
        if chars[2] != '[' || *chars.last().unwrap() != ']' {
            return Err("Close selector brackets".into());
        }
        let mut raw_parts: Vec<String> = Vec::new();
        let mut stack: Vec<char> = Vec::new();
        let mut quote: Option<char> = None;
        let mut escaped = false;
        let mut start = 3usize;
        for i in 3..chars.len() - 1 {
            let c = chars[i];
            if let Some(q) = quote {
                if escaped {
                    escaped = false;
                } else if c == '\\' {
                    escaped = true;
                } else if c == q {
                    quote = None;
                }
            } else {
                match c {
                    '"' | '\'' => quote = Some(c),
                    '[' | '{' | '(' => stack.push(c),
                    ']' | '}' | ')' => {
                        let open = match c {
                            ']' => '[',
                            '}' => '{',
                            _ => '(',
                        };
                        if stack.pop() != Some(open) {
                            return Err("Unbalanced selector value".into());
                        }
                    }
                    ',' if stack.is_empty() => {
                        raw_parts.push(chars[start..i].iter().collect());
                        start = i + 1;
                    }
                    '\\' => return Err("Escape only inside quoted values".into()),
                    _ => {}
                }
            }
        }
        if quote.is_some() || escaped || !stack.is_empty() {
            return Err("Unbalanced selector value".into());
        }
        if start < chars.len() - 1 {
            raw_parts.push(chars[start..chars.len() - 1].iter().collect());
        } else if !raw_parts.is_empty() {
            return Err("Trailing comma".into());
        }
        // Merge tag/tags lists: bare continuations (tag=a,b) and repeated
        // tag= flags (tag=a,tag=b) collapse into a single option.
        let mut merged: Vec<String> = Vec::new();
        for raw in raw_parts {
            let raw_key = raw.split('=').next().unwrap_or("").trim();
            let mergeable = !raw.contains('=') || raw_key == "tag" || raw_key == "tags";
            if mergeable {
                if let Some(prev) = merged.last_mut() {
                    let prev_key = prev.split('=').next().unwrap_or("").trim();
                    if prev_key == "tag" || prev_key == "tags" {
                        prev.push(',');
                        prev.push_str(&raw);
                        continue;
                    }
                }
            }
            merged.push(raw);
        }
        let mut options = Vec::new();
        for raw in merged {
            options.push(option(&raw)?);
        }
        Ok(SelectorModel { base, options })
    }
}

fn validate_semantics(model: &SelectorModel) -> Result<(), String> {
    let mut seen = std::collections::HashSet::new();
    let mut positive = std::collections::HashSet::new();
    for (key, raw) in &model.options {
        let value = raw.split_once('=').unwrap().1.trim();
        let negated = value.starts_with('!');
        let repeatable = matches!(key.as_str(), "tag" | "nbt" | "predicate");
        let conditional = matches!(key.as_str(), "type" | "name" | "team" | "gamemode");
        if conditional {
            if positive.contains(key) || (!negated && seen.contains(key)) {
                return Err(format!("Duplicate {key} flag"));
            }
            if !negated { positive.insert(key); }
        } else if !repeatable && !seen.insert(key) {
            return Err(format!("Duplicate {key} flag"));
        }
        seen.insert(key);
        let bare = value.strip_prefix('!').unwrap_or(value);
        let valid = match key.as_str() {
            "sort" => ["nearest", "furthest", "random", "arbitrary"].contains(&value),
            "gamemode" => ["survival", "creative", "adventure", "spectator"].contains(&bare),
            "limit" => value.bytes().all(|b| b.is_ascii_digit()) && value.parse::<i32>().is_ok_and(|n| n > 0),
            "x" | "y" | "z" | "dx" | "dy" | "dz" => number(value).is_some(),
            "distance" => range(value, false, true),
            "level" => range(value, true, true),
            "x_rotation" | "y_rotation" => range(value, false, false),
            "name" | "team" | "tag" => !has_top_level_comma(value),
            "type" | "predicate" => !bare.is_empty() && bare.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'-' | b'.' | b'/' | b':' | b'#')),
            "nbt" => bare.starts_with('{') && bare.ends_with('}'),
            "scores" => nested_map(value, |v| range(v, true, false)),
            "advancements" => nested_map(value, |v| boolean(v) || nested_map(v, boolean)),
            _ => false,
        };
        if !valid { return Err(format!("Invalid {key} value")); }
    }
    Ok(())
}

// unambiguous map structure and values, not registries or key grammar.
fn nested_map(value: &str, valid_value: impl Fn(&str) -> bool) -> bool {
    let Some(inner) = value.strip_prefix('{').and_then(|v| v.strip_suffix('}')) else { return false };
    if inner.trim().is_empty() { return true; }
    let mut depth = 0usize;
    let mut quote = None;
    let mut escaped = false;
    let mut start = 0;
    for (i, c) in inner.char_indices().chain(std::iter::once((inner.len(), ','))) {
        if let Some(q) = quote {
            if escaped { escaped = false; }
            else if c == '\\' { escaped = true; }
            else if c == q { quote = None; }
        } else {
            match c {
                '"' | '\'' => quote = Some(c),
                '{' | '[' | '(' => depth += 1,
                '}' | ']' | ')' => { if depth == 0 { return false; } depth -= 1; }
                ',' if depth == 0 => {
                    let Some((key, value)) = inner[start..i].split_once('=') else { return false };
                    if key.trim().is_empty() || !valid_value(value.trim()) { return false; }
                    start = i + 1;
                }
                _ => {}
            }
        }
    }
    quote.is_none() && depth == 0 && start == inner.len() + 1
}

fn boolean(value: &str) -> bool {
    matches!(value, "true" | "false")
}

fn number(s: &str) -> Option<f64> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit() || b == b'-' || b == b'.') { return None; }
    s.parse::<f64>().ok().filter(|n| n.is_finite())
}

fn range(value: &str, integer: bool, nonnegative: bool) -> bool {
    let parse = |s: &str| -> Option<f64> {
        let n = if integer { s.parse::<i32>().ok().map(f64::from) } else { number(s) }?;
        if nonnegative && n < 0.0 { None } else { Some(n) }
    };
    if let Some((lo, hi)) = value.split_once("..") {
        let lo = if lo.is_empty() { None } else { match parse(lo) { Some(n) => Some(n), None => return false } };
        let hi = if hi.is_empty() { None } else { match parse(hi) { Some(n) => Some(n), None => return false } };
        (lo.is_some() || hi.is_some()) && !matches!((lo, hi), (Some(a), Some(b)) if a > b)
    } else {
        parse(value).is_some()
    }
}

fn has_top_level_comma(value: &str) -> bool {
    let mut quote: Option<char> = None;
    let mut escaped = false;
    let mut depth = 0i32;
    for c in value.chars() {
        if let Some(q) = quote {
            if escaped {
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else if c == q {
                quote = None;
            }
        } else {
            match c {
                '"' | '\'' => quote = Some(c),
                '[' | '{' | '(' => depth += 1,
                ']' | '}' | ')' => depth -= 1,
                ',' if depth == 0 => return true,
                _ => {}
            }
        }
    }
    false
}

fn option(raw: &str) -> Result<(String, String), String> {
    let Some((key, value)) = raw.split_once('=') else {
        return Err("Expected flag=value".into());
    };
    let key = key.trim();
    if key.is_empty() || !key.chars().all(|c| c.is_ascii_lowercase() || c == '_') || value.trim().is_empty() {
        return Err("Expected flag=value".into());
    }
    if (key == "tag" || key == "tags") && value.split(',').any(|t| t.trim().is_empty()) {
        return Err("Empty tag in list".into());
    }
    Ok((key.to_string(), raw.to_string()))
}

/// Trailing `[flag=` / `,flag=` slot repair (SelectorScreen init): drop the
/// unfinished flag and re-parse so the editor starts from a valid model.
fn repair(original: &str) -> Option<SelectorModel> {
    let t = original.strip_suffix('=')?;
    let key_start = t.rfind(|c: char| !(c.is_ascii_lowercase() || c == '_')).map(|i| i + 1).unwrap_or(0);
    let key = &t[key_start..];
    if key.is_empty() || key_start == 0 {
        return None;
    }
    let sep = t[..key_start].chars().last()?;
    if sep != '[' && sep != ',' {
        return None;
    }
    let prefix = &t[..key_start - 1];
    let repaired = if sep == '[' { prefix.to_string() } else { format!("{prefix}]") };
    SelectorModel::parse(&repaired).ok()
}

const PANEL_W: f32 = 520.0;
const PANEL_H: f32 = 264.0;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Focus {
    Selector,
    Flag,
    NextFlag,
    Value,
    Prev,
    Next,
    Cancel,
    Apply,
}

/// Catalog rows contain the inserted value and its display title.
#[derive(Clone, Debug, Default)]
pub struct SelectorCatalogs {
    pub entity_types: Vec<(String, String)>,
    pub gamemodes: Vec<(String, String)>,
    pub predicates: Vec<(String, String)>,
    pub players: Vec<(String, String)>,
}

/// Return an error unless the entire selector is valid in the current context.
pub type SelectorValidator = Box<dyn Fn(&str) -> Result<(), String>>;

pub struct SelectorScreen {
    catalogs: SelectorCatalogs,
    validator: Option<SelectorValidator>,
    model: SelectorModel,
    draft: String,
    flag: String,
    value: String,
    focus: Focus,
    choice_sel: usize,
    choice_focused: bool,
    error: Option<String>,
    /// Coordinator: drain inside the input hook (insert into the caller), then
    /// Back unwinds to the palette.
    pub pending_apply: Option<String>,
}

impl SelectorScreen {
    pub fn new(original: &str) -> Self {
        let (model, draft) = if let Some(m) = repair(original) {
            let text = m.text();
            (m, text)
        } else if original.chars().count() == 3 && original.ends_with('[')
            && SelectorModel::parse(original.strip_suffix('[').unwrap()).is_ok() {
            let base: String = original.chars().take(2).collect();
            (SelectorModel { base: base.clone(), options: Vec::new() }, base)
        } else {
            match SelectorModel::parse(original) {
                Ok(m) => {
                    let text = m.text();
                    (m, text)
                }
                Err(_) => {
                    let base: String = original.chars().take(2).collect();
                    (SelectorModel { base, options: Vec::new() }, original.to_string())
                }
            }
        };
        let flag = if repair(original).is_some() {
            original.trim_end_matches('=').rsplit(['[', ',']).next().unwrap_or(FLAGS[0])
        } else {
            FLAGS[0]
        };
        SelectorScreen {
            catalogs: SelectorCatalogs::default(),
            validator: None,
            model,
            draft,
            flag: flag.into(),
            value: String::new(),
            focus: Focus::Selector,
            choice_sel: 0,
            choice_focused: false,
            error: None,
            pending_apply: None,
        }
    }

    /// Replace the catalog snapshot after a world, registry, or player-list change.
    pub fn update_catalogs(&mut self, catalogs: SelectorCatalogs) {
        self.catalogs = catalogs;
        self.choice_sel = self.choice_sel.min(self.choices().len().saturating_sub(1));
        self.choice_focused = false;
    }

    /// Install or clear the host's full semantic parser. Refresh when context changes.
    pub fn set_validator(&mut self, validator: Option<SelectorValidator>) {
        self.validator = validator;
    }

    fn flag(&self) -> &str {
        &self.flag
    }

    fn refresh_flag(&mut self) {
        self.value = SelectorModel::parse(&self.draft).ok()
            .and_then(|m| m.options.into_iter().find(|(key, _)| key == &self.flag))
            .and_then(|(_, raw)| raw.split_once('=').map(|(_, value)| value.to_string()))
            .unwrap_or_default();
        self.choice_sel = 0;
        self.choice_focused = false;
    }

    fn choices(&self) -> Vec<(String, String)> {
        let all = match self.flag() {
            "type" => self.catalogs.entity_types.clone(),
            "gamemode" if !self.catalogs.gamemodes.is_empty() => self.catalogs.gamemodes.clone(),
            "gamemode" => ["survival", "creative", "adventure", "spectator"].iter().map(|s| (s.to_string(), s.to_string())).collect(),
            "predicate" => self.catalogs.predicates.clone(),
            "name" => self.catalogs.players.clone(),
            "sort" => ["nearest", "furthest", "random", "arbitrary"].iter().map(|s| (s.to_string(), s.to_string())).collect(),
            _ => Vec::new(),
        };
        let query = self.value.strip_prefix('!').unwrap_or(&self.value).to_lowercase();
        all.into_iter().filter(|(id, title)| fuzzy::score(&query, id).is_some() || fuzzy::score(&query, title).is_some()).collect()
    }

    fn set_flag(&mut self) -> ScreenAction {
        match SelectorModel::parse(&self.draft).and_then(|m| m.set(self.flag(), &self.value)) {
            Ok(m) => {
                self.draft = m.text();
                self.model = m;
                self.error = None;
                ScreenAction::None
            }
            Err(e) => self.fail(&e),
        }
    }

    fn apply(&mut self) -> ScreenAction {
        let result = SelectorModel::parse(&self.draft)
            .and_then(|model| validate_semantics(&model))
            .and_then(|()| self.validator.as_ref().map_or(Ok(()), |validate| validate(&self.draft)));
        match result {
            Ok(()) => {
                self.pending_apply = Some(self.draft.clone());
                self.error = None;
                ScreenAction::Back
            }
            Err(e) => self.fail(&e),
        }
    }

    fn fail(&mut self, msg: &str) -> ScreenAction {
        self.error = Some(msg.to_string());
        self.focus = Focus::Selector;
        ScreenAction::None
    }

    fn choose(&mut self, id: &str) -> ScreenAction {
        let negate = self.value.starts_with('!');
        self.value = format!("{}{id}", if negate { "!" } else { "" });
        let action = self.set_flag();
        if self.error.is_none() {
            self.focus = Focus::NextFlag;
            self.choice_focused = false;
        }
        action
    }

    fn activate(&mut self) -> ScreenAction {
        match self.focus {
            Focus::Selector => {
                self.focus = Focus::Flag;
                ScreenAction::None
            }
            Focus::Value => {
                let action = self.set_flag();
                if self.error.is_none() { self.focus = Focus::NextFlag; }
                action
            },
            Focus::Flag => {
                self.focus = Focus::Value;
                ScreenAction::None
            }
            Focus::NextFlag => {
                let next = FLAGS.iter().position(|flag| *flag == self.flag).map_or(0, |i| (i + 1) % FLAGS.len());
                self.flag = FLAGS[next].into();
                self.refresh_flag();
                self.focus = Focus::Value;
                ScreenAction::None
            }
            Focus::Prev => {
                self.choice_sel = self.choice_sel.saturating_sub(4);
                ScreenAction::None
            }
            Focus::Next => {
                self.choice_sel = (self.choice_sel + 4).min(self.choices().len().saturating_sub(1));
                ScreenAction::None
            }
            Focus::Cancel => ScreenAction::Back,
            Focus::Apply => self.apply(),
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let ctrl = modifiers & 2 != 0;
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl => self.apply(),
            "key.keyboard.tab" => {
                if modifiers & 1 != 0 {
                    self.focus = match self.focus {
                        Focus::Selector => Focus::Apply,
                        Focus::Flag => Focus::Selector,
                        Focus::NextFlag => Focus::Flag,
                        Focus::Value => Focus::NextFlag,
                        Focus::Prev => Focus::Value,
                        Focus::Next => Focus::Prev,
                        Focus::Cancel => Focus::Next,
                        Focus::Apply => Focus::Cancel,
                    };
                    self.choice_focused = false;
                    return ScreenAction::None;
                }
                self.choice_focused = false;
                self.focus = match self.focus {
                    Focus::Selector => Focus::Flag,
                    Focus::Flag => Focus::NextFlag,
                    Focus::NextFlag => Focus::Value,
                    Focus::Value => Focus::Prev,
                    Focus::Prev => Focus::Next,
                    Focus::Next => Focus::Cancel,
                    Focus::Cancel => Focus::Apply,
                    Focus::Apply => Focus::Selector,
                };
                ScreenAction::None
            }
            "key.keyboard.up" | "key.keyboard.down" if modifiers & 6 == 0 => {
                let down = key == "key.keyboard.down";
                let choices = self.choices();
                if !choices.is_empty() && matches!(self.focus, Focus::Value) {
                    self.choice_sel = if !self.choice_focused {
                        let page = self.choice_sel / 4 * 4;
                        if down { page } else { (page + 3).min(choices.len() - 1) }
                    } else if down {
                        (self.choice_sel + 1).min(choices.len() - 1)
                    } else {
                        self.choice_sel.saturating_sub(1)
                    };
                    self.choice_focused = true;
                } else {
                    self.focus = match (self.focus, down) {
                        (Focus::Selector, true) => Focus::Flag,
                        (Focus::Flag, true) => Focus::NextFlag,
                        (Focus::NextFlag, true) => Focus::Value,
                        (Focus::Value, true) => Focus::Prev,
                        (Focus::Prev, true) => Focus::Next,
                        (Focus::Next, true) => Focus::Cancel,
                        (Focus::Cancel, true) => Focus::Apply,
                        (Focus::Apply, true) => Focus::Selector,
                        (f, false) => match f {
                            Focus::Selector => Focus::Apply,
                            Focus::Flag => Focus::Selector,
                            Focus::NextFlag => Focus::Flag,
                            Focus::Value => Focus::NextFlag,
                            Focus::Prev => Focus::Value,
                            Focus::Next => Focus::Prev,
                            Focus::Cancel => Focus::Next,
                            Focus::Apply => Focus::Cancel,
                        },
                    };
                }
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space"
                if key != "key.keyboard.space" || !matches!(self.focus, Focus::Selector | Focus::Flag | Focus::Value) || self.choice_focused => {
                if self.focus == Focus::Value && self.choice_focused {
                    let choices = self.choices();
                    if let Some((id, _)) = choices.get(self.choice_sel) {
                        return self.choose(id);
                    }
                }
                self.activate()
            }
            "key.keyboard.backspace" => {
                match self.focus {
                    Focus::Selector => {
                        self.draft.pop();
                    }
                    Focus::Flag => {
                        self.flag.pop();
                        self.refresh_flag();
                    }
                    Focus::Value => {
                        self.value.pop();
                        self.choice_sel = 0;
                        self.choice_focused = false;
                    }
                    _ => {}
                }
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        if c.is_control() {
            return;
        }
        match self.focus {
            Focus::Selector if self.draft.encode_utf16().count() + c.len_utf16() <= 32768 => self.draft.push(c),
            Focus::Flag if self.flag.encode_utf16().count() + c.len_utf16() <= 256 => {
                self.flag.push(c);
                self.refresh_flag();
            }
            Focus::Value if self.value.encode_utf16().count() + c.len_utf16() <= 32768 => {
                self.value.push(c);
                self.choice_sel = 0;
                self.choice_focused = false;
            }
            _ => {}
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        if in_rect(mouse, selector_field(panel)) {
            self.focus = Focus::Selector;
            return ScreenAction::None;
        }
        let (flag_r, next_flag_r, add_r) = flag_row(panel);
        if in_rect(mouse, flag_r) {
            self.focus = Focus::Flag;
            return ScreenAction::None;
        }
        if in_rect(mouse, next_flag_r) {
            self.focus = Focus::NextFlag;
            return self.activate();
        }
        if in_rect(mouse, add_r) {
            self.focus = Focus::Value;
            return self.set_flag();
        }
        if in_rect(mouse, value_field(panel)) {
            self.focus = Focus::Value;
            self.choice_focused = false;
            return ScreenAction::None;
        }
        let page = self.choice_sel / 4 * 4;
        for (i, (id, _)) in self.choices().iter().skip(page).take(4).enumerate() {
            if in_rect(mouse, choice_rect(panel, i)) {
                self.choice_sel = page + i;
                return self.choose(id);
            }
        }
        let (prev, next) = page_row(panel);
        if in_rect(mouse, prev) {
            self.focus = Focus::Prev;
            return self.activate();
        }
        if in_rect(mouse, next) {
            self.focus = Focus::Next;
            return self.activate();
        }
        let (cancel, apply) = bottom_row(panel);
        if in_rect(mouse, cancel) {
            return ScreenAction::Back;
        }
        if in_rect(mouse, apply) {
            return self.apply();
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        let n = self.choices().len();
        if n == 0 {
            return;
        }
        self.choice_sel = if delta > 0.0 {
            self.choice_sel.saturating_sub(1)
        } else {
            (self.choice_sel + 1).min(n - 1)
        };
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        draw_panel(d, panel);
        title(d, panel, "Entity selector · edit flags, then apply");
        self.draw_field(d, selector_field(panel), &self.draft, self.focus == Focus::Selector, now_ms);
        let (flag_r, next_flag_r, add_r) = flag_row(panel);
        self.draw_field(d, flag_r, &self.flag, self.focus == Focus::Flag, now_ms);
        if self.flag.is_empty() && self.focus != Focus::Flag {
            d.text("Flag name", [flag_r[0] + 5.0, flag_r[1] + 6.0], crate::themes::ThemeColor::SelectorHint.default_argb(), false);
        }
        button(d, next_flag_r, &format!("Next flag: {}", self.flag), mouse, self.focus == Focus::NextFlag, true);
        button(d, add_r, "Add / replace flag", mouse, false, true);
        let value_r = value_field(panel);
        self.draw_field(d, value_r, &self.value, self.focus == Focus::Value, now_ms);
        if self.value.is_empty() && self.focus != Focus::Value {
            let hint = fit(d, "Flag value / fuzzy search · ! negates", value_r[2] - 10.0);
            d.text(&hint, [value_r[0] + 5.0, value_r[1] + 6.0], crate::themes::ThemeColor::SelectorHint.default_argb(), false);
        }
        let page = self.choice_sel / 4 * 4;
        for (i, (id, label)) in self.choices().iter().skip(page).take(4).enumerate() {
            button(d, choice_rect(panel, i), &format!("{label} · {id}"), mouse, self.focus == Focus::Value && self.choice_focused && page + i == self.choice_sel, true);
        }
        let (prev, next) = page_row(panel);
        button(d, prev, "Previous", mouse, self.focus == Focus::Prev, true);
        button(d, next, "Next", mouse, self.focus == Focus::Next, true);
        let hint = fit(d, "Preserves other flags · type, distance, limit, sort, name, team, tag…", panel[2] - 16.0);
        d.text(&hint, [panel[0] + 8.0, panel[1] + 214.0], crate::themes::ThemeColor::SelectorHint.default_argb(), false);
        let (cancel, apply) = bottom_row(panel);
        button(d, cancel, "Cancel", mouse, self.focus == Focus::Cancel, true);
        button(d, apply, "Apply selector", mouse, self.focus == Focus::Apply, true);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }

    fn draw_field(&self, d: &mut dyn mod_api::DrawContext, r: [f32; 4], text: &str, focused: bool, now_ms: u64) {
        d.fill(r, BTN);
        if focused {
            d.fill([r[0], r[1], r[2], 1.0], ACCENT);
            d.fill([r[0], r[1] + r[3] - 1.0, r[2], 1.0], ACCENT);
        }
        let shown = fit(d, text, r[2] - 10.0);
        d.text(&shown, [r[0] + 5.0, r[1] + 6.0], TEXT, false);
        if focused && now_ms / 500 % 2 == 0 {
            let cx = r[0] + 5.0 + d.text_width(&shown);
            d.fill([cx, r[1] + 4.0, 1.0, 12.0], TEXT);
        }
    }
}

// --- layout -------------------------------------------------------------------

fn selector_field(panel: [f32; 4]) -> [f32; 4] {
    [panel[0] + 8.0, panel[1] + 26.0, panel[2] - 16.0, 20.0]
}
fn flag_row(panel: [f32; 4]) -> ([f32; 4], [f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 52.0, panel[2] - 16.0, 20.0];
    let left = button_row(r, 2, 0);
    (button_row(left, 2, 0), button_row(left, 2, 1), button_row(r, 2, 1))
}
fn value_field(panel: [f32; 4]) -> [f32; 4] {
    [panel[0] + 8.0, panel[1] + 78.0, panel[2] - 16.0, 20.0]
}
fn choice_rect(panel: [f32; 4], i: usize) -> [f32; 4] {
    [panel[0] + 8.0, panel[1] + 104.0 + i as f32 * 22.0, panel[2] - 16.0, 20.0]
}
fn page_row(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 192.0, panel[2] - 16.0, 20.0];
    (button_row(r, 2, 0), button_row(r, 2, 1))
}
fn bottom_row(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 234.0, panel[2] - 16.0, 20.0];
    (button_row(r, 2, 0), button_row(r, 2, 1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    #[test]
    fn invalid_base_is_not_repaired_into_apply() {
        for original in ["xx[", "@x[", "@e[limit=0]", "@e[unknown=1]"] {
            let mut s = SelectorScreen::new(original);
            assert!(matches!(s.apply(), ScreenAction::None), "{original}");
            assert!(s.pending_apply.is_none());
            assert!(s.error.is_some());
        }
    }

    #[test]
    fn local_semantics_ranges_and_duplicates() {
        for text in ["@e[distance=1..3,level=0..,x_rotation=-90..90]", "@e[type=!zombie,type=!skeleton]", "@e[nbt={a:1},nbt=!{b:2}]"] {
            assert!(validate_semantics(&SelectorModel::parse(text).unwrap()).is_ok(), "{text}");
        }
        for text in ["@e[distance=-1]", "@e[level=3..1]", "@e[distance=..]", "@e[x=NaN]", "@e[limit=0]", "@e[sort=random,sort=nearest]", "@e[type=zombie,type=!skeleton]", "@e[unknown=1]", "@e[scores=oops]"] {
            assert!(validate_semantics(&SelectorModel::parse(text).unwrap()).is_err(), "{text}");
        }
    }

    #[test]
    fn nested_semantics() {
        for text in ["@e[scores={}]", "@e[scores={kills=-2..3,deaths=..0}]", "@e[advancements={minecraft:story/root=true,foo:bar={first=true,second=false}}]"] {
            assert!(validate_semantics(&SelectorModel::parse(text).unwrap()).is_ok(), "{text}");
        }
        for text in ["@e[scores={kills=1..0}]", "@e[scores={kills=oops}]", "@e[scores={=1}]", "@e[scores={kills=1,}]", "@e[advancements={foo=maybe}]", "@e[advancements={foo={criterion=1}}]", "@e[advancements={foo={criterion=true,}}]"] {
            assert!(validate_semantics(&SelectorModel::parse(text).unwrap()).is_err(), "{text}");
        }
    }

    #[test]
    fn parse_bases_and_flags() {
        for base in ["@a", "@e", "@p", "@n", "@s", "@r"] {
            assert_eq!(SelectorModel::parse(base).unwrap().text(), base);
        }
        assert!(SelectorModel::parse("@x").is_err());
        assert!(SelectorModel::parse("a").is_err());
        assert!(SelectorModel::parse("@e[type=cow").is_err()); // unclosed
        assert!(SelectorModel::parse("@e[").is_err());
        let m = SelectorModel::parse("@e[type=cow,limit=1,sort=nearest]").unwrap();
        assert_eq!(m.base, "@e");
        assert_eq!(m.options.len(), 3);
        assert_eq!(m.text(), "@e[type=cow,limit=1,sort=nearest]");
    }

    #[test]
    fn parse_rejects_malformed() {
        assert_eq!(SelectorModel::parse("@e[type=cow\u{0}]").unwrap_err(), "Control characters not allowed");
        assert_eq!(SelectorModel::parse("@e[type=cow,]").unwrap_err(), "Trailing comma");
        assert_eq!(SelectorModel::parse("@e[,]").unwrap_err(), "Trailing comma");
        assert_eq!(SelectorModel::parse("@e[limit]").unwrap_err(), "Expected flag=value");
        assert_eq!(SelectorModel::parse("@e[Type=cow]").unwrap_err(), "Expected flag=value");
        assert_eq!(SelectorModel::parse("@e[type=]").unwrap_err(), "Expected flag=value");
        assert_eq!(SelectorModel::parse("@e[nbt={a:]}]").unwrap_err(), "Unbalanced selector value");
        assert_eq!(SelectorModel::parse("@e[tag=a\\b]").unwrap_err(), "Escape only inside quoted values");
        assert_eq!(SelectorModel::parse("@e[name=\"unterminated]").unwrap_err(), "Unbalanced selector value");
        assert_eq!(SelectorModel::parse("@e[tag=a,,b]").unwrap_err(), "Empty tag in list");
    }

    #[test]
    fn quotes_brackets_and_tag_merge() {
        // Commas inside quotes / nested brackets do not split flags.
        let m = SelectorModel::parse("@e[name=\"a,b\",nbt={Tags:[\"x\",\"y\"]}]").unwrap();
        assert_eq!(m.options.len(), 2);
        // tag=a,b merges into one option; a,b on other flags is rejected by set.
        let m = SelectorModel::parse("@s[tag=a,b]").unwrap();
        assert_eq!(m.options.len(), 1);
        assert_eq!(m.options[0].1, "tag=a,b");
        let m = SelectorModel::parse("@s[tag=a,tag=b]").unwrap();
        assert_eq!(m.options[0].1, "tag=a,tag=b");
        // Escaped quote inside a quoted value.
        let m = SelectorModel::parse("@e[name=\"a\\\"b\"]").unwrap();
        assert_eq!(m.options[0].1, "name=\"a\\\"b\"");
    }

    #[test]
    fn set_preserves_and_replaces() {
        let m = SelectorModel::parse("@e[type=cow,limit=1]").unwrap();
        let m2 = m.set("sort", "nearest").unwrap();
        assert_eq!(m2.text(), "@e[type=cow,limit=1,sort=nearest]");
        let m3 = m2.set("limit", "5").unwrap();
        assert_eq!(m3.text(), "@e[type=cow,limit=5,sort=nearest]");
        assert_eq!(m3.set("tag", "a,b").unwrap().text(), "@e[type=cow,limit=5,sort=nearest,tag=a,b]");
        assert_eq!(m.set("limit", "1,2").unwrap_err(), "Enter one flag value");
        assert_eq!(m.set("Bad", "x").unwrap_err(), "Invalid selector flag");
        assert_eq!(m.set("limit", " ").unwrap_err(), "Enter flag value");
        assert_eq!(m.set("tag", "a,,b").unwrap_err(), "Empty tag in list");
    }

    #[test]
    fn span_finds_selector() {
        assert_eq!(selector_span("@e[type=cow]", 3), Some((0, 12)));
        assert_eq!(selector_span("kill @e[limit=1] now", 7), Some((5, 16)));
        assert_eq!(selector_span("say @s hi", 5), Some((4, 6)));
        assert_eq!(selector_span("no selector", 3), None);
        // '@' inside a word is not a selector start.
        assert_eq!(selector_span("mail@e", 5), None);
    }

    #[test]
    fn repair_trailing_flag_slot() {
        let m = repair("@e[type=cow,limit=").unwrap();
        assert_eq!(m.text(), "@e[type=cow]");
        let m = repair("@e[limit=").unwrap();
        assert_eq!(m.text(), "@e");
        assert!(repair("@e[type=cow]").is_none());
        let s = SelectorScreen::new("@e[type=cow,limit=");
        assert_eq!(s.draft, "@e[type=cow]");
        assert_eq!(s.flag, "limit");
        let s = SelectorScreen::new("@e[");
        assert_eq!(s.draft, "@e");
        let s = SelectorScreen::new("garbage");
        assert_eq!(s.model.base, "ga");
    }

    #[test]
    fn dynamic_catalogs_and_semantic_validation() {
        let mut s = SelectorScreen::new("@e");
        s.update_catalogs(SelectorCatalogs {
            entity_types: vec![("mod:lynx".into(), "Wild Cat".into())],
            ..Default::default()
        });
        s.value = "!cat".into();
        assert_eq!(s.choices().len(), 1);
        s.key("key.keyboard.down", 0); // focus starts on the selector
        s.focus = Focus::Value;
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.draft, "@e[type=!mod:lynx]");
        s.draft = "@e[limit=0]".into();
        assert_eq!(s.apply(), ScreenAction::None);
        assert!(s.pending_apply.is_none());
        s.draft = "@e[type=mod:lynx]".into();
        s.set_validator(Some(Box::new(|_| Err("host rejected selector".into()))));
        assert_eq!(s.apply(), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("host rejected selector"));
        s.set_validator(Some(Box::new(|_| Ok(()))));
        assert_eq!(s.apply(), ScreenAction::Back);
        s.update_catalogs(SelectorCatalogs::default());
        assert!(s.choices().is_empty());
    }

    #[test]
    fn screen_set_apply_and_choices() {
        let mut s = SelectorScreen::new("@e");
        s.focus = Focus::Value;
        for c in "cow".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.draft, "@e[type=cow]");
        // Ctrl+Enter applies, exposing pending_apply.
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Back);
        assert_eq!(s.pending_apply.as_deref(), Some("@e[type=cow]"));
        // Invalid draft refuses apply.
        let mut s = SelectorScreen::new("@e");
        s.draft = "@e[type=cow".into();
        assert!(matches!(s.apply(), ScreenAction::None));
        assert!(s.pending_apply.is_none());
        assert_eq!(s.error.as_deref(), Some("Close selector brackets"));
        // Gamemode choices filter + negation.
        let mut s = SelectorScreen::new("@a");
        s.flag = "gamemode".into();
        s.focus = Focus::Value;
        s.value = "!cre".into();
        assert_eq!(s.choices(), vec![("creative".into(), "creative".into())]);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.draft, "@a[gamemode=!creative]");
        let mut s = SelectorScreen::new("@a");
        s.flag = "gamemode".into();
        s.focus = Focus::Value;
        s.value = "cre".into();
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.draft, "@a[gamemode=cre]");
        assert!(s.focus == Focus::NextFlag);
    }

    #[test]
    fn editable_flag_restores_existing_value_and_cycles() {
        let mut s = SelectorScreen::new("@e[custom_flag=hello,type=cow]");
        s.focus = Focus::Flag;
        for _ in 0..s.flag.len() { s.key("key.keyboard.backspace", 0); }
        for c in "custom_flag".chars() { s.ch(c); }
        assert_eq!(s.value, "hello");
        s.value = "world".into();
        s.set_flag();
        assert_eq!(s.draft, "@e[custom_flag=world,type=cow]");
        s.focus = Focus::NextFlag;
        s.activate();
        assert_eq!(s.flag, "type");
        assert_eq!(s.value, "cow");
    }

    #[test]
    fn spaces_in_fields_and_modified_arrows_do_not_activate() {
        let mut s = SelectorScreen::new("@e");
        for focus in [Focus::Selector, Focus::Flag, Focus::Value] {
            s.focus = focus;
            s.key("key.keyboard.space", 0);
            assert!(s.focus == focus);
            s.ch(' ');
        }
        assert_eq!(s.draft, "@e ");
        assert_eq!(s.flag, "type ");
        assert_eq!(s.value, " ");
        s.key("key.keyboard.down", 2);
        assert!(s.focus == Focus::Value);
    }

    #[test]
    fn click_and_draw_smoke() {
        let mut s = SelectorScreen::new("@e");
        let panel = panel_rect(SIZE, PANEL_W, PANEL_H);
        let (cancel, apply) = bottom_row(panel);
        assert_eq!(s.click([cancel[0] + 2.0, cancel[1] + 2.0], SIZE), ScreenAction::Back);
        assert_eq!(s.click([apply[0] + 2.0, apply[1] + 2.0], SIZE), ScreenAction::Back);
        assert_eq!(s.pending_apply.as_deref(), Some("@e"));
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Entity selector · edit flags, then apply"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Apply selector"));
        assert_eq!(d.clip_depth, 0);
    }
}
