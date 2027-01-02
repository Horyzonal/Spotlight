package zone.hory.spotlight.core

import java.util.concurrent.Executors

/**
 * Latest-only search. Inputs, workload keys, catalog keys and results must be immutable snapshots.
 * Generations must uniquely identify submissions, including across reset. Poll [state] on the UI thread.
 * Search must check its cancellation predicate during expensive work and must not touch live UI state.
 */
class AdaptiveSearch<I, W, C, R>(
    private val budgetNanos: Long,
    private val search: (I, () -> Boolean) -> R,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    data class Request<I, W, C>(val generation: Long, val input: I, val workload: W, val catalog: C)
    data class State<R>(val generation: Long?, val result: Result<R>?, val searching: Boolean)

    private class Job<I, W, C>(val request: Request<I, W, C>, val submitted: Long) {
        @Volatile var cancelled = false
    }
    private data class Evidence(var fast: Int = 0)

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "adaptive-search").apply { isDaemon = true }
    }
    private val evidence = object : LinkedHashMap<Pair<W, C>, Evidence>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<W, C>, Evidence>) = size > 64
    }
    private var current: Job<I, W, C>? = null
    private var running: Job<I, W, C>? = null
    private var pending: Job<I, W, C>? = null
    private var result: Result<R>? = null
    private var closed = false

    init { require(budgetNanos > 0) }

    /** Unknown or slow workloads run on the worker; proven fast workloads may run on the caller. */
    fun submit(request: Request<I, W, C>) {
        val job = Job(request, nanoTime())
        val synchronous = synchronized(lock) {
            check(!closed) { "AdaptiveSearch is closed" }
            current?.cancelled = true
            current = job
            result = null
            if (running != null) {
                pending = job
                false
            } else {
                running = job
                if ((evidence[request.workload to request.catalog]?.fast ?: 0) >= 3) true
                else { executor.execute { run(job) }; false }
            }
        }
        if (synchronous) run(job)
    }

    /** Indicator appears 150 ms after submission, including time spent waiting for stale work. */
    fun state(): State<R> = synchronized(lock) {
        val job = current
        State(job?.request?.generation, result, job != null && result == null &&
            nanoTime() - job.submitted >= 150_000_000L)
    }

    /** Cancels current work, clears timing evidence and discards any pending request. */
    fun reset() = synchronized(lock) {
        current?.cancelled = true
        current = null
        pending = null
        result = null
        evidence.clear()
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            current?.cancelled = true
            current = null
            pending = null
            result = null
            evidence.clear()
            executor.shutdown()
        }
    }

    private fun run(job: Job<I, W, C>) {
        if (synchronized(lock) { current !== job || closed }) {
            finish(job, null, 0)
            return
        }
        val start = nanoTime()
        val outcome = runCatching { search(job.request.input) { job.cancelled } }
        val elapsed = nanoTime() - start
        finish(job, outcome, elapsed)
    }

    private fun finish(job: Job<I, W, C>, outcome: Result<R>?, elapsed: Long) {
        synchronized(lock) {
            if (current === job && !closed && outcome != null) {
                result = outcome
                val sample = evidence.getOrPut(job.request.workload to job.request.catalog) { Evidence() }
                sample.fast = if (outcome.isSuccess && elapsed in 0..budgetNanos) (sample.fast + 1).coerceAtMost(3) else 0
            }
            running = null
            val next = pending
            pending = null
            if (next != null && !closed) {
                running = next
                executor.execute { run(next) }
            }
        }
    }
}
