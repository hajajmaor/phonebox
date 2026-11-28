package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ActionLockTest {
    private var now = 1_000_000L
    private val lock = ActionLock { now }
    private var prompts = 0

    private fun answer(ok: Boolean): (done: (Boolean) -> Unit) -> Unit = { done -> prompts++; done(ok) }

    @Test
    fun actionsOnTheComputerAreGuarded() {
        for (path in listOf("/api/run/build", "/api/dictate", "/api/apps/open", "/api/procs/kill", "/api/steam/launch",
            "/api/console/p1/a", "/api/docker/abc/stop", "/api/ha/toggle/light.desk", "/api/controls/command/action",
            "/api/controls/command/power-arm", "/api/obs/start-stream", "/api/discord/share/start", "/api/approvals/42"))
            assertTrue(path, ActionLock.guards("POST", path, null))
    }

    @Test
    fun readingDenyAndHarmlessControlsStayFree() {
        assertFalse(ActionLock.guards("GET", "/api/run/build", null))
        assertFalse(ActionLock.guards("GET", "/api/approvals", null))
        assertFalse(ActionLock.guards("POST", "/api/approvals/42", "deny"))
        assertFalse(ActionLock.guards("POST", "/api/approvals/42", "DENY"))
        assertTrue(ActionLock.guards("POST", "/api/approvals/42", "allow"))
        assertTrue(ActionLock.guards("POST", "/api/approvals/42", "always"))
        for (path in listOf("/api/controls/command/device", "/api/controls/command/media", "/api/controls/command/lock",
            "/api/controls/spotify/action/next", "/api/widget/home/notes/note", "/api/discord/mute", "/api/media/playpause"))
            assertFalse(path, ActionLock.guards("POST", path, null))
    }

    @Test
    fun noSpellingOfAGuardedRouteSlipsPast() {
        for (path in listOf("/API/Run/build", "/api//run/build", "/api/./run/build", "/api/x/../run/build", "/api/dictate/",
            "/api/Apps/Open", "/api/controls/command/ACTION"))
            assertTrue(path, ActionLock.guards("POST", path, null))
        assertTrue(ActionLock.guards("post", "/api/run/build", null))
    }

    @Test
    fun offLetsEverythingThroughWithoutAPrompt() {
        assertTrue(lock.authorize(1000, answer(false)))
        assertEquals(0, prompts)
    }

    @Test
    fun aRefusedOrCancelledCheckBlocksTheAction() {
        lock.configure(true, 120)
        assertFalse(lock.authorize(1000, answer(false)))
        assertFalse(lock.authorize(1000) { throw IllegalStateException("no window") })
    }

    @Test
    fun oneUnlockCoversTheGraceThenAsksAgain() {
        lock.configure(true, 120)
        assertTrue(lock.authorize(1000, answer(true)))
        now += 119_000
        assertTrue(lock.authorize(1000, answer(false)))
        assertEquals(1, prompts)
        now += 2_000
        assertFalse(lock.authorize(1000, answer(false)))
        assertEquals(2, prompts)
    }

    @Test
    fun leavingThePanelEndsTheGrace() {
        lock.configure(true, 120)
        assertTrue(lock.authorize(1000, answer(true)))
        lock.lock()
        assertFalse(lock.authorize(1000, answer(false)))
    }

    @Test
    fun aClockThatWentBackDoesNotStretchTheGrace() {
        lock.configure(true, 120)
        assertTrue(lock.authorize(1000, answer(true)))
        now -= 5_000
        assertFalse(lock.authorize(1000, answer(false)))
    }

    @Test
    fun graceZeroAsksForEveryAction() {
        lock.configure(true, 0)
        assertTrue(lock.authorize(1000, answer(true)))
        assertTrue(lock.authorize(1000, answer(true)))
        assertEquals(2, prompts)
    }

    @Test
    fun graceIsClampedAndTurningOffForgetsTheUnlock() {
        lock.configure(true, 100_000)
        assertTrue(lock.authorize(1000, answer(true)))
        now += 899_000
        assertTrue(lock.authorize(1000, answer(false)))
        now += 2_000
        assertFalse(lock.authorize(1000, answer(false)))
        lock.configure(true, 120)
        assertTrue(lock.authorize(1000, answer(true)))
        lock.configure(false, 120)
        lock.configure(true, 120)
        assertFalse(lock.authorize(1000, answer(false)))
    }

    @Test
    fun noAnswerInTimeRefusesAndTheNextActionAsksAgain() {
        lock.configure(true, 120)
        assertFalse(lock.authorize(50) { prompts++ })
        assertFalse(lock.authorize(50) { prompts++ })
        assertEquals(2, prompts)
    }

    @Test
    fun requestsArrivingTogetherShareOnePrompt() {
        // with a grace, a request that is late for the shared prompt passes on its unlock, so the count holds on any timing
        lock.configure(true, 120)
        val shown = AtomicInteger()
        val opened = CountDownLatch(1)
        var answerIt: ((Boolean) -> Unit)? = null
        val pool = Executors.newFixedThreadPool(3)
        try {
            val results = (1..3).map {
                pool.submit<Boolean> {
                    lock.authorize(5000) { done -> shown.incrementAndGet(); answerIt = done; opened.countDown() }
                }
            }
            assertTrue(opened.await(2, TimeUnit.SECONDS))
            Thread.sleep(100) // let the other two reach the wait for the same prompt
            answerIt!!(true)
            answerIt!!(false) // a second callback from the system is ignored
            assertTrue(results.all { it.get(2, TimeUnit.SECONDS) })
            assertEquals(1, shown.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
