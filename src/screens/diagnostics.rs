//! Pure constructors + read-only SDK adapter. Coordinator calls `read_data` on
//! open/explicit refresh, supplies numeric-only Metrics, then `set_data`.
//! Drain `pending_clipboard` in the input hook; drain `pending_report` through
//! ConfigFiles::write using a fresh owned `spotlight/reports/report-*.txt` path.
//! SDK writes replace atomically, but expose no exclusive-create; coordinator
//! must reject existing destinations rather than overwrite a previous report.
//! Call `report_result` only after the write succeeds/fails. Nothing uploads.
//! Safe mode is intentionally not simulated: it needs coordinator enforcement.
use crate::screens::{List, Row, ScreenAction, draw_panel, list_panel, screen_bg, title};
use mod_api::{ClientHost, ItemResource, Tag};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Tool {
    Performance,
    Diagnostics,
    Report,
    Inspector,
    Registry,
    Components,
    Keybinds,
    Translations,
    Resources,
}
impl Tool {
    pub fn from_command(id: &str) -> Option<Self> {
        Some(match id {
            "performance" => Self::Performance,
            "diagnostics" => Self::Diagnostics,
            "report" => Self::Report,
            "inspector" => Self::Inspector,
            "registry" => Self::Registry,
            "components" => Self::Components,
            "keybinds" => Self::Keybinds,
            "translations" => Self::Translations,
            "resources" => Self::Resources,
            _ => return None,
        })
    }
    pub fn title(self) -> &'static str {
        match self {
            Self::Performance => "Performance",
            Self::Diagnostics => "Spotlight diagnostics",
            Self::Report => "Local diagnostic report",
            Self::Inspector => "Inspector",
            Self::Registry => "Registry",
            Self::Components => "Components",
            Self::Keybinds => "Keybinds",
            Self::Translations => "Translations",
            Self::Resources => "Resources",
        }
    }
}

/// Only aggregate numbers cross the reporting boundary; no arbitrary metric labels/text.
/// None means not instrumented, not zero. Populate from the coordinator if measured.
#[derive(Clone, Debug, Default)]
pub struct Metrics {
    pub safe_mode: bool,
    pub commands_completed: Option<u64>,
    pub commands_failed: Option<u64>,
    pub searches_completed: Option<u64>,
    pub search_total_us: Option<u64>,
    pub search_max_us: Option<u64>,
    pub registry_cache_entries: Option<usize>,
    pub inventory_cache_entries: Option<usize>,
}
impl Metrics {
    pub fn lines(&self) -> Vec<String> {
        fn n(v: Option<impl std::fmt::Display>) -> String {
            v.map_or_else(
                || "unavailable (not instrumented)".into(),
                |v| v.to_string(),
            )
        }
        vec![
            format!("Commands completed: {}", n(self.commands_completed)),
            format!("Commands failed: {}", n(self.commands_failed)),
            format!("Searches completed: {}", n(self.searches_completed)),
            format!("Search total microseconds: {}", n(self.search_total_us)),
            format!("Search maximum microseconds: {}", n(self.search_max_us)),
            format!(
                "Search mean milliseconds: {}",
                match (self.searches_completed, self.search_total_us) {
                    (Some(0), _) => "unavailable (no samples)".into(),
                    (Some(count), Some(total)) =>
                        format!("{:.3}", total as f64 / count as f64 / 1000.0),
                    _ => "unavailable (not instrumented)".into(),
                }
            ),
            format!("Registry cache entries: {}", n(self.registry_cache_entries)),
            format!(
                "Inventory cache entries: {}",
                n(self.inventory_cache_entries)
            ),
        ]
    }
}

pub fn performance_lines(frame: Option<mod_api::ClientFrameStats>) -> Vec<String> {
    let mut lines = vec![];
    if let Some(frame) = frame {
        lines.push(if frame.fps.is_finite() && frame.fps >= 0.0 {
            format!("FPS: {:.1}", frame.fps)
        } else {
            "FPS: unavailable".into()
        });
        lines.push(format!("Rendered frames: {}", frame.rendered_frames));
        lines.push(frame.frame_time_ns.map_or_else(
            || "Last frame: unavailable".into(),
            |ns| format!("Last frame: {:.3} ms", ns as f64 / 1_000_000.0),
        ));
    } else {
        lines.push("Frame statistics unavailable".into());
    }
    lines.extend([
        "Client memory/heap: unavailable in SDK (native Rust, not JVM)".into(),
        "Server tick duration/TPS: unavailable to this client SDK".into(),
        "Last frame includes waits, not an average; never infer TPS from FPS.".into(),
    ]);
    lines
}

fn version(value: &str) -> String {
    let Some(start) = value.find(|c: char| c.is_ascii_digit()) else {
        return "unknown".into();
    };
    // Like Kotlin's numeric-version match: stop at the first non-version byte,
    // never resume at a later dot inside an address, path or other suffix.
    let bytes = value.as_bytes();
    let mut end = start;
    for part in 0..4 {
        if part > 0 {
            if bytes.get(end) != Some(&b'.') || !bytes.get(end + 1).is_some_and(u8::is_ascii_digit)
            {
                break;
            }
            end += 1;
        }
        while bytes.get(end).is_some_and(u8::is_ascii_digit) {
            end += 1;
        }
    }
    value[start..end].into()
}

/// ClientSession is WorldOnly and native-only, even though its counters include menus.
/// Keep the phase guard here so direct adapter callers cannot accidentally bypass it.
pub fn frame_stats(host: &dyn ClientHost) -> Option<mod_api::ClientFrameStats> {
    #[cfg(not(target_arch = "wasm32"))]
    if host.local_player().is_some() {
        return host.client_session().client_frame_stats();
    }
    let _ = host;
    None
}

fn developer_matches(query: &str, line: &str) -> bool {
    let line = line.to_lowercase();
    query
        .split_whitespace()
        .all(|word| line.contains(&word.to_lowercase()))
}

/// Rebuild from this allowlist, never from developer-screen text or world snapshots.
pub fn diagnostic_report(
    game_version: &str,
    horizon_version: &str,
    frame: Option<mod_api::ClientFrameStats>,
    metrics: &Metrics,
) -> String {
    let os = match std::env::consts::OS {
        "macos" => "macOS",
        "windows" => "Windows",
        "linux" => "Linux",
        _ => "Other",
    };
    let mut lines = vec![
        "Spotlight local diagnostic report".into(),
        "Privacy: no addresses, UUIDs, player/world names, paths, chat, queries, seeds, coordinates, inventories or notes.".into(),
        format!("Spotlight: {}", env!("CARGO_PKG_VERSION")), format!("Minecraft: {}", version(game_version)),
        format!("Horizon: {}", version(horizon_version)), format!("OS: {os}"),
        format!("Safe mode: {}", metrics.safe_mode),
        format!("Built-in commands: {}", crate::commands::catalog().len()),
    ];
    lines.extend(metrics.lines());
    lines.extend(performance_lines(frame));
    lines.push("Local only; nothing uploaded.".into());
    lines.join("\n") + "\n"
}

#[derive(Default)]
pub struct DiagnosticData {
    pub lines: Vec<String>,
    /// Only read_data(Report) sets this, from diagnostic_report's allowlist.
    report: Option<String>,
}
impl DiagnosticData {
    pub fn new(lines: Vec<String>) -> Self {
        Self {
            lines,
            report: None,
        }
    }
    pub fn report(
        game_version: &str,
        horizon_version: &str,
        frame: Option<mod_api::ClientFrameStats>,
        metrics: &Metrics,
    ) -> Self {
        let report = diagnostic_report(game_version, horizon_version, frame, metrics);
        Self {
            lines: report.lines().map(str::to_owned).collect(),
            report: Some(report),
        }
    }
}

/// Returns only keys genuinely sharing a binding in overlapping contexts. Unbound
/// keys never conflict; modifiers are significant. No writes/rebinding performed.
pub fn keybind_lines(bindings: &[mod_api::RegisteredKeyBind]) -> Vec<String> {
    fn bound(key: &str) -> bool {
        !key.is_empty() && key != "key.keyboard.unknown"
    }
    if bindings.is_empty() {
        return vec!["Keybind inventory unavailable or empty; SDK returned no bindings.".into()];
    }
    bindings
        .iter()
        .enumerate()
        .map(|(i, b)| {
            let conflicts = if bound(&b.key) {
                bindings
                    .iter()
                    .enumerate()
                    .filter(|(j, other)| {
                        *j != i
                            && b.key == other.key
                            && b.modifiers == other.modifiers
                            && b.context.conflicts(other.context)
                    })
                    .count()
            } else {
                0
            };
            format!(
                "{} · {}:{} · {} · key={} modifiers={} · default={} modifiers={} · {} conflicts={}",
                b.label,
                b.owner,
                b.id,
                b.category,
                if bound(&b.key) { &b.key } else { "unbound" },
                b.modifiers,
                b.default_key,
                b.default_modifiers,
                if bound(&b.key) { "bound" } else { "unbound" },
                conflicts
            )
        })
        .collect()
}

fn component_change(default: Option<&Tag>, effective: Option<&Tag>) -> &'static str {
    match (default, effective) {
        (None, Some(_)) => "added",
        (Some(_), None) => "removed",
        (Some(a), Some(b)) if a != b => "modified",
        _ => "unchanged",
    }
}

/// Read adapter, called by coordinator, never by draw or constructors. WorldOnly
/// registry/stack reads are guarded even when opened directly outside command gates.
pub fn read_data(
    tool: Tool,
    host: &dyn ClientHost,
    query: &str,
    metrics: &Metrics,
) -> DiagnosticData {
    let frame = || frame_stats(host);
    match tool {
        Tool::Performance => return DiagnosticData::new(performance_lines(frame())),
        Tool::Diagnostics => {
            let mut lines = vec![
                format!("Built-in commands: {}", crate::commands::catalog().len()),
                format!("Safe mode: {}", metrics.safe_mode),
            ];
            lines.extend(metrics.lines());
            lines.push(
                "Session aggregates only. Query/argument/exception text never recorded here."
                    .into(),
            );
            return DiagnosticData::new(lines);
        }
        Tool::Report => {
            return DiagnosticData::report(
                host.game_version(),
                host.horizon_version(),
                frame(),
                metrics,
            );
        }
        Tool::Keybinds => return DiagnosticData::new(keybind_lines(&host.all_keybinds())),
        Tool::Translations => {
            if query.is_empty() {
                return DiagnosticData::new(vec![
                    "Enter an exact translation key, then Enter.".into(),
                    "SDK has no full current-language key enumeration or provider names.".into(),
                ]);
            }
            if query.len() > 256 || query.chars().any(char::is_control) {
                return DiagnosticData::new(vec![
                    "Invalid translation key (maximum 256 bytes; no controls).".into(),
                ]);
            }
            return DiagnosticData::new(vec![host.translate(query).map_or_else(
                || format!("{query}: translation unavailable or undefined"),
                |v| format!("{query} = {v}"),
            )]);
        }
        Tool::Resources => {
            // Listing IDs does not extract files or load resource bytes. The API
            // exposes stacks of bytes, not pack names; never label those as providers.
            let mut lines =
                vec!["Resource IDs only; provider names unavailable. No extraction.".into()];
            for (directory, suffix) in [("textures", ".png"), ("lang", ".json")] {
                lines.extend(
                    host.list_resources(mod_api::PackType::ClientResources, directory, suffix)
                        .into_iter()
                        .map(|id| id.to_string()),
                );
            }
            if lines.len() == 1 {
                lines.push(
                    "No resource IDs returned; resources may be unavailable on this side.".into(),
                );
            }
            return DiagnosticData::new(lines);
        }
        _ => (),
    }
    let Some(player) = host.local_player() else {
        return DiagnosticData::new(vec!["World unavailable; join a world first.".into()]);
    };
    let held = || {
        host.living(player.entity())
            .and_then(|l| l.hand_item(host, mod_api::Hand::Main))
    };
    let mut lines = vec![];
    match tool {
        Tool::Inspector => {
            match held() {
                Some(stack) => {
                    lines.push(format!(
                        "Held: {} ×{}",
                        stack.item().id(host),
                        stack.count()
                    ));
                    lines.push("Held item SNBT (read-only; not included in reports):".into());
                    lines.push(
                        host.item_to_snbt(&stack)
                            .unwrap_or_else(|| "Serialization unavailable".into()),
                    );
                }
                None => lines.push("Held item: empty or unavailable".into()),
            }
            let snap = crate::world::Snapshot::read(host);
            lines.push(snap.target_block.map_or_else(
                || "Looked block: unavailable (reach-limited)".into(),
                |(p, state)| format!("Looked block: {state} at {}, {}, {}", p[0], p[1], p[2]),
            ));
            lines.push(snap.target_entity.map_or_else(
                || "Looked entity: unavailable (reach-limited)".into(),
                |(name, p, health)| format!("Looked entity: {name} at {p:?}; health={health:?}"),
            ));
            lines.push("Known client state only; no server queries.".into());
        }
        Tool::Registry => {
            for registry in [
                "minecraft:block",
                "minecraft:item",
                "minecraft:sound_event",
                "minecraft:mob_effect",
                "minecraft:data_component_type",
            ] {
                match host.registry_entries(registry) {
                    Some(ids) => {
                        lines.push(format!("{registry}: {} entries", ids.len()));
                        for id in ids {
                            let raw = id.to_string();
                            let label = match registry {
                                "minecraft:block" => Some("block"),
                                "minecraft:item" => Some("item"),
                                "minecraft:mob_effect" => Some("effect"),
                                _ => None,
                            }
                            .and_then(|prefix| {
                                host.translate(&format!(
                                    "{prefix}.{}",
                                    raw.replace(':', ".").replace('/', ".")
                                ))
                            });
                            lines.push(
                                label.map_or(raw.clone(), |label| format!("{raw} · {label}")),
                            );
                        }
                    }
                    None => lines.push(format!("{registry}: unavailable")),
                }
            }
        }
        Tool::Components => {
            let Some(stack) = held() else {
                return DiagnosticData::new(vec![
                    "Hold an item; stack unavailable or empty.".into(),
                ]);
            };
            let resource = ItemResource::of(&stack);
            let Some(ids) = host.registry_entries("minecraft:data_component_type") else {
                return DiagnosticData::new(vec!["Component registry unavailable; cannot enumerate a complete default/effective comparison.".into()]);
            };
            lines.push(format!(
                "Held: {} · default versus effective components",
                stack.item().id(host)
            ));
            for id in ids {
                let id = id.to_string();
                let Some(key) = mod_api::ComponentId::new(&id) else {
                    continue;
                };
                let default = host.item_default_component(stack.item(), &id);
                let effective = resource.value(host, &key);
                if default.is_some() || effective.is_some() {
                    lines.push(format!(
                        "{id}: {} · default={default:?} · held={effective:?}",
                        component_change(default.as_ref(), effective.as_ref())
                    ));
                }
            }
            lines.push("Read-only; no item edits.".into());
        }
        _ => unreachable!(),
    }
    DiagnosticData::new(lines)
}

pub struct DiagnosticsScreen {
    tool: Tool,
    data: DiagnosticData,
    query: String,
    list: List,
    status: Option<String>,
    pub pending_refresh: bool,
    pub pending_clipboard: Option<String>,
    pub pending_report: Option<String>,
    report_in_flight: bool,
}
impl DiagnosticsScreen {
    pub fn new(tool: Tool, data: DiagnosticData) -> Self {
        let mut s = Self {
            tool,
            data,
            query: String::new(),
            list: List::new(vec![]),
            status: None,
            pending_refresh: false,
            pending_clipboard: None,
            pending_report: None,
            report_in_flight: false,
        };
        s.rebuild();
        s
    }
    pub fn query(&self) -> &str {
        &self.query
    }
    pub fn tool(&self) -> Tool {
        self.tool
    }
    pub fn set_data(&mut self, data: DiagnosticData) {
        self.data = data;
        self.pending_refresh = false;
        self.rebuild();
    }
    pub fn report_result(&mut self, result: Result<(), String>) {
        self.report_in_flight = false;
        self.pending_report = None;
        self.status = Some(match result {
            Ok(()) => "Report saved locally; nothing uploaded.".into(),
            Err(_) => "Report write failed; not saved. Check local storage permissions.".into(),
        });
        self.rebuild();
    }
    fn visible_lines(&self) -> Vec<String> {
        let query = self.query.to_lowercase();
        self.data
            .lines
            .iter()
            .filter(|line| self.tool == Tool::Translations || developer_matches(&query, line))
            .flat_map(|line| line.lines().map(str::to_owned))
            .collect()
    }
    fn rebuild(&mut self) {
        let mut rows = vec![Row::Buttons(vec![
            "Back".into(),
            "Refresh / lookup".into(),
            "Copy visible snapshot".into(),
        ])];
        if self.tool == Tool::Report && self.data.report.is_some() {
            rows.push(Row::Buttons(vec!["Save local report (no upload)".into()]));
        }
        rows.push(Row::Label(format!(
            "Search / exact translation key: {}",
            self.query
        )));
        rows.push(Row::Label(
            "Type to filter; Refresh performs lookup; select a data row to copy it.".into(),
        ));
        let lines = self.visible_lines();
        if lines.is_empty() {
            rows.push(Row::Label(
                "No matching rows; unavailable data is not an empty registry.".into(),
            ));
        }
        // Selectable rows let the shared List scroll through long registry snapshots.
        for line in lines {
            rows.push(Row::Buttons(vec![line]));
        }
        if let Some(status) = &self.status {
            rows.push(Row::Label(status.clone()));
        }
        self.list.set_rows(rows);
    }
    fn activate(&mut self, i: usize) -> ScreenAction {
        match i {
            0 => return ScreenAction::Back,
            1 => self.pending_refresh = true,
            2 => self.pending_clipboard = Some(self.visible_lines().join("\n")),
            3 if self.tool == Tool::Report && self.data.report.is_some() => {
                if !self.report_in_flight {
                    self.pending_report = self.data.report.clone();
                    self.report_in_flight = true;
                    self.status = Some("Report save requested; waiting for local storage.".into());
                    self.rebuild();
                }
            }
            _ => {
                let first =
                    3 + usize::from(self.tool == Tool::Report && self.data.report.is_some());
                self.pending_clipboard = i
                    .checked_sub(first)
                    .and_then(|index| self.visible_lines().get(index).cloned());
            }
        }
        ScreenAction::None
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if key == "key.keyboard.escape" {
            return ScreenAction::Back;
        }
        if key == "key.keyboard.backspace" {
            self.query.pop();
            self.rebuild();
            return ScreenAction::None;
        }
        if key == "key.keyboard.tab" {
            let n = self.list.actions().max(1);
            self.list.sel = (self.list.sel + if modifiers & 1 != 0 { n - 1 } else { 1 }) % n;
            return ScreenAction::None;
        }
        if key == "key.keyboard.space" {
            return ScreenAction::None;
        }
        if let Some(i) = self.list.key(key) {
            self.activate(i)
        } else {
            ScreenAction::None
        }
    }
    pub fn ch(&mut self, c: char) {
        if !c.is_control() && self.query.chars().count() < 256 {
            self.query.push(c);
            self.rebuild();
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = list_panel(size, &self.list, 720.0);
        if let Some(i) = self.list.click(mouse, panel) {
            self.activate(i)
        } else {
            ScreenAction::None
        }
    }
    pub fn scroll(&mut self, delta: f64) {
        self.list.scroll(delta);
    }
    pub fn draw(
        &self,
        d: &mut dyn mod_api::DrawContext,
        size: [f32; 2],
        mouse: [f32; 2],
        _now_ms: u64,
    ) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = list_panel(size, &self.list, 720.0);
        draw_panel(d, panel);
        title(d, panel, self.tool.title());
        self.list.draw(d, panel, mouse);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn performance_and_missing_metrics_are_honest() {
        let lines = performance_lines(Some(mod_api::ClientFrameStats {
            fps: f32::NAN,
            rendered_frames: 4,
            frame_time_ns: Some(16_500_000),
        }));
        assert_eq!(lines[0], "FPS: unavailable");
        assert!(lines.contains(&"Last frame: 16.500 ms".into()));
        assert!(
            Metrics::default()
                .lines()
                .iter()
                .all(|l| l.contains("not instrumented"))
        );
    }
    #[test]
    fn report_scrubs_untrusted_versions_and_never_reports_world_data() {
        let secret = "26.4.1 /Users/private server.example 123.456";
        let report = diagnostic_report(
            secret,
            "horizon 1.2.3 user@example",
            None,
            &Metrics::default(),
        );
        assert!(report.contains("Minecraft: 26.4.1\n"));
        assert!(report.contains("Horizon: 1.2.3\n"));
        for secret in ["/Users", "server.example", "123.456", "user@example"] {
            assert!(!report.contains(secret));
        }
        let mut s = DiagnosticsScreen::new(
            Tool::Report,
            DiagnosticData::report(secret, "1.2", None, &Metrics::default()),
        );
        s.activate(3);
        assert!(s.pending_report.is_some());
        assert!(s.status.as_ref().unwrap().contains("waiting"));
        s.report_result(Err("secret path".into()));
        assert!(s.status.as_ref().unwrap().contains("not saved"));
        assert!(!s.status.as_ref().unwrap().contains("secret"));
    }
    struct MenuHost;
    impl mod_api::Host for MenuHost {}
    impl mod_api::prelude::ConfigHost for MenuHost {
        fn game_version(&self) -> &'static str {
            "26.4.1 private.example"
        }
        fn horizon_version(&self) -> &'static str {
            "1.2 private-path"
        }
    }
    mod_api::impl_host_areas!(MenuHost, except(config));
    impl mod_api::ClientHost for MenuHost {}
    impl mod_api::prelude::MenusClientHost for MenuHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> {
            None
        }
    }
    impl mod_api::prelude::ClientInputClientHost for MenuHost {
        fn all_keybinds(&self) -> Vec<mod_api::RegisteredKeyBind> {
            vec![]
        }
    }
    impl mod_api::prelude::ServicesClientHost for MenuHost {
        fn client_session(&self) -> &dyn mod_api::ClientSession {
            panic!("WorldOnly service must not be accessed from menus")
        }
    }
    mod_api::impl_client_host_areas!(MenuHost, except(menus, client_input, services));

    #[test]
    fn menu_adapter_never_reads_worldonly_frame_service() {
        assert!(frame_stats(&MenuHost).is_none());
        let metrics = Metrics::default();
        let performance = read_data(Tool::Performance, &MenuHost, "", &metrics);
        assert!(
            performance
                .lines
                .contains(&"Frame statistics unavailable".into())
        );
        let report = read_data(Tool::Report, &MenuHost, "", &metrics)
            .report
            .unwrap();
        assert!(!report.contains("private"));
        assert!(report.contains("unavailable"));
        for tool in [Tool::Registry, Tool::Inspector, Tool::Components] {
            assert!(
                read_data(tool, &MenuHost, "", &metrics).lines[0].contains("World unavailable")
            );
        }
        assert!(
            read_data(Tool::Keybinds, &MenuHost, "", &metrics).lines[0]
                .contains("unavailable or empty")
        );
    }

    #[test]
    fn missing_metrics_are_not_zero_measured_zero_is_preserved() {
        let lines = Metrics {
            commands_completed: Some(0),
            searches_completed: Some(0),
            ..Default::default()
        }
        .lines();
        assert_eq!(lines[0], "Commands completed: 0");
        assert!(lines[1].contains("unavailable"));
        assert_eq!(lines[2], "Searches completed: 0");
        assert!(lines.contains(&"Search mean milliseconds: unavailable (no samples)".into()));
        let lines = Metrics {
            searches_completed: Some(2),
            search_total_us: Some(3000),
            ..Default::default()
        }
        .lines();
        assert!(lines.contains(&"Search mean milliseconds: 1.500".into()));
        let lines = performance_lines(Some(mod_api::ClientFrameStats {
            fps: 0.0,
            rendered_frames: 0,
            frame_time_ns: None,
        }));
        assert_eq!(lines[0], "FPS: 0.0");
        assert_eq!(lines[2], "Last frame: unavailable");
        for fps in [f32::NEG_INFINITY, f32::INFINITY, -1.0] {
            assert_eq!(
                performance_lines(Some(mod_api::ClientFrameStats {
                    fps,
                    rendered_frames: 0,
                    frame_time_ns: None
                }))[0],
                "FPS: unavailable"
            );
        }
    }

    #[test]
    fn version_redaction_stops_at_suffix_not_later_private_digits() {
        assert_eq!(version("26server.192.168.1.2"), "26");
        assert_eq!(version("release 26.4.1/path.5678"), "26.4.1");
        assert_eq!(version("build 1.2.3.4.5"), "1.2.3.4");
        assert_eq!(version("private/path"), "unknown");
    }

    #[test]
    fn report_payload_cannot_inherit_display_text_and_waits_for_write_result() {
        let mut data = DiagnosticData::report("26.4.1", "1", None, &Metrics::default());
        data.lines
            .push("private world/address/query/inventory".into());
        let mut s = DiagnosticsScreen::new(Tool::Report, data);
        s.activate(3);
        let report = s.pending_report.take().unwrap();
        assert!(!report.contains("private world"));
        s.activate(3);
        assert!(
            s.pending_report.is_none(),
            "draining is not write acknowledgement"
        );
        s.report_result(Err("/private/config".into()));
        s.activate(3);
        assert_eq!(s.pending_report.take().as_deref(), Some(report.as_str()));
        s.report_result(Ok(()));
        assert!(s.status.as_deref().unwrap().contains("saved locally"));
        let mut s =
            DiagnosticsScreen::new(Tool::Report, DiagnosticData::new(vec!["private".into()]));
        s.activate(3);
        assert!(
            s.pending_report.is_none(),
            "arbitrary rows are never report payloads"
        );
    }

    #[test]
    fn developer_filter_matches_each_word_independently() {
        assert!(developer_matches(
            " STONE  minecraft ",
            "minecraft:stone · Stone"
        ));
        assert!(!developer_matches("stone missing", "minecraft:stone"));
        assert!(developer_matches("ÉTOILE", "étoile"));
    }

    #[test]
    fn components_classify_all_four_changes() {
        let a = Tag::Int(1);
        let b = Tag::Int(2);
        assert_eq!(component_change(None, Some(&a)), "added");
        assert_eq!(component_change(Some(&a), None), "removed");
        assert_eq!(component_change(Some(&a), Some(&b)), "modified");
        assert_eq!(component_change(Some(&a), Some(&a)), "unchanged");
    }
    #[test]
    fn bindings_distinguish_unbound_modifiers_contexts() {
        let mut a = mod_api::RegisteredKeyBind::default();
        a.key = "key.keyboard.a".into();
        let mut b = a.clone();
        b.context = mod_api::KeyConflictContext::InGame;
        let mut c = b.clone();
        c.context = mod_api::KeyConflictContext::Gui;
        let mut d = a.clone();
        d.modifiers = 2;
        let mut unbound = a.clone();
        unbound.key = "key.keyboard.unknown".into();
        let lines = keybind_lines(&[a, b, c, d, unbound.clone(), unbound]);
        for (i, count) in [2, 1, 1, 0, 0, 0].into_iter().enumerate() {
            assert!(lines[i].ends_with(&format!("conflicts={count}")));
        }
        assert!(lines[4].contains("unbound"));
    }
    #[test]
    fn pure_screen_intents_filter_and_draw() {
        let mut s = DiagnosticsScreen::new(
            Tool::Registry,
            DiagnosticData::new(vec!["Stone".into(), "Dirt".into()]),
        );
        for c in "STONE".chars() {
            s.ch(c);
        }
        s.activate(2);
        assert_eq!(s.pending_clipboard.take().as_deref(), Some("Stone"));
        s.activate(1);
        assert!(s.pending_refresh);
        s.set_data(DiagnosticData::new(vec!["refreshed".into()]));
        assert!(!s.pending_refresh);
        s.activate(3);
        assert!(s.pending_report.is_none());
        s.set_data(DiagnosticData::new(
            (0..100).map(|i| format!("STONE {i}")).collect(),
        ));
        s.key("key.keyboard.end", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending_clipboard.take().as_deref(), Some("STONE 99"));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let mut draw = crate::screens::mock::MockDraw::default();
        s.draw(&mut draw, [800.0, 600.0], [0.0; 2], 0);
        assert_eq!(draw.clip_depth, 0);
    }
}
