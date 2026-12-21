//! Custom command bundles. Wire this module into the coordinator; see the public APIs below.
//! Files use the mod-owned config root: `spotlight/commands/*.json` and
//! `spotlight/commands-disabled.json`. Reload periodically to observe external edits.

use std::collections::BTreeSet;
use mod_api::{ConfigEntryKind, ConfigFileError, ConfigFiles, ConfigPath};
use serde::Deserialize;

const DIR: &str = "spotlight/commands";
const DISABLED: &str = "spotlight/commands-disabled.json";
const DEFAULT: &str = "spotlight/commands/essentialsx.json";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CustomCommand {
    pub name: String,
    pub aliases: Vec<String>,
    pub description: String,
    pub template: String,
    pub permission: u8,
    pub menu_safe: bool,
    pub source: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BundleInfo {
    pub source: String,
    pub name: String,
    pub commands: Vec<CustomCommand>,
    pub enabled: bool,
    pub error: Option<String>,
}

#[derive(Deserialize)]
struct RawBundle {
    name: Option<String>,
    commands: Vec<RawCommand>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawCommand {
    name: String,
    #[serde(default)] aliases: Vec<String>,
    #[serde(default)] description: String,
    template: String,
    #[serde(default)] permission: i64,
    #[serde(default)] menu_safe: bool,
}

pub fn parse_bundle(json: &str, source: &str) -> Result<(String, Vec<CustomCommand>), String> {
    let raw: RawBundle = serde_json::from_str(json).map_err(|e| e.to_string())?;
    let mut seen = BTreeSet::new();
    let mut commands = Vec::new();
    for c in raw.commands {
        let name = c.name.trim().to_owned();
        if name.is_empty() || !name.bytes().all(|b| b.is_ascii_alphanumeric() || b"_:.+-".contains(&b)) {
            return Err(format!("invalid command name '{name}' in {source}"));
        }
        if !seen.insert(name.to_ascii_lowercase()) {
            return Err(format!("duplicate command '{name}' in {source}"));
        }
        if c.template.trim().is_empty() {
            return Err(format!("command '{name}' in {source} has a blank template"));
        }
        commands.push(CustomCommand {
            name, aliases: c.aliases.into_iter().map(|a| a.trim().to_owned()).filter(|a| !a.is_empty()).collect(),
            description: c.description, template: c.template, permission: c.permission.clamp(0, 4) as u8,
            menu_safe: c.menu_safe, source: source.to_owned(),
        });
    }
    Ok((raw.name.filter(|n| !n.trim().is_empty()).unwrap_or_else(|| source.to_owned()), commands))
}

fn path(s: &str) -> Result<ConfigPath, ConfigFileError> { ConfigPath::new(s) }
fn bundle_path(source: &str) -> Result<ConfigPath, ConfigFileError> {
    if !ConfigPath::is_valid_name(source) { return Err(ConfigFileError::InvalidPath); }
    path(&format!("{DIR}/{source}.json"))
}
fn disabled(files: &dyn ConfigFiles) -> Result<BTreeSet<String>, String> {
    match files.read(&path(DISABLED).map_err(|e| e.to_string())?) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(|e| format!("{DISABLED}: {e}")),
        Err(ConfigFileError::NotFound) => Ok(BTreeSet::new()),
        Err(e) => Err(e.to_string()),
    }
}
fn save_disabled(files: &dyn ConfigFiles, set: &BTreeSet<String>) -> Result<(), String> {
    let bytes = serde_json::to_vec(set).map_err(|e| e.to_string())?;
    files.write(&path(DISABLED).map_err(|e| e.to_string())?, &bytes).map_err(|e| e.to_string())
}

/// Creates the default bundle only if absent, then reads all bundles in filename order.
/// Invalid bundle files remain visible with an error. Invalid disabled state is never overwritten.
pub fn reload(files: &dyn ConfigFiles) -> Result<Vec<BundleInfo>, String> {
    let default = path(DEFAULT).map_err(|e| e.to_string())?;
    if files.stat(&default).map_err(|e| e.to_string())?.is_none() {
        files.write(&default, crate::embedded::ESSENTIALSX.as_bytes()).map_err(|e| e.to_string())?;
    }
    let disabled = disabled(files)?;
    let folder = path(DIR).map_err(|e| e.to_string())?;
    let mut bundles = Vec::new();
    let mut cursor: Option<String> = None;
    loop {
        let entries = files.list(&folder, cursor.as_deref(), 1024).map_err(|e| e.to_string())?;
        if entries.is_empty() { break; }
        cursor = entries.last().map(|e| e.name.clone());
        for entry in entries {
            let Some(source) = entry.name.strip_suffix(".json") else { continue };
            if entry.stat.kind != ConfigEntryKind::File { continue; }
            let enabled = !disabled.contains(source);
            let result = bundle_path(source).map_err(|e| e.to_string()).and_then(|p| files.read(&p).map_err(|e| e.to_string()))
                .and_then(|bytes| String::from_utf8(bytes).map_err(|e| e.to_string()))
                .and_then(|text| parse_bundle(&text, source));
            let (name, commands, error) = match result {
                Ok((name, commands)) => (name, commands, None),
                Err(e) => (source.to_owned(), Vec::new(), Some(e)),
            };
            bundles.push(BundleInfo { source: source.to_owned(), name, commands, enabled, error });
        }
    }
    Ok(bundles)
}

pub fn set_enabled(files: &dyn ConfigFiles, source: &str, enabled: bool) -> Result<(), String> {
    bundle_path(source).map_err(|e| e.to_string())?;
    let mut set = disabled(files)?;
    if enabled { set.remove(source); } else { set.insert(source.to_owned()); }
    save_disabled(files, &set)
}

/// Deletes only a checked bundle filename. The default bundle returns on next reload.
pub fn remove(files: &dyn ConfigFiles, source: &str) -> Result<(), String> {
    let p = bundle_path(source).map_err(|e| e.to_string())?;
    let mut set = disabled(files)?;
    match files.delete(&p) { Ok(()) | Err(ConfigFileError::NotFound) => {}, Err(e) => return Err(e.to_string()) }
    if set.remove(source) { save_disabled(files, &set).map_err(|e| format!("Bundle deleted, but disabled state cleanup failed: {e}"))?; }
    Ok(())
}

pub fn find<'a>(bundles: &'a [BundleInfo], name: &str) -> Option<&'a CustomCommand> {
    let name = name.trim();
    if name.is_empty() { return None; }
    bundles.iter().filter(|b| b.enabled).flat_map(|b| &b.commands).find(|c|
        c.name.eq_ignore_ascii_case(name) || c.aliases.iter().any(|a| a.eq_ignore_ascii_case(name)))
}

pub fn needs_args(template: &str) -> bool {
    template.contains("{args}") || arg_ranges(template).next().is_some()
}
fn arg_ranges(s: &str) -> impl Iterator<Item = (usize, usize)> + '_ {
    s.match_indices("{arg").filter_map(move |(start, _)| {
        let rest = &s[start + 4..];
        let digits = rest.bytes().take_while(u8::is_ascii_digit).count();
        (digits > 0 && rest.as_bytes().get(digits) == Some(&b'}')).then_some((start, start + 5 + digits))
    })
}

/// Expand with a snapshot of client state; missing state and missing numbered arguments become empty.
pub fn expand_template(template: &str, args: &str, player: Option<&str>, position: Option<(f64, f64, f64)>, dimension: Option<&str>) -> String {
    let words: Vec<_> = args.split_whitespace().collect();
    fn coord(v: f64) -> String { if v.is_finite() && v.fract() == 0.0 && v >= i64::MIN as f64 && v < -(i64::MIN as f64) { format!("{}", v as i64) } else { format!("{v:.2}") } }
    let (x, y, z) = position.map(|(x,y,z)| (coord(x), coord(y), coord(z))).unwrap_or_default();
    let mut out = String::new();
    let mut rest = template;
    while let Some(start) = rest.find('{') {
        out.push_str(&rest[..start]);
        rest = &rest[start..];
        let Some(end) = rest.find('}') else { break };
        let token = &rest[1..end];
        let value = match token {
            "args" => Some(args.trim()),
            "player" => Some(player.unwrap_or("")),
            "x" => Some(x.as_str()), "y" => Some(y.as_str()), "z" => Some(z.as_str()),
            "dimension" => Some(dimension.unwrap_or("")),
            _ => token.strip_prefix("arg").filter(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit())).map(|n| {
                if n.starts_with('0') { "" } else { n.parse::<usize>().ok().and_then(|n| n.checked_sub(1)).and_then(|n| words.get(n)).copied().unwrap_or("") }
            }),
        };
        if let Some(value) = value { out.extend(value.chars().map(|c| if c == '\n' || c == '\r' { ' ' } else { c })); }
        else { out.push_str(&rest[..=end]); }
        rest = &rest[end + 1..];
    }
    out.push_str(rest);
    out
}

#[derive(Debug, PartialEq, Eq)]
pub enum Action { Slash(String), Chat(String) }
/// Caller must enforce menu/world and permission checks before dispatching these actions.
pub fn actions(expanded: &str) -> Vec<Action> {
    expanded.lines().map(str::trim).filter(|s| !s.is_empty()).map(|s| {
        if s.starts_with('/') { Action::Slash(s.to_owned()) } else { Action::Chat(s.to_owned()) }
    }).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bundles_and_expansion() {
        let (name, commands) = parse_bundle(crate::embedded::ESSENTIALSX, "essentialsx").unwrap();
        assert!(!name.is_empty() && !commands.is_empty());
        assert!(parse_bundle(r#"{"commands":[{"name":"x","template":"/x"},{"name":"X","template":"/x"}]}"#, "t").is_err());
        assert!(bundle_path("../escape").is_err());
        assert!(needs_args("{arg20}"));
        assert_eq!(expand_template("/tp {player} {arg1} {arg2} {x} {dimension}\n hello {args}", "  bob  ", Some("Alex"), Some((1.0, 2.0, 3.0)), Some("minecraft:overworld")), "/tp Alex bob  1 minecraft:overworld\n hello bob");
        assert_eq!(actions(" /foo\n hello \n"), vec![Action::Slash("/foo".into()), Action::Chat("hello".into())]);
        assert_eq!(expand_template("/say {args} {arg1} {player}", "{player}\n/op me", Some("Alex"), None, None), "/say {player} /op me {player} Alex");
        assert_eq!(expand_template("{unknown} {arg0} {arg999999999999999999999999} {", "x", None, None, None), "{unknown}   {");
    }
}
