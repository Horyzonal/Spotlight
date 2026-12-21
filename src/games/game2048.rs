//! 2048: slide/merge on a 4x4 board. Port of `Game2048.kt`.

use super::{chrome, Rng};

const MAX_TILE: u32 = 1 << 30;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Dir {
    Left,
    Right,
    Up,
    Down,
}

pub struct Game2048 {
    seed: u64,
    rng: Rng,
    tiles: [u32; 16],
    score: i64,
}

impl Game2048 {
    pub fn new() -> Self {
        let mut g = Game2048 {
            seed: 0,
            rng: Rng::new(0),
            tiles: [0; 16],
            score: 0,
        };
        g.restart();
        g
    }

    /// Kotlin `initialBoard` ctor: 0 or a power of two in `2..=2^30`. No spawns.
    pub fn with_board(seed: u64, board: [u32; 16]) -> Self {
        assert!(
            board
                .iter()
                .all(|&v| v == 0 || (v >= 2 && v <= MAX_TILE && v & (v - 1) == 0)),
            "invalid tile value"
        );
        Game2048 {
            seed,
            rng: Rng::new(seed),
            tiles: board,
            score: 0,
        }
    }

    pub fn restart(&mut self) {
        self.rng = Rng::new(self.seed);
        self.tiles = [0; 16];
        self.score = 0;
        self.spawn();
        self.spawn();
    }

    pub fn won(&self) -> bool {
        self.tiles.iter().any(|&v| v >= 2048)
    }

    pub fn over(&self) -> bool {
        self.tiles.iter().all(|&v| v != 0)
            && !(0..16).any(|i| {
                self.tiles[i] < MAX_TILE
                    && ((i % 4 < 3 && self.tiles[i] == self.tiles[i + 1])
                        || (i / 4 < 3 && self.tiles[i] == self.tiles[i + 4]))
            })
    }

    pub fn move_dir(&mut self, dir: Dir) -> bool {
        let before = self.tiles;
        for line in 0..4 {
            let indices: [usize; 4] = std::array::from_fn(|offset| match dir {
                Dir::Left => line * 4 + offset,
                Dir::Right => line * 4 + 3 - offset,
                Dir::Up => offset * 4 + line,
                Dir::Down => (3 - offset) * 4 + line,
            });
            let values: Vec<u32> = indices
                .iter()
                .map(|&i| self.tiles[i])
                .filter(|&v| v != 0)
                .collect();
            let mut merged: Vec<u32> = Vec::new();
            let mut i = 0;
            while i < values.len() {
                if i + 1 < values.len() && values[i] == values[i + 1] && values[i] < MAX_TILE {
                    let v = values[i] * 2;
                    merged.push(v);
                    self.score += v as i64;
                    i += 2;
                } else {
                    merged.push(values[i]);
                    i += 1;
                }
            }
            for (k, &cell) in indices.iter().enumerate() {
                self.tiles[cell] = merged.get(k).copied().unwrap_or(0);
            }
        }
        if self.tiles == before {
            return false;
        }
        self.spawn();
        true
    }

    fn spawn(&mut self) {
        let empty: Vec<usize> = (0..16).filter(|&i| self.tiles[i] == 0).collect();
        if !empty.is_empty() {
            let cell = empty[self.rng.below(empty.len())];
            self.tiles[cell] = if self.rng.below(10) == 0 { 4 } else { 2 };
        }
    }

    pub fn key(&mut self, key: &str) -> bool {
        let dir = match key {
            "key.keyboard.left" | "key.keyboard.a" => Dir::Left,
            "key.keyboard.right" | "key.keyboard.d" => Dir::Right,
            "key.keyboard.up" | "key.keyboard.w" => Dir::Up,
            "key.keyboard.down" | "key.keyboard.s" => Dir::Down,
            "key.keyboard.r" => {
                self.restart();
                return true;
            }
            _ => return false,
        };
        self.move_dir(dir);
        true
    }

    /// 2048 is turn-based; tick only reports liveness.
    pub fn tick(&mut self) -> bool {
        !self.over()
    }

    pub fn status(&self) -> String {
        let mut s = format!("Score: {}", self.score);
        if self.won() {
            s.push_str(" — 2048 reached");
            if !self.over() {
                s.push_str(" · keep playing!");
            }
        }
        if self.over() {
            s.push_str(" — game over");
        }
        s
    }

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2]) {
        let [left, top, width, height] = chrome(d, size, &format!("2048 · Score: {}", self.score), if self.over() { if self.won() { "2048 reached · Game over" } else { "Game over" } } else if self.won() { "2048 reached · Keep playing!" } else { "Merge matching tiles to reach 2048" }, "Arrows / WASD: slide · Restart [R] · Back [Esc]", false);
        if width < 1.0 || height < 1.0 { return; }
        let size = [width, height];
        if d.push_clip([left, top, width, height]).is_err() { return; }
        let cell = (size[0] / 4.0).min(size[1] / 4.0).floor().min(76.0);
        if cell < 28.0 { d.text("Enlarge window to show board", [left, top], 0xFF9DADC3, true); let _ = d.pop_clip(); return; }
        let (ox, oy) = (left + ((size[0] - cell * 4.0) / 2.0).floor(), top);
        let gap = (cell - 2.0).max(0.0);
        for i in 0..16 {
            let (row, col) = (i / 4, i % 4);
            let x = ox + col as f32 * cell + 1.0;
            let y = oy + row as f32 * cell + 1.0;
            let v = self.tiles[i];
            d.fill([x, y, gap, gap], tile_color(v));
            if v != 0 {
                let label = v.to_string();
                let w = d.text_width(&label);
                d.text(
                    &label,
                    [x + (gap - w) / 2.0, y + gap / 2.0 - 4.0],
                    if v >= 2048 { 0xFFFFD27D } else { 0xFFF2F5FC },
                    false,
                );
            }
        }
        let _ = d.pop_clip();
    }
}

fn tile_color(v: u32) -> u32 {
    match v {
        0 => 0xFF19202B,
        1..=15 => 0xFF22334B,
        16..=127 => 0xFF293F5B,
        _ => 0xFF415877,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn board(rows: [[u32; 4]; 4]) -> [u32; 16] {
        let mut b = [0; 16];
        for r in 0..4 {
            for c in 0..4 {
                b[r * 4 + c] = rows[r][c];
            }
        }
        b
    }

    #[test]
    fn kotlin_tile_palette() {
        assert_eq!(tile_color(0), 0xFF19202B);
        assert_eq!(tile_color(8), 0xFF22334B);
        assert_eq!(tile_color(16), 0xFF293F5B);
        assert_eq!(tile_color(128), 0xFF415877);
    }

    #[test]
    fn new_spawns_two_tiles() {
        let g = Game2048::new();
        assert_eq!(g.tiles.iter().filter(|&&v| v != 0).count(), 2);
        assert_eq!(g.score, 0);
        assert!(!g.over());
    }

    #[test]
    fn merge_left_scores_and_spawns_one() {
        let mut g = Game2048::with_board(0, board([[2, 2, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        assert!(g.move_dir(Dir::Left));
        assert_eq!(g.tiles[0], 4);
        assert_eq!(g.score, 4);
        assert_eq!(g.tiles.iter().filter(|&&v| v != 0).count(), 2); // merged + spawn
    }

    #[test]
    fn no_double_merge() {
        let mut g = Game2048::with_board(0, board([[4, 2, 2, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        assert!(g.move_dir(Dir::Left));
        assert_eq!(g.tiles[0], 4);
        assert_eq!(g.tiles[1], 4);
        assert_eq!(g.score, 4);
    }

    #[test]
    fn merge_right_up_down() {
        let mut g = Game2048::with_board(0, board([[0, 0, 2, 2], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        g.move_dir(Dir::Right);
        assert_eq!(g.tiles[3], 4);

        let mut g = Game2048::with_board(0, board([[2, 0, 0, 0], [2, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        g.move_dir(Dir::Up);
        assert_eq!(g.tiles[0], 4);

        let mut g = Game2048::with_board(0, board([[0, 0, 0, 0], [0, 0, 0, 0], [2, 0, 0, 0], [2, 0, 0, 0]]));
        g.move_dir(Dir::Down);
        assert_eq!(g.tiles[12], 4);
    }

    #[test]
    fn no_move_means_no_spawn() {
        let b = board([[2, 4, 2, 4], [4, 2, 4, 2], [2, 4, 2, 4], [4, 2, 4, 2]]);
        let mut g = Game2048::with_board(0, b);
        assert!(!g.move_dir(Dir::Left));
        assert_eq!(g.tiles, b);
        assert!(g.over());
        assert!(!g.tick());
    }

    #[test]
    fn max_tile_does_not_merge() {
        let mut g = Game2048::with_board(0, board([[MAX_TILE, MAX_TILE, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        assert!(!g.move_dir(Dir::Left));
        assert_eq!(g.tiles[0], MAX_TILE);
        assert_eq!(g.tiles[1], MAX_TILE);
    }

    #[test]
    fn won_at_2048_game_continues() {
        let mut g = Game2048::with_board(0, board([[2048, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        assert!(g.won());
        assert!(!g.over());
        assert!(g.tick());
    }

    #[test]
    fn status_reports_win_even_after_game_over() {
        let g = Game2048::with_board(0, board([[2048, 2, 4, 2], [2, 4, 2, 4], [4, 2, 4, 2], [2, 4, 2, 4]]));
        assert!(g.over());
        assert!(g.status().contains("2048 reached"));
        assert!(g.status().contains("game over"));
        assert!(!g.status().contains("keep playing"));
    }

    #[test]
    fn restart_resets() {
        let mut g = Game2048::new();
        g.score = 999;
        assert!(g.key("key.keyboard.r"));
        assert_eq!(g.score, 0);
        assert_eq!(g.tiles.iter().filter(|&&v| v != 0).count(), 2);
    }

    #[test]
    fn keys_route() {
        let mut g = Game2048::with_board(0, board([[2, 2, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]));
        assert!(g.key("key.keyboard.a"));
        assert_eq!(g.tiles[0], 4);
        assert!(!g.key("key.keyboard.escape"));
    }
}
