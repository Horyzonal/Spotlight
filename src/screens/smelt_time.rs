use super::{button, draw_panel, in_rect, screen_bg, ScreenAction, MUTED, TEXT};

const SMELTERS: [(&str, i64); 3] = [("Furnace", 200), ("Smoker", 100), ("Blast furnace", 100)];

pub struct SmeltTimeScreen {
    amount: String,
    smelter: usize,
    focus: usize,
}

impl SmeltTimeScreen {
    pub fn new() -> Self { Self { amount: "1".into(), smelter: 0, focus: 0 } }
    fn count(&self) -> Option<i64> { self.amount.parse::<i32>().ok().map(|n| i64::from(n.clamp(0, 1_000_000))) }
    fn activate(&mut self, focus: usize) -> ScreenAction {
        self.focus = focus;
        match focus {
            1 => { self.smelter = (self.smelter + 1) % SMELTERS.len(); ScreenAction::None }
            2 => match self.count() {
                Some(count) => {
                    let (name, per_item) = SMELTERS[self.smelter];
                    let ticks = count * per_item;
                    let seconds = ticks / 20;
                    ScreenAction::Toast(format!("Smelting time: {count} items in {name}: {ticks} ticks ({}m {}s)", seconds / 60, seconds % 60))
                }
                None => ScreenAction::None,
            },
            3 => ScreenAction::Back,
            _ => ScreenAction::None,
        }
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.tab" => { self.focus = if modifiers & 1 != 0 { (self.focus + 3) % 4 } else { (self.focus + 1) % 4 }; ScreenAction::None }
            "key.keyboard.backspace" if self.focus == 0 => { self.amount.pop(); ScreenAction::None }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" if self.focus != 0 => self.activate(self.focus),
            _ => ScreenAction::None,
        }
    }
    pub fn ch(&mut self, c: char) { if self.focus == 0 && !c.is_control() && self.amount.len() + c.len_utf8() <= 16 { self.amount.push(c); } }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let w = (size[0] - 24.0).max(1.0);
        for (i, offset) in [28.0, 54.0, 84.0, 110.0].iter().enumerate() {
            if in_rect(mouse, [12.0, 12.0 + offset, w, 20.0]) { return self.activate(i); }
        }
        ScreenAction::None
    }
    pub fn scroll(&mut self, _: f64) {}
    pub fn tick(&mut self) {}
    pub fn draw(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = [12.0, 12.0, (size[0] - 24.0).max(1.0), (size[1] - 24.0).max(1.0)];
        draw_panel(d, panel);
        let [x, y, w, _] = panel;
        d.text("FURNACE · PROCESSING", [x + 8.0, y + 8.0], TEXT, false);
        button(d, [x, y + 28.0, w, 20.0], &format!("Quantity: {}{}", self.amount, if self.focus == 0 { "_" } else { "" }), mouse, self.focus == 0, true);
        button(d, [x, y + 54.0, w, 20.0], &format!("Smelt with: {}", SMELTERS[self.smelter].0), mouse, self.focus == 1, true);
        button(d, [x, y + 84.0, w, 20.0], "Calculate time", mouse, self.focus == 2, true);
        button(d, [x, y + 110.0, w, 20.0], "Back", mouse, self.focus == 3, true);
        let (name, per_item) = SMELTERS[self.smelter];
        let estimate = self.count().map(|count| {
            let ticks = count * per_item;
            format!("{name}: {ticks} ticks · {}s", ticks / 20)
        }).unwrap_or_else(|| "Enter a valid integer quantity".into());
        d.text(&super::fit(d, &estimate, (w - 16.0).max(0.0)), [x + 8.0, y + 146.0], MUTED, false);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn invalid_quantity_and_kotlin_input_limit() {
        let mut s = SmeltTimeScreen::new();
        for amount in ["", "1.5", "NaN", "2147483648"] {
            s.amount = amount.into();
            assert_eq!(s.count(), None);
            assert_eq!(s.activate(2), ScreenAction::None);
        }
        s.focus = 0;
        s.amount = "1234567890123456".into();
        s.ch('7');
        assert_eq!(s.amount, "1234567890123456");
    }

    #[test]
    fn calculation_cycle_and_input() {
        let mut s = SmeltTimeScreen::new();
        assert_eq!(s.activate(2), ScreenAction::Toast("Smelting time: 1 items in Furnace: 200 ticks (0m 10s)".into()));
        s.activate(1);
        s.amount = "1000001".into();
        assert_eq!(s.activate(2), ScreenAction::Toast("Smelting time: 1000000 items in Smoker: 100000000 ticks (83333m 20s)".into()));
        s.activate(1); assert_eq!(SMELTERS[s.smelter].0, "Blast furnace");
        s.activate(1); assert_eq!(SMELTERS[s.smelter].0, "Furnace");
        s.amount = "-5".into(); assert_eq!(s.count(), Some(0));
        s.amount = "2147483648".into(); assert_eq!(s.activate(2), ScreenAction::None);
        assert_eq!(s.activate(3), ScreenAction::Back);
    }
}
