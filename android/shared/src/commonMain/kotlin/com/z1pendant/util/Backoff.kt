package com.z1pendant.util

/** A few tries with a wait that doubles each time ([firstWaitMs], then twice that, …), then none until [reset]. */
class Backoff(private val firstWaitMs: Long, private val tries: Int) {
    /** Tries made since the last [reset]. */
    var count = 0
        private set
    private var nextAt = 0L

    fun due(now: Long) = count < tries && now >= nextAt

    fun tried(now: Long) { nextAt = now + (firstWaitMs shl count); count++ }

    fun reset() { count = 0; nextAt = 0 }
}
