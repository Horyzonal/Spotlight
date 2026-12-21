//! Dino runner: jump/duck past scrolling obstacles. Port of `DinoGame.kt`.

use super::{chrome, Rng, BG};

pub const WIDTH: f64 = 320.0;
pub const HEIGHT: f64 = 100.0;
const PLAYER_X: f64 = 38.0;
const PLAYER_WIDTH: f64 = 18.0;
const MAX_SPEED: f64 = 8.0;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Rock,
    TallRock,
    Glider,
}

impl Kind {
    const ALL: [Kind; 3] = [Kind::Rock, Kind::TallRock, Kind::Glider];

    fn width(self) -> f64 {
        match self {
            Kind::Rock => 14.0,
            Kind::TallRock => 18.0,
            Kind::Glider => 24.0,
        }
    }

    fn bottom(self) -> f64 {
        match self {
            Kind::Glider => 23.0,
            _ => 0.0,
        }
    }

    fn height(self) -> f64 {
        match self {
            Kind::Rock => 22.0,
            Kind::TallRock => 30.0,
            Kind::Glider => 12.0,
        }
    }
}

#[derive(Clone, Copy)]
pub struct Obstacle {
    pub x: f64,
    pub kind: Kind,
}

pub struct DinoGame {
    seed: u64,
    rng: Rng,
    hazards: Vec<Obstacle>,
    altitude: f64,
    velocity: f64,
    ducking: bool,
    score: i64,
    passed: u32,
    paused: bool,
    over: bool,
    spawn_ticks: i32,
}

impl DinoGame {
    pub fn new() -> Self {
        let mut g = DinoGame {
            seed: 0,
            rng: Rng::new(0),
            hazards: Vec::new(),
            altitude: 0.0,
            velocity: 0.0,
            ducking: false,
            score: 0,
            passed: 0,
            paused: false,
            over: false,
            spawn_ticks: 35,
        };
        g.restart();
        g
    }

    pub fn restart(&mut self) {
        self.rng = Rng::new(self.seed);
        self.hazards.clear();
        self.altitude = 0.0;
        self.velocity = 0.0;
        self.ducking = false;
        self.score = 0;
        self.passed = 0;
        self.paused = false;
        self.over = false;
        self.spawn_ticks = 35;
    }

    fn speed(&self) -> f64 {
        (4.0 + self.score as f64 / 400.0).min(MAX_SPEED)
    }

    fn player_height(&self) -> f64 {
        if self.ducking {
            18.0
        } else {
            34.0
        }
    }

    fn jump(&mut self) -> bool {
        if self.paused || self.over || self.altitude != 0.0 || self.velocity != 0.0 || self.ducking {
            return false;
        }
        self.velocity = 10.0;
        true
    }

    fn set_ducking(&mut self, value: bool) {
        if !self.over {
            self.ducking = value;
        }
    }

    fn hits(&self, o: &Obstacle) -> bool {
        PLAYER_X < o.x + o.kind.width()
            && PLAYER_X + PLAYER_WIDTH > o.x
            && self.altitude < o.kind.bottom() + o.kind.height()
            && self.altitude + self.player_height() > o.kind.bottom()
    }

    pub fn key(&mut self, key: &str) -> bool {
        match key {
            "key.keyboard.space" | "key.keyboard.up" => {
                self.jump();
            }
            "key.keyboard.down" => self.set_ducking(true),
            "key.keyboard.p" => {
                if !self.over {
                    self.paused = !self.paused;
                }
            }
            "key.keyboard.r" => self.restart(),
            _ => return false,
        }
        true
    }

    pub fn key_release(&mut self, key: &str) {
        if key == "key.keyboard.down" { self.set_ducking(false); }
    }

    /// One client tick; false once the game is over.
    pub fn tick(&mut self) -> bool {
        if !self.paused && !self.over {
            self.step();
        }
        !self.over
    }

    fn step(&mut self) {
        if self.velocity != 0.0 || self.altitude > 0.0 {
            self.altitude = (self.altitude + self.velocity).max(0.0);
            self.velocity = if self.altitude == 0.0 {
                0.0
            } else {
                self.velocity - 0.9
            };
        }
        let distance = self.speed();
        for h in &mut self.hazards {
            h.x -= distance;
        }
        self.spawn_ticks -= 1;
        if self.spawn_ticks <= 0 {
            let kind = if self.score < 200 {
                Kind::Rock
            } else {
                Kind::ALL[self.rng.below(Kind::ALL.len())]
            };
            self.hazards.push(Obstacle { x: WIDTH, kind });
            self.spawn_ticks = 35 + self.rng.below(16) as i32;
        }
        if self.hazards.iter().any(|h| self.hits(h)) {
            self.over = true;
            return;
        }
        let cleared = self
            .hazards
            .iter()
            .filter(|h| h.x + h.kind.width() < 0.0)
            .count() as u32;
        self.hazards.retain(|h| h.x + h.kind.width() >= 0.0);
        self.passed += cleared;
        self.score += 1 + cleared as i64 * 25;
    }

    pub fn status(&self) -> String {
        let mut s = format!("Score: {}", self.score);
        if self.over {
            s.push_str(" — game over");
        } else if self.paused {
            s.push_str(" (paused)");
        } else {
            s.push_str(&format!(" · Speed: {:.1}", self.speed()));
        }
        s
    }

    pub fn over(&self) -> bool {
        self.over
    }

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2]) {
        let [left, top, width, height] = chrome(d, size, &format!("Dino Runner · Score: {}", self.score), &if self.over { "Game over · R: restart".into() } else if self.paused { "Paused · P: resume".into() } else { format!("Jump rocks · Duck gliders · Speed: {:.1}", self.speed()) }, "Space / Up: jump · Hold Down: duck · P: pause / resume · R: restart · Esc: back", false);
        if width < 1.0 || height < 1.0 { return; }
        let size = [width, height];
        if d.push_clip([left, top, width, height]).is_err() { return; }
        let s = (size[0] / WIDTH as f32).min(size[1] / HEIGHT as f32).min(2.0);
        let ox = left + (size[0] - WIDTH as f32 * s) / 2.0;
        let oy = top;
        if s < 0.5 { d.text("Enlarge window to show track", [left, top], 0xFF9DADC3, true); let _ = d.pop_clip(); return; }
        d.fill([ox, oy, WIDTH as f32 * s, HEIGHT as f32 * s], BG);
        // Field coords: x right, `bottom` = height above the ground line.
        let rect = |x: f64, bottom: f64, w: f64, h: f64| {
            [
                ox + x as f32 * s,
                oy + (HEIGHT - bottom - h) as f32 * s,
                w as f32 * s,
                h as f32 * s,
            ]
        };
        d.fill(rect(0.0, 0.0, WIDTH, 1.0), 0xFF415877);
        for i in 0..16 {
            let x = (i as f64 * 23.0 - (self.score % 23) as f64 + WIDTH) % WIDTH;
            d.fill(rect(x, 3.0, 5.0, 1.0), 0xFF415877);
        }
        let x = PLAYER_X;
        let y = self.altitude;
        let h = self.player_height();
        let stride = if y > 0.0 || self.paused || self.over || self.score / 3 % 2 == 0 { 0.0 } else { 2.0 };
        for (x, y, w, h, color) in [
            (x + 3.0, y + 6.0, 12.0, h - 12.0, 0xFF81B8FF),
            (x + 8.0, y + h - 10.0, 10.0, 8.0, 0xFF81B8FF),
            (x + 4.0, y + h - 2.0, 8.0, 2.0, 0xFFFFD27D),
            (x, y + 8.0, 5.0, 5.0, 0xFF81B8FF),
            (x + 14.0, y + h - 6.0, 2.0, 2.0, 0xFF19202B),
            (x + 3.0, y + stride, 4.0, 6.0, 0xFFF2F5FC),
            (x + 11.0, y + 2.0 - stride, 4.0, 6.0, 0xFFF2F5FC),
        ] {
            d.fill(rect(x, y, w, h), color);
        }
        let clipped = d.push_clip([ox, oy, WIDTH as f32 * s, HEIGHT as f32 * s]).is_ok();
        for obstacle in &self.hazards {
            let x = obstacle.x;
            let kind = obstacle.kind;
            if kind == Kind::Glider {
                d.fill(rect(x, kind.bottom() + 4.0, kind.width(), 4.0), 0xFFFFD27D);
                d.fill(rect(x + 6.0, kind.bottom(), 5.0, kind.height()), 0xFFFFD27D);
                d.fill(rect(x + 16.0, kind.bottom() + 2.0, 5.0, 8.0), 0xFFFFD27D);
            } else {
                d.fill(rect(x, 0.0, kind.width(), kind.height() - 5.0), 0xFFFFC0A0);
                d.fill(rect(x + 3.0, kind.height() - 5.0, kind.width() - 6.0, 5.0), 0xFFFFC0A0);
                d.fill(rect(x + 4.0, 5.0, 2.0, kind.height() - 12.0), 0xFF415877);
            }
        }
        if clipped { let _ = d.pop_clip(); }
        let _ = d.pop_clip();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jump_arc_lands() {
        let mut g = DinoGame::new();
        assert!(g.jump());
        assert!(!g.jump()); // airborne
        g.tick();
        assert_eq!(g.altitude, 10.0);
        for _ in 0..40 {
            g.tick();
        }
        assert_eq!(g.altitude, 0.0);
        assert_eq!(g.velocity, 0.0);
        assert!(g.jump());
    }

    #[test]
    fn rock_hits_ground_player() {
        let mut g = DinoGame::new();
        g.hazards.push(Obstacle { x: 40.0, kind: Kind::Rock });
        assert!(!g.tick());
        assert!(g.over());
    }

    #[test]
    fn duck_passes_glider_stand_hits() {
        let mut g = DinoGame::new();
        g.hazards.push(Obstacle { x: 40.0, kind: Kind::Glider });
        g.set_ducking(true);
        assert!(g.tick());
        assert!(!g.over());

        let mut g2 = DinoGame::new();
        g2.hazards.push(Obstacle { x: 40.0, kind: Kind::Glider });
        assert!(!g2.tick());
    }

    #[test]
    fn jump_clears_rock() {
        let mut g = DinoGame::new();
        g.hazards.push(Obstacle { x: 70.0, kind: Kind::Rock });
        g.jump();
        for _ in 0..12 {
            g.tick();
        }
        assert!(!g.over());
    }

    #[test]
    fn passed_obstacle_scores() {
        let mut g = DinoGame::new();
        g.hazards.push(Obstacle { x: -20.0, kind: Kind::Rock });
        g.tick();
        assert_eq!(g.passed, 1);
        assert_eq!(g.score, 26);
        assert!(g.hazards.is_empty());
    }

    #[test]
    fn status_shows_speed_only_while_playing() {
        let mut g = DinoGame::new();
        assert!(g.status().contains("Speed: 4.0"));
        g.paused = true;
        assert!(!g.status().contains("Speed:"));
        g.over = true;
        assert!(g.status().contains("game over"));
        assert!(!g.status().contains("Speed:"));
    }

    #[test]
    fn speed_caps() {
        let mut g = DinoGame::new();
        assert_eq!(g.speed(), 4.0);
        g.score = 10000;
        assert_eq!(g.speed(), MAX_SPEED);
    }

    #[test]
    fn early_spawns_are_rocks() {
        let mut g = DinoGame::new();
        g.spawn_ticks = 1;
        g.tick();
        assert_eq!(g.hazards.len(), 1);
        assert_eq!(g.hazards[0].kind, Kind::Rock);
        assert_eq!(g.hazards[0].x, WIDTH); // spawned after the move phase
        assert!((35..51).contains(&g.spawn_ticks));
    }

    #[test]
    fn pause_and_restart() {
        let mut g = DinoGame::new();
        assert!(g.key("key.keyboard.p"));
        for _ in 0..10 {
            assert!(g.tick());
        }
        assert_eq!(g.score, 0);
        assert!(g.key("key.keyboard.p"));
        g.tick();
        assert_eq!(g.score, 1);
        assert!(g.key("key.keyboard.r"));
        assert_eq!(g.score, 0);
        assert!(g.hazards.is_empty());
        assert!(!g.over());
    }

    #[test]
    fn duck_blocks_jump_until_release() {
        let mut g = DinoGame::new();
        assert!(g.key("key.keyboard.down"));
        assert!(g.ducking);
        assert!(!g.jump());
        assert!(g.key("key.keyboard.down"));
        assert!(g.ducking);
        g.key_release("key.keyboard.down");
        assert!(!g.ducking);
        assert!(g.jump());
    }

    #[test]
    fn over_blocks_input() {
        let mut g = DinoGame::new();
        g.over = true;
        assert!(!g.jump());
        g.set_ducking(true);
        assert!(!g.ducking);
        assert!(!g.tick());
    }
}
