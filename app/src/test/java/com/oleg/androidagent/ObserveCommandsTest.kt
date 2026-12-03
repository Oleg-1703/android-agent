package com.oleg.androidagent

import org.json.JSONObject
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class ObserveCommandsTest {
    private class Transport : ObserveTransport {
        var command: JSONObject? = null
        var stale = false
        var fail = false
        var error: Exception? = null
        var polls = 0
        var posts = mutableListOf<String>()
        override fun next(): JSONObject? { polls++; return command.also { command = null } }
        override fun result(body: JSONObject): Boolean {
            posts.add(body.toString())
            error?.let { throw it }
            if (fail) throw java.io.IOException("offline")
            return !stale
        }
        override fun cancel() { }
    }
    private fun command(gen: Int) = JSONObject().put("id", "a".repeat(32)).put("kind", "observe").put("lease_gen", gen)

    @Test fun idleTransportNeverTouchesMealMutexOrReader() {
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            MealUiMutex.withUi { acquired.countDown(); release.await(3, TimeUnit.SECONDS) }
        }.apply { start() }
        try {
            assertTrue(acquired.await(1, TimeUnit.SECONDS))
            val done = CountDownLatch(1)
            val poller = ObservePoller(Transport()) { error("idle must not observe") }
            val runner = Thread { poller.step(); done.countDown() }.apply { start() }
            assertTrue(done.await(1, TimeUnit.SECONDS))
            runner.join(1000)
        } finally { release.countDown(); holder.join(1000) }
    }

    @Test fun otherAppNeverBuildsTree() {
        val result = ObserveReader.active("keyboard.package") { error("other app tree must not be read") }
        assertTrue(result.isNull("screen"))
        assertEquals("other_app", result.getString("reason"))
        assertEquals("keyboard.package", result.getString("package"))
        assertTrue(result.has("ts"))
        assertFalse(result.getBoolean("truncated"))
    }

    @Test fun mealMutexIsRespectedAndReleased() {
        val mutex = ReentrantLock()
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread { mutex.lock(); try { acquired.countDown(); release.await(3, TimeUnit.SECONDS) } finally { mutex.unlock() } }.apply { start() }
        var captures = 0
        val reader = ObserveReader({ false }, { false }, { false }, {
            assertTrue(mutex.isHeldByCurrentThread)
            captures++
            ObserveReader.result(reason = "unavailable")
        }, mutex)
        try {
            assertTrue(acquired.await(1, TimeUnit.SECONDS))
            assertEquals("busy", reader.read().getString("reason"))
            assertEquals(0, captures)
        } finally { release.countDown(); holder.join(1000) }
        reader.read()
        assertEquals(1, captures)
        assertFalse(mutex.isLocked)
    }

    @Test fun lockedStoppedAndCancelledReturnWithoutCapture() {
        for (reason in listOf("locked", "stopped", "cancelled")) {
            val reader = ObserveReader({ reason == "stopped" }, { reason == "cancelled" }, { reason == "locked" }, { error("refused") })
            assertEquals(reason, reader.read().getString("reason"))
        }
    }

    @Test fun staleResultIsDiscardedAndNextLeaseIsObservedAgain() {
        val transport = Transport().apply { command = command(1); stale = true }
        var captures = 0
        val poller = ObservePoller(transport) { captures++; ObserveReader.result(reason = "unavailable") }
        poller.step()
        transport.command = command(2)
        transport.stale = false
        poller.step()
        assertEquals(2, captures)
        assertEquals(listOf(1, 2), transport.posts.map { JSONObject(it).getInt("lease_gen") })
    }

    @Test fun lostResponseRetriesExactCachedResultWithoutObserving() {
        val transport = Transport().apply { command = command(1); fail = true }
        var captures = 0
        val poller = ObservePoller(transport, sleep = {}) { captures++; ObserveReader.result(reason = "unavailable") }
        poller.step()
        transport.fail = false
        poller.step()
        assertEquals(1, captures)
        assertEquals(transport.posts[0], transport.posts[1])
    }

    @Test fun rejectedResultsStopAfterTwoAttempts() {
        for (status in listOf(400, 401, 403, 404, 413, 422, 429)) {
            val transport = Transport().apply { command = command(1); error = ApiFailure(status) }
            var captures = 0
            val poller = ObservePoller(transport, sleep = {}) { captures++; ObserveReader.result(reason = "unavailable") }
            repeat(4) { poller.step() }
            assertEquals(2, transport.posts.size)
            assertEquals(1, captures)
            assertEquals(transport.posts[0], transport.posts[1])
        }
    }

    @Test fun transportPreservesHttpStatusAndDiscardsConflict() {
        for (status in listOf(400, 403, 409, 413, 503)) {
            val client = Http.client().newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("test").body("{}".toResponseBody()).build()
            }.build()
            val transport = PcBrain(settings(), client).observeTransport()
            if (status == 409) assertFalse(transport.result(JSONObject()))
            else {
                try { transport.result(JSONObject()); fail("Expected HTTP rejection") }
                catch (error: ApiFailure) { assertEquals(status, error.status) }
            }
        }
    }

    @Test fun allFailuresBackOffAndSuccessResetsDelay() {
        val delays = mutableListOf<Long>()
        val errors = mutableListOf<String>()
        val transport = Transport().apply { command = command(1); error = IllegalStateException("private screen text") }
        val poller = ObservePoller(transport, sleep = { delays.add(it) }, failure = { errors.add(it) }) {
            ObserveReader.result(reason = "unavailable")
        }
        repeat(8) { poller.step() }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L), delays)
        assertEquals(List(8) { "IllegalStateException" }, errors)
        transport.error = null
        poller.step()
        transport.command = command(2)
        transport.error = java.io.IOException("offline")
        poller.step()
        assertEquals(1000L, delays.last())
    }

    @Test fun unexpectedExceptionDoesNotKillPollingThread() {
        val continued = CountDownLatch(1)
        val telemetry = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        val transport = object : ObserveTransport {
            var calls = 0
            override fun next(): JSONObject? {
                if (++calls == 1) throw IllegalStateException("sensitive text")
                continued.countDown()
                return null
            }
            override fun result(body: JSONObject) = true
            override fun cancel() { }
        }
        val poller = ObservePoller(transport, sleep = { delays.add(it) }, failure = { telemetry.add(it) }) { error("idle") }
        try {
            poller.start()
            assertTrue(continued.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("IllegalStateException"), telemetry)
            assertEquals(listOf(1000L), delays)
        } finally { poller.stop() }
    }

    @Test fun captureFailuresAlsoBackOffAndRecover() {
        var broken = true
        val delays = mutableListOf<Long>()
        val transport = Transport().apply { command = command(1) }
        val poller = ObservePoller(transport, sleep = { delays.add(it) }) {
            if (broken) throw SecurityException("private")
            ObserveReader.result(reason = "unavailable")
        }
        poller.step()
        broken = false
        transport.command = command(2)
        poller.step()
        assertEquals(listOf(1000L), delays)
        assertEquals(1, transport.posts.size)
    }

    private fun settings() = JSONObject().put("pc_consent", true).put("pc_url", "https://pc.example/")
        .put("pc_pairing", "a".repeat(32))

    @Test fun disabledSettingsSleepWithoutPollingAndAreRechecked() {
        val configs = listOf(settings().put("pc_consent", false), settings().put("pc_url", ""),
            settings().put("pc_url", "http://pc.example"), settings().put("pc_pairing", ""), settings().put("pc_pairing", "bad"))
        for (initial in configs) {
            var config = initial
            val delays = mutableListOf<Long>()
            val transport = Transport()
            val poller = ObservePoller(transport, config = { config }, sleep = { delays.add(it) }) { error("idle") }
            poller.step()
            assertEquals(0, transport.polls)
            assertEquals(listOf(60000L), delays)
            config = settings()
            poller.step()
            assertEquals(1, transport.polls)
            config.put("pc_consent", false)
            poller.step()
            assertEquals(1, transport.polls)
        }
    }

    @Test fun consentWithdrawalDropsCachedScreenAndPreventsPostAfterCapture() {
        val config = settings()
        val transport = Transport().apply { command = command(1); fail = true }
        val poller = ObservePoller(transport, config = { config }, sleep = {}) { ObserveReader.result(reason = "unavailable") }
        poller.step()
        config.put("pc_consent", false)
        poller.step()
        config.put("pc_consent", true)
        transport.fail = false
        poller.step()
        assertEquals(1, transport.posts.size)
        transport.command = command(2)
        val withdrawing = ObservePoller(transport, config = { config }, sleep = {}) {
            config.put("pc_consent", false)
            ObserveReader.result(reason = "unavailable")
        }
        withdrawing.step()
        assertEquals(1, transport.posts.size)
    }
}
