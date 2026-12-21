//! Snake: grid movement, growth, wall/self collision. Port of `SnakeGame.kt`.

use super::{chrome, Rng, BG};

pub const WIDTH: usize = 20;
pub const HEIGHT: usize = 16;
const MOVE_TICKS: u32 = 4;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Dir {
    Up,
    Down,
    Left,
    Right,
}

impl Dir {
    fn delta(self) -> [i32; 2] {
        match self {
            Dir::Up => [0, -1],
            Dir::Down => [0, 1],
            Dir::Left => [-1, 0],
            Dir::Right => [1, 0],
        }
    }
}

pub struct SnakeGame {
    seed: u64,
    width: usize,
    height: usize,
    rng: Rng,
    /// Head first.
    body: Vec<[i32; 2]>,
    food: Option<[i32; 2]>,
    dir: Dir,
    pending: Dir,
    ticks: u32,
    score: u32,
    paused: bool,
    over: bool,
    won: bool,
}

impl SnakeGame {
    pub fn new() -> Self {
        Self::with_size(0, WIDTH, HEIGHT)
    }

    /// Kotlin `require(width in 4..100 && height in 2..100)`.
    pub fn with_size(seed: u64, width: usize, height: usize) -> Self {
        assert!(
            (4..=100).contains(&width) && (2..=100).contains(&height),
            "board size out of range"
        );
        let mut g = SnakeGame {
            seed,
            width,
            height,
            rng: Rng::new(seed),
            body: Vec::new(),
            food: None,
            dir: Dir::Right,
            pending: Dir::Right,
            ticks: 0,
            score: 0,
            paused: false,
            over: false,
            won: false,
        };
        g.restart();
        g
    }

    pub fn restart(&mut self) {
        self.rng = Rng::new(self.seed);
        let (x, y) = ((self.width / 2) as i32, (self.height / 2) as i32);
        self.body = vec![[x, y], [x - 1, y], [x - 2, y]];
        self.dir = Dir::Right;
        self.pending = Dir::Right;
        self.ticks = 0;
        self.score = 0;
        self.paused = false;
        self.over = false;
        self.won = false;
        self.spawn_food();
    }

    /// One turn per move tick; reversals rejected.
    fn turn(&mut self, next: Dir) -> bool {
        let [dx, dy] = self.dir.delta();
        let [nx, ny] = next.delta();
        if self.paused
            || self.over
            || self.pending != self.dir
            || next == self.dir
            || (nx == -dx && ny == -dy)
        {
            return false;
        }
        self.pending = next;
        true
    }

    pub fn key(&mut self, key: &str) -> bool {
        let dir = match key {
            "key.keyboard.up" | "key.keyboard.w" => Dir::Up,
            "key.keyboard.down" | "key.keyboard.s" => Dir::Down,
            "key.keyboard.left" | "key.keyboard.a" => Dir::Left,
            "key.keyboard.right" | "key.keyboard.d" => Dir::Right,
            "key.keyboard.p" => {
                if !self.over {
                    self.paused = !self.paused;
                }
                return true;
            }
            "key.keyboard.r" => {
                self.restart();
                return true;
            }
            _ => return false,
        };
        self.turn(dir);
        true
    }

    /// One client tick; false once the game is over.
    pub fn tick(&mut self) -> bool {
        if !self.paused && !self.over {
            self.ticks += 1;
            if self.ticks >= MOVE_TICKS {
                self.ticks = 0;
                self.step();
            }
        }
        !self.over
    }

    fn step(&mut self) {
        self.dir = self.pending;
        let [dx, dy] = self.dir.delta();
        let head = self.body[0];
        let next = [head[0] + dx, head[1] + dy];
        let grows = self.food == Some(next);
        // The tail vacates its cell unless we grow into it.
        let checked = self.body.len() - usize::from(!grows);
        if next[0] < 0
            || next[0] >= self.width as i32
            || next[1] < 0
            || next[1] >= self.height as i32
            || self.body[..checked].contains(&next)
        {
            self.over = true;
            return;
        }
        self.body.insert(0, next);
        if grows {
            self.score += 1;
            self.spawn_food();
        } else {
            self.body.pop();
        }
    }

    fn spawn_food(&mut self) {
        let mut free = Vec::new();
        for y in 0..self.height as i32 {
            for x in 0..self.width as i32 {
                if !self.body.contains(&[x, y]) {
                    free.push([x, y]);
                }
            }
        }
        self.won = free.is_empty();
        self.over = self.won;
        self.food = if free.is_empty() {
            None
        } else {
            Some(free[self.rng.below(free.len())])
        };
    }

    pub fn status(&self) -> String {
        let mut s = format!("Score: {}", self.score);
        if self.won {
            s.push_str(" — you win!");
        } else if self.over {
            s.push_str(" — game over");
        } else if self.paused {
            s.push_str(" (paused)");
        }
        s
    }

    pub fn over(&self) -> bool {
        self.over
    }

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2]) {
        let [left, top, width, height] = chrome(d, size, &format!("Snake · Score: {}", self.score), if self.won { "Board filled · You win! · R: restart" } else if self.over { "Game over · R: restart" } else if self.paused { "Paused · P: resume" } else { "Eat food, avoid walls and yourself" }, "Arrows / WASD: turn · P: pause / resume · R: restart · Esc: back", false);
        if width < 1.0 || height < 1.0 { return; }
        let size = [width, height];
        if d.push_clip([left, top, width, height]).is_err() { return; }
        let cell = (size[0] / self.width as f32).min(size[1] / self.height as f32).floor().min(18.0);
        if cell < 3.0 { d.text("Enlarge window to show board", [left, top], 0xFF9DADC3, true); let _ = d.pop_clip(); return; }
        let (ox, oy) = (left + ((size[0] - cell * self.width as f32) / 2.0).floor(), top);
        d.fill([ox - 1.0, oy - 1.0, cell * self.width as f32 + 2.0, cell * self.height as f32 + 2.0], 0xFF415877);
        d.fill(
            [ox, oy, cell * self.width as f32, cell * self.height as f32],
            BG,
        );
        let gap = (cell - 1.0).max(0.0);
        let cell_rect = |c: [i32; 2]| {
            [
                ox + c[0] as f32 * cell,
                oy + c[1] as f32 * cell,
                gap,
                gap,
            ]
        };
        if let Some(f) = self.food {
            d.fill(cell_rect(f), 0xFFFFD27D);
        }
        for (i, part) in self.body.iter().enumerate() {
            d.fill(
                cell_rect(*part),
                if i == 0 { 0xFFF2F5FC } else { 0xFF81B8FF },
            );
        }
        let _ = d.pop_clip();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn steps(g: &mut SnakeGame, n: usize) {
        for _ in 0..n {
            g.tick();
        }
    }

    #[test]
    fn start_state() {
        let g = SnakeGame::new();
        assert_eq!(g.body.len(), 3);
        assert_eq!(g.body[0], [10, 8]);
        assert_eq!(g.dir, Dir::Right);
        assert_eq!(g.score, 0);
        assert!(!g.over());
        assert!(!g.body.contains(&g.food.unwrap()));
    }

    #[test]
    fn moves_every_four_ticks() {
        let mut g = SnakeGame::new();
        g.food = Some([0, 0]);
        steps(&mut g, 3);
        assert_eq!(g.body[0], [10, 8]);
        g.tick();
        assert_eq!(g.body[0], [11, 8]);
        assert_eq!(g.body.len(), 3);
    }

    #[test]
    fn eats_grows_scores() {
        let mut g = SnakeGame::new();
        g.food = Some([11, 8]);
        steps(&mut g, 4);
        assert_eq!(g.score, 1);
        assert_eq!(g.body.len(), 4);
        assert_eq!(g.body[0], [11, 8]);
        assert!(!g.body.contains(&g.food.unwrap()));
    }

    #[test]
    fn wall_kills() {
        let mut g = SnakeGame::new();
        g.food = Some([0, 0]);
        steps(&mut g, 4 * 10);
        assert!(g.over());
        assert!(!g.won);
        assert!(!g.tick());
    }

    #[test]
    fn self_collision_kills() {
        let mut g = SnakeGame::new();
        g.food = Some([0, 0]);
        g.body = vec![[5, 5], [4, 5], [4, 6], [5, 6], [6, 6], [6, 5]];
        assert!(g.turn(Dir::Down));
        steps(&mut g, 4);
        assert!(g.over());
    }

    #[test]
    fn moving_into_vacating_tail_is_legal() {
        let mut g = SnakeGame::new();
        g.food = Some([0, 0]);
        g.body = vec![[5, 5], [4, 5], [4, 6], [5, 6]];
        assert!(g.turn(Dir::Down));
        steps(&mut g, 4);
        assert!(!g.over());
        assert_eq!(g.body[0], [5, 6]);
    }

    #[test]
    fn reversal_and_double_turn_rejected() {
        let mut g = SnakeGame::new();
        assert!(!g.turn(Dir::Left));
        assert!(g.turn(Dir::Up));
        assert!(!g.turn(Dir::Left)); // one turn per move tick
        steps(&mut g, 4);
        assert!(g.turn(Dir::Left));
    }

    #[test]
    fn pause_freezes_and_restart_resets() {
        let mut g = SnakeGame::new();
        g.food = Some([0, 0]);
        assert!(g.key("key.keyboard.p"));
        steps(&mut g, 8);
        assert_eq!(g.body[0], [10, 8]);
        assert!(g.tick()); // paused is not over
        assert!(g.key("key.keyboard.p"));
        g.score = 9;
        g.over = true;
        assert!(g.key("key.keyboard.r"));
        assert_eq!(g.score, 0);
        assert!(!g.over());
        assert_eq!(g.body.len(), 3);
    }

    #[test]
    fn win_when_board_full() {
        let mut g = SnakeGame::with_size(0, 4, 2);
        g.body = vec![[0, 0], [1, 0], [2, 0], [3, 0], [0, 1], [1, 1], [2, 1]];
        g.spawn_food();
        assert_eq!(g.food, Some([3, 1]));
        assert!(!g.won);
        g.body.push([3, 1]);
        g.spawn_food();
        assert!(g.won && g.over());
        assert_eq!(g.food, None);
    }

    #[test]
    fn food_always_on_free_cell() {
        for seed in 0..25 {
            let g = SnakeGame::with_size(seed, 20, 16);
            assert!(!g.body.contains(&g.food.unwrap()));
        }
    }

    #[test]
    fn keys_route() {
        let mut g = SnakeGame::new();
        assert!(g.key("key.keyboard.w"));
        assert_eq!(g.pending, Dir::Up);
        assert!(!g.key("key.keyboard.escape"));
    }
}
