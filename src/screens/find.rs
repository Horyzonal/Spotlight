use super::{draw_panel, list_panel, screen_bg, title, List, Row, ScreenAction};

pub struct FindScreen {
    pub command: &'static str,
    value: String,
    recommendation: Option<String>,
    list: List,
    pub pending: Option<String>,
}

impl FindScreen {
    pub fn new(command: &'static str) -> Self {
        Self::with_recommendation(command, None)
    }
    pub fn with_recommendation(command: &'static str, recommendation: Option<String>) -> Self {
        let mut s = Self { command, value: String::new(), recommendation, list: List::new(Vec::new()), pending: None };
        s.rebuild();
        s
    }
    fn rebuild(&mut self) {
        let mut rows = vec![
            Row::Label("Enter registry ID, e.g. minecraft:stone".into()),
            Row::Label(if self.value.is_empty() { "Type an ID".into() } else { self.value.clone() }),
        ];
        if self.value.is_empty() {
            if let Some(id) = &self.recommendation {
                rows.push(Row::Buttons(vec![format!("Recommendation: {id}")]));
            }
        }
        rows.push(Row::Label("Search loaded area; stop or view progress in Tasks.".into()));
        rows.push(Row::Buttons(vec!["Search".into(), "Back".into()]));
        self.list.set_rows(rows);
    }
    fn activate(&mut self, action: usize) -> ScreenAction {
        let suggested = self.value.is_empty() && self.recommendation.is_some();
        match (suggested, action) {
            (true, 0) => { self.value = self.recommendation.clone().unwrap(); self.rebuild(); ScreenAction::None }
            (_, n) if n == usize::from(suggested) => { self.pending = Some(self.value.clone()); ScreenAction::None }
            (_, n) if n == usize::from(suggested) + 1 => ScreenAction::Back,
            _ => ScreenAction::None,
        }
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.backspace" => { self.value.pop(); self.rebuild(); ScreenAction::None }
            "key.keyboard.space" => ScreenAction::None,
            "key.keyboard.tab" if modifiers & (2 | 4 | 8) == 0 => {
                let count = self.list.actions();
                if count > 0 { self.list.sel = if modifiers & 1 != 0 { (self.list.sel + count - 1) % count } else { (self.list.sel + 1) % count }; }
                ScreenAction::None
            }
            _ => match self.list.key(key) { Some(a) => self.activate(a), None => ScreenAction::None },
        }
    }
    pub fn ch(&mut self, c: char) {
        if !c.is_control() && self.value.len() + c.len_utf8() <= 256 { self.value.push(c); self.rebuild(); }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        match self.list.click(mouse, list_panel(size, &self.list, 400.0)) { Some(a) => self.activate(a), None => ScreenAction::None }
    }
    pub fn scroll(&mut self, delta: f64) { self.list.scroll(delta); }
    pub fn tick(&mut self) {}
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = list_panel(size, &self.list, 400.0);
        draw_panel(d, panel);
        title(d, panel, if self.command == "find_blocks" { "Find blocks" } else { "Find entities" });
        self.list.draw(d, panel, mouse);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn target_recommendation_is_explicit_and_only_for_empty_input() {
        let mut s = FindScreen::with_recommendation("find_blocks", Some("minecraft:stone".into()));
        assert!(matches!(&s.list.rows[2], Row::Buttons(labels) if labels[0] == "Recommendation: minecraft:stone"));
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.value, "minecraft:stone");
        assert!(s.pending.is_none());
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending.as_deref(), Some("minecraft:stone"));
        let mut s = FindScreen::with_recommendation("find_blocks", Some("minecraft:stone".into()));
        s.ch('d');
        assert!(s.list.rows.iter().all(|row| !matches!(row, Row::Buttons(labels) if labels.iter().any(|label| label.starts_with("Recommendation:")))));
    }

    #[test]
    fn tab_cycles_actions() {
        let mut s = FindScreen::new("find_blocks");
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.list.sel, 1);
        s.key("key.keyboard.tab", 1);
        assert_eq!(s.list.sel, 0);
        s.key("key.keyboard.tab", 4);
        assert_eq!(s.list.sel, 0);
    }

    #[test]
    fn input_and_submit() {
        let mut s = FindScreen::new("find_blocks");
        for c in "stone".chars() { s.ch(c); }
        s.key("key.keyboard.backspace", 0);
        s.ch('e');
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending.as_deref(), Some("stone"));
    }
}
