package com.robin.carromai.vision

/**
 * Keeps stopped analysis engines alive until their vision thread is provably gone.
 *
 * Stopping an engine does **not** mean its thread has finished: disposal is posted behind the last
 * queued drain (§18.2), so for a short window the old engine still owns a live thread, a pool and a
 * destination. Dropping the only reference to it at that moment would be a use-after-free waiting to
 * happen - the thread would keep running an object nobody tracks any more.
 *
 * The rule here is therefore one-way:
 *
 * - **Retain** when the thread is still alive; release the entry only once `Thread.isAlive` has gone
 *   false, which proves `run()` has returned and the engine can no longer touch its own state.
 * - **Never** release on a guess - no timeouts, no counters, no "it should be done by now".
 *
 * Retention is bounded in practice by how many engines can be stopping at once (normally one). A
 * wedged thread keeps its entry forever rather than being freed underneath itself; that is the
 * intended trade, and the caller reports [size] so the retention is visible in logs.
 *
 * Plain Kotlin, no Android types: the ordering rules are JVM-tested directly.
 */
internal class RetiredEngines<E> {

    private class Entry<E>(val engine: E, val thread: Thread)

    private val lock = Any()
    private val entries = ArrayList<Entry<E>>()

    /** How many stopped engines are still being retained. */
    val size: Int
        get() = synchronized(lock) { entries.size }

    /**
     * Offers a stopped engine for retention.
     *
     * @param thread the engine's vision thread, or null when the engine never started one.
     * @return true when the engine was retained because its thread was still alive; false when it was
     *   released immediately (no thread, or a thread that has already terminated).
     */
    fun retire(engine: E, thread: Thread?): Boolean {
        // No thread at all: nothing can still be running this engine.
        if (thread == null) return false

        // Already terminated: `run()` has returned, so the engine is inert and safe to drop.
        if (!thread.isAlive) return false

        synchronized(lock) { entries.add(Entry(engine, thread)) }
        return true
    }

    /**
     * Releases every retained engine whose thread has meanwhile terminated.
     *
     * @return how many engines were released.
     */
    fun prune(): Int = synchronized(lock) {
        val before = entries.size
        entries.removeAll { !it.thread.isAlive }
        before - entries.size
    }

    /** The retained engines, for diagnostics. */
    fun retained(): List<E> = synchronized(lock) { entries.map { it.engine } }
}
