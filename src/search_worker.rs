//! Owned palette search snapshots and a latest-request-wins worker.
//! Build snapshots on the UI thread; never put SDK handles in them.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, Condvar, Mutex};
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
    favorites: HashSet<String>,
    recent: HashMap<String, usize>,
}

impl Index {
    pub fn new(entries: Vec<Entry>, favorites: Vec<String>, recent: Vec<String>) -> Self {
        let mut positions = HashMap::new();
        for (i, id) in recent.into_iter().enumerate() { positions.entry(id).or_insert(i); }
        Self { entries, favorites: favorites.into_iter().collect(), recent: positions }
    }

    pub fn len(&self) -> usize { self.entries.len() }
    pub fn is_empty(&self) -> bool { self.entries.is_empty() }

    fn search(&self, query: &str, limit: usize, cancelled: impl Fn() -> bool) -> Option<Vec<(usize, i32)>> {
        let query = query.to_lowercase();
        let words: Vec<_> = query.trim().split_ascii_whitespace().collect();
        let mut matches = Vec::new();
        for (i, entry) in self.entries.iter().enumerate() {
            if cancelled() { return None; }
            let score = words.iter().try_fold(0i32, |total, word| {
                entry.fields.iter().filter(|field| !field.trim().is_empty())
                    .filter_map(|field| fuzzy::score(word, field)).min()
                    .map(|score| total.saturating_add(score))
            });
            if let Some(score) = score {
                matches.push((score, !self.favorites.contains(&entry.id),
                    self.recent.get(&entry.id).copied().unwrap_or(usize::MAX), i));
            }
        }
        if cancelled() { return None; }
        matches.sort_unstable();
        if cancelled() { return None; }
        Some(matches.into_iter().take(limit).map(|(score, _, _, i)| (self.entries[i].value, score)).collect())
    }
}

struct Request { generation: u64, index: Arc<Index>, query: String, limit: usize }

#[derive(Default)]
struct State {
    generation: u64,
    pending: Option<Request>,
    completed: Option<SearchResult>,
    running: bool,
    evidence: VecDeque<(Arc<Index>, String, usize, u8)>,
    stopped: bool,
}

/// Results are tagged so callers can associate them with their current UI state.
#[derive(Debug, PartialEq, Eq)]
pub struct SearchResult {
    pub generation: u64,
    pub matches: Vec<(usize, i32)>,
}

impl State {
    fn fast(&mut self, index: &Arc<Index>, query: &str, limit: usize) -> u8 {
        if let Some(pos) = self.evidence.iter().position(|(i, q, l, _)| Arc::ptr_eq(i, index) && q == query && *l == limit) {
            let entry = self.evidence.remove(pos).unwrap();
            let fast = entry.3;
            self.evidence.push_back(entry);
            fast
        } else { 0 }
    }

    fn sample(&mut self, index: Arc<Index>, query: String, limit: usize, fast: bool) {
        let previous = self.fast(&index, &query, limit);
        if let Some(pos) = self.evidence.iter().position(|(i, q, l, _)| Arc::ptr_eq(i, &index) && q == &query && *l == limit) {
            self.evidence.remove(pos);
        }
        if self.evidence.len() == 64 { self.evidence.pop_front(); }
        self.evidence.push_back((index, query, limit, if fast { (previous + 1).min(3) } else { 0 }));
    }
}

/// Unknown workloads run in the background; three within-budget samples allow inline search.
/// Catalog identity is the `Arc<Index>` allocation; reuse it until the snapshot changes.
pub struct SearchWorker {
    shared: Arc<(Mutex<State>, Condvar)>,
    thread: Option<JoinHandle<()>>,
    budget: Duration,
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
            state.running = true;
            drop(state);
            let start = Instant::now();
            let matches = request.index.search(&request.query, request.limit, || {
                let state = lock.lock().unwrap();
                state.stopped || state.generation != request.generation
            });
            let elapsed = start.elapsed();
            let mut state = lock.lock().unwrap();
            if !state.stopped && state.generation == request.generation {
                if let Some(matches) = matches {
                    state.sample(request.index, request.query, request.limit, elapsed <= budget);
                    state.completed = Some(SearchResult { generation: request.generation, matches });
                }
            }
            state.running = false;
        });
        Self { shared, thread: Some(thread), budget }
    }

    /// Supersedes all prior requests and results. Returns an immediate result for
    /// proven-fast workloads, otherwise `None`; retrieve background results with `poll`.
    pub fn submit(&mut self, index: Arc<Index>, query: String, limit: usize) -> Option<SearchResult> {
        let (lock, wake) = &*self.shared;
        let mut state = lock.lock().unwrap();
        state.generation = state.generation.checked_add(1).expect("search generation exhausted");
        let generation = state.generation;
        state.pending = None;
        state.completed = None;
        if !state.running && state.fast(&index, &query, limit) >= 3 {
            state.running = true;
            drop(state);
            let start = Instant::now();
            let matches = index.search(&query, limit, || false).unwrap();
            let elapsed = start.elapsed();
            let mut state = lock.lock().unwrap();
            state.sample(index, query, limit, elapsed <= self.budget);
            state.running = false;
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
        state.generation = state.generation.checked_add(1).expect("search generation exhausted");
        state.pending = None;
        state.completed = None;
        state.evidence.clear();
    }

    pub fn poll(&mut self) -> Option<SearchResult> {
        self.shared.0.lock().unwrap().completed.take()
    }
}

impl Drop for SearchWorker {
    fn drop(&mut self) {
        let (lock, wake) = &*self.shared;
        let mut state = lock.lock().unwrap();
        state.stopped = true;
        state.pending = None;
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
        for n in 0..65 { state.sample(index.clone(), n.to_string(), 10, true); }
        assert_eq!(state.evidence.len(), 64);
        assert_eq!(state.fast(&index, "0", 10), 0);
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
