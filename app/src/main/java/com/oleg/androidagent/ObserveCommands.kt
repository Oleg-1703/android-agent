package com.oleg.androidagent

import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Shared by observation and every meal UI session; transport never owns this lock. */
internal object MealUiMutex {
    val lock = ReentrantLock()
    fun <T> withUi(block: () -> T): T = lock.withLock(block)
}

internal class ObserveReader(
    private val stopped: () -> Boolean,
    private val cancelled: () -> Boolean,
    private val locked: () -> Boolean,
    private val capture: () -> JSONObject,
    private val mutex: ReentrantLock = MealUiMutex.lock
) {
    fun read(): JSONObject {
        fun refusal(): String? = when {
            stopped() || Thread.currentThread().isInterrupted -> "stopped"
            cancelled() -> "cancelled"
            locked() -> "locked"
            else -> null
        }
        refusal()?.let { return result(reason = it) }
        // A meal may own the screen for minutes. Never queue behind it indefinitely.
        val acquired = try { mutex.tryLock(100, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return result(reason = "stopped")
        }
        if (!acquired) return result(reason = refusal() ?: "busy")
        try {
            refusal()?.let { return result(reason = it) }
            val screen = capture()
            refusal()?.let { return result(reason = it) }
            return screen
        } finally { mutex.unlock() }
    }

    companion object {
        fun result(pkg: String = "", tree: JSONObject? = null, reason: String): JSONObject = JSONObject()
            .put("package", pkg).put("ts", System.currentTimeMillis() / 1000.0)
            .put("truncated", tree?.optBoolean("truncated") ?: false)
            .put("screen", tree ?: JSONObject.NULL).put("reason", reason)

        fun active(pkg: String, tree: () -> JSONObject?): JSONObject {
            if (pkg != "com.fatsecret.android") return result(pkg, reason = "other_app")
            val snapshot = tree() ?: return result(pkg, reason = "unavailable")
            return result(pkg, snapshot, "ok")
        }
    }
}

internal interface ObserveTransport {
    fun next(): JSONObject?
    /** False means the lease is stale. Discard the cached observation. */
    fun result(body: JSONObject): Boolean
    fun cancel()
}

/** One independent thread, with an in-memory receipt for transport-only retries. */
internal class ObservePoller(
    private val transport: ObserveTransport,
    private val config: (() -> JSONObject)? = null,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val failure: (String) -> Unit = { Telemetry.log("observe_failure", errClass = it) },
    private val observe: () -> JSONObject
) {
    private var pending: JSONObject? = null
    private var rejected = 0
    private var backoff = 1000L
    private var scope: Pair<String, String>? = null
    @Volatile private var running = true
    private var thread: Thread? = null

    internal fun step() {
        try {
            val settings = config?.invoke()
            if (settings != null) {
                val current = settings.optString("pc_url") to settings.optString("pc_pairing")
                if (current != scope || !enabled(settings)) { pending = null; rejected = 0 }
                scope = current
                if (!enabled(settings)) { sleep(60_000); return }
            }
            attempt()
            backoff = 1000L
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            if (pending != null && e is ApiFailure && e.status in 400..499) {
                rejected++
                if (rejected >= 2 || e.status == 409) { pending = null; rejected = 0 }
            }
            failure(e.javaClass.simpleName)
            if (running) {
                val delay = backoff
                backoff = (backoff * 2).coerceAtMost(60_000)
                try { sleep(delay) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }
    }

    private fun attempt() {
        if (pending == null) {
            val command = transport.next() ?: return
            require(command.getString("kind") == "observe")
            val screen = observe()
            pending = JSONObject().put("id", command.getString("id"))
                .put("lease_gen", command.getLong("lease_gen")).put("screen", screen)
        }
        // Consent or pairing may change while the screen is being captured.
        config?.invoke()?.let {
            if (!enabled(it) || scope != (it.optString("pc_url") to it.optString("pc_pairing"))) {
                pending = null; rejected = 0
                return
            }
        }
        // Both accepted and stale results terminate this lease; IOException retains the receipt.
        transport.result(requireNotNull(pending))
        pending = null
        rejected = 0
    }

    fun start() {
        check(thread == null)
        thread = Thread({
            while (running && !Thread.currentThread().isInterrupted) {
                step()
            }
        }, "phone-observe").apply { isDaemon = true; start() }
    }

    companion object {
        internal fun enabled(config: JSONObject): Boolean {
            if (!config.optBoolean("pc_consent") || !config.optString("pc_pairing").matches(Regex("[A-Za-z0-9_-]{32,200}"))) return false
            return try { PcBrain.endpoint(config.optString("pc_url")); true } catch (_: IllegalArgumentException) { false }
        }
    }

    fun stop() {
        running = false
        transport.cancel()
        thread?.interrupt()
    }
}
