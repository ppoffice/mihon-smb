package eu.kanade.tachiyomi.extension.all.smblibrary

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds at most one open session, shared by concurrent callers that ask for the same key.
 *
 * Callers use the session only while they hold a [Lease]. The session is retired when the key changes,
 * when a caller reports it broken, when it stops being usable, or after it sat unused for longer than
 * [idleLimitNanos]. A retired session is closed when its last lease is released, so one request never
 * closes a session another request is still reading from.
 */
internal class SessionSlot<K : Any, S : Any>(
    private val open: (K) -> S,
    private val isUsable: (S) -> Boolean,
    private val close: (S) -> Unit,
    private val idleLimitNanos: Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var current: Entry<K, S>? = null

    fun acquire(key: K): Lease {
        var retiredIdle: S? = null
        try {
            synchronized(this) {
                val existing = current
                if (existing != null && (existing.key != key || existing.isIdleExpired() || !isUsable(existing.session))) {
                    current = null
                    existing.retired = true
                    if (existing.users == 0) retiredIdle = existing.session
                }
                val reused = current != null
                // Opening under the lock makes concurrent page requests wait for one new session instead of each opening their own.
                val entry = current ?: Entry(key, open(key)).also { current = it }
                entry.users++
                return Lease(entry, reused)
            }
        } finally {
            retiredIdle?.let(::closeQuietly)
        }
    }

    private fun Entry<K, S>.isIdleExpired(): Boolean = users == 0 && nanoTime() - idleSince > idleLimitNanos

    private fun release(entry: Entry<K, S>) {
        val closeNow = synchronized(this) {
            entry.users--
            if (entry.users == 0) entry.idleSince = nanoTime()
            entry.users == 0 && entry.retired
        }
        if (closeNow) closeQuietly(entry.session)
    }

    private fun invalidate(entry: Entry<K, S>) {
        synchronized(this) {
            entry.broken = true
            entry.retired = true
            if (current === entry) current = null
        }
    }

    private fun closeQuietly(session: S) {
        try {
            close(session)
        } catch (_: Throwable) {
        }
    }

    internal class Entry<K, S>(val key: K, val session: S) {
        var users = 0
        var retired = false
        var broken = false
        var idleSince = 0L
    }

    inner class Lease internal constructor(
        private val entry: Entry<K, S>,
        /** True when the session was already open before this lease, so a failure may come from it having gone stale. */
        val reused: Boolean,
    ) : AutoCloseable {
        private val released = AtomicBoolean(false)

        val session: S get() = entry.session

        val isBroken: Boolean get() = synchronized(this@SessionSlot) { entry.broken }

        /** Marks the session unusable: no new lease gets it, and it is closed once every lease is released. */
        fun invalidate() = invalidate(entry)

        override fun close() {
            if (released.compareAndSet(false, true)) release(entry)
        }
    }
}
