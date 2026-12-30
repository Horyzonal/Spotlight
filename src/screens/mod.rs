//! Wave F screens: shared contract, draw helpers, and the vertical-list widget
//! the Kotlin `StorageScreen` base provided. The coordinator routes hooks by
//! `State.view` and acts on [`ScreenAction`]; screens never call the host.
//!
//! Host-write intents the fixed `ScreenAction` enum cannot carry are exposed as
//! `pub pending_*` fields. Coordinator: drain them **inside the input hook that
//! produced them** (clipboard writes are refused outside input events), except
//! `pending_look` which needs `&mut` host → drain in `client_tick_post` via
//! `entity_set_rotation(local_player.entity(), yaw, pitch)`.
//!
//! Shared chrome uses the active Spotlight theme.

pub mod about;
pub mod banner;
pub mod chest;
pub mod chat;
pub mod clone;
pub mod custom_commands;
pub mod emoji;
pub mod enchants;
pub mod fill;
pub mod find;
pub mod heads;
pub mod inventory_search;
pub mod kits;
pub mod local_utilities;
pub mod locations;
pub mod look;
pub mod macros;
pub mod music_ui;
pub mod current_song;
pub mod sounds;
pub mod smelt_time;
pub mod recipes;
pub mod selector;
pub mod settings_ui;
pub mod skull;
pub mod tasks;
pub mod notifications;
pub mod text_editor;
pub mod themes_ui;
pub mod vault;
pub mod wiki;
pub mod clipboard_history;
pub mod target_block;
pub mod players;

pub use about::AboutScreen;
pub use locations::LocationsScreen;
pub use look::LookScreen;
pub use settings_ui::SettingsScreen;
pub use tasks::TasksScreen;

/// Coordinator routing: `Open(id)` switches `State.view` ("about", "tasks",
/// "look", "locations", "settings", …). `Back` unwinds to the palette, `Close`
/// shuts the mod screen.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ScreenAction {
    None,
    Close,
    Back,
    Toast(String),
    Send(String),
    OpenChat(String),
    Open(&'static str),
}

// Palette-style chrome (see palette.rs / games/mod.rs BG).
pub const PANEL: u32 = 0xFA101722;
pub const BORDER: u32 = 0xFF415877;
pub const ACCENT: u32 = 0xFF81B8FF;
pub const TEXT: u32 = 0xFFF2F5FC;
pub const MUTED: u32 = 0xFF9DADC3;
pub const BTN: u32 = 0xFF161D29;
pub const BTN_HOT: u32 = 0xFF293F5B;

thread_local! {
    static DRAW_THEME: std::cell::RefCell<crate::themes::Theme> = std::cell::RefCell::new(crate::themes::Theme::default());
}

pub fn with_theme<R>(theme: &crate::themes::Theme, f: impl FnOnce() -> R) -> R {
    struct Restore(crate::themes::Theme);
    impl Drop for Restore {
        fn drop(&mut self) { DRAW_THEME.with(|current| *current.borrow_mut() = self.0.clone()); }
    }
    let old = DRAW_THEME.with(|current| std::mem::replace(&mut *current.borrow_mut(), theme.clone()));
    let _restore = Restore(old);
    f()
}

pub(crate) fn color(c: crate::themes::ThemeColor) -> u32 { DRAW_THEME.with(|t| t.borrow().argb(c)) }
pub(crate) fn shadow() -> bool { DRAW_THEME.with(|t| t.borrow().text_shadow()) }

/// Kotlin SpotlightTheme tokens (themes.rs defaults).
pub fn error_color() -> u32 {
    color(crate::themes::ThemeColor::Error)
}
pub fn screen_bg() -> u32 {
    color(crate::themes::ThemeColor::ScreenBackground)
}

pub const TEXT_H: f32 = 14.0;
pub const BUTTON_H: f32 = 24.0;
const CONTENT_TOP: f32 = 26.0;
const CONTENT_PAD: f32 = 8.0;
/// Conservative row capacity for keyboard scrolling before a draw/click
/// measures the real panel (same spirit as palette::VISIBLE).
const KEY_CAP: usize = 12;

/// Centered panel, clamped to the screen like Kotlin's `minOf(metric, width-…)`.
pub fn panel_rect(size: [f32; 2], w: f32, h: f32) -> [f32; 4] {
    let w = w.min((size[0] - 24.0).max(1.0));
    let h = h.min((size[1] - 16.0).max(1.0));
    [(size[0] - w) / 2.0, ((size[1] - h) / 2.0).max(8.0), w, h]
}

/// Panel fill + 1px border, border last so it stays crisp (palette.rs style).
pub fn draw_panel(d: &mut dyn mod_api::DrawContext, r: [f32; 4]) {
    DRAW_THEME.with(|theme| draw_panel_theme(d, r, &theme.borrow()));
}

pub fn draw_panel_theme(d: &mut dyn mod_api::DrawContext, r: [f32; 4], theme: &crate::themes::Theme) {
    let [x, y, w, h] = r;
    let panel = theme.argb(crate::themes::ThemeColor::PanelBackground);
    let border = theme.argb(crate::themes::ThemeColor::Border);
    d.fill(r, panel);
    d.fill([x, y, w, 1.0], border);
    d.fill([x, y + h - 1.0, w, 1.0], border);
    d.fill([x, y, 1.0, h], border);
    d.fill([x + w - 1.0, y, 1.0, h], border);
}

pub fn title(d: &mut dyn mod_api::DrawContext, r: [f32; 4], text: &str) {
    let w = d.text_width(text);
    d.text(text, [r[0] + ((r[2] - w) / 2.0).max(4.0), r[1] + 8.0], color(crate::themes::ThemeColor::Text), shadow());
}

pub fn in_rect(p: [f32; 2], r: [f32; 4]) -> bool {
    p[0] >= r[0] && p[0] < r[0] + r[2] && p[1] >= r[1] && p[1] < r[1] + r[3]
}

/// One button of an N-button row: equal widths, 2px gaps (Kotlin `row(...)`).
pub fn button_row(r: [f32; 4], n: usize, i: usize) -> [f32; 4] {
    let n = n.max(1);
    let w = (r[2] - 2.0 * (n - 1) as f32) / n as f32;
    [r[0] + i as f32 * (w + 2.0), r[1], w.max(0.0), r[3]]
}

pub fn button(
    d: &mut dyn mod_api::DrawContext,
    r: [f32; 4],
    label: &str,
    mouse: [f32; 2],
    selected: bool,
    enabled: bool,
) {
    use crate::themes::ThemeColor as C;
    let hot = enabled && in_rect(mouse, r);
    let bg = if !enabled { C::ButtonDisabled } else if hot { C::ButtonHover } else if selected { C::RowSelected } else { C::ButtonBackground };
    let border = color(if enabled && (selected || hot) { C::Accent } else { C::Border });
    d.fill(r, color(bg));
    d.fill([r[0], r[1], r[2], 1.0], border);
    d.fill([r[0], r[1] + r[3] - 1.0, r[2], 1.0], border);
    d.fill([r[0], r[1], 1.0, r[3]], border);
    d.fill([r[0] + r[2] - 1.0, r[1], 1.0, r[3]], border);
    if selected { d.fill([r[0], r[1], 2.0, r[3]], color(C::Accent)); }
    let label = fit(d, label, (r[2] - 8.0).max(0.0));
    let w = d.text_width(&label);
    let text = color(if enabled { C::Text } else { C::ButtonTextDisabled });
    d.text(&label, [r[0] + ((r[2] - w) / 2.0).max(2.0), r[1] + (r[3] - 9.0) / 2.0], text, shadow());
}

/// Bottom-left error line, clipped to the screen (Kotlin `catalogClip`).
pub fn error_line(d: &mut dyn mod_api::DrawContext, size: [f32; 2], msg: &str) {
    let msg = fit(d, msg, (size[0] - 20.0).max(0.0));
    d.text(&msg, [10.0, size[1] - 20.0], error_color(), false);
}

/// Truncate by chars until the text fits `max_w` GUI pixels (toast.rs `fit`).
pub fn fit(d: &dyn mod_api::DrawContext, text: &str, max_w: f32) -> String {
    if d.text_width(text) <= max_w {
        return text.to_owned();
    }
    let mut out = String::new();
    for c in text.chars() {
        out.push(c);
        if d.text_width(&out) > max_w {
            out.pop();
            break;
        }
    }
    out
}

// ---------------------------------------------------------------------------
// List — the StorageScreen vertical list: text lines (+14y) and button rows
// (+24y), one flattened selection over all buttons, row scrolling.
// ---------------------------------------------------------------------------

pub enum Row {
    Label(String),
    Buttons(Vec<String>),
}

impl Row {
    fn height(&self) -> f32 {
        match self {
            Row::Label(_) => TEXT_H,
            Row::Buttons(_) => BUTTON_H,
        }
    }
    fn actions(&self) -> usize {
        match self {
            Row::Label(_) => 0,
            Row::Buttons(b) => b.len(),
        }
    }
}

pub struct List {
    pub rows: Vec<Row>,
    /// Flattened button index (row-major over `Row::Buttons`).
    pub sel: usize,
    /// First drawn row.
    pub scroll: usize,
}

impl List {
    pub fn new(rows: Vec<Row>) -> Self {
        let mut list = List { rows, sel: 0, scroll: 0 };
        list.clamp_sel();
        list
    }

    /// Replace rows (Kotlin `rebuild()`), keeping the selection in range.
    pub fn set_rows(&mut self, rows: Vec<Row>) {
        self.rows = rows;
        self.clamp_sel();
        self.scroll = self.scroll.min(self.rows.len().saturating_sub(1));
    }

    pub fn actions(&self) -> usize {
        self.rows.iter().map(Row::actions).sum()
    }

    /// (row index, column) of a flattened action.
    pub fn action_pos(&self, action: usize) -> Option<(usize, usize)> {
        let mut base = 0;
        for (i, row) in self.rows.iter().enumerate() {
            let n = row.actions();
            if action < base + n {
                return Some((i, action - base));
            }
            base += n;
        }
        None
    }

    fn row_action_start(&self, row: usize) -> usize {
        self.rows[..row].iter().map(Row::actions).sum()
    }

    fn clamp_sel(&mut self) {
        self.sel = self.sel.min(self.actions().saturating_sub(1));
    }

    /// Up/Down/Home/End move, Enter/Space activate. Returns the action to run.
    /// Escape is the screen's (Back/Close).
    pub fn key(&mut self, key: &str) -> Option<usize> {
        let last = self.actions().saturating_sub(1);
        match key {
            "key.keyboard.up" => self.sel = self.sel.saturating_sub(1),
            "key.keyboard.down" => self.sel = (self.sel + 1).min(last),
            "key.keyboard.page.up" => self.sel = self.sel.saturating_sub(10),
            "key.keyboard.page.down" => self.sel = (self.sel + 10).min(last),
            "key.keyboard.home" => self.sel = 0,
            "key.keyboard.end" => self.sel = last,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => {
                return if self.actions() > 0 { Some(self.sel) } else { None };
            }
            _ => return None,
        }
        self.ensure_visible(KEY_CAP);
        None
    }

    /// Wheel moves the selection one action per event (palette.rs convention).
    pub fn scroll(&mut self, delta: f64) {
        if delta > 0.0 {
            self.sel = self.sel.saturating_sub(1);
        } else if delta < 0.0 {
            self.sel = (self.sel + 1).min(self.actions().saturating_sub(1));
        }
        self.ensure_visible(KEY_CAP);
    }

    /// Hit-test button rows; selects and returns the clicked action.
    pub fn click(&mut self, mouse: [f32; 2], panel: [f32; 4]) -> Option<usize> {
        let (start, visible) = self.view(panel);
        let mut y = panel[1] + CONTENT_TOP;
        for i in start..visible {
            let row = &self.rows[i];
            let h = row.height();
            if let Row::Buttons(labels) = row {
                let r = [panel[0] + 4.0, y, panel[2] - 8.0, h - 4.0];
                for c in 0..labels.len() {
                    if in_rect(mouse, button_row(r, labels.len(), c)) {
                        self.sel = self.row_action_start(i) + c;
                        self.ensure_visible(visible - start);
                        return Some(self.sel);
                    }
                }
            }
            y += h;
        }
        None
    }

    /// Rows visible in the panel, height-aware, shifted so the selection shows.
    fn view(&self, panel: [f32; 4]) -> (usize, usize) {
        let budget = (panel[3] - CONTENT_TOP - CONTENT_PAD).max(0.0);
        let sel_row = self.action_pos(self.sel).map(|(r, _)| r).unwrap_or(0);
        let mut start = self.scroll.min(self.rows.len());
        // Shift down until the selected row fits in the budget.
        loop {
            let mut h = 0.0;
            let mut end = start;
            while end < self.rows.len() && h + self.rows[end].height() <= budget {
                h += self.rows[end].height();
                end += 1;
            }
            if sel_row < end || start >= sel_row || start == 0 {
                return (start, end.max(start));
            }
            start += 1;
        }
    }

    fn ensure_visible(&mut self, cap: usize) {
        let Some((row, _)) = self.action_pos(self.sel) else { return };
        if row < self.scroll {
            self.scroll = row;
        } else if cap > 0 && row >= self.scroll + cap {
            self.scroll = row + 1 - cap;
        }
    }

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, panel: [f32; 4], mouse: [f32; 2]) {
        let (start, end) = self.view(panel);
        let clip = [
            panel[0] + 1.0,
            panel[1] + CONTENT_TOP,
            panel[2] - 2.0,
            (panel[3] - CONTENT_TOP - CONTENT_PAD).max(0.0),
        ];
        if d.push_clip(clip).is_err() {
            return;
        }
        let mut y = panel[1] + CONTENT_TOP;
        for i in start..end {
            match &self.rows[i] {
                Row::Label(text) => {
                    let text = fit(d, text, panel[2] - 16.0);
                    d.text(&text, [panel[0] + 8.0, y + 2.0], color(crate::themes::ThemeColor::TextMuted), shadow());
                }
                Row::Buttons(labels) => {
                    let r = [panel[0] + 4.0, y, panel[2] - 8.0, BUTTON_H - 4.0];
                    let base = self.row_action_start(i);
                    for (c, label) in labels.iter().enumerate() {
                        button(d, button_row(r, labels.len(), c), label, mouse, base + c == self.sel, true);
                    }
                }
            }
            y += self.rows[i].height();
        }
        let _ = d.pop_clip();
    }
}

/// Panel sized to a list's full content height (clamped by `panel_rect`).
pub fn list_panel(size: [f32; 2], list: &List, width: f32) -> [f32; 4] {
    let h: f32 = list.rows.iter().map(Row::height).sum();
    panel_rect(size, width, CONTENT_TOP + h + CONTENT_PAD)
}

// ---------------------------------------------------------------------------
// Shared test mock (toast.rs pattern): records fills/texts/sprites/clips.
// ---------------------------------------------------------------------------

#[cfg(test)]
pub(crate) mod mock {
    #[derive(Default)]
    pub struct MockDraw {
        pub fills: Vec<([f32; 4], u32)>,
        pub texts: Vec<(String, [f32; 2], u32)>,
        pub sprites: Vec<(String, [f32; 4], [f32; 4])>,
        pub clips: Vec<[f32; 4]>,
        pub clip_depth: usize,
        /// Set true to exercise missing-sprite fallbacks.
        pub sprite_missing: bool,
    }

    impl mod_api::DrawContext for MockDraw {
        fn size(&self) -> [f32; 2] {
            [800.0, 600.0]
        }
        fn fill(&mut self, rect: [f32; 4], argb: u32) {
            self.fills.push((rect, argb));
        }
        fn text(&mut self, text: &str, at: [f32; 2], argb: u32, _shadow: bool) {
            self.texts.push((text.to_owned(), at, argb));
        }
        fn text_width(&self, text: &str) -> f32 {
            text.chars().count() as f32 * 6.0
        }
        fn sprite(&mut self, name: &str, src: [f32; 4], dst: [f32; 4], _tint: Option<u32>) -> bool {
            self.sprites.push((name.to_owned(), src, dst));
            !self.sprite_missing
        }
        fn push_clip(&mut self, rect: [f32; 4]) -> Result<(), mod_api::GuiClipRefusal> {
            self.clips.push(rect);
            self.clip_depth += 1;
            Ok(())
        }
        fn pop_clip(&mut self) -> Result<(), mod_api::GuiClipRefusal> {
            self.clip_depth = self.clip_depth.saturating_sub(1);
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mock::MockDraw;

    fn rows() -> Vec<Row> {
        vec![
            Row::Label("head".into()),
            Row::Buttons(vec!["A".into(), "B".into()]),
            Row::Label("mid".into()),
            Row::Buttons(vec!["C".into()]),
        ]
    }

    #[test]
    fn panel_clamps_and_centers() {
        assert_eq!(panel_rect([800.0, 600.0], 360.0, 200.0), [220.0, 200.0, 360.0, 200.0]);
        let small = panel_rect([100.0, 60.0], 360.0, 200.0);
        assert_eq!(small, [12.0, 8.0, 76.0, 44.0]);
    }

    #[test]
    fn shared_controls_follow_and_restore_active_theme() {
        use crate::themes::ThemeColor as C;
        let mut theme = crate::themes::Theme::default();
        theme.colors.insert(C::PanelBackground, 0xFFFFFFFF);
        theme.colors.insert(C::ButtonBackground, 0xFF123456);
        let mut d = MockDraw::default();
        with_theme(&theme, || {
            draw_panel(&mut d, [0.0, 0.0, 100.0, 30.0]);
            button(&mut d, [0.0, 0.0, 100.0, 20.0], "Test", [-1.0, -1.0], false, true);
        });
        assert_eq!(d.fills[0].1, 0xFFFFFFFF);
        assert!(d.fills.iter().any(|(_, color)| *color == 0xFF123456));
        assert_eq!(color(C::PanelBackground), C::PanelBackground.default_argb());
    }

    #[test]
    fn buttons_match_kotlin_selection_hover_and_disabled_colors() {
        let r = [10.0, 10.0, 100.0, 20.0];
        let mut draw = MockDraw::default();
        button(&mut draw, r, "Test", [0.0, 0.0], true, true);
        assert_eq!(draw.fills[0], (r, 0xFF22334B));
        assert!(draw.fills.contains(&([10.0, 10.0, 2.0, 20.0], ACCENT)));
        draw.fills.clear();
        button(&mut draw, r, "Test", [15.0, 15.0], true, true);
        assert_eq!(draw.fills[0], (r, BTN_HOT));
        draw.fills.clear();
        button(&mut draw, r, "Test", [15.0, 15.0], false, false);
        assert_eq!(draw.fills[0], (r, 0xFF19202B));
    }

    #[test]
    fn button_row_splits_with_gaps() {
        let r = button_row([10.0, 20.0, 100.0, 20.0], 2, 0);
        assert_eq!(r, [10.0, 20.0, 49.0, 20.0]);
        assert_eq!(button_row([10.0, 20.0, 100.0, 20.0], 2, 1)[0], 61.0);
        assert_eq!(button_row([10.0, 20.0, 100.0, 20.0], 1, 0)[2], 100.0);
    }

    #[test]
    fn list_flattens_actions_and_navigates() {
        let mut l = List::new(rows());
        assert_eq!(l.actions(), 3);
        assert_eq!(l.action_pos(0), Some((1, 0)));
        assert_eq!(l.action_pos(1), Some((1, 1)));
        assert_eq!(l.action_pos(2), Some((3, 0)));
        assert_eq!(l.action_pos(3), None);
        assert_eq!(l.key("key.keyboard.down"), None);
        assert_eq!(l.sel, 1);
        assert_eq!(l.key("key.keyboard.enter"), Some(1));
        assert_eq!(l.key("key.keyboard.end"), None);
        assert_eq!(l.sel, 2);
        assert_eq!(l.key("key.keyboard.up"), None);
        assert_eq!(l.key("key.keyboard.home"), None);
        assert_eq!(l.sel, 0);
        // Clamped at both ends.
        for _ in 0..20 {
            l.key("key.keyboard.down");
        }
        assert_eq!(l.sel, 2);
        for _ in 0..20 {
            l.key("key.keyboard.up");
        }
        assert_eq!(l.sel, 0);
    }

    #[test]
    fn empty_list_enter_is_noop() {
        let mut l = List::new(vec![Row::Label("only text".into())]);
        assert_eq!(l.actions(), 0);
        assert_eq!(l.key("key.keyboard.enter"), None);
        assert_eq!(l.click([0.0, 0.0], [0.0, 0.0, 300.0, 200.0]), None);
    }

    #[test]
    fn set_rows_clamps_selection() {
        let mut l = List::new(rows());
        l.sel = 2;
        l.set_rows(vec![Row::Buttons(vec!["only".into()])]);
        assert_eq!(l.sel, 0);
        assert_eq!(l.actions(), 1);
    }

    #[test]
    fn click_hit_tests_buttons() {
        let mut l = List::new(rows());
        let panel = [0.0, 0.0, 360.0, 300.0];
        // Row 1 buttons start at y=26+14=40, height 20; two 174px buttons.
        let a = l.click([10.0, 45.0], panel);
        assert_eq!(a, Some(0));
        let b = l.click([300.0, 45.0], panel);
        assert_eq!(b, Some(1));
        assert_eq!(l.sel, 1);
        // Row 3 single button at y=26+14+24+14=78.
        assert_eq!(l.click([100.0, 82.0], panel), Some(2));
        // Text rows and padding are inert.
        assert_eq!(l.click([100.0, 30.0], panel), None);
    }

    #[test]
    fn draw_clips_and_marks_selection() {
        let l = List::new(rows());
        let panel = list_panel([800.0, 600.0], &l, 360.0);
        let mut d = MockDraw::default();
        draw_panel(&mut d, panel);
        title(&mut d, panel, "T");
        l.draw(&mut d, panel, [-100.0, -100.0]);
        assert_eq!(d.clip_depth, 0); // clips closed
        assert_eq!(d.clips.len(), 1);
        // Selected button (action 0) carries the accent bar.
        assert!(d.fills.iter().any(|(_, c)| *c == ACCENT));
        assert!(d.texts.iter().any(|(t, _, _)| t == "A"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "head"));
    }

    #[test]
    fn scroll_moves_selection() {
        let mut l = List::new(rows());
        l.scroll(-1.0);
        assert_eq!(l.sel, 1);
        l.scroll(1.0);
        assert_eq!(l.sel, 0);
        l.scroll(1.0);
        assert_eq!(l.sel, 0);
    }

    #[test]
    fn long_list_scrolls_to_selection() {
        let mut rows = Vec::new();
        for i in 0..40 {
            rows.push(Row::Label(format!("t{i}")));
            rows.push(Row::Buttons(vec![format!("b{i}")]));
        }
        let mut l = List::new(rows);
        l.key("key.keyboard.end");
        assert_eq!(l.sel, 39);
        assert!(l.scroll > 0);
        let panel = panel_rect([800.0, 600.0], 360.0, 26.0 + 40.0 * 38.0 + 8.0);
        let (start, end) = l.view(panel);
        let sel_row = l.action_pos(l.sel).unwrap().0;
        assert!(start <= sel_row && sel_row < end);
        // Draw stays clipped and balanced.
        let mut d = MockDraw::default();
        l.draw(&mut d, panel, [0.0, 0.0]);
        assert_eq!(d.clip_depth, 0);
    }

    #[test]
    fn fit_truncates_by_width() {
        let d = MockDraw::default();
        assert_eq!(fit(&d, "abcdef", 18.0), "abc"); // 6px/char
        assert_eq!(fit(&d, "ab", 100.0), "ab");
        assert_eq!(fit(&d, "abc", 0.0), "");
    }
}
