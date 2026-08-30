package org.julsz.smnt.auth

import java.time.Instant

/**
 * Tiny in-memory throttle for the pre-auth login endpoint — enough to blunt online
 * password guessing for an app with a handful of accounts. Not distributed, resets on
 * restart. Keyed by "email|clientHost"; behind a proxy the host collapses to the proxy's
 * address, but the email component still bounds attempts per account.
 */
object LoginRateLimiter {
    private const val MAX_ATTEMPTS = 5
    private const val WINDOW_SECONDS = 60L
    private val hits = HashMap<String, MutableList<Long>>()

    /** Records an attempt for [key] and returns false once more than MAX_ATTEMPTS land inside the window. */
    @Synchronized
    fun allow(key: String, now: Long = Instant.now().epochSecond): Boolean {
        val timestamps = hits.getOrPut(key) { mutableListOf() }
        timestamps.removeAll { it <= now - WINDOW_SECONDS }
        if (hits.size > 1_000) {
            hits.entries.removeAll { (_, v) -> v.all { it <= now - WINDOW_SECONDS } }
        }
        if (timestamps.size >= MAX_ATTEMPTS) return false
        timestamps.add(now)
        return true
    }

    @Synchronized
    fun reset() = hits.clear()
}
