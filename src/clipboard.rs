//! Spotlight-origin clipboard history. Never reads the system clipboard.
use mod_api::{ConfigFileError, ConfigFiles, ConfigPath};
use crate::storage::{parse_properties, write_properties};

const FILE: &str = "spotlight/clipboard-history.properties";
const MAX_FILE: usize = 1_048_576;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Entry {
    pub value: String,
    pub time: u64,
}

#[derive(Default)]
pub struct ClipboardHistory {
    pub entries: Vec<Entry>,
    pub error: Option<String>,
    loaded: bool,
    blocked: bool,
}

impl ClipboardHistory {
    /// Forget memory only; retained files are revalidated on the next enabled load.
    pub fn invalidate_cache(&mut self) {
        *self = Self::default();
    }

    pub fn entries(&self, enabled: bool) -> &[Entry] {
        if enabled { &self.entries } else { &[] }
    }

    pub fn load(&mut self, files: &dyn ConfigFiles, enabled: bool) {
        if !enabled { self.invalidate_cache(); return; }
        if self.loaded { return; }
        self.loaded = true;
        let result = (|| -> Result<Vec<Entry>, String> {
            let bytes = match files.read(&ConfigPath::new(FILE).map_err(|e| format!("{e:?}"))?) {
                Ok(bytes) => bytes,
                Err(ConfigFileError::NotFound) => return Ok(Vec::new()),
                Err(e) => return Err(format!("{e:?}")),
            };
            if bytes.len() > MAX_FILE { return Err("file too large".into()); }
            let text: String = bytes.iter().map(|&b| b as char).collect();
            let properties = parse_properties(&text).map_err(|e| e.to_string())?;
            let get = |key: &str| properties.iter().rev().find(|(k, _)| k == key).map(|(_, v)| v.as_str());
            let count = get("count").and_then(|v| v.parse::<usize>().ok()).filter(|&v| v <= 50).ok_or("invalid count")?;
            let mut entries = Vec::with_capacity(count);
            for i in 0..count {
                let value = get(&format!("entry.{i}.value")).ok_or("missing entry")?;
                if value.encode_utf16().count() > 16_384 { return Err("entry too large".into()); }
                let time = get(&format!("entry.{i}.time")).and_then(|v| v.parse().ok()).unwrap_or(0);
                entries.push(Entry { value: value.into(), time });
            }
            Ok(entries)
        })();
        match result {
            Ok(entries) => self.entries = entries,
            Err(e) => { self.blocked = true; self.error = Some(format!("History could not be loaded; original file preserved: {e}")); }
        }
    }

    pub fn add(&mut self, files: &dyn ConfigFiles, enabled: bool, value: &str, time: u64) {
        if !enabled { self.invalidate_cache(); return; }
        if value.trim().is_empty() || value.encode_utf16().count() > 16_384 { return; }
        self.load(files, true);
        self.entries.retain(|entry| entry.value != value);
        self.entries.insert(0, Entry { value: value.into(), time });
        self.entries.truncate(50);
        if self.blocked { return; }
        let mut properties = vec![("count".into(), self.entries.len().to_string())];
        for (i, entry) in self.entries.iter().enumerate() {
            properties.push((format!("entry.{i}.value"), entry.value.clone()));
            properties.push((format!("entry.{i}.time"), entry.time.to_string()));
        }
        let text = write_properties(&properties, "Spotlight local clipboard history");
        if text.len() > MAX_FILE {
            self.error = Some("History not saved: file too large".into());
            return;
        }
        self.error = match ConfigPath::new(FILE).and_then(|path| files.write(&path, text.as_bytes())) {
            Ok(()) => None,
            Err(e) => Some(format!("History not saved: {e:?}")),
        };
    }

    pub fn clear(&mut self, files: &dyn ConfigFiles) -> Result<(), String> {
        match ConfigPath::new(FILE).and_then(|path| files.delete(&path)) {
            Ok(()) | Err(ConfigFileError::NotFound) => (),
            Err(e) => {
                let error = format!("Could not clear clipboard history: {e:?}");
                self.error = Some(error.clone());
                return Err(error);
            }
        }
        self.entries.clear();
        self.blocked = false;
        self.loaded = true;
        self.error = None;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::tests::MockFiles;

    struct DeleteFails(MockFiles);
    impl ConfigFiles for DeleteFails {
        fn read(&self, p: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> { self.0.read(p) }
        fn write(&self, p: &ConfigPath, b: &[u8]) -> Result<(), ConfigFileError> { self.0.write(p, b) }
        fn list(&self, p: &ConfigPath, a: Option<&str>, n: u32) -> Result<Vec<mod_api::ConfigEntry>, ConfigFileError> { self.0.list(p, a, n) }
        fn stat(&self, p: &ConfigPath) -> Result<Option<mod_api::ConfigStat>, ConfigFileError> { self.0.stat(p) }
        fn delete(&self, _: &ConfigPath) -> Result<(), ConfigFileError> { Err(ConfigFileError::InvalidPath) }
    }

    #[test]
    fn clipboard_history_failed_clear_keeps_memory_and_file() {
        let files = DeleteFails(MockFiles::new());
        let mut history = ClipboardHistory::default();
        history.add(&files, true, "kept", 1);
        let before = files.0.get(FILE);
        let error = history.clear(&files).unwrap_err();
        assert_eq!(error, "Could not clear clipboard history: InvalidPath");
        assert_eq!(history.error.as_deref(), Some(error.as_str()));
        assert_eq!(history.entries[0].value, "kept");
        assert_eq!(files.0.get(FILE), before);
    }

    #[test]
    fn clipboard_history_disable_reenable_reloads_retained_file() {
        let files = MockFiles::new();
        let mut history = ClipboardHistory::default();
        history.add(&files, true, "retained", 1);
        let before = files.get(FILE);
        assert!(history.entries(false).is_empty());
        history.load(&files, false);
        assert!(history.entries.is_empty());
        assert!(!history.loaded);
        assert_eq!(files.get(FILE), before);
        history.load(&files, true);
        assert_eq!(history.entries(true)[0].value, "retained");
        history.add(&files, false, "not retained", 2);
        assert!(history.entries.is_empty());
        assert_eq!(files.get(FILE), before);
        history.load(&files, true);
        assert_eq!(history.entries.len(), 1);
        history.clear(&files).unwrap();
        history.invalidate_cache();
        history.load(&files, true);
        assert!(history.entries.is_empty());
        assert!(files.get(FILE).is_none());
    }

    #[test]
    fn clipboard_history_malformed_file_survives_disable_and_failed_delete() {
        let files = DeleteFails(MockFiles::new());
        let bad = b"count=2\nentry.0.value=partial\n".to_vec();
        files.0.put(FILE, bad.clone());
        let mut history = ClipboardHistory::default();
        for _ in 0..2 {
            history.load(&files, true);
            assert!(history.entries.is_empty());
            assert!(history.blocked);
            history.add(&files, true, "memory only", 1);
            assert!(history.clear(&files).is_err());
            assert!(history.blocked);
            history.load(&files, false);
            assert!(history.entries.is_empty());
            assert_eq!(files.0.get(FILE), Some(bad.clone()));
        }
        history.load(&files, true);
        history.add(&files, true, "still memory only", 2);
        assert_eq!(files.0.get(FILE), Some(bad));
        assert!(history.error.as_deref().unwrap().contains("original file preserved"));
    }

    #[test]
    fn clipboard_history_roundtrip_limits_and_corruption() {
        let files = MockFiles::new();
        let mut h = ClipboardHistory::default();
        h.add(&files, false, "private", 1);
        h.add(&files, true, "  ", 1);
        h.add(&files, true, &"😀".repeat(8193), 1);
        assert!(files.get(FILE).is_none());
        for i in 0..55 { h.add(&files, true, &format!("{i}"), i); }
        h.add(&files, true, "54", 99);
        assert_eq!(h.entries.len(), 50);
        assert_eq!(h.entries[0].time, 99);
        let mut loaded = ClipboardHistory::default();
        loaded.load(&files, true);
        assert_eq!(loaded.entries, h.entries);
        let bad = b"count=2\nentry.0.value=hello\n".to_vec();
        files.put(FILE, bad.clone());
        let mut corrupt = ClipboardHistory::default();
        corrupt.load(&files, true);
        assert!(corrupt.entries.is_empty());
        assert!(corrupt.error.is_some());
        corrupt.add(&files, true, "new", 1);
        assert_eq!(files.get(FILE), Some(bad));
        corrupt.clear(&files).unwrap();
        corrupt.add(&files, true, "recovered", 2);
        assert!(files.get(FILE).is_some());
    }
}
