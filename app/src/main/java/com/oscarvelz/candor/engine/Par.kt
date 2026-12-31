package com.oscarvelz.candor.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Splits image rows across every core of the phone. The calling thread
 * works too, so a one-core device simply runs the loop. A call made from
 * inside a worker runs inline: the pool can never wait on itself.
 */
object Par {
    val cores: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    /** 0 = all cores. Tests and the speed bench set 1 to compare. */
    @Volatile var limit: Int = 0

    private val inside = ThreadLocal<Boolean>()
    private val pool = Executors.newFixedThreadPool(cores) { r ->
        Thread({ inside.set(true); r.run() }, "candor-px").apply { isDaemon = true }
    }

    fun rows(n: Int, minChunk: Int = 16, body: (Int, Int) -> Unit) {
        if (n <= 0) return
        val c = if (limit > 0) limit else cores
        if (c == 1 || n <= minChunk || inside.get() == true) { body(0, n); return }
        // More chunks than cores, so a slow little core does not hold the frame.
        val chunk = maxOf(minChunk, (n + c * 4 - 1) / (c * 4))
        val chunks = (n + chunk - 1) / chunk
        val next = AtomicInteger(0)
        val error = AtomicReference<Throwable>()
        val helpers = minOf(c, chunks) - 1
        val latch = CountDownLatch(helpers)
        val work = {
            while (true) {
                val i = next.getAndIncrement()
                if (i >= chunks || error.get() != null) break
                try { body(i * chunk, minOf(n, (i + 1) * chunk)) } catch (t: Throwable) { error.compareAndSet(null, t) }
            }
        }
        repeat(helpers) { pool.execute { try { work() } finally { latch.countDown() } } }
        work()
        latch.await()
        error.get()?.let { throw it }
    }
}
