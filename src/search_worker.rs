//! Owned palette search snapshots and a latest-request-wins worker.
//! Build snapshots on the UI thread; never put SDK handles in them.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock, Weak};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::fuzzy;

/// `value` is the caller's catalog index, not an index into this snapshot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Entry {
    pub value: usize,
    pub id: String,
    pub fields: Vec<String>,
}

/// Immutable snapshot. Rebuild when catalog contents, favorites or recency change.
pub struct Index {
    entries: Vec<Entry>,
    fields: Vec<OnceLock<Vec<fuzzy::Field>>>,
    favorites: HashSet<String>,
    recent: HashMap<String, usize>,
}

impl Index {
    pub fn new(entries: Vec<Entry>, favorites: Vec<String>, recent: Vec<String>) -> Self {
        let mut positions = HashMap::new();
        for (i, id) in recent.into_iter().enumerate() { positions.entry(id).or_insert(i); }
        let fields = (0..entries.len()).map(|_| OnceLock::new()).collect();
        Self { entries, fields, favorites: favorites.into_iter().collect(), recent: positions }
    }

    pub fn len(&self) -> usize { self.entries.len() }
    pub fn is_empty(&self) -> bool { self.entries.is_empty() }

    fn fields(&self, i: usize, cancelled: &impl Fn() -> bool) -> Option<&[fuzzy::Field]> {
        let cache = &self.fields[i];
        if cache.get().is_none() {
            let entry = &self.entries[i];
            let fields = fuzzy::Field::entry(&entry.id, entry.fields.iter().map(String::as_str), cancelled)?;
            // Publish only complete entries; cancelled searches leave no partial cache.
            let _ = cache.set(fields);
        }
        cache.get().map(Vec::as_slice)
    }

    fn step(&self, mut next: usize, budget: Duration, max_entries: usize) -> usize {
        let start = Instant::now();
        let end = self.len().min(next.saturating_add(max_entries));
        while next < end && start.elapsed() < budget {
            let entry = &self.entries[next];
            let size = entry.fields.iter().chain([&entry.id]).flat_map(|s| s.encode_utf16()).take(4097).count();
            if size <= 4096 {
                for field in self.fields(next, &|| false).unwrap() { let _ = field.words(); }
            }
            next += 1;
        }
        next
    }

    fn search(&self, query: &str, limit: usize, cancelled: impl Fn() -> bool) -> Option<Vec<(usize, i32)>> {
        fuzzy::rank_by(query, self.len(), limit, &cancelled, |i| self.fields(i, &cancelled), |i| {
            let entry = &self.entries[i];
            (!self.favorites.contains(&entry.id), self.recent.get(&entry.id).copied().unwrap_or(usize::MAX), entry.value)
        })
    }
}

struct Request { generation: u64, index: Arc<Index>, query: String, limit: usize }

#[derive(Default)]
struct State {
    generation: u64,
    pending: Option<Request>,
    completed: Option<SearchResult>,
    running: Option<Arc<AtomicBool>>,
    evidence: VecDeque<(Weak<Index>, String, usize, u8)>,
    stopped: bool,
}

/// Results are tagged so callers can associate them with their current UI state.
#[derive(Debug, PartialEq, Eq)]
pub struct SearchResult {
    pub generation: u64,
    pub matches: Vec<(usize, i32)>,
}

impl State {
    fn invalidate(&mut self) {
        self.generation = self.generation.checked_add(1).expect("search generation exhausted");
        if let Some(cancelled) = &self.running { cancelled.store(true, Ordering::Relaxed); }
        self.pending = None;
        self.completed = None;
    }

    fn streak(&mut self, index: &Arc<Index>, query: &str, limit: usize) -> Option<&mut u8> {
        let pos = self.evidence.iter().position(|(i, q, l, _)| {
            i.as_ptr() == Arc::as_ptr(index) && q == query && *l == limit
        })?;
        let entry = self.evidence.remove(pos).unwrap();
        self.evidence.push_back(entry);
        Some(&mut self.evidence.back_mut().unwrap().3)
    }

    fn fast(&mut self, index: &Arc<Index>, query: &str, limit: usize) -> u8 {
        self.streak(index, query, limit).copied().unwrap_or(0)
    }

    fn sample(&mut self, index: Arc<Index>, query: String, limit: usize, fast: bool) {
        if let Some(streak) = self.streak(&index, &query, limit) {
            *streak = if fast { (*streak + 1).min(3) } else { 0 };
        } else {
            if self.evidence.len() == 64 { self.evidence.pop_front(); }
            self.evidence.push_back((Arc::downgrade(&index), query, limit, u8::from(fast)));
        }
    }
}

/// Unknown workloads run in the background; three within-budget samples allow inline search.
/// Catalog identity is the `Arc<Index>` allocation; reuse it until the snapshot changes.
pub struct SearchWorker {
    shared: Arc<(Mutex<State>, Condvar)>,
    thread: Option<JoinHandle<()>>,
    budget: Duration,
    warming: Weak<Index>,
    next: usize,
}

impl SearchWorker {
    pub fn new(budget: Duration) -> Self {
        assert!(!budget.is_zero(), "search budget must be positive");
        let shared = Arc::new((Mutex::new(State::default()), Condvar::new()));
        let worker = Arc::clone(&shared);
        let thread = thread::spawn(move || loop {
            let (lock, wake) = &*worker;
            let mut state = lock.lock().unwrap();
            while state.pending.is_none() && !state.stopped { state = wake.wait(state).unwrap(); }
            if state.stopped { break; }
            let request = state.pending.take().unwrap();
            let cancelled = Arc::new(AtomicBool::new(false));
            state.running = Some(cancelled.clone());
            drop(state);
            let start = Instant::now();
            let matches = request.index.search(&request.query, request.limit, || cancelled.load(Ordering::Relaxed));
            let elapsed = start.elapsed();
            let mut state = lock.lock().unwrap();
            if !state.stopped && state.generation == request.generation {
                if let Some(matches) = matches {
                    state.sample(request.index, request.query, request.limit, elapsed <= budget);
                    state.completed = Some(SearchResult { generation: request.generation, matches });
                }
            }
            state.running = None;
        });
        Self { shared, thread: Some(thread), budget, warming: Weak::new(), next: 0 }
    }

    /// Supersedes all prior requests and results. Returns an immediate result for
    /// proven-fast workloads, otherwise `None`; retrieve background results with `poll`.
    pub fn submit(&mut self, index: Arc<Index>, query: String, limit: usize) -> Option<SearchResult> {
        let (lock, wake) = &*self.shared;
        let mut state = lock.lock().unwrap();
        state.invalidate();
        let generation = state.generation;
        if self.warming.as_ptr() != Arc::as_ptr(&index) {
            self.warming = Arc::downgrade(&index);
            self.next = 0;
        }
        if state.running.is_none() && state.fast(&index, &query, limit) >= 3 {
            drop(state);
            let start = Instant::now();
            let matches = index.search(&query, limit, || false).unwrap();
            let elapsed = start.elapsed();
            let mut state = lock.lock().unwrap();
            state.sample(index, query, limit, elapsed <= self.budget);
            Some(SearchResult { generation, matches })
        } else {
            state.pending = Some(Request { generation, index, query, limit });
            wake.notify_one();
            None
        }
    }

    /// Invalidate pending, running and completed work, including on palette close.
    pub fn cancel(&mut self) {
        let mut state = self.shared.0.lock().unwrap();
        state.invalidate();
        state.evidence.clear();
        self.warming = Weak::new();
    }

    pub fn poll(&mut self) -> Option<SearchResult> {
        let mut state = self.shared.0.lock().unwrap();
        if state.running.is_some() || state.pending.is_some() { return None; }
        let result = state.completed.take();
        drop(state);
        // Only warm the current snapshot while idle. Exclusive access prevents
        // submit/cancel from changing the generation during this step.
        if let Some(index) = self.warming.upgrade() {
            if self.next < index.len() { self.next = index.step(self.next, Duration::from_millis(2), 64); }
        }
        result
    }
}

impl Drop for SearchWorker {
    fn drop(&mut self) {
        let (lock, wake) = &*self.shared;
        let mut state = lock.lock().unwrap();
        state.stopped = true;
        state.invalidate();
        wake.notify_one();
        drop(state);
        if let Some(thread) = self.thread.take() { let _ = thread.join(); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, Instant};

    fn index() -> Arc<Index> {
        Arc::new(Index::new(vec![
            Entry { value: 8, id: "a".into(), fields: vec!["red".into(), "stone".into()] },
            Entry { value: 3, id: "b".into(), fields: vec!["red stone".into()] },
            Entry { value: 4, id: "c".into(), fields: vec!["red stone".into()] },
        ], vec!["c".into()], vec!["b".into(), "a".into(), "b".into()]))
    }

    #[test]
    fn ranking_matches_existing_implementation() {
        let index = index();
        let entries: Vec<_> = index.entries.iter().map(|e| (e.id.as_str(), e.fields.iter().map(String::as_str).collect::<Vec<_>>())).collect();
        let refs: Vec<_> = entries.iter().map(|(id, fields)| (*id, fields.as_slice())).collect();
        for query in ["", "red stone", "stnoe", "RED", "zz"] {
            let expected: Vec<_> = fuzzy::rank_fields(query, &refs, &["c"], &["b", "a", "b"], 2)
                .into_iter().map(|(i, score)| (index.entries[i].value, score)).collect();
            assert_eq!(index.search(query, 2, || false).unwrap(), expected);
        }
        assert!(index.search("stone", 10, || true).is_none());
    }

    #[test]
    fn namespaced_id_and_metadata_are_searchable_fields() {
        let id = "item:minecraft:stone";
        let fields = ["Stone", "minecraft:stone", "Building Blocks"];
        let index = Index::new(vec![Entry {
            value: 17, id: id.into(), fields: fields.iter().map(|s| s.to_string()).collect(),
        }], vec![], vec![]);
        let query = "ITEM:Minecraft:Stone blocks";
        assert_eq!(index.search(query, 1, || false), Some(vec![(17, 15)]));
        assert_eq!(fuzzy::rank_fields(query, &[(id, &fields)], &[], &[], 1), vec![(0, 15)]);
    }

    #[test]
    fn lazy_partial_and_oversized_snapshots_keep_the_same_order() {
        let index = Index::new(vec![
            Entry { value: 40, id: "dup".into(), fields: vec![" RED ".into(), "Stone".into()] },
            Entry { value: 2, id: "dup".into(), fields: vec!["red".into(), "STONE".into()] },
            Entry { value: 1, id: "big".into(), fields: vec!["x".repeat(4097), "red stone".into()] },
        ], vec![], vec![]);
        assert_eq!(index.search("red", 0, || true), Some(vec![]));
        assert_eq!(index.search("", 2, || false), Some(vec![(40, 0), (2, 0)]));
        assert!(index.fields.iter().all(|cache| cache.get().is_none()));
        assert_eq!(index.step(0, Duration::ZERO, 64), 0);
        assert_eq!(index.step(0, Duration::MAX, 1), 1);
        let first = index.fields[0].get().unwrap();
        assert_eq!(first[0].words().collect::<Vec<_>>(), ["red"]);
        assert!(index.fields[1].get().is_none());
        assert_eq!(index.step(1, Duration::MAX, 64), 3);
        assert!(index.fields[2].get().is_none());
        assert_eq!(index.search("red stone", 1, || false), Some(vec![(40, 0)]));
        assert_eq!(index.search("RED stone", usize::MAX, || false), Some(vec![(40, 0), (2, 0), (1, 25)]));
        assert!(std::ptr::eq(first, index.fields[0].get().unwrap()));
        assert!(index.fields[2].get().is_some());
    }

    #[test]
    fn cancelled_field_build_never_publishes_a_partial_entry() {
        let index = index();
        let calls = std::cell::Cell::new(0);
        assert!(index.fields(0, &|| { calls.set(calls.get() + 1); calls.get() == 2 }).is_none());
        assert!(index.fields[0].get().is_none());
        assert_eq!(index.search("red stone", 1, || false), Some(vec![(8, 0)]));
    }

    #[test]
    fn superseding_running_work_cancels_it_and_replaces_pending_work() {
        let index = index();
        let mut worker = SearchWorker::new(Duration::from_secs(1));
        let deadline = Instant::now() + Duration::from_secs(5);
        // Hold the first cache cell so generation 1 cannot finish before submission 3.
        index.fields[0].get_or_init(|| {
            assert!(worker.submit(index.clone(), "red".into(), 3).is_none());
            let running = loop {
                if let Some(flag) = worker.shared.0.lock().unwrap().running.clone() { break flag; }
                assert!(Instant::now() < deadline, "worker did not start");
                thread::yield_now();
            };
            assert!(worker.submit(index.clone(), "missing".into(), 3).is_none());
            assert!(running.load(Ordering::Relaxed));
            assert!(worker.submit(index.clone(), "stone".into(), 1).is_none());
            fuzzy::Field::entry("a", ["red", "stone"].into_iter(), &|| false).unwrap()
        });
        let result = loop {
            if let Some(result) = worker.poll() { break result; }
            assert!(Instant::now() < deadline, "latest search timed out");
            thread::yield_now();
        };
        assert_eq!(result, SearchResult { generation: 3, matches: vec![(8, 0)] });
        assert_eq!(worker.shared.0.lock().unwrap().fast(&index, "red", 3), 0);
        worker.cancel();
        assert!(worker.shared.0.lock().unwrap().evidence.is_empty());
    }

    #[test]
    fn evidence_is_scoped_bounded_and_slow_samples_reset_it() {
        let index = index();
        let other = self::index();
        let mut state = State::default();
        for _ in 0..3 { state.sample(index.clone(), "red".into(), 10, true); }
        assert_eq!(state.fast(&index, "red", 10), 3);
        assert_eq!(state.fast(&index, "red", 2), 0);
        assert_eq!(state.fast(&other, "red", 10), 0);
        state.sample(index.clone(), "red".into(), 10, false);
        assert_eq!(state.fast(&index, "red", 10), 0);
        assert_eq!(state.evidence.len(), 1);
        for n in 0..64 { state.sample(index.clone(), n.to_string(), 10, true); }
        assert_eq!(state.fast(&index, "0", 10), 1);
        state.sample(index.clone(), "slow".into(), 10, false);
        assert_eq!(state.evidence.len(), 64);
        assert_eq!(state.fast(&index, "1", 10), 0);
        assert_eq!(state.fast(&index, "0", 10), 1);
        assert_eq!(Arc::strong_count(&index), 1);
    }

    #[test]
    fn latest_request_and_cancel_discard_stale_results() {
        let index = index();
        let mut worker = SearchWorker::new(Duration::from_secs(1));
        assert!(worker.submit(index.clone(), "red".into(), 10).is_none());
        assert!(worker.submit(index.clone(), "zz".into(), 10).is_none());
        let deadline = Instant::now() + Duration::from_secs(5);
        let result = loop {
            if let Some(result) = worker.poll() { break result; }
            assert!(Instant::now() < deadline, "worker timed out");
            thread::yield_now();
        };
        assert_eq!(result.generation, 2);
        assert!(result.matches.is_empty());
        worker.submit(index.clone(), "red".into(), 10);
        worker.cancel();
        assert!(worker.poll().is_none());
        let mut inline = SearchWorker::new(Duration::from_secs(1));
        for _ in 0..3 {
            assert!(inline.submit(index.clone(), "red stone".into(), 2).is_none());
            let deadline = Instant::now() + Duration::from_secs(5);
            while inline.poll().is_none() {
                assert!(Instant::now() < deadline, "worker timed out");
                thread::yield_now();
            }
        }
        assert_eq!(inline.submit(index, "red stone".into(), 2).unwrap().matches, vec![(8, 0), (4, 25)]);
    }
}
