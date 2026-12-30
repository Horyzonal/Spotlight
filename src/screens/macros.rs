//! Macros screen — ports ui/MacroListScreen.kt + MacroEditorScreen.kt +
//! MacroRunScreen.kt as one screen with four modes (list → edit / run / delete
//! confirm), plus the pure MacroTemplates engine (core/Macros.kt) and
//! MacroRuntime.variables over the coordinator's world snapshot.
//!
//! Run dispatch: everything routes through ScreenAction::Send (send_chat).
//! collapseCommandSpaces + sendCommand) and local Spotlight.executeSlash is not
//! routed — the server sees the command. Upgrade if a local-exec action lands.
//!
//! Block and entity suggestions use the SDK registries; players use the tab list.
//! - Clipboard variable: coordinator reads clipboard_text() in an input hook and
//!   calls set_clipboard (input-event-only API, same pattern as locations paste).

use mod_api::ConfigFiles;

use crate::fuzzy;
use crate::storage::{self, Locations, Macro, Macros};
use crate::world;

use super::{button, draw_panel, error_color, fit, in_rect, panel_rect, screen_bg, ScreenAction, ACCENT, BTN, MUTED, TEXT};
use super::locations::{cell, confirm, confirm_row, details, input, moved, tabs};

// ---------------------------------------------------------------------------
// MacroTemplates — core/Macros.kt (pure). Char indices instead of Kotlin's
// UTF-16 indices; length caps still count UTF-16 units like CoreStorage.
// ---------------------------------------------------------------------------

const MAX_LEN: usize = 32768;
const BUILTINS: [&str; 6] = ["Clipboard", "Look", "LookEntity", "Position", "Player", "Dimension"];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ArgType {
    Text,
    Number,
    Player,
    Location,
    Item,
    Block,
    Entity,
}

impl ArgType {
    fn from_name(s: &str) -> Option<Self> {
        Some(match s.to_ascii_lowercase().as_str() {
            "text" => ArgType::Text,
            "number" => ArgType::Number,
            "player" => ArgType::Player,
            "location" => ArgType::Location,
            "item" => ArgType::Item,
            "block" => ArgType::Block,
            "entity" => ArgType::Entity,
            _ => return None,
        })
    }
    fn name(self) -> &'static str {
        match self {
            ArgType::Text => "text",
            ArgType::Number => "number",
            ArgType::Player => "player",
            ArgType::Location => "location",
            ArgType::Item => "item",
            ArgType::Block => "block",
            ArgType::Entity => "entity",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct MacroArgument {
    name: String,
    ty: ArgType,
}

/// \p{L}/\p{N} (is_alphabetic / is_alphanumeric); upgrade to a regex dep if
/// exact Unicode categories ever matter.
fn identifier(s: &str) -> bool {
    let mut c = s.chars();
    match c.next() {
        Some(f) if f.is_alphabetic() || f == '_' => {}
        _ => return false,
    }
    s.chars().count() <= 64 && c.all(|ch| ch.is_alphanumeric() || ch == '_' || ch == '-')
}

/// `[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?` (hand-rolled;
/// no regex dep in the lock).
fn number_grammar(s: &str) -> bool {
    let b = s.as_bytes();
    let mut i = 0;
    if i < b.len() && (b[i] == b'+' || b[i] == b'-') {
        i += 1;
    }
    let mut int_digits = 0;
    while i < b.len() && b[i].is_ascii_digit() {
        i += 1;
        int_digits += 1;
    }
    if i < b.len() && b[i] == b'.' {
        i += 1;
        let mut frac = 0;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
            frac += 1;
        }
        if int_digits == 0 && frac == 0 {
            return false;
        }
    } else if int_digits == 0 {
        return false;
    }
    if i < b.len() && (b[i] == b'e' || b[i] == b'E') {
        i += 1;
        if i < b.len() && (b[i] == b'+' || b[i] == b'-') {
            i += 1;
        }
        let mut exp = 0;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
            exp += 1;
        }
        if exp == 0 {
            return false;
        }
    }
    i == b.len()
}

fn finite_number(s: &str) -> bool {
    number_grammar(s) && s.parse::<f64>().map(|v| v.is_finite()).unwrap_or(false)
}

/// CoreStorage.text + "chat message or slash command" rule.
fn validate_command(t: &str) -> Result<(), String> {
    storage::text(t, "Macro command", MAX_LEN).map_err(|e| e.to_string())?;
    let mut c = t.chars();
    if t == "/" || (c.next() == Some('/') && c.next().map(|ch| ch.is_whitespace()).unwrap_or(true)) {
        return Err("Macro must be a chat message or slash command".into());
    }
    Ok(())
}

#[derive(Debug, Clone)]
struct Placeholder {
    start: usize,
    end: usize,
    argument: Option<MacroArgument>,
    variable: Option<String>,
    raw: bool,
    quote: Option<char>,
    quote_start: usize,
}

/// MacroTemplates.parse: quote/escape-aware scan, argument type conflict check,
/// builtin variables, unknown-placeholder rejection outside quotes.
fn parse(template: &str) -> Result<Vec<Placeholder>, String> {
    validate_command(template)?;
    let chars: Vec<char> = template.chars().collect();
    let mut types: Vec<(String, ArgType)> = Vec::new();
    let mut out = Vec::new();
    let mut i = 0;
    let mut quote: Option<char> = None;
    let mut quote_start = 0;
    let mut escaped = false;
    while i < chars.len() {
        let c = chars[i];
        if escaped {
            escaped = false;
            i += 1;
            continue;
        }
        if quote.is_some() && c == '\\' {
            escaped = true;
            i += 1;
            continue;
        }
        if Some(c) == quote {
            quote = None;
            i += 1;
            continue;
        }
        if quote.is_none() && (c == '"' || c == '\'') && (i == 0 || chars[i - 1].is_whitespace() || "[{:,=".contains(chars[i - 1])) {
            quote = Some(c);
            quote_start = i;
            i += 1;
            continue;
        }
        if c != '{' {
            i += 1;
            continue;
        }
        let mut end = i + 1;
        while end < chars.len() && chars[end] != '{' && chars[end] != '}' {
            end += 1;
        }
        let token: String = chars[i + 1..end].iter().collect();
        if end == chars.len() || chars[end] != '}' {
            if token.starts_with("Argument=") {
                return Err("Unclosed argument placeholder".into());
            }
            i += 1;
            continue;
        }
        let raw = token.ends_with(":raw");
        let body = token.strip_suffix(":raw").unwrap_or(&token);
        let argument = if let Some(rest) = body.strip_prefix("Argument=") {
            let parts: Vec<&str> = rest.split(':').collect();
            if !(1..=2).contains(&parts.len()) || !identifier(parts[0]) {
                return Err(format!("Invalid argument placeholder: {{{token}}}"));
            }
            let ty = if parts.len() == 2 {
                ArgType::from_name(parts[1]).ok_or_else(|| format!("Unknown macro argument type: {}", parts[1]))?
            } else {
                ArgType::from_name(parts[0]).unwrap_or(ArgType::Text)
            };
            match types.iter().find(|(n, _)| n.as_str() == parts[0]) {
                Some((_, prev)) if *prev != ty => {
                    return Err(format!("Conflicting types for argument: {}", parts[0]));
                }
                None => types.push((parts[0].to_string(), ty)),
                _ => {}
            }
            Some(MacroArgument { name: parts[0].to_string(), ty })
        } else {
            None
        };
        let variable = if argument.is_none() && BUILTINS.contains(&body) { Some(body.to_string()) } else { None };
        if argument.is_some() || variable.is_some() {
            out.push(Placeholder { start: i, end: end + 1, argument, variable, raw, quote, quote_start });
            i = end + 1;
        } else {
            let before_eq = token.split('=').next().unwrap_or("");
            if quote.is_none() && (identifier(&token) || identifier(before_eq)) {
                return Err(format!("Unknown macro placeholder: {{{token}}}"));
            }
            i += 1;
        }
    }
    if !greedy(template) {
        for p in &out {
            if is_literal(p) {
                if let Some(q) = p.quote {
                    let start = p.quote_start;
                    let end = (start + 1..chars.len()).find(|&i| chars[i] == q);
                    let Some(end) = end else { return Err("Unsupported nested or ambiguous macro quoting".into()); };
                    if end < p.end || (start + 1..end).any(|i| !out.iter().any(|part| i >= part.start && i < part.end) && "\\{}[]".contains(chars[i]))
                        || (end + 1 < chars.len() && !chars[end + 1].is_whitespace() && !",:}]=\"".contains(chars[end + 1])) {
                        return Err("Unsupported nested or ambiguous macro quoting".into());
                    }
                }
            }
        }
    }
    Ok(out)
}

fn greedy(t: &str) -> bool { !t.starts_with('/') || t.starts_with("/say ") || t.starts_with("/me ") }
fn is_literal(p: &Placeholder) -> bool {
    !p.raw && (p.variable.as_deref() == Some("Clipboard") || p.argument.as_ref().map(|a| a.ty == ArgType::Text).unwrap_or(false))
}
fn literal_value(t: &str, p: &Placeholder, value: &str) -> Result<String, String> {
    if !is_literal(p) || greedy(t) { return Ok(value.into()); }
    let quote = p.quote.ok_or("Literal macro value requires an unambiguous quoted string; use :raw only for trusted fragments")?;
    let mut out = String::new();
    for c in value.chars() {
        if c == quote || c == '\\' { out.push('\\'); }
        out.push(c);
    }
    Ok(out)
}

/// Distinct arguments in first-occurrence order (conflicts already rejected).
fn arguments(template: &str) -> Result<Vec<MacroArgument>, String> {
    let mut out: Vec<MacroArgument> = Vec::new();
    for p in parse(template)? {
        if let Some(a) = p.argument {
            if !out.contains(&a) {
                out.push(a);
            }
        }
    }
    Ok(out)
}

fn referenced_variables(template: &str) -> Result<Vec<String>, String> {
    let mut out: Vec<String> = Vec::new();
    for p in parse(template)? {
        if let Some(v) = p.variable {
            if !out.contains(&v) {
                out.push(v);
            }
        }
    }
    Ok(out)
}

fn lookup<'a>(pairs: &'a [(String, String)], key: &str) -> Option<&'a str> {
    pairs.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
}

/// MacroTemplates.preview: missing/empty values keep the placeholder text.
fn preview(template: &str, args: &[(String, String)], vars: &[(String, String)]) -> Result<String, String> {
    let chars: Vec<char> = template.chars().collect();
    let mut out = String::new();
    let mut off = 0;
    for p in parse(template)? {
        out.extend(&chars[off..p.start]);
        let value = match &p.argument {
            Some(a) => lookup(args, &a.name),
            None => lookup(vars, p.variable.as_deref().unwrap_or("")),
        };
        match value {
            Some(v) if !v.is_empty() => {
                let name = p.argument.as_ref().map(|a| a.name.as_str()).or(p.variable.as_deref()).unwrap();
                storage::text(v, &format!("Macro value {name}"), MAX_LEN).map_err(|e| e.to_string())?;
                let replacement = literal_value(template, &p, v)?;
                if out.encode_utf16().count() + replacement.encode_utf16().count() > MAX_LEN {
                    return Err(format!("Expanded command exceeds {MAX_LEN} characters"));
                }
                out.push_str(&replacement);
            },
            _ => out.extend(&chars[p.start..p.end]),
        }
        off = p.end;
    }
    out.extend(&chars[off..]);
    validate_command(&out)?;
    Ok(out)
}

/// Three finite coordinates; `~`/`^` prefixes allowed; local (^) coords cannot
/// be mixed with absolute ones.
fn location_value_ok(value: &str) -> bool {
    let coords: Vec<&str> = value.trim().split(' ').filter(|s| !s.is_empty()).collect();
    if coords.len() != 3 {
        return false;
    }
    let mut all_local = true;
    let mut any_local = false;
    for c in &coords {
        if let Some(suffix) = c.strip_prefix('~').or_else(|| c.strip_prefix('^')) {
            if !suffix.is_empty() && !finite_number(suffix) {
                return false;
            }
        } else if !finite_number(c) {
            return false;
        }
        if c.starts_with('^') {
            any_local = true;
        } else {
            all_local = false;
        }
    }
    all_local || !any_local
}

/// MacroTemplates.expand: strict values, type checks, UTF-16 length cap,
/// final command validation. Errors verbatim from Kotlin.
fn expand(template: &str, args: &[(String, String)], vars: &[(String, String)]) -> Result<String, String> {
    let chars: Vec<char> = template.chars().collect();
    let mut out = String::new();
    let mut out_len = 0usize;
    let mut off = 0;
    for p in parse(template)? {
        let chunk: String = chars[off..p.start].iter().collect();
        out_len += chunk.encode_utf16().count();
        out.push_str(&chunk);
        let (name, value) = match &p.argument {
            Some(a) => (a.name.as_str(), lookup(args, &a.name)),
            None => {
                let n = p.variable.as_ref().expect("placeholder has argument or variable");
                (n.as_str(), lookup(vars, n))
            }
        };
        let value = value.ok_or_else(|| format!("Missing macro value: {name}"))?;
        storage::text(value, &format!("Macro value {name}"), MAX_LEN).map_err(|e| e.to_string())?;
        if let Some(a) = &p.argument {
            if a.ty == ArgType::Number && !finite_number(value) {
                return Err(format!("Argument {name} must be a finite number"));
            }
            if a.ty == ArgType::Location && !location_value_ok(value) {
                return Err(format!("Argument {name} must contain three finite coordinates; local coordinates cannot be mixed"));
            }
        }
        let value = literal_value(template, &p, value)?;
        let vl = value.encode_utf16().count();
        if out_len + vl > MAX_LEN {
            return Err(format!("Expanded command exceeds {MAX_LEN} characters"));
        }
        out_len += vl;
        out.push_str(&value);
        off = p.end;
    }
    out.extend(&chars[off..]);
    validate_command(&out)?;
    Ok(out)
}

// ---------------------------------------------------------------------------
// Screen
// ---------------------------------------------------------------------------

/// World reads the macro variables need (subset of world::Snapshot).
struct WorldReads {
    pos: Option<[f64; 3]>,
    dim: Option<String>,
    look: Option<[i32; 3]>,
    look_entity: Option<String>,
    inventory: Vec<String>,
}

impl WorldReads {
    fn from_snap(s: &world::Snapshot) -> Self {
        WorldReads {
            pos: s.position,
            dim: s.dimension.clone(),
            look: s.target_block.as_ref().map(|(p, _)| *p),
            look_entity: s.target_entity.as_ref().map(|(n, _, _)| n.clone()),
            inventory: s.inventory.iter().map(|(id, _)| id.clone()).collect(),
        }
    }
}

/// crosshair target (reach-limited), not Kotlin's 256-block MacroTargeting ray.
fn capture_vars(
    world: &WorldReads,
    player_name: &Option<String>,
    clipboard: &Option<String>,
    template: &str,
) -> Result<Vec<(String, String)>, String> {
    let mut out = Vec::new();
    for name in referenced_variables(template)? {
        let v = match name.as_str() {
            "Clipboard" => clipboard.clone().ok_or("Clipboard unavailable; copy text first")?,
            "Position" => world::coordinates(world.pos.ok_or("Position requires a player; join a world first")?),
            "Player" => player_name.clone().ok_or("Player requires a player; join a world first")?,
            "Dimension" => world.dim.clone().ok_or("Dimension requires a player; join a world first")?,
            "Look" => {
                let p = world.look.ok_or("No loaded block along look ray")?;
                format!("{} {} {}", p[0], p[1], p[2])
            }
            "LookEntity" => world.look_entity.clone().ok_or("No loaded entity along look ray")?,
            _ => return Err(format!("Unknown macro variable: {name}")),
        };
        out.push((name, v));
    }
    Ok(out)
}

fn completions(text: &str) -> Option<(usize, Vec<String>)> {
    let mut start = None;
    let mut quote = None;
    let mut escaped = false;
    for (i, c) in text.char_indices() {
        if escaped { escaped = false; continue; }
        if quote.is_some() && c == '\\' { escaped = true; continue; }
        if quote == Some(c) { quote = None; continue; }
        if quote.is_none() && (c == '\'' || c == '"') { quote = Some(c); continue; }
        if c == '{' { start = Some(i); }
        if c == '}' { start = None; }
    }
    let start = start?;
    let query = &text[start + 1..];
    if !query.chars().all(|c| c.is_alphanumeric() || "_=:-".contains(c)) { return None; }
    let mut options = Vec::new();
    if query.get(..9).is_some_and(|s| s.eq_ignore_ascii_case("Argument=")) {
        let name = query[9..].split(':').next().unwrap_or("");
        if identifier(name) {
            for ty in [ArgType::Text, ArgType::Number, ArgType::Player, ArgType::Location, ArgType::Item, ArgType::Block, ArgType::Entity] {
                options.push(format!("{{Argument={name}:{}}}", ty.name()));
            }
        }
    } else if query.contains([':', '=']) { return None; }
    for ty in [ArgType::Text, ArgType::Number, ArgType::Player, ArgType::Location, ArgType::Item, ArgType::Block, ArgType::Entity] {
        let name = match ty { ArgType::Text => "message", ArgType::Player => "target", _ => ty.name() };
        options.push(format!("{{Argument={}}}", ty.name()));
        options.push(format!("{{Argument={name}:{}}}", ty.name()));
    }
    options.extend(BUILTINS.iter().map(|v| format!("{{{v}}}")));
    options.extend(["{Clipboard:raw}".into(), "{Argument=message:text:raw}".into()]);
    let query_lower = query.to_lowercase();
    options.retain(|option| {
        let candidate = option[1..option.len() - 1].to_lowercase();
        if query.contains([':', '=']) { candidate.starts_with(&query_lower) } else {
            let mut chars = candidate.chars();
            query_lower.chars().all(|c| chars.any(|v| v == c))
        }
    });
    (!options.is_empty()).then_some((start, options))
}

#[derive(Clone)]
struct EditState {
    id: Option<String>,
    name: String,
    template: String,
    /// 0 = name, 1 = template.
    field: usize,
    popup: Option<usize>,
    dismissed: bool,
    cursors: [(usize, usize); 2],
}

impl EditState {
    fn text(&self) -> &str { if self.field == 0 { &self.name } else { &self.template } }

    fn positions(&self) -> (usize, usize) {
        let text = self.text();
        let boundary = |mut i: usize| { i = i.min(text.len()); while !text.is_char_boundary(i) { i -= 1; } i };
        let (cursor, anchor) = self.cursors[self.field];
        (boundary(cursor), boundary(anchor))
    }

    fn replace(&mut self, value: &str) {
        let (cursor, anchor) = self.positions();
        let (start, end) = (cursor.min(anchor), cursor.max(anchor));
        let cap = if self.field == 0 { 128 } else { MAX_LEN };
        let text = if self.field == 0 { &mut self.name } else { &mut self.template };
        if text.encode_utf16().count() - text[start..end].encode_utf16().count() + value.encode_utf16().count() <= cap {
            text.replace_range(start..end, value);
            self.cursors[self.field] = (start + value.len(), start + value.len());
            self.dismissed = false;
            self.popup = None;
        }
    }

    fn suggestions(&self) -> Option<(usize, Vec<String>)> {
        let (cursor, anchor) = self.positions();
        if self.field != 1 || self.dismissed || cursor != anchor { return None; }
        let tail = &self.template[cursor..];
        let query_start = self.template[..cursor].rfind('{')?;
        let query = &self.template[query_start + 1..cursor];
        if tail.chars().take_while(|c| c.is_alphanumeric() || "_=:-".contains(*c)).any(|c| c == ':') && !query.get(..9).is_some_and(|s| s.eq_ignore_ascii_case("Argument=")) { return None; }
        if cursor == query_start + 1 && tail.starts_with(['\'', '"']) { return None; }
        completions(&self.template[..cursor])
    }

    fn insert(&mut self, start: usize, option: &str) {
        let (cursor, _) = self.positions();
        let prefix = &self.template[start..cursor];
        let end = if option.get(..prefix.len()).is_some_and(|s| s.eq_ignore_ascii_case(prefix)) { cursor } else { start };
        let mut tail_end = cursor;
        for c in self.template[cursor..].chars() {
            if c.is_alphanumeric() || "_=:-".contains(c) { tail_end += c.len_utf8(); } else { break; }
        }
        if self.template[tail_end..].starts_with('}') { tail_end += 1; }
        self.cursors[1] = (tail_end, end);
        self.replace(&option[end - start..]);
        self.popup = None;
    }

}

#[derive(Clone)]
struct LocOption {
    label: String,
    value: String,
    dimension: Option<String>,
}

struct RunState {
    mac: Macro,
    args: Vec<MacroArgument>,
    drafts: Vec<String>,
    /// Dimension of the location chosen per arg (Kotlin locationDimensions).
    loc_dims: Vec<Option<String>>,
    index: usize,
    error: Option<String>,
    completed: bool,
    attempted: bool,
    options: Vec<LocOption>,
    opt_sel: usize,
    vars: Option<Vec<(String, String)>>,
    var_error: Option<String>,
    capture_dim: Option<String>,
    parse_error: Option<String>,
}

enum Mode {
    List,
    Edit(EditState),
    Confirm { id: String, name: String, sel: usize, resume: Option<EditState> },
    Run(RunState),
}

pub struct MacrosScreen {
    files: &'static dyn ConfigFiles,
    scope: String,
    macros: Macros,
    load_ok: bool,
    results: Vec<Macro>,
    query: String,
    mode: Mode,
    selected: usize,
    error: Option<String>,
    world: WorldReads,
    player_name: Option<String>,
    clipboard: Option<String>,
    auto_run_argument_free: bool,
    item_catalog: Option<Vec<String>>,
    block_catalog: Option<Vec<String>>,
    entity_catalog: Option<Vec<String>>,
    online_players: Option<Vec<String>>,
    edit_hits: std::cell::RefCell<([f32; 2], [String; 2], [Vec<(usize, f32, f32)>; 2])>,
    drag_field: Option<usize>,
}

impl MacrosScreen {
    pub fn new(files: &'static dyn ConfigFiles, scope: String, snap: &world::Snapshot, player_name: Option<String>) -> Self {
        Self::new_with_auto_run(files, scope, snap, player_name, false)
    }

    pub fn new_with_auto_run(files: &'static dyn ConfigFiles, scope: String, snap: &world::Snapshot, player_name: Option<String>, auto_run_argument_free: bool) -> Self {
        let (macros, load_ok, error) = match Macros::load(files) {
            Ok(m) => (m, true, None),
            Err(e) => (Macros::default(), false, Some(format!("Cannot load macros: {e}"))),
        };
        let mut s = MacrosScreen {
            files,
            scope,
            macros,
            load_ok,
            results: Vec::new(),
            query: String::new(),
            mode: Mode::List,
            selected: 0,
            error,
            world: WorldReads::from_snap(snap),
            player_name,
            clipboard: None,
            auto_run_argument_free,
            item_catalog: None,
            block_catalog: None,
            entity_catalog: None,
            online_players: None,
            edit_hits: std::cell::RefCell::new(([0., 0.], std::array::from_fn(|_| String::new()), std::array::from_fn(|_| Vec::new()))),
            drag_field: None,
        };
        s.rebuild_list();
        s
    }

    pub fn set_item_catalog(&mut self, items: Vec<String>) {
        self.item_catalog = Some(items);
        self.load_options();
    }

    pub fn set_catalogs(&mut self, blocks: Option<Vec<String>>, entities: Option<Vec<String>>) {
        self.block_catalog = blocks;
        self.entity_catalog = entities;
        self.load_options();
    }

    pub fn set_online_players(&mut self, players: Option<Vec<String>>) {
        if self.online_players != players {
            self.online_players = players;
            self.load_options();
        }
    }

    /// Coordinator feeds fresh world reads (tick or before opening a run).
    pub fn refresh_world(&mut self, snap: &world::Snapshot, player_name: Option<String>) {
        self.world = WorldReads::from_snap(snap);
        self.player_name = player_name;
    }

    /// Coordinator reads clipboard_text() inside an input hook.
    pub fn set_clipboard(&mut self, text: String) {
        self.clipboard = Some(text);
    }

    // --- list mode -----------------------------------------------------------

    fn rebuild_list(&mut self) {
        let listed = self.macros.list();
        let cands: Vec<String> = listed.iter().map(|m| format!("{} {}", m.name, m.template)).collect();
        let refs: Vec<&str> = cands.iter().map(|s| s.as_str()).collect();
        self.results = fuzzy::rank(&self.query, &refs).into_iter().map(|(i, _)| listed[i].clone()).collect();
        self.selected = self.selected.min(self.results.len().saturating_sub(1));
    }

    fn list_action(&mut self, i: usize) -> ScreenAction {
        if i == 0 {
            return self.open_edit(None);
        }
        if i == 3 {
            return ScreenAction::Back;
        }
        let Some(m) = self.results.get(self.selected).cloned() else { return ScreenAction::None };
        match i {
            1 => self.open_edit(Some(m)),
            2 => {
                self.mode = Mode::Confirm { id: m.id, name: m.name, sel: 0, resume: None };
                ScreenAction::None
            }
            _ => self.enter_run(m),
        }
    }

    // --- editor mode ---------------------------------------------------------

    fn open_edit(&mut self, mac: Option<Macro>) -> ScreenAction {
        let (id, name, template) = match mac {
            Some(m) => (Some(m.id), m.name, m.template),
            None => (None, String::new(), "/say {Argument=message:text}".into()),
        };
        let cursors = [(name.len(), name.len()), (template.len(), template.len())];
        self.mode = Mode::Edit(EditState { id, name, template, field: 0, popup: None, dismissed: false, cursors });
        self.error = None;
        ScreenAction::None
    }

    fn edit_key(&mut self, key: &str, ctrl: bool, shift: bool, alt: bool) -> ScreenAction {
        let Mode::Edit(ed) = &mut self.mode else { return ScreenAction::None };
        if let Some((start, options)) = ed.suggestions() {
            let index = ed.popup.unwrap_or(0).min(options.len() - 1);
            if key == "key.keyboard.escape" {
                if ed.popup.take().is_none() {
                    ed.dismissed = true;
                }
                return ScreenAction::None;
            }
            if !alt && !shift && ctrl && key == "key.keyboard.space" {
                ed.insert(start, &options[index]);
                self.error = None;
                return ScreenAction::None;
            }
            if !alt && !shift && !ctrl {
                if key == "key.keyboard.tab" && ed.popup.is_none() {
                    ed.popup = Some(0);
                    return ScreenAction::None;
                }
                if ed.popup.is_some() {
                    let step = match key {
                        "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.tab" => {
                            ed.insert(start, &options[index]);
                            self.error = None;
                            return ScreenAction::None;
                        }
                        "key.keyboard.up" => -1,
                        "key.keyboard.down" => 1,
                        "key.keyboard.page.up" => -8,
                        "key.keyboard.page.down" => 8,
                        _ => 0,
                    };
                    if step != 0 {
                        ed.popup = Some(index.saturating_add_signed(step).min(options.len() - 1));
                        return ScreenAction::None;
                    }
                }
            }
        }
        match key {
            "key.keyboard.escape" => {
                self.mode = Mode::List;
                self.error = None;
                self.rebuild_list();
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl && !shift && !alt => self.save_edit(),
            "key.keyboard.d" if ctrl && shift && !alt => self.request_delete(),
            "key.keyboard.tab" if !ctrl && !alt => {
                ed.popup = None;
                ed.dismissed = false;
                ed.field = 1 - ed.field;
                ScreenAction::None
            }
            "key.keyboard.a" if ctrl && !alt => {
                ed.cursors[ed.field] = (ed.text().len(), 0);
                ed.popup = None;
                ScreenAction::None
            }
            "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end" if !alt => {
                let (cursor, anchor) = ed.positions();
                let text = ed.text();
                let pos = match key {
                    "key.keyboard.home" => text[..cursor].rfind('\n').map_or(0, |i| i + 1),
                    "key.keyboard.end" => text[cursor..].find('\n').map_or(text.len(), |i| cursor + i),
                    "key.keyboard.left" if !shift && cursor != anchor => cursor.min(anchor),
                    "key.keyboard.right" if !shift && cursor != anchor => cursor.max(anchor),
                    "key.keyboard.left" => text[..cursor].char_indices().next_back().map_or(0, |(i, _)| i),
                    _ => cursor + text[cursor..].chars().next().map_or(0, char::len_utf8),
                };
                ed.cursors[ed.field] = (pos, if shift { anchor } else { pos });
                ed.popup = None;
                ed.dismissed = false;
                ScreenAction::None
            }
            "key.keyboard.backspace" | "key.keyboard.delete" if !ctrl && !alt => {
                let (cursor, anchor) = ed.positions();
                if cursor == anchor {
                    let text = ed.text();
                    let other = if key == "key.keyboard.backspace" {
                        text[..cursor].char_indices().next_back().map_or(cursor, |(i, _)| i)
                    } else { cursor + text[cursor..].chars().next().map_or(0, char::len_utf8) };
                    ed.cursors[ed.field] = (cursor, other);
                }
                ed.replace("");
                self.error = None;
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ed.field == 1 && !ctrl && !alt => {
                ed.replace("\n");
                self.error = None;
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    fn request_delete(&mut self) -> ScreenAction {
        let Mode::Edit(ed) = &self.mode else { return ScreenAction::None };
        let Some(id) = ed.id.clone() else { return ScreenAction::None };
        let resume = ed.clone();
        self.mode = Mode::Confirm { id, name: resume.name.clone(), sel: 0, resume: Some(resume) };
        ScreenAction::None
    }

    fn save_edit(&mut self) -> ScreenAction {
        let Mode::Edit(ed) = &self.mode else { return ScreenAction::None };
        let (id, name, template) = (ed.id.clone(), ed.name.trim().to_string(), ed.template.clone());
        if !self.load_ok {
            return ScreenAction::Toast("Cannot save: macros failed to load".into());
        }
        if let Err(e) = storage::text(&name, "Macro name", 128) {
            self.error = Some(e.to_string());
            return ScreenAction::None;
        }
        if let Err(e) = arguments(&template) {
            self.error = Some(e);
            return ScreenAction::None;
        }
        let id = id.unwrap_or_else(|| new_id(&name, &template));
        let mac = Macro { id, name: name.clone(), template };
        // Roll back memory if the disk write fails (disk is the source of truth).
        let backup = self.macros.records.clone();
        if let Err(e) = self.macros.put(mac) {
            self.error = Some(e.to_string());
            return ScreenAction::None;
        }
        if let Err(e) = self.macros.save(self.files) {
            self.macros.records = backup;
            return ScreenAction::Toast(format!("Cannot save macro: {e}"));
        }
        self.mode = Mode::List;
        self.error = None;
        self.rebuild_list();
        ScreenAction::Toast(format!("Saved macro {name}"))
    }

    // --- delete confirm ------------------------------------------------------

    fn confirm_key(&mut self, key: &str, ctrl: bool) -> ScreenAction {
        let sel = {
            let Mode::Confirm { sel, .. } = &self.mode else { return ScreenAction::None };
            *sel
        };
        match key {
            "key.keyboard.escape" => {
                self.cancel_confirm();
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl => self.do_delete(),
            "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                if let Mode::Confirm { sel, .. } = &mut self.mode {
                    *sel = 1 - *sel;
                }
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => {
                if sel == 1 {
                    self.do_delete()
                } else {
                    self.cancel_confirm();
                    ScreenAction::None
                }
            }
            _ => ScreenAction::None,
        }
    }

    fn cancel_confirm(&mut self) {
        let Mode::Confirm { resume, .. } = &self.mode else { return };
        let resume = resume.clone();
        self.mode = resume.map(Mode::Edit).unwrap_or(Mode::List);
        if matches!(self.mode, Mode::List) {
            self.rebuild_list();
        }
    }

    fn do_delete(&mut self) -> ScreenAction {
        let Mode::Confirm { id, name, .. } = &self.mode else { return ScreenAction::None };
        let (id, name) = (id.clone(), name.clone());
        if !self.load_ok {
            return ScreenAction::Toast("Cannot delete: macros failed to load".into());
        }
        let backup = self.macros.records.clone();
        if let Err(e) = self.macros.remove(&id) {
            self.error = Some(e.to_string());
            return ScreenAction::None;
        }
        if let Err(e) = self.macros.save(self.files) {
            self.macros.records = backup;
            return ScreenAction::Toast(format!("Cannot delete macro: {e}"));
        }
        self.mode = Mode::List;
        self.error = None;
        self.rebuild_list();
        ScreenAction::Toast(format!("Deleted macro {name}"))
    }

    // --- run mode ------------------------------------------------------------

    fn enter_run(&mut self, mac: Macro) -> ScreenAction {
        let (args, parse_error) = match arguments(&mac.template) {
            Ok(a) => (a, None),
            Err(e) => (Vec::new(), Some(e)),
        };
        let n = args.len();
        let (vars, var_error) = match capture_vars(&self.world, &self.player_name, &self.clipboard, &mac.template) {
            Ok(v) => (Some(v), None),
            Err(e) => (None, Some(e)),
        };

        self.mode = Mode::Run(RunState {
            mac,
            args,
            drafts: vec![String::new(); n],
            loc_dims: vec![None; n],
            index: 0,
            error: parse_error.clone(),
            completed: false,
            attempted: false,
            options: Vec::new(),
            opt_sel: 0,
            vars,
            var_error,
            capture_dim: self.world.dim.clone(),
            parse_error: parse_error.clone(),
        });
        if n == 0 && parse_error.is_none() && self.auto_run_argument_free {
            return self.attempt_run(true);
        }
        self.load_options();
        ScreenAction::None
    }

    /// Suggestions from saved locations and available snapshot data.
    fn load_options(&mut self) {
        let Mode::Run(rs) = &mut self.mode else { return };
        let ty = rs.args.get(rs.index).map(|a| a.ty);
        if ty != Some(ArgType::Location) {
            let values: Vec<&String> = match ty {
                Some(ArgType::Item) => self.item_catalog.as_ref().unwrap_or(&self.world.inventory).iter().collect(),
                Some(ArgType::Player) => self.online_players.as_ref().map(|p| p.iter().collect()).unwrap_or_else(|| self.player_name.iter().collect()),
                Some(ArgType::Block) => self.block_catalog.iter().flatten().collect(),
                Some(ArgType::Entity) => self.entity_catalog.iter().flatten().collect(),
                _ => Vec::new(),
            };
            let mut opts: Vec<LocOption> = Vec::new();
            for value in values {
                if !opts.iter().any(|o| &o.value == value) {
                    opts.push(LocOption { label: value.clone(), value: value.clone(), dimension: None });
                }
            }
            let draft = &rs.drafts.get(rs.index).cloned().unwrap_or_default();
            if !draft.trim().is_empty() {
                let refs: Vec<&str> = opts.iter().map(|o| o.value.as_str()).collect();
                opts = fuzzy::rank(draft, &refs).into_iter().map(|(i, _)| opts[i].clone()).collect();
            }
            rs.opt_sel = rs.opt_sel.min(opts.len().saturating_sub(1));
            rs.options = opts;
            return;
        }
        let draft = rs.drafts[rs.index].clone();
        let mut opts: Vec<LocOption> = Locations::load(self.files)
            .ok()
            .and_then(|l| {
                l.list(&self.scope).ok().map(|v| {
                    v.into_iter()
                        .map(|s| LocOption {
                            label: s.name.clone(),
                            value: format!("{} {} {}", s.x, s.y, s.z),
                            dimension: Some(s.dimension.clone()),
                        })
                        .collect()
                })
            })
            .unwrap_or_default();
        if let (Some(p), Some(d)) = (self.world.look, &self.world.dim) {
            opts.push(LocOption {
                label: "Looked-at block".into(),
                value: format!("{} {} {}", p[0], p[1], p[2]),
                dimension: Some(d.clone()),
            });
        }
        if !draft.trim().is_empty() {
            let cands: Vec<String> = opts.iter().map(|o| format!("{} {}", o.label, o.value)).collect();
            let refs: Vec<&str> = cands.iter().map(|s| s.as_str()).collect();
            opts = fuzzy::rank(&draft, &refs).into_iter().map(|(i, _)| opts[i].clone()).collect();
        }
        rs.opt_sel = rs.opt_sel.min(opts.len().saturating_sub(1));
        rs.options = opts;
    }

    fn accept_option(&mut self, i: usize) -> ScreenAction {
        let advanced;
        {
            let Mode::Run(rs) = &mut self.mode else { return ScreenAction::None };
            let Some(opt) = rs.options.get(i).cloned() else { return ScreenAction::None };
            if let Some(d) = &opt.dimension {
                if self.world.dim.as_deref() != Some(d.as_str()) {
                    rs.error = Some(format!("Location is in {d}; switch dimensions first"));
                    return ScreenAction::None;
                }
            }
            rs.drafts[rs.index] = opt.value;
            rs.loc_dims[rs.index] = opt.dimension;
            rs.error = None;
            advanced = rs.index + 1 < rs.args.len();
            if advanced {
                rs.index += 1;
                rs.opt_sel=0;
            }
        }
        if advanced {
            self.load_options();
        }
        ScreenAction::None
    }

    /// MacroExecutionState.begin/finish + validateArguments + run dispatch.
    fn attempt_run(&mut self, automatic: bool) -> ScreenAction {
        let Mode::Run(rs) = &mut self.mode else { return ScreenAction::None };
        if rs.completed || rs.parse_error.is_some() || (automatic && rs.attempted) {
            return ScreenAction::None;
        }
        rs.attempted = true;
        // Kotlin: an explicit retry re-captures after a variable failure.
        if !automatic && rs.var_error.is_some() {
            rs.var_error = None;
            match capture_vars(&self.world, &self.player_name, &self.clipboard, &rs.mac.template) {
                Ok(v) => {
                    rs.vars = Some(v);
                    rs.capture_dim = self.world.dim.clone();
                }
                Err(e) => rs.var_error = Some(e),
            }
        }
        let vars = match rs.vars.clone() {
            Some(v) => v,
            None => {
                rs.error = Some(rs.var_error.clone().unwrap_or_else(|| "Runtime variables unavailable".into()));
                return ScreenAction::None;
            }
        };
        if rs.capture_dim != self.world.dim {
            rs.error = Some("World changed; cancel and start the macro again".into());
            return ScreenAction::None;
        }
        for (i, a) in rs.args.iter().enumerate() {
            let v = rs.drafts[i].clone();
            if v.trim().is_empty() {
                rs.error = Some(format!("Enter {}", a.name));
                rs.index = i;
                return ScreenAction::None;
            }
            let catalog = match a.ty {
                ArgType::Item => self.item_catalog.as_ref(),
                ArgType::Block => self.block_catalog.as_ref(),
                ArgType::Entity => self.entity_catalog.as_ref(),
                ArgType::Player => self.online_players.as_ref(),
                _ => None,
            };
            if catalog.is_some_and(|values| !values.contains(&v)) {
                rs.error = Some(format!("Choose a {} from the list", a.ty.name()));
                rs.index = i;
                return ScreenAction::None;
            }
            // Per-type grammar check (Kotlin expands a single-arg /say probe).
            let probe = format!("/say {{Argument=value:{}}}", a.ty.name());
            if let Err(e) = expand(&probe, &[("value".to_string(), v.clone())], &[]) {
                rs.error = Some(e);
                rs.index = i;
                return ScreenAction::None;
            }
            if let Some(d) = &rs.loc_dims[i] {
                if self.world.dim.as_deref() != Some(d.as_str()) {
                    rs.error = Some(format!("Location {} is in {d}; switch dimensions first", a.name));
                    rs.index = i;
                    return ScreenAction::None;
                }
            }
        }
        let drafts: Vec<(String, String)> = rs.args.iter().enumerate().map(|(i, a)| (a.name.clone(), rs.drafts[i].clone())).collect();
        match expand(&rs.mac.template, &drafts, &vars) {
            Ok(expanded) => {
                rs.completed = true;
                rs.error = None;
                // executeSlash is not routed — send_chat handles all three.
                let cmd = match expanded.strip_prefix("//") {
                    Some(rest) => format!("/{rest}"),
                    None => expanded,
                };
                ScreenAction::Send(cmd)
            }
            Err(e) => {
                rs.error = Some(e);
                ScreenAction::None
            }
        }
    }

    // Validation can focus an earlier argument; its suggestions must follow it.
    fn submit_run(&mut self) -> ScreenAction {
        let before = match &self.mode { Mode::Run(rs) => rs.index, _ => return ScreenAction::None };
        let action = self.attempt_run(false);
        if matches!(&self.mode, Mode::Run(rs) if rs.index != before) {
            self.load_options();
        }
        action
    }

    fn run_key(&mut self, key: &str, ctrl: bool, shift: bool, alt: bool) -> ScreenAction {
        let (index, n, nopts, opt_sel) = {
            let Mode::Run(rs) = &self.mode else { return ScreenAction::None };
            (rs.index, rs.args.len(), rs.options.len(), rs.opt_sel)
        };
        match key {
            "key.keyboard.escape" => {
                if n > 0 && index > 0 {
                    if let Mode::Run(rs) = &mut self.mode {
                        rs.index -= 1;
                        rs.opt_sel = 0;
                    }
                    self.load_options();
                    ScreenAction::None
                } else {
                    self.mode = Mode::List;
                    self.rebuild_list();
                    ScreenAction::None
                }
            }
            "key.keyboard.tab" if n > 0 && !ctrl && !alt => {
                if let Mode::Run(rs) = &mut self.mode {
                    rs.index = moved(index, n, if shift { 1. } else { -1. });
                    rs.opt_sel = 0;
                }
                self.load_options();
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl && !shift && !alt => self.submit_run(),
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl || alt => ScreenAction::None,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if n == 0 => self.submit_run(),
            "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                if n > 0 && index + 1 < n {
                    if let Mode::Run(rs) = &mut self.mode {
                        rs.index += 1;
                        rs.opt_sel = 0;
                    }
                    self.load_options();
                    ScreenAction::None
                } else {
                    self.submit_run()
                }
            }
            "key.keyboard.space" if ctrl && !alt => {
                if nopts > 0 {
                    self.accept_option(opt_sel)
                } else {
                    ScreenAction::None
                }
            }
            "key.keyboard.space" => ScreenAction::None,
            "key.keyboard.up" if nopts > 0 && !ctrl && !alt => {
                if let Mode::Run(rs) = &mut self.mode {
                    rs.opt_sel = rs.opt_sel.saturating_sub(1);
                }
                ScreenAction::None
            }
            "key.keyboard.down" if nopts > 0 && !ctrl && !alt => {
                if let Mode::Run(rs) = &mut self.mode {
                    rs.opt_sel = (rs.opt_sel + 1).min(nopts - 1);
                }
                ScreenAction::None
            }
            "key.keyboard.backspace" => {
                if let Mode::Run(rs) = &mut self.mode {
                    if let Some(d) = rs.drafts.get_mut(rs.index) {
                        d.pop();
                        rs.loc_dims[rs.index] = None;
                    }
                    rs.error = None;
                }
                self.load_options();
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn selected_text(&self) -> Option<String> {
        let Mode::Edit(ed) = &self.mode else { return None };
        let (cursor, anchor) = ed.positions();
        Some(ed.text()[cursor.min(anchor)..cursor.max(anchor)].to_owned())
    }

    pub fn paste_edit(&mut self, text: &str) -> bool {
        let Mode::Edit(ed) = &mut self.mode else { return false };
        let filtered: String = text.chars().filter(|c| !c.is_control() || (*c == '\n' && ed.field == 1)).collect();
        ed.replace(&filtered);
        ed.popup = None;
        ed.dismissed = false;
        self.error = None;
        true
    }

    pub fn cut_selection(&mut self) {
        if let Mode::Edit(ed) = &mut self.mode { ed.replace(""); ed.popup = None; }
    }

    // --- contract ------------------------------------------------------------

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let ctrl = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0;
        let shift = modifiers & 1 != 0;
        let alt = modifiers & 4 != 0;
        match &self.mode {
            Mode::List => match key {
                "key.keyboard.escape" => ScreenAction::Back,
                "key.keyboard.1" | "key.keyboard.w" if ctrl && !alt => ScreenAction::Back,
                "key.keyboard.2" if ctrl && !alt => ScreenAction::Open("locations"),
                "key.keyboard.n" if ctrl && !alt && !shift => self.list_action(0),
                "key.keyboard.e" if ctrl && !alt && !shift => self.list_action(1),
                "key.keyboard.d" if ctrl && !alt && shift => self.list_action(2),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if !ctrl && !alt => self.list_action(4),
                "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" if !alt && (!ctrl || key == "key.keyboard.tab") => {
                    self.scroll(if key == "key.keyboard.up" || (key == "key.keyboard.tab" && shift) { 1. } else { -1. });
                    ScreenAction::None
                }
                "key.keyboard.backspace" => {
                    self.query.pop();
                    self.selected = 0;
                    self.rebuild_list();
                    ScreenAction::None
                }
                _ => ScreenAction::None,
            },
            Mode::Edit(_) => self.edit_key(key, ctrl, shift, alt),
            Mode::Confirm { .. } if (shift || alt) && matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter") => {
                ScreenAction::None
            }
            Mode::Confirm { .. } => self.confirm_key(key, ctrl),
            Mode::Run(_) => self.run_key(key, ctrl, shift, alt),
        }
    }

    pub fn ch(&mut self, c: char) {
        if c.is_control() {
            return;
        }
        if matches!(self.mode, Mode::List) {
            if self.query.encode_utf16().count() + c.len_utf16() <= 256 {
                self.selected = 0;
                self.query.push(c);
                self.rebuild_list();
            }
            return;
        }
        let reload = matches!(self.mode, Mode::Run(_));
        match &mut self.mode {
            Mode::Edit(ed) => {
                ed.replace(&c.to_string());
                self.error = None;
            }
            Mode::Run(rs) => {
                if let Some(d) = rs.drafts.get_mut(rs.index) {
                    if d.encode_utf16().count() + c.len_utf16() <= MAX_LEN {
                        d.push(c);
                        rs.loc_dims[rs.index] = None;
                        rs.error = None;
                    }
                }
            }
            _ => {}
        }
        if reload {
            self.load_options();
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        self.drag_field = None;
        let layout = Layout::new(size, matches!(self.mode, Mode::List));
        match &mut self.mode {
            Mode::List => {
                if in_rect(mouse, cell(layout.row(16.), 3, 0)) {
                    return ScreenAction::Back;
                }
                if in_rect(mouse, cell(layout.row(16.), 3, 1)) {
                    return ScreenAction::Open("locations");
                }
                for i in 0..4 {
                    if in_rect(mouse, cell(layout.row(size[1] - 94.), 4, i)) {
                        return self.list_action(i);
                    }
                }
                for i in layout.results(self.selected, self.results.len()) {
                    if in_rect(mouse, layout.result(self.selected, i)) {
                        self.selected = i;
                        return self.list_action(1);
                    }
                }
            }
            Mode::Edit(ed) => {
                if let (Some(index), Some((start, options))) = (ed.popup, ed.suggestions()) {
                    let (panel, range) = layout.popup(index, options.len());
                    for (row, i) in range.enumerate() {
                        if in_rect(mouse, popup_row(panel, row)) {
                            ed.insert(start, &options[i]);
                            self.error = None;
                            return ScreenAction::None;
                        }
                    }
                    ed.popup = None;
                    if in_rect(mouse, panel) {
                        return ScreenAction::None;
                    }
                }
                for (i, r) in [layout.row(30.), layout.editor()].into_iter().enumerate() {
                    if in_rect(mouse, r) {
                        ed.field = i;
                        ed.dismissed = false;
                        let hits = self.edit_hits.borrow();
                        if hits.0 == size && hits.1[i] == ed.text() {
                            if let Some(&(pos, _, _)) = hits.2[i].iter().min_by(|a, b| {
                                let distance = |p: &&(usize, f32, f32)| (p.2 - mouse[1]).abs() * 10000. + (p.1 - mouse[0]).abs();
                                distance(a).total_cmp(&distance(b))
                            }) {
                                ed.cursors[i] = (pos, pos);
                                self.drag_field = Some(i);
                            }
                        }
                    }
                }
                let footer = layout.row(size[1] - 55.);
                if in_rect(mouse, cell(footer, 3, 0)) {
                    return self.save_edit();
                }
                if in_rect(mouse, cell(footer, 3, 1)) {
                    self.mode = Mode::List;
                    self.error = None;
                } else if in_rect(mouse, cell(footer, 3, 2)) {
                    return self.request_delete();
                }
            }
            Mode::Confirm { .. } => {
                if in_rect(mouse, cell(confirm_row(size), 2, 0)) {
                    self.cancel_confirm();
                } else if in_rect(mouse, cell(confirm_row(size), 2, 1)) {
                    return self.do_delete();
                }
            }
            Mode::Run(rs) => {
                let form = layout.form(rs.index);
                if in_rect(mouse, form.viewport) {
                    for i in form.fields(rs.args.len()) {
                        if in_rect(mouse, form.field(i)) {
                            rs.index = i;
                            rs.opt_sel = 0;
                            self.load_options();
                            return ScreenAction::None;
                        }
                    }
                }
                for (row, i) in form.options(rs).enumerate() {
                    if in_rect(mouse, form.option(row)) {
                        return self.accept_option(i);
                    }
                }
                let footer = layout.row(size[1] - 38.);
                if in_rect(mouse, cell(footer, 3, 2)) {
                    return self.submit_run();
                }
                if in_rect(mouse, cell(footer, 3, 0)) || in_rect(mouse, cell(footer, 3, 1)) {
                    self.mode = Mode::List;
                    self.rebuild_list();
                }
            }
        }
        ScreenAction::None
    }

    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        let Some(i) = self.drag_field else { return; };
        let Mode::Edit(ed) = &mut self.mode else { self.drag_field = None; return; };
        if ed.field != i { self.drag_field = None; return; }
        let hits = self.edit_hits.borrow();
        if hits.0 != size || hits.1[i] != ed.text() { return; }
        if let Some(&(pos, _, _)) = hits.2[i].iter().min_by(|a, b| {
            let distance = |p: &&(usize, f32, f32)| (p.2 - mouse[1]).abs() * 10000. + (p.1 - mouse[0]).abs();
            distance(a).total_cmp(&distance(b))
        }) {
            ed.cursors[i].0 = pos;
            ed.popup = None;
        }
    }

    pub fn release(&mut self) { self.drag_field = None; }

    pub fn scroll(&mut self, delta: f64) {
        match &mut self.mode {
            Mode::List => self.selected = moved(self.selected, self.results.len(), delta),
            Mode::Edit(ed) => {
                if let (Some(i), Some((_, options))) = (ed.popup, ed.suggestions()) {
                    ed.popup = Some(moved(i, options.len(), delta));
                }
            }
            Mode::Run(rs) => {
                let i = moved(rs.index, rs.args.len(), delta);
                if i != rs.index {
                    rs.index = i;
                    rs.opt_sel = 0;
                    self.load_options();
                }
            }
            _ => {}
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0., 0., size[0], size[1]], screen_bg());
        let layout = Layout::new(size, matches!(self.mode, Mode::List));
        let Layout { x, w, h } = layout;
        match &self.mode {
            Mode::List => {
                tabs(d, layout.row(16.), mouse, 2);
                input(d, layout.row(44.), &self.query, true, now_ms);
                for i in layout.results(self.selected, self.results.len()) {
                    let m = &self.results[i];
                    let prefix = if i == self.selected { "• " } else { "" };
                    let label = format!("{prefix}{} · Click Edit / Enter Run · {}", m.name, m.template);
                    button(d, layout.result(self.selected, i), &label, mouse, i == self.selected, true);
                }
                if self.results.is_empty() {
                    details(d, [x, 76., w, 12.], "No macros. Ctrl+N creates one.", MUTED);
                }
                for (i, label) in ["New · Ctrl+N", "Edit · Ctrl+E", "Delete… · Ctrl+Shift+D", "Back · Esc"].iter().enumerate() {
                    button(d, cell(layout.row(h - 94.), 4, i), label, mouse, false, i == 0 || i == 3 || !self.results.is_empty());
                }
                if let Some(e) = &self.error {
                    details(d, [x, h - 110., w, 12.], e, error_color());
                }
            }
            Mode::Edit(ed) => {
                d.text("Macro name", [x, 17.], TEXT, false);
                let mut hits = self.edit_hits.borrow_mut();
                hits.0 = size;
                hits.1 = [ed.name.clone(), ed.template.clone()];
                let (cursor, anchor) = ed.positions();
                edit_input(d, layout.row(30.), &ed.name, if ed.field == 0 { (cursor, anchor) } else { ed.cursors[0] }, ed.field == 0, now_ms, &mut hits.2[0]);
                let summary = edit_summary(ed);
                let error = self.error.as_ref().or(summary.as_ref().err());
                let color = if error.is_some() { error_color() } else { TEXT };
                let label = error.map(String::as_str).unwrap_or("Command template · one command; line breaks rejected");
                d.text(&fit(d, label, w), [x, 54.], color, false);
                let editor = layout.editor();
                let caret = edit_input(d, editor, &ed.template, if ed.field == 1 { (cursor, anchor) } else { ed.cursors[1] }, ed.field == 1, now_ms, &mut hits.2[1]);
                let y = editor[1] + editor[3] + 6.;
                let msg = error.or(summary.as_ref().ok()).map(String::as_str).unwrap_or_default();
                details(
                    d,
                    [x, y, w, (h - y - 59.).max(12.)],
                    &format!("{msg}\nType {{ for preview · Tab opens list · Tab/Enter insert · ↑/↓/PgUp/PgDn browse · Esc dismiss"),
                    color,
                );
                for (i, label) in ["Save · Ctrl+Enter", "Cancel · Esc", "Delete… · Ctrl+Shift+D"].iter().enumerate() {
                    button(d, cell(layout.row(h - 55.), 3, i), label, mouse, false, i != 2 || ed.id.is_some());
                }
                if let Some((start, options)) = ed.suggestions() {
                    if let Some(index) = ed.popup {
                        let (panel, range) = layout.popup(index, options.len());
                        draw_panel(d, panel);
                        let heading = format!("Placeholders · {}/{}", index + 1, options.len());
                        d.text(&fit(d, &heading, w - 12.), [x + 6., panel[1] + 5.], TEXT, false);
                        for (row, i) in range.enumerate() {
                            button(d, popup_row(panel, row), &options[i], mouse, i == index, true);
                        }
                        d.text(
                            &fit(d, "↑/↓ · PgUp/PgDn · Tab/Enter insert · Esc close", w - 12.),
                            [x + 6., panel[1] + panel[3] - 12.],
                            MUTED,
                            false,
                        );
                    } else {
                        let (cursor, _) = ed.positions();
                        let prefix = &ed.template[start..cursor];
                        if cursor == ed.template.len() && options[0].get(..prefix.len()).is_some_and(|s| s.eq_ignore_ascii_case(prefix)) {
                            let suffix = &options[0][prefix.len()..];
                            d.text(&fit(d, suffix, x + w - 5. - caret[0]), caret, MUTED, false);
                        }
                    }
                }
            }
            Mode::Confirm { name, sel, .. } => {
                confirm(d, size, mouse, *sel, &format!("Delete {name}?"), "This removes the saved macro. This cannot be undone.")
            }
            Mode::Run(rs) => {
                let heading = if let Some(a) = rs.args.get(rs.index) {
                    format!("{} · {}/{} · {}: {}", rs.mac.name, rs.index + 1, rs.args.len(), a.name, a.ty.name())
                } else {
                    format!("{} · Preview", rs.mac.name)
                };
                d.text(&fit(d, &heading, w), [x, 20.], TEXT, false);
                let drafts: Vec<_> = rs.args.iter().zip(&rs.drafts).map(|(a, v)| (a.name.clone(), v.clone())).collect();
                let live = preview(&rs.mac.template, &drafts, rs.vars.as_deref().unwrap_or(&[]));
                let form = layout.form(rs.index);
                let preview_rect = if rs.args.is_empty() { [x, 48., w, (h - 156.).max(24.)] } else { [x, 42., w, form.viewport[1] - 50.] };
                details(d, preview_rect, live.as_deref().unwrap_or(&rs.mac.template), MUTED);
                if !rs.args.is_empty() && d.push_clip(form.viewport).is_ok() {
                    for i in form.fields(rs.args.len()) {
                        let r = form.field(i);
                        let a = &rs.args[i];
                        let label = format!("{}: {}", a.name, a.ty.name());
                        d.text(&fit(d, &label, r[2]), [x, r[1] - 12.], TEXT, false);
                        input(d, r, &rs.drafts[i], i == rs.index, now_ms);
                    }
                    let _ = d.pop_clip();
                    let content = rs.args.len() as f32 * 38.;
                    let [_, top, _, height] = form.viewport;
                    if content > height {
                        d.fill([x + w - 6., top + form.scroll * height / content, 6., height * height / content], MUTED);
                    }
                }
                if form.count > 0 && !rs.args.is_empty() {
                    let hint = format!("{} suggestions · ↑↓ Select · Ctrl+Space Fill", rs.args[rs.index].name);
                    d.text(&fit(d, &hint, w), [x, form.option(0)[1] - 12.], MUTED, false);
                    for (row, i) in form.options(rs).enumerate() {
                        let o = &rs.options[i];
                        button(d, form.option(row), &format!("{} · {}", o.label, o.value), mouse, i == rs.opt_sel, true);
                    }
                }
                if let Some(e) = rs.error.as_ref().or(rs.var_error.as_ref()).or(live.as_ref().err()) {
                    details(d, [x, h - 64., w, 18.], e, error_color());
                }
                for (i, label) in ["Cancel", "Back · Esc", "Run · Ctrl+Enter"].iter().enumerate() {
                    button(d, cell(layout.row(h - 38.), 3, i), label, mouse, false, i != 2 || !rs.completed);
                }
            }
        }
    }
}

fn edit_input(d: &mut dyn mod_api::DrawContext, r: [f32; 4], text: &str, positions: (usize, usize), focused: bool, now: u64, hits: &mut Vec<(usize, f32, f32)>) -> [f32; 2] {
    let [x, y, w, h] = r;
    d.fill(r, BTN);
    if focused {
        d.fill([x, y, w, 1.], ACCENT);
        d.fill([x, y + h - 1., w, 1.], ACCENT);
    }
    let boundary = |mut i: usize| { i = i.min(text.len()); while !text.is_char_boundary(i) { i -= 1; } i };
    let (cursor, anchor) = (boundary(positions.0), boundary(positions.1));
    let width = (w - 10.).max(0.);
    let mut lines = Vec::new();
    let mut start = 0;
    for (i, c) in text.char_indices() {
        if i > start && d.text_width(&text[start..i + c.len_utf8()]) > width {
            lines.push((start, i));
            start = i;
        }
    }
    lines.push((start, text.len()));
    let row = lines.iter().rposition(|&(start, _)| start <= cursor).unwrap_or(0);
    let capacity = (((h - 8.) / 10.) as usize).max(1);
    let first = row.saturating_sub(capacity - 1);
    let mut caret = [x + 5., y + 6.];
    hits.clear();
    for (line, &(start, end)) in lines.iter().enumerate().skip(first).take(capacity) {
        let top = y + 6. + (line - first) as f32 * 10.;
        let left = cursor.min(anchor).clamp(start, end);
        let right = cursor.max(anchor).clamp(start, end);
        if focused && left < right {
            let a = x + 5. + d.text_width(&text[start..left]);
            let b = x + 5. + d.text_width(&text[start..right]);
            d.fill([a, top - 2., b - a, 10.], ACCENT);
        }
        d.text(&text[start..end], [x + 5., top], TEXT, false);
        hits.push((start, x + 5., top + 4.));
        for (i, c) in text[start..end].char_indices() {
            let pos = start + i + c.len_utf8();
            hits.push((pos, x + 5. + d.text_width(&text[start..pos]), top + 4.));
        }
        if line == row {
            caret = [x + 5. + d.text_width(&text[start..cursor]), top];
        }
    }
    if focused && now / 500 % 2 == 0 {
        d.fill([caret[0], caret[1] - 2., 1., 10.], TEXT);
    }
    caret
}

fn edit_summary(ed: &EditState) -> Result<String, String> {
    if ed.name.trim().is_empty() {
        return Err("Enter a macro name".into());
    }
    let args = arguments(&ed.template)?;
    Ok(if args.is_empty() {
        "Arguments (repeated names prompt once): none".into()
    } else {
        format!(
            "Arguments (repeated names prompt once): {}",
            args.iter().map(|a| format!("{}:{}", a.name, a.ty.name())).collect::<Vec<_>>().join(", ")
        )
    })
}

/// pattern as locations::new_id — 64 hex chars fit the 128-char id cap).
fn new_id(name: &str, template: &str) -> String {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    storage::sha256_hex(format!("{name}|{template}|{nanos}").as_bytes())
}

// --- layout helpers (shared by click and draw) --------------------------------

struct Layout {
    x: f32,
    w: f32,
    h: f32,
}

impl Layout {
    fn new(size: [f32; 2], list: bool) -> Self {
        let [x, _, w, _] = panel_rect(size, if list { 560. } else { 620. }, size[1]);
        Self { x, w, h: size[1] }
    }
    fn row(&self, y: f32) -> [f32; 4] {
        [self.x, y, self.w, 20.]
    }
    fn results(&self, selected: usize, len: usize) -> std::ops::Range<usize> {
        let count = ((self.h - 180.) / 26.).floor().clamp(1., 12.) as usize;
        let first = (selected + 1).saturating_sub(count);
        first..len.min(first + count)
    }
    fn result(&self, selected: usize, i: usize) -> [f32; 4] {
        self.row(72. + 26. * (i - self.results(selected, i + 1).start) as f32)
    }
    fn editor(&self) -> [f32; 4] {
        [self.x, 66., self.w, (self.h - 190.).max(40.)]
    }
    fn popup(&self, index: usize, len: usize) -> ([f32; 4], std::ops::Range<usize>) {
        let count = (((self.h - 95.) / 24.) as usize).min(8).min(len);
        let height = count as f32 * 24. + 32.;
        let first = (index + 1).saturating_sub(count);
        ([self.x, (self.h - 59. - height).clamp(4., 83.), self.w, height], first..(first + count).min(len))
    }
    fn form(&self, index: usize) -> Form {
        let top = 50. + (self.h - 260.).clamp(12., 72.);
        let available = (self.h - 70. - top).max(1.);
        let count = (((available - 54.) / 24.) as usize).min(3);
        let height = available - count as f32 * 24. - if count > 0 { 16. } else { 0. };
        let scroll = (38. * (index + 1) as f32 - height).max(0.);
        Form { viewport: [self.x, top, self.w, height], scroll, count }
    }
}

fn popup_row([x, y, w, _]: [f32; 4], i: usize) -> [f32; 4] {
    [x + 4., y + 17. + 24. * i as f32, w - 8., 24.]
}

struct Form {
    viewport: [f32; 4],
    scroll: f32,
    count: usize,
}
impl Form {
    fn fields(&self, len: usize) -> std::ops::Range<usize> {
        (self.scroll / 38.) as usize..len.min(((self.scroll + self.viewport[3]) / 38.).ceil() as usize)
    }
    fn field(&self, i: usize) -> [f32; 4] {
        let [x, y, w, _] = self.viewport;
        [x, y + 14. + 38. * i as f32 - self.scroll, (w - 10.).max(1.), 20.]
    }
    fn options(&self, rs: &RunState) -> std::ops::Range<usize> {
        let first = (rs.opt_sel + 1).saturating_sub(self.count);
        first..rs.options.len().min(first + self.count)
    }
    fn option(&self, i: usize) -> [f32; 4] {
        let [x, y, w, h] = self.viewport;
        [x, y + h + 16. + 24. * i as f32, w, 20.]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::tests::MockFiles;

    const SIZE: [f32; 2] = [800.0, 600.0];

    #[test]
    fn run_button_validates_all_arguments_from_any_step() {
        let mut s = screen(files());
        s.enter_run(Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=first} {Argument=second}".into() });
        if let Mode::Run(rs) = &mut s.mode {
            rs.drafts[0] = "one".into();
            rs.drafts[1] = "two".into();
        }
        let button = cell(Layout::new(SIZE,false).row(SIZE[1]-38.),3,2);
        assert_eq!(s.click([button[0] + 1.0, button[1] + 1.0], SIZE), ScreenAction::Send("/say one two".into()));
    }

    #[test]
    fn snapshot_suggestions_filter_and_accept() {
        let mut snapshot = snap();
        snapshot.inventory = vec![("minecraft:stone".into(), 1), ("minecraft:stone".into(), 2), ("minecraft:apple".into(), 1)];
        let mut s = MacrosScreen::new(files(), "world".into(), &snapshot, Some("Steve".into()));
        let m = Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=item} {Argument=player}".into() };
        s.enter_run(m);
        let Mode::Run(rs) = &mut s.mode else { panic!() };
        assert_eq!(rs.options.len(), 2);
        rs.drafts[0] = "apple".into();
        s.load_options();
        let Mode::Run(rs) = &s.mode else { panic!() };
        assert_eq!(rs.options[0].value, "minecraft:apple");
        s.accept_option(0);
        let Mode::Run(rs) = &s.mode else { panic!() };
        assert_eq!(rs.drafts[0], "minecraft:apple");
        assert_eq!(rs.options[0].value, "Steve");
    }

    #[test]
    fn item_registry_suggestions_filter_and_accept() {
        let mut s = screen(files());
        s.set_item_catalog(vec!["minecraft:stone".into(), "mod:apple".into()]);
        s.enter_run(Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=item}".into() });
        let Mode::Run(rs) = &mut s.mode else { panic!() };
        rs.drafts[0] = "apple".into();
        s.load_options();
        let Mode::Run(rs) = &s.mode else { panic!() };
        assert_eq!(rs.options.len(), 1);
        assert_eq!(rs.options[0].value, "mod:apple");
        s.accept_option(0);
        let Mode::Run(rs) = &s.mode else { panic!() };
        assert_eq!(rs.drafts[0], "mod:apple");
    }

    #[test]
    fn typing_filters_item_suggestions_immediately() {
        let mut s = screen(files());
        s.set_item_catalog(vec!["minecraft:stone".into(), "minecraft:apple".into()]);
        s.enter_run(Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=item}".into() });
        for c in "apple".chars() { s.ch(c); }
        let Mode::Run(rs) = &s.mode else { panic!() };
        assert_eq!(rs.options.len(), 1);
        assert_eq!(rs.options[0].value, "minecraft:apple");
        s.key("key.keyboard.space", 2);
        let Mode::Run(rs) =s.mode else { panic!() };
        assert_eq!(rs.drafts[0], "minecraft:apple");
    }

    #[test]
    fn item_membership_requires_complete_catalog() {
        let mut s = screen(files());
        s.set_item_catalog(vec!["minecraft:stone".into()]);
        s.enter_run(Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=item}".into() });
        if let Mode::Run(rs) = &mut s.mode { rs.drafts[0] = "mod:missing".into(); }
        assert_eq!(s.submit_run(), ScreenAction::None);
        let Mode::Run(rs) = &mut s.mode else { panic!() };
        assert_eq!(rs.error.as_deref(), Some("Choose a item from the list"));
        rs.drafts[0] = "minecraft:stone".into();
        assert_eq!(s.submit_run(), ScreenAction::Send("/say minecraft:stone".into()));

        let mut s = screen(files());
        s.enter_run(Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=item}".into() });
        if let Mode::Run(rs) = &mut s.mode { rs.drafts[0] = "mod:unknown".into(); }
        assert_eq!(s.submit_run(), ScreenAction::Send("/say mod:unknown".into()));
    }

    #[test]
    fn registry_and_online_player_suggestions_validate_membership() {
        for (ty, valid) in [("block", "mod:stone"), ("entity", "mod:beast"), ("player", "Alex")] {
            let mut s = screen(files());
            s.set_catalogs(Some(vec!["mod:stone".into()]), Some(vec!["mod:beast".into()]));
            s.set_online_players(Some(vec!["Alex".into()]));
            s.enter_run(Macro { id: "test".into(), name: "test".into(), template: format!("/say {{Argument=value:{ty}}}") });
            let Mode::Run(rs) = &mut s.mode else { panic!() };
            assert_eq!(rs.options[0].value, valid);
            rs.drafts[0] = "missing".into();
            assert_eq!(s.submit_run(), ScreenAction::None);
            let Mode::Run(rs) = &mut s.mode else { panic!() };
            assert_eq!(rs.error.as_deref(), Some(format!("Choose a {ty} from the list").as_str()));
            rs.drafts[0] = valid.into();
            assert_eq!(s.submit_run(), ScreenAction::Send(format!("/say {valid}")));
        }
        let mut s = screen(files());
        s.set_online_players(Some(vec!["Alex".into()]));
        s.enter_run(Macro { id: "test".into(), name: "test".into(), template: "/say {Argument=player}".into() });
        s.set_online_players(Some(Vec::new()));
        let Mode::Run(rs) = &mut s.mode else { panic!() };
        assert!(rs.options.is_empty());
        rs.drafts[0] = "Alex".into();
        assert_eq!(s.submit_run(), ScreenAction::None);
    }

    #[test]
    fn preview_rejects_expansion_over_utf16_limit() {
        let template = format!("{}{{Player}}", "x".repeat(MAX_LEN - 8));
        assert_eq!(preview(&template, &[], &[("Player".into(), "😀😀😀😀😀".into())]),
            Err(format!("Expanded command exceeds {MAX_LEN} characters")));
    }

    #[test]
    fn editor_clipboard_replaces_and_cuts_selection() {
        let mut s = screen(files());
        s.open_edit(None);
        s.paste_edit("One😀");
        s.key("key.keyboard.a", if cfg!(target_os = "macos") { 8 } else { 2 });
        assert_eq!(s.selected_text().as_deref(), Some("One😀"));
        s.cut_selection();
        assert_eq!(s.selected_text().as_deref(), Some(""));
        s.paste_edit("New\nName");
        let Mode::Edit(ed) = &s.mode else { panic!() };
        assert_eq!(ed.name, "NewName");
    }

    #[test]
    fn editor_cursor_selection_unicode_and_completion() {
        let mut s = screen(files());
        s.open_edit(None);
        if let Mode::Edit(ed) = &mut s.mode {
            ed.field = 1;
            ed.template = "a😀b".into();
            ed.cursors[1] = (ed.template.len(), ed.template.len());
        }
        s.key("key.keyboard.left", 0);
        s.key("key.keyboard.left", 1);
        s.ch('X');
        let Mode::Edit(ed) = &s.mode else { panic!() };
        assert_eq!(ed.template, "aXb");
        s.key("key.keyboard.delete", 0);
        let Mode::Edit(ed) = &s.mode else { panic!() };
        assert_eq!(ed.template, "aX");
        s.key("key.keyboard.a", 2);
        s.ch('z');
        let Mode::Edit(ed) = &mut s.mode else { panic!() };
        assert_eq!(ed.template, "z");
        ed.template = "/say {Pos} suffix".into();
        ed.cursors[1] = (9, 9);
        s.key("key.keyboard.space", 2);
        let Mode::Edit(ed) = &s.mode else { panic!() };
        assert_eq!(ed.template, "/say {Position} suffix");
        assert_eq!(ed.positions().0, 15);
    }

    #[test]
    fn editor_completion_accepts_placeholders_and_preserves_prefix() {
        let completion=|text:&str| completions(text).map(|(start,options)|(start,options[0].clone()));
        assert_eq!(completion("/say {Pos"), Some((5, "{Position}".into())));
        assert_eq!(completion("/say {Argument=dest:loc"), Some((5, "{Argument=dest:location}".into())));
        assert_eq!(completion("/say {Clipboard}"), None);
        let f = Box::leak(Box::new(MockFiles::new()));
        let mut s = screen(f);
        s.open_edit(None);
        if let Mode::Edit(ed) = &mut s.mode { ed.field = 1; ed.template = "/say {pos".into(); }
        s.key("key.keyboard.space", 2);
        let Mode::Edit(ed) = &s.mode else { panic!("expected editor") };
        assert_eq!(ed.template, "/say {position}");
    }

    fn files() -> &'static MockFiles {
        Box::leak(Box::new(MockFiles::new()))
    }

    fn snap() -> world::Snapshot {
        world::Snapshot {
            in_world: true,
            position: Some([1.5, 64.0, -3.25]),
            dimension: Some("minecraft:overworld".into()),
            target_block: Some(([10, 65, 10], "stone".into())),
            ..Default::default()
        }
    }

    fn screen(f: &'static MockFiles) -> MacrosScreen {
        MacrosScreen::new(f, "world".into(), &snap(), Some("Steve".into()))
    }

    fn pairs(v: &[(&str, &str)]) -> Vec<(String, String)> {
        v.iter().map(|(a, b)| (a.to_string(), b.to_string())).collect()
    }

    // --- engine ---------------------------------------------------------------

    #[test]
    fn preview_raw_literal_and_invalid_values_match_execution() {
        let values = pairs(&[("m", "{Player}\"\\payload")]);
        for template in ["/cmd '{Argument=m}'", "/cmd {Argument=m:raw}", "/say {Argument=m}"] {
            assert_eq!(preview(template, &values, &[]).unwrap(), expand(template, &values, &[]).unwrap());
        }
        assert!(preview("/cmd {Argument=m}", &values, &[]).is_err());
        for value in ["bad\n/kill", "bad\rtext", "bad\0text"] {
            let values = pairs(&[("m", value)]);
            assert!(preview("/say {Argument=m:raw}", &values, &[]).is_err());
            assert!(expand("/say {Argument=m:raw}", &values, &[]).is_err());
        }
        assert_eq!(preview("/cmd '{Clipboard}'", &[], &pairs(&[("Clipboard", "x'y")])).unwrap(), "/cmd 'x\\'y'");
    }

    #[test]
    fn literal_interpolation_and_raw() {
        let args = pairs(&[("m", "a\"b\\c")]);
        assert_eq!(expand("/cmd \"{Argument=m}\"", &args, &[]).unwrap(), "/cmd \"a\\\"b\\\\c\"");
        assert!(expand("/cmd {Argument=m}", &args, &[]).is_err());
        assert_eq!(expand("/cmd {Argument=m:raw}", &args, &[]).unwrap(), "/cmd a\"b\\c");
        assert_eq!(preview("/cmd \"{Argument=m}\"", &args, &[]).unwrap(), "/cmd \"a\\\"b\\\\c\"");
        assert!(arguments("/cmd \"x\\y{Argument=m}\"").is_err());
    }

    #[test]
    fn number_grammar_and_finiteness() {
        for ok in ["0", "-1.5", "+.5", "1.", "1e3", "-2E-4", "0.0"] {
            assert!(finite_number(ok), "{ok}");
        }
        for bad in ["", ".", "abc", "1e", "1e999", "--1", "1.2.3", "0x10", "1 "] {
            assert!(!finite_number(bad), "{bad}");
        }
    }

    #[test]
    fn expand_text_missing_and_cap() {
        assert_eq!(expand("/say {Argument=message}", &pairs(&[("message", "hi")]), &[]).unwrap(), "/say hi");
        assert_eq!(
            expand("/say {Argument=message}", &[], &[]).unwrap_err(),
            "Missing macro value: message"
        );
        let big = "x".repeat(MAX_LEN);
        assert!(expand("/say {Argument=m}", &pairs(&[("m", &big)]), &[]).unwrap_err().contains("exceeds"));
    }

    #[test]
    fn expand_number_and_location_checks() {
        assert_eq!(expand("/tp {Argument=p:number}", &pairs(&[("p", "1e3")]), &[]).unwrap(), "/tp 1e3");
        assert!(expand("/tp {Argument=p:number}", &pairs(&[("p", "abc")]), &[]).unwrap_err().contains("finite number"));
        let loc = "/tp {Argument=p:location}";
        assert!(expand(loc, &pairs(&[("p", "~ ~1 ~-2")]), &[]).is_ok());
        assert!(expand(loc, &pairs(&[("p", "^ ^ ^1")]), &[]).is_ok());
        assert!(expand(loc, &pairs(&[("p", "1 2")]), &[]).unwrap_err().contains("three finite coordinates"));
        assert!(expand(loc, &pairs(&[("p", "^ 1 2")]), &[]).unwrap_err().contains("cannot be mixed"));
    }

    #[test]
    fn parse_quotes_unknown_and_conflicts() {
        // Quoted braces are literal.
        assert_eq!(expand("/say \"{NotAPlaceholder}\"", &[], &[]).unwrap(), "/say \"{NotAPlaceholder}\"");
        assert!(expand("/say {Unknown}", &[], &[]).unwrap_err().contains("Unknown macro placeholder"));
        assert!(expand("/say {Argument=x:text} {Argument=x:number}", &[], &[]).unwrap_err().contains("Conflicting types"));
        assert!(expand("/say {Argument=x", &[], &[]).unwrap_err().contains("Unclosed argument"));
        assert!(expand("/say {Argument=x:bogus}", &[], &[]).unwrap_err().contains("Unknown macro argument type"));
        // Repeated same-name args prompt once.
        let args = arguments("/say {Argument=m:text} {Argument=m:text}").unwrap();
        assert_eq!(args.len(), 1);
    }

    #[test]
    fn command_validation_rules() {
        assert!(validate_command("hello").is_ok());
        assert!(validate_command("//wand").is_ok());
        assert!(validate_command("/say hi").is_ok());
        assert!(validate_command("").is_err());
        assert!(validate_command("/").is_err());
        assert!(validate_command("/ x").is_err());
    }

    #[test]
    fn preview_keeps_unfilled_placeholders() {
        let t = "/say {Argument=m:text} {Position}";
        assert_eq!(preview(t, &[], &[]).unwrap(), t);
        assert_eq!(preview(t, &pairs(&[("m", "hi")]), &pairs(&[("Position", "1 2 3")])).unwrap(), "/say hi 1 2 3");
        assert_eq!(preview(t, &pairs(&[("m", "")]), &[]).unwrap(), t);
    }

    #[test]
    fn builtin_variables_capture() {
        let w = WorldReads::from_snap(&snap());
        let vars = capture_vars(&w, &Some("Steve".into()), &Some("clip".into()), "/say {Position} {Player} {Dimension} {Look} {Clipboard}").unwrap();
        assert_eq!(lookup(&vars, "Position"), Some("1.50 64.00 -3.25"));
        assert_eq!(lookup(&vars, "Player"), Some("Steve"));
        assert_eq!(lookup(&vars, "Look"), Some("10 65 10"));
        assert_eq!(lookup(&vars, "Clipboard"), Some("clip"));
        // Missing look target fails closed.
        let mut s = snap();
        s.target_block = None;
        let w2 = WorldReads::from_snap(&s);
        assert!(capture_vars(&w2, &None, &None, "/say {Look}").is_err());
    }

    // --- screen ---------------------------------------------------------------

    fn put_macro(f: &'static MockFiles, name: &str, template: &str) -> Macro {
        let mut store = Macros::load(f).unwrap();
        let m = Macro { id: format!("id-{name}"), name: name.into(), template: template.into() };
        store.put(m.clone()).unwrap();
        store.save(f).unwrap();
        m
    }

    #[test]
    fn no_arg_macro_requires_explicit_run_and_guards_repeat() {
        let f = files();
        put_macro(f, "wave", "/say hi");
        let mut s = screen(f);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/say hi".into()));
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
    }

    #[test]
    fn argument_free_macro_runs_immediately_only_when_enabled() {
        let f = files();
        put_macro(f, "wave", "/say hi");
        let mut s = MacrosScreen::new_with_auto_run(f, "world".into(), &snap(), Some("Steve".into()), true);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/say hi".into()));
    }

    #[test]
    fn double_slash_strips_once() {
        let f = files();
        put_macro(f, "wand", "//wand {Argument=m:text:raw}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0); // enter run
        for c in "sel".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/wand sel".into()));
    }

    #[test]
    fn run_preserves_double_slash_whitespace_and_rejects_modified_submit() {
        let f = files();
        put_macro(f, "wand", "//wand  ");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.key("key.keyboard.enter", 3), ScreenAction::None);
        assert_eq!(s.key("key.keyboard.enter", 4), ScreenAction::None);
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Send("/wand  ".into()));
    }

    #[test]
    fn variables_expand_into_send() {
        let f = files();
        put_macro(f, "pos", "/say {Position} {Player}");
        let mut s = screen(f);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/say 1.50 64.00 -3.25 Steve".into()));
    }

    #[test]
    fn missing_variable_errors_then_retry_recaptures() {
        let f = files();
        put_macro(f, "look", "/say {Look}");
        let mut bare = snap();
        bare.target_block = None;
        let mut s = MacrosScreen::new(f, "world".into(), &bare, Some("Steve".into()));
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        // Coordinator feeds a fresh snapshot with a target; explicit retry works.
        s.refresh_world(&snap(), Some("Steve".into()));
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/say 10 65 10".into()));
    }

    #[test]
    fn retry_captures_current_dimension_and_utf16_limits_hold() {
        let f = files();
        put_macro(f, "look", "/say {Look}");
        let mut bare = snap();
        bare.target_block = None;
        bare.dimension = None;
        let mut s = MacrosScreen::new(f, "world".into(), &bare, Some("Steve".into()));
        s.key("key.keyboard.enter", 0);
        s.refresh_world(&snap(), Some("Steve".into()));
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/say 10 65 10".into()));

        s.mode = Mode::List;
        s.query = "a".repeat(255);
        s.ch('😀');
        assert_eq!(s.query.encode_utf16().count(), 255);
    }

    #[test]
    fn arg_flow_next_blank_error_and_submit() {
        let f = files();
        put_macro(f, "two", "/say {Argument=a:text} {Argument=b:number}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0);
        // Blank submit fails on the first arg.
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None); // ctrl+enter
        for c in "hi".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.enter", 0); // next arg
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None); // blank b
        for c in "42".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Send("/say hi 42".into()));
    }

    #[test]
    fn run_back_and_location_edits() {
        let f = files();
        put_macro(f, "two", "/tp {Argument=dest:location} {Argument=other:text}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0);
        s.key("key.keyboard.space", 2);
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert_eq!(rs.index, 1);
        s.key("key.keyboard.escape",0);
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert_eq!(rs.index, 0);
        assert!(rs.loc_dims[0].is_some());
        s.key("key.keyboard.backspace", 0);
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert!(rs.loc_dims[0].is_none());
    }

    #[test]
    fn validation_focus_updates_location_suggestions() {
        let f = files();
        put_macro(f, "two", "/tp {Argument=dest:location} {Argument=other:text}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert_eq!(rs.index, 0);
        assert_eq!(rs.options[0].label, "Looked-at block");
        s.key("key.keyboard.space", 2);
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert_eq!(rs.drafts[0], "10 65 10");
    }

    #[test]
    fn location_search_preserves_selection_when_possible() {
        let f = files();
        let mut locs = Locations::load(f).unwrap();
        for name in ["Base", "Barn"] {
            locs.put(storage::SavedLocation { id: name.into(), name: name.into(), x: 1.0, y: 2.0, z: 3.0, dimension: "minecraft:overworld".into(), scope: "world".into() }).unwrap();
        }
        locs.save(f).unwrap();
        put_macro(f, "tp", "/tp {Argument=dest:location}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0);
        s.key("key.keyboard.down", 0);
        s.ch('B');
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert_eq!(rs.opt_sel, 1);
        assert!(rs.options.len() >= 2);
    }

    #[test]
    fn location_option_dimension_guard() {
        let f = files();
        let mut locs = Locations::load(f).unwrap();
        locs.put(storage::SavedLocation {
            id: "l1".into(),
            name: "Base".into(),
            x: 1.0,
            y: 2.0,
            z: 3.0,
            dimension: "minecraft:the_nether".into(),
            scope: "world".into(),
        })
        .unwrap();
        locs.save(f).unwrap();
        put_macro(f, "tp", "/tp {Argument=dest:location}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0);
        // Options: saved (nether) + looked-at (overworld). Accepting the nether
        // one fails the dimension guard.
        assert_eq!(s.key("key.keyboard.space", 2), ScreenAction::None); // ctrl+space fills option 0
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert!(rs.error.as_deref().unwrap().contains("switch dimensions"));
        // Down + ctrl+space picks the looked-at block (same dimension).
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.space", 2), ScreenAction::None);
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Send("/tp 10 65 10".into()));
    }

    #[test]
    fn world_change_guard() {
        let f = files();
        put_macro(f, "pos", "/say {Argument=a:text} {Position}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0); // enter run; capture_dim = overworld
        for c in "hi".chars() {
            s.ch(c);
        }
        // Dimension changes mid-run: submit must fail closed.
        let mut other = snap();
        other.dimension = Some("minecraft:the_end".into());
        s.refresh_world(&other, Some("Steve".into()));
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        let Mode::Run(rs) = &s.mode else { panic!("run mode") };
        assert_eq!(rs.error.as_deref(), Some("World changed; cancel and start the macro again"));
        assert!(!rs.completed);
    }

    #[test]
    fn editor_save_and_delete_roundtrip() {
        let f = files();
        let mut s = screen(f);
        s.key("key.keyboard.n", 2); // ctrl+n new
        assert!(matches!(s.mode, Mode::Edit(_)));
        for c in "Greeter".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.tab", 0); // template field
        // Default template "/say {Argument=message:text}" is valid.
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Toast("Saved macro Greeter".into()));
        let stored = Macros::load(f).unwrap();
        assert_eq!(stored.records.len(), 1);
        assert_eq!(stored.records[0].name, "Greeter");
        // Delete via list confirm.
        s.key("key.keyboard.d", 3);
        assert!(matches!(s.mode, Mode::Confirm { .. }));
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Toast("Deleted macro Greeter".into()));
        assert!(Macros::load(f).unwrap().records.is_empty());
    }

    #[test]
    fn editor_rejects_bad_template_and_blank_name() {
        let f = files();
        let mut s = screen(f);
        s.key("key.keyboard.n", 2);
        // Blank name.
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        assert!(s.error.is_some());
        for c in "X".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.tab", 0);
        // Break the template: append an unknown placeholder.
        for c in " {Bogus}".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        assert!(s.error.as_deref().unwrap().contains("Unknown macro placeholder"));
        assert!(Macros::load(f).unwrap().records.is_empty());
    }

    #[test]
    fn escape_unwinds_modes() {
        let f = files();
        put_macro(f, "m", "/say {Argument=a:text}");
        let mut s = screen(f);
        s.key("key.keyboard.enter", 0); // run
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None); // back to list
        assert!(matches!(s.mode, Mode::List));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn popup_navigation_and_form_focus() {
        let mut s = screen(files());
        s.key("key.keyboard.n", 2);
        s.key("key.keyboard.tab", 0);
        s.ch('{');
        s.key("key.keyboard.tab", 0);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert!(
            matches!(&s.mode,Mode::Edit(ed) if ed.template=="/say {Argument=message:text}{Argument=message:text}" && ed.popup.is_none())
        );
        s.enter_run(Macro { id: "two".into(), name: "two".into(), template: "/say {Argument=a} {Argument=b}".into() });
        s.click([100., 180.], SIZE);
        s.ch('z');
        assert!(matches!(&s.mode,Mode::Run(rs) if rs.index==1 && rs.drafts[1]=="z"));
        let small = [320., 200.];
        let mut draw = MockDraw::default();
        s.draw(&mut draw, small, [0., 0.], 0);
        assert_eq!(draw.clip_depth, 0);
        assert!(draw.texts.iter().any(|(t, _, _)| t == "z"));
        s.click([160., 165.], small);
        assert!(matches!(s.mode, Mode::List));
    }

    #[test]
    fn list_control_tab_navigates_like_kotlin() {
        let f = files();
        put_macro(f, "One", "/say one");
        put_macro(f, "Two", "/say two");
        let mut s = screen(f);
        assert_eq!(s.selected, 0);
        s.key("key.keyboard.tab", 2);
        assert_eq!(s.selected, 1);
        s.key("key.keyboard.tab", 3);
        assert_eq!(s.selected, 0);
        s.key("key.keyboard.tab", 6);
        assert_eq!(s.selected, 0);
    }

    #[test]
    fn editor_draws_unicode_selection_and_positions_mouse() {
        let mut s = screen(files());
        s.open_edit(None);
        if let Mode::Edit(ed) = &mut s.mode {
            ed.name = "a😀b".into();
            ed.cursors[0] = (5, 1);
        } else { panic!("expected editor"); }
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0., 0.], 0);
        let r = Layout::new(SIZE, false).row(30.);
        assert!(d.fills.contains(&([r[0] + 11., r[1] + 4., 6., 10.], ACCENT)));
        assert!(d.fills.contains(&([r[0] + 17., r[1] + 4., 1., 10.], TEXT)));
        s.click([r[0] + 17., r[1] + 10.], SIZE);
        if let Mode::Edit(ed) = &s.mode { assert_eq!(ed.cursors[0], (5, 5)); } else { panic!("expected editor"); }
    }

    #[test]
    fn editor_drag_selects_unicode_and_release_stops() {
        let mut s = screen(files());
        s.open_edit(None);
        if let Mode::Edit(ed) = &mut s.mode { ed.name = "a😀b".into(); }
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0., 0.], 0);
        let r = Layout::new(SIZE, false).row(30.);
        s.click([r[0] + 11., r[1] + 10.], SIZE);
        s.drag([r[0] + 17., r[1] + 10.], SIZE);
        assert_eq!(s.selected_text(), Some("😀".to_string()));
        s.release();
        s.drag([r[0] + 23., r[1] + 10.], SIZE);
        assert_eq!(s.selected_text(), Some("😀".to_string()));
    }

    #[test]
    fn draw_modes_smoke() {
        let f = files();
        put_macro(f, "m", "/say {Argument=a:text}");
        let mut s = screen(f);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t.contains("• Macros")));
        s.click([125., 75.], SIZE);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Macro name"));
        s.key("key.keyboard.escape", 0);
        s.key("key.keyboard.enter", 0);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t.contains("1/1 · a: text")));
        assert_eq!(d.clip_depth, 0);
    }
}
