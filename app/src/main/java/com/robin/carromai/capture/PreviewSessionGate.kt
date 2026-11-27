package com.robin.carromai.capture

import java.util.concurrent.atomic.AtomicLong

/**
 * Hands out and validates capture-session tokens for the preview store.
 *
 * A capture session's frames arrive on its own capture thread, so a frame can still be in flight
 * when the session ends - or even after a newer session has started. Each session therefore gets a
 * token, and the store only accepts a frame whose token is still the current one:
 *
 * - [open] issues the next token; every older token stops being valid immediately,
 * - [close] retires one session, and only if it is still the current one, so a late stop from an
 *   old session cannot clear the preview of a newer one,
 * - [isOpen] is the check the store performs before publishing a frame.
 *
 * Plain Kotlin (no `android.*`) so the rule can be unit-tested on the JVM. Thread-safe: [open],
 * [close] and [isOpen] may be called from any thread.
 */
internal class PreviewSessionGate {

    private val current = AtomicLong(NO_SESSION)

    /** @return a new token that is the only valid one until the next [open] or [close]. */
    fun open(): Long = current.incrementAndGet()

    /**
     * Retires [session].
     *
     * @return true when [session] was still current (and the preview should be cleared); false when
     *   it was stale, in which case a newer session is left untouched.
     */
    fun close(session: Long): Boolean = current.compareAndSet(session, session + 1)

    /** True while [session] is the current session, i.e. its frames may still be published. */
    fun isOpen(session: Long): Boolean =
        session != NO_SESSION && current.get() == session

    private companion object {
        /**
         * Never returned by [open], so a preview callback that was wired up without a session
         * (token 0) is always rejected instead of showing pixels of unknown origin.
         */
        const val NO_SESSION = 0L
    }
}
