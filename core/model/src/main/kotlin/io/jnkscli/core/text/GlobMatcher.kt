package io.jnkscli.core.text

import io.jnkscli.core.model.Spec

/**
 * Zero-allocation, ReDoS-proof iterative wildcard glob matcher (`CONFIG-06`, `TRIGGER-06`, `IO-02`).
 *
 * Supports `*` (matches zero or more of any character) and `?` (matches any single character),
 * with optional case-insensitive matching. Runs in bounded `O(P * V)` worst-case time (`O(N)`
 * typical) without compiling dynamic `Regex` instances.
 */
@Spec("CONFIG-06", "TRIGGER-06", "IO-02")
object GlobMatcher {
    fun matches(
        pattern: String,
        value: String,
        ignoreCase: Boolean = false,
    ): Boolean {
        var pi = 0
        var vi = 0
        var starIdx = -1
        var matchIdx = 0

        while (vi < value.length) {
            when {
                pi < pattern.length && pattern[pi] == '*' -> {
                    starIdx = pi++
                    matchIdx = vi
                }
                pi < pattern.length && (pattern[pi] == '?' || charsEqual(pattern[pi], value[vi], ignoreCase)) -> {
                    pi++
                    vi++
                }
                starIdx != -1 -> {
                    pi = starIdx + 1
                    vi = ++matchIdx
                }
                else -> return false
            }
        }

        while (pi < pattern.length && pattern[pi] == '*') {
            pi++
        }
        return pi == pattern.length
    }

    private fun charsEqual(
        a: Char,
        b: Char,
        ignoreCase: Boolean,
    ): Boolean = a == b || (ignoreCase && a.equals(b, ignoreCase = true))
}
