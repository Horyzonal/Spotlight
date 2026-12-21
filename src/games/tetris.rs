//! Tetris: 7-bag randomizer, rotation kicks, line clears. Port of `TetrisGame.kt`.

use super::{chrome, Rng, BG};

pub const WIDTH: usize = 10;
pub const HEIGHT: usize = 20;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Piece {
    I,
    O,
    T,
    S,
    Z,
    J,
    L,
}

/// Ordinal order; board tiles store `ordinal + 1`, 0 = empty.
pub const PIECES: [Piece; 7] = [
    Piece::I,
    Piece::O,
    Piece::T,
    Piece::S,
    Piece::Z,
    Piece::J,
    Piece::L,
];

const CLEAR_SCORE: [i64; 5] = [0, 100, 300, 500, 800];

impl Piece {
    fn shape(self) -> [(i32, i32); 4] {
        match self {
            Piece::I => [(0, 1), (1, 1), (2, 1), (3, 1)],
            Piece::O => [(1, 0), (2, 0), (1, 1), (2, 1)],
            Piece::T => [(1, 0), (0, 1), (1, 1), (2, 1)],
            Piece::S => [(1, 0), (2, 0), (0, 1), (1, 1)],
            Piece::Z => [(0, 0), (1, 0), (1, 1), (2, 1)],
            Piece::J => [(0, 0), (0, 1), (1, 1), (2, 1)],
            Piece::L => [(2, 0), (0, 1), (1, 1), (2, 1)],
        }
    }

    fn size(self) -> i32 {
        match self {
            Piece::I | Piece::O => 4,
            _ => 3,
        }
    }

    fn color(self) -> u32 {
        match self {
            Piece::I => 0xFF81B8FF,
            Piece::O => 0xFFFFD27D,
            Piece::T => 0xFFFFC0A0,
            Piece::S => 0xFF9DADC3,
            Piece::Z => 0xFFFFA49A,
            Piece::J => 0xFFE0AA85,
            Piece::L => 0xFFF2F5FC,
        }
    }

    /// Kotlin rotates `(x, y) -> (size - 1 - y, x)`; O never rotates.
    fn cells(self, rotation: i32) -> [(i32, i32); 4] {
        let mut c = self.shape();
        if self != Piece::O {
            let s = self.size();
            for _ in 0..rotation.rem_euclid(4) {
                c = c.map(|(x, y)| (s - 1 - y, x));
            }
        }
        c
    }
}

pub struct TetrisGame {
    seed: u64,
    rng: Rng,
    tiles: [u8; WIDTH * HEIGHT],
    bag: Vec<Piece>,
    piece: Piece,
    next_piece: Piece,
    x: i32,
    y: i32,
    rotation: i32,
    score: i64,
    lines: i32,
    paused: bool,
    over: bool,
    ticks: u32,
}

impl TetrisGame {
    pub fn new() -> Self {
        Self::with_board(0, [0; WIDTH * HEIGHT])
    }

    /// Kotlin `initialBoard` ctor: values must be `0..=7`.
    pub fn with_board(seed: u64, board: [u8; WIDTH * HEIGHT]) -> Self {
        assert!(board.iter().all(|&v| v <= 7), "board values must be 0..=7");
        let mut g = TetrisGame {
            seed,
            rng: Rng::new(seed),
            tiles: [0; WIDTH * HEIGHT],
            bag: Vec::new(),
            piece: Piece::I,
            next_piece: Piece::I,
            x: 3,
            y: 0,
            rotation: 0,
            score: 0,
            lines: 0,
            paused: false,
            over: false,
            ticks: 0,
        };
        g.restart();
        g.tiles = board;
        g.over = !g.can_place(g.piece, g.x, g.y, g.rotation);
        g
    }

    pub fn restart(&mut self) {
        self.rng = Rng::new(self.seed);
        self.tiles = [0; WIDTH * HEIGHT];
        self.bag.clear();
        self.score = 0;
        self.lines = 0;
        self.over = false;
        self.paused = false;
        self.ticks = 0;
        self.next_piece = self.draw_piece();
        self.spawn();
    }

    fn draw_piece(&mut self) -> Piece {
        if self.bag.is_empty() {
            self.bag = PIECES.to_vec();
            self.rng.shuffle(&mut self.bag);
        }
        self.bag.pop().unwrap()
    }

    fn can_place(&self, piece: Piece, x: i32, y: i32, rotation: i32) -> bool {
        piece.cells(rotation).iter().all(|&(dx, dy)| {
            let col = x + dx;
            let row = y + dy;
            col >= 0
                && col < WIDTH as i32
                && row >= 0
                && row < HEIGHT as i32
                && self.tiles[row as usize * WIDTH + col as usize] == 0
        })
    }

    fn level(&self) -> i32 {
        (self.lines / 10 + 1).min(20)
    }

    fn gravity_ticks(&self) -> u32 {
        (21 - self.level()).max(2) as u32
    }

    fn move_h(&mut self, dx: i32) -> bool {
        if self.over || self.paused || !(-1..=1).contains(&dx) {
            return false;
        }
        if !self.can_place(self.piece, self.x + dx, self.y, self.rotation) {
            return false;
        }
        self.x += dx;
        true
    }

    fn rotate(&mut self) -> bool {
        if self.over || self.paused {
            return false;
        }
        let next = (self.rotation + 1) % 4;
        for (dx, dy) in [(0, 0), (-1, 0), (1, 0), (-2, 0), (2, 0), (0, -1), (0, -2)] {
            if self.can_place(self.piece, self.x + dx, self.y + dy, next) {
                self.x += dx;
                self.y += dy;
                self.rotation = next;
                return true;
            }
        }
        false
    }

    fn soft_drop(&mut self) -> bool {
        if self.over || self.paused {
            return false;
        }
        let moved = self.descend();
        if moved {
            self.score += 1;
        }
        self.ticks = 0;
        moved
    }

    fn hard_drop(&mut self) -> i32 {
        if self.over || self.paused {
            return 0;
        }
        let mut distance = 0;
        while self.can_place(self.piece, self.x, self.y + 1, self.rotation) {
            self.y += 1;
            distance += 1;
        }
        self.score += distance as i64 * 2;
        self.lock();
        distance
    }

    pub fn key(&mut self, key: &str) -> bool {
        match key {
            "key.keyboard.left" | "key.keyboard.a" => {
                self.move_h(-1);
            }
            "key.keyboard.right" | "key.keyboard.d" => {
                self.move_h(1);
            }
            "key.keyboard.up" | "key.keyboard.w" => {
                self.rotate();
            }
            "key.keyboard.down" => {
                self.soft_drop();
            }
            "key.keyboard.space" => {
                self.hard_drop();
            }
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

    /// One client tick; false once the game is over.
    pub fn tick(&mut self) -> bool {
        if !self.over && !self.paused {
            self.ticks += 1;
            if self.ticks >= self.gravity_ticks() {
                self.ticks = 0;
                self.descend();
            }
        }
        !self.over
    }

    fn descend(&mut self) -> bool {
        if self.can_place(self.piece, self.x, self.y + 1, self.rotation) {
            self.y += 1;
            return true;
        }
        self.lock();
        false
    }

    fn lock(&mut self) {
        for (dx, dy) in self.piece.cells(self.rotation) {
            let row = (self.y + dy) as usize;
            let col = (self.x + dx) as usize;
            self.tiles[row * WIDTH + col] = self.piece as u8 + 1;
        }
        let mut target = HEIGHT as i32 - 1;
        let mut cleared = 0usize;
        for row in (0..HEIGHT as i32).rev() {
            if (0..WIDTH).all(|c| self.tiles[row as usize * WIDTH + c] != 0) {
                cleared += 1;
            } else {
                for c in 0..WIDTH {
                    self.tiles[target as usize * WIDTH + c] =
                        self.tiles[row as usize * WIDTH + c];
                }
                target -= 1;
            }
        }
        for row in 0..=target {
            for c in 0..WIDTH {
                self.tiles[row as usize * WIDTH + c] = 0;
            }
        }
        self.score += CLEAR_SCORE[cleared.min(4)] * self.level() as i64;
        self.lines = self.lines.saturating_add(cleared as i32);
        self.spawn();
    }

    fn spawn(&mut self) {
        self.piece = self.next_piece;
        self.next_piece = self.draw_piece();
        self.x = 3;
        self.y = 0;
        self.rotation = 0;
        self.ticks = 0;
        self.over = !self.can_place(self.piece, self.x, self.y, self.rotation);
    }

    pub fn status(&self) -> String {
        let mut s = format!(
            "Score: {}  Lines: {}  Level: {}",
            self.score,
            self.lines,
            self.level()
        );
        s.push_str(&format!("  Next: {:?}", self.next_piece));
        if self.over {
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
        let [left, top, width, height] = chrome(d, size, &format!("Tetris · Score: {} · Lines: {} · Level: {}", self.score, self.lines, self.level()), &format!("Next: {:?} · {}", self.next_piece, if self.over { "Game over · Restart [R]" } else if self.paused { "Paused · Pause / Resume [P]" } else { "Playing · Pause / Resume [P]" }), "← → / A D: move · ↑ / W: rotate · ↓: soft drop · Space: hard drop", true);
        if width < 1.0 || height < 1.0 { return; }
        let size = [width, height];
        if d.push_clip([left, top, width, height]).is_err() { return; }
        let cell = (size[0] / WIDTH as f32).min(size[1] / HEIGHT as f32).floor().min(22.0);
        if cell < 3.0 { d.text("Enlarge window to show board", [left, top], 0xFF9DADC3, true); let _ = d.pop_clip(); return; }
        let (ox, oy) = (left + ((size[0] - cell * WIDTH as f32) / 2.0).floor(), top);
        d.fill([ox - 1.0, oy - 1.0, cell * WIDTH as f32 + 2.0, cell * HEIGHT as f32 + 2.0], 0xFF415877);
        d.fill([ox, oy, cell * WIDTH as f32, cell * HEIGHT as f32], BG);
        let gap = (cell - 1.0).max(0.0);
        for row in 0..HEIGHT {
            for col in 0..WIDTH {
                let v = self.tiles[row * WIDTH + col];
                if v != 0 {
                    d.fill(
                        [
                            ox + col as f32 * cell,
                            oy + row as f32 * cell,
                            gap,
                            gap,
                        ],
                        PIECES[(v - 1) as usize].color(),
                    );
                }
            }
        }
        if !self.over {
            for (dx, dy) in self.piece.cells(self.rotation) {
                d.fill(
                    [
                        ox + (self.x + dx) as f32 * cell,
                        oy + (self.y + dy) as f32 * cell,
                        gap,
                        gap,
                    ],
                    self.piece.color(),
                );
            }
        }
        let _ = d.pop_clip();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kotlin_soft_drop_key() {
        let mut game = TetrisGame::new();
        assert!(!game.key("key.keyboard.s"));
        assert!(game.key("key.keyboard.down"));
    }

    #[test]
    fn kotlin_palette_and_next_status() {
        assert_eq!(PIECES.map(Piece::color), [0xFF81B8FF, 0xFFFFD27D, 0xFFFFC0A0, 0xFF9DADC3, 0xFFFFA49A, 0xFFE0AA85, 0xFFF2F5FC]);
        let g = TetrisGame::new();
        assert!(g.status().contains(&format!("Next: {:?}", g.next_piece)));
    }

    #[test]
    fn bag_has_all_seven() {
        let mut g = TetrisGame::new();
        g.bag.clear();
        let mut drawn: Vec<Piece> = (0..7).map(|_| g.draw_piece()).collect();
        drawn.sort_by_key(|p| *p as u8);
        assert_eq!(drawn, PIECES.to_vec());
        assert!(g.bag.is_empty());
    }

    #[test]
    fn spawn_and_gravity() {
        let mut g = TetrisGame::new();
        assert_eq!((g.x, g.y, g.rotation), (3, 0, 0));
        assert_eq!(g.gravity_ticks(), 20);
        for _ in 0..19 {
            g.tick();
        }
        assert_eq!(g.y, 0);
        g.tick();
        assert_eq!(g.y, 1);
    }

    #[test]
    fn move_bounds() {
        let mut g = TetrisGame::new();
        g.piece = Piece::I;
        g.rotation = 0;
        g.x = 3;
        g.y = 0;
        while g.move_h(-1) {}
        assert_eq!(g.x, 0);
        assert!(!g.move_h(-1));
        assert!(!g.move_h(2));
    }

    #[test]
    fn rotate_wall_kick() {
        let mut g = TetrisGame::new();
        g.piece = Piece::I;
        g.rotation = 1; // vertical at column x+2
        g.x = -1;
        g.y = 5;
        assert!(g.can_place(g.piece, g.x, g.y, g.rotation));
        assert!(g.rotate()); // horizontal needs the +1 kick
        assert_eq!((g.x, g.rotation), (0, 2));
    }

    #[test]
    fn o_piece_rotation_is_identity() {
        for r in 0..4 {
            assert_eq!(Piece::O.cells(r), Piece::O.cells(0));
        }
    }

    #[test]
    fn soft_and_hard_drop_score() {
        let mut g = TetrisGame::new();
        g.piece = Piece::I;
        g.rotation = 0;
        g.x = 3;
        g.y = 0;
        assert!(g.soft_drop());
        assert_eq!(g.score, 1);
        assert_eq!(g.y, 1);
        assert_eq!(g.hard_drop(), 17); // cells at dy=1 land on row 19
        assert_eq!(g.score, 35);
        for col in 3..7 {
            assert_eq!(g.tiles[19 * WIDTH + col], 1);
        }
    }

    #[test]
    fn line_clear_scores_and_compacts() {
        let mut board = [0u8; WIDTH * HEIGHT];
        for col in 0..WIDTH {
            board[19 * WIDTH + col] = 5;
        }
        for col in 3..7 {
            board[19 * WIDTH + col] = 0;
        }
        board[18 * WIDTH] = 6; // survives the clear, drops to row 19
        let mut g = TetrisGame::with_board(0, board);
        g.piece = Piece::I;
        g.rotation = 0;
        g.x = 3;
        g.y = 0;
        assert_eq!(g.hard_drop(), 18);
        assert_eq!(g.lines, 1);
        assert_eq!(g.score, 36 + 100);
        assert_eq!(g.tiles[19 * WIDTH], 6);
        assert!(g.tiles[19 * WIDTH + 3..19 * WIDTH + 7]
            .iter()
            .all(|&v| v == 0));
    }

    #[test]
    fn blocked_spawn_is_game_over() {
        let mut g = TetrisGame::with_board(0, [1; WIDTH * HEIGHT]);
        assert!(g.over());
        assert!(!g.tick());
        assert!(!g.move_h(-1));
        assert!(!g.rotate());
        assert!(!g.soft_drop());
        assert_eq!(g.hard_drop(), 0);
    }

    #[test]
    fn pause_blocks_everything() {
        let mut g = TetrisGame::new();
        assert!(g.key("key.keyboard.p"));
        let y = g.y;
        for _ in 0..40 {
            assert!(g.tick());
        }
        assert_eq!(g.y, y);
        assert!(!g.move_h(1));
        assert!(!g.rotate());
        assert!(!g.soft_drop());
        assert_eq!(g.hard_drop(), 0);
    }

    #[test]
    fn level_speeds_up_and_caps() {
        let mut g = TetrisGame::new();
        g.lines = 190;
        assert_eq!(g.level(), 20);
        assert_eq!(g.gravity_ticks(), 2);
    }

    #[test]
    fn restart_resets() {
        let mut g = TetrisGame::new();
        g.score = 500;
        g.lines = 30;
        g.over = true;
        assert!(g.key("key.keyboard.r"));
        assert_eq!((g.score, g.lines), (0, 0));
        assert!(!g.over());
        assert!(g.tiles.iter().all(|&v| v == 0));
    }
}
