//! Pure loaded-package browser. Coordinator supplies `host.loaded_mod_ids()` and
//! `&host.mods()` to `loaded_mods`, drains pending_open_url only after confirmation,
//! reports host failures through `set_status`. No cross-mod settings API exists:
//! `open_mod_settings` permits only the calling mod, not arbitrary loaded mods.
use crate::screens::{List, Row, ScreenAction, draw_panel, list_panel, screen_bg, title};

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ModInfo {
    pub id: String,
    pub name: String,
    pub version: String,
    pub description: String,
    pub homepage: Option<String>,
    pub issues: Option<String>,
}

/// Startup inventory includes packages switched off in Options; not a live enabled list.
pub fn loaded_mods(ids: Vec<String>, packages: &mod_api::LoadedMods) -> Vec<ModInfo> {
    ids.into_iter()
        .map(|id| {
            let package = packages.get(&id);
            ModInfo {
                name: packages.display_name(&id).into(),
                version: package
                    .map(|p| p.version())
                    .filter(|v| !v.is_empty())
                    .unwrap_or("unavailable")
                    .into(),
                description: package
                    .map_or("Metadata unavailable", |p| p.description())
                    .into(),
                homepage: package.and_then(|p| p.homepage()).map(str::to_owned),
                issues: package.and_then(|p| p.issues()).map(str::to_owned),
                id,
            }
        })
        .collect()
}

/// Conservative HTTP(S) metadata boundary; never turn arbitrary manifest text into a URL.
pub fn web_url(value: &str) -> Option<String> {
    if value.chars().any(|c| c.is_control() || c.is_whitespace()) || value.contains('\\') {
        return None;
    }
    let rest = value
        .strip_prefix("https://")
        .or_else(|| value.strip_prefix("http://"))?;
    let authority = rest.split(['/', '?', '#']).next()?;
    if authority.is_empty() || authority.contains('@') {
        return None;
    }
    let (host, port) = authority
        .split_once(':')
        .map_or((authority, None), |(h, p)| (h, Some(p)));
    if host.is_empty()
        || !host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b".-".contains(&b))
        || host.starts_with('.')
        || host.ends_with('.')
        || host.contains("..")
    {
        return None;
    }
    if host.len() > 253
        || host
            .split('.')
            .any(|label| label.len() > 63 || label.starts_with('-') || label.ends_with('-'))
    {
        return None;
    }
    // Reject malformed escapes instead of asking an OS URL handler to repair metadata.
    let bytes = value.as_bytes();
    for (i, b) in bytes.iter().enumerate() {
        if *b == b'%'
            && !(bytes.get(i + 1).is_some_and(u8::is_ascii_hexdigit)
                && bytes.get(i + 2).is_some_and(u8::is_ascii_hexdigit))
        {
            return None;
        }
    }
    if let Some(port) = port {
        if port.is_empty()
            || !port.bytes().all(|b| b.is_ascii_digit())
            || port.parse::<u16>().ok().filter(|p| *p > 0).is_none()
        {
            return None;
        }
    }
    Some(value.into())
}

#[derive(Clone)]
enum Action {
    Back,
    Mod(usize),
    Previous,
    Next,
    Link(String),
    Cancel,
    Confirm,
}

pub struct ModsScreen {
    mods: Vec<ModInfo>,
    query: String,
    page: usize,
    selected: Option<usize>,
    confirm: Option<String>,
    status: String,
    list: List,
    actions: Vec<Action>,
    pub pending_open_url: Option<String>,
}

impl ModsScreen {
    pub fn new(mut mods: Vec<ModInfo>) -> Self {
        let mut ids = std::collections::HashSet::new();
        mods.retain(|m| ids.insert(m.id.clone()));
        mods.sort_by_key(|m| (m.name.to_lowercase(), m.id.clone()));
        let mut s = Self {
            mods,
            query: String::new(),
            page: 0,
            selected: None,
            confirm: None,
            status: "Native settings for other mods unavailable in Horizon".into(),
            list: List::new(vec![]),
            actions: vec![],
            pending_open_url: None,
        };
        s.rebuild();
        s
    }
    pub fn set_status(&mut self, status: String) {
        self.status = status;
        self.rebuild();
    }
    pub fn set_query(&mut self, query: &str) {
        self.query = query
            .chars()
            .filter(|c| !c.is_control())
            .take(200)
            .collect();
        self.page = 0;
        self.selected = None;
        self.confirm = None;
        self.list.sel = 0;
        self.list.scroll = 0;
        self.rebuild();
    }
    pub fn matches(&self) -> Vec<&ModInfo> {
        self.matching().into_iter().map(|i| &self.mods[i]).collect()
    }
    fn matching(&self) -> Vec<usize> {
        let query = self.query.trim().to_lowercase();
        self.mods
            .iter()
            .enumerate()
            .filter_map(|(i, m)| {
                [&m.id, &m.name, &m.version, &m.description]
                    .iter()
                    .any(|v| v.to_lowercase().contains(&query))
                    .then_some(i)
            })
            .collect()
    }
    fn rebuild(&mut self) {
        let mut rows = vec![];
        let mut actions = vec![];
        let mut add = |label: String, action| {
            rows.push(Row::Buttons(vec![label]));
            actions.push(action);
        };
        if self.confirm.is_some() {
            add("Cancel".into(), Action::Cancel);
            add("Open link in browser".into(), Action::Confirm);
            rows.push(Row::Label("Open this external HTTP(S) link?".into()));
            rows.push(Row::Label(self.confirm.clone().unwrap()));
        } else {
            add("Back".into(), Action::Back);
            let matching = self.matching();
            self.page = self.page.min(matching.len().saturating_sub(1) / 12);
            for i in matching.iter().skip(self.page * 12).take(12) {
                let m = &self.mods[*i];
                add(
                    format!("{} · {} · {}", m.name, m.id, m.version),
                    Action::Mod(*i),
                );
            }
            if self.page > 0 {
                add("Previous".into(), Action::Previous);
            }
            if (self.page + 1) * 12 < matching.len() {
                add("Next".into(), Action::Next);
            }
            if let Some(m) = self.selected.map(|i| &self.mods[i]) {
                if let Some(url) = m.homepage.as_deref().and_then(web_url) {
                    add("Homepage…".into(), Action::Link(url));
                }
                if let Some(url) = m.issues.as_deref().and_then(web_url) {
                    add("Issues…".into(), Action::Link(url));
                }
            }
            rows.push(Row::Label(format!(
                "Search: {} · {} matches · page {}",
                self.query,
                matching.len(),
                self.page + 1
            )));
            rows.push(Row::Label(
                "Type to search; Backspace to erase. Startup inventory, not live toggles.".into(),
            ));
            if let Some(m) = self.selected.map(|i| &self.mods[i]) {
                rows.push(Row::Label(format!(
                    "Selected: {} · {} · {}",
                    m.name, m.id, m.version
                )));
                rows.extend(m.description.lines().map(|s| Row::Label(s.into())));
            }
            rows.push(Row::Label(self.status.clone()));
        }
        self.list.set_rows(rows);
        self.actions = actions;
    }
    fn activate(&mut self, index: usize) -> ScreenAction {
        let Some(action) = self.actions.get(index).cloned() else {
            return ScreenAction::None;
        };
        match action {
            Action::Back => {
                self.pending_open_url = None;
                return ScreenAction::Back;
            }
            Action::Mod(i) => self.selected = Some(i),
            Action::Previous => self.page = self.page.saturating_sub(1),
            Action::Next => self.page += 1,
            Action::Link(url) => {
                self.confirm = web_url(&url);
                self.list.sel = 0;
                self.list.scroll = 0;
            }
            Action::Cancel => {
                self.confirm = None;
                self.list.sel = 0;
                self.list.scroll = 0;
            }
            Action::Confirm => {
                self.pending_open_url = self.confirm.take().and_then(|u| web_url(&u));
                self.list.sel = 0;
                self.list.scroll = 0;
            }
        }
        self.rebuild();
        ScreenAction::None
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if key == "key.keyboard.escape" {
            if self.confirm.take().is_some() {
                self.list.sel = 0;
                self.list.scroll = 0;
                self.rebuild();
                return ScreenAction::None;
            }
            self.pending_open_url = None;
            return ScreenAction::Back;
        }
        if self.confirm.is_none() && key == "key.keyboard.backspace" {
            let mut q = self.query.clone();
            q.pop();
            self.set_query(&q);
            return ScreenAction::None;
        }
        if key == "key.keyboard.tab" {
            let n = self.actions.len().max(1);
            self.list.sel = (self.list.sel + if modifiers & 1 != 0 { n - 1 } else { 1 }) % n;
            return ScreenAction::None;
        }
        // Space is a search character, never both search input and row activation.
        if key == "key.keyboard.space" && self.confirm.is_none() {
            return ScreenAction::None;
        }
        if let Some(i) = self.list.key(key) {
            self.activate(i)
        } else {
            ScreenAction::None
        }
    }
    pub fn ch(&mut self, c: char) {
        if self.confirm.is_none() && !c.is_control() {
            let q = format!("{}{c}", self.query);
            self.set_query(&q);
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = list_panel(size, &self.list, 620.0);
        if let Some(i) = self.list.click(mouse, panel) {
            self.activate(i)
        } else {
            ScreenAction::None
        }
    }
    pub fn scroll(&mut self, delta: f64) {
        self.list.scroll(delta);
    }
    pub fn draw(
        &self,
        d: &mut dyn mod_api::DrawContext,
        size: [f32; 2],
        mouse: [f32; 2],
        _now_ms: u64,
    ) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = list_panel(size, &self.list, 620.0);
        draw_panel(d, panel);
        title(d, panel, "Installed mods");
        self.list.draw(d, panel, mouse);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn search_metadata_unicode_and_limit() {
        let mut s = ModsScreen::new(vec![ModInfo {
            id: "test".into(),
            name: "Étoile".into(),
            version: "2.7".into(),
            description: "Widgets".into(),
            ..Default::default()
        }]);
        for query in ["TEST", "éTOILE", "2.7", "widgets", "  widgets  "] {
            s.set_query(query);
            assert_eq!(s.matches().len(), 1);
        }
        s.set_query("missing");
        assert!(s.matches().is_empty());
        s.set_query("é");
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.query, "");
        s.set_query(&"é".repeat(201));
        assert_eq!(s.query.chars().count(), 200);
        s.set_query("\n");
        assert_eq!(s.query, "");
    }
    #[test]
    fn links_validate_and_require_explicit_confirmation() {
        for bad in [
            "file:///tmp/x",
            "javascript:alert(1)",
            "https://",
            "https://a@b/",
            "https://a\\b/",
            "https://a/\n",
            "https://a:bad",
            "https://a:0",
            "https://-bad.example/",
            "https://bad-.example/",
            "https://a:+80/",
            "https://a/%",
            "https://a/%2Z",
        ] {
            assert!(web_url(bad).is_none(), "{bad}");
        }
        let mut s = ModsScreen::new(vec![]);
        s.actions = vec![Action::Link("https://example.com/path?q=1".into())];
        s.activate(0);
        assert!(s.pending_open_url.is_none());
        s.key("key.keyboard.enter", 0);
        assert!(s.pending_open_url.is_none());
        assert!(s.confirm.is_none());
        s.actions = vec![Action::Link("https://example.com".into())];
        s.activate(0);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(
            s.pending_open_url.take().as_deref(),
            Some("https://example.com")
        );
    }
    #[test]
    fn duplicate_ids_and_escaped_confirmation_do_not_open_links() {
        let mut s = ModsScreen::new(vec![
            ModInfo {
                id: "a".into(),
                name: "A".into(),
                ..Default::default()
            },
            ModInfo {
                id: "b".into(),
                name: "B".into(),
                ..Default::default()
            },
            ModInfo {
                id: "a".into(),
                name: "Z".into(),
                ..Default::default()
            },
        ]);
        assert_eq!(s.matches().len(), 2);
        s.actions = vec![Action::Link("https://example.com/%20ok".into())];
        s.activate(0);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None);
        assert!(s.confirm.is_none());
        assert!(s.pending_open_url.is_none());
        assert_eq!(s.list.sel, 0);
        s.pending_open_url = Some("https://example.com".into());
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        assert!(s.pending_open_url.is_none());
    }

    #[test]
    fn paging_empty_and_draw() {
        let mut s = ModsScreen::new(
            (0..25)
                .map(|i| ModInfo {
                    id: format!("m{i}"),
                    ..Default::default()
                })
                .collect(),
        );
        s.page = usize::MAX;
        s.rebuild();
        assert_eq!(s.page, 2);
        s.set_query("no matches");
        assert_eq!(s.page, 0);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let mut draw = crate::screens::mock::MockDraw::default();
        s.draw(&mut draw, [800.0, 600.0], [0.0; 2], 0);
        assert_eq!(draw.clip_depth, 0);
    }
}
