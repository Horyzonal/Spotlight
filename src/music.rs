//! Music player: track metadata + music-hook selection + pause/stop via the
//! `Music` sound source. NO audio decoder: the game streams/decodes the ogg
//! (R1 §d). Per-track events live in `assets/spotlight/sounds.json` (one FILE
//! entry per vanilla track, cross-namespace). Kotlin refs:
//! core/MusicMetadata.kt (static table), platform/MusicTracks.kt (resolve),
//! platform/SoundControls.kt (play/pause/stop), ui/MusicPlayerScreen.kt (skip).
//!
//! `runtime_catalog` reads selected sound definitions, never recording bytes.
//! No active-channel enumeration or exact-file playback API: owned state is
//! hook intent, not a snapshot of ambient MUSIC/RECORDS playback. Controls use
//! the whole Music source. Endless-gated vanilla resume is not modelled.

use mod_api::{ClientHost, ConfigFiles, Identifier, Music, MusicEvent, PackType, SoundPlay, SoundSource};
use std::collections::{BTreeMap, BTreeSet};

use crate::storage::{MusicPrefs, StoreError};

/// core/MusicMetadata.kt:5-11.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MusicTrack {
    pub id: String,
    pub title: String,
    pub artist: Option<String>,
    pub event_ids: Vec<String>,
}

impl MusicTrack {
    pub fn label(&self) -> String {
        format!("{} — {}", self.title, self.artist.as_deref().unwrap_or("Unknown artist"))
    }
}

/// core/MusicMetadata.kt:43-44 (split `_-.`, titlecase, join spaces).
pub fn humanize(name: &str) -> String {
    name.split(['_', '-', '.'])
        .filter(|s| !s.is_empty())
        .map(|w| {
            let mut c = w.chars();
            match c.next() {
                Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
                None => String::new(),
            }
        })
        .collect::<Vec<_>>()
        .join(" ")
}

/// core/MusicMetadata.kt:15-35 — (file id, title, artist).
fn known() -> Vec<(&'static str, &'static str, &'static str)> {
    let mut v = Vec::new();
    fn add(
        v: &mut Vec<(&'static str, &'static str, &'static str)>,
        artist: &'static str,
        folder: &'static str,
        names: &'static str,
    ) {
        for entry in names.split('|') {
            v.push((artist, folder, entry));
        }
    }
    add(&mut v, "C418", "game", "clark|danny|dry_hands|haggstrom=Häggström|key|living_mice|mice_on_venus|minecraft=Minecraft|oxygene|subwoofer_lullaby|sweden|wet_hands");
    add(&mut v, "C418", "game/creative", "aria_math|biome_fest|blind_spots|dreiton|haunt_muskie|taswell");
    add(&mut v, "C418", "game/nether", "ballad_of_the_cats|concrete_halls|dead_voxel|warmth");
    add(&mut v, "C418", "game/end", "alpha|boss|the_end");
    add(&mut v, "C418", "game/water", "axolotl|dragon_fish|shuniji");
    add(&mut v, "C418", "menu", "beginning_2|floating_trees|moog_city_2|mutation");
    add(&mut v, "Lena Raine", "game/nether/crimson_forest", "chrysopoeia");
    add(&mut v, "Lena Raine", "game/nether/nether_wastes", "rubedo");
    add(&mut v, "Lena Raine", "game/nether/soulsand_valley", "so_below");
    add(&mut v, "Lena Raine", "game", "infinite_amethyst|left_to_bloom|one_more_day|stand_tall|wending|ancestry");
    add(&mut v, "Lena Raine", "game/swamp", "aerie|firebugs|labyrinthine");
    add(&mut v, "Kumi Tanioka", "game", "an_ordinary_day|comforting_memories|floating_dream");
    add(&mut v, "Aaron Cherof", "game", "a_familiar_room|bromeliad|crescent_dunes|echo_in_the_wind");
    v
}

/// The mod sound event for a vanilla file id (`spotlight:music.game.sweden`).
pub fn event_id(file_id: &str) -> String {
    let path = file_id.strip_prefix("minecraft:").unwrap_or(file_id);
    if path.starts_with("records/") {
        format!("spotlight:music.{}", path.replace('/', "."))
    } else {
        format!("spotlight:{}", path.replace('/', "."))
    }
}

const DISCS: &[(&str, &str, &str)] = &[
    ("13", "13", "C418"),
    ("cat", "cat", "C418"),
    ("blocks", "blocks", "C418"),
    ("chirp", "chirp", "C418"),
    ("far", "far", "C418"),
    ("mall", "mall", "C418"),
    ("mellohi", "mellohi", "C418"),
    ("stal", "stal", "C418"),
    ("strad", "strad", "C418"),
    ("ward", "ward", "C418"),
    ("11", "11", "C418"),
    ("wait", "wait", "C418"),
    ("pigstep", "Pigstep", "Lena Raine"),
    ("otherside", "otherside", "Lena Raine"),
    ("5", "5", "Samuel Åberg"),
    ("relic", "Relic", "Aaron Cherof"),
    ("creator", "Creator", "Lena Raine"),
    ("creator_music_box", "Creator (Music Box)", "Lena Raine"),
    ("precipice", "Precipice", "Aaron Cherof"),
    ("tears", "Tears", "toby fox"),
];

/// core/MusicMetadata.kt:37-41.
pub fn track(id: &str, event_ids: Vec<String>) -> MusicTrack {

    for (artist, folder, entry) in known() {
        let mut parts = entry.splitn(2, '=');
        let file = parts.next().unwrap_or("");
        let title = parts.next().map(|s| s.to_string()).unwrap_or_else(|| humanize(file));
        let full = format!("minecraft:music/{folder}/{file}");
        if full == id {
            return MusicTrack { id: id.to_string(), title, artist: Some(artist.to_string()), event_ids };
        }
    }
    let tail = id.rsplit('/').next().unwrap_or(id);
    let tail = tail.rsplit(':').next().unwrap_or(tail);
    MusicTrack { id: id.to_string(), title: humanize(tail), artist: None, event_ids }
}

/// Static catalog sorted by label, case-insensitive (MusicTracks.kt:100).
pub fn catalog() -> Vec<MusicTrack> {
    let mut out: Vec<MusicTrack> = known()
        .into_iter()
        .map(|(artist, folder, entry)| {
            let mut parts = entry.splitn(2, '=');
            let file = parts.next().unwrap_or("");
            let title = parts.next().map(|s| s.to_string()).unwrap_or_else(|| humanize(file));
            let id = format!("minecraft:music/{folder}/{file}");
            let ev = event_id(&id);
            MusicTrack { id, title, artist: Some(artist.to_string()), event_ids: vec![ev] }
        })
        .collect();
    out.extend(DISCS.iter().map(|(file, title, artist)| {
        let id = format!("minecraft:records/{file}");
        MusicTrack { event_ids: vec![event_id(&id)], id, title: (*title).to_string(), artist: Some((*artist).to_string()) }
    }));
    out.sort_by(|a, b| a.label().to_lowercase().cmp(&b.label().to_lowercase()));
    out
}

/// Translation metadata takes precedence; malformed/missing translations retain
/// known music metadata. Discs without translations have unknown artists.
pub fn translated_track(id: &str, events: Vec<String>, translate: impl Fn(&str) -> Option<String>) -> MusicTrack {
    let mut result = track(id, events);
    let key = id.strip_prefix("minecraft:").and_then(|path| {
        if path.starts_with("music/") { Some(path.replace('/', ".")) }
        else { path.strip_prefix("records/").map(|disc| format!("jukebox_song.minecraft.{disc}")) }
    });
    if let Some((artist, title)) = key.and_then(|key| translate(&key))
        .as_deref().and_then(|s| s.split_once(" - "))
        .filter(|(artist, title)| !artist.trim().is_empty() && !title.trim().is_empty()) {
        result.title = title.to_owned();
        result.artist = Some(artist.to_owned());
    }
    result
}

#[derive(Clone)]
struct SoundEntry { id: String, event: bool }
type Definitions = BTreeMap<String, Vec<SoundEntry>>;

fn registry_id(id: &str) -> Option<String> {
    let id = if id.contains(':') { id.to_owned() } else { format!("minecraft:{id}") };
    Identifier::parse_namespaced(&id).map(|id| id.to_string())
}

fn merge_definitions(definitions: &mut Definitions, namespace: &str, bytes: &[u8]) {
    if bytes.len() > 8 * 1024 * 1024 { return; }
    let Ok(serde_json::Value::Object(parsed)) = serde_json::from_slice(bytes) else { return; };
    for (name, registration) in parsed {
        let Some(id) = registry_id(&format!("{namespace}:{name}")) else { continue; };
        let Some(sounds) = registration.get("sounds").and_then(|s| s.as_array()) else { continue; };
        let target = definitions.entry(id).or_default();
        if registration.get("replace").and_then(|s| s.as_bool()) == Some(true) { target.clear(); }
        for sound in sounds {
            let name = sound.as_str().or_else(|| sound.get("name").and_then(|s| s.as_str()));
            let kind = sound.get("type").and_then(|s| s.as_str()).unwrap_or("file");
            if !matches!(kind, "file" | "event") { continue; }
            if let Some(id) = name.and_then(registry_id) { target.push(SoundEntry { id, event: kind == "event" }); }
        }
    }
}

fn resolve_tracks(definitions: &Definitions, loaded: &BTreeSet<String>, files: &BTreeSet<String>) -> Vec<MusicTrack> {
    let mut recordings: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    for root in definitions.keys().filter(|id| loaded.contains(*id)) {
        let mut remaining = 100_000usize;
        let mut stack = vec![(root.clone(), is_music_sound(root), vec![])];
        while let Some((event, music, mut visiting)) = stack.pop() {
            if remaining == 0 { break; }
            remaining -= 1;
            if visiting.len() > 64 || !loaded.contains(&event) || visiting.contains(&event) { continue; }
            visiting.push(event.clone());
            for sound in definitions.get(&event).into_iter().flatten() {
                if remaining == 0 { break; }
                remaining -= 1;
                let music = music || is_music_sound(&sound.id);
                if sound.event {
                    stack.push((sound.id.clone(), music, visiting.clone()));
                } else if music && files.contains(&sound.id) {
                    recordings.entry(sound.id.clone()).or_default().insert(root.clone());
                }
            }
        }
    }
    let mut tracks: Vec<_> = recordings.into_iter().map(|(id, events)| track(&id, events.into_iter().collect())).collect();
    tracks.sort_by_cached_key(|t| t.label().to_lowercase());
    tracks
}

/// Selected resource-pack graph, constrained to registered events and existing
/// file names. No recording is opened or downloaded. Event playback may select
/// another file from the same event; the SDK cannot force a specific recording.
pub fn runtime_catalog(host: &dyn ClientHost) -> Vec<MusicTrack> {
    let pack = PackType::ClientResources;
    let mut definitions = Definitions::new();
    for id in host.list_resources(pack, "", "sounds.json") {
        if id.path() != "sounds.json" { continue; }
        for bytes in host.resource_stack(pack, &id) { merge_definitions(&mut definitions, id.namespace(), &bytes); }
    }
    let loaded = host.sound_events().into_iter().map(|id| id.to_string()).collect();
    let files = host.list_resources(pack, "sounds", ".ogg").into_iter().filter_map(|id| {
        let path = id.path().strip_prefix("sounds/")?.strip_suffix(".ogg")?;
        Some(format!("{}:{path}", id.namespace()))
    }).collect();
    let mut tracks: Vec<_> = resolve_tracks(&definitions, &loaded, &files).into_iter()
        .map(|t| translated_track(&t.id, t.event_ids, |key| host.translate(key))).collect();
    tracks.sort_by_cached_key(|t| t.label().to_lowercase());
    tracks
}

/// platform/SoundControls.kt:169-173.
pub fn is_music_sound(id: &str) -> bool {
    let path = id.split_once(':').map_or(id, |(_, path)| path);
    path == "music"
        || path.starts_with("music.")
        || path.starts_with("music/")
        || path.starts_with("music_disc.")
        || path.starts_with("records/")
        || path.contains(".music.")
        || path.ends_with(".music")
        || path.contains("/music/")
}

/// ui/MusicPlayerScreen.kt:15-20 (wrap-around prev/next).
pub fn adjacent_music_track(ids: &[String], current: Option<&str>, direction: i32) -> Option<String> {
    if ids.is_empty() {
        return None;
    }
    let index = current.and_then(|c| ids.iter().position(|i| i == c));
    let n = ids.len() as i64;
    let idx = match index {
        None => {
            if direction < 0 { n - 1 } else { 0 }
        }
        Some(i) => (i as i64 + if direction < 0 { -1 } else { 1 }).rem_euclid(n),
    };
    Some(ids[idx as usize].clone())
}

/// A `SoundPlay` for a track on the Music source, looping, at the listener
/// (Kotlin TrackSoundInstance). Built from `SoundPlay::ui` then re-sourced so
/// `sound_source_pause/stop(Music)` reaches it. Coordinator may play it via
/// `play_local_sound`; the primary path is the music hook (`apply_music`).
pub fn track_sound(t: &MusicTrack) -> SoundPlay {
    let ev = t.event_ids.first().cloned().unwrap_or_else(|| event_id(&t.id));
    let mut sp = SoundPlay::ui(&ev).looping(0);
    sp.source = SoundSource::Music;
    sp
}

/// Player state + hook glue. Host calls only on hook threads (coordinator).
pub struct MusicPlayer {
    tracks: Vec<MusicTrack>,
    selected: Option<usize>,
    playing: Option<usize>,
    paused: bool,
    endless: bool,
}

impl Default for MusicPlayer {
    fn default() -> Self {
        Self::new()
    }
}

impl MusicPlayer {
    pub fn new() -> Self {
        MusicPlayer { tracks: catalog(), selected: None, playing: None, paused: false, endless: false }
    }

    /// Call on screen open/resource reload/language change, on the client hook.
    /// Preserve selection/owned intent by recording ID, never by stale index.
    pub fn refresh_catalog(&mut self, host: &dyn ClientHost) {
        let selected = self.selected_id().map(str::to_owned);
        let playing = self.now_playing().map(|t| t.id.clone());
        self.tracks = runtime_catalog(host);
        self.selected = selected.and_then(|id| self.tracks.iter().position(|t| t.id == id));
        self.playing = playing.and_then(|id| self.tracks.iter().position(|t| t.id == id));
        if self.playing.is_none() { self.paused = false; }
    }

    pub fn tracks(&self) -> &[MusicTrack] {
        &self.tracks
    }
    pub fn selected_id(&self) -> Option<&str> {
        self.selected.map(|i| self.tracks[i].id.as_str())
    }
    pub fn now_playing(&self) -> Option<&MusicTrack> {
        self.playing.map(|i| &self.tracks[i])
    }
    pub fn paused(&self) -> bool {
        self.paused
    }
    pub fn endless(&self) -> bool {
        self.endless
    }
    pub fn set_endless(&mut self, v: bool) {
        self.endless = v;
    }

    pub fn load_prefs(&mut self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        self.endless = MusicPrefs::load(files)?.endless;
        Ok(())
    }
    pub fn save_prefs(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        MusicPrefs { endless: self.endless }.save(files)
    }

    pub fn select(&mut self, id: &str) -> bool {
        match self.tracks.iter().position(|t| t.id == id) {
            Some(i) => {
                self.selected = Some(i);
                true
            }
            None => false,
        }
    }

    /// Start the selected track (music hook picks it up next tick).
    pub fn play(&mut self, host: &dyn ClientHost) -> bool {
        let Some(i) = self.selected else { return false };
        self.playing = Some(i);
        self.paused = false;
        let _ = host.sound_source_pause(SoundSource::Music, false);
        true
    }

    /// ui/MusicPlayerScreen.kt:115-120.
    pub fn skip(&mut self, host: &dyn ClientHost, direction: i32) -> bool {
        let ids: Vec<String> = self.tracks.iter().map(|t| t.id.clone()).collect();
        let cur = self.playing.or(self.selected).map(|i| self.tracks[i].id.clone());
        let Some(next) = adjacent_music_track(&ids, cur.as_deref(), direction) else { return false };
        self.select(&next);
        self.play(host)
    }

    pub fn toggle_pause(&mut self, host: &dyn ClientHost) -> bool {
        if self.playing.is_none() {
            return false;
        }
        if !host.sound_source_pause(SoundSource::Music, !self.paused) { return false; }
        self.paused = !self.paused;
        true
    }

    pub fn stop(&mut self, host: &dyn ClientHost) -> bool {
        if self.playing.is_none() {
            return false;
        }
        if !host.sound_source_stop(SoundSource::Music) { return false; }
        self.playing = None;
        self.paused = false;
        true
    }

    /// `Hooks::music`: select the owned track (delay 0, replace) so the game
    /// streams it; leave vanilla's choice when nothing is owned.
    pub fn apply_music(&self, event: &mut MusicEvent<'_>) {
        if let Some(i) = self.playing {
            let t = &self.tracks[i];
            let ev = t.event_ids.first().cloned().unwrap_or_else(|| event_id(&t.id));
            *event.music = Some(Music::new(&ev, 0, 0, true));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn discs_have_metadata_and_registered_file_events() {
        let sounds: serde_json::Value = serde_json::from_str(include_str!("../assets/spotlight/sounds.json")).unwrap();
        for (file, title, artist) in DISCS {
            let id = format!("minecraft:records/{file}");
            let event = event_id(&id);
            let t = translated_track(&id, vec![event.clone()], |_| Some(format!("{artist} - {title}")));
            assert_eq!((&*t.title, t.artist.as_deref()), (*title, Some(*artist)));
            assert!(catalog().contains(&t));
            assert_eq!(sounds[event.trim_start_matches("spotlight:")]["sounds"][0]["name"], id);
        }
        assert_eq!(track("minecraft:records/unknown", vec![]).artist, None);
    }
    #[test]
    fn runtime_registry_graph_and_missing_metadata() {
        let mut definitions = Definitions::new();
        merge_definitions(&mut definitions, "pack", br#"{
            "music.root":{"sounds":[{"name":"pack:cycle","type":"event"},"pack:music/new_piece","pack:music/missing"]},
            "cycle":{"sounds":[{"name":"pack:music.root","type":"event"},"pack:records/custom"]},
            "unregistered":{"sounds":["pack:music/hidden"]},
            "invalid id":{"sounds":["pack:music/invalid"]}
        }"#);
        let loaded = ["pack:music.root", "pack:cycle"].map(str::to_owned).into_iter().collect();
        let files = ["pack:music/new_piece", "pack:records/custom", "pack:music/hidden"].map(str::to_owned).into_iter().collect();
        let tracks = resolve_tracks(&definitions, &loaded, &files);
        assert_eq!(tracks.len(), 2);
        let new = tracks.iter().find(|t| t.id == "pack:music/new_piece").unwrap();
        assert_eq!(new.title, "New Piece");
        assert_eq!(new.artist, None);
        assert_eq!(new.event_ids, ["pack:cycle", "pack:music.root"]);
        assert!(!definitions.contains_key("pack:invalid id"));
        merge_definitions(&mut definitions, "pack", br#"{"music.root":{"replace":true,"sounds":[]}}"#);
        assert_eq!(resolve_tracks(&definitions, &loaded, &files).len(), 1);
        assert_eq!(registry_id("music.menu").as_deref(), Some("minecraft:music.menu"));
        assert_eq!(registry_id("bad:ID"), None);
    }

    #[test]
    fn disc_translation_precedence_and_absence() {
        let disc = "minecraft:records/new_disc";
        let t = translated_track(disc, vec![], |key| {
            assert_eq!(key, "jukebox_song.minecraft.new_disc");
            Some("Composer - New - Disc".into())
        });
        assert_eq!(t.title, "New - Disc");
        assert_eq!(t.artist.as_deref(), Some("Composer"));
        for value in [None, Some("Missing separator"), Some(" - Title"), Some("Artist - ")] {
            let t = translated_track(disc, vec![], |_| value.map(str::to_owned));
            assert_eq!(t.title, "New Disc");
            assert_eq!(t.artist, None);
        }
        assert_eq!(track("minecraft:records/cat", vec![]).artist, None);
        let t = translated_track("other:records/cat", vec![], |_| panic!("non-vanilla translation"));
        assert_eq!(t.artist, None);
        let t = translated_track("minecraft:music/game/sweden", vec![], |_| Some("Local artist - Local title".into()));
        assert_eq!(t.title, "Local title");
    }

    #[test]
    fn humanize_splits_and_titlecases() {
        assert_eq!(humanize("dry_hands"), "Dry Hands");
        assert_eq!(humanize("subwoofer_lullaby"), "Subwoofer Lullaby");
        assert_eq!(humanize("a-b.c"), "A B C");
    }

    #[test]
    fn metadata_overrides_and_fallback() {
        let t = track("minecraft:music/game/haggstrom", vec![]);
        assert_eq!(t.title, "Häggström");
        assert_eq!(t.artist.as_deref(), Some("C418"));
        let u = track("minecraft:music/game/unknown_file", vec![]);
        assert_eq!(u.title, "Unknown File");
        assert_eq!(u.artist, None);
        assert_eq!(u.label(), "Unknown File — Unknown artist");
    }

    #[test]
    fn catalog_sorted_and_events_are_music() {
        let c = catalog();
        assert!(c.len() >= 40);
        let labels: Vec<String> = c.iter().map(|t| t.label().to_lowercase()).collect();
        let mut sorted = labels.clone();
        sorted.sort();
        assert_eq!(labels, sorted);
        for t in &c {
            assert!(is_music_sound(&t.event_ids[0]), "{}", t.event_ids[0]);
        }
    }

    #[test]
    fn is_music_sound_rules() {
        assert!(is_music_sound("minecraft:music/game/sweden"));
        assert!(is_music_sound("minecraft:music.menu"));
        assert!(is_music_sound("minecraft:music_disc.cat"));
        assert!(is_music_sound("pack:records/custom"));
        assert!(is_music_sound("spotlight:music.game.clark"));
        assert!(!is_music_sound("minecraft:entity.pig.ambient"));
    }

    #[test]
    fn adjacent_wraps_and_defaults() {
        let ids: Vec<String> = ["a", "b", "c"].iter().map(|s| s.to_string()).collect();
        assert_eq!(adjacent_music_track(&ids, Some("a"), -1).as_deref(), Some("c"));
        assert_eq!(adjacent_music_track(&ids, Some("c"), 1).as_deref(), Some("a"));
        assert_eq!(adjacent_music_track(&ids, None, 1).as_deref(), Some("a"));
        assert_eq!(adjacent_music_track(&ids, None, -1).as_deref(), Some("c"));
        assert_eq!(adjacent_music_track(&[], None, 1), None);
    }

    #[test]
    fn event_id_maps_namespace() {
        assert_eq!(event_id("minecraft:music/game/sweden"), "spotlight:music.game.sweden");
        assert_eq!(event_id("minecraft:music/menu/beginning_2"), "spotlight:music.menu.beginning_2");
    }

    #[test]
    fn apply_music_selects_owned_only() {
        let mut p = MusicPlayer::new();
        let mut none: Option<Music> = None;
        let mut ev = MusicEvent { music: &mut none, volume: 1.0 };
        p.apply_music(&mut ev);
        assert!(ev.music.is_none());
        assert!(p.select("minecraft:music/game/sweden"));
        // play() needs a host; set state directly for the pure check.
        p.playing = Some(p.selected.unwrap());
        p.apply_music(&mut ev);
        assert_eq!(ev.music.as_ref().unwrap().sound, "spotlight:music.game.sweden");
        assert!(ev.music.as_ref().unwrap().replace_current_music);
    }

    #[test]
    fn track_sound_on_music_source_looping() {
        let t = track("minecraft:music/game/sweden", vec![event_id("minecraft:music/game/sweden")]);
        let sp = track_sound(&t);
        assert_eq!(sp.source, SoundSource::Music);
        assert!(sp.looping);
        assert!(sp.relative);
    }
}
