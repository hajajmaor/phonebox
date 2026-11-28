package net.oxog.phonebox.deskpanel

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The opt-in check of the phone's fingerprint, face or screen lock before the panel does something on the computer
 * (the switch on the Phone bridge screen; turning it off asks for the same check, so someone holding the unlocked phone cannot).
 * Every request of the panel goes through MainActivity.proxy, so the check sits there and no widget reaches these
 * routes without it. Reading stays free, and so does Deny on a coding agent's prompt.
 *
 * One unlock covers the actions of the next [graceMs]; with a grace of 0 it covers only the requests that were already
 * waiting for it (a held shortcut sends several). Leaving the panel (screen off, another app) ends the grace at once.
 */
class ActionLock(private val clock: () -> Long) {
    private class Attempt {
        val latch = CountDownLatch(1)
        @Volatile var ok = false
    }

    @Volatile var enabled = false
        private set
    private var graceMs = DEFAULT_GRACE_SEC * 1000L
    private var unlockedAt = NEVER
    private var pending: Attempt? = null

    @Synchronized
    fun configure(on: Boolean, graceSec: Int) {
        enabled = on
        graceMs = graceSec.coerceIn(0, MAX_GRACE_SEC) * 1000L
        if (!on) unlockedAt = NEVER
    }

    /** The panel went out of sight: the next action asks again. */
    @Synchronized
    fun lock() {
        unlockedAt = NEVER
    }

    @Synchronized
    private fun unlockedNow(): Boolean {
        if (unlockedAt == NEVER || graceMs == 0L) return false
        val age = clock() - unlockedAt
        return age in 0 until graceMs
    }

    /**
     * Whether the action may go ahead, blocking the calling thread (a WebView request thread, never the main one) for at
     * most [timeoutMs]. [prompt] shows the system's check and calls back with its result, once; requests that arrive
     * while it is on screen wait for that same answer instead of stacking prompts.
     */
    fun authorize(timeoutMs: Long, prompt: (done: (Boolean) -> Unit) -> Unit): Boolean {
        if (!enabled || unlockedNow()) return true
        val attempt: Attempt
        val first: Boolean
        synchronized(this) {
            val current = pending
            first = current == null
            attempt = current ?: Attempt().also { pending = it }
        }
        if (first) {
            val answered = AtomicBoolean(false)
            try {
                prompt { ok -> if (answered.compareAndSet(false, true)) finish(attempt, ok) }
            } catch (e: RuntimeException) {
                if (answered.compareAndSet(false, true)) finish(attempt, false)
            }
        }
        if (!attempt.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            synchronized(this) { if (pending === attempt) pending = null }
            return false
        }
        return attempt.ok
    }

    private fun finish(attempt: Attempt, ok: Boolean) {
        synchronized(this) {
            attempt.ok = ok
            if (ok) unlockedAt = clock()
            if (pending === attempt) pending = null
        }
        attempt.latch.countDown()
    }

    companion object {
        const val DEFAULT_GRACE_SEC = 120
        const val MAX_GRACE_SEC = 900
        private const val NEVER = Long.MIN_VALUE

        /** Routes that act on the computer; the agent's own checks (a widget must allow the action) still apply after this one. */
        private val GUARDED_EXACT = setOf("/api/dictate", "/api/apps/open", "/api/procs/kill", "/api/steam/launch",
            // Control Deck: configured tasks, keys, text and shortcuts; arming the power buttons (sleep, restart, shut down)
            "/api/controls/command/action", "/api/controls/command/power-arm")
        private val GUARDED_PREFIXES = listOf("/api/run/", "/api/console/", "/api/docker/", "/api/ha/toggle/",
            // starting a stream or recording, sharing the screen in a call
            "/api/obs/", "/api/discord/share/")

        /**
         * Whether a panel request needs the check. [path] is the decoded path without the panel's /agent prefix. It is put
         * in the agent's own terms first (routes match without case, a trailing slash is ignored, dot segments are resolved),
         * so that no spelling of a guarded route slips past.
         */
        fun guards(method: String, path: String, decision: String?): Boolean {
            if (!method.equals("POST", ignoreCase = true)) return false // every guarded route is a POST; reads stay free
            val p = normalize(path)
            if (p.startsWith("/api/approvals/")) return !decision.equals("deny", ignoreCase = true)
            return p in GUARDED_EXACT || GUARDED_PREFIXES.any { p.startsWith(it) }
        }

        internal fun normalize(path: String): String {
            val out = ArrayList<String>()
            for (segment in path.lowercase().split('/')) when (segment) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out.add(segment)
            }
            return "/" + out.joinToString("/")
        }
    }
}
