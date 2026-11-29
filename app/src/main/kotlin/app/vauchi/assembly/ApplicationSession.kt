// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import app.vauchi.contract.Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.coroutines.coroutineContext

interface ApplicationCore {
    suspend fun initialCommands(): List<Command>
    suspend fun dispatch(eventJson: String): List<Command>
}

/** Close must fence execution and callbacks immediately, including from native callback threads. */
interface ApplicationPorts : AutoCloseable {
    suspend fun execute(command: Command): Boolean
}

data class SessionLimits(val maxEvents: Int, val maxEventBytes: Int) {
    init { require(maxEvents > 0 && maxEventBytes > 0) }
}

enum class SessionFailure { InboxFull, InvalidEvent, UnhandledCommand, ExecutionFailed }

sealed interface SessionStatus {
    data object Starting : SessionStatus
    data object Running : SessionStatus
    data object Closed : SessionStatus
    data class Failed(val reason: SessionFailure) : SessionStatus
}

/** One Core caller; native callbacks only offer immutable wire snapshots to its bounded inbox. */
class ApplicationSession(
    scope: CoroutineScope,
    private val core: ApplicationCore,
    private val ports: ApplicationPorts,
    private val limits: SessionLimits,
) : AutoCloseable {
    private data class Pending(val wire: String, val bytes: Int)

    private val guard = Any()
    private val owner = Job(scope.coroutineContext[Job])
    private val inbox = Channel<Pending>(Channel.UNLIMITED)
    private var retainedEvents = 0
    private var retainedBytes = 0L
    private var closed = false
    private val mutableStatus = MutableStateFlow<SessionStatus>(SessionStatus.Starting)
    val status: StateFlow<SessionStatus> = mutableStatus.asStateFlow()

    init {
        owner.invokeOnCompletion { close() }
        CoroutineScope(scope.coroutineContext + owner).launch {
            try {
                // Initial effects can call back before a host has assigned this owner (#773).
                yield()
                execute(core.initialCommands())
                synchronized(guard) {
                    if (!closed) mutableStatus.value = SessionStatus.Running
                }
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
                throw error
            } catch (_: Exception) {
                terminate(SessionStatus.Failed(SessionFailure.ExecutionFailed))
            } finally {
                close()
            }
        }
    }

    fun offer(event: Event): Boolean {
        synchronized(guard) { if (closed) return false }
        val wire = try {
            ContractJson.encodeEvent(event)
        } catch (_: Exception) {
            terminate(SessionStatus.Failed(SessionFailure.InvalidEvent))
            return false
        }
        val bytes = wire.toByteArray(Charsets.UTF_8).size
        var shutdown = false
        val accepted = synchronized(guard) {
            if (closed) return@synchronized false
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
            if (synchronized(guard) { closed }) return
            if (!ports.execute(command)) {
                terminate(SessionStatus.Failed(SessionFailure.UnhandledCommand))
                return
            }
        }
    }

    override fun close() = terminate(SessionStatus.Closed)

    private fun terminate(outcome: SessionStatus) {
        if (beginTermination(outcome)) releaseNative()
    }

    private fun beginTermination(outcome: SessionStatus): Boolean =
        synchronized(guard) {
            if (closed) return@synchronized false
            closed = true
            retainedEvents = 0
            retainedBytes = 0
            mutableStatus.value = outcome
            inbox.cancel()
            true
        }

    private fun releaseNative() {
        owner.cancel()
        try {
            ports.close()
        } catch (_: Exception) {
            mutableStatus.value = SessionStatus.Failed(SessionFailure.ExecutionFailed)
        }
    }
}
