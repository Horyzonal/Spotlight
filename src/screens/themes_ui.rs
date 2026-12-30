//! Theme editor — ui/ThemeEditorScreen.kt port (token list + hex edit + presets).
//!
//! Edits the 21 `colors.*` ARGB tokens, layout metrics and font. Presets load the five builtins
//! (themes::presets). Save writes a library file `spotlight/themes/<id>.properties`
//! with the `# name:` header; Save & Apply also rotates the active
//! `spotlight-theme.properties` through its `.bak` (data-loss guard).
//!

//! Custom ids use a sha256-derived dashed UUID (no host UUID generator).

use mod_api::{ConfigFiles, ConfigPath};
#[cfg(test)]
use mod_api::ConfigFileError;

use crate::storage::sha256_hex;
use crate::themes::{presets, Theme, ThemeColor, ThemeEntry, ThemeLibrary, ThemeMetric, valid_theme_name};

use super::{draw_panel, error_line, list_panel, screen_bg, title, List, Row, ScreenAction, MUTED};

const ACTIVE_FILE: &str = "spotlight-theme.properties";
const BACKUP_FILE: &str = "spotlight-theme.properties.bak";


fn hex_ok(s: &str) -> bool {
    s.len() == 9 && s.starts_with('#') && s[1..].bytes().all(|b| b.is_ascii_hexdigit())
}

fn hsv(rgb: u32) -> [f64; 3] {
    let [r, g, b] = [16, 8, 0].map(|s| ((rgb >> s) & 255) as f64 / 255.0);
    let max = r.max(g).max(b);
    let d = max - r.min(g).min(b);
    let h = if d == 0.0 { 0.0 } else if max == r { 60.0 * ((g - b) / d + 6.0) % 360.0 }
        else if max == g { 60.0 * ((b - r) / d + 2.0) } else { 60.0 * ((r - g) / d + 4.0) };
    [h, if max == 0.0 { 0.0 } else { d / max }, max]
}

fn hsv_rgb([h, s, v]: [f64; 3]) -> u32 {
    let h = h.rem_euclid(360.0) / 60.0;
    let c = v * s;
    let x = c * (1.0 - (h % 2.0 - 1.0).abs());
    let channels = match h as u32 { 0 => [c, x, 0.0], 1 => [x, c, 0.0], 2 => [0.0, c, x], 3 => [0.0, x, c], 4 => [x, 0.0, c], _ => [c, 0.0, x] };
    channels.into_iter().fold(0, |rgb, v0| (rgb << 8) | ((v0 + v - c) * 255.0).round() as u32)
}

/// ThemeLibrary.save name rule: trimmed 1..64, no control / line separators.
fn valid_name(name: &str) -> bool {
    valid_theme_name(name.trim())
}

fn picker_hex_ok(s: &str) -> bool {
    s.len() == 7 && s.starts_with('#') && s[1..].bytes().all(|b| b.is_ascii_hexdigit())
}

fn picker_rgb_ok(rgb: &[String; 3]) -> bool {
    rgb.iter().all(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()) && s.parse::<u8>().is_ok())
}

fn argb_hex(color: u32) -> String {
    format!("#{color:08X}")
}

/// sha256-derived lowercase dashed UUID (matches ThemeLibrary UUID_PATTERN).
fn new_id(name: &str) -> String {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let h = sha256_hex(format!("{name}|{nanos}").as_bytes());
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

pub struct ThemesUiScreen {
    files: &'static dyn ConfigFiles,
    name: String,
    hex: [String; 21],
    metrics: [String; 11],
    font: String,
    list: List,
    layout_tab: bool,
    /// (action index, draft): 0 = name, 1..21 = color token.
    editing: Option<(usize, String)>,
    picker: Option<(usize, u32, usize)>,
    picker_original: u32,
    picker_rgb: [String; 3],
    picker_hsv: [f64; 3],
    picker_hex: String,
    picker_replace: bool,
    picker_drag: Option<usize>,
    select_color: bool,
    saved_id: Option<String>,
    notice: String,
    error: Option<String>,
    library: Option<List>,
    entries: Vec<ThemeEntry>,
    query: String,
    library_selected: String,
    confirm_remove: Option<String>,
    confirm_edit: Option<String>,
    editor_from_library: bool,
    import: Option<List>,
    import_name: String,
    import_text: String,
    import_path: String,
    import_focus: usize,
    import_cursors: [(usize, usize); 3],
    import_hits: std::cell::RefCell<Vec<(usize, [f32; 2], [f32; 4], String, Vec<(usize, f32)>)>>,
    import_paste: Option<(usize, bool)>,
    pub pending_paste: bool,
}

impl ThemesUiScreen {
    pub fn new(files: &'static dyn ConfigFiles, name: String, theme: Theme) -> Self {
        let hex = ThemeColor::ALL.map(|c| argb_hex(theme.argb(c)));
        let mut s = ThemesUiScreen {
            files,
            name,
            hex,
            metrics: ThemeMetric::ALL.map(|m| theme.metric(m).to_string()),
            font: theme.font.clone().unwrap_or_default(),
            list: List::new(Vec::new()),
            layout_tab: false,
            editing: None,
            picker: None,
            picker_original: 0,
            picker_rgb: Default::default(),
            picker_hsv: [0.0; 3],
            picker_hex: String::new(),
            picker_replace: false,
            picker_drag: None,
            select_color: false,
            saved_id: None,
            notice: "Edit #AARRGGBB · click swatch or press P to pick RGB; alpha preserved".into(),
            error: None,
            library: None,
            entries: Vec::new(),
            query: String::new(),
            library_selected: "default".into(),
            confirm_remove: None,
            confirm_edit: None,
            editor_from_library: false,
            import: None,
            import_name: String::new(),
            import_text: String::new(),
            import_path: String::new(),
            import_focus: 0,
            import_cursors: [(0, 0); 3],
            import_hits: std::cell::RefCell::new(Vec::new()),
            import_paste: None,
            pending_paste: false,
        };
        s.rebuild();
        s
    }

    /// Load the active theme for the editor (lenient parse; missing → default).
    pub fn current(files: &'static dyn ConfigFiles) -> (String, Theme) {
        match files.read(&ConfigPath::new(ACTIVE_FILE).unwrap()) {
            Ok(bytes) => {
                let text = String::from_utf8_lossy(&bytes);
                let name = text
                    .lines()
                    .next()
                    .and_then(|l| l.strip_prefix("# name: "))
                    .unwrap_or("Current")
                    .to_string();
                let (theme, _warnings) = Theme::parse(&text);
                (name, theme)
            }
            Err(_) => ("Current".into(), Theme::default()),
        }
    }

    fn rebuild(&mut self) {
        let mut rows = Vec::new();
        let name_label = match &self.editing {
            Some((0, draft)) => format!("Name: {draft}"),
            _ => format!("Name: {}", self.name),
        };
        rows.push(Row::Buttons(vec![name_label]));
        rows.push(Row::Buttons(vec!["Colors · 21 ARGB tokens".into(), "Layout · 11 fields + font".into()]));
        if !self.layout_tab {
        for (i, color) in ThemeColor::ALL.iter().enumerate() {
            let value = match &self.editing {
                Some((a, draft)) if *a == i + 1 => draft.clone(),
                _ => self.hex[i].clone(),
            };
            rows.push(Row::Buttons(vec![format!("{} {value}", color.key())]));
        }
        } else {
        let first = 25 + presets().len();
        for (i, metric) in ThemeMetric::ALL.iter().enumerate() {
            let value = match &self.editing {
                Some((a, draft)) if *a == first + i => draft,
                _ => &self.metrics[i],
            };
            let (_, min, max) = metric.bounds();
            rows.push(Row::Buttons(vec![format!("layout.{} ({min}..{max}): {value}", metric.key())]));
        }
        let font = match &self.editing {
            Some((a, draft)) if *a == first + ThemeMetric::ALL.len() => draft,
            _ => &self.font,
        };
        rows.push(Row::Buttons(vec![format!("Font (namespace:path or blank): {font}")]));
        }
        let preset_names: Vec<String> = presets().iter().map(|p| p.name.to_string()).collect();
        rows.push(Row::Buttons(preset_names));
        rows.push(Row::Buttons(vec!["Library / search".into()]));
        rows.push(Row::Buttons(vec!["Save".into(), "Save & Apply".into(), "Back".into()]));
        rows.push(Row::Label(self.notice.clone()));
        self.list.set_rows(rows);
    }

    fn action(&self, selected: usize) -> usize {
        let fields = if self.layout_tab { ThemeMetric::ALL.len() + 1 } else { ThemeColor::ALL.len() };
        match selected {
            0 => 0,
            1 | 2 => usize::MAX,
            a if a < 3 + fields => if self.layout_tab { 25 + presets().len() + a - 3 } else { a - 2 },
            a if a < 3 + fields + presets().len() => 22 + a - 3 - fields,
            a if a == 3 + fields + presets().len() => 26 + presets().len() + ThemeMetric::ALL.len(),
            a => 22 + a - 4 - fields,
        }
    }

    fn select(&mut self, selected: usize) -> ScreenAction {
        if selected == 1 || selected == 2 {
            if self.editing.is_some() { self.commit_edit(); }
            self.layout_tab = selected == 2;
            self.list.scroll = 0;
            self.list.sel = selected;
            self.rebuild();
            ScreenAction::None
        } else {
            self.activate(self.action(selected))
        }
    }

    /// Build the draft theme through themes::Theme::parse so the format's own
    /// validation (8-hex alpha, metric bounds, font grammar) is the boundary.
    fn validate(&self) -> Result<Theme, String> {
        let draft = |index: usize, value: &str| -> String {
            self.editing.as_ref().filter(|(i, _)| *i == index)
                .map(|(_, text)| text.as_str()).unwrap_or(value).to_owned()
        };
        if !valid_name(&draft(0, &self.name)) {
            return Err("Name: expected 1..64 characters without line breaks or control characters".into());
        }
        let font_draft = draft(25 + presets().len() + ThemeMetric::ALL.len(), &self.font);
        let font = font_draft.trim();
        if font.chars().any(|c| c.is_control() || c == '\u{2028}' || c == '\u{2029}') {
            return Err("Font: expected namespace:path or blank".into());
        }
        let mut text = format!("font={font}\n");
        for (i, color) in ThemeColor::ALL.iter().enumerate() {
            let value = draft(i + 1, &self.hex[i]);
            if !hex_ok(value.trim()) {
                return Err(format!("{}: expected #AARRGGBB", color.key()));
            }
            text.push_str(&format!("colors.{}={}\n", color.key(), value.trim()));
        }
        for (i, metric) in ThemeMetric::ALL.iter().enumerate() {
            let (_, min, max) = metric.bounds();
            let value = draft(25 + presets().len() + i, &self.metrics[i]);
            let value = value.trim().parse::<i32>()
                .ok().filter(|v| (min..=max).contains(v))
                .ok_or_else(|| format!("{}: expected {min}..{max}", metric.key()))?;
            text.push_str(&format!("layout.{}={value}\n", metric.key()));
        }
        let (theme, warnings) = Theme::parse(&text);
        if warnings.is_empty() {
            Ok(theme)
        } else {
            Err(warnings.join("; "))
        }
    }

    fn fail(&mut self, msg: String) -> ScreenAction {
        self.error = Some(msg.clone());
        ScreenAction::Toast(msg)
    }



    fn save(&mut self, apply: bool) -> ScreenAction {
        let theme = match self.validate() {
            Ok(t) => t,
            Err(e) => return self.fail(e),
        };
        let name = self.editing.as_ref().filter(|(i, _)| *i == 0)
            .map(|(_, draft)| draft.as_str()).unwrap_or(&self.name).trim().to_string();
        let id = self.saved_id.clone().unwrap_or_else(|| new_id(&name));
        let library = ThemeLibrary::new(self.files);
        if let Err(e) = library.save(&id, &name, &theme, self.saved_id.is_none()) {
            return self.fail(format!("Cannot save theme: {e}"));
        }
        self.saved_id = Some(id);
        self.name = name.clone();
        self.hex = ThemeColor::ALL.map(|c| argb_hex(theme.argb(c)));
        self.metrics = ThemeMetric::ALL.map(|m| theme.metric(m).to_string());
        self.font = theme.font.clone().unwrap_or_default();
        self.editing = None;
        self.error = None;
        if apply {
            match ThemeLibrary::new(self.files).apply_theme(&theme) {
                Ok(()) => self.notice = format!("Saved and applied {name} · no restart needed"),
                Err(e) => {
                    self.notice = format!("Saved, but apply failed: {e}");
                    self.error = Some(self.notice.clone());
                }
            }
        } else {
            self.notice = format!("Saved {name}");
        }
        self.rebuild();
        ScreenAction::None
    }

    fn load_preset(&mut self, idx: usize) -> ScreenAction {
        let p = presets().into_iter().nth(idx);
        let Some(p) = p else { return ScreenAction::None };
        self.hex = ThemeColor::ALL.map(|c| argb_hex(p.theme.argb(c)));
        self.name = p.name.to_string();
        self.metrics = ThemeMetric::ALL.map(|m| p.theme.metric(m).to_string());
        self.font = p.theme.font.clone().unwrap_or_default();
        self.saved_id = None;
        self.editing = None;
        self.error = None;
        self.notice = format!("Loaded preset {} (unsaved copy)", p.name);
        self.rebuild();
        ScreenAction::None
    }

    fn commit_edit(&mut self) -> ScreenAction {
        let Some((idx, draft)) = self.editing.take() else { return ScreenAction::None };
        if idx == 0 {
            self.name = draft;
        } else if idx <= ThemeColor::ALL.len() {
            self.hex[idx - 1] = draft;
        } else {
            let first = 25 + presets().len();
            if idx < first + ThemeMetric::ALL.len() {
                self.metrics[idx - first] = draft;
            } else {
                self.font = draft;
            }
        }
        self.error = self.validate().err();
        self.notice = "Unsaved changes".into();
        self.rebuild();
        ScreenAction::None
    }

    fn activate(&mut self, action: usize) -> ScreenAction {
        match action {
            a if a == 26 + presets().len() + ThemeMetric::ALL.len() => {
                self.open_library();
                ScreenAction::None
            }
            0 => {
                self.editing = Some((0, self.name.clone()));
                self.rebuild();
                ScreenAction::None
            }
            a if (1..=21).contains(&a) => {
                self.editing = Some((a, self.hex[a - 1].clone()));
                self.select_color = true;
                self.rebuild();
                ScreenAction::None
            }
            a if (22..22 + presets().len()).contains(&a) => self.load_preset(a - 22),
            a if a == 22 + presets().len() => self.save(false),
            a if a == 23 + presets().len() => self.save(true),
            a if a == 24 + presets().len() => self.editor_back(),
            a if (25 + presets().len()..25 + presets().len() + ThemeMetric::ALL.len()).contains(&a) => {
                self.editing = Some((a, self.metrics[a - 25 - presets().len()].clone()));
                self.rebuild();
                ScreenAction::None
            }
            a if a == 25 + presets().len() + ThemeMetric::ALL.len() => {
                self.editing = Some((a, self.font.clone()));
                self.rebuild();
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    fn editor_back(&mut self) -> ScreenAction {
        if self.editor_from_library {
            self.editor_from_library = false;
            self.open_library();
            ScreenAction::None
        } else {
            ScreenAction::Back
        }
    }

    fn open_library(&mut self) {
        if self.editing.is_some() { self.commit_edit(); }
        self.library = Some(List::new(Vec::new()));
        self.reload_library();
    }

    fn reload_library(&mut self) {
        match ThemeLibrary::new(self.files).list() {
            Ok(mut entries) => {
                entries.sort_by_key(|e| if e.id == "default" { 0 } else if e.id == "current" { 1 } else { 2 });
                self.entries = entries;
                self.error = None;
            }
            Err(e) => { self.entries.clear(); self.error = Some(e); }
        }
        self.library_rows();
    }

    fn matches(&self) -> Vec<ThemeEntry> {
        let query = self.query.to_lowercase();
        self.entries.iter().filter(|e| e.name.to_lowercase().contains(&query) || e.id.to_lowercase().contains(&query)).cloned().collect()
    }

    fn library_rows(&mut self) {
        let matches = self.matches();
        if !matches.iter().any(|e| e.id == self.library_selected) {
            self.library_selected = matches.first().map(|e| e.id.clone()).unwrap_or_default();
        }
        let mut rows = vec![Row::Label(format!("Search: {} · {} themes", self.query, matches.len()))];
        if self.confirm_remove.is_some() || self.confirm_edit.is_some() {
            let message = if self.confirm_remove.is_some() { "Remove selected theme? Active appearance stays unchanged." } else { "Replace editor draft with selected theme?" };
            rows.push(Row::Label(message.into()));
            rows.push(Row::Buttons(vec!["Confirm".into(), "Cancel".into()]));
        } else {
            if matches.is_empty() { rows.push(Row::Label("No matching themes".into())); }
            for e in &matches {
                rows.push(Row::Buttons(vec![format!("{}{} · {}", if e.id == self.library_selected { "• " } else { "" }, e.name, e.id)]));
            }
            if let Some(e) = matches.iter().find(|e| e.id == self.library_selected) {
                rows.push(Row::Label(format!("{} · {}", e.name, if e.builtin || e.id == "current" { "Edit saves a copy" } else { "Custom theme" })));
                rows.push(Row::Label("Selected preview · Text / accent / background".into()));
            }
            rows.push(Row::Buttons(vec!["Apply".into(), "Edit".into(), "Remove".into(), "Back".into(), "Import".into()]));
            rows.push(Row::Label(self.notice.clone()));
        }
        if let Some(list) = &mut self.library { list.set_rows(rows); }
    }

    fn library_action(&mut self, action: usize) -> ScreenAction {
        if self.confirm_remove.is_some() || self.confirm_edit.is_some() {
            let remove = self.confirm_remove.take();
            let edit = self.confirm_edit.take();
            if action == 0 {
                if let Some(id) = remove {
                    match ThemeLibrary::new(self.files).remove(&id) {
                        Ok(()) => { self.notice = "Theme removed; active appearance unchanged".into(); self.reload_library(); }
                        Err(e) => self.error = Some(e),
                    }
                } else if let Some(id) = edit {
                    match ThemeLibrary::new(self.files).load(&id) {
                        Ok(e) => {
                            self.name = e.name;
                            self.hex = ThemeColor::ALL.map(|c| argb_hex(e.theme.argb(c)));
                            self.metrics = ThemeMetric::ALL.map(|m| e.theme.metric(m).to_string());
                            self.font = e.theme.font.unwrap_or_default();
                            self.saved_id = if e.builtin || e.id == "current" { None } else { Some(e.id) };
                            self.editing = None;
                            self.error = None;
                            self.notice = "Editing selected theme".into();
                            self.library = None;
                            self.editor_from_library = true;
                            self.rebuild();
                            return ScreenAction::None;
                        }
                        Err(e) => self.error = Some(e),
                    }
                }
            }
            self.library_rows();
            return ScreenAction::None;
        }
        let matches = self.matches();
        if action < matches.len() {
            self.library_selected = matches[action].id.clone();
        } else {
            let selected = matches.iter().find(|e| e.id == self.library_selected);
            match action - matches.len() {
                0 => if let Some(e) = selected {
                    match ThemeLibrary::new(self.files).apply(&e.id) {
                        Ok(_) => { self.error = None; self.notice = format!("Applied {} · no restart needed", e.name); }
                        Err(e) => self.error = Some(e),
                    }
                },
                1 => if let Some(e) = selected { self.confirm_edit = Some(e.id.clone()); },
                2 => if let Some(e) = selected.filter(|e| !e.builtin && e.id != "current") { self.confirm_remove = Some(e.id.clone()); },
                3 => { self.library = None; self.rebuild(); return ScreenAction::None; }
                4 => { self.open_import(); return ScreenAction::None; }
                _ => {}
            }
        }
        self.library_rows();
        ScreenAction::None
    }

    fn open_import(&mut self) {
        self.import_name.clear();
        self.import_text.clear();
        self.import_path.clear();
        self.import_focus = 0;
        self.import_cursors = [(0, 0); 3];
        self.import_paste = None;
        self.pending_paste = false;
        self.error = None;
        self.import = Some(List::new(Vec::new()));
        self.import_rows();
    }

    fn import_validation(&self) -> Result<Theme, String> {
        if !valid_name(&self.import_name) { return Err("Theme name must contain 1..64 characters without controls".into()); }
        if self.import_text.trim().is_empty() { return Err("Enter theme properties".into()); }
        if self.import_text.len() >= 128 * 1024 { return Err("Theme exceeds 128 KiB".into()); }
        let (theme, warnings) = Theme::parse(&self.import_text);
        if !warnings.is_empty() { return Err(warnings.join("; ")); }
        Ok(theme)
    }

    fn import_rows(&mut self) {
        let validation = self.import_validation();
        let status = self.error.clone().or_else(|| validation.as_ref().err().cloned())
            .unwrap_or_else(|| "Ready to import; active theme stays unchanged".into());
        let rows = vec![
            Row::Buttons(vec![format!("{}Name: {}", if self.import_focus == 0 { "• " } else { "" }, self.import_name)]),
            Row::Buttons(vec![format!("{}Properties: {} bytes · Enter: new line", if self.import_focus == 1 { "• " } else { "" }, self.import_text.len())]),
            Row::Label(format!("Last line: {}", self.import_text.lines().last().unwrap_or(""))),
            Row::Buttons(vec!["Paste".into(), "Import".into(), "Cancel".into()]),
            Row::Buttons(vec![format!("{}Config file: {}", if self.import_focus == 2 { "• " } else { "" }, self.import_path)]),
            Row::Buttons(vec!["Load file".into()]),
            Row::Label(status),
            Row::Label("File: spotlight/… .properties in mod config. Load or paste; import saves a copy.".into()),
        ];
        if let Some(list) = &mut self.import { list.set_rows(rows); }
    }

    fn import_field(&self, focus: usize) -> &str {
        match focus { 0 => &self.import_name, 1 => &self.import_text, _ => &self.import_path }
    }

    fn import_selection(&self, focus: usize) -> (usize, usize) {
        let text = self.import_field(focus);
        let (mut a, mut b) = self.import_cursors[focus];
        a = a.min(text.len()); b = b.min(text.len());
        while !text.is_char_boundary(a) { a -= 1; }
        while !text.is_char_boundary(b) { b -= 1; }
        (a.min(b), a.max(b))
    }

    fn import_insert(&mut self, focus: usize, value: &str) -> bool {
        let (a, b) = self.import_selection(focus);
        let limit = [128, 128 * 1024 - 1, 1024][focus];
        let field = match focus { 0 => &mut self.import_name, 1 => &mut self.import_text, _ => &mut self.import_path };
        if field.len() - (b - a) + value.len() > limit || value.chars().any(|c| c == '\0' || (c.is_control() && !(focus == 1 && matches!(c, '\n' | '\r' | '\t')))) { return false; }
        field.replace_range(a..b, value);
        self.import_cursors[focus] = (a + value.len(), a + value.len());
        true
    }

    pub fn paste(&mut self, text: Option<String>) {
        if self.import.is_none() { return; }
        let (focus, replace) = self.import_paste.take().unwrap_or((1, true));
        match text {
            Some(text) => {
                let old = self.import_cursors[focus];
                if replace { self.import_cursors[focus] = (0, self.import_field(focus).len()); }
                if self.import_insert(focus, &text) { self.import_focus = focus; self.error = None; }
                else { self.import_cursors[focus] = old; self.error = Some("Invalid or oversized clipboard".into()); }
            }
            None => self.error = Some("Clipboard unavailable".into()),
        }
        self.import_rows();
    }

    fn load_import_file(&mut self) -> Result<(), String> {
        let path = ConfigPath::new(self.import_path.trim()).map_err(|e| e.to_string())?;
        if !path.as_str().starts_with("spotlight/") || !path.as_str().ends_with(".properties") {
            return Err("Use a .properties file under spotlight/".into());
        }
        let bytes = self.files.read(&path).map_err(|e| format!("Cannot read theme file: {e}"))?;
        if bytes.len() >= 128 * 1024 { return Err("Theme exceeds 128 KiB".into()); }
        let text = String::from_utf8(bytes).map_err(|_| "Theme file must be UTF-8".to_string())?;
        if text.trim().is_empty() { return Err("Enter theme properties".into()); }
        let (_, warnings) = Theme::parse(&text);
        if !warnings.is_empty() { return Err(warnings.join("; ")); }
        if self.import_name.trim().is_empty() {
            let name = text.lines().next().and_then(|line| line.strip_prefix("# name: "))
                .filter(|name| valid_theme_name(name)).ok_or("Missing or invalid theme name")?;
            self.import_name = name.into();
            self.import_cursors[0] = (name.len(), name.len());
        }
        self.import_text = text;
        self.import_cursors[1] = (self.import_text.len(), self.import_text.len());
        self.error = None;
        Ok(())
    }

    fn import_action(&mut self, action: usize) {
        match action {
            0 | 1 => self.import_focus = action,
            2 => { self.import_paste = Some((1, true)); self.pending_paste = true; },
            3 => {
                if let Err(e) = self.import_validation() { self.error = Some(e); }
                else {
                    match ThemeLibrary::new(self.files).import(&new_id(&self.import_name), self.import_name.trim(), &self.import_text) {
                        Ok(entry) => {
                            self.query.clear();
                            self.library_selected = entry.id;
                            self.notice = format!("Imported {} · not applied; select Apply to use it", entry.name);
                            self.import = None;
                            self.reload_library();
                            return;
                        }
                        Err(e) => self.error = Some(e),
                    }
                }
            }
            4 => { self.import = None; self.import_paste = None; self.pending_paste = false; self.error = None; self.library_rows(); return; }
            5 => self.import_focus = 2,
            6 => if let Err(e) = self.load_import_file() { self.error = Some(e); },
            _ => {}
        }
        self.import_rows();
    }

    fn library_key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        if key == "key.keyboard.i" && (modifiers == primary || modifiers == 2) && self.confirm_remove.is_none() && self.confirm_edit.is_none() {
            self.open_import(); return ScreenAction::None;
        }
        if key == "key.keyboard.e" && (modifiers == primary || modifiers == 2) && self.confirm_remove.is_none() && self.confirm_edit.is_none() {
            return self.library_action(self.matches().len() + 1);
        }
        if matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter") && modifiers == 0
            && self.confirm_remove.is_none() && self.confirm_edit.is_none()
            && self.library.as_ref().is_some_and(|list| list.sel < self.matches().len()) {
            return self.library_action(self.matches().len());
        }
        if key == "key.keyboard.escape" {
            if self.confirm_remove.take().is_some() || self.confirm_edit.take().is_some() { self.library_rows(); }
            else { self.library = None; self.rebuild(); }
            return ScreenAction::None;
        }
        if key == "key.keyboard.backspace" && self.confirm_remove.is_none() && self.confirm_edit.is_none() {
            self.query.pop();
            if let Some(list) = &mut self.library { list.scroll = 0; list.sel = 0; }
            self.library_rows(); return ScreenAction::None;
        }
        if modifiers == 0 {
            if let Some(action) = self.library.as_mut().and_then(|list| list.key(key)) { return self.library_action(action); }
            if self.confirm_remove.is_none() && self.confirm_edit.is_none() {
                let index = self.library.as_ref().unwrap().sel;
                if let Some(entry) = self.matches().get(index) { self.library_selected = entry.id.clone(); self.library_rows(); }
            }
        }
        ScreenAction::None
    }

    fn open_picker(&mut self, index: usize) {
        self.picker_drag = None;
        let value = self.editing.as_ref().filter(|(a, _)| *a == index + 1)
            .map(|(_, draft)| draft.as_str()).unwrap_or(&self.hex[index]).trim();
        if hex_ok(value) {
            let color = u32::from_str_radix(&value[1..], 16).unwrap();
            self.picker = Some((index, color, 0));
            self.picker_original = color;
            self.picker_hsv = hsv(color);
            self.picker_rgb = [16, 8, 0].map(|shift| ((color >> shift) & 255).to_string());
            self.picker_hex = format!("#{:06X}", color & 0xFFFFFF);
            self.picker_replace = true;
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if self.import.is_some() {
            let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
            let focus = self.import_focus;
            match key {
                "key.keyboard.escape" => self.import_action(4),
                "key.keyboard.v" if modifiers == primary => { self.import_paste = Some((focus, false)); self.pending_paste = true; },
                "key.keyboard.a" if modifiers == primary => self.import_cursors[focus] = (self.import_field(focus).len(), 0),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers == primary => self.import_action(3),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers == 0 && focus == 1 && self.import.as_ref().is_some_and(|list| list.sel == 1) => { self.import_insert(focus, "\n"); self.error = None; self.import_rows(); },
                "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end" if modifiers == 0 || modifiers == 1 || modifiers == primary || modifiers == (primary | 1) => {
                    let (a, b) = self.import_selection(focus);
                    let text = self.import_field(focus);
                    let cursor = self.import_cursors[focus].0.clamp(a, b);
                    let next = match key {
                        "key.keyboard.left" if a != b && modifiers & 1 == 0 => a,
                        "key.keyboard.right" if a != b && modifiers & 1 == 0 => b,
                        "key.keyboard.left" => text[..cursor].char_indices().last().map_or(0, |(i, _)| i),
                        "key.keyboard.right" => cursor + text[cursor..].chars().next().map_or(0, char::len_utf8),
                        "key.keyboard.home" => if modifiers & primary != 0 { 0 } else { text[..cursor].rfind('\n').map_or(0, |i| i + 1) },
                        _ => if modifiers & primary != 0 { text.len() } else { text[cursor..].find('\n').map_or(text.len(), |i| cursor + i) },
                    };
                    self.import_cursors[focus] = (next, if modifiers & 1 != 0 { self.import_cursors[focus].1 } else { next });
                    self.import_rows();
                }
                "key.keyboard.backspace" | "key.keyboard.delete" if modifiers == 0 => {
                    let (a, b) = self.import_selection(focus);
                    if a == b {
                        let text = self.import_field(focus);
                        let other = if key.ends_with(".backspace") { text[..a].char_indices().last().map_or(0, |(i, _)| i) } else { a + text[a..].chars().next().map_or(0, char::len_utf8) };
                        self.import_cursors[focus] = (a, other);
                    }
                    self.import_insert(focus, ""); self.error = None; self.import_rows();
                }
                _ if modifiers == 0 => {
                    if let Some(action) = self.import.as_mut().and_then(|list| list.key(key)) { self.import_action(action); }
                    else if let Some(selected) = self.import.as_ref().map(|list| list.sel) {
                        match selected { 0 | 1 => self.import_focus = selected, 5 => self.import_focus = 2, _ => {} }
                        self.import_rows();
                    }
                }
                _ => {}
            }
            return ScreenAction::None;
        }
        if self.library.is_some() { return self.library_key(key, modifiers); }
        if let Some((index, color, channel)) = &mut self.picker {
            match key {
                "key.keyboard.escape" => { self.picker = None; self.picker_drag = None; },
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                    if !picker_hex_ok(&self.picker_hex) || !picker_rgb_ok(&self.picker_rgb) { return ScreenAction::None; }
                    let (index, color) = (*index, *color);
                    self.hex[index] = argb_hex(color);
                    self.editing = None;
                    self.picker = None;
                    self.picker_drag = None;
                    self.error = self.validate().err();
                    self.notice = "Unsaved changes".into();
                    self.rebuild();
                }
                "key.keyboard.tab" | "key.keyboard.down" | "key.keyboard.up" if *channel < 4 || key == "key.keyboard.tab" => {
                    *channel = (*channel + if key == "key.keyboard.up" || (key == "key.keyboard.tab" && modifiers & 1 != 0) { 5 } else { 1 }) % 6;
                    self.picker_replace = true;
                }
                "key.keyboard.backspace" if *channel < 4 => {
                    let draft = if *channel == 3 { &mut self.picker_hex } else { &mut self.picker_rgb[*channel] };
                    if self.picker_replace { draft.clear(); } else { draft.pop(); }
                    self.picker_replace = false;
                    if *channel == 3 && picker_hex_ok(&self.picker_hex) {
                        *color = (*color & 0xFF000000) | u32::from_str_radix(&self.picker_hex[1..], 16).unwrap();
                        self.picker_hsv = hsv(*color);
                        if picker_rgb_ok(&self.picker_rgb) {
                            self.picker_rgb = [16, 8, 0].map(|shift| ((*color >> shift) & 255).to_string());
                        }
                    } else if *channel != 3 && picker_rgb_ok(&self.picker_rgb) {
                        let rgb = self.picker_rgb.iter().fold(0u32, |value, s| (value << 8) | s.parse::<u8>().unwrap() as u32);
                        *color = (*color & 0xFF000000) | rgb;
                        self.picker_hsv = hsv(*color);
                        if picker_hex_ok(&self.picker_hex) { self.picker_hex = format!("#{rgb:06X}"); }
                    }
                }
                "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.up" | "key.keyboard.down" if *channel >= 4 => {
                    if !picker_hex_ok(&self.picker_hex) || !picker_rgb_ok(&self.picker_rgb) { return ScreenAction::None; }
                    let direction = if key == "key.keyboard.right" || key == "key.keyboard.up" { 1.0 } else { -1.0 };
                    if *channel == 5 {
                        let step = if modifiers & 1 != 0 { 10.0 } else { 1.0 };
                        self.picker_hsv[0] = (self.picker_hsv[0] + direction * step).clamp(0.0, 360.0);
                    } else {
                        let axis = if key == "key.keyboard.left" || key == "key.keyboard.right" { 1 } else { 2 };
                        let step = if modifiers & 1 != 0 { 0.1 } else { 0.01 };
                        self.picker_hsv[axis] = (self.picker_hsv[axis] + direction * step).clamp(0.0, 1.0);
                    }
                    *color = (*color & 0xFF000000) | hsv_rgb(self.picker_hsv);
                    self.picker_rgb = [16, 8, 0].map(|shift| ((*color >> shift) & 255).to_string());
                    self.picker_hex = format!("#{:06X}", *color & 0xFFFFFF);
                }
                "key.keyboard.left" | "key.keyboard.right" => {
                    if *channel == 3 || !picker_hex_ok(&self.picker_hex) || !picker_rgb_ok(&self.picker_rgb) { return ScreenAction::None; }
                    let shift = 16 - *channel * 8;
                    let value = ((*color >> shift) & 255) as i32;
                    let step = if modifiers & 1 != 0 { 16 } else { 1 };
                    let value = (value + if key == "key.keyboard.right" { step } else { -step }).clamp(0, 255) as u32;
                    *color = (*color & !(255 << shift)) | (value << shift);
                    self.picker_hsv = hsv(*color);
                    self.picker_rgb[*channel] = value.to_string();
                    self.picker_hex = format!("#{:06X}", *color & 0xFFFFFF);
                    self.picker_replace = true;
                }
                _ => {}
            }
            return ScreenAction::None;
        }
        if key == "key.keyboard.p" && modifiers == 0 {
            let action = self.editing.as_ref().map(|(a, _)| *a).unwrap_or_else(|| self.action(self.list.sel));
            if (1..=ThemeColor::ALL.len()).contains(&action) {
                self.open_picker(action - 1);
                return ScreenAction::None;
            }
        }
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        let ctrl = modifiers & (primary | 2) != 0;
        let shift = modifiers & 1 != 0;
        match key {
            "key.keyboard.escape" => {
                if self.editing.is_some() {
                    self.editing = None;
                    self.error = self.validate().err();
                    self.rebuild();
                    ScreenAction::None
                } else {
                    self.editor_back()
                }
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl && modifiers & 4 == 0 => {
                if self.editing.is_some() { self.commit_edit(); }
                self.save(shift)
            }
            "key.keyboard.up" | "key.keyboard.down" if self.editing.is_some() && modifiers & 4 == 0 => {
                let idx = self.editing.as_ref().unwrap().0;
                let first = 25 + presets().len();
                let last = first + ThemeMetric::ALL.len();
                let next = if (1..=ThemeColor::ALL.len()).contains(&idx) {
                    if key == "key.keyboard.up" { idx.saturating_sub(1).max(1) }
                    else { (idx + 1).min(ThemeColor::ALL.len()) }
                } else if (first..=last).contains(&idx) {
                    if key == "key.keyboard.up" { idx.saturating_sub(1).max(first) }
                    else { (idx + 1).min(last) }
                } else {
                    return ScreenAction::None;
                };
                self.commit_edit();
                self.list.sel = if self.layout_tab { 3 + next - first } else { next + 2 };
                self.list.ensure_visible(super::KEY_CAP);
                self.activate(next)
            }
            "key.keyboard.tab" | "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.page.up"
            | "key.keyboard.page.down" | "key.keyboard.home" | "key.keyboard.end"
                if self.editing.is_none() =>
            {
                if key == "key.keyboard.tab" {
                    let n = self.list.actions();
                    self.list.sel = if shift {
                        (self.list.sel + n - 1) % n.max(1)
                    } else {
                        (self.list.sel + 1) % n.max(1)
                    };
                    self.list.ensure_visible(super::KEY_CAP);
                } else {
                    let _ = self.list.key(key);
                }
                ScreenAction::None
            }
            "key.keyboard.space" if self.editing.is_some() => ScreenAction::None,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers & 4 != 0 => ScreenAction::None,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => {
                if let Some((idx, draft)) = &self.editing {
                    if *idx > 0 && *idx <= ThemeColor::ALL.len() && !hex_ok(draft.trim()) {
                        self.error = self.validate().err();
                        return ScreenAction::None;
                    }
                    self.commit_edit()
                } else {
                    self.select(self.list.sel)
                }
            }
            "key.keyboard.backspace" => {
                let mut changed = false;
                if let Some((_, draft)) = &mut self.editing {
                    if self.select_color { draft.clear(); } else { draft.pop(); }
                    self.select_color = false;
                    changed = true;
                }
                if changed {
                    self.error = self.validate().err();
                    self.notice = "Unsaved changes".into();
                    self.rebuild();
                }
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        if self.import.is_some() {
            if !c.is_control() {
                self.import_insert(self.import_focus, c.encode_utf8(&mut [0; 4]));
                self.error = None; self.import_rows();
            }
            return;
        }
        if self.library.is_some() {
            if self.confirm_remove.is_none() && self.confirm_edit.is_none() && !c.is_control() && self.query.len() + c.len_utf8() <= 256 {
                self.query.push(c);
                if let Some(list) = &mut self.library { list.scroll = 0; list.sel = 0; }
                self.library_rows();
            }
            return;
        }
        if let Some((_, color, channel)) = &mut self.picker {
            if *channel >= 4 { return; }
            if *channel == 3 {
                if !c.is_control() {
                    if self.picker_replace { self.picker_hex.clear(); }
                    self.picker_replace = false;
                    if self.picker_hex.len() + c.len_utf8() <= 64 { self.picker_hex.push(c); }
                    if picker_hex_ok(&self.picker_hex) {
                        *color = (*color & 0xFF000000) | u32::from_str_radix(&self.picker_hex[1..], 16).unwrap();
                        self.picker_hsv = hsv(*color);
                        if picker_rgb_ok(&self.picker_rgb) {
                            self.picker_rgb = [16, 8, 0].map(|shift| ((*color >> shift) & 255).to_string());
                        }
                    }
                }
                return;
            }
            if c.is_ascii_digit() {
                let draft = &mut self.picker_rgb[*channel];
                if self.picker_replace { draft.clear(); }
                self.picker_replace = false;
                if draft.len() < 64 { draft.push(c); }
                if picker_rgb_ok(&self.picker_rgb) {
                    let rgb = self.picker_rgb.iter().fold(0u32, |value, s| (value << 8) | s.parse::<u8>().unwrap() as u32);
                    *color = (*color & 0xFF000000) | rgb;
                    self.picker_hsv = hsv(*color);
                    if picker_hex_ok(&self.picker_hex) { self.picker_hex = format!("#{rgb:06X}"); }
                }
            }
            return;
        }
        if c.is_control() { return; }
        let mut changed = false;
        if let Some((idx, draft)) = &mut self.editing {
            if *idx == 0 {
                if draft.encode_utf16().count() < 128 {
                    draft.push(c);
                    changed = true;
                }
            } else if *idx <= ThemeColor::ALL.len() {
                if !c.is_control() && (self.select_color || draft.encode_utf16().count() + c.len_utf16() <= 256) {
                    if self.select_color { draft.clear(); }
                    self.select_color = false;
                    draft.push(c);
                    changed = true;
                }
            } else if draft.len() + c.len_utf8() <= 256 {
                draft.push(c);
                changed = true;
            }
        }
        if changed {
            self.error = self.validate().err();
            self.notice = "Unsaved changes".into();
            self.rebuild();
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if let Some(list) = &mut self.import {
            let panel = list_panel(size, list, 620.0);
            let action = list.click(mouse, panel);
            let hit = self.import_hits.borrow().iter().find(|(focus, drawn_size, rect, text, _)| {
                *drawn_size == size && super::in_rect(mouse, *rect) && text == match *focus { 0 => &self.import_name, 1 => &self.import_text, _ => &self.import_path }
            }).and_then(|(focus, _, _, _, hits)| hits.iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())).map(|hit| (*focus, hit.0)));
            if let Some(action) = action { self.import_action(action); }
            if let Some((focus, cursor)) = hit {
                self.import_focus = focus;
                self.import_cursors[focus] = (cursor, cursor);
                self.import_rows();
            }
            return ScreenAction::None;
        }
        if let Some(list) = &mut self.library {
            let panel = list_panel(size, list, 620.0);
            if let Some(action) = list.click(mouse, panel) { return self.library_action(action); }
            return ScreenAction::None;
        }
        if let Some((_, _, channel)) = &mut self.picker {
            let panel = super::panel_rect(size, 360.0, 200.0);
            let sv = [panel[0] + 8.0, panel[1] + 36.0, 90.0, 90.0];
            let hue = [panel[0] + 104.0, panel[1] + 36.0, 14.0, 90.0];
            if super::in_rect(mouse, sv) || super::in_rect(mouse, hue) {
                *channel = if super::in_rect(mouse, sv) { 4 } else { 5 };
                if picker_hex_ok(&self.picker_hex) && picker_rgb_ok(&self.picker_rgb) {
                    self.picker_drag = Some(*channel);
                    self.drag(mouse, size);
                }
                return ScreenAction::None;
            }
            let apply = [panel[0] + 8.0, panel[1] + 157.0, (panel[2] - 24.0) / 2.0, 20.0];
            let cancel = [panel[0] + 16.0 + apply[2], apply[1], apply[2], apply[3]];
            if super::in_rect(mouse, apply) { return self.key("key.keyboard.enter", 0); }
            if super::in_rect(mouse, cancel) { return self.key("key.keyboard.escape", 0); }
            if super::in_rect(mouse, [panel[0] + 38.0, panel[1] + 137.0, panel[2] - 46.0, 18.0]) {
                *channel = 3;
                self.picker_replace = true;
                return ScreenAction::None;
            }
            for i in 0..3 {
                let r = [panel[0] + 165.0, panel[1] + 45.0 + i as f32 * 28.0, (panel[2] - 185.0).max(1.0), 18.0];
                if super::in_rect(mouse, r) {
                    if !picker_hex_ok(&self.picker_hex) || !picker_rgb_ok(&self.picker_rgb) { *channel = i; self.picker_replace = true; return ScreenAction::None; }
                    *channel = i;
                    self.picker_replace = true;
                    self.picker_drag = Some(i);
                    self.drag(mouse, size);
                    return ScreenAction::None;
                }
            }
            return ScreenAction::None;
        }
        let panel = list_panel(size, &self.list, 680.0);
        let (start, end) = self.list.view(panel);
        let mut y = panel[1] + super::CONTENT_TOP;
        for row in start..end {
            if !self.layout_tab && (2..2 + ThemeColor::ALL.len()).contains(&row)
                && super::in_rect(mouse, [panel[0] + panel[2] - 28.0, y, 24.0, 20.0])
            {
                if self.editing.as_ref().is_some_and(|(idx, _)| *idx != row - 1) { self.commit_edit(); }
                self.list.sel = row + 1;
                self.open_picker(row - 2);
                return ScreenAction::None;
            }
            y += self.list.rows[row].height();
        }
        match self.list.click(mouse, panel) {
            Some(a) => {
                if self.editing.is_some() {
                    self.commit_edit();
                }
                self.select(a)
            }
            None => ScreenAction::None,
        }
    }

    /// Forward pointer movement while the primary button is held. Returns whether a surface captured it.
    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) -> bool {
        let Some(surface) = self.picker_drag else { return false; };
        let Some((_, color, _)) = &mut self.picker else { self.picker_drag = None; return false; };
        if !mouse.iter().chain(size.iter()).all(|v| v.is_finite())
            || !picker_hex_ok(&self.picker_hex) || !picker_rgb_ok(&self.picker_rgb) { return true; }
        let panel = super::panel_rect(size, 360.0, 200.0);
        if surface < 3 {
            let width = (panel[2] - 185.0).max(1.0);
            let value = (((mouse[0] - panel[0] - 165.0) / width) * 255.0).round().clamp(0.0, 255.0) as u32;
            let shift = 16 - surface * 8;
            *color = (*color & !(255 << shift)) | (value << shift);
            self.picker_hsv = hsv(*color);
            self.picker_rgb[surface] = value.to_string();
            self.picker_hex = format!("#{:06X}", *color & 0xFFFFFF);
            return true;
        }
        let vertical = ((mouse[1] - panel[1] - 36.0) / 89.0).clamp(0.0, 1.0) as f64;
        if surface == 4 {
            self.picker_hsv[1] = ((mouse[0] - panel[0] - 8.0) / 89.0).clamp(0.0, 1.0) as f64;
            self.picker_hsv[2] = 1.0 - vertical;
        } else {
            self.picker_hsv[0] = vertical * 360.0;
        }
        *color = (*color & 0xFF000000) | hsv_rgb(self.picker_hsv);
        self.picker_rgb = [16, 8, 0].map(|shift| ((*color >> shift) & 255).to_string());
        self.picker_hex = format!("#{:06X}", *color & 0xFFFFFF);
        true
    }

    /// Forward primary-button release, including releases outside the picker.
    pub fn release(&mut self) -> bool { self.picker_drag.take().is_some() }

    pub fn scroll(&mut self, delta: f64) {
        if let Some(list) = &mut self.import { list.scroll(delta); return; }
        if let Some(list) = &mut self.library {
            list.scroll(delta);
            let selected = list.sel;
            if let Some(entry) = self.matches().get(selected) { self.library_selected = entry.id.clone(); self.library_rows(); }
            return;
        }
        if self.picker.is_none() {
            self.list.scroll(delta);
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        if let Some(list) = &self.import {
            let panel = list_panel(size, list, 620.0);
            draw_panel(d, panel);
            title(d, panel, "Import theme · Ctrl+Enter import · Esc cancel");
            list.draw(d, panel, mouse);
            let mut hits = self.import_hits.borrow_mut();
            hits.clear();
            let (start, end) = list.view(panel);
            let mut y = panel[1] + super::CONTENT_TOP;
            for row in start..end {
                if let Some(focus) = match row { 0 => Some(0), 1 => Some(1), 4 => Some(2), _ => None } {
                    let rect = [panel[0] + 4.0, y, panel[2] - 8.0, list.rows[row].height() - 4.0];
                    let text = self.import_field(focus);
                    let (a, b) = self.import_selection(focus);
                    let cursor = self.import_cursors[focus].0.clamp(a, b);
                    let line_start = text[..cursor].rfind('\n').map_or(0, |i| i + 1);
                    let line_end = text[cursor..].find('\n').map_or(text.len(), |i| cursor + i);
                    let label = ["Name: ", "Properties: ", "Config file: "][focus];
                    let x = rect[0] + 5.0 + d.text_width(label);
                    let width = (rect[0] + rect[2] - 5.0 - x).max(0.0);
                    let mut first = line_start;
                    while first < cursor && d.text_width(&text[first..cursor]) > width {
                        first += text[first..].chars().next().unwrap().len_utf8();
                    }
                    let mut last = first;
                    for (i, c) in text[first..line_end].char_indices() {
                        let next = first + i + c.len_utf8();
                        if d.text_width(&text[first..next]) > width { break; }
                        last = next;
                    }
                    d.fill(rect, super::BTN);
                    d.text(label, [rect[0] + 5.0, y + 5.0], MUTED, false);
                    let left = a.clamp(first, last);
                    let right = b.clamp(first, last);
                    if focus == self.import_focus && left < right {
                        let x1 = x + d.text_width(&text[first..left]);
                        let x2 = x + d.text_width(&text[first..right]);
                        d.fill([x1, y + 3.0, x2 - x1, 12.0], super::ACCENT);
                    }
                    d.text(&text[first..last], [x, y + 5.0], super::TEXT, false);
                    if focus == self.import_focus && now_ms / 500 % 2 == 0 {
                        d.fill([x + d.text_width(&text[first..cursor]), y + 3.0, 1.0, 12.0], super::TEXT);
                    }
                    let mut positions = vec![(first, x)];
                    for (i, c) in text[first..last].char_indices() {
                        let pos = first + i + c.len_utf8();
                        positions.push((pos, x + d.text_width(&text[first..pos])));
                    }
                    hits.push((focus, size, rect, text.to_owned(), positions));
                }
                y += list.rows[row].height();
            }
            if let Ok(theme) = self.import_validation() {
                for (i, color) in [ThemeColor::ScreenBackground, ThemeColor::RowSelected, ThemeColor::Accent, ThemeColor::Text, ThemeColor::Error].iter().enumerate() {
                    d.fill([panel[0] + 8.0 + i as f32 * 30.0, panel[1] + panel[3] - 18.0, 26.0, 10.0], theme.argb(*color));
                }
            }
            return;
        }
        if let Some(list) = &self.library {
            let panel = list_panel(size, list, 620.0);
            draw_panel(d, panel);
            title(d, panel, "Themes · type to search");
            list.draw(d, panel, mouse);
            if self.confirm_remove.is_none() && self.confirm_edit.is_none() {
                let matches = self.matches();
                let (start, end) = list.view(panel);
                let mut y = panel[1] + super::CONTENT_TOP;
                for row in start..end {
                    if let Some(entry) = row.checked_sub(1).and_then(|i| matches.get(i)) {
                        for (i, color) in [ThemeColor::ScreenBackground, ThemeColor::RowSelected, ThemeColor::Accent, ThemeColor::Text, ThemeColor::Error].iter().enumerate() {
                            d.fill([panel[0] + panel[2] - 86.0 + i as f32 * 16.0, y + 5.0, 12.0, 10.0], entry.theme.argb(*color));
                        }
                    }
                    if row == matches.len() + 2 {
                        if let Some(entry) = matches.iter().find(|e| e.id == self.library_selected) {
                            let x = panel[0] + 4.0;
                            d.fill([x, y, panel[2] - 8.0, list.rows[row].height()], entry.theme.argb(ThemeColor::PanelBackground));
                            d.fill([x + 4.0, y + 2.0, 4.0, list.rows[row].height() - 4.0], entry.theme.argb(ThemeColor::Accent));
                            let text = super::fit(d, "Selected preview · Text / accent / background", panel[2] - 24.0);
                            d.text(&text, [x + 14.0, y + 2.0], entry.theme.argb(ThemeColor::Text), false);
                        }
                    }
                    y += list.rows[row].height();
                }
            }
            if let Some(e) = &self.error { error_line(d, size, e); }
            return;
        }
        let panel = list_panel(size, &self.list, 680.0);
        draw_panel(d, panel);
        title(d, panel, "Theme editor");
        self.list.draw(d, panel, mouse);
        let (start, end) = self.list.view(panel);
        let mut y = panel[1] + super::CONTENT_TOP;
        for row in start..end {
            if !self.layout_tab && (2..2 + ThemeColor::ALL.len()).contains(&row) {
                let value = self.editing.as_ref().filter(|(a, _)| *a == row - 1)
                    .map(|(_, draft)| draft.as_str()).unwrap_or(&self.hex[row - 2]).trim();
                if hex_ok(value) {
                    let color = u32::from_str_radix(&value[1..], 16).unwrap();
                    d.fill([panel[0] + panel[2] - 24.0, y + 3.0, 14.0, 14.0], color);
                }
            }
            y += self.list.rows[row].height();
        }
        if let Some((_, color, selected)) = self.picker {
            let panel = super::panel_rect(size, 360.0, 200.0);
            draw_panel(d, panel);
            title(d, panel, "RGB picker · Enter apply · Esc cancel");
            for row in 0..45 {
                for col in 0..45 {
                    d.fill([panel[0] + 8.0 + col as f32 * 2.0, panel[1] + 36.0 + row as f32 * 2.0, 2.0, 2.0], 0xFF000000 | hsv_rgb([self.picker_hsv[0], col as f64 / 44.0, 1.0 - row as f64 / 44.0]));
                }
                d.fill([panel[0] + 104.0, panel[1] + 36.0 + row as f32 * 2.0, 14.0, 2.0], 0xFF000000 | hsv_rgb([row as f64 * 360.0 / 44.0, 1.0, 1.0]));
            }
            for (x, y) in [(panel[0] + 8.0 + self.picker_hsv[1] as f32 * 89.0, panel[1] + 36.0 + (1.0 - self.picker_hsv[2] as f32) * 89.0), (panel[0] + 111.0, panel[1] + 36.0 + self.picker_hsv[0] as f32 / 360.0 * 89.0)] {
                d.fill([x - 3.0, y - 3.0, 7.0, 7.0], 0xFF000000);
                d.fill([x - 2.0, y - 2.0, 5.0, 5.0], 0xFFFFFFFF);
            }
            for i in 0..3 {
                let shift = 16 - i * 8;
                let value = (color >> shift) & 255;
                let r = [panel[0] + 165.0, panel[1] + 45.0 + i as f32 * 28.0, (panel[2] - 185.0).max(1.0), 18.0];
                d.text(&format!("{} {}", ["R", "G", "B"][i], self.picker_rgb[i]), [panel[0] + 120.0, r[1] + 4.0], if i == selected { super::TEXT } else { MUTED }, false);
                d.fill(r, super::BTN);
                d.fill([r[0], r[1], r[2] * value as f32 / 255.0, r[3]], 0xFF000000 | (255 << shift));
            }

            d.fill([panel[0] + 8.0, panel[1] + 137.0, 12.0, 18.0], self.picker_original);
            d.fill([panel[0] + 20.0, panel[1] + 137.0, 12.0, 18.0], color);
            let hint = format!("{} · {}", self.picker_hex, if !picker_hex_ok(&self.picker_hex) { "Hex: expected #RRGGBB" } else if !picker_rgb_ok(&self.picker_rgb) { "RGB: each value must be 0–255" } else if selected == 4 { "Saturation / value · arrows adjust" } else if selected == 5 { "Hue · arrows adjust" } else { "Tab: navigate · arrows adjust" });
            d.text(&super::fit(d, &hint, (panel[2] - 46.0).max(0.0)), [panel[0] + 38.0, panel[1] + 141.0], if selected >= 3 { super::TEXT } else { MUTED }, false);
            let apply = [panel[0] + 8.0, panel[1] + 157.0, (panel[2] - 24.0) / 2.0, 20.0];
            let cancel = [panel[0] + 16.0 + apply[2], apply[1], apply[2], apply[3]];
            super::button(d, apply, "Apply", mouse, false, picker_hex_ok(&self.picker_hex) && picker_rgb_ok(&self.picker_rgb));
            super::button(d, cancel, "Cancel", mouse, false, true);
            return;
        }
        if let Some(e) = &self.error {
            error_line(d, size, e);
        } else {
            let notice = super::fit(d, &self.notice, size[0] - 20.0);
            d.text(&notice, [10.0, size[1] - 20.0], MUTED, false);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::tests::MockFiles;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn files() -> &'static MockFiles {
        Box::leak(Box::new(MockFiles::new()))
    }

    fn screen(f: &'static dyn ConfigFiles) -> ThemesUiScreen {
        ThemesUiScreen::new(f, "My theme".into(), Theme::default())
    }

    #[test]
    fn failed_save_and_apply_retry_keep_editor_identity_and_files() {
        let f = Box::leak(Box::new(crate::themes::tests::ThemeFiles::new()));
        let mut s = screen(f);
        s.editing = Some((0, "Retry draft".into()));
        f.fail.set(Some("spotlight/themes/"));
        assert!(matches!(s.save(false), ScreenAction::Toast(_)));
        assert_eq!(s.editing.as_ref().unwrap().1, "Retry draft");
        assert!(s.saved_id.is_none());
        f.fail.set(None);
        s.save(false);
        let id = s.saved_id.clone().unwrap();
        let path = format!("spotlight/themes/{id}.properties");
        let original = f.inner.get(&path).unwrap();
        s.editing = Some((0, "Changed draft".into()));
        f.fail.set(Some("spotlight/themes/"));
        s.save(false);
        assert_eq!(s.saved_id.as_deref(), Some(id.as_str()));
        assert_eq!(f.inner.get(&path).unwrap(), original);
        assert_eq!(s.editing.as_ref().unwrap().1, "Changed draft");
        f.inner.put(ACTIVE_FILE, b"font=\n".to_vec());
        f.fail.set(Some(ACTIVE_FILE));
        s.save(true);
        assert!(s.error.as_ref().unwrap().contains("apply failed"));
        assert_eq!(s.saved_id.as_deref(), Some(id.as_str()));
        assert_eq!(f.inner.get(ACTIVE_FILE).unwrap(), b"font=\n");
        f.fail.set(None);
        s.save(true);
        assert!(s.error.is_none());
        assert_eq!(s.saved_id.as_deref(), Some(id.as_str()));
        assert_eq!(ThemeLibrary::new(f).list().unwrap().iter().filter(|entry| entry.name == "Changed draft").count(), 1);
    }

    #[test]
    fn imported_editor_returns_to_library_and_safe_file_load_uses_header() {
        let f = Box::leak(Box::new(crate::themes::tests::ThemeFiles::new()));
        let mut s = screen(f);
        s.open_library();
        s.open_import();
        s.import_text = "draft".into();
        for path in ["/tmp/theme.properties", "file:///tmp/theme.properties", "https://example.org/theme.properties", "spotlight/../theme.properties", "spotlight\\theme.properties", "other/theme.properties"] {
            s.import_path = path.into();
            assert!(s.load_import_file().is_err());
            assert_eq!(s.import_text, "draft");
        }
        s.import_path = "spotlight/source.properties".into();
        f.inner.put(&s.import_path, b"# name: Broken\nunknown=value\n".to_vec());
        assert!(s.load_import_file().is_err());
        assert_eq!(s.import_text, "draft");
        let source = b"# name: Imported\ncolors.accent=#FF123456\n";
        f.inner.put(&s.import_path, source.to_vec());
        s.load_import_file().unwrap();
        assert_eq!(s.import_name, "Imported");
        f.fail.set(Some("spotlight/themes/"));
        s.import_action(3);
        assert!(s.import.is_some());
        assert_eq!(s.import_text.as_bytes(), source);
        f.fail.set(None);
        s.import_action(3);
        let id = s.library_selected.clone();
        assert!(s.import.is_none());
        let count = s.matches().len();
        s.library_action(count + 1);
        s.library_action(0);
        assert!(s.library.is_none());
        assert_eq!(s.saved_id.as_deref(), Some(id.as_str()));
        assert!(matches!(s.key("key.keyboard.escape", 0), ScreenAction::None));
        assert!(s.library.is_some());
        assert_eq!(s.library_selected, id);
        assert_eq!(f.inner.get("spotlight/source.properties").unwrap(), source);
        assert!(f.inner.get(ACTIVE_FILE).is_none());
    }

    #[test]
    fn import_keyboard_navigation_targets_visible_field_and_cancels_paste() {
        let mut s = screen(files());
        s.open_library();
        s.open_import();
        s.key("key.keyboard.down", 0);
        assert_eq!(s.import_focus, 1);
        s.ch('x');
        assert_eq!(s.import_text, "x");
        assert!(s.import_name.is_empty());
        s.import_action(2);
        s.key("key.keyboard.escape", 0);
        assert!(!s.pending_paste);
        s.paste(Some("late clipboard".into()));
        assert_eq!(s.import_text, "x");
    }

    #[test]
    fn primary_modifier_saves_editor_draft() {
        let mut s = screen(files());
        s.editing = Some((0, "Primary save".into()));
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        s.key("key.keyboard.enter", primary);
        assert!(s.saved_id.is_some());
        assert_eq!(s.name, "Primary save");
    }

    #[test]
    fn import_mouse_positions_utf8_caret() {
        let mut s = screen(files());
        s.open_import();
        for c in "a😀b".chars() { s.ch(c); }
        s.draw(&mut MockDraw::default(), SIZE, [0.0, 0.0], 0);
        let (rect, x) = {
            let hits = s.import_hits.borrow();
            (hits[0].2, hits[0].4[2].1)
        };
        s.click([x, rect[1] + 5.0], SIZE);
        assert_eq!(s.import_cursors[0], (5, 5));
        s.ch('é');
        assert_eq!(s.import_name, "a😀éb");
    }

    #[test]
    fn import_edit_selection_and_paste_are_utf8_safe() {
        let mut s = screen(files());
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        s.open_import();
        for c in "a😀b".chars() { s.ch(c); }
        s.key("key.keyboard.left", 0);
        s.key("key.keyboard.left", 1);
        s.ch('é');
        assert_eq!(s.import_name, "aéb");
        s.key("key.keyboard.a", primary);
        s.key("key.keyboard.v", primary);
        s.paste(Some("new".into()));
        assert_eq!(s.import_name, "new");
        s.key("key.keyboard.home", 0);
        s.key("key.keyboard.delete", 0);
        assert_eq!(s.import_name, "ew");
        s.import_action(2);
        s.paste(Some("colors.accent=#FF123456".into()));
        assert_eq!(s.import_text, "colors.accent=#FF123456");
        s.key("key.keyboard.v", primary);
        s.paste(Some("x".repeat(128 * 1024)));
        assert_eq!(s.import_text, "colors.accent=#FF123456");
    }

    #[test]
    fn file_import_checks_path_bytes_and_preserves_draft() {
        let f = files();
        let mut s = screen(f);
        s.open_library();
        s.open_import();
        s.import_name = "Imported".into();
        s.import_text = "draft".into();
        for path in ["../outside.properties", "other/file.properties", "spotlight/file.txt", "spotlight/missing.properties"] {
            s.import_path = path.into();
            assert!(s.load_import_file().is_err());
            assert_eq!(s.import_text, "draft");
        }
        let path = ConfigPath::new("spotlight/input.properties").unwrap();
        f.write(&path, &[0xff]).unwrap();
        s.import_path = path.as_str().into();
        assert!(s.load_import_file().is_err());
        f.write(&path, &vec![b'a'; 128 * 1024]).unwrap();
        assert!(s.load_import_file().is_err());
        assert_eq!(s.import_text, "draft");
        f.write(&path, b"colors.accent=#FF123456").unwrap();
        s.import_action(6);
        s.import_action(3);
        assert!(s.import.is_none());
        assert!(f.get(ACTIVE_FILE).is_none());
        assert!(f.names().iter().any(|p| p.starts_with("spotlight/themes/") && f.get(p).is_some_and(|b| b.starts_with(b"# name: Imported\n"))));
    }

    #[test]
    fn clipboard_import_validates_and_preserves_active_theme() {
        let f = files();
        let mut s = screen(f);
        s.open_library();
        s.key("key.keyboard.i", 2);
        assert!(s.import.is_some());
        s.import_name = "Imported".into();
        s.paste(Some("unknown.key=value".into()));
        s.import_action(3);
        assert!(s.error.is_some());
        assert!(s.import.is_some());
        s.paste(Some("colors.accent=#FF123456".into()));
        assert!(s.import_validation().is_ok());
        s.import_action(3);
        assert!(s.import.is_none());
        assert_eq!(s.query, "");
        let path = f.names().into_iter().find(|p| p.starts_with("spotlight/themes/") && f.get(p).is_some_and(|b| b.starts_with(b"# name: Imported\n"))).unwrap();
        assert!(path.ends_with(".properties"));
        assert!(f.get(ACTIVE_FILE).is_none());
    }

    #[test]
    fn import_properties_accept_multiline_and_library_draws_swatches() {
        let mut s = screen(files());
        s.open_library();
        let mut draw = MockDraw::default();
        s.draw(&mut draw, SIZE, [0.0, 0.0], 0);
        assert!(draw.fills.iter().any(|(rect, color)| rect[2] == 12.0 && rect[3] == 10.0 && *color == s.entries[0].theme.argb(ThemeColor::Accent)));
        s.open_import();
        s.import_name = "Typed".into();
        s.import_action(1);
        s.import.as_mut().unwrap().sel = 1;
        for c in "colors.accent=#FF123456".chars() { s.ch(c); }
        s.key("key.keyboard.enter", 0);
        for c in "colors.text=#FFFFFFFF".chars() { s.ch(c); }
        assert!(s.import_validation().is_ok());
        assert!(s.import_text.contains('\n'));
        s.import_action(3);
        assert!(s.import.is_none());
    }

    #[test]
    fn clipboard_import_limits_cancel_and_failure_keep_draft() {
        let mut s = screen(files());
        s.open_library();
        s.open_import();
        s.import_name = "Draft".into();
        s.paste(Some("colors.accent=#FF123456".into()));
        s.paste(Some("x".repeat(128 * 1024)));
        assert!(s.error.is_some());
        assert_eq!(s.import_text, "colors.accent=#FF123456");
        s.paste(None);
        assert_eq!(s.error.as_deref(), Some("Clipboard unavailable"));
        s.key("key.keyboard.escape", 0);
        assert!(s.import.is_none());
        assert!(s.library.is_some());
    }

    #[test]
    fn library_keyboard_wheel_and_selected_preview() {
        let f = files();
        let mut s = screen(f);
        s.open_library();
        s.scroll(-1.0);
        assert_eq!(s.library_selected, s.matches()[1].id);
        let selected = s.matches()[1].clone();
        s.key("key.keyboard.enter", 0);
        assert!(s.notice.contains(&format!("Applied {}", selected.name)));
        s.key("key.keyboard.e", 2);
        assert_eq!(s.confirm_edit.as_deref(), Some(selected.id.as_str()));
        s.key("key.keyboard.escape", 0);
        s.library.as_mut().unwrap().sel = s.matches().len();
        let mut draw = MockDraw::default();
        s.draw(&mut draw, SIZE, [0.0, 0.0], 0);
        assert!(draw.fills.iter().any(|(rect, color)| rect[2] == 4.0 && *color == selected.theme.argb(ThemeColor::Accent)));
        assert!(draw.texts.iter().any(|(text, _, color)| text.contains("Selected preview") && *color == selected.theme.argb(ThemeColor::Text)));
    }

    #[test]
    fn library_search_edit_and_confirmed_removal() {
        let f = files();
        let mut s = screen(f);
        s.open_library();
        s.entries.push(ThemeLibrary::new(f).load("catppuccin-latte").unwrap());
        s.query = "LATTE".into();
        s.library_rows();
        assert_eq!(s.matches().len(), 1);
        assert_eq!(s.library_selected, "catppuccin-latte");
        s.library_action(2); // Edit requires confirmation before replacing the draft.
        assert_eq!(s.name, "My theme");
        s.library_action(1);
        assert_eq!(s.name, "My theme");
        s.library_action(2);
        s.library_action(0);
        assert_eq!(s.name, "Catppuccin Latte");
        assert_eq!(s.saved_id.as_deref(), Some("catppuccin-latte"));
        s.open_library();
        s.entries.push(ThemeLibrary::new(f).load("catppuccin-latte").unwrap());
        s.library_rows();
        s.library_action(3); // Remove, then cancel.
        assert!(s.confirm_remove.is_some());
        s.library_action(1);
        assert!(ThemeLibrary::new(f).load("catppuccin-latte").is_ok());
        s.library_action(3);
        s.library_action(0);
        assert!(ThemeLibrary::new(f).load("catppuccin-latte").is_err());
        s.query = "default".into();
        s.library_rows();
        s.library_action(3);
        assert!(s.confirm_remove.is_none());
    }

    #[test]
    fn tabs_preserve_drafts_and_map_actions() {
        let mut s = screen(files());
        s.select(3);
        s.editing.as_mut().unwrap().1 = "#FF123456".into();
        s.select(2);
        assert_eq!(s.hex[0], "#FF123456");
        assert!(s.layout_tab);
        assert_eq!(s.list.scroll, 0);
        s.select(3);
        assert_eq!(s.editing.as_ref().unwrap().0, 25 + presets().len());
        s.editing.as_mut().unwrap().1 = "700".into();
        s.select(1);
        assert_eq!(s.metrics[0], "700");
        assert!(!s.layout_tab);
        assert!(s.validate().is_ok());
    }

    #[test]
    fn hsv_roundtrip_and_surface() {
        for color in [0, 0xFFFFFF, 0x123456, 0xFF0000, 0x00FF00, 0x0000FF] {
            assert_eq!(hsv_rgb(hsv(color)), color);
        }
        let mut s = screen(files());
        s.hex[0] = "#40102030".into();
        s.open_picker(0);
        let p = super::super::panel_rect(SIZE, 360.0, 200.0);
        assert_eq!(s.picker_original, 0x40102030);
        s.click([p[0] + 97.0, p[1] + 36.0], SIZE);
        assert_eq!(s.picker_original, 0x40102030);
        assert_eq!(s.picker.unwrap().1, 0x400080FF);
        s.key("key.keyboard.escape", 0);
        assert_eq!(s.hex[0], "#40102030");
    }

    #[test]
    fn picker_drag_captures_clamps_and_releases() {
        let mut s = screen(files());
        s.hex[0] = "#80FF0000".into();
        s.open_picker(0);
        let p = super::super::panel_rect(SIZE, 360.0, 200.0);
        assert!(!s.drag([0.0, 0.0], SIZE));
        s.click([p[0] + 9.0, p[1] + 37.0], SIZE);
        assert!(s.drag([p[0] + 500.0, p[1] - 100.0], SIZE));
        assert_eq!(s.picker.unwrap().1, 0x80FF0000);
        assert_eq!(s.picker_hex, "#FF0000");
        assert_eq!(s.picker_rgb, ["255", "0", "0"]);
        s.picker_hex = "invalid".into();
        assert!(s.drag([0.0, 1000.0], SIZE));
        assert_eq!(s.picker.unwrap().1, 0x80FF0000);
        assert!(s.release());
        assert!(!s.drag([0.0, 1000.0], SIZE));
        s.picker_hex = "#FF0000".into();
        s.click([p[0] + 105.0, p[1] + 36.0], SIZE);
        assert!(s.drag([0.0, p[1] + 80.5], SIZE));
        assert_eq!(s.picker.unwrap().1, 0x8000FFFF);
        s.key("key.keyboard.escape", 0);
        assert!(!s.release());
        assert_eq!(s.hex[0], "#80FF0000");
    }

    #[test]
    fn picker_rgb_slider_drag_capture() {
        let mut s = screen(files());
        let p = super::super::panel_rect(SIZE, 360.0, 200.0);
        let left = p[0] + 165.0;
        let width = (p[2] - 185.0).max(1.0);
        for i in 0..3 {
            s.hex[0] = "#80102030".into();
            s.open_picker(0);
            s.click([left + width / 2.0, p[1] + 50.0 + i as f32 * 28.0], SIZE);
            let shift = 16 - i * 8;
            assert_eq!(s.picker.unwrap().1, (0x80102030 & !(255 << shift)) | (128 << shift));
            assert_eq!(s.picker.unwrap().2, i);
            assert!(s.drag([left + width + 100.0, -100.0], SIZE));
            let color = (0x80102030 & !(255 << shift)) | (255 << shift);
            assert_eq!(s.picker.unwrap().1, color);
            assert_eq!(s.picker_hsv, hsv(color));
            assert_eq!(s.picker_rgb[i], "255");
            assert_eq!(s.picker_hex, format!("#{:06X}", color & 0xFFFFFF));
            assert!(s.drag([left - 100.0, 1000.0], SIZE));
            assert_eq!(s.picker.unwrap().1, 0x80102030 & !(255 << shift));
            let color = s.picker.unwrap().1;
            assert!(s.drag([f32::NAN, 0.0], SIZE));
            assert_eq!(s.picker.unwrap().1, color);
            s.picker_hex = "invalid".into();
            assert!(s.drag([left + width, 0.0], SIZE));
            assert_eq!(s.picker.unwrap().1, color);
            assert!(s.release());
            assert!(!s.drag([left + width, 0.0], SIZE));
            s.click([left, p[1] + 50.0 + i as f32 * 28.0], SIZE);
            assert!(!s.release());
            assert_eq!(s.picker_hex, "invalid");
        }
    }

    #[test]
    fn picker_surface_keyboard_preserves_alpha_and_invalid_drafts() {
        let mut s = screen(files());
        s.hex[0] = "#80FF0000".into();
        s.open_picker(0);
        for _ in 0..4 { s.key("key.keyboard.tab", 0); }
        s.key("key.keyboard.down", 1);
        assert!((s.picker_hsv[2] - 0.9).abs() < 0.00001);
        assert_eq!(s.picker.unwrap().1, 0x80E60000);
        s.key("key.keyboard.tab", 0);
        s.key("key.keyboard.right", 1);
        assert_eq!(s.picker_hsv[0], 10.0);
        s.picker_hex = "invalid".into();
        let color = s.picker.unwrap().1;
        s.key("key.keyboard.up", 0);
        assert_eq!(s.picker.unwrap().1, color);
        s.ch('1');
        assert_eq!(s.picker_hex, "invalid");
    }

    #[test]
    fn picker_backspace_updates_valid_rgb_before_apply() {
        let mut s = screen(files());
        s.hex[0] = "#80FF0000".into();
        s.open_picker(0);
        s.picker_replace = false;
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.picker_rgb[0], "25");
        assert_eq!(s.picker_hex, "#190000");
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.hex[0], "#80190000");
    }

    #[test]
    fn picker_preserves_alpha_and_cancel() {
        let mut s = screen(files());
        s.hex[0] = "#40102030".into();
        s.list.sel = 3;
        s.key("key.keyboard.p", 0);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.escape", 0);
        assert_eq!(s.hex[0], "#40102030");
        s.key("key.keyboard.p", 0);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.hex[0], "#40112030");
        s.hex[0] = "invalid".into();
        s.key("key.keyboard.p", 0);
        assert!(s.picker.is_none());
    }

    #[test]
    fn picker_numeric_drafts_validate_and_preserve_alpha() {
        let mut s = screen(files());
        s.hex[0] = "#40102030".into();
        s.open_picker(0);
        for c in "256".chars() { s.ch(c); }
        s.key("key.keyboard.enter", 0);
        assert!(s.picker.is_some());
        assert_eq!(s.hex[0], "#40102030");
        s.key("key.keyboard.backspace", 0);
        s.ch('5');
        s.key("key.keyboard.tab", 0);
        for c in "123".chars() { s.ch(c); }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.hex[0], "#40FF7B30");
    }

    #[test]
    fn picker_hex_and_rgb_drafts_sync_without_losing_invalid_input() {
        let mut s = screen(files());
        s.hex[0] = "#40102030".into();
        s.open_picker(0);
        for _ in 0..3 { s.key("key.keyboard.tab", 0); }
        for c in "#ABCDEF".chars() { s.ch(c); }
        assert_eq!(s.picker_rgb, ["171", "205", "239"]);
        for _ in 0..3 { s.key("key.keyboard.tab", 0); }
        for c in "256".chars() { s.ch(c); }
        for _ in 0..3 { s.key("key.keyboard.tab", 1); }
        for c in "#123456".chars() { s.ch(c); }
        assert_eq!(s.picker_rgb[0], "256");
        s.key("key.keyboard.enter", 0);
        assert!(s.picker.is_some());
        for _ in 0..3 { s.key("key.keyboard.tab", 0); }
        for c in "12".chars() { s.ch(c); }
        assert_eq!(s.picker_hex, "#0CCDEF");
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.hex[0], "#400CCDEF");
    }

    #[test]
    fn picker_mouse_controls_and_saved_draft_stays_in_sync() {
        let f = files();
        let mut s = screen(f);
        let panel = list_panel(SIZE, &s.list, 680.0);
        let y = panel[1] + super::super::CONTENT_TOP + s.list.rows[0].height() + s.list.rows[1].height();
        s.click([panel[0] + panel[2] - 20.0, y + 5.0], SIZE);
        assert!(s.picker.is_some());
        let picker = super::super::panel_rect(SIZE, 360.0, 200.0);
        s.click([picker[0] + 165.0, picker[1] + 50.0], SIZE);
        s.click([picker[0] + 10.0, picker[1] + 160.0], SIZE);
        assert!(s.picker.is_none());
        assert_eq!(&s.hex[0][3..5], "00");
        s.activate(1);
        s.editing.as_mut().unwrap().1 = "#FF123456".into();
        s.save(false);
        assert_eq!(s.hex[0], "#FF123456");
        assert!(s.editing.is_none());
    }

    #[test]
    fn hex_and_name_validation() {
        assert!(hex_ok("#FF7C5CFF"));
        assert!(hex_ok("#00000000"));
        assert!(!hex_ok("FF7C5CFF"));
        assert!(!hex_ok("#FF7C5CF"));
        assert!(!hex_ok("#GG7C5CFF"));
        assert!(valid_name("My theme"));
        assert!(!valid_name("   "));
        assert!(!valid_name(&"x".repeat(65)));
        assert!(!valid_name("a\nb"));
        assert!(!valid_name("a\u{2028}b"));
    }

    #[test]
    fn save_writes_library_file_with_name_header() {
        let f = files();
        let mut s = screen(f);
        assert_eq!(s.save(false), ScreenAction::None);
        let names = f.names();
        assert!(names.iter().any(|n| n.starts_with("spotlight/themes/") && n.ends_with(".properties")));
        let path = names.iter().find(|n| n.contains(s.saved_id.as_deref().unwrap())).unwrap();
        let text = String::from_utf8(f.get(path).unwrap()).unwrap();
        assert!(text.starts_with("# name: My theme\n"));
        let (theme, warnings) = Theme::parse(&text);
        assert!(warnings.is_empty());
        assert_eq!(theme.argb(ThemeColor::Accent), Theme::default().argb(ThemeColor::Accent));
        // Second save reuses the id (update, not a new file).
        s.save(false);
        assert_eq!(f.names().iter().filter(|n| n.starts_with("spotlight/themes/")).count(), 6);
    }

    #[test]
    fn save_and_apply_rotates_backup() {
        let f = files();
        f.put(ACTIVE_FILE, b"# old active\nfont=\n".to_vec());
        let mut s = screen(f);
        assert_eq!(s.save(true), ScreenAction::None);
        assert_eq!(f.get(BACKUP_FILE).unwrap(), b"# old active\nfont=\n");
        let active = String::from_utf8(f.get(ACTIVE_FILE).unwrap()).unwrap();
        assert!(active.contains("colors.accent="));
        assert!(s.notice.contains("Saved and applied"));
    }

    #[test]
    fn invalid_hex_refuses_save() {
        let f = files();
        let mut s = screen(f);
        s.hex[0] = "#ZZZZZZZZ".into();
        assert!(matches!(s.save(false), ScreenAction::Toast(_)));
        assert!(f.names().iter().all(|n| !n.starts_with("spotlight/themes/")));
        assert!(s.error.is_some());
    }

    #[test]
    fn layout_and_font_validate_and_save() {
        let f = files();
        let mut s = screen(f);
        let first = 25 + presets().len();
        s.activate(first);
        s.editing.as_mut().unwrap().1 = "700".into();
        s.commit_edit();
        s.activate(first + ThemeMetric::ALL.len());
        s.editing.as_mut().unwrap().1 = "minecraft:uniform".into();
        s.key("key.keyboard.enter", 2);
        let path = f.names().into_iter().find(|n| n.contains(s.saved_id.as_deref().unwrap())).unwrap();
        let (theme, warnings) = Theme::parse(&String::from_utf8(f.get(&path).unwrap()).unwrap());
        assert!(warnings.is_empty());
        assert_eq!(theme.metric(ThemeMetric::PaletteWidth), 700);
        assert_eq!(theme.font.as_deref(), Some("minecraft:uniform"));
        s.metrics[0] = "0".into();
        assert!(s.validate().is_err());
        s.metrics[0] = "700".into();
        s.font = "bad\nfont".into();
        assert!(s.validate().is_err());
    }

    #[test]
    fn preset_loads_copy() {
        let f = files();
        let mut s = screen(f);
        let latte = presets().into_iter().find(|p| p.id == "catppuccin-latte").unwrap();
        s.load_preset(1); // presets()[1] = latte
        assert_eq!(s.name, "Catppuccin Latte");
        assert_eq!(s.hex[ThemeColor::ALL.iter().position(|c| *c == ThemeColor::Accent).unwrap()], argb_hex(latte.theme.argb(ThemeColor::Accent)));
        assert!(s.saved_id.is_none());
    }

    #[test]
    fn edit_token_via_keyboard() {
        let f = files();
        let mut s = screen(f);
        s.list.sel = 3; // first color token
        s.key("key.keyboard.enter", 0);
        assert!(s.editing.is_some());
        // Clear and type a new hex.
        if let Some((_, draft)) = &mut s.editing {
            draft.clear();
        }
        for c in "#FF00FF00".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.enter", 0);
        assert!(s.editing.is_none());
        assert_eq!(s.hex[0], "#FF00FF00");
        // Invalid draft remains visible and blocks saving.
        s.list.sel = 3;
        s.key("key.keyboard.enter", 0);
        if let Some((_, draft)) = &mut s.editing {
            draft.clear();
        }
        for c in "#12".chars() {
            s.ch(c);
        }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.editing.as_ref().unwrap().1, "#12");
        assert!(s.error.is_some());
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None);
        assert_eq!(s.hex[0], "#FF00FF00");
        assert!(s.error.is_none());
    }

    #[test]
    fn draft_validation_and_keyboard_navigation() {
        let mut s = screen(files());
        s.activate(1);
        s.key("key.keyboard.backspace", 0);
        assert!(s.error.is_some());
        assert!(matches!(s.key("key.keyboard.enter", 2), ScreenAction::Toast(_)));
        assert!(s.saved_id.is_none());
        assert!(s.error.is_some());
        s.activate(1);
        for c in "#FF123456".chars() { s.ch(c); }
        assert!(s.error.is_none());
        s.key("key.keyboard.escape", 0);
        s.list.sel = 0;
        s.key("key.keyboard.tab", 1);
        assert_eq!(s.list.sel, s.list.actions() - 1);
        assert!(s.list.scroll > 0);
        s.key("key.keyboard.enter", 2 | 4);
        assert!(s.saved_id.is_none());
    }

    #[test]
    fn editing_arrow_keys_move_between_fields_and_keep_drafts() {
        let mut s = screen(files());
        s.activate(1);
        s.editing.as_mut().unwrap().1 = "#FF123456".into();
        s.key("key.keyboard.down", 0);
        assert_eq!(s.hex[0], "#FF123456");
        assert_eq!(s.editing.as_ref().unwrap().0, 2);
        let first = 25 + presets().len();
        s.activate(first + ThemeMetric::ALL.len());
        s.key("key.keyboard.down", 0);
        assert_eq!(s.editing.as_ref().unwrap().0, first + ThemeMetric::ALL.len());
        s.key("key.keyboard.up", 0);
        assert_eq!(s.editing.as_ref().unwrap().0, first + ThemeMetric::ALL.len() - 1);
    }

    #[test]
    fn save_uses_active_name_draft() {
        let f = files();
        let mut s = screen(f);
        s.activate(0);
        s.editing.as_mut().unwrap().1 = "  Renamed  ".into();
        s.save(false);
        let path = f.names().into_iter().find(|n| n.contains(s.saved_id.as_deref().unwrap())).unwrap();
        assert!(String::from_utf8(f.get(&path).unwrap()).unwrap().starts_with("# name: Renamed\n"));
    }

    #[test]
    fn color_draft_accepts_invalid_input_and_scrolls_while_editing() {
        let mut s = screen(files());
        s.activate(1);
        for c in "invalid value".chars() { s.ch(c); }
        assert_eq!(s.editing.as_ref().unwrap().1, "invalid value");
        assert!(s.validate().is_err());
        for _ in 0..20 { s.scroll(-1.0); }
        assert!(s.list.scroll > 0);
        assert_eq!(s.editing.as_ref().unwrap().1, "invalid value");
    }

    #[test]
    fn color_focus_selects_all_for_replacement() {
        let mut s = screen(files());
        s.activate(1);
        for c in "#FF123456".chars() { s.ch(c); }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.hex[0], "#FF123456");
        s.activate(1);
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.editing.as_ref().unwrap().1, "");
        s.ch('#');
        s.ch('A');
        assert_eq!(s.editing.as_ref().unwrap().1, "#A");
    }

    #[test]
    fn space_keeps_name_edit_open() {
        let mut s = screen(files());
        s.activate(0);
        s.key("key.keyboard.space", 0);
        s.ch(' ');
        s.ch('X');
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.name, "My theme X");
    }

    #[test]
    fn library_list_error_fails_closed() {
        struct ListFail(MockFiles);
        impl ConfigFiles for ListFail {
            fn read(&self, f: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> {
                self.0.read(f)
            }
            fn write(&self, f: &ConfigPath, b: &[u8]) -> Result<(), ConfigFileError> {
                self.0.write(f, b)
            }
            fn list(&self, _: &ConfigPath, _: Option<&str>, _: u32) -> Result<Vec<mod_api::ConfigEntry>, ConfigFileError> {
                Err(ConfigFileError::Io("disk error".into()))
            }
            fn stat(&self, p: &ConfigPath) -> Result<Option<mod_api::ConfigStat>, ConfigFileError> {
                self.0.stat(p)
            }
            fn delete(&self, f: &ConfigPath) -> Result<(), ConfigFileError> {
                self.0.delete(f)
            }
        }
        let f = Box::leak(Box::new(ListFail(MockFiles::new())));
        let mut s = screen(f);
        assert!(matches!(s.save(false), ScreenAction::Toast(_)));
        assert!(s.error.as_deref().unwrap().contains("Cannot read theme library"));
    }

    #[test]
    fn new_id_matches_uuid_pattern_and_draw_smoke() {
        let id = new_id("test");
        assert_eq!(id.len(), 36);
        assert!(id.chars().all(|c| c.is_ascii_hexdigit() || c == '-'));
        assert_eq!(id.as_bytes()[8], b'-');
        let f = files();
        let s = screen(f);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Theme editor"));
        assert_eq!(d.clip_depth, 0);
    }
}
