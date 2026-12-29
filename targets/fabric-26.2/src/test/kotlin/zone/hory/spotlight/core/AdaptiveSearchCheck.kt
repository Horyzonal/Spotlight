package zone.hory.spotlight.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object AdaptiveSearchCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val clock = AtomicLong()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = mutableListOf<Int>()
        val scheduler = AdaptiveSearch<Int, String, Int, Int>(100, { input, stale ->
            synchronized(calls) { calls.add(input) }
            if (input == 1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (stale()) cancelled.countDown()
            }
            if (input == 4) clock.addAndGet(101)
            input * 2
        }, clock::get)
        fun submit(generation: Long, input: Int, catalog: Int = 0) =
            scheduler.submit(AdaptiveSearch.Request(generation, input, "search", catalog))
        fun await(generation: Long, value: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                val state = scheduler.state()
                if (state.generation == generation && state.result != null) {
                    check(state.result.getOrThrow() == value)
                    return
                }
                check(System.nanoTime() < deadline) { "Timed out waiting for $generation" }
                Thread.yield()
            }
        }
        submit(1, 1)
        check(started.await(5, TimeUnit.SECONDS))
        submit(2, 2)
        submit(3, 3)
        check(!scheduler.state().searching)
        clock.addAndGet(150_000_000)
        check(scheduler.state().searching)
        release.countDown()
        check(cancelled.await(5, TimeUnit.SECONDS))
        await(3, 6)
        check(synchronized(calls) { calls.toList() } == listOf(1, 3))
        submit(4, 4)
        await(4, 8)
        repeat(3) { submit(5L + it, 5); await(5L + it, 10) }
        submit(8, 5)
        check(scheduler.state().result?.getOrThrow() == 10)
        submit(9, 5, 1)
        await(9, 10)
        scheduler.reset()
        check(scheduler.state().generation == null)
        scheduler.close()
        check(runCatching { submit(10, 5) }.isFailure)
        val caller = Thread.currentThread()
        val ranOn = java.util.concurrent.atomic.AtomicReference<Thread>()
        val afterFailure = AdaptiveSearch<Int, String, Int, Int>(100, { input, _ ->
            ranOn.set(Thread.currentThread())
            if (input == 1) error("failure")
            input
        }, clock::get)
        fun runAfter(generation: Long, input: Int) {
            afterFailure.submit(AdaptiveSearch.Request(generation, input, "same", 0))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (afterFailure.state().result == null) { check(System.nanoTime() < deadline); Thread.yield() }
        }
        repeat(3) { runAfter(it.toLong(), 0) }
        runAfter(3, 1)
        runAfter(4, 0)
        check(ranOn.get() !== caller) { "Failure must clear fast evidence" }
        afterFailure.close()
        println("AdaptiveSearch checks passed")
    }
}
