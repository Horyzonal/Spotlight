use super::{button, draw_panel, in_rect, panel_rect, screen_bg, title, ScreenAction, MUTED, TEXT};

fn loaded_target<T>(loaded: bool, read: impl FnOnce() -> Option<T>) -> Option<T> {
    if loaded { read() } else { None }
}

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
    facts: Vec<(String, String)>,
    icons: (Option<mod_api::ItemStack>, Option<mod_api::ItemStack>),
}

impl TargetBlockScreen {
    pub fn new(pos: [i32; 3], state: &str, eye: Option<[f64; 3]>, biome: Option<String>, light: Option<i32>) -> Self {
        let (id, props) = state.split_once('[').filter(|(_, p)| p.ends_with(']')).map(|(id, p)| (id, &p[..p.len()-1])).unwrap_or((state, ""));
        let mut properties: Vec<_> = props.split(',').map(str::trim).filter(|p| !p.is_empty()).collect();
        properties.sort_unstable();
        let distance = eye.map(|e| format!("{:.2}", (0..3).map(|i| (e[i] - pos[i] as f64 - 0.5).powi(2)).sum::<f64>().sqrt())).unwrap_or_else(|| "unavailable".into());
        Self { id: id.into(), properties: properties.join(", "), pos, distance, biome: biome.unwrap_or_else(|| "unavailable".into()), light: light.map(|v| v.to_string()).unwrap_or_else(|| "unavailable".into()), selected: 0, pending_clipboard: None, notice: None, facts: Vec::new(), icons: (None, None) }
    }
    /// Refresh positional metadata at the captured target, never at the player's position.
    pub fn sync_host(&mut self, host: &dyn mod_api::ClientHost) {
        self.facts.clear();
        self.icons = (None, None);
        self.biome = "unavailable".into();
        self.light = "unavailable".into();
        let level = host.local_player().and_then(|p| p.level(host));
        let Some(level) = loaded_target(level.is_some_and(|level| level.is_loaded(host, self.pos)), || level) else {
            self.notice = Some("Target unavailable or unloaded; captured state retained".into());
            return;
        };
        self.biome = level.biome_at(host, self.pos).unwrap_or_else(|| "unavailable".into());
        self.light = level.brightness(host, mod_api::LightLayer::Block, self.pos)
            .filter(|n| (0..=15).contains(n)).map(|n| n.to_string()).unwrap_or_else(|| "unavailable".into());
        self.icons = super::fill::block_icon(host, &self.id);
        if let Some(stack) = &self.icons.0 {
            self.facts = crate::palette_model::item_facts::ItemFacts::read(host, stack).cards;
        }
        if self.notice.as_deref() == Some("Target unavailable or unloaded; captured state retained") { self.notice = None; }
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
        if let Some(stack) = &self.icons.0 { d.item_stack(stack, [p[0]+p[2]-32.0, p[1]+4.0], 16.0); }
        if let Some(stack) = &self.icons.1 { d.item_stack(stack, [p[0]+p[2]-24.0, p[1]+12.0], 8.0); }
        d.text("Default block facts (not captured state overrides)", [p[0]+12.0, p[1]+188.0], MUTED, false);
        for (i, (label, value)) in self.facts.iter().filter(|(label, _)| matches!(label.as_str(), "Hardness" | "Blast resistance" | "Light emission" | "Piston" | "Harvest" | "Minimum tier")).take(6).enumerate() {
            let width = (p[2]-24.0) / 2.0;
            d.text(&super::fit(d, &format!("{label}: {value}"), width-4.0), [p[0]+12.0+(i%2) as f32*width, p[1]+202.0+(i/2) as f32*14.0], MUTED, false);
        }
        let message = self.notice.as_deref().unwrap_or("Data reflects target captured when inspector opened");
        let message = super::fit(d, message, p[2]-24.0);
        d.text(&message, [p[0]+12.0, p[1]+170.0], MUTED, false);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    struct UnknownHost;
    impl mod_api::Host for UnknownHost {}
    mod_api::impl_host_areas!(UnknownHost);
    impl mod_api::ClientHost for UnknownHost {}
    impl mod_api::prelude::MenusClientHost for UnknownHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
    }
    mod_api::impl_client_host_areas!(UnknownHost, except(menus));

    #[test]
    fn unloaded_target_never_reads_metadata_and_clears_stale_facts() {
        assert_eq!(loaded_target::<()>(false, || panic!("unloaded target read")), None);
        let mut s = TargetBlockScreen::new([0, 64, 0], "mod:unknown", None, Some("old biome".into()), Some(15));
        s.facts.push(("old".into(), "stale".into()));
        s.sync_host(&UnknownHost);
        assert!(s.facts.is_empty());
        assert!(s.icons.0.is_none() && s.icons.1.is_none());
        assert_eq!(s.biome, "unavailable");
        assert_eq!(s.light, "unavailable");
        assert_eq!(s.id, "mod:unknown");
        assert!(s.notice.as_deref().unwrap().contains("unloaded"));
    }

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
