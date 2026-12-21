use super::{button, draw_panel, in_rect, panel_rect, screen_bg, title, ScreenAction, MUTED, TEXT};

pub struct TargetBlockScreen {
    id: String,
    properties: String,
    pos: [i32; 3],
    distance: String,
    biome: String,
    light: String,
    selected: usize,
    pub pending_clipboard: Option<String>,
    notice: Option<String>,
}

impl TargetBlockScreen {
    pub fn new(pos: [i32; 3], state: &str, eye: Option<[f64; 3]>, biome: Option<String>, light: Option<i32>) -> Self {
        let (id, props) = state.split_once('[').filter(|(_, p)| p.ends_with(']')).map(|(id, p)| (id, &p[..p.len()-1])).unwrap_or((state, ""));
        let mut properties: Vec<_> = props.split(',').map(str::trim).filter(|p| !p.is_empty()).collect();
        properties.sort_unstable();
        let distance = eye.map(|e| format!("{:.2}", (0..3).map(|i| (e[i] - pos[i] as f64 - 0.5).powi(2)).sum::<f64>().sqrt())).unwrap_or_else(|| "unavailable".into());
        Self { id: id.into(), properties: properties.join(", "), pos, distance, biome: biome.unwrap_or_else(|| "unavailable".into()), light: light.map(|v| v.to_string()).unwrap_or_else(|| "unavailable".into()), selected: 0, pending_clipboard: None, notice: None }
    }
    fn activate(&mut self) -> ScreenAction {
        let value = match self.selected {
            0 => self.id.clone(),
            1 => format!("{} {} {}", self.pos[0], self.pos[1], self.pos[2]),
            2 | 3 => format!("{}[{}]", self.id, self.properties),
            4 => return ScreenAction::Open("targeted_block"),
            _ => return ScreenAction::Close,
        };
        self.pending_clipboard = Some(value);
        ScreenAction::None
    }
    pub fn clipboard_result(&mut self, success: bool, value: &str) {
        self.notice = Some(if success { format!("Copied {value}") } else { "Clipboard unavailable; not copied".into() });
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => return ScreenAction::Close,
            "key.keyboard.up" => self.selected = self.selected.saturating_sub(1),
            "key.keyboard.down" => self.selected = (self.selected + 1).min(5),
            "key.keyboard.tab" => self.selected = if modifiers & 1 != 0 { self.selected.saturating_sub(1) } else { (self.selected + 1).min(5) },
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => return self.activate(),
            _ => {}
        }
        ScreenAction::None
    }
    fn rect(p: [f32; 4], row: usize) -> [f32; 4] {
        let x = p[0] + 12.0;
        let w = p[2] - 24.0;
        match row {
            0..=2 => [x + row as f32 * w / 3.0, p[1] + 100.0, w / 3.0 - 2.0, 20.0],
            3 => [x, p[1] + 124.0, w, 16.0],
            _ => [x + (row - 4) as f32 * w / 2.0, p[1] + 144.0, w / 2.0 - 2.0, 20.0],
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let p = panel_rect(size, 400.0, 260.0);
        for row in 0..6 { if in_rect(mouse, Self::rect(p, row)) { self.selected = row; return self.activate(); } }
        ScreenAction::None
    }
    pub fn ch(&mut self, _: char) {}
    pub fn scroll(&mut self, _: f64) {}
    pub fn tick(&mut self) {}
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let p = panel_rect(size, 400.0, 260.0);
        draw_panel(d, p); title(d, p, "Targeted block · inspector");
        let lines = [format!("Targeted block · {}", self.id), format!("Position: {}, {}, {} · Distance: {} blocks", self.pos[0], self.pos[1], self.pos[2], self.distance), format!("Light: {} · Biome: {}", self.light, self.biome), format!("State properties: {}", if self.properties.is_empty() { "none" } else { &self.properties })];
        for (i, line) in lines.iter().enumerate() { let line = super::fit(d, line, p[2]-24.0); d.text(&line, [p[0]+12.0, p[1]+26.0+i as f32*16.0], TEXT, false); }
        for (i, label) in ["Copy block ID", "Copy coordinates", "Copy state", "[Copy block state]", "Refresh", "Close"].iter().enumerate() { button(d, Self::rect(p, i), label, mouse, self.selected == i, true); }
        let message = self.notice.as_deref().unwrap_or("Data reflects target captured when inspector opened");
        let message = super::fit(d, message, p[2]-24.0);
        d.text(&message, [p[0]+12.0, p[1]+170.0], MUTED, false);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn controls_share_kotlin_rows() {
        let p = panel_rect([800.0, 600.0], 400.0, 260.0);
        assert_eq!(TargetBlockScreen::rect(p, 0)[1], TargetBlockScreen::rect(p, 2)[1]);
        assert_eq!(TargetBlockScreen::rect(p, 4)[1], TargetBlockScreen::rect(p, 5)[1]);
        assert!(TargetBlockScreen::rect(p, 3)[1] > TargetBlockScreen::rect(p, 0)[1]);
    }
    #[test]
    fn copies_sorted_state_and_reports_failure() {
        let mut s = TargetBlockScreen::new([-1, 64, 2], "minecraft:stairs[waterlogged=false,facing=east]", Some([0.0, 64.5, 2.5]), None, None);
        assert_eq!(s.distance, "0.50");
        s.activate(); assert_eq!(s.pending_clipboard.take().as_deref(), Some("minecraft:stairs"));
        s.selected = 1; s.activate(); assert_eq!(s.pending_clipboard.take().as_deref(), Some("-1 64 2"));
        s.selected = 2; s.activate(); assert_eq!(s.pending_clipboard.take().as_deref(), Some("minecraft:stairs[facing=east, waterlogged=false]"));
        s.clipboard_result(false, "x"); assert_eq!(s.notice.as_deref(), Some("Clipboard unavailable; not copied"));
        let mut plain = TargetBlockScreen::new([0; 3], "minecraft:stone", None, None, None);
        plain.selected = 3; plain.activate(); assert_eq!(plain.pending_clipboard.as_deref(), Some("minecraft:stone[]"));
        plain.selected = 4; assert_eq!(plain.activate(), ScreenAction::Open("targeted_block"));
    }
}
