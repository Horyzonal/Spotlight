//! Tasks screen — port of ui/TasksScreen.kt over BackgroundTasks.snapshot().
//! The task registry itself lands with wave E (heads/music loads); until then
//! the coordinator owns it, feeds snapshots via `new`/`refresh` (Kotlin rebuilt
//! every 10 ticks), and drains `pending_stop` after each key/click.

#[cfg(test)]
use super::button_row;
use super::{draw_panel, list_panel, screen_bg, title, List, Row, ScreenAction};

/// BackgroundTasks.Task.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Task {
    pub id: u64,
    pub title: String,
    pub detail: String,
}

/// Stop intent the fixed ScreenAction enum cannot carry.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stop {
    All,
    One(u64),
}

pub struct TasksScreen {
    tasks: Vec<Task>,
    list: List,
    /// Coordinator: apply to the registry, then `refresh` with the new snapshot.
    pub pending_stop: Option<Stop>,
}

impl TasksScreen {
    pub fn new(tasks: Vec<Task>) -> Self {
        let list = List::new(Self::rows(&tasks));
        TasksScreen { tasks, list, pending_stop: None }
    }

    /// Kotlin `rebuild()` on snapshot change; keeps the selection in range.
    pub fn refresh(&mut self, tasks: Vec<Task>) {
        self.list.set_rows(Self::rows(&tasks));
        self.tasks = tasks;
    }

    fn rows(tasks: &[Task]) -> Vec<Row> {
        let mut rows = vec![Row::Buttons(vec!["Stop all".into(), "Back".into()])];
        if tasks.is_empty() {
            rows.push(Row::Label("No ongoing tasks".into()));
        }
        for t in tasks {
            rows.push(Row::Label(t.title.clone()));
            rows.push(Row::Label(t.detail.clone()));
            rows.push(Row::Buttons(vec![format!("Stop · {}", t.title)]));
        }
        rows
    }

    /// Actions: 0 = Stop all, 1 = Back, 2+i = stop task i.
    fn activate(&mut self, action: usize) -> ScreenAction {
        match action {
            0 => {
                self.pending_stop = Some(Stop::All);
                ScreenAction::None
            }
            1 => ScreenAction::Back,
            n => {
                if let Some(t) = self.tasks.get(n - 2) {
                    self.pending_stop = Some(Stop::One(t.id));
                }
                ScreenAction::None
            }
        }
    }

    pub fn key(&mut self, key: &str, _modifiers: u32) -> ScreenAction {
        if key == "key.keyboard.escape" {
            return ScreenAction::Back;
        }
        match self.list.key(key) {
            Some(action) => self.activate(action),
            None => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, _c: char) {}

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = list_panel(size, &self.list, 360.0);
        match self.list.click(mouse, panel) {
            Some(action) => self.activate(action),
            None => ScreenAction::None,
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        self.list.scroll(delta);
    }

    /// Kotlin polled every 10 ticks; the coordinator owns that cadence and
    /// calls `refresh`. Nothing to animate here.
    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = list_panel(size, &self.list, 360.0);
        draw_panel(d, panel);
        title(d, panel, "Spotlight tasks");
        self.list.draw(d, panel, mouse);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn task(id: u64) -> Task {
        Task { id, title: format!("job{id}"), detail: format!("detail{id}") }
    }

    #[test]
    fn empty_snapshot_shows_hint_and_two_actions() {
        let mut s = TasksScreen::new(vec![]);
        assert_eq!(s.list.actions(), 2);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None); // Stop all
        assert_eq!(s.pending_stop, Some(Stop::All));
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
    }

    #[test]
    fn per_task_stop_carries_id() {
        let mut s = TasksScreen::new(vec![task(7), task(9)]);
        // 2 header actions + 1 per task.
        assert_eq!(s.list.actions(), 4);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.pending_stop, Some(Stop::One(7)));
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending_stop, Some(Stop::One(9)));
    }

    #[test]
    fn refresh_rebuilds_and_clamps_selection() {
        let mut s = TasksScreen::new(vec![task(1), task(2)]);
        s.key("key.keyboard.end", 0);
        assert_eq!(s.list.sel, 3);
        s.refresh(vec![]);
        assert_eq!(s.list.sel, 1); // clamped to Back
        assert_eq!(s.list.actions(), 2);
    }

    #[test]
    fn escape_backs_out() {
        let mut s = TasksScreen::new(vec![task(1)]);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn click_stop_row() {
        let mut s = TasksScreen::new(vec![task(3)]);
        let panel = list_panel(SIZE, &s.list, 360.0);
        // Rows: buttons(24) title(14) detail(14) stop(24); stop row y = 26+52.
        let y = panel[1] + 26.0 + 52.0 + 5.0;
        assert_eq!(s.click([panel[0] + 20.0, y], SIZE), ScreenAction::None);
        assert_eq!(s.pending_stop, Some(Stop::One(3)));
        // Back button in the header row.
        let back = super::button_row([panel[0] + 4.0, panel[1] + 26.0, panel[2] - 8.0, 20.0], 2, 1);
        assert_eq!(s.click([back[0] + 5.0, back[1] + 5.0], SIZE), ScreenAction::Back);
    }

    #[test]
    fn draw_lists_titles_and_details() {
        let s = TasksScreen::new(vec![task(5)]);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.contains(&"Spotlight tasks"));
        assert!(texts.contains(&"job5"));
        assert!(texts.contains(&"detail5"));
        assert!(texts.contains(&"Stop · job5"));
        assert_eq!(d.clip_depth, 0);
    }
}
