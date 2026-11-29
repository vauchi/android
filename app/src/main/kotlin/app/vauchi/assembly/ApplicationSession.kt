// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import app.vauchi.contract.Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

interface ApplicationCore {
    suspend fun initialCommands(): List<Command>
    suspend fun dispatch(eventJson: String): List<Command>
}

/**
 * Close fences execution and callbacks immediately, including reentrant native
 * callback threads. It must be nonblocking and attempt every owned resource;
 * the session makes one cleanup attempt and reports any cleanup failure.
 */
interface ApplicationPorts : AutoCloseable {
    suspend fun execute(command: Command): Boolean

    /** Called after close, before replacing owners that share native resources. */
    suspend fun awaitClosed() {}
}

/**
 * Budget for retained wire events, including active dispatch and its native
 * effects. Native producers separately bound input before codec allocation;
 * this budget does not bound caller payloads or temporary encoding buffers.
 */
data class SessionLimits(val maxEvents: Int, val maxEventBytes: Int) {
    init { require(maxEvents > 0 && maxEventBytes > 0) }
}

enum class SessionFailure { InboxFull, InvalidEvent, UnhandledCommand, ExecutionFailed }

sealed interface SessionStatus {
    data object Starting : SessionStatus
    data object Running : SessionStatus
    data object Closed : SessionStatus
    data object ResetRequested : SessionStatus
    data class Failed(val reason: SessionFailure, val cleanupFailed: Boolean = false) : SessionStatus
}

/**
 * One Core caller; native callbacks only offer immutable wire snapshots to its
 * bounded inbox. Reset retires this owner. The host waits with [closeAndJoin]
 * before constructing fresh native owners and starting a new session.
 */
class ApplicationSession internal constructor(
    scope: CoroutineScope,
    private val core: ApplicationCore,
    private val ports: ApplicationPorts,
    private val limits: SessionLimits,
    dispatcher: CoroutineDispatcher,
) : AutoCloseable {
    constructor(scope: CoroutineScope, core: ApplicationCore, ports: ApplicationPorts, limits: SessionLimits) :
        this(scope, core, ports, limits, Dispatchers.Default)

    private data class Pending(val wire: String, val bytes: Int)

    private val guard = Any()
    private val owner = Job(scope.coroutineContext[Job])
    private val inbox = Channel<Pending>(Channel.UNLIMITED)
    private var retainedEvents = 0
    private var retainedBytes = 0L
    private var closed = false
    private var accepting = true
    private var started = false
    private var terminalOutcome: SessionStatus = SessionStatus.Closed
    private val mutableStatus = MutableStateFlow<SessionStatus>(SessionStatus.Starting)
    val status: StateFlow<SessionStatus> = mutableStatus.asStateFlow()

    private val ownedScope = CoroutineScope(scope.coroutineContext + owner)
    private val worker = ownedScope.launch(dispatcher, start = CoroutineStart.LAZY) {
        try {
            execute(core.initialCommands())
            mutableStatus.compareAndSet(SessionStatus.Starting, SessionStatus.Running)
            for (pending in inbox) {
                try {
                    coroutineContext.ensureActive()
                    execute(core.dispatch(pending.wire))
                } finally {
                    synchronized(guard) {
                        if (!closed) {
                            retainedEvents--
                            retainedBytes -= pending.bytes
                        }
                    }
                }
            }
        } catch (error: CancellationException) {
            if (!owner.isActive || synchronized(guard) { closed }) throw error
            terminate(SessionStatus.Failed(SessionFailure.ExecutionFailed))
        } catch (_: LinkageError) {
            terminate(SessionStatus.Failed(SessionFailure.ExecutionFailed))
        } catch (_: Exception) {
            terminate(SessionStatus.Failed(SessionFailure.ExecutionFailed))
        } catch (error: Throwable) {
            terminate(SessionStatus.Failed(SessionFailure.ExecutionFailed))
            throw error
        } finally {
            close()
        }
    }

    init {
        // Cancellation cleanup cannot wait for a non-cooperative FFI call (#773).
        ownedScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                close()
            }
        }
        owner.invokeOnCompletion { close() }
    }

    /** Call after assigning the owner and binding its native callback sinks. */
    fun start(): Boolean {
        val admitted = synchronized(guard) {
            if (closed || started || !owner.isActive) false else {
                started = true
                true
            }
        }
        return admitted && worker.start()
    }

    fun offer(event: Event): Boolean {
        synchronized(guard) { if (closed || !accepting) return false }
        val wire = try {
            ContractJson.encodeEvent(event)
        } catch (_: Exception) {
            terminate(SessionStatus.Failed(SessionFailure.InvalidEvent))
            return false
        }
        val bytes = wire.toByteArray(Charsets.UTF_8).size
        var shutdown = false
        val accepted = synchronized(guard) {
            if (closed || !accepting) return@synchronized false
            if (!owner.isActive) {
                shutdown = beginTermination(SessionStatus.Closed)
                return@synchronized false
            }
            if (retainedEvents >= limits.maxEvents || retainedBytes + bytes > limits.maxEventBytes) {
                shutdown = beginTermination(SessionStatus.Failed(SessionFailure.InboxFull))
                false
            } else {
                retainedEvents++
                retainedBytes += bytes
                check(inbox.trySend(Pending(wire, bytes)).isSuccess)
                true
            }
        }
        if (shutdown) releaseNative()
        return accepted
    }

    private suspend fun execute(commands: List<Command>) {
        for (command in commands) {
            coroutineContext.ensureActive()
            val reset = command == Command.ResetApplication
            val active = synchronized(guard) {
                if (closed) false else {
                    if (reset) accepting = false
                    true
                }
            }
            if (!active) return
            if (!ports.execute(command)) {
                terminate(SessionStatus.Failed(SessionFailure.UnhandledCommand))
                return
            }
            if (reset) {
                terminate(SessionStatus.ResetRequested)
                return
            }
        }
    }

    internal fun failNativeOperation() = terminate(SessionStatus.Failed(SessionFailure.ExecutionFailed))

    override fun close() = terminate(SessionStatus.Closed)

    /** Close fences native work; this also waits for Core and deferred native operations to finish. */
    suspend fun closeAndJoin() {
        close()
        owner.join()
        ports.awaitClosed()
    }

    private fun terminate(outcome: SessionStatus) {
        if (beginTermination(outcome)) releaseNative()
    }

    private fun beginTermination(outcome: SessionStatus): Boolean =
        synchronized(guard) {
            if (closed) return@synchronized false
            closed = true
            accepting = false
            retainedEvents = 0
            retainedBytes = 0
            terminalOutcome = outcome
            inbox.cancel()
            true
        }

    private fun releaseNative() {
        owner.cancel()
        var cleanupFailed = false
        try {
            ports.close()
        } catch (error: Throwable) {
            cleanupFailed = true
            if (error !is Exception) throw error
        } finally {
            val outcome = terminalOutcome
            mutableStatus.value = if (!cleanupFailed) outcome else {
                SessionStatus.Failed((outcome as? SessionStatus.Failed)?.reason ?: SessionFailure.ExecutionFailed, true)
            }
        }
    }
}
