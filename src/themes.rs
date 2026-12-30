//! Themes — core/Theme.kt + CatppuccinThemes.kt port.
//!
//! Java Properties text format kept: `font=` (blank or `namespace:path`),
//! `colors.<key>=#AARRGGBB` (exactly 8 hex digits, alpha required),
//! `layout.<key>=<int>` within per-key min..max. Unknown keys / invalid values
//! warn and keep the default (parse never throws except malformed properties).
//! Builtins: Spotlight Default + 4 Catppuccin palettes, each keeping the default
//! alpha and replacing RGB (CatppuccinThemes.kt mapping).
//!
//! File-backed library uses the SDK's checked paths and atomic replacement.

use std::collections::BTreeMap;
use mod_api::{ConfigEntryKind, ConfigFileError, ConfigFiles, ConfigPath};

use crate::storage::parse_properties;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum ThemeColor {
    Overlay,
    LocationBackground,
    ScreenBackground,
    PanelBackground,
    ButtonBackground,
    ButtonDisabled,
    RowSelected,
    Separator,
    ButtonHover,
    RowHover,
    Border,
    Accent,
    ButtonTextDisabled,
    RowTextDisabled,
    TextMuted,
    Unavailable,
    Text,
    StatusError,
    Error,
    SelectorHint,
    Favorite,
}

impl ThemeColor {
    pub const ALL: [ThemeColor; 21] = [
        ThemeColor::Overlay,
        ThemeColor::LocationBackground,
        ThemeColor::ScreenBackground,
        ThemeColor::PanelBackground,
        ThemeColor::ButtonBackground,
        ThemeColor::ButtonDisabled,
        ThemeColor::RowSelected,
        ThemeColor::Separator,
        ThemeColor::ButtonHover,
        ThemeColor::RowHover,
        ThemeColor::Border,
        ThemeColor::Accent,
        ThemeColor::ButtonTextDisabled,
        ThemeColor::RowTextDisabled,
        ThemeColor::TextMuted,
        ThemeColor::Unavailable,
        ThemeColor::Text,
        ThemeColor::StatusError,
        ThemeColor::Error,
        ThemeColor::SelectorHint,
        ThemeColor::Favorite,
    ];

    pub fn key(self) -> &'static str {
        match self {
            ThemeColor::Overlay => "overlay",
            ThemeColor::LocationBackground => "locationBackground",
            ThemeColor::ScreenBackground => "screenBackground",
            ThemeColor::PanelBackground => "panelBackground",
            ThemeColor::ButtonBackground => "buttonBackground",
            ThemeColor::ButtonDisabled => "buttonDisabled",
            ThemeColor::RowSelected => "rowSelected",
            ThemeColor::Separator => "separator",
            ThemeColor::ButtonHover => "buttonHover",
            ThemeColor::RowHover => "rowHover",
            ThemeColor::Border => "border",
            ThemeColor::Accent => "accent",
            ThemeColor::ButtonTextDisabled => "buttonTextDisabled",
            ThemeColor::RowTextDisabled => "rowTextDisabled",
            ThemeColor::TextMuted => "textMuted",
            ThemeColor::Unavailable => "unavailable",
            ThemeColor::Text => "text",
            ThemeColor::StatusError => "statusError",
            ThemeColor::Error => "error",
            ThemeColor::SelectorHint => "selectorHint",
            ThemeColor::Favorite => "favorite",
        }
    }

    pub fn default_argb(self) -> u32 {
        match self {
            ThemeColor::Overlay => 0x99060A12,
            ThemeColor::LocationBackground => 0xEE101722,
            ThemeColor::ScreenBackground => 0xF0101722,
            ThemeColor::PanelBackground => 0xFA101722,
            ThemeColor::ButtonBackground => 0xFF161D29,
            ThemeColor::ButtonDisabled => 0xFF19202B,
            ThemeColor::RowSelected => 0xFF22334B,
            ThemeColor::Separator => 0xFF243146,
            ThemeColor::ButtonHover => 0xFF293F5B,
            ThemeColor::RowHover => 0xFF2B3F59,
            ThemeColor::Border => 0xFF415877,
            ThemeColor::Accent => 0xFF81B8FF,
            ThemeColor::ButtonTextDisabled => 0xFF91A0B5,
            ThemeColor::RowTextDisabled => 0xFF999FA9,
            ThemeColor::TextMuted => 0xFF9DADC3,
            ThemeColor::Unavailable => 0xFFE0AA85,
            ThemeColor::Text => 0xFFF2F5FC,
            ThemeColor::StatusError => 0xFFFFA49A,
            ThemeColor::Error => 0xFFFFB4A9,
            ThemeColor::SelectorHint => 0xFFFFC0A0,
            ThemeColor::Favorite => 0xFFFFD27D,
        }
    }

    pub fn from_key(key: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|c| c.key() == key)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum ThemeMetric {
    PaletteWidth,
    MenuWidth,
    EditorWidth,
    SelectorWidth,
    ConfirmWidth,
    LocationWidth,
    PromptWidth,
    RowHeight,
    CompactRowHeight,
    WidgetHeight,
    BorderThickness,
}

impl ThemeMetric {
    pub const ALL: [ThemeMetric; 11] = [
        ThemeMetric::PaletteWidth,
        ThemeMetric::MenuWidth,
        ThemeMetric::EditorWidth,
        ThemeMetric::SelectorWidth,
        ThemeMetric::ConfirmWidth,
        ThemeMetric::LocationWidth,
        ThemeMetric::PromptWidth,
        ThemeMetric::RowHeight,
        ThemeMetric::CompactRowHeight,
        ThemeMetric::WidgetHeight,
        ThemeMetric::BorderThickness,
    ];

    pub fn key(self) -> &'static str {
        match self {
            ThemeMetric::PaletteWidth => "paletteWidth",
            ThemeMetric::MenuWidth => "menuWidth",
            ThemeMetric::EditorWidth => "editorWidth",
            ThemeMetric::SelectorWidth => "selectorWidth",
            ThemeMetric::ConfirmWidth => "confirmWidth",
            ThemeMetric::LocationWidth => "locationWidth",
            ThemeMetric::PromptWidth => "promptWidth",
            ThemeMetric::RowHeight => "rowHeight",
            ThemeMetric::CompactRowHeight => "compactRowHeight",
            ThemeMetric::WidgetHeight => "widgetHeight",
            ThemeMetric::BorderThickness => "borderThickness",
        }
    }

    /// (default, min, max) — Theme.kt ThemeMetric.
    pub fn bounds(self) -> (i32, i32, i32) {
        match self {
            ThemeMetric::PaletteWidth => (560, 160, 4096),
            ThemeMetric::MenuWidth => (360, 160, 4096),
            ThemeMetric::EditorWidth => (620, 160, 4096),
            ThemeMetric::SelectorWidth => (520, 160, 4096),
            ThemeMetric::ConfirmWidth => (420, 160, 4096),
            ThemeMetric::LocationWidth => (360, 160, 4096),
            ThemeMetric::PromptWidth => (440, 160, 4096),
            ThemeMetric::RowHeight => (30, 22, 80),
            ThemeMetric::CompactRowHeight => (24, 22, 80),
            ThemeMetric::WidgetHeight => (20, 16, 40),
            ThemeMetric::BorderThickness => (1, 1, 4),
        }
    }

    pub fn from_key(key: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|m| m.key() == key)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Theme {
    /// None = Minecraft default font; else a resource-pack font id.
    pub font: Option<String>,
    pub colors: BTreeMap<ThemeColor, u32>,
    pub metrics: BTreeMap<ThemeMetric, i32>,
}

impl Default for Theme {
    fn default() -> Self {
        Theme {
            font: None,
            colors: ThemeColor::ALL.into_iter().map(|c| (c, c.default_argb())).collect(),
            metrics: ThemeMetric::ALL.into_iter().map(|m| (m, m.bounds().0)).collect(),
        }
    }
}

impl Theme {
    pub fn argb(&self, color: ThemeColor) -> u32 {
        self.colors.get(&color).copied().unwrap_or(color.default_argb())
    }

    pub fn metric(&self, metric: ThemeMetric) -> i32 {
        let (default, min, max) = metric.bounds();
        self.metrics.get(&metric).copied().unwrap_or(default).clamp(min, max)
    }

    /// Kotlin textShadow(): sRGB relative luminance of panelBackground ≤ 0.179.
    pub fn text_shadow(&self) -> bool {
        let bg = self.argb(ThemeColor::PanelBackground);
        let linear = |shift: u32| {
            let channel = ((bg >> shift) & 0xFF) as f64 / 255.0;
            if channel <= 0.04045 {
                channel / 12.92
            } else {
                ((channel + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0) <= 0.179
    }

    /// Lenient parse: invalid entries warn and keep defaults; malformed
    /// properties fall back to defaults with one warning (Theme.parse).
    pub fn parse(text: &str) -> (Theme, Vec<String>) {
        let entries = match parse_properties(text) {
            Ok(entries) => entries,
            Err(e) => return (Theme::default(), vec![format!("Malformed theme properties: {e}")]),
        };
        let mut theme = Theme::default();
        let mut warnings = Vec::new();
        for (key, value) in entries {
            let value = value.trim();
            if let Some(suffix) = key.strip_prefix("colors.") {
                match ThemeColor::from_key(suffix) {
                    Some(color) => {
                        let hex = value.strip_prefix('#').unwrap_or("");
                        if hex.len() == 8 && hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                            theme.colors.insert(color, u32::from_str_radix(hex, 16).unwrap());
                        } else {
                            warnings.push(format!("{key}: expected #AARRGGBB; using default"));
                        }
                    }
                    None => warnings.push(format!("Unknown theme key: {key}")),
                }
            } else if let Some(suffix) = key.strip_prefix("layout.") {
                match ThemeMetric::from_key(suffix) {
                    Some(metric) => {
                        let (_, min, max) = metric.bounds();
                        match value.parse::<i32>() {
                            Ok(n) if (min..=max).contains(&n) => {
                                theme.metrics.insert(metric, n);
                            }
                            _ => warnings.push(format!("{key}: expected {min}..{max}; using default")),
                        }
                    }
                    None => warnings.push(format!("Unknown theme key: {key}")),
                }
            } else if key == "font" {
                if value.is_empty() {
                    continue;
                }
                if valid_font(value) {
                    theme.font = Some(value.to_string());
                } else {
                    warnings.push("font: expected namespace:path; using Minecraft default".into());
                }
            } else {
                warnings.push(format!("Unknown theme key: {key}"));
            }
        }
        (theme, warnings)
    }

    /// Theme.template()-style serialization: comment header, `font=`, colors as
    /// uppercase 8-hex, layout lines with their range comments. Round-trips
    /// through `parse` with zero warnings.
    pub fn to_properties(&self) -> String {
        let mut out = String::new();
        out.push_str("# Spotlight theme. Reloaded when a new palette opens; no restart needed.\n");
        out.push_str("# Colors require #AARRGGBB (alpha included). Invalid entries use original defaults.\n");
        out.push_str("# Optional resource-pack font identifier; blank uses Minecraft's current default font.\n");
        out.push_str(&format!("font={}\n", self.font.as_deref().unwrap_or("")));
        for color in ThemeColor::ALL {
            out.push_str(&format!("colors.{}=#{:08X}\n", color.key(), self.argb(color)));
        }
        out.push_str("# Layout values are pixels; viewport limits still apply.\n");
        for metric in ThemeMetric::ALL {
            let (_, min, max) = metric.bounds();
            out.push_str(&format!("# {min}..{max}\nlayout.{}={}\n", metric.key(), self.metric(metric)));
        }
        out
    }

    // Draw helpers: tokens straight into the DrawContext (GUI px, ARGB).

    pub fn fill(&self, draw: &mut dyn mod_api::DrawContext, rect: [f32; 4], color: ThemeColor) {
        draw.fill(rect, self.argb(color));
    }

    pub fn text(&self, draw: &mut dyn mod_api::DrawContext, text: &str, at: [f32; 2], color: ThemeColor) {
        draw.text(text, at, self.argb(color), self.text_shadow());
    }
}

/// `[a-z0-9_.-]+:[a-z0-9/._-]+` (Theme.kt L112-116), hand-rolled.
fn valid_font(value: &str) -> bool {
    let Some((ns, path)) = value.split_once(':') else { return false };
    !ns.is_empty()
        && !path.is_empty()
        && ns.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_-.".contains(&b))
        && path.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"/_.-".contains(&b))
}

const MAX_THEME_BYTES: usize = 128 * 1024;
const MAX_THEMES: usize = 128;
const LIBRARY: &str = "spotlight/themes";
const LEGACY: &str = "spotlight-themes";
const SEEDED: &str = "spotlight/.themes-seeded";
const ACTIVE: &str = "spotlight-theme.properties";
const BACKUP: &str = "spotlight-theme.properties.bak";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ThemeEntry {
    pub id: String,
    pub name: String,
    pub builtin: bool,
    pub theme: Theme,
}

pub struct ThemeLibrary<'a> {
    files: &'a dyn ConfigFiles,
}

impl<'a> ThemeLibrary<'a> {
    pub fn new(files: &'a dyn ConfigFiles) -> Self { Self { files } }

    fn path(path: &str) -> Result<ConfigPath, String> {
        ConfigPath::new(path).map_err(|e| e.to_string())
    }

    fn read(&self, path: &str) -> Result<Option<Vec<u8>>, String> {
        match self.files.read(&Self::path(path)?) {
            Ok(bytes) if bytes.len() < MAX_THEME_BYTES => Ok(Some(bytes)),
            Ok(_) => Err(format!("Theme exceeds 128 KiB: {path}")),
            Err(ConfigFileError::NotFound) => Ok(None),
            Err(e) => Err(format!("Cannot read {path}: {e}")),
        }
    }

    fn write(&self, path: &str, bytes: &[u8], create: bool) -> Result<(), String> {
        if bytes.len() >= MAX_THEME_BYTES { return Err("Theme exceeds 128 KiB".into()); }
        if create && self.read(path)?.is_some() { return Err(format!("Theme already exists: {path}")); }
        self.files.write(&Self::path(path)?, bytes).map_err(|e| format!("Cannot write {path}: {e}"))
    }

    fn valid_id(id: &str) -> bool {
        presets().iter().skip(1).any(|p| p.id == id) ||
            (id.len() == 36 && id.bytes().enumerate().all(|(i, b)|
                if [8, 13, 18, 23].contains(&i) { b == b'-' } else { b.is_ascii_digit() || (b'a'..=b'f').contains(&b) }))
    }

    fn custom_path(id: &str) -> Result<String, String> {
        if !Self::valid_id(id) { return Err(format!("Invalid custom theme ID: {id}")); }
        Ok(format!("{LIBRARY}/{id}.properties"))
    }

    fn names(&self, dir: &str) -> Result<Vec<String>, String> {
        let path = Self::path(dir)?;
        let mut names = Vec::new();
        let mut cursor: Option<String> = None;
        loop {
            let page = match self.files.list(&path, cursor.as_deref(), 128) {
                Ok(page) => page,
                Err(ConfigFileError::NotFound) => return Ok(names),
                Err(e) => return Err(format!("Cannot read theme library: {e}")),
            };
            if page.is_empty() { break; }
            for entry in &page {
                if let Some(id) = entry.name.strip_suffix(".properties") {
                    if !Self::valid_id(id) { return Err(format!("Invalid custom theme ID: {id}")); }
                    if entry.stat.kind != ConfigEntryKind::File { return Err(format!("Theme must be a regular file: {}", entry.name)); }
                    names.push(id.to_string());
                    if names.len() > MAX_THEMES { return Err(format!("Theme library exceeds {MAX_THEMES} custom themes")); }
                }
            }
            let last = page.last().unwrap().name.clone();
            if cursor.as_deref().is_some_and(|c| last.as_str() <= c) { return Err("Invalid theme library listing cursor".into()); }
            cursor = Some(last);
        }
        Ok(names)
    }

    fn entry(&self, id: &str, bytes: &[u8]) -> Result<ThemeEntry, String> {
        let text = std::str::from_utf8(bytes).map_err(|e| e.to_string())?;
        let name = text.lines().next().and_then(|l| l.strip_prefix("# name: ")).ok_or("Missing theme name")?;
        if !valid_theme_name(name) { return Err("Invalid theme name".into()); }
        let (theme, warnings) = Theme::parse(text);
        if !warnings.is_empty() { return Err(warnings.join("; ")); }
        Ok(ThemeEntry { id: id.into(), name: name.into(), builtin: false, theme })
    }

    fn prepare(&self) -> Result<(), String> {
        for id in self.names(LEGACY)? {
            let old = format!("{LEGACY}/{id}.properties");
            let bytes = self.read(&old)?.ok_or_else(|| format!("Missing theme: {old}"))?;
            let entry = self.entry(&id, &bytes)?;
            let mut target = Self::custom_path(&id)?;
            let mut migrated = bytes.clone();
            match self.read(&target)? {
                Some(existing) if existing == bytes => continue,
                Some(_) => {
                    target = Self::custom_path(&legacy_collision_id(&id, &bytes))?;
                    let mut units = 0;
                    let name: String = entry.name.chars().take_while(|c| {
                        units += c.len_utf16();
                        units <= 64 - " (legacy)".len()
                    }).collect();
                    let text = std::str::from_utf8(&bytes).map_err(|e| e.to_string())?;
                    migrated = format!("# name: {name} (legacy)\n{}", text.split_once('\n').map_or("", |(_, rest)| rest)).into_bytes();
                    if let Some(existing) = self.read(&target)? {
                        if existing == migrated { continue; }
                        return Err(format!("Legacy migration collision: {target}"));
                    }
                }
                None => {}
            }
            if self.names(LIBRARY)?.len() >= MAX_THEMES { return Err(format!("Theme library is limited to {MAX_THEMES} custom themes")); }
            self.write(&target, &migrated, true)?;
        }
        let version = self.read(SEEDED)?.map(|b| String::from_utf8(b).map(|s| s.trim().to_string()).map_err(|e| e.to_string())).transpose()?;
        if version.as_deref() == Some("2") { return Ok(()); }
        if version.is_some() && version.as_deref() != Some("1") { return Err(format!("Unknown theme preset version: {}", version.unwrap())); }
        let pending: Vec<_> = presets().into_iter().skip(1).filter(|p| version.is_none() || p.id == "bw").collect();
        let mut missing = Vec::new();
        for p in pending {
            let path = Self::custom_path(p.id)?;
            match self.read(&path)? {
                Some(bytes) => { self.entry(p.id, &bytes)?; }
                None => missing.push((path, p)),
            }
        }
        if self.names(LIBRARY)?.len() + missing.len() > MAX_THEMES { return Err(format!("Theme library is limited to {MAX_THEMES} custom themes")); }
        for (path, p) in missing {
            self.write(&path, format!("# name: {}\n{}", p.name, p.theme.to_properties()).as_bytes(), true)?;
        }
        self.write(SEEDED, b"2\n", version.is_none())
    }

    pub fn list(&self) -> Result<Vec<ThemeEntry>, String> {
        self.prepare()?;
        let mut entries = vec![self.load("current")?, self.load("default")?];
        let mut custom = Vec::new();
        for id in self.names(LIBRARY)? {
            let path = Self::custom_path(&id)?;
            let bytes = self.read(&path)?.ok_or_else(|| format!("Missing theme: {path}"))?;
            custom.push(self.entry(&id, &bytes)?);
        }
        custom.sort_by(|a, b| a.name.cmp(&b.name));
        entries.extend(custom);
        Ok(entries)
    }

    pub fn load(&self, id: &str) -> Result<ThemeEntry, String> {
        if id == "default" { return Ok(ThemeEntry { id: id.into(), name: "Spotlight Default".into(), builtin: true, theme: Theme::default() }); }
        if id == "current" {
            let theme = match self.read(ACTIVE)? {
                None => Theme::default(),
                Some(bytes) => {
                    let text = std::str::from_utf8(&bytes).map_err(|e| e.to_string())?;
                    let (theme, warnings) = Theme::parse(text);
                    if !warnings.is_empty() { return Err(warnings.join("; ")); }
                    theme
                }
            };
            return Ok(ThemeEntry { id: id.into(), name: "Current".into(), builtin: false, theme });
        }
        let path = Self::custom_path(id)?;
        self.prepare()?;
        let bytes = self.read(&path)?.ok_or_else(|| format!("Missing theme: {path}"))?;
        self.entry(id, &bytes)
    }

    pub fn save(&self, id: &str, name: &str, theme: &Theme, create: bool) -> Result<ThemeEntry, String> {
        let name = name.trim();
        if !valid_theme_name(name) { return Err("Invalid theme name".into()); }
        let path = Self::custom_path(id)?;
        let text = format!("# name: {name}\n{}", theme.to_properties());
        let entry = self.entry(id, text.as_bytes())?;
        self.prepare()?;
        if create {
            if self.names(LIBRARY)?.len() >= MAX_THEMES { return Err(format!("Theme library is limited to {MAX_THEMES} custom themes")); }
        } else {
            let old = self.read(&path)?.ok_or_else(|| format!("Missing theme: {path}"))?;
            self.entry(id, &old)?;
        }
        self.write(&path, text.as_bytes(), create)?;
        Ok(entry)
    }

    pub fn import(&self, id: &str, name: &str, text: &str) -> Result<ThemeEntry, String> {
        if text.len() >= MAX_THEME_BYTES { return Err("Theme exceeds 128 KiB".into()); }
        let (theme, warnings) = Theme::parse(text);
        if !warnings.is_empty() { return Err(warnings.join("; ")); }
        self.save(id, name, &theme, true)
    }

    pub fn apply(&self, id: &str) -> Result<Theme, String> {
        let theme = self.load(id)?.theme;
        self.apply_theme(&theme)?;
        Ok(theme)
    }

    pub fn apply_theme(&self, theme: &Theme) -> Result<(), String> {
        let text = theme.to_properties();
        let (_, warnings) = Theme::parse(&text);
        if !warnings.is_empty() { return Err(warnings.join("; ")); }
        if let Some(previous) = self.read(ACTIVE)? {
            if self.read(BACKUP)?.is_none() { self.write(BACKUP, &previous, true)?; }
        }
        self.write(ACTIVE, text.as_bytes(), false)
    }

    pub fn remove(&self, id: &str) -> Result<(), String> {
        let path = Self::custom_path(id)?;
        self.read(&path)?.ok_or_else(|| format!("Missing theme: {path}"))?;
        self.files.delete(&Self::path(&path)?).map_err(|e| format!("Cannot remove theme: {e}"))
    }
}

// Java UUID.nameUUIDFromBytes(filename UTF-8 + SHA-256(source)); identity only.
fn legacy_collision_id(id: &str, source: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let mut input = format!("{id}.properties").into_bytes();
    input.extend_from_slice(&Sha256::digest(source));
    let bits = (input.len() as u64 * 8).to_le_bytes();
    input.push(0x80);
    while input.len() % 64 != 56 { input.push(0); }
    input.extend_from_slice(&bits);
    const K: [u32; 64] = [
        0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
        0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
        0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
        0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
        0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
        0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
        0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
        0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391,
    ];
    let mut state = [0x67452301u32, 0xefcdab89, 0x98badcfe, 0x10325476];
    for block in input.chunks_exact(64) {
        let words: [u32; 16] = std::array::from_fn(|i| u32::from_le_bytes(block[i * 4..i * 4 + 4].try_into().unwrap()));
        let [mut a, mut b, mut c, mut d] = state;
        for i in 0..64 {
            let (mix, index) = match i / 16 {
                0 => ((b & c) | (!b & d), i),
                1 => ((d & b) | (!d & c), (5 * i + 1) % 16),
                2 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | !d), (7 * i) % 16),
            };
            let shift = [[7, 12, 17, 22], [5, 9, 14, 20], [4, 11, 16, 23], [6, 10, 15, 21]][i / 16][i % 4];
            let next = b.wrapping_add(a.wrapping_add(mix).wrapping_add(K[i]).wrapping_add(words[index]).rotate_left(shift));
            a = d; d = c; c = b; b = next;
        }
        for (old, value) in state.iter_mut().zip([a, b, c, d]) { *old = old.wrapping_add(value); }
    }
    let mut digest: [u8; 16] = std::array::from_fn(|i| state[i / 4].to_le_bytes()[i % 4]);
    digest[6] = (digest[6] & 0x0f) | 0x30;
    digest[8] = (digest[8] & 0x3f) | 0x80;
    let hex: String = digest.iter().map(|b| format!("{b:02x}")).collect();
    format!("{}-{}-{}-{}-{}", &hex[..8], &hex[8..12], &hex[12..16], &hex[16..20], &hex[20..])
}

pub fn valid_theme_name(name: &str) -> bool {
    let n = name.encode_utf16().count();
    (1..=64).contains(&n) && !name.trim().is_empty() && !name.chars().any(|c| c.is_control() || c == '\u{2028}' || c == '\u{2029}')
}

pub struct Preset {
    pub id: &'static str,
    pub name: &'static str,
    pub theme: Theme,
}

/// Builtins: `default` + the 4 Catppuccin entries (ThemeLibrary.kt L20).
pub fn presets() -> Vec<Preset> {
    vec![
        Preset { id: "default", name: "Spotlight Default", theme: Theme::default() },

        catppuccin("latte", "Latte", 0xeff1f5, 0xe6e9ef, 0xdce0e8, 0x4c4f69, 0x6c6f85, 0xccd0da, 0xbcc0cc, 0xacb0be, 0x1e66f5, 0xd20f39, 0xfe640b, 0xdf8e1d),
        catppuccin("frappe", "Frappé", 0x303446, 0x292c3c, 0x232634, 0xc6d0f5, 0xa5adce, 0x414559, 0x51576d, 0x626880, 0x8caaee, 0xe78284, 0xef9f76, 0xe5c890),
        catppuccin("macchiato", "Macchiato", 0x24273a, 0x1e2030, 0x181926, 0xcad3f5, 0xa5adcb, 0x363a4f, 0x494d64, 0x5b6078, 0x8aadf4, 0xed8796, 0xf5a97f, 0xeed49f),
        catppuccin("mocha", "Mocha", 0x1e1e2e, 0x181825, 0x11111b, 0xcdd6f4, 0xa6adc8, 0x313244, 0x45475a, 0x585b70, 0x89b4fa, 0xf38ba8, 0xfab387, 0xf9e2af),
        black_and_white(),
    ]
}

fn black_and_white() -> Preset {
    use ThemeColor::*;
    let mut theme = Theme::default();
    for color in ThemeColor::ALL {
        let rgb = match color {
            Overlay => 0x000000,
            LocationBackground | ScreenBackground | PanelBackground => 0x141414,
            ButtonBackground => 0x202020,
            ButtonDisabled | RowSelected => 0x333333,
            Separator | ButtonHover | RowHover => 0x484848,
            Border => 0x707070,
            Accent | Text => 0xffffff,
            ButtonTextDisabled | RowTextDisabled | TextMuted => 0xaaaaaa,
            Error | StatusError | Unavailable | SelectorHint => color.default_argb() & 0xffffff,
            Favorite => 0xdddddd,
        };
        theme.colors.insert(color, (color.default_argb() & 0xff000000) | rgb);
    }
    Preset { id: "bw", name: "B&W", theme }
}

#[allow(clippy::too_many_arguments)]
fn catppuccin(
    id: &str,
    name: &str,
    base: u32,
    mantle: u32,
    crust: u32,
    text: u32,
    subtext0: u32,
    surface0: u32,
    surface1: u32,
    surface2: u32,
    blue: u32,
    red: u32,
    peach: u32,
    yellow: u32,
) -> Preset {
    use ThemeColor::*;
    let colors: BTreeMap<ThemeColor, u32> = ThemeColor::ALL
        .into_iter()
        .map(|color| {
            let rgb = match color {
                Overlay => crust,
                LocationBackground | ScreenBackground | PanelBackground => base,
                ButtonBackground => mantle,
                ButtonDisabled | RowSelected => surface0,
                Separator | ButtonHover | RowHover => surface1,
                Border => surface2,
                Accent => blue,
                ButtonTextDisabled | RowTextDisabled | TextMuted => subtext0,
                Text => text,
                Error | StatusError => red,
                Unavailable | SelectorHint => peach,
                Favorite => yellow,
            };
            // Keep each token's default alpha, replace RGB.
            (color, (color.default_argb() & 0xFF00_0000) | rgb)
        })
        .collect();
    let id: &'static str = match id {
        "latte" => "catppuccin-latte",
        "frappe" => "catppuccin-frappe",
        "macchiato" => "catppuccin-macchiato",
        _ => "catppuccin-mocha",
    };
    let name: &'static str = match name {
        "Latte" => "Catppuccin Latte",
        "Frappé" => "Catppuccin Frappé",
        "Macchiato" => "Catppuccin Macchiato",
        _ => "Catppuccin Mocha",
    };
    Preset { id, name, theme: Theme { font: None, colors, metrics: Theme::default().metrics } }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub struct ThemeFiles {
        pub inner: crate::storage::tests::MockFiles,
        pub fail: std::cell::Cell<Option<&'static str>>,
    }

    impl ThemeFiles {
        pub fn new() -> Self {
            Self { inner: crate::storage::tests::MockFiles::new(), fail: Default::default() }
        }
    }

    impl ConfigFiles for ThemeFiles {
        fn read(&self, path: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> { self.inner.read(path) }
        fn write(&self, path: &ConfigPath, bytes: &[u8]) -> Result<(), ConfigFileError> {
            if self.fail.get().is_some_and(|prefix| path.as_str().starts_with(prefix)) {
                return Err(ConfigFileError::Io("Injected write failure".into()));
            }
            self.inner.write(path, bytes)
        }
        fn list(&self, path: &ConfigPath, after: Option<&str>, limit: u32) -> Result<Vec<mod_api::ConfigEntry>, ConfigFileError> {
            let prefix = format!("{}/", path.as_str());
            Ok(self.inner.names().into_iter().filter_map(|path| {
                let name = path.strip_prefix(&prefix)?;
                if name.contains('/') || name <= after.unwrap_or("") { return None; }
                let mut writer = mod_api::wire::Writer::new();
                writer.put_str(name);
                writer.put(&ConfigEntryKind::File);
                writer.put(&(self.inner.get(&path)?.len() as u64));
                writer.put(&0u64);
                mod_api::wire::Reader::decode(writer.bytes()).ok()
            }).take(limit as usize).collect())
        }
        fn stat(&self, path: &ConfigPath) -> Result<Option<mod_api::ConfigStat>, ConfigFileError> { self.inner.stat(path) }
        fn delete(&self, path: &ConfigPath) -> Result<(), ConfigFileError> { self.inner.delete(path) }
    }

    #[test]
    fn legacy_collision_preserves_both_ids_and_rejects_changed_alternate() {
        let files = ThemeFiles::new();
        let id = "00000000-0000-0000-0000-000000000001";
        let source = b"# name: Legacy\ncolors.text=#FF010203\n";
        let alternate = legacy_collision_id(id, source);
        assert_eq!(alternate, "b122301b-30db-3610-8996-006e86541798");
        let old = format!("{LEGACY}/{id}.properties");
        let current = ThemeLibrary::custom_path(id).unwrap();
        let target = ThemeLibrary::custom_path(&alternate).unwrap();
        files.inner.put(&old, source.to_vec());
        files.inner.put(&current, b"# name: Current custom\nfont=\n".to_vec());
        let library = ThemeLibrary::new(&files);
        let first = library.list().unwrap();
        assert_eq!(library.list().unwrap(), first);
        assert_eq!(library.load(&alternate).unwrap().name, "Legacy (legacy)");
        assert_eq!(files.inner.get(&old).unwrap(), source);
        assert_eq!(files.inner.get(&current).unwrap(), b"# name: Current custom\nfont=\n");
        files.inner.put(&target, b"# name: Changed\nfont=\n".to_vec());
        assert!(library.list().is_err());
        assert_eq!(files.inner.get(&target).unwrap(), b"# name: Changed\nfont=\n");
        assert_eq!(files.inner.get(&old).unwrap(), source);
    }

    #[test]
    fn duplicate_names_corruption_and_failed_writes_preserve_files() {
        let files = ThemeFiles::new();
        let library = ThemeLibrary::new(&files);
        let ids = ["00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002"];
        for unsafe_id in ["../escape", "/tmp/theme", "current", "default", "a/b"] {
            assert!(library.import(unsafe_id, "Same", "font=\n").is_err());
        }
        assert!(files.inner.names().is_empty());
        for id in ids { library.import(id, "Same", "font=\n").unwrap(); }
        assert_eq!(library.list().unwrap().iter().filter(|entry| entry.name == "Same").count(), 2);
        let path = ThemeLibrary::custom_path(ids[0]).unwrap();
        let original = files.inner.get(&path).unwrap();
        assert!(library.import(ids[0], "Replacement", "font=\n").is_err());
        assert_eq!(files.inner.get(&path).unwrap(), original);
        files.fail.set(Some("spotlight/themes/"));
        assert!(library.save(ids[0], "Changed", &Theme::default(), false).is_err());
        assert_eq!(files.inner.get(&path).unwrap(), original);
        files.fail.set(None);
        library.save(ids[0], "Changed", &Theme::default(), false).unwrap();
        for corrupt in [vec![0xff], b"# name: Broken\nunknown=value\n".to_vec(), b"font=\n".to_vec()] {
            files.inner.put(&path, corrupt.clone());
            assert!(library.list().is_err());
            assert!(library.save(ids[0], "Overwrite", &Theme::default(), false).is_err());
            assert_eq!(files.inner.get(&path).unwrap(), corrupt);
        }
    }

    #[test]
    fn failed_apply_preserves_active_and_existing_backup() {
        let files = ThemeFiles::new();
        files.inner.put(ACTIVE, b"font=\n".to_vec());
        let library = ThemeLibrary::new(&files);
        files.fail.set(Some(BACKUP));
        assert!(library.apply_theme(&Theme::default()).is_err());
        assert_eq!(files.inner.get(ACTIVE).unwrap(), b"font=\n");
        files.inner.put(BACKUP, b"font=\n".to_vec());
        files.fail.set(Some(ACTIVE));
        assert!(library.apply_theme(&Theme::default()).is_err());
        assert_eq!(files.inner.get(BACKUP).unwrap(), b"font=\n");
        assert_eq!(files.inner.get(ACTIVE).unwrap(), b"font=\n");
        files.fail.set(None);
        library.apply_theme(&Theme::default()).unwrap();
        assert_eq!(files.inner.get(BACKUP).unwrap(), b"font=\n");
    }

    #[test]
    fn library_seeds_once_and_preserves_backup() {
        use crate::storage::tests::MockFiles;
        let files = MockFiles::new();
        let library = ThemeLibrary::new(&files);
        library.list().unwrap();
        assert_eq!(files.get("spotlight/.themes-seeded").unwrap(), b"2\n");
        assert!(files.get("spotlight/themes/bw.properties").is_some());
        files.put("spotlight/themes/bw.properties", b"# name: Custom\nfont=\n".to_vec());
        library.list().unwrap();
        assert_eq!(files.get("spotlight/themes/bw.properties").unwrap(), b"# name: Custom\nfont=\n");
        files.put("spotlight-theme.properties", b"font=\n".to_vec());
        files.put("spotlight-theme.properties.bak", b"original backup".to_vec());
        library.apply("default").unwrap();
        assert_eq!(files.get("spotlight-theme.properties.bak").unwrap(), b"original backup");
        assert!(library.remove("default").is_err());
    }

    #[test]
    fn bw_preserves_alpha_and_status_colors() {
        let theme = presets().into_iter().find(|p| p.id == "bw").unwrap().theme;
        assert_eq!(theme.argb(ThemeColor::PanelBackground), 0xfa141414);
        assert_eq!(theme.argb(ThemeColor::Accent), 0xffffffff);
        assert_eq!(theme.argb(ThemeColor::Error), ThemeColor::Error.default_argb());
        assert!(Theme::parse(&theme.to_properties()).1.is_empty());
    }

    #[test]
    fn defaults_match_kotlin() {
        let theme = Theme::default();
        let expected = [
            (ThemeColor::Overlay, 0x99060A12u32),
            (ThemeColor::LocationBackground, 0xEE101722),
            (ThemeColor::ScreenBackground, 0xF0101722),
            (ThemeColor::PanelBackground, 0xFA101722),
            (ThemeColor::ButtonBackground, 0xFF161D29),
            (ThemeColor::ButtonDisabled, 0xFF19202B),
            (ThemeColor::RowSelected, 0xFF22334B),
            (ThemeColor::Separator, 0xFF243146),
            (ThemeColor::ButtonHover, 0xFF293F5B),
            (ThemeColor::RowHover, 0xFF2B3F59),
            (ThemeColor::Border, 0xFF415877),
            (ThemeColor::Accent, 0xFF81B8FF),
            (ThemeColor::ButtonTextDisabled, 0xFF91A0B5),
            (ThemeColor::RowTextDisabled, 0xFF999FA9),
            (ThemeColor::TextMuted, 0xFF9DADC3),
            (ThemeColor::Unavailable, 0xFFE0AA85),
            (ThemeColor::Text, 0xFFF2F5FC),
            (ThemeColor::StatusError, 0xFFFFA49A),
            (ThemeColor::Error, 0xFFFFB4A9),
            (ThemeColor::SelectorHint, 0xFFFFC0A0),
            (ThemeColor::Favorite, 0xFFFFD27D),
        ];
        assert_eq!(expected.len(), ThemeColor::ALL.len());
        for (color, argb) in expected {
            assert_eq!(theme.argb(color), argb, "{}", color.key());
        }
        assert_eq!(theme.metric(ThemeMetric::PaletteWidth), 560);
        assert_eq!(theme.metric(ThemeMetric::RowHeight), 30);
        assert_eq!(theme.metric(ThemeMetric::BorderThickness), 1);
        assert_eq!(ThemeMetric::ALL.len(), 11);
        assert!(theme.font.is_none());
    }

    #[test]
    fn parse_overrides_warns_and_never_throws() {
        let (theme, warnings) = Theme::parse(
            "font=mypack:ui\ncolors.accent=#FF00FF00\nlayout.rowHeight=40\nlayout.rowHeight=999\ncolors.text=#FFF\nbogus=1\n",
        );
        assert_eq!(theme.font.as_deref(), Some("mypack:ui"));
        assert_eq!(theme.argb(ThemeColor::Accent), 0xFF00FF00);
        // Later duplicate key wins; 999 out of range → warning, default kept.
        assert_eq!(theme.metric(ThemeMetric::RowHeight), 30);
        assert_eq!(theme.argb(ThemeColor::Text), ThemeColor::Text.default_argb());
        assert_eq!(warnings.len(), 3);
        // Malformed properties → defaults + one warning.
        let (theme, warnings) = Theme::parse("bad=\\u00zz\n");
        assert_eq!(theme, Theme::default());
        assert_eq!(warnings.len(), 1);
        // Blank font stays default; bad font warns.
        let (theme, warnings) = Theme::parse("font=\n");
        assert!(theme.font.is_none() && warnings.is_empty());
        let (_, warnings) = Theme::parse("font=Bad:Font\n");
        assert_eq!(warnings.len(), 1);
    }

    #[test]
    fn serialize_parse_roundtrip_zero_warnings() {
        let mut theme = Theme::default();
        theme.font = Some("pack:font".into());
        theme.colors.insert(ThemeColor::Accent, 0x80123456);
        theme.metrics.insert(ThemeMetric::PaletteWidth, 700);
        let text = theme.to_properties();
        let (parsed, warnings) = Theme::parse(&text);
        assert!(warnings.is_empty(), "{warnings:?}");
        assert_eq!(parsed, theme);
        // Default template also round-trips.
        let (parsed, warnings) = Theme::parse(&Theme::default().to_properties());
        assert!(warnings.is_empty());
        assert_eq!(parsed, Theme::default());
    }

    #[test]
    fn catppuccin_keeps_default_alpha_and_maps_rgb() {
        let presets = presets();
        assert_eq!(presets.len(), 6);
        assert_eq!(presets[0].id, "default");
        assert_eq!(presets[0].name, "Spotlight Default");
        let latte = presets.iter().find(|p| p.id == "catppuccin-latte").unwrap();
        assert_eq!(latte.name, "Catppuccin Latte");
        assert_eq!(latte.theme.argb(ThemeColor::Overlay), 0x99dce0e8); // crust, alpha 99
        assert_eq!(latte.theme.argb(ThemeColor::PanelBackground), 0xFAeff1f5); // base, alpha FA
        assert_eq!(latte.theme.argb(ThemeColor::Text), 0xFF4c4f69);
        assert_eq!(latte.theme.argb(ThemeColor::Accent), 0xFF1e66f5);
        assert_eq!(latte.theme.argb(ThemeColor::Favorite), 0xFFdf8e1d);
        assert_eq!(latte.theme.argb(ThemeColor::Error), 0xFFd20f39);
        assert_eq!(latte.theme.argb(ThemeColor::Unavailable), 0xFFfe640b);
        let mocha = presets.iter().find(|p| p.id == "catppuccin-mocha").unwrap();
        assert_eq!(mocha.theme.argb(ThemeColor::Overlay), 0x9911111b);
        assert_eq!(mocha.theme.argb(ThemeColor::Border), 0xFF585b70);
        // Every preset keeps each token's default alpha.
        for preset in &presets {
            for color in ThemeColor::ALL {
                assert_eq!(
                    preset.theme.argb(color) & 0xFF00_0000,
                    color.default_argb() & 0xFF00_0000,
                    "{} {}", preset.id, color.key()
                );
            }
        }
    }

    #[test]
    fn text_shadow_luminance() {
        assert!(Theme::default().text_shadow()); // dark panel
        let mut light = Theme::default();
        light.colors.insert(ThemeColor::PanelBackground, 0xFFFFFFFF);
        assert!(!light.text_shadow());
        // 0.179 boundary: mid grey ~ luminance 0.216 > 0.179 → no shadow.
        let mut mid = Theme::default();
        mid.colors.insert(ThemeColor::PanelBackground, 0xFF808080);
        assert!(!mid.text_shadow());
    }

    #[test]
    fn draw_helpers_use_tokens_and_shadow() {
        struct MockDraw {
            fills: Vec<([f32; 4], u32)>,
            texts: Vec<(String, [f32; 2], u32, bool)>,
        }
        impl mod_api::DrawContext for MockDraw {
            fn fill(&mut self, rect: [f32; 4], argb: u32) {
                self.fills.push((rect, argb));
            }
            fn text(&mut self, text: &str, at: [f32; 2], argb: u32, shadow: bool) {
                self.texts.push((text.to_string(), at, argb, shadow));
            }
        }
        let theme = Theme::default();
        let mut draw = MockDraw { fills: Vec::new(), texts: Vec::new() };
        theme.fill(&mut draw, [1.0, 2.0, 3.0, 4.0], ThemeColor::PanelBackground);
        theme.text(&mut draw, "hi", [5.0, 6.0], ThemeColor::Text);
        assert_eq!(draw.fills, vec![([1.0, 2.0, 3.0, 4.0], 0xFA101722)]);
        assert_eq!(draw.texts, vec![("hi".to_string(), [5.0, 6.0], 0xFFF2F5FC, true)]);
    }
}
